package org.dromara.quant.runtime.execution;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.decision.spi.StrategyDecisionLogCapability;
import org.dromara.quant.exchange.ExchangeCredentialFactory;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.ExchangeTradingPort;
import org.dromara.quant.execution.ConfirmedOpenExecution;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.ExecutionResult;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.notification.PaperTradeNotificationContext;
import org.dromara.quant.notification.StrategyOpenNotification;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.paper.PaperTradingService;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.ProtectionOrderJournalService;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.reconcile.TradingReconciliationService;
import org.dromara.quant.risk.LiveTradingGate;
import org.dromara.quant.risk.OpenCapacityService;
import org.dromara.quant.runtime.coordination.StrategyEntryGuardService;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.StrategyRuntimeCalculations;
import org.dromara.quant.runtime.internal.StrategyRuntimeCallbacks;
import org.dromara.quant.runtime.market.StrategyMarketDataReadinessService;
import org.dromara.quant.runtime.market.StrategyRuntimeContextService;
import org.dromara.quant.runtime.position.StrategyRuntimePositionService;
import org.dromara.quant.runtime.position.StrategyRuntimePositionSettlementService;
import org.dromara.quant.runtime.protection.PositionProtectionState;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionCleanupService;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionService;
import org.dromara.quant.runtime.recovery.StrategyManualCloseReservationFacts;
import org.dromara.quant.runtime.recovery.StrategyPendingOrderFacts;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.runtime.telemetry.StrategyRuntimeTelemetryService;
import org.dromara.quant.strategy.*;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.spi.telemetry.StrategySlopeEvaluation;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 在现有门禁和租约下派发策略交易及预约人工平仓。 */
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyRuntimeExecutionService {
    private final QuantProperties properties;
    private final QuantStrategyInstanceMapper instanceMapper;
    private final StrategyRuntimePositionSettlementService positionSettlementService;
    private final StrategyRuntimePendingStateService pendingStateService;
    private final ExchangeGateway gateway;
    private final StrategyRuntimeLeaseService leaseService;
    private final StrategyEntryGuardService entryGuardService;
    private final StrategyPositionStateService stateService;
    private final StrategyMarketDataReadinessService marketDataReadinessService;
    private final StrategyRuntimeTelemetryService runtimeTelemetryService;
    private final StrategyRuntimeExecutionCapability executionService;
    private final StrategyProtectionCapability protectionOrderService;
    private final StrategyRuntimeProtectionCleanupService protectionCleanupService;
    private final PaperTradingService paperTradingService;
    private final ExecutionRecordService executionRecordService;
    private final StrategyTradeNotificationCapability notificationService;
    private final StrategyRuntimeNotificationService runtimeNotificationService;
    private final StrategyDecisionLogCapability decisionLogs;
    private final StrategyRuntimeProtectionService protectionService;
    private final StrategyRuntimePositionService positionService;
    private final StrategyRuntimeContextService contextService;

    /**
     * 生成带业务语义的交易执行幂等键。
     */
    private static String buildIdempotencyKey(ActiveRuntime runtime, String action, Instant time) {
        return "STRATEGY:" + runtime.instance.getId() + ":" + action + ":" + time.toEpochMilli();
    }

    /**
     * ActiveRuntime 消费已持久化的策略人工平仓命令。
     * 人工退出与自动保护退出共用 exitCoordinating，命令领取成功前不改变执行账本状态。
     */
    public boolean dispatchReservedManualClose(StrategyRuntimeCallbacks callbacks, Long instanceId, Long executionRecordId, ActiveRuntime runtime) {
        if (runtime == null || executionRecordId == null) {
            return false;
        }
        String claimToken = UUID.randomUUID().toString();
        QuantExecutionRecord record;
        synchronized (runtime) {
            if (runtime.isClosed() || runtime.isStateRefreshRequired() || runtime.isPositionReconciling()
                || runtime.protection.isSyncing() || !runtime.isPositionFactsReady() || runtime.position == null || runtime.state == null
                || !runtime.tryBeginExit()) {
                return false;
            }
            boolean claimed = false;
            try {
                if (!runtime.ensureEventLease() || !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode())
                    && !leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(),
                        runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
                    return false;
                }
                QuantStrategyPositionState persisted = stateService.findByInstance(instanceId);
                record = executionRecordService.findById(executionRecordId);
                if (!matchesReservedManualClose(runtime, persisted, record)) {
                    return false;
                }
                LocalDateTime now = LocalDateTime.now(java.time.ZoneOffset.UTC);
                if (!executionRecordService.claimReservedManualClose(record, claimToken, now, now.plusMinutes(2))) {
                    return false;
                }
                runtime.state = persisted;
                claimed = true;
            } finally {
                if (!claimed) {
                    runtime.finishExit();
                }
            }
            try {
                // Keep submission and Future publication under the Runtime monitor.
                // runtime shutdown must observe and drain this task before releasing its lease.
                runtime.publishManualCloseTask(callbacks.executor().submit(() -> executeReservedManualClose(callbacks, runtime, record, claimToken)));
                return true;
            } catch (java.util.concurrent.RejectedExecutionException ex) {
                runtime.finishExit();
                log.error("策略人工平仓消费任务提交失败 instanceId={} executionRecordId={}", instanceId, executionRecordId, ex);
                return false;
            }
        }
    }

    private static boolean matchesReservedManualClose(ActiveRuntime runtime, QuantStrategyPositionState state,
                                                       QuantExecutionRecord record) {
        return StrategyManualCloseReservationFacts.matchesReservedManualCloseFacts(runtime.instance, runtime.credential,
            runtime.strategy, runtime.symbol, runtime.position, runtime.state, state, record);
    }

    void executeReservedManualClose(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, QuantExecutionRecord record, String claimToken) {
        AtomicBoolean renewing = new AtomicBoolean(true);
        AtomicBoolean leaseHeld = new AtomicBoolean(true);
        Thread heartbeat = Thread.ofVirtual().name("quant-manual-close-lease").start(() -> {
            try {
                while (renewing.get() && !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                    Thread.sleep(5000);
                    if (renewing.get() && !leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(),
                        runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
                        leaseHeld.set(false);
                        break;
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException ex) {
                leaseHeld.set(false);
            }
        });
        try {
            if (!leaseHeld.get() || !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode())
                && !leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(),
                    runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
                throw new IllegalStateException("策略运行租约失效，人工平仓等待重试");
            }
            String direction;
            BigDecimal entryPrice;
            QuantPosition reservedPosition;
            QuantStrategyPositionState reservedState;
            synchronized (runtime) {
                if (runtime.isClosed() || runtime.state == null || runtime.position == null
                    || !Objects.equals(runtime.state.getPositionCycleKey(), record.getPositionCycleKey())
                    || !Objects.equals(runtime.state.getPositionId(), record.getPositionId())
                    || !Objects.equals(runtime.state.getPendingIdempotencyKey(), record.getIdempotencyKey())
                    || !runtime.hasPendingAction()) {
                    throw new IllegalStateException("策略持仓周期已变化，人工平仓命令不再匹配当前持仓");
                }
                direction = runtime.state.getDirection();
                entryPrice = runtime.position.getEntryPrice();
                reservedPosition = runtime.position;
                reservedState = runtime.state;
            }
            if (!"PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                QuantPosition exchangePosition = positionService.loadPosition(runtime.credential, runtime.symbol.getSymbol(),
                    ExchangeCredentialFactory.from(runtime.credential));
                if (!StrategyManualCloseReservationFacts.matchesReservedManualClosePositionFacts(reservedPosition, reservedState, record, exchangePosition)) {
                    throw new IllegalStateException("人工平仓派发前交易所持仓身份或数量已变化，原预留数量不再安全，命令未发送");
                }
            }
            BigDecimal paperClosePrice = null;
            if ("PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                paperClosePrice = runtime.market.latestTradePrice();
                Instant tradeAt = runtime.market.latestTradeEventAt();
                Instant exchangeNow = Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
                long maxAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
                if (paperClosePrice == null || paperClosePrice.signum() <= 0 || tradeAt == null
                    || java.time.Duration.between(tradeAt, exchangeNow).isNegative()
                    || java.time.Duration.between(tradeAt, exchangeNow).toMillis() > maxAgeMillis) {
                    throw new IllegalStateException("模拟盘缺少新鲜成交价格，人工平仓等待行情恢复");
                }
            }
            ExecutionResult result = executionService.closeReservedByRuntime(record, direction, claimToken,
                runtime.credential.getCredentialRuntimeVersion(), paperClosePrice);
            if ("PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                BigDecimal closePrice = paperClosePrice;
                PaperTradingService.PaperCloseSettlement settlement = paperTradingService.settlePaperExecution(
                    runtime.credential.getId(), record.getIdempotencyKey(), record.getPositionId(), record.getTargetQuantity(), closePrice,
                    new PaperTradeNotificationContext(record.getStrategyId(), record.getStrategyInstanceId(), record.getPositionCycleKey(),
                        runtime.symbol.getSymbol(), direction, runtime.credential.getRunMode()));
                runtime.position = settlement.position();
                BigDecimal profitRate = StrategyRuntimeCalculations.leveragedReturnRate(runtime, direction, settlement.fillPrice(), entryPrice);
                positionSettlementService.completeConfirmedClose(runtime, runtime.decision.latestDecisionMarketEvent() == null
                        || runtime.decision.latestDecisionMarketEvent().kline() == null
                        ? Instant.now() : runtime.decision.latestDecisionMarketEvent().kline().openTime(),
                    direction, settlement.closedQuantity(), entryPrice, settlement.fillPrice(), settlement.realizedPnl(),
                    profitRate, "MANUAL_CLOSE", "策略人工平仓", false, record.getTargetQuantity());
            } else {
                synchronized (runtime) {
                    if (runtime.state != null && Objects.equals(runtime.state.getPositionCycleKey(), record.getPositionCycleKey())) {
                        runtime.state.setStatus("EXIT_PENDING");
                        runtime.state.setPendingAction("MANUAL_CLOSE");
                        runtime.state.setPendingOrderId(result.orderId());
                        runtime.state.setPendingClientOrderId(result.clientOrderId());
                        runtime.state.setPendingOrderTime(System.currentTimeMillis());
                        runtime.state.setOtherRecoveryRequired(true);
                        runtime.state.setOtherUnsafeRecovery(true);
                        runtime.state.setRecoveryRequired(true);
                        runtime.state.setUnsafeRecovery(true);
                        stateService.save(runtime.state);
                        stateService.updateOtherRecoveryState(runtime.state.getId(), true, true);
                    }
                }
            }
            log.info("策略人工平仓命令已提交 instanceId={} executionRecordId={} symbol={} status={} orderId={}",
                runtime.instance.getId(), record.getId(), runtime.symbol.getSymbol(), result.status(), result.orderId());
        } catch (RuntimeException ex) {
            QuantExecutionRecord latest = executionRecordService.findById(record.getId());
            boolean failedBeforeDispatch = latest != null && "RESERVED".equalsIgnoreCase(latest.getExecutionStatus())
                && executionRecordService.failReservedManualClose(latest, claimToken,
                    "人工平仓派发前核验失败，命令未发送: " + ex.getClass().getSimpleName());
            synchronized (runtime) {
                if (!runtime.isClosed() && runtime.state != null
                    && Objects.equals(runtime.state.getPositionCycleKey(), record.getPositionCycleKey())
                    && Objects.equals(runtime.state.getPendingIdempotencyKey(), record.getIdempotencyKey())) {
                    if (latest != null && "FAILED".equalsIgnoreCase(latest.getExecutionStatus())) {
                        boolean requirePositionReconciliation = failedBeforeDispatch
                            && !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
                        runtime.state.setStatus("OPEN");
                        StrategyRuntimeExecutionState.clearPending(runtime.state);
                        runtime.state.setOtherRecoveryRequired(requirePositionReconciliation);
                        runtime.state.setOtherUnsafeRecovery(requirePositionReconciliation);
                        runtime.state.setRecoveryRequired(requirePositionReconciliation
                            || Boolean.TRUE.equals(runtime.state.getProtectionRecoveryRequired()));
                        runtime.state.setUnsafeRecovery(requirePositionReconciliation
                            || Boolean.TRUE.equals(runtime.state.getProtectionUnsafeRecovery()));
                        stateService.save(runtime.state);
                        stateService.updateOtherRecoveryState(runtime.state.getId(), requirePositionReconciliation,
                            requirePositionReconciliation);
                    } else if (latest != null && !"RESERVED".equalsIgnoreCase(latest.getExecutionStatus())) {
                        runtime.state.setStatus("EXIT_PENDING");
                        runtime.state.setPendingAction("MANUAL_CLOSE");
                        runtime.state.setPendingOrderId(latest.getExchangeOrderId());
                        runtime.state.setPendingClientOrderId(latest.getClientOrderId());
                        runtime.state.setOtherRecoveryRequired(true);
                        runtime.state.setOtherUnsafeRecovery(true);
                        runtime.state.setRecoveryRequired(true);
                        runtime.state.setUnsafeRecovery(true);
                        stateService.save(runtime.state);
                        stateService.updateOtherRecoveryState(runtime.state.getId(), true, true);
                    }
                }
            }
            log.error("策略人工平仓执行等待恢复 instanceId={} executionRecordId={} symbol={}",
                runtime.instance.getId(), record.getId(), runtime.symbol.getSymbol(), ex);
        } finally {
            renewing.set(false);
            boolean interrupted = false;
            for (;;) {
                try {
                    heartbeat.join();
                    break;
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            synchronized (runtime) {
                runtime.finishExit();
            }
            callbacks.reconcile(runtime);
        }
    }

    /**
     * 统一记录开平仓判断结果，日志写入失败不得改变交易决策结果。
     */
    private void recordTradeDecision(ActiveRuntime runtime, StrategyContext context, String operation, String direction, BigDecimal quantity, BigDecimal margin,
    String executionKey, String status, String reasonCode, String reason, ExecutionResult result, boolean paperFill) {
        if (decisionLogs == null) {
            return;
        }
        try {
            String logReason = org.dromara.quant.decision.TradeDecisionLogSupport.withPlannedQuantityAndNotional(reason, operation, quantity,
                context == null ? null : context.currentPrice());
            decisionLogs.record(runtimeTelemetryService.decisionSnapshot(runtime, context).eventKey(org.dromara.quant.decision.TradeDecisionLogRepository.executionKey(runtime.credential.getId(),
 executionKey)).recordType("EXECUTION").operation(operation).direction(direction).quantity(quantity).margin(margin).status(paperFill ? "FILLED" : status).reasonCode(reasonCode).reason(logReason).idempotencyKey(executionKey).orderId(result == null ? null : result.orderId()).clientOrderId(result == null ? null : result.clientOrderId()).tradeTime(paperFill ? Instant.now() : null).build());
            runtime.decision.resetDecisionLogCursor();
        } catch (RuntimeException ignored) { /* 日志不能影响交易。 */ }
    }

    /**
     * 根据当前持仓和实时价格计算退出信号。
     */
    public void evaluateExit(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context) {
        evaluateExit(callbacks, runtime, context, false, null);
    }

    public void evaluateExit(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context, StrategySlopeEvaluation slope) {
        evaluateExit(callbacks, runtime, context, false, slope);
    }

    public void evaluateExit(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context, boolean forceHardStop) {
        evaluateExit(callbacks, runtime, context, forceHardStop, null);
    }

    public void evaluateExit(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context, boolean forceHardStop,
                              StrategySlopeEvaluation slope) {
        synchronized (runtime) {
            List<ExitSignal> evaluated = forceHardStop
                ? List.of(new ExitSignal("HARD_STOP_LOSS", BigDecimal.ONE, "硬止损超过 5 秒仍未确认生效，按未保护持仓执行紧急退出",
                    false, "HARD_STOP", ExitSignal.QuantityBase.CURRENT))
                : protectionService.protectionExits(runtime, context);
            if (runtime.position == null || evaluated.isEmpty()) {
                return;
            }
            if (runtime.plugin instanceof org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy
                && runtime.state != null && !StrategyRuntimePositionService.isExternalPosition(runtime, runtime.position)
                && (!runtime.hasPendingAction() || "FIRST_TAKE_PROFIT".equals(runtime.state.getPendingAction()))
                && !evaluated.getFirst().markFirstTakeProfitTriggered()
                && evaluated.getFirst().quantityRate().compareTo(BigDecimal.ONE) >= 0) {
                protectionService.recordFullExit(runtime, evaluated.getFirst(), context.eventTime());
            }
            if (runtime.hasPendingAction() || runtime.isExitCoordinating()) {
                return;
            }
            if (!forceHardStop && runtime.market.crossover() != null && !evaluated.getFirst().markFirstTakeProfitTriggered()) {
                // 撤单核实暂未完成或平仓部分成交后，价格反弹也不能撤销已触发的全平意图。
                protectionService.recordFullExit(runtime, evaluated.getFirst(), context.eventTime());
            }
            if (!runtime.tryBeginExit()) {
                return;
            }
            boolean hardStopExit = "HARD_STOP_LOSS".equals(evaluated.getFirst().type());
            if (hardStopExit) {
                log.warn("本地硬止损镜像触发 instanceId={} credentialId={} symbol={} direction={} currentPrice={} eventTime={} detectedAt={} reason={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                    context.direction(), context.currentPrice(), context.eventTime(), Instant.now(), evaluated.getFirst().reason());
            }
            String cycle = runtime.state == null ? null : runtime.state.getPositionCycleKey();
            runtime.publishExitTask(callbacks.executor().submit(() -> {
                var finished = new java.util.concurrent.CountDownLatch(1);
                AtomicBoolean leaseHeld = new AtomicBoolean(true);
                Thread heartbeat = Thread.ofVirtual().name("quant-exit-lease").start(() -> {
                    try {
                        while (!finished.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                            if (!leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
                                leaseHeld.set(false);
                                break;
                            }
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } catch (RuntimeException ex) {
                        leaseHeld.set(false);
                    }
                });
                try {
                    if (!"PAPER".equalsIgnoreCase(runtime.credential.getRunMode()) && evaluated.getFirst().exchangeProtectionType() != null
                        && !"HARD_STOP_LOSS".equals(evaluated.getFirst().type())) {
                        Thread.sleep(Math.max(0, properties.getProtection().getConfirmationWaitMillis()));
                    }
                    java.util.concurrent.Future<?> inFlightProtection = runtime.protection.currentTask();
                    // 紧急整仓退出不等待保护同步任务；进入本路径前已确认保护同步不在执行中，或由明确触发/拒绝事实接管。
                    if (inFlightProtection != null && !forceHardStop) {
                        try {
                            inFlightProtection.get(Math.max(1, properties.getProtection().getSyncWaitMillis()), java.util.concurrent.TimeUnit.MILLISECONDS);
                        } catch (java.util.concurrent.ExecutionException ex) { /* 失败事实由保护任务记录，兜底继续精确核验。 */ } catch (java.util.concurrent.TimeoutException ex) {
                            // 请求可能仍在交易所执行；不能取消任务后假定未发送，也不能并发补平。
                            throw new IllegalStateException("在途保护任务超时，释放退出协调并等待精确对账", ex);
                        }
                    }
                    synchronized (runtime) {
                        if (runtime.isClosed() || runtime.state == null || !Objects.equals(cycle, runtime.state.getPositionCycleKey()) || runtime.hasPendingAction() || runtime.position == null) {
                            return;
                        }
                    }
                    if (!leaseHeld.get() || !leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
                        return;
                    }
                    // 触发事实已经锁定；确认窗口中即便价格反弹仍完成该保护意图，不追用旧信号开仓。
                    executeProtectedExit(callbacks, runtime, context, leaseHeld, evaluated.getFirst(), slope);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (TradingReconciliationService.SnapshotSupersededException ex) {
                    String pendingAction = null;
                    Long pendingOrderId = null;
                    synchronized (runtime) {
                        if (!runtime.isClosed() && runtime.state != null) {
                            runtime.state.setOtherRecoveryRequired(true);
                            runtime.state.setRecoveryRequired(true);
                            stateService.save(runtime.state);
                            stateService.updateOtherRecoveryState(runtime.state.getId(), true,
                                Boolean.TRUE.equals(runtime.state.getOtherUnsafeRecovery()));
                            pendingAction = runtime.state.getPendingAction();
                            pendingOrderId = runtime.state.getPendingOrderId();
                        }
                    }
                    // 平仓请求可能已经提交；保留待确认动作，交由 finally 中的对账恢复，绝不直接重发。
                    log.warn("本地保护兜底持仓快照已被私有流新事实取代，保留待确认动作并等待对账 instanceId={} credentialId={} symbol={} pendingAction={} pendingOrderId={} message={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), pendingAction, pendingOrderId, ex.getMessage());
                } catch (RuntimeException ex) {
                    synchronized (runtime) {
                        if (!runtime.isClosed() && runtime.state != null) {
                            runtime.state.setOtherRecoveryRequired(true);
                            runtime.state.setRecoveryRequired(true);
                            // 普通订单结果未知由执行路径保留 unsafe；等待保护核实或明确未发送的失败不能否定持仓归属。
                            stateService.save(runtime.state);
                            stateService.updateOtherRecoveryState(runtime.state.getId(), true,
                                Boolean.TRUE.equals(runtime.state.getOtherUnsafeRecovery()));
                        }
                    }
                    log.error("本地保护兜底等待恢复 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex);
                } finally {
                    finished.countDown();
                    // 唤醒休眠的心跳，不中断进行中的 JDBC 操作。
                    boolean interrupted = false;
                    for (; ; ) {
                        try {
                            heartbeat.join();
                            break;
                        } catch (InterruptedException ex) {
                            interrupted = true;
                        }
                    }
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    synchronized (runtime) {
                        if (runtime.position != null && runtime.state != null && Objects.equals(cycle, runtime.state.getPositionCycleKey())) {
                            if (runtime.exitWindowHigh() != null) {
                                positionService.updateRuntimeExtrema(callbacks, runtime, runtime.exitWindowHigh());
                            }
                            if (runtime.exitWindowLow() != null) {
                                positionService.updateRuntimeExtrema(callbacks, runtime, runtime.exitWindowLow());
                            }
                        }
                        runtime.clearExitWindow();
                        runtime.finishExit();
                        if (!runtime.isClosed() && runtime.position != null && !runtime.hasPendingAction()) {
                            protectionService.requestProtectionSync(callbacks, runtime, true);
                        }
                    }
                    callbacks.reconcile(runtime);
                }
            }));
        }
    }

    /**
     * 在持仓租约和新鲜账户事实有效时提交保护退出。
     */
    private void executeProtectedExit(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context, AtomicBoolean leaseHeld, ExitSignal exit,
                                     StrategySlopeEvaluation slope) {
        if (exit == null || runtime.position == null || runtime.hasPendingAction()) {
            return;
        }
        if (runtime.market.crossover() != null && exit.markFirstTakeProfitTriggered()) {
            synchronized (runtime) {
                // 确认等待期间出现全平信号时，直接按全平流程核实全部保护单。
                ExitSignal full = protectionService.confirmedFullExit(runtime, contextService.frozenParams(runtime));
                if (full != null) {
                    exit = full;
                    context = contextService.recoveryContext(runtime);
                    if (context == null) {
                        return;
                    }
                }
            }
        }
        if (exit.markFirstTakeProfitTriggered() && runtime.state != null
            && runtime.state.getFirstTakeProfitTargetQty() != null
            && runtime.state.getFirstTakeProfitTargetQty().signum() == 0) {
            return;
        }
        // 部分退出不能与仍在挂载的快照保护并行，否则撤掉旧条件单后可能被异步重新挂回。
        if (exit.quantityRate() != null && exit.quantityRate().compareTo(BigDecimal.ONE) < 0 && runtime.protection.isSyncing()) {
            return;
        }
        if (exit.markFirstTakeProfitTriggered() && runtime.state != null && runtime.state.getFirstTakeProfitTargetQty() != null
            && runtime.protectionRule != null
            && org.dromara.quant.exchange.QuantityNormalizer.executablePartialCloseQuantity(
                PositionProtectionState.remainingFirstProfit(runtime.state), runtime.position.getQuantity(), runtime.protectionRule).signum() == 0) {
            // Do not cancel an active protection merely to discover an unexecutable partial target.
            return;
        }
        if (handleExchangeProtectedExit(callbacks, runtime, context, exit)) {
            return;
        }
        BigDecimal rate = exit.quantityRate() == null ? BigDecimal.ONE : exit.quantityRate().min(BigDecimal.ONE).max(BigDecimal.ZERO);
        // FIXED: 首次止盈按初始总仓位比例计算；其它退出按当前仓位。
        BigDecimal baseQty;
        if (exit.quantityBase() == ExitSignal.QuantityBase.INITIAL && runtime.state != null && runtime.state.getInitialPositionQty() != null && runtime.state.getInitialPositionQty().signum() > 0) {
            baseQty = runtime.state.getInitialPositionQty();
        } else {
            baseQty = runtime.position.getQuantity();
        }
        BigDecimal quantity = exit.markFirstTakeProfitTriggered() && runtime.state.getFirstTakeProfitTargetQty() != null ?
         PositionProtectionState.remainingFirstProfit(runtime.state).min(runtime.position.getQuantity()) : baseQty.multiply(rate).min(runtime.position.getQuantity()).setScale(16
         , RoundingMode.DOWN);
        if (quantity.signum() <= 0) {
            return;
        }
        if (runtime.protectionRule != null) {
            quantity = exit.markFirstTakeProfitTriggered()
                ? org.dromara.quant.exchange.QuantityNormalizer.executablePartialCloseQuantity(quantity, runtime.position.getQuantity(), runtime.protectionRule)
                : org.dromara.quant.exchange.QuantityNormalizer.quantity(quantity, runtime.protectionRule, "MARKET");
            if (quantity.signum() == 0) {
                return;
            }
        }
        String direction = runtime.position.getPositionSide();
        String side = "SHORT".equalsIgnoreCase(direction) ? "BUY" : "SELL";
        Instant klineOpenTime = context.klineOpenTime() == null ? Instant.ofEpochMilli(System.currentTimeMillis()) : context.klineOpenTime();
        String idempotencyKey = nextExitAttemptKey(runtime, exit.type(), klineOpenTime);
        if (!leaseHeld.get() || !leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
            throw new IllegalStateException("退出前租约失效，等待恢复");
        }
        QuantStrategyPositionState state;
        synchronized (runtime) {
            // 撤单核实时新到的全平信号需要重新核对整仓委托，不能继续发半仓单。
            if (runtime.market.crossover() != null && exit.markFirstTakeProfitTriggered()
                && protectionService.confirmedFullExit(runtime, contextService.frozenParams(runtime)) != null) {
                return;
            }
            state = pendingStateService.prepareExit(runtime, exit.type(), quantity, klineOpenTime, idempotencyKey);
            runtime.state = state;
        }
        // 先封锁平仓意图所在 K 线，覆盖平仓成交确认与持仓缓存刷新之间的竞态窗口。
        positionSettlementService.blockCloseCandle(runtime, klineOpenTime);
        recordTradeDecision(runtime, context, "CLOSE", direction, quantity, null, idempotencyKey, "REQUESTED", exit.type(), exit.reason(), null, false);
        BigDecimal entryPriceBeforeClose = runtime.position.getEntryPrice();
        String directionBeforeClose = runtime.position.getPositionSide();
        BigDecimal maximumReturnRateBeforeClose = state.getMaximumReturnRate();
        ExecutionResult executionResult = null;
        try {
            executionResult = executionService.closeByRuntime(runtime.credential.getId(), runtime.strategy.getId(), runtime.instance.getId(), runtime.symbol.getSymbol(), side,
             direction, quantity, idempotencyKey, runtime.credential.getCredentialRuntimeVersion(), context.currentPrice(), runtime.position.getId());
            recordTradeDecision(runtime, context, "CLOSE", direction, quantity, null, idempotencyKey, "ACCEPTED", "EXECUTION_RESULT", exit.reason(), executionResult, false);
            state.setPendingOrderId(executionResult.orderId());
            state.setPendingClientOrderId(executionResult.clientOrderId());
            runtime.state = state;
            if ("PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                PaperTradingService.PaperCloseSettlement settlement = paperTradingService.settlePaperExecution(runtime.credential.getId(), idempotencyKey,
                 runtime.position.getId(), quantity, context.currentPrice(), new PaperTradeNotificationContext(runtime.strategy.getId(),
                    runtime.instance.getId(), runtime.state.getPositionCycleKey(), runtime.symbol.getSymbol(), direction,
                    runtime.credential.getRunMode()));
                recordTradeDecision(runtime, context, "CLOSE", direction, quantity, null, idempotencyKey, "FILLED", "EXECUTION_RESULT", exit.reason(), executionResult, true);
                runtime.position = settlement.position();
                BigDecimal settledClosePrice = settlement.fillPrice();
                BigDecimal profitRate = StrategyRuntimeCalculations.leveragedReturnRate(runtime, directionBeforeClose, settledClosePrice, entryPriceBeforeClose);
                if (!positionSettlementService.completeConfirmedClose(runtime, klineOpenTime, directionBeforeClose, settlement.closedQuantity(), entryPriceBeforeClose,
                    settledClosePrice, settlement.realizedPnl(), profitRate, exit.type(), exit.reason(),
                    exit.markFirstTakeProfitTriggered(), settlement.closedQuantity())) {
                    return;
                }
            } else {
                BigDecimal previousQuantity = state.getPositionQty();
                QuantPosition refreshed = positionService.loadPosition(runtime.credential, runtime.symbol.getSymbol(), ExchangeCredentialFactory.from(runtime.credential));
                boolean external = StrategyRuntimePositionService.isExternalPosition(runtime, refreshed);
                runtime.position = external ? null : refreshed;
                boolean quantityMismatch = runtime.market.crossover() != null && (previousQuantity == null
                    || previousQuantity.subtract(quantity).compareTo(refreshed == null ? BigDecimal.ZERO : refreshed.getQuantity()) != 0);
                if (external || quantityMismatch || executionResult == null || !"FILLED".equalsIgnoreCase(executionResult.status())) {
                    state.setStatus("EXIT_PENDING");
                    state.setOtherRecoveryRequired(true);
                    state.setOtherUnsafeRecovery(true);
                    state.setRecoveryRequired(true);
                    state.setUnsafeRecovery(true);
                    stateService.save(state);
                    stateService.updateOtherRecoveryState(state.getId(), true, true);
                    return;
                }
                positionSettlementService.blockCloseCandleForExecution(runtime, executionResult, klineOpenTime);
                if (runtime.position == null) {
                    BigDecimal closedQuantity = previousQuantity == null ? BigDecimal.ZERO : previousQuantity;
                    BigDecimal profitRate = closedQuantity.signum() > 0
                        ? StrategyRuntimeCalculations.leveragedReturnRate(runtime, directionBeforeClose, context.currentPrice(), entryPriceBeforeClose) : null;
                    BigDecimal profitAmount = closedQuantity.signum() > 0
                        ? StrategyRuntimeCalculations.calculateProfitAmount(directionBeforeClose, context.currentPrice(), entryPriceBeforeClose, closedQuantity) : null;
                    if (!positionSettlementService.completeConfirmedClose(runtime, klineOpenTime, directionBeforeClose, closedQuantity, entryPriceBeforeClose,
                        context.currentPrice(), profitAmount, profitRate, exit.type(), exit.reason(), false, quantity)) {
                        return;
                    }
                } else if (executionResult == null || !"FILLED".equalsIgnoreCase(executionResult.status()) || previousQuantity == null || runtime.position.getQuantity().compareTo(previousQuantity.subtract(quantity).max(BigDecimal.ZERO)) > 0) {
                    state.setStatus("EXIT_PENDING");
                    state.setOtherRecoveryRequired(true);
                    state.setOtherUnsafeRecovery(true);
                    state.setRecoveryRequired(true);
                    state.setUnsafeRecovery(true);
                    stateService.save(state);
                    stateService.updateOtherRecoveryState(state.getId(), true, true);
                    return;
                } else {
                    BigDecimal closedQuantity = previousQuantity.subtract(runtime.position.getQuantity()).max(BigDecimal.ZERO);
                    BigDecimal profitRate = closedQuantity.signum() > 0
                        ? StrategyRuntimeCalculations.leveragedReturnRate(runtime, directionBeforeClose, context.currentPrice(), entryPriceBeforeClose) : null;
                    BigDecimal profitAmount = closedQuantity.signum() > 0
                        ? StrategyRuntimeCalculations.calculateProfitAmount(directionBeforeClose, context.currentPrice(), entryPriceBeforeClose, closedQuantity) : null;
                    if (!positionSettlementService.completeConfirmedClose(runtime, klineOpenTime, directionBeforeClose, closedQuantity, entryPriceBeforeClose,
                        context.currentPrice(), profitAmount, profitRate, exit.type(), exit.reason(),
                        exit.markFirstTakeProfitTriggered(), quantity)) {
                        return;
                    }
                }
            }
            if (exit.markFirstTakeProfitTriggered() && runtime.state != null && runtime.position != null) {
                runtime.state.setPositionQty(runtime.position.getQuantity());
                runtime.state.setStatus("OPEN");
                stateService.save(runtime.state);
                protectionService.ensureHardStop(callbacks, runtime);
                protectionService.syncPluginProtections(callbacks, runtime, contextService.buildContext(runtime, context.currentPrice(), new ExchangeGateway.MarketEvent("TRADE", runtime.symbol.getSymbol(),
                    runtime.strategySymbol.getIntervalCode(), context.currentPrice(), null, context.eventTime())));
            }
            log.info("实时策略平仓 instanceId={} symbol={} type={} price={} slopePercent={} degrees={} quantity={} maximumReturnRate={} reason={}", runtime.instance.getId(),
                runtime.symbol.getSymbol(), exit.type(), context.currentPrice(),
                slope == null ? null : slope.slopePercent(), slope == null ? null : slope.degrees(), quantity,
                maximumReturnRateBeforeClose == null ? "N/A" : maximumReturnRateBeforeClose.stripTrailingZeros().toPlainString() + "%",
                exit.reason());
            if (runtime.position == null) {
                protectionService.warmEntryProtectionCleanupIfReady(callbacks, runtime);
            }
        } catch (RuntimeException ex) {
            String status = findExecutionStatus(runtime.credential.getId(), idempotencyKey);
            recordTradeDecision(runtime, context, "CLOSE", direction, quantity, null, idempotencyKey, "FAILED".equals(status) ? "FAILED" : "UNKNOWN", "EXECUTION_FAILURE"
                , org.dromara.quant.decision.TradeDecisionLogSupport.safeReason(ex), executionResult, false);
            if (executionResult == null && "FAILED".equals(status)) {
                state.setStatus("OPEN");
                StrategyRuntimeExecutionState.clearPending(state);
                state.setOtherRecoveryRequired(false);
                state.setOtherUnsafeRecovery(false);
                state.setRecoveryRequired(Boolean.TRUE.equals(state.getProtectionRecoveryRequired()));
                state.setUnsafeRecovery(Boolean.TRUE.equals(state.getProtectionUnsafeRecovery()));
            } else {
                state.setStatus("EXIT_PENDING");
                state.setOtherRecoveryRequired(true);
                state.setOtherUnsafeRecovery(!"PAPER".equalsIgnoreCase(runtime.credential.getRunMode()));
                state.setRecoveryRequired(true);
                state.setUnsafeRecovery(!"PAPER".equalsIgnoreCase(runtime.credential.getRunMode()));
            }
            stateService.save(state);
            if (!("FAILED".equals(status) && executionResult == null)) {
                stateService.updateOtherRecoveryState(state.getId(), true,
                    !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode()));
            } else {
                stateService.updateOtherRecoveryState(state.getId(), false, false);
            }
            throw ex;
        }
    }

    /** 只有已明确失败或已终结的部分减仓才生成下一次尝试；未知请求继续沿用原身份核实。 */
    private String nextExitAttemptKey(ActiveRuntime runtime, String action, Instant candle) {
        String base = buildIdempotencyKey(runtime, action, candle);
        QuantExecutionRecord previous = executionRecordService.find(runtime.credential.getId(), base);
        if (previous == null) {
            return base;
        }
        boolean failed = "FAILED".equals(previous.getExecutionStatus());
        boolean terminal = Set.of("CONFIRMED", "RECOVERED").contains(Objects.toString(previous.getExecutionStatus(), ""))
            && Set.of("FILLED", "CANCELED", "EXPIRED", "REJECTED").contains(Objects.toString(previous.getExchangeOrderStatus(), ""));
        // 重试键先随 pending 意图持久化。重启后仍恢复原尝试，不能因为重新生成 UUID 而重发未知请求。
        if (!runtime.hasPendingAction() && (failed || terminal && !Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return base + ":RETRY:" + UUID.randomUUID();
        }
        throw new IllegalStateException("原平仓执行尚未完成恢复核实，禁止生成新的减仓尝试");
    }

    /**
     * 对已经挂载 Binance 条件单的退出信号，本地 MARKET 仅作为 fallback：
     * 保护单仍在交易所工作时不重复平仓；保护单已经触发时先以交易所持仓事实更新本地状态。
     */
    private boolean handleExchangeProtectedExit(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context, ExitSignal exit) {
        boolean live = !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        boolean fullRemainingClose = exit.quantityBase() == ExitSignal.QuantityBase.CURRENT
            && (exit.quantityRate() == null || exit.quantityRate().compareTo(BigDecimal.ONE) >= 0);
        boolean candleExit = fullRemainingClose && runtime.market.crossover() != null;
        if (!live || runtime.position == null || !candleExit && (exit.exchangeProtectionType() == null || exit.exchangeProtectionType().isBlank())) {
            return false;
        }
        runtime.position.setProtectionCycleKey(runtime.state.getPositionCycleKey());
        boolean protectionsQuiesced = fullRemainingClose
            ? protectionOrderService.quiesceCycleProtections(runtime.credential.getId(), runtime.position)
            : protectionOrderService.prepareLocalExit(runtime.credential.getId(), runtime.position, exit.exchangeProtectionType());
        if (!protectionsQuiesced) {
            runtime.state.setProtectionRecoveryRequired(true);
            runtime.state.setRecoveryRequired(true);
            // 全平前必须精确核实本周期所有条件单；任何触发中或未知状态都禁止重复提交减仓。
            stateService.save(runtime.state);
            stateService.updateProtectionRecoveryState(runtime.state.getId(), true,
                Boolean.TRUE.equals(runtime.state.getProtectionUnsafeRecovery()));
            return true;
        }
        BigDecimal firstExecuted = protectionOrderService.firstTakeProfitExecutedQuantity(runtime.credential.getId(), runtime.position);

        QuantPosition before = runtime.position;
        QuantPosition refreshed;
        try {
            refreshed = positionService.loadPosition(runtime.credential, runtime.symbol.getSymbol(), ExchangeCredentialFactory.from(runtime.credential));
        } catch (RuntimeException ex) {
            // 保护单状态与持仓事实都无法确认时绝不盲目再发一笔减仓单，等待 REST/UserData 恢复。
            if (runtime.state != null) {
                runtime.state.setProtectionRecoveryRequired(true);
                runtime.state.setRecoveryRequired(true);
                stateService.save(runtime.state);
                stateService.updateProtectionRecoveryState(runtime.state.getId(), true,
                    Boolean.TRUE.equals(runtime.state.getProtectionUnsafeRecovery()));
            }
            return true;
        }
        if (StrategyRuntimePositionService.isExternalPosition(runtime, refreshed)) {
            runtime.invalidatePositionFacts();
            callbacks.reconcile(runtime);
            return true;
        }
        if (refreshed == null) {
            positionSettlementService.blockCloseCandle(runtime, context.klineOpenTime());
            runtime.position = null;
            positionSettlementService.recordPositionDecrease(runtime, before, before.getQuantity(), "持仓关闭；本地同时满足退出条件：" + exit.reason());
            ProtectionOrderJournalService.ConfirmedProtectionFill fill = protectionOrderService.confirmedFillSince(
                runtime.credential.getId(), before, before.getUpdatedAt(), before.getQuantity());
            if (fill != null) {
                BigDecimal closePrice = fill.averagePrice();
                BigDecimal profitRate = StrategyRuntimeCalculations.leveragedReturnRate(runtime, before.getPositionSide(), closePrice, before.getEntryPrice());
                BigDecimal profitAmount = StrategyRuntimeCalculations.calculateProfitAmount(before.getPositionSide(), closePrice, before.getEntryPrice(), fill.quantity());
                Instant closeKlineOpenTime = StrategyRuntimeCalculations.klineOpenAt(fill.eventTime(), runtime.strategySymbol.getIntervalCode());
                if (!positionSettlementService.completeConfirmedClose(runtime, closeKlineOpenTime, before.getPositionSide(), fill.quantity(),
                    before.getEntryPrice(), closePrice, profitAmount, profitRate, "EXCHANGE_" + exit.type(),
                    "保护子订单实际成交事实已与全部平仓数量匹配：" + exit.reason(), false, BigDecimal.ZERO, fill.orderIds())) {
                    return true;
                }
            } else {
                // 空仓快照只能证明数量归零；没有完整成交事实时必须保留待核实门禁。
                if (runtime.state != null) {
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
                }
                try {
                    runtimeNotificationService.notifyPositionReconciliation(runtime, before, before.getQuantity(), BigDecimal.ZERO,
                        "交易所保护退出后已确认空仓，但未找到数量完全匹配的已验证成交明细");
                } catch (RuntimeException ex) {
                    runtime.position = before;
                    throw ex;
                }
                if (!protectionCleanupService.cancelStaleProtection(runtime)) {
                    return true;
                }
                if (runtime.state != null) {
                    stateService.markClosedPreservingRecovery(runtime.state);
                    runtime.state = stateService.findByInstance(runtime.instance.getId());
                }
            }
            protectionService.warmEntryProtectionCleanupIfReady(callbacks, runtime);
            return true;
        }
        BigDecimal totalFirst = firstExecuted.add(runtime.state.getFirstTakeProfitLocalExecutedQty() == null ? BigDecimal.ZERO :
runtime.state.getFirstTakeProfitLocalExecutedQty());
        if (runtime.state.getInitialPositionQty() != null && refreshed.getQuantity().compareTo(runtime.state.getInitialPositionQty().subtract(totalFirst).max(BigDecimal.ZERO)) > 0) {
            runtime.state.setOtherRecoveryRequired(true);
            runtime.state.setOtherUnsafeRecovery(true);
            runtime.state.setRecoveryRequired(true);
            runtime.state.setUnsafeRecovery(true);
            stateService.save(runtime.state);
            stateService.updateOtherRecoveryState(runtime.state.getId(), true, true);
            return true;
        }
        PositionProtectionState.confirmExchangeFirstProfit(runtime.state, firstExecuted);
        stateService.save(runtime.state);
        if (before.getQuantity() != null && refreshed.getQuantity() != null && refreshed.getQuantity().compareTo(before.getQuantity()) < 0) {
            BigDecimal closedQty = before.getQuantity().subtract(refreshed.getQuantity());
            positionSettlementService.recordPositionDecrease(runtime, before, closedQty, "保护条件单已确认成交，按剩余目标补平");
            ProtectionOrderJournalService.ConfirmedProtectionFill fill = protectionOrderService.confirmedFillSince(
                runtime.credential.getId(), before, before.getUpdatedAt(), closedQty);
            if (fill != null) {
                BigDecimal closePrice = fill.averagePrice();
                BigDecimal profitRate = StrategyRuntimeCalculations.leveragedReturnRate(runtime, before.getPositionSide(), closePrice, before.getEntryPrice());
                BigDecimal profitAmount = StrategyRuntimeCalculations.calculateProfitAmount(before.getPositionSide(), closePrice, before.getEntryPrice(), fill.quantity());
                Instant closeKlineOpenTime = StrategyRuntimeCalculations.klineOpenAt(fill.eventTime(), runtime.strategySymbol.getIntervalCode());
                runtime.position = refreshed;
                if (!positionSettlementService.completeConfirmedClose(runtime, closeKlineOpenTime, before.getPositionSide(), fill.quantity(),
                    before.getEntryPrice(), closePrice, profitAmount, profitRate, "EXCHANGE_" + exit.type(),
                    "保护子订单实际成交事实已与本次减仓数量匹配：" + exit.reason(), false, BigDecimal.ZERO, fill.orderIds())) {
                    return true;
                }
            }
        }
        if (before.getQuantity() != null && refreshed.getQuantity() != null && refreshed.getQuantity().compareTo(before.getQuantity()) > 0) {
            // 出现外部加仓/事实异常时不按旧数量继续 fallback，交给恢复链路处理。
            runtime.position = refreshed;
            if (runtime.state != null) {
                runtime.state.setOtherRecoveryRequired(true);
                runtime.state.setRecoveryRequired(true);
                stateService.save(runtime.state);
                stateService.updateOtherRecoveryState(runtime.state.getId(), true,
                    Boolean.TRUE.equals(runtime.state.getOtherUnsafeRecovery()));
            }
            return true;
        }
        runtime.position = refreshed;
        runtime.position.setProtectionCycleKey(runtime.state.getPositionCycleKey());
        runtime.state.setPositionQty(refreshed.getQuantity());
        if (exit.markFirstTakeProfitTriggered() && Boolean.TRUE.equals(runtime.state.getFirstTakeProfitTriggered())) {
            return true;
        }
        return false;
    }
    public void dispatchOpen(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context,
                      StrategySlopeEvaluation decisionSlope, EntrySignal signal, BigDecimal quantity,
                      BigDecimal margin, int leverage, BigDecimal openRatio, boolean paper) {
        String direction = signal.direction().name();
        String side = signal.direction() == EntrySignal.Direction.LONG ? "BUY" : "SELL";
        PreparedSingleOpen prepared = prepareSingleOpen(runtime, context, signal, quantity, margin);
        QuantStrategyPositionState state = prepared.state();
        String idempotencyKey = prepared.key();
        boolean marginReserved = false;
        ExecutionResult executionResult = null;
        try {
            if (paper) {
                paperTradingService.reserveMargin(runtime.credential.getId(), margin);
                marginReserved = true;
            }
            executionResult = executionService.openByRuntime(runtime.credential.getId(), runtime.strategy.getId(), runtime.instance.getId(), runtime.symbol.getSymbol(), side,
             null, quantity, context.currentPrice(), leverage, StrategyRuntimeCalculations.effectiveMarginMode(runtime), idempotencyKey, context.eventTime(),
             runtime.credential.getCredentialRuntimeVersion());
            recordTradeDecision(runtime, context, "OPEN", direction, quantity, margin, idempotencyKey, "ACCEPTED", "EXECUTION_RESULT", signal.reason(), executionResult,
             false);
            runtime.entryRetryGate.reset();
            entryGuardService.bindOrder(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.klineOpenTime(), executionResult.orderId());
            state.setPendingOrderId(executionResult.orderId());
            state.setPendingClientOrderId(executionResult.clientOrderId());
            runtime.state = state;
            runtime.instance.setLastSignalAt(LocalDateTime.now());
            instanceMapper.updateById(runtime.instance);
            if (paper) {
                runtime.position = paperTradingService.recordOpenFill(runtime.credential.getId(), idempotencyKey, runtime.symbol.getSymbol(), direction, quantity,
                 context.currentPrice(), leverage, new PaperTradeNotificationContext(runtime.strategy.getId(), runtime.instance.getId(),
                     runtime.state.getPositionCycleKey(), runtime.symbol.getSymbol(), direction, runtime.credential.getRunMode()));
                recordTradeDecision(runtime, context, "OPEN", direction, quantity, margin, idempotencyKey, "FILLED", "EXECUTION_RESULT", signal.reason(), executionResult,
                 true);
            } else {
                runtime.position = positionService.loadPosition(runtime.credential, runtime.symbol.getSymbol(), ExchangeCredentialFactory.from(runtime.credential));
            }
            if (runtime.position == null) {
                state.setOtherRecoveryRequired(true);
                state.setOtherUnsafeRecovery(!paper);
                state.setRecoveryRequired(true);
                state.setUnsafeRecovery(!paper);
                stateService.save(state);
                stateService.updateOtherRecoveryState(state.getId(), true, !paper);
                return;
            }
            // 查单超时也不能把暂未核实的同交易对仓位交给保护线程。
            QuantPosition observed = runtime.position;
            if (runtime.plugin instanceof org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy && !paper) {
                runtime.position = null;
            } else {
                state.setPositionId(observed.getId());
                state.setPositionQty(observed.getQuantity());
                state.setEntryPrice(observed.getEntryPrice());
                state.setInitialPositionQty(observed.getQuantity());
            }
            ExchangeGateway.OrderSnapshot filledOpen = null;
            if (!paper) {
                filledOpen = gateway.queryOrder(ExchangeCredentialFactory.from(runtime.credential), runtime.symbol.getSymbol(), executionResult.orderId(),
                 executionResult.clientOrderId());
                // 主动查询取得的订单事实也必须入日志，不能只依赖私有流或异常恢复补记成交。
                if (decisionLogs != null && filledOpen != null) {
                    decisionLogs.order(runtime.credential.getId(), filledOpen);
                }
                if (filledOpen == null || !"FILLED".equalsIgnoreCase(filledOpen.status())
                    || !StrategyPendingOrderFacts.matchesConfirmedOpenOrder(filledOpen, runtime.symbol.getSymbol(), direction, executionResult.orderId(), executionResult.clientOrderId())
                    || filledOpen.executedQuantity() == null || filledOpen.executedQuantity().signum() <= 0
                    || observed.getQuantity().compareTo(filledOpen.executedQuantity()) > 0
                    || runtime.plugin instanceof org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy && observed.getQuantity().compareTo(filledOpen.executedQuantity()) < 0
                    || !direction.equalsIgnoreCase(observed.getPositionSide())) {
                    state.setOtherRecoveryRequired(true);
                    state.setOtherUnsafeRecovery(true);
                    state.setRecoveryRequired(true);
                    state.setUnsafeRecovery(true);
                    stateService.save(state);
                    stateService.updateOtherRecoveryState(state.getId(), true, true);
                    return;
                }
                if (runtime.plugin instanceof org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy) {
                    runtime.position = observed;
                    state.setPositionId(observed.getId());
                    state.setPositionQty(observed.getQuantity());
                    state.setEntryPrice(observed.getEntryPrice());
                }
                state.setInitialPositionQty(filledOpen.executedQuantity());
            }
            state.setInitialMargin(runtime.position.getMargin());
            protectionService.freezeFilledProtection(runtime);
            StrategyRuntimeExecutionState.freezeOrderEntryPrice(state, filledOpen);
            Instant openTime = paper ? Instant.now() : filledOpen == null ? null : filledOpen.updateTime();
            if (openTime == null) {
                // Exact fill identity is confirmed, but no exchange timestamp: use confirmation time as
                // a conservative lower bound for post-open price samples, never reservation time.
                openTime = Instant.now().plusMillis(paper ? 0L : gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
            }
            state.setStatus("OPEN");
            if (openTime != null) {
                state.setOpenedAt(LocalDateTime.ofInstant(openTime, ZoneId.of("Asia/Shanghai")));
            }
            // 新开仓的交易所保护尚未确认前，持久化恢复阻断；本地镜像仍立即运行。
            // 只有硬止损和动态保护目标整轮确认成功后，保护同步任务才会解除该阻断。
            state.setProtectionRecoveryRequired(true);
            state.setRecoveryRequired(true);
            runtime.protection.setDegraded(true);
            runtime.state = state;
            BigDecimal confirmedEntry = state.getEntryPrice();
            StrategyContext openedContext = contextService.buildContext(runtime, confirmedEntry, new ExchangeGateway.MarketEvent("TRADE", runtime.symbol.getSymbol(),
            runtime.strategySymbol.getIntervalCode(), confirmedEntry, null, openTime));
            ConfirmedOpenExecution confirmedOpen = StrategyRuntimeExecutionState.createConfirmedOpenExecution(runtime, idempotencyKey, paper ? null : filledOpen, openTime);
            StrategyOpenNotification openNotification = paper ? null
                : protectionService.openNotificationSnapshot(confirmedOpen, runtime, leverage, openRatio, signal.reason(), openedContext);
            if (openNotification != null) {
                runtimeNotificationService.appendOpenNotificationSnapshot(state, openNotification);
            }
            StrategyRuntimeExecutionState.clearPending(state);
            try (var timing = org.dromara.quant.runtime.telemetry.SingleOpenCommitTelemetry.begin(
                paper ? null : runtime.credential.getRunMode(), state,
                filledOpen == null ? null : filledOpen.clientOrderId(), filledOpen == null ? null : filledOpen.orderId())) {
                stateService.save(state);
            }
            stateService.updateProtectionRecoveryState(state.getId(), true,
                Boolean.TRUE.equals(state.getProtectionUnsafeRecovery()));
            if (openNotification != null) {
                runtimeNotificationService.notifyOpenSafely(openNotification, runtime);
            }
            log.info("******实时策略开仓 instanceId={} symbol={} direction={} price={} slopePercent={} degrees={} quantity={} reason={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), direction, context.currentPrice(),
                decisionSlope == null ? null : decisionSlope.slopePercent(),
                decisionSlope == null ? null : decisionSlope.degrees(), quantity, signal.reason());
            if (StrategyRuntimeContextService.positionLifecyclePolicy(runtime.plugin).evaluateExitAfterOpen()) {
                evaluateExit(callbacks, runtime, openedContext, decisionSlope);
            }
            if (!runtime.isExitCoordinating()) {
                protectionService.syncPluginProtections(callbacks, runtime, openedContext);   // 内部会 requestProtectionSync(runtime, true)
            }
        } catch (RuntimeException ex) {
            String status = findExecutionStatus(runtime.credential.getId(), idempotencyKey);
            if (executionResult != null && executionResult.accepted()) {
                state.setOtherRecoveryRequired(true);
                state.setOtherUnsafeRecovery(!paper);
                state.setRecoveryRequired(true);
                state.setUnsafeRecovery(!paper);
                stateService.save(state);
                stateService.updateOtherRecoveryState(state.getId(), true, !paper);
            } else if ("FAILED".equals(status)) {
                entryGuardService.release(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.klineOpenTime());
                if (paper && marginReserved) {
                    paperTradingService.refundFailedOpenMargin(runtime.credential.getId(), idempotencyKey, margin);
                }
                stateService.markClosedClearingOtherRecovery(state);
                boolean waitForChange = ex instanceof OpenCapacityService.CapacityBlockedException blocked && blocked.waitForCapacityChange();
                runtime.entryRetryGate.failed(System.currentTimeMillis(), waitForChange);
                if (ex instanceof LiveTradingGate.LiveTradingBlockedException || ex instanceof org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException) {
                    notificationService.notifyLiveBlocked(runtime.credential.getId(), runtime.symbol.getSymbol(), ex.getMessage());
                }
            } else {
                state.setOtherRecoveryRequired(true);
                state.setOtherUnsafeRecovery(!paper);
                state.setRecoveryRequired(true);
                state.setUnsafeRecovery(!paper);
                stateService.save(state);
                stateService.updateOtherRecoveryState(state.getId(), true, !paper);
            }
            String reason = ex instanceof ExchangeTradingPort.ExchangeRequestException || ex instanceof OpenCapacityService.CapacityBlockedException ? ex.getMessage() :
             ex.getClass().getSimpleName();
            runtime.instance.setLastError(reason);
            instanceMapper.updateById(runtime.instance);
            recordTradeDecision(runtime, context, "OPEN", direction, quantity, margin, idempotencyKey, "FAILED".equals(status) ? "FAILED" : "UNKNOWN", "EXECUTION_FAILURE"
 , org.dromara.quant.decision.TradeDecisionLogSupport.safeReason(ex), executionResult, false);
            log.warn("策略开仓执行未完成，保留行情连接 instanceId={} symbol={} executionStatus={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), status, reason);
            if (!"FAILED".equals(status)) {
                callbacks.reconcile(runtime);
            }
        }
    }

    private record PreparedSingleOpen(QuantStrategyPositionState state, String key) {}

    private PreparedSingleOpen prepareSingleOpen(ActiveRuntime runtime, StrategyContext context, EntrySignal signal,
                                                BigDecimal quantity, BigDecimal margin) {
        String direction = signal.direction().name();
        String idempotencyKey = buildIdempotencyKey(runtime, "OPEN", context.klineOpenTime());
        QuantExecutionRecord previousAttempt = executionRecordService.find(runtime.credential.getId(), idempotencyKey);
        if (previousAttempt != null && "FAILED".equals(previousAttempt.getExecutionStatus())) {
            idempotencyKey += ":" + UUID.randomUUID();
        }
        QuantStrategyPositionState state;
        try {
            state = pendingStateService.prepareOpen(runtime, direction, quantity, context.currentPrice(), context.klineOpenTime(),
                idempotencyKey, () -> contextService.resolveHardStopRatio(runtime));
        } catch (RuntimeException ex) {
            recordTradeDecision(runtime, context, "OPEN", signal.direction().name(), quantity, margin, idempotencyKey, "FAILED", "PENDING_STATE_FAILED",
                org.dromara.quant.decision.TradeDecisionLogSupport.safeReason(ex), null, false);
            entryGuardService.release(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.klineOpenTime());
            throw ex;
        }
        runtime.state = state;
        recordTradeDecision(runtime, context, "OPEN", direction, quantity, margin, idempotencyKey, "REQUESTED",
            runtime.market.crossover() == null ? "SLOPE_ENTRY" : "MA_CROSS_ENTRY", signal.reason(), null, false);
        return new PreparedSingleOpen(state, idempotencyKey);
    }

    /** Reservation already persisted by the same entry gate. Worker sends outside the market lock; exact recovery owns fills. */
    public Runnable prepareDeferredSingleOpen(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context,
                                               EntrySignal signal, BigDecimal quantity, BigDecimal margin, int leverage) {
        return prepareDeferredSingleOpen(callbacks, runtime, context, signal, quantity, margin, leverage, null);
    }

    public Runnable prepareDeferredSingleOpen(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context,
                                               EntrySignal signal, BigDecimal quantity, BigDecimal margin, int leverage,
                                               java.util.function.Supplier<StrategyContext> latestLevel) {
        PreparedSingleOpen prepared = prepareSingleOpen(runtime, context, signal, quantity, margin);
        var state = prepared.state();
        String key = prepared.key();
        String cycle = state.getPositionCycleKey();
        Long credentialId = runtime.credential.getId(), instanceId = runtime.instance.getId(), strategyId = runtime.strategy.getId();
        Long version = runtime.credential.getCredentialRuntimeVersion();
        String symbol = runtime.symbol.getSymbol(), marginMode = StrategyRuntimeCalculations.effectiveMarginMode(runtime);
        String runMode = runtime.credential.getRunMode();
        String direction = signal.direction().name(), side = signal.direction() == EntrySignal.Direction.LONG ? "BUY" : "SELL";
        long epoch = runtime.leaseSnapshot() == null ? 0L : runtime.leaseSnapshot().epoch();
        var crossoverWindow = runtime.market.crossover();
        Long crossoverRevision = crossoverWindow == null ? null : crossoverWindow.entryRevision();
        return () -> {
            ExecutionResult result = null;
            StrategyContext dispatchContext = context;
            try {
                // Read the exchange clock once, outside the market monitor. The order fence never performs REST.
                final long exchangeOffsetMillis = gateway.exchangeTimeOffsetMillis(runMode);
                // Only crossover entries need an edge-generation fence. Level entries retain their existing revalidation.
                java.util.function.BooleanSupplier dispatchApproval = crossoverWindow == null ? null : () -> {
                    synchronized (runtime) {
                        var lease = runtime.leaseSnapshot();
                        return samePendingOpen(runtime, state, key, cycle)
                            && !runtime.isClosed() && runtime.isRuntimeEnabled() && !runtime.isProtectionOnly()
                            && runtime.position == null && runtime.isPositionFactsReady()
                            && Objects.equals(version, runtime.credential.getCredentialRuntimeVersion())
                            && Objects.equals(credentialId, runtime.credential.getId())
                            && Objects.equals(runMode, runtime.credential.getRunMode())
                            && lease != null && lease.isValid() && lease.epoch() == epoch
                            && runtime.decision.isMarketReadyForDecision()
                            && Objects.equals(runtime.market.currentKlineOpen(), context.klineOpenTime())
                            && runtime.market.inCurrentCandle(Instant.now().plusMillis(exchangeOffsetMillis))
                            && runtime.market.crossover() == crossoverWindow
                            && crossoverWindow.entryRevision() == crossoverRevision
                            && crossoverWindow.entryStillApproved(signal.direction());
                    }
                };
                synchronized (runtime) {
                    if (!samePendingOpen(runtime, state, key, cycle)) return;
                    var lease = runtime.leaseSnapshot();
                    if (runtime.isClosed() || !runtime.isRuntimeEnabled() || runtime.isProtectionOnly() || runtime.position != null
                        || !runtime.isPositionFactsReady() || !Objects.equals(version, runtime.credential.getCredentialRuntimeVersion())
                        || !Objects.equals(credentialId, runtime.credential.getId()) || !Objects.equals(runMode, runtime.credential.getRunMode())
                        || lease == null || !lease.isValid() || lease.epoch() != epoch
                        || !runtime.decision.isMarketReadyForDecision()
                        || !Objects.equals(runtime.market.currentKlineOpen(), context.klineOpenTime())
                        || crossoverRevision != null && (runtime.market.crossover() != crossoverWindow
                            || runtime.market.crossover().entryRevision() != crossoverRevision
                            || !runtime.market.crossover().entryStillApproved(signal.direction())
                            || !runtime.market.inCurrentCandle(Instant.now().plusMillis(exchangeOffsetMillis)))
                        || !org.dromara.quant.market.MarketEventFreshness.isExchangeTimeFresh(context.eventTime(),
                            Instant.now().plusMillis(exchangeOffsetMillis), properties.getMarket().getMaxEventAgeMillis())) {
                        stateService.markClosedClearingOtherRecovery(state);
                        entryGuardService.release(instanceId, credentialId, symbol, context.klineOpenTime());
                        return;
                    }
                    if (latestLevel != null) {
                        try {
                            dispatchContext = latestLevel.get();
                        } catch (RuntimeException ex) {
                            // Validation failed before the execution entrance; no exchange submission was attempted.
                            log.warn("Latest level validation unavailable instanceId={} errorType={}", instanceId, ex.getClass().getSimpleName());
                            dispatchContext = null;
                        }
                        if (dispatchContext == null) {
                            // This worker has not invoked the execution entrance; only the unsent prepared intent is released.
                            stateService.markClosedClearingOtherRecovery(state);
                            entryGuardService.release(instanceId, credentialId, symbol, context.klineOpenTime());
                            return;
                        }
                    }
                }
                result = dispatchApproval == null
                    ? executionService.openByRuntime(credentialId, strategyId, instanceId, symbol, side, null, quantity,
                        dispatchContext.currentPrice(), leverage, marginMode, key, dispatchContext.eventTime(), version)
                    : executionService.openGuardedByRuntime(credentialId, strategyId, instanceId, symbol, side, null, quantity,
                        dispatchContext.currentPrice(), leverage, marginMode, key, dispatchContext.eventTime(), version, dispatchApproval);
                synchronized (runtime) {
                    if (!samePendingOpen(runtime, state, key, cycle)) return;
                    entryGuardService.bindOrder(instanceId, credentialId, symbol, context.klineOpenTime(), result.orderId());
                    state.setPendingOrderId(result.orderId());
                    state.setPendingClientOrderId(result.clientOrderId());
                    stateService.save(state);
                    runtime.entryRetryGate.reset();
                    runtime.instance.setLastSignalAt(LocalDateTime.now());
                    instanceMapper.updateById(runtime.instance);
                    recordTradeDecision(runtime, dispatchContext, "OPEN", direction, quantity,
                        quantity.multiply(dispatchContext.currentPrice()).divide(BigDecimal.valueOf(leverage), 16, RoundingMode.HALF_UP),
                        key, "ACCEPTED", "EXECUTION_RESULT", signal.reason(), result, false);
                }
            } catch (RuntimeException ex) {
                synchronized (runtime) {
                    if (!samePendingOpen(runtime, state, key, cycle)) return;
                    String status = findExecutionStatus(credentialId, key);
                    if ((result == null || !result.accepted()) && "FAILED".equals(status)) {
                        stateService.markClosedClearingOtherRecovery(state);
                        entryGuardService.release(instanceId, credentialId, symbol, context.klineOpenTime());
                        runtime.entryRetryGate.failed(System.currentTimeMillis(),
                            ex instanceof OpenCapacityService.CapacityBlockedException blocked && blocked.waitForCapacityChange());
                        if (ex instanceof LiveTradingGate.LiveTradingBlockedException || ex instanceof OpenCapacityService.CapacityBlockedException) {
                            notificationService.notifyLiveBlocked(credentialId, symbol, ex.getMessage());
                        }
                    } else {
                        positionService.updateOtherRecoveryState(state, true, true);
                        stateService.save(state);
                    }
                    recordTradeDecision(runtime, context, "OPEN", direction, quantity, margin, key,
                        "FAILED".equals(status) ? "FAILED" : "UNKNOWN", "EXECUTION_FAILURE",
                        org.dromara.quant.decision.TradeDecisionLogSupport.safeReason(ex), result, false);
                    log.warn("Deferred single entry requires verified recovery instanceId={} executionStatus={}", instanceId, status);
                }
            } finally {
                // The owning worker clears entryEvaluating before scheduling immediate reconciliation.
                runtime.requestReconciliation();
            }
        };
    }

    private boolean samePendingOpen(ActiveRuntime runtime, QuantStrategyPositionState state, String key, String cycle) {
        return runtime.state == state && "OPEN".equals(state.getPendingAction())
            && Objects.equals(key, state.getPendingIdempotencyKey()) && Objects.equals(cycle, state.getPositionCycleKey());
    }

    private String findExecutionStatus(Long credentialId, String idempotencyKey) {
        var record = executionRecordService.find(credentialId, idempotencyKey);
        return record == null ? "MISSING" : record.getExecutionStatus();
    }
}
