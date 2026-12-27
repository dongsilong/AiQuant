package org.dromara.quant.runtime.recovery;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.decision.spi.StrategyDecisionLogCapability;
import org.dromara.quant.exchange.ExchangeCredentialFactory;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.ExchangeMarketPort;
import org.dromara.quant.execution.ConfirmedOpenExecution;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.execution.spi.VerifiedNativeCloseAllocations;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.notification.PaperTradeNotificationContext;
import org.dromara.quant.notification.StrategyOpenNotification;
import org.dromara.quant.paper.PaperTradingService;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.ProtectionExecutionPendingException;
import org.dromara.quant.protection.ProtectionOrderJournalService;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.reconcile.TradingReconciliationService;
import org.dromara.quant.runtime.coordination.StrategyEntryGuardService;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.execution.StrategyManualCloseProtectionFillService;
import org.dromara.quant.runtime.execution.StrategyRuntimeExecutionState;
import org.dromara.quant.runtime.execution.StrategyRuntimeNotificationService;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.StrategyRuntimeCalculations;
import org.dromara.quant.runtime.internal.StrategyRuntimeCallbacks;
import org.dromara.quant.runtime.market.StrategyRuntimeContextService;
import org.dromara.quant.runtime.position.StrategyRuntimePositionService;
import org.dromara.quant.runtime.position.StrategyRuntimePositionSettlementService;
import org.dromara.quant.runtime.protection.PositionProtectionState;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionCleanupService;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionService;
import org.dromara.quant.runtime.recovery.PendingExecutionSnapshot;
import org.dromara.quant.runtime.recovery.StrategyManualCloseReservationFacts;
import org.dromara.quant.runtime.recovery.StrategyPendingExecutionProofEvaluator;
import org.dromara.quant.runtime.recovery.StrategyPendingOrderFacts;
import org.dromara.quant.runtime.service.StrategyPendingOrderFactsReader;
import org.dromara.quant.runtime.service.StrategyPositionFactsReader;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.*;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

/** 核对交易所订单与持仓事实，恢复未完成的执行。 */
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyRuntimeExecutionRecoveryService {
    private final QuantProperties properties;
    private final QuantStrategyInstanceMapper instanceMapper;
    private final StrategyRuntimePositionSettlementService positionSettlementService;
    private final ExchangeGateway gateway;
    private final TradingReconciliationService reconciliationService;
    private final StrategyPendingOrderFactsReader pendingOrderFactsReader;
    private final StrategyRuntimeLeaseService leaseService;
    private final StrategyEntryGuardService entryGuardService;
    private final StrategyPositionStateService stateService;
    private final StrategyPositionFactsReader positionFactsReader;
    private final StrategyRuntimeExecutionCapability executionService;
    private final StrategyProtectionCapability protectionOrderService;
    private final StrategyRuntimeProtectionCleanupService protectionCleanupService;
    private final StrategyManualCloseProtectionFillService manualCloseProtectionFillService;
    private final PaperTradingService paperTradingService;
    private final ExecutionRecordService executionRecordService;
    private final StrategyRuntimeNotificationService runtimeNotificationService;
    private final StrategyDecisionLogCapability decisionLogs;
    private final StrategyRuntimeProtectionService protectionService;
    private final StrategyRuntimePositionService positionService;
    private final StrategyRuntimeContextService contextService;
    private final StrategyFillAllocationMapper fillAllocationMapper;

    /**
     * 将账户事实刷新请求合并排队，避免每条行情事件都发起 REST 查询。
     */
    public void requestReconciliation(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime) {
        requestReconciliation(callbacks, runtime, false);
    }

    /**
     * 成交私有流事件需要绕过普通对账节流，尽快核实累计成交量并建立/更新硬止损。
     */
    public void requestReconciliation(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, boolean immediate) {
        synchronized (runtime) {
            if (runtime.isClosed()) {
                return;
            }
            if (immediate) {
                runtime.clearReconciliationBackoff();
            } else if (System.currentTimeMillis() < runtime.nextReconcileAt()) {
                return;
            }
            runtime.requestReconciliation();
            if (runtime.isExitCoordinating() || runtime.isEntryEvaluating() && runtime.state != null
                && "OPEN".equals(runtime.state.getPendingAction()) || !runtime.tryBeginReconciliation()) {
                return;
            }
        }
        try {
            callbacks.executor().execute(() -> {
                try {
                    do {
                        runtime.clearReconciliationRequest();
                        reconcilePosition(callbacks, runtime);
                    } while (!runtime.isClosed() && runtime.isReconciliationRequested() && System.currentTimeMillis() >= runtime.nextReconcileAt());
                } finally {
                    runtime.finishReconciliation();
                    if (!runtime.isClosed() && runtime.isReconciliationRequested()) {
                        requestReconciliation(callbacks, runtime);
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            // 提交任务失败时必须释放 in-flight 标志；否则该 Runtime 会永久表现为正在对账。
            // Executor 已关闭时不在这里递归重试，保留请求标志供存活期监督/事件恢复。
            runtime.finishReconciliation();
            synchronized (runtime) {
                if (!runtime.isClosed()) {
                    runtime.requestReconciliation();
                    runtime.scheduleReconciliationAt(Math.max(runtime.nextReconcileAt(), System.currentTimeMillis() + 5_000L));
                }
            }
            log.warn("策略对账任务未能提交，已释放对账占用标志 instanceId={} credentialId={} symbol={} executorShutdown={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), callbacks.executor().isShutdown());
        }
    }

    /**
     * Schedule a real retry rather than only storing a throttle timestamp. Otherwise a failed
     * lease check or stale snapshot can leave entry facts unverified until an unrelated event
     * or the next full reconciliation interval.
     */
    private void scheduleReconciliationRetry(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime) {
        long now = System.currentTimeMillis();
        long retryAt;
        synchronized (runtime) {
            if (runtime.isClosed() || runtime.isExitCoordinating()) {
                return;
            }
            if (runtime.nextReconcileAt() <= now) {
                runtime.scheduleReconciliationAt(now + 5_000L);
            }
            retryAt = runtime.nextReconcileAt();
        }
        // Add a small margin so the callback cannot run before requestReconciliation's throttle expires.
        long delayMillis = Math.max(1L, retryAt - now) + 25L;
        log.debug("策略持仓核验/恢复尚未解除开仓阻断，安排自动重试 instanceId={} credentialId={} symbol={} runMode={} reason={} retryAfterMillis={}",
            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
            runtime.positionReconciliationBlockReason(), delayMillis);
        try {
            // 定时等待使用默认延迟调度器；到期后再由 requestReconciliation 提交到 callbacks.executor()。
            // 若直接把 callbacks.executor() 作为 delayedExecutor 的目标，目标执行器在延迟期间关闭时，
            // 拒绝发生在异步触发阶段，外层 try/catch 捕获不到。
            java.util.concurrent.CompletableFuture.delayedExecutor(delayMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
                .execute(() -> {
                    if (!runtime.isClosed()) {
                        requestReconciliation(callbacks, runtime);
                    }
                });
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            // 关闭阶段不再安排新任务；Runtime 仍保持事实未核实，不能因调度失败而放开开仓。
            log.debug("策略对账延迟重试未能提交，通常表示运行时正在关闭 instanceId={} symbol={} executorShutdown={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), callbacks.executor().isShutdown());
        }
    }

    /** A flat snapshot may have cleared the old runtime position before its native close was settled. */
    private boolean recoverFullyAllocatedNativeClose(ActiveRuntime runtime, boolean protectionCleaned) {
        QuantStrategyPositionState state = runtime.state;
        if (!protectionCleaned || runtime.position != null || state == null || !"SINGLE".equals(state.getLegKey())
            || !"CLOSED".equals(state.getStatus()) || state.getPositionQty() == null || state.getPositionQty().signum() != 0
            || !Boolean.TRUE.equals(state.getOtherRecoveryRequired()) || !Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            || state.getPositionId() == null || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || state.getInitialPositionQty() == null || state.getInitialPositionQty().signum() <= 0
            || state.getOpenedAt() == null || state.getEntryPrice() == null || state.getEntryPrice().signum() <= 0
            || !("LONG".equals(state.getDirection()) || "SHORT".equals(state.getDirection()))
            || !("TESTNET".equalsIgnoreCase(runtime.credential.getRunMode()) || "LIVE".equalsIgnoreCase(runtime.credential.getRunMode()))
            || runtime.hasPendingAction() || !executionRecordService.findUnresolvedByStrategyInstance(runtime.instance.getId()).isEmpty()) {
            return false;
        }
        LocalDateTime openedAtUtc = LocalDateTime.ofInstant(state.getOpenedAt().atZone(ZoneId.of("Asia/Shanghai")).toInstant(), java.time.ZoneOffset.UTC);
        var scope = new VerifiedNativeCloseAllocations.Scope(runtime.credential.getId(), runtime.strategy.getId(),
            runtime.instance.getId(), runtime.symbol.getSymbol(), state.getDirection(), state.getPositionId(),
            state.getPositionCycleKey(), state.getInitialPositionQty(), openedAtUtc, "");
        List<QuantOrder> verified = fillAllocationMapper.findFullyAllocatedNativeCloseForRecovery(scope);
        if (verified != null && verified.isEmpty()) {
            // The ordinary staircase lifecycle may close the first target and later the entire remainder.
            // Never fall back on an ambiguous single-stop proof or relax any of the original recovery fences.
            verified = fillAllocationMapper.findFullyAllocatedNativeSplitCloseForRecovery(scope);
        }
        if (verified == null || verified.size() != 1) {
            return false;
        }
        QuantOrder close = verified.getFirst();
        if (close.getExchangeCreatedAt() == null || close.getExchangeOrderId() == null) {
            return false;
        }
        // The existing native child notification is produced by its attributed fill. Recovery must not replay it.
        positionSettlementService.blockCloseCandleAtExchangeTime(runtime, close.getExchangeCreatedAt().toInstant(java.time.ZoneOffset.UTC));
        if (!leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
            runtime.credential.getCredentialRuntimeVersion())
            || !executionRecordService.findUnresolvedByStrategyInstance(runtime.instance.getId()).isEmpty()) {
            return false;
        }
        stateService.markClosed(runtime.state);
        QuantStrategyPositionState closed = stateService.findByInstance(runtime.instance.getId());
        if (closed == null || !Objects.equals(state.getPositionId(), closed.getPositionId())
            || !Objects.equals(state.getPositionCycleKey(), closed.getPositionCycleKey())
            || Boolean.TRUE.equals(closed.getRecoveryRequired()) || Boolean.TRUE.equals(closed.getUnsafeRecovery())
            || !"CLOSED".equals(closed.getStatus())) {
            return false;
        }
        runtime.state = closed;
        executionService.releaseClosedOpenReservationsForRuntime(runtime.credential.getId(), runtime.instance.getId(),
            runtime.symbol.getSymbol(), runtime.credential.getRunMode());
        log.info("已确认原生保护完整成交归属并恢复空仓容量 instanceId={} positionId={} symbol={} orderId={}",
            runtime.instance.getId(), state.getPositionId(), runtime.symbol.getSymbol(), close.getExchangeOrderId());
        return true;
    }

    /**
     * 仅在持仓事实完成核验后同步策略状态；失败时保留暂停决策状态。
     */
    void reconcilePosition(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime) {
        boolean reconciliationCompleted = false;
        long reconcileStartedAt = System.nanoTime();
        long positionFactsInvalidationGeneration = runtime.positionFactsGeneration();
        long pendingExecutionMs = 0L;
        long protectionCleanupMs = 0L;
        long leaseAcquireMs = 0L;
        long baselineQueryMs = 0L;
        long accountSnapshotMs = 0L;
        long stateQueryMs = 0L;
        long firstTakeProfitQueryMs = 0L;
        long finalLeaseCheckMs = 0L;
        long phaseStartedAt;
        synchronized (runtime) {
            if (runtime.isClosed() || runtime.isExitCoordinating()) {
                return;
            }
            runtime.beginPositionReconciliation();
        }
        try {
            phaseStartedAt = System.nanoTime();
            boolean pendingExecution = reconcilePendingExecution(callbacks, runtime);
            pendingExecutionMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            if (pendingExecution) {
                synchronized (runtime) {
                    runtime.recordReconciliationBlockReason("PENDING_EXECUTION");
                    if (!runtime.isClosed() && runtime.position != null) {
                        protectionService.ensureHardStop(callbacks, runtime);
                    }
                    // UNKNOWN 长时间未决时逐步拉长只读核查间隔，降低 REST 限流压力；
                    // 最长 30 秒仍持续核查，期间继续保留开仓阻断和已有持仓保护。
                    if (!runtime.isClosed()) {
                        int confirmations = runtime.state == null || runtime.state.getPendingNotFoundConfirmations() == null
                            ? 0 : runtime.state.getPendingNotFoundConfirmations();
                        runtime.scheduleReconciliationAt(System.currentTimeMillis() + pendingExecutionRetryDelayMillis(confirmations));
                    }
                }
                return;
            }
            phaseStartedAt = System.nanoTime();
            boolean protectionCleanupPending = protectionService.retryProtectionCleanupIfNeeded(callbacks, runtime);
            protectionCleanupMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            if (protectionCleanupPending) {
                runtime.recordReconciliationBlockReason("PROTECTION_CLEANUP_PENDING");
                return;
            }
            QuantStrategyPositionState expectedState;
            boolean expectedPending;
            PendingExecutionSnapshot expectedPendingIdentity;
            QuantPosition expectedPosition;
            BigDecimal expectedQuantity;
            synchronized (runtime) {
                if (runtime.isClosed()) {
                    return;
                }
                if (runtime.hasPendingAction()) {
                    runtime.recordReconciliationBlockReason("PENDING_ACTION");
                    runtime.scheduleReconciliationAt(System.currentTimeMillis() + 5_000L);
                    runtime.requestReconciliation();
                    return;
                }
                expectedState = runtime.state;
                expectedPending = runtime.hasPendingAction();
                expectedPendingIdentity = expectedState == null ? null : PendingExecutionSnapshot.from(expectedState);
                expectedPosition = runtime.position;
                expectedQuantity = expectedPosition == null ? null : expectedPosition.getQuantity();
            }
            phaseStartedAt = System.nanoTime();
            boolean leaseAcquired = leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion());
            leaseAcquireMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            if (!leaseAcquired) {
                runtime.recordReconciliationBlockReason("STRATEGY_LEASE_NOT_HELD");
                runtime.scheduleReconciliationAt(System.currentTimeMillis() + 5_000L);
                log.warn("策略持仓核验因租约未确认而延期 instanceId={} credentialId={} symbol={} retryAfterSeconds=5",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                return;
            }
            // 在REST前捕获数据库基线；慢查询或并发平仓后只能条件更新，不能覆盖新账本。
            phaseStartedAt = System.nanoTime();
            List<QuantPosition> baseline = positionFactsReader.loadBaseline(runtime.credential.getId(), runtime.symbol.getSymbol());
            baselineQueryMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            phaseStartedAt = System.nanoTime();
            List<ExchangeGateway.PositionSnapshot> snapshots = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode()) ? null :
                reconciliationService.runtimePositionSnapshot(runtime.credential).stream()
                    .filter(snapshot -> snapshot != null && runtime.symbol.getSymbol().equalsIgnoreCase(snapshot.symbol())).toList();
            accountSnapshotMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            synchronized (runtime) {
                if (runtime.isClosed()) {
                    return;
                }
                if (runtime.isExitCoordinating() || runtime.state != expectedState || runtime.hasPendingAction() != expectedPending || !Objects.equals(expectedPendingIdentity, runtime.state == null ? null : PendingExecutionSnapshot.from(runtime.state)) || runtime.position != expectedPosition || runtime.position != null && !Objects.equals(runtime.position.getQuantity(), expectedQuantity)) {
                    runtime.recordReconciliationBlockReason("RUNTIME_STATE_CHANGED_DURING_SNAPSHOT");
                    runtime.requestReconciliation();
                    return;
                }
            }
            phaseStartedAt = System.nanoTime();
            QuantStrategyPositionState latestState = stateService.findByInstance(runtime.instance.getId());
            stateQueryMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            if (positionService.hasStateVersionChanged(expectedState, latestState)) {
                synchronized (runtime) {
                    if (!runtime.isClosed()) {
                        if (runtime.state == expectedState) {
                            positionService.replaceRuntimeStatePreservingExtrema(runtime, latestState);
                        }
                        runtime.requireStateRefresh();
                        runtime.recordReconciliationBlockReason("STATE_CHANGED_DURING_RECONCILIATION");
                        // 持久化状态在本次核验期间发生变化；退避后重新读取，避免连续发起快照请求。
                        runtime.scheduleReconciliationAt(System.currentTimeMillis() + 5_000L);
                        runtime.requestReconciliation();
                    }
                }
                return;
            }
            QuantPosition refreshed = positionFactsReader.loadReconciledPosition(runtime.credential.getRunMode(), runtime.credential.getId(), runtime.symbol.getSymbol(), baseline);
            if (StrategyRuntimePositionService.isExternalPosition(runtime, refreshed)) {
                runtime.invalidatePositionFacts();
                runtime.recordReconciliationBlockReason("EXTERNAL_SYMBOL_POSITION");
                runtime.scheduleReconciliationAt(System.currentTimeMillis() + 5_000L);
                return;
            }
            BigDecimal firstExecuted = null;
            if (refreshed != null && expectedState != null && expectedState.getPositionCycleKey() != null && !Boolean.TRUE.equals(expectedState.getFirstTakeProfitTriggered()) && !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                refreshed.setProtectionCycleKey(expectedState.getPositionCycleKey());
                phaseStartedAt = System.nanoTime();
                firstExecuted = protectionOrderService.firstTakeProfitExecutedQuantity(runtime.credential.getId(), refreshed);
                firstTakeProfitQueryMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            }
            if (firstExecuted != null && expectedState.getInitialPositionQty() != null && refreshed.getQuantity().compareTo(expectedState.getInitialPositionQty().subtract(firstExecuted).subtract(expectedState.getFirstTakeProfitLocalExecutedQty() == null ? BigDecimal.ZERO : expectedState.getFirstTakeProfitLocalExecutedQty()).max(BigDecimal.ZERO)) > 0) {
                throw new ProtectionExecutionPendingException();
            }
            boolean firstTpFilled =
             firstExecuted != null && expectedState.getFirstTakeProfitTargetQty() != null
                && expectedState.getFirstTakeProfitTargetQty().signum() > 0 && firstExecuted.add(expectedState.getFirstTakeProfitLocalExecutedQty() == null ?
            BigDecimal.ZERO : expectedState.getFirstTakeProfitLocalExecutedQty()).compareTo(expectedState.getFirstTakeProfitTargetQty()) >= 0;
            phaseStartedAt = System.nanoTime();
            boolean leaseHeld = leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion());
            finalLeaseCheckMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            synchronized (runtime) {
                if (runtime.isExitCoordinating() || runtime.state != expectedState || runtime.hasPendingAction() != expectedPending || !Objects.equals(expectedPendingIdentity, runtime.state == null ? null : PendingExecutionSnapshot.from(runtime.state)) || runtime.position != expectedPosition || runtime.position != null && !Objects.equals(runtime.position.getQuantity(), expectedQuantity)) {
                    runtime.recordReconciliationBlockReason("RUNTIME_STATE_CHANGED_DURING_SNAPSHOT");
                    runtime.requestReconciliation();
                    return;
                }
                if (runtime.isClosed()) {
                    return;
                }
                if (!leaseHeld) {
                    runtime.recordReconciliationBlockReason("STRATEGY_LEASE_LOST_AFTER_SNAPSHOT");
                    runtime.scheduleReconciliationAt(System.currentTimeMillis() + 5_000L);
                    log.warn("策略持仓核验快照完成后租约未确认，保持开仓阻断 instanceId={} credentialId={} symbol={} retryAfterSeconds=5",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                    return;
                }
                QuantPosition previousPosition = runtime.position;
                if (previousPosition != null && expectedState != null && expectedState.getPositionCycleKey() != null) {
                    previousPosition.setProtectionCycleKey(expectedState.getPositionCycleKey());
                }
                runtime.position = refreshed;
                if (runtime.position != null) {
                    // 交易所确认当前仍有持仓时，不能继续沿用“空仓后的保护单清理”状态。
                    runtime.protection.setCleanupPending(false);
                    if (previousPosition != null && previousPosition.getQuantity() != null && runtime.position.getQuantity() != null && runtime.position.getQuantity().compareTo(previousPosition.getQuantity()) < 0) {
                        BigDecimal closedQty = previousPosition.getQuantity().subtract(runtime.position.getQuantity());
                        positionSettlementService.recordPositionDecrease(runtime, previousPosition, closedQty, firstTpFilled ? "交易所首次止盈保护已确认减仓" : "交易所保护单或外部操作导致部分减仓，具体触发原因待确认");
                        ProtectionOrderJournalService.ConfirmedProtectionFill fill = protectionOrderService.confirmedFillSince(
                            runtime.credential.getId(), previousPosition, previousPosition.getUpdatedAt(), closedQty);
                        if (fill != null) {
                            BigDecimal closePrice = fill.averagePrice();
                            BigDecimal profitRate = StrategyRuntimeCalculations.leveragedReturnRate(runtime, previousPosition.getPositionSide(), closePrice, previousPosition.getEntryPrice());
                            BigDecimal profitAmount = StrategyRuntimeCalculations.calculateProfitAmount(previousPosition.getPositionSide(), closePrice, previousPosition.getEntryPrice(), fill.quantity());
                            Instant closeKlineOpenTime = StrategyRuntimeCalculations.klineOpenAt(fill.eventTime(), runtime.strategySymbol.getIntervalCode());
                            if (!positionSettlementService.completeConfirmedClose(runtime, closeKlineOpenTime, previousPosition.getPositionSide(), fill.quantity(),
                                previousPosition.getEntryPrice(), closePrice, profitAmount, profitRate, "EXCHANGE_PROTECTION",
                                "保护单实际子订单完整成交并与本次持仓减仓数量一致", false, BigDecimal.ZERO, fill.orderIds())) {
                                return;
                            }
                        } else {
                            positionService.updateOtherRecoveryState(runtime.state, true, true);
                            try {
                                runtimeNotificationService.notifyPositionReconciliation(runtime, previousPosition, closedQty,
                                    runtime.position.getQuantity(), "交易所快照确认持仓减少，但未找到数量完全匹配的成交明细");
                            } catch (RuntimeException ex) {
                                runtime.position = previousPosition;
                                throw ex;
                            }
                            log.warn("持仓减少缺少可归属成交事实，已持久化不安全恢复门禁并暂停策略自动交易 instanceId={} positionId={} symbol={} closedQty={} remainingQty={}",
                                runtime.instance.getId(), previousPosition.getId(), runtime.symbol.getSymbol(), closedQty, runtime.position.getQuantity());
                        }
                    }
                    if (firstExecuted != null) {
                        PositionProtectionState.confirmExchangeFirstProfit(runtime.state, firstExecuted);
                    }
                    positionService.syncRuntimeStateWithPosition(runtime, firstTpFilled);
                } else if (runtime.state != null && !runtime.hasPendingAction() && (!"CLOSED".equals(runtime.state.getStatus())
                    || Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
                    // FIXED: 交易所已确认空仓。无论保护单清理成功与否，state 都必须归零，
                    // 否则残留的 status=OPEN/EXIT_PENDING + position_qty>0 会永远占用策略最大持仓数名额，
                    // 尤其在 LIVE 模式（真实挂过 STOP/TP 条件单，撤销可能失败）反复出现。
                    // 清理失败时改用 protectionCleanupPending 独立阻断开新仓，不再锁住 state。
                    // 先持久化本次确认空仓所在 K 线的封锁，再清理保护单或释放恢复状态。
                    // 全账户快照可能已把状态标记为待封锁，而运行时本地尚无旧持仓对象。
                    positionSettlementService.blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime());
                    boolean flatPositionConfirmed = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode())
                        || snapshots != null && snapshots.stream().allMatch(snapshot -> snapshot != null
                            && runtime.symbol.getSymbol().equalsIgnoreCase(snapshot.symbol())
                            && snapshot.quantity() != null && snapshot.quantity().signum() == 0);
                    if (!flatPositionConfirmed) {
                        runtime.protection.setCleanupPending(true);
                        runtime.recordReconciliationBlockReason("EXCHANGE_FLAT_SNAPSHOT_INCOMPLETE");
                        runtime.scheduleReconciliationAt(System.currentTimeMillis() + 5_000L);
                        log.warn("交易所空仓快照不完整，保留策略恢复状态并等待重试 instanceId={} symbol={} state={}",
                            runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.state.getStatus());
                        return;
                    }
                    boolean protectionCleaned;
                    boolean closeLifecycleCompleted = false;
                    boolean closeLifecycleAttempted = false;
                    if (previousPosition != null) {
                        BigDecimal closedQty = previousPosition.getQuantity();
                        positionSettlementService.recordPositionDecrease(runtime, previousPosition, closedQty, "交易所保护单或外部操作导致持仓关闭，具体触发原因待确认");
                        ProtectionOrderJournalService.ConfirmedProtectionFill fill = protectionOrderService.confirmedFillSince(
                            runtime.credential.getId(), previousPosition, previousPosition.getUpdatedAt(), closedQty);
                        if (fill != null) {
                            closeLifecycleAttempted = true;
                            BigDecimal closePrice = fill.averagePrice();
                            BigDecimal profitRate = StrategyRuntimeCalculations.leveragedReturnRate(runtime, previousPosition.getPositionSide(), closePrice, previousPosition.getEntryPrice());
                            BigDecimal profitAmount = StrategyRuntimeCalculations.calculateProfitAmount(previousPosition.getPositionSide(), closePrice, previousPosition.getEntryPrice(), fill.quantity());
                            Instant closeKlineOpenTime = StrategyRuntimeCalculations.klineOpenAt(fill.eventTime(), runtime.strategySymbol.getIntervalCode());
                            closeLifecycleCompleted = positionSettlementService.completeConfirmedClose(runtime, closeKlineOpenTime, previousPosition.getPositionSide(),
                                fill.quantity(), previousPosition.getEntryPrice(), closePrice, profitAmount, profitRate,
                                "EXCHANGE_PROTECTION", "保护单实际子订单完整成交并与本次全部平仓数量一致", false, BigDecimal.ZERO, fill.orderIds());
                        } else {
                            positionService.updateOtherRecoveryState(runtime.state, true, true);
                            try {
                                runtimeNotificationService.notifyPositionReconciliation(runtime, previousPosition, closedQty, BigDecimal.ZERO,
                                    "交易所快照确认持仓已全部关闭，但未找到数量完全匹配的成交明细");
                            } catch (RuntimeException ex) {
                                runtime.position = previousPosition;
                                throw ex;
                            }
                            log.warn("持仓已确认关闭但缺少可归属成交事实，保留不安全恢复门禁，禁止策略自动开启新周期 instanceId={} positionId={} symbol={} closedQty={}",
                                runtime.instance.getId(), previousPosition.getId(), runtime.symbol.getSymbol(), closedQty);
                        }
                    }
                    if (closeLifecycleCompleted) {
                        protectionCleaned = true;
                    } else {
                        protectionCleaned = closeLifecycleAttempted ? false : protectionCleanupService.cancelStaleProtection(runtime);
                        // 已归零的旧周期必须重新核验完整成交归属；不能只清保护单后永久保留普通恢复阻断。
                        boolean recoveredNativeClose = previousPosition == null && recoverFullyAllocatedNativeClose(runtime, protectionCleaned);
                        QuantStrategyPositionState closedState = runtime.state;
                        if (!recoveredNativeClose) {
                            if (protectionCleaned) {
                                closedState.setProtectionRecoveryRequired(false);
                                closedState.setProtectionUnsafeRecovery(false);
                                stateService.markClosedPreservingRecovery(closedState);
                                QuantStrategyPositionState confirmedClosedState = stateService.findByInstance(runtime.instance.getId());
                                if (confirmedClosedState == null
                                    || !stateService.clearProtectionRecoveryStateIfUnchanged(confirmedClosedState)) {
                                    protectionCleaned = false;
                                    log.warn("保护单清理完成后持仓恢复状态发生变化，保留恢复门禁并等待再次核验 instanceId={} positionId={}",
                                        runtime.instance.getId(), closedState.getPositionId());
                                } else {
                                    closedState = confirmedClosedState;
                                }
                            } else {
                                closedState.setProtectionRecoveryRequired(true);
                                closedState.setProtectionUnsafeRecovery(true);
                                closedState.setRecoveryRequired(true);
                                closedState.setUnsafeRecovery(true);
                                stateService.markClosedPreservingRecovery(closedState);
                                stateService.updateProtectionRecoveryState(closedState.getId(), true, true);
                            }
                        }
                        // 正常情况下可从持久层重载关闭状态；若并发删除/测试替身返回 null，保留已标记关闭的对象。
                        QuantStrategyPositionState reloadedClosedState = stateService.findByInstance(runtime.instance.getId());
                        runtime.state = reloadedClosedState != null ? reloadedClosedState : closedState;
                    }
                    // 清理成功必须同时解除运行时阻断；失败则保留重试标志，避免遗留保护单误触发。
                    runtime.protection.setCleanupPending(!protectionCleaned);
                    if (!protectionCleaned) {
                        log.warn("交易所持仓快照已确认空仓，但保护单终态尚未确认；已将策略持仓归零并继续阻断开仓 instanceId={} positionId={} symbol={}",
                            runtime.instance.getId(), runtime.state.getPositionId(), runtime.symbol.getSymbol());
                    } else {
                        // 已确认空仓且本持仓保护已确认清理，旧持仓期间的保护降级不应永久阻断新周期。
                        runtime.protection.setDegraded(false);
                    }
                }
                if (runtime.position != null && runtime.state == null) {
                    runtime.state = positionService.recoverState(runtime);
                }
                if (runtime.position != null && runtime.state != null) {
                    protectionService.ensureHardStop(callbacks, runtime);
                    BigDecimal current = runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) != null ? runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) : runtime.position.getMarkPrice();
                    if (current != null && current.signum() > 0) {
                        protectionService.syncPluginProtections(callbacks, runtime, contextService.buildContext(runtime, current, new ExchangeGateway.MarketEvent("RECONCILE", runtime.symbol.getSymbol(),
 runtime.strategySymbol.getIntervalCode(), current, null, Instant.now())));
                    }
                }
            }
            boolean recoveryStillRequired = runtime.state != null
                && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired())
                    || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery())
                    || "PROTECTION_CLEANUP".equals(runtime.state.getStatus())
                    || runtime.protection.isCleanupPending());
            runtime.scheduleReconciliationAt(recoveryStillRequired ? System.currentTimeMillis() + 5_000L : 0L);
            if (runtime.instance.getLastError() != null && runtime.instance.getLastError().startsWith("Binance REST 请求排队")) {
                runtime.instance.setLastError("");
                instanceMapper.updateById(runtime.instance);
            }
            runtime.recordReconciliationBlockReason(recoveryStillRequired ? "RECOVERY_OR_PROTECTION_STILL_REQUIRED" : "COMPLETE");
            reconciliationCompleted = true;
        } catch (TradingReconciliationService.SnapshotSupersededException ex) {
            runtime.recordReconciliationBlockReason("SNAPSHOT_SUPERSEDED");
            runtime.scheduleReconciliationAt(System.currentTimeMillis() + 5_000L);
            log.debug("较早发起的交易对持仓快照已被新快照取代，等待后续对账 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
        } catch (ProtectionExecutionPendingException ex) {
            // Binance 已报告保护单正在触发或成交尚未完成；这是等待成交/持仓事实收敛的暂态，不记作运行错误。
            runtime.invalidatePositionFacts();
            runtime.recordReconciliationBlockReason("PROTECTION_EXECUTION_PENDING");
            runtime.scheduleReconciliationAt(System.currentTimeMillis() + 5_000L);
            log.debug("保护单执行事实尚未收敛，保持决策阻断并等待重核 instanceId={} symbol={} runMode={} retryAfterSeconds=5", runtime.instance.getId(),
                runtime.symbol.getSymbol(), runtime.credential.getRunMode());
        } catch (RuntimeException ex) {
            runtime.recordReconciliationBlockReason("RECONCILIATION_ERROR:" + ex.getClass().getSimpleName());
            boolean stateConflict = containsMessage(ex, "策略持仓状态乐观锁冲突");
            log.warn("策略持仓事实核实失败 instanceId={} credentialId={} symbol={} runMode={} elapsedMs={} error={}", runtime.instance.getId(), runtime.credential.getId(),
                runtime.symbol.getSymbol(), runtime.credential.getRunMode(), java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reconcileStartedAt), ex.getMessage());
            if (stateConflict) {
                QuantStrategyPositionState latestState = stateService.findByInstance(runtime.instance.getId());
                synchronized (runtime) {
                    if (!runtime.isClosed()) {
                        if (latestState != null) {
                            positionService.replaceRuntimeStatePreservingExtrema(runtime, latestState);
                        } else if (runtime.state != null) {
                            // 状态行缺失时不能把本地旧状态当作空仓事实；留存阻断并等待人工/后续恢复。
                            runtime.state.setOtherRecoveryRequired(true);
                            runtime.state.setOtherUnsafeRecovery(true);
                            runtime.state.setRecoveryRequired(true);
                            runtime.state.setUnsafeRecovery(true);
                        }
                        // 先刷新持久化状态，再退避重试，避免乐观锁冲突时在同一工作线程内热循环。
                        runtime.scheduleReconciliationAt(System.currentTimeMillis() + 5_000L);
                        runtime.requestReconciliation();
                    }
                }
            }
            if (!stateConflict) {
                long exchangeRetryDelay = exchangeRetryAfterMillis(ex);
                runtime.scheduleReconciliationAt(System.currentTimeMillis() + Math.max(5_000L, exchangeRetryDelay));
            }
            positionService.recordError(runtime.instance, ex);
        } finally {
            synchronized (runtime) {
                boolean positionFactsStillCurrent = positionFactsInvalidationGeneration == runtime.positionFactsGeneration();
                if (reconciliationCompleted && !positionFactsStillCurrent) {
                    reconciliationCompleted = false;
                    runtime.recordReconciliationBlockReason("POSITION_FACTS_INVALIDATED_DURING_RECONCILIATION");
                }
                runtime.finishPositionReconciliation();
                if (reconciliationCompleted) {
                    runtime.completeStateRefresh();
                    runtime.markPositionFactsVerified();
                    String entryReadiness;
                    if (runtime.position != null) {
                        entryReadiness = "持仓仍存在，继续持仓管理";
                    } else if (!"RUNNING".equals(runtime.instance.getStatus())) {
                        entryReadiness = "实例未运行，禁止开仓";
                    } else if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired())
                        || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()) || !"CLOSED".equals(runtime.state.getStatus()))
                        || runtime.protection.isCleanupPending() || runtime.protection.isDegraded()) {
                        entryReadiness = "恢复或保护阻断仍在，禁止开仓";
                    } else {
                        entryReadiness = "恢复阻断已解除，等待新鲜行情进入开仓评估（不代表信号通过或已下单）";
                    }
                    log.debug("持仓核实完成 instanceId={} credentialId={} symbol={} runMode={} position={} elapsedMs={} entryReadiness={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
                        runtime.position == null ? "FLAT" : runtime.position.getQuantity(), java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reconcileStartedAt), entryReadiness);
                }
            }
            long totalElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reconcileStartedAt);
            if (totalElapsedMs >= 1_000L) {
                log.warn("策略持仓核实阶段耗时偏高 instanceId={} credentialId={} symbol={} runMode={} totalMs={} pendingExecutionMs={} protectionCleanupMs={} leaseAcquireMs={} baselineQueryMs={} accountSnapshotMs={} stateQueryMs={} firstTakeProfitQueryMs={} finalLeaseCheckMs={} completed={} blockReason={} positionFactsReady={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(), totalElapsedMs,
                    pendingExecutionMs, protectionCleanupMs, leaseAcquireMs, baselineQueryMs, accountSnapshotMs, stateQueryMs,
                    firstTakeProfitQueryMs, finalLeaseCheckMs, reconciliationCompleted, runtime.positionReconciliationBlockReason(), runtime.isPositionFactsReady());
            }
            if (reconciliationCompleted) {
                schedulePositionFactsRefresh(callbacks, runtime, runtime.positionFactsVerifiedAt());
                protectionService.warmEntryProtectionCleanupIfReady(callbacks, runtime);
            }
            if (!reconciliationCompleted || "RECOVERY_OR_PROTECTION_STILL_REQUIRED".equals(runtime.positionReconciliationBlockReason())) {
                scheduleReconciliationRetry(callbacks, runtime);
            }
        }
    }

    /**
     * 在快照有效期结束前主动核验，避免策略先进入过期阻断再等待 REST 刷新。
     * 同一 Runtime 的旧定时任务通过 verifiedAt 比较自动失效。
     */
    public void schedulePositionFactsRefresh(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, long verifiedAt) {
        long maxAgeMillis = Math.max(1, properties.getReconcile().getIntervalSeconds()) * 1_000L + 15_000L;
        long refreshAfterMillis = Math.max(1_000L, maxAgeMillis - Math.min(10_000L, maxAgeMillis / 4));
        java.util.concurrent.CompletableFuture.delayedExecutor(refreshAfterMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
            .execute(() -> {
                if (!runtime.isClosed() && runtime.isPositionFactsReady() && runtime.positionFactsVerifiedAt() == verifiedAt) {
                    log.debug("策略账户持仓事实即将过期，提前触发核验 instanceId={} credentialId={} symbol={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                    requestReconciliation(callbacks, runtime);
                }
            });
    }

    /**
     * 待确认交易持续无法从交易所核实时采用有界退避，避免每个策略每 5 秒重复打 REST。
     * 不清除 pending、不放开开仓；30 秒上限确保仍会持续进行只读恢复核查。
     */
    public static long pendingExecutionRetryDelayMillis(int notFoundConfirmations) {
        if (notFoundConfirmations < 0) {
            return 5_000L;
        }
        if (notFoundConfirmations < 6) {
            return 5_000L;
        }
        if (notFoundConfirmations < 18) {
            return 10_000L;
        }
        if (notFoundConfirmations < 36) {
            return 15_000L;
        }
        return 30_000L;
    }

    public static long exchangeRetryAfterMillis(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof ExchangeMarketPort.RequestDeferredException deferred) {
                return deferred.retryAfterMillis();
            }
            if (current instanceof ExchangeMarketPort.RateLimitException rateLimited) {
                return rateLimited.retryAfterMillis();
            }
        }
        return 0L;
    }

    private boolean containsMessage(Throwable error, String message) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current.getMessage() != null && current.getMessage().contains(message)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 恢复 OPEN/CLOSE 的未知执行状态。订单仍在交易所活动态时绝不能把本地状态强行关闭。
     */
    private boolean reconcilePendingExecution(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime) {
        QuantStrategyPositionState expectedState;
        PendingExecutionSnapshot expectedPending;
        String expectedDirection;
        synchronized (runtime) {
            if (runtime.isClosed() || !runtime.hasPendingAction()) {
                return false;
            }
            if ("PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                return reconcilePaperPendingExecution(callbacks, runtime);
            }
            expectedState = runtime.state;
            expectedPending = PendingExecutionSnapshot.from(expectedState);
            expectedDirection = expectedState.getDirection();
        }
        PendingExecutionTiming timing = new PendingExecutionTiming();
        boolean closeNotExecutedProven = false;
        String closeNotExecutedReason = "NOT_ELIGIBLE";
        try {
            // 网络读取不持有行情锁；只有读取完成且待确认身份未变时才提交恢复结果。
            String key = expectedPending.pendingIdempotencyKey();
            QuantExecutionRecord execution = null;
            long queryStartedAt = System.nanoTime();
            try {
                execution = key == null || key.isBlank() ? null : executionRecordService.find(runtime.credential.getId(), key);
            } finally {
                timing.executionRecordMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
            }
            timing.executionFound = execution != null;
            Long orderId = expectedPending.pendingOrderId();
            String clientOrderId = expectedPending.pendingClientOrderId();
            if (execution != null) {
                if (orderId == null) {
                    orderId = execution.getExchangeOrderId();
                }
                if (clientOrderId == null || clientOrderId.isBlank()) {
                    clientOrderId = execution.getClientOrderId();
                }
            }
            long credentialStartedAt = System.nanoTime();
            ExchangeGateway.Credential credential;
            try {
                credential = ExchangeCredentialFactory.from(runtime.credential);
            } finally {
                timing.credentialResolveMs += StrategyPendingOrderFacts.elapsedMillis(credentialStartedAt);
            }
            ExchangeGateway.OrderSnapshot order = null;
            String orderQueryFailure = null;
            boolean exactOrderQueryAttempted = orderId != null || clientOrderId != null && !clientOrderId.isBlank();
            boolean historicalOrderAbsenceConfirmed = false;
            if (exactOrderQueryAttempted) {
                queryStartedAt = System.nanoTime();
                try {
                    order = gateway.queryOrder(credential, runtime.symbol.getSymbol(), orderId, clientOrderId);
                } catch (RuntimeException ex) {
                    // 查询异常不是“订单不存在”；记录诊断并保持 UNKNOWN，不因异常尝试重发交易。
                    orderQueryFailure = ex.getClass().getSimpleName();
                } finally {
                    timing.exactOrderMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                }
                // 当前活动订单列表只是精确订单查询的备用路径，未找到时不必每 5 秒重复扫描。
                // 每 3 次精确查询才扫描一次活动订单；历史订单则每 6 次查询一次，以控制 REST 权重。
                int priorNotFound = expectedState.getPendingNotFoundConfirmations() == null ? 0 : expectedState.getPendingNotFoundConfirmations();
                if (order == null && orderQueryFailure == null && (priorNotFound + 1) % 3 == 0) {
                    queryStartedAt = System.nanoTime();
                    try {
                        order = pendingOrderFactsReader.findInOpenOrders(credential, runtime.symbol.getSymbol(), orderId, clientOrderId);
                    } catch (RuntimeException ex) {
                        orderQueryFailure = "openOrders " + ex.getClass().getSimpleName();
                    } finally {
                        timing.openOrdersMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                    }
                }
                // 当前活动订单只覆盖仍处于活动态的订单。若下单响应丢失而订单已成交/撤销，
                // 仅反复查活动订单会永久停留在 UNKNOWN。每 6 次未找到才查询历史，且只接受
                // 交易对、订单 ID、客户订单 ID 完全匹配的正向事实。
                if (order == null && orderQueryFailure == null && (priorNotFound + 1) % 6 == 0) {
                    queryStartedAt = System.nanoTime();
                    try {
                        order = pendingOrderFactsReader.findInHistory(credential, runtime.symbol.getSymbol(), orderId, clientOrderId,
                            expectedState.getPendingOrderTime());
                    } catch (RuntimeException ex) {
                        orderQueryFailure = "orderHistory " + ex.getClass().getSimpleName();
                    } finally {
                        timing.historicalOrderMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                    }
                    historicalOrderAbsenceConfirmed = order == null && orderQueryFailure == null;
                }
            }
            List<ExchangeGateway.PositionSnapshot> snapshots = null;
            if (order == null || StrategyPendingOrderFacts.isActiveOrder(order.status()) || "FILLED".equalsIgnoreCase(order.status())
                || Set.of("CANCELED", "EXPIRED", "REJECTED").contains(order.status() == null ? "" : order.status().toUpperCase(java.util.Locale.ROOT))) {
                // 订单查询之后再读取持仓，防止用成交之前的快照解除待确认保护。
                queryStartedAt = System.nanoTime();
                try {
                    snapshots = reconciliationService.refreshSymbolPosition(runtime.credential, runtime.symbol.getSymbol(), credential);
                } finally {
                    timing.positionSnapshotMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                    timing.positionSnapshotQueries++;
                }
            }
            boolean exchangeFlatSnapshot = StrategyPendingOrderFacts.isVerifiedFlatSnapshot(snapshots, runtime.symbol.getSymbol());
            String pendingAction = Objects.toString(expectedPending.pendingAction(), "");
            boolean opening = "OPEN".equalsIgnoreCase(pendingAction);
            boolean cancelPartialOpen = false;
            if (opening && order != null && "PARTIALLY_FILLED".equalsIgnoreCase(order.status())) {
                synchronized (runtime) {
                    cancelPartialOpen = StrategyRuntimeProtectionService.shouldRecoverUnprotectedPartialOpen(runtime)
                        && StrategyPendingOrderFacts.matchesConfirmedOpenOrder(order, runtime.symbol.getSymbol(), expectedDirection, orderId, clientOrderId)
                        && hasExactPartialOpenPosition(snapshots, order, expectedDirection);
                }
            }
            if (order != null && StrategyPendingOrderFacts.isActiveOrder(order.status())
                && (cancelPartialOpen || !opening && exchangeFlatSnapshot) && orderQueryFailure == null
                && StrategyPendingOrderFacts.hasExactOrderIdentity(order, runtime.symbol.getSymbol(), orderId, clientOrderId)) {
                boolean leaseAcquired;
                synchronized (runtime) {
                    if (runtime.isClosed() || runtime.state != expectedState
                        || !Objects.equals(expectedPending, PendingExecutionSnapshot.from(runtime.state))
                        || cancelPartialOpen && !StrategyRuntimeProtectionService.shouldRecoverUnprotectedPartialOpen(runtime)) {
                        runtime.requestReconciliation();
                        return true;
                    }
                    leaseAcquired = leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(),
                        runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion());
                }
                if (leaseAcquired) {
                    try {
                        String cancelKey = "STRATEGY:CANCEL:" + runtime.credential.getId() + ":"
                            + runtime.symbol.getSymbol().toUpperCase(java.util.Locale.ROOT) + ":" + order.orderId();
                        executionService.cancelByRuntime(runtime.credential.getId(), runtime.symbol.getSymbol(), order.orderId(),
                            order.clientOrderId(), cancelKey);
                        ExchangeGateway.OrderSnapshot terminalOrder = gateway.queryOrder(credential, runtime.symbol.getSymbol(),
                            order.orderId(), order.clientOrderId());
                        if (!StrategyPendingOrderFacts.hasExactOrderIdentity(terminalOrder, runtime.symbol.getSymbol(), order.orderId(), order.clientOrderId())
                            || !StrategyPendingOrderFacts.isTerminalOrder(terminalOrder.status())
                            || cancelPartialOpen && (terminalOrder.executedQuantity() == null
                                || terminalOrder.executedQuantity().compareTo(order.executedQuantity()) < 0)) {
                            orderQueryFailure = "CANCEL_NOT_TERMINAL";
                        } else {
                            List<ExchangeGateway.PositionSnapshot> afterCancelSnapshots =
                                reconciliationService.refreshSymbolPosition(runtime.credential, runtime.symbol.getSymbol(), credential);
                            if (afterCancelSnapshots == null || cancelPartialOpen
                                && !hasExactPartialOpenPosition(afterCancelSnapshots, terminalOrder, expectedDirection)) {
                                orderQueryFailure = "CANCEL_POSITION_SNAPSHOT_UNKNOWN";
                            } else {
                                order = terminalOrder;
                                snapshots = afterCancelSnapshots;
                                exchangeFlatSnapshot = StrategyPendingOrderFacts.isVerifiedFlatSnapshot(snapshots, runtime.symbol.getSymbol());
                                log.info("待确认订单撤销后已核实终态及持仓 instanceId={} credentialId={} symbol={} action={} orderId={} finalStatus={} flatAfterCancel={}",
                                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), pendingAction,
                                    terminalOrder.orderId(), terminalOrder.status(), exchangeFlatSnapshot);
                            }
                        }
                    } catch (RuntimeException ex) {
                        orderQueryFailure = (cancelPartialOpen ? "cancelPartialOpenOrder " : "cancelExitOrder ") + ex.getClass().getSimpleName();
                        log.warn("待确认订单撤销未得到完整核验，保留恢复门禁 instanceId={} credentialId={} symbol={} action={} orderId={} errorType={}",
                            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), pendingAction, order.orderId(),
                            ex.getClass().getSimpleName());
                    }
                } else {
                    orderQueryFailure = cancelPartialOpen ? "STRATEGY_LEASE_NOT_HELD_BEFORE_OPEN_CANCEL" : "STRATEGY_LEASE_NOT_HELD_BEFORE_EXIT_CANCEL";
                }
            }
            boolean closedOpenProven = false;
            if (order != null && "FILLED".equalsIgnoreCase(order.status()) && "OPEN".equals(expectedPending.pendingAction()) && snapshots != null && snapshots.stream().allMatch(p -> p.quantity() != null && p.quantity().signum() == 0)) {
                Instant from = expectedPending.pendingOrderTime() != null ? Instant.ofEpochMilli(expectedPending.pendingOrderTime()) : order.updateTime();
                Instant to = Instant.now();
                // 成交接口窗口有限；缺少完整历史或双向持仓归属时保留 pending，不能仅凭空仓放行。
                queryStartedAt = System.nanoTime();
                ExchangeGateway.PositionMode positionMode;
                try {
                    positionMode = gateway.queryPositionMode(credential);
                } finally {
                    timing.positionModeMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                }
                if (from != null && !from.isAfter(to) && from.isAfter(to.minusSeconds(6 * 24 * 3600)) && positionMode != null && !positionMode.hedgeMode()) {
                    queryStartedAt = System.nanoTime();
                    List<ExchangeGateway.TradeSnapshot> trades;
                    try {
                        trades = gateway.queryTrades(credential, runtime.symbol.getSymbol(), new ExchangeGateway.TimeRange(from, to));
                    } finally {
                        timing.tradeHistoryMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                    }
                    closedOpenProven = StrategyPendingExecutionProofEvaluator.closedPendingOpenProven(order, expectedDirection, trades);
                    if (closedOpenProven) {
                        // 成交证明读取之后再次确认空仓，避免使用旧的持仓快照提交恢复。
                        queryStartedAt = System.nanoTime();
                        try {
                            snapshots = reconciliationService.refreshSymbolPosition(runtime.credential, runtime.symbol.getSymbol(), credential);
                        } finally {
                            timing.positionSnapshotMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                            timing.positionSnapshotQueries++;
                        }
                        closedOpenProven =
                            snapshots != null && snapshots.stream().allMatch(p -> runtime.symbol.getSymbol().equalsIgnoreCase(p.symbol()) && p.quantity() != null && p.quantity().signum() == 0);
                    }
                }
            }
            boolean closedCloseProven = false;
            String closeProofReason = "NOT_ELIGIBLE";
            int closeProofTradeCount = 0;
            BigDecimal closeProofCloseQuantity = BigDecimal.ZERO;
            BigDecimal closeProofIncreaseQuantity = BigDecimal.ZERO;
            BigDecimal closeProofRemainingQuantity = expectedState.getPositionQty();
            Instant pendingOrderInstant = expectedState.getPendingOrderTime() == null ? null
                : Instant.ofEpochMilli(expectedState.getPendingOrderTime());
            Instant executionCreatedAtInstant = execution == null || execution.getCreatedAt() == null ? null
                : execution.getCreatedAt().toInstant(java.time.ZoneOffset.UTC);
            // openedAt is persisted as Beijing local time. Query from one minute before it so the
            // opening fill is included even when state persistence follows the exchange fill.
            Instant from = StrategyPendingExecutionProofEvaluator.resolveCloseProofStartTime(expectedState.getOpenedAt(), expectedState.getPendingOrderTime(),
                execution == null ? null : execution.getCreatedAt());
            String closeProofTimeSource = expectedState.getOpenedAt() != null ? "POSITION_OPENED_AT_SHANGHAI_MINUS_60S"
                : pendingOrderInstant != null ? "PENDING_ORDER_EPOCH"
                : executionCreatedAtInstant != null ? "EXECUTION_CREATED_AT_UTC" : "MISSING";
            Instant to = Instant.now();
            long closeProofWindowAgeMillis = from == null ? -1L : to.toEpochMilli() - from.toEpochMilli();
            long closeProofCutoffEpochMillis = to.minusSeconds(6 * 24 * 3600L).toEpochMilli();
            if (pendingOrderInstant != null && executionCreatedAtInstant != null
                && Math.abs(pendingOrderInstant.toEpochMilli() - executionCreatedAtInstant.toEpochMilli()) > 60_000L) {
                log.warn("待确认退出时间字段不一致，优先使用 epoch 时间 instanceId={} symbol={} pendingOrderTime={} executionCreatedAt={} differenceMillis={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), pendingOrderInstant, executionCreatedAtInstant,
                    pendingOrderInstant.toEpochMilli() - executionCreatedAtInstant.toEpochMilli());
            }
            boolean closeOrderTerminal = order == null || StrategyPendingOrderFacts.isTerminalOrder(order.status());
            boolean supportsCloseProof = "LIVE".equalsIgnoreCase(runtime.credential.getRunMode())
                || "TESTNET".equalsIgnoreCase(runtime.credential.getRunMode());
            if (closeOrderTerminal && supportsCloseProof && !"OPEN".equalsIgnoreCase(expectedPending.pendingAction())
                && exchangeFlatSnapshot && expectedState.getPositionQty() != null
                && expectedState.getPositionQty().signum() > 0 && from != null) {
                try {
                    if (from.toEpochMilli() >= closeProofCutoffEpochMillis && !from.isAfter(to)) {
                        queryStartedAt = System.nanoTime();
                        ExchangeGateway.PositionMode positionMode;
                        try {
                            positionMode = gateway.queryPositionMode(credential);
                        } finally {
                            timing.positionModeMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                        }
                        queryStartedAt = System.nanoTime();
                        List<ExchangeGateway.OrderSnapshot> openOrders;
                        try {
                            openOrders = gateway.queryOrders(credential, runtime.symbol.getSymbol());
                        } finally {
                            timing.openOrdersMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                        }
                        if (positionMode == null) {
                            closeProofReason = "POSITION_MODE_UNKNOWN";
                        } else if (openOrders == null) {
                            closeProofReason = "OPEN_ORDERS_UNKNOWN";
                        } else if (!openOrders.isEmpty()) {
                            closeProofReason = "OPEN_ORDERS_PRESENT";
                        } else {
                            queryStartedAt = System.nanoTime();
                            List<ExchangeGateway.TradeSnapshot> trades;
                            try {
                                // Binance gateway 只有在完整分页成功后才返回；截断、重复或未知结果会抛异常。
                                trades = gateway.queryTrades(credential, runtime.symbol.getSymbol(), new ExchangeGateway.TimeRange(from, to));
                            } finally {
                                timing.tradeHistoryMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                            }
                            BigDecimal expectedCycleQuantity = expectedState.getInitialPositionQty() != null
                                ? expectedState.getInitialPositionQty() : expectedState.getPositionQty();
                            StrategyPendingExecutionProofEvaluator.CloseProofResult proof = StrategyPendingExecutionProofEvaluator.evaluatePendingCloseProof(runtime.symbol.getSymbol(), expectedDirection,
                                expectedCycleQuantity, positionMode, trades, from, to);
                            closeProofReason = proof.reason();
                            closeProofTradeCount = proof.tradeCount();
                            closeProofCloseQuantity = proof.closeQuantity();
                            closeProofIncreaseQuantity = proof.increaseQuantity();
                            closeProofRemainingQuantity = proof.remainingQuantity();
                            if (proof.proven()) {
                                queryStartedAt = System.nanoTime();
                                List<ExchangeGateway.PositionSnapshot> finalSnapshots;
                                try {
                                    finalSnapshots = reconciliationService.refreshSymbolPosition(
                                        runtime.credential, runtime.symbol.getSymbol(), credential);
                                } finally {
                                    timing.positionSnapshotMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                                    timing.positionSnapshotQueries++;
                                }
                                queryStartedAt = System.nanoTime();
                                List<ExchangeGateway.OrderSnapshot> finalOpenOrders;
                                try {
                                    finalOpenOrders = gateway.queryOrders(credential, runtime.symbol.getSymbol());
                                } finally {
                                    timing.openOrdersMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                                }
                                snapshots = finalSnapshots;
                                exchangeFlatSnapshot = StrategyPendingOrderFacts.isVerifiedFlatSnapshot(finalSnapshots, runtime.symbol.getSymbol());
                                closedCloseProven = exchangeFlatSnapshot && finalOpenOrders != null && finalOpenOrders.isEmpty();
                                if (!closedCloseProven) {
                                    closeProofReason = finalOpenOrders == null ? "FINAL_OPEN_ORDERS_UNKNOWN"
                                        : !finalOpenOrders.isEmpty() ? "FINAL_OPEN_ORDERS_PRESENT" : "FINAL_POSITION_NOT_FLAT";
                                } else {
                                    closeProofReason = "COMPLETE_TRADE_HISTORY_AND_FINAL_FLAT_CONFIRMED";
                                }
                            }
                        }
                    } else {
                        closeProofReason = "TRADE_TIME_WINDOW_OUT_OF_RANGE";
                    }
                } catch (RuntimeException ex) {
                    closeProofReason = "EXCHANGE_QUERY_FAILED:" + ex.getClass().getSimpleName();
                    orderQueryFailure = "closeFlatProof " + ex.getClass().getSimpleName();
                }
            } else if (closeOrderTerminal && supportsCloseProof) {
                closeProofReason = !exchangeFlatSnapshot ? "POSITION_NOT_CONFIRMED_FLAT"
                    : expectedState.getPositionQty() == null || expectedState.getPositionQty().signum() <= 0 ? "LOCAL_POSITION_QUANTITY_INVALID"
                    : expectedPending.pendingAction() == null || "OPEN".equalsIgnoreCase(String.valueOf(expectedPending.pendingAction())) ? "NOT_A_CLOSE_ACTION"
                    : from == null ? "EXECUTION_TIME_MISSING" : "NOT_ELIGIBLE";
            }
            if (historicalOrderAbsenceConfirmed && order == null && orderQueryFailure == null
                && "TESTNET".equalsIgnoreCase(runtime.credential.getRunMode())
                && execution != null
                && "CLOSE".equalsIgnoreCase(execution.getOperationType())
                && ("UNKNOWN".equalsIgnoreCase(execution.getExecutionStatus())
                    || executionRecordService.hasVerifiedCloseAbsence(execution))
                && execution.getExchangeOrderId() == null
                && (execution.getExchangeOrderStatus() == null || execution.getExchangeOrderStatus().isBlank())
                && Objects.equals(execution.getCredentialId(), runtime.credential.getId())
                && Objects.equals(execution.getStrategyInstanceId(), runtime.instance.getId())
                && Objects.equals(execution.getSymbol(), runtime.symbol.getSymbol())
                && Objects.equals(execution.getIdempotencyKey(), expectedState.getPendingIdempotencyKey())
                && clientOrderId != null && !clientOrderId.isBlank()
                && Objects.equals(execution.getClientOrderId(), clientOrderId)
                && orderId == null
                && expectedState.getPositionId() != null
                && expectedState.getPositionCycleKey() != null && !expectedState.getPositionCycleKey().isBlank()
                && expectedState.getPositionQty() != null && expectedState.getPositionQty().signum() > 0
                && Set.of("LONG", "SHORT").contains(expectedDirection == null ? "" : expectedDirection.toUpperCase(java.util.Locale.ROOT))) {
                Instant closeAttemptStartedAt = StrategyPendingExecutionProofEvaluator.resolvePendingCloseAttemptStartTime(expectedState.getPendingOrderTime(), execution.getCreatedAt());
                Instant proofTo = Instant.now();
                Instant proofCutoff = proofTo.minusSeconds(6 * 24 * 3600L);
                if (closeAttemptStartedAt == null || !closeAttemptStartedAt.isAfter(proofCutoff)
                    || closeAttemptStartedAt.isAfter(proofTo)) {
                    closeNotExecutedReason = "CLOSE_ATTEMPT_TIME_OUT_OF_RANGE";
                } else {
                    try {
                        queryStartedAt = System.nanoTime();
                        ExchangeGateway.PositionMode positionMode;
                        try {
                            positionMode = gateway.queryPositionMode(credential);
                        } finally {
                            timing.positionModeMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                        }

                        queryStartedAt = System.nanoTime();
                        List<ExchangeGateway.OrderSnapshot> openOrders;
                        try {
                            openOrders = gateway.queryOrders(credential, runtime.symbol.getSymbol());
                        } finally {
                            timing.openOrdersMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                        }

                        queryStartedAt = System.nanoTime();
                        try {
                            snapshots = reconciliationService.refreshSymbolPosition(runtime.credential, runtime.symbol.getSymbol(), credential);
                        } finally {
                            timing.positionSnapshotMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                            timing.positionSnapshotQueries++;
                        }

                        proofTo = Instant.now();
                        Instant proofFrom = closeAttemptStartedAt.minusMillis(1_000L);
                        queryStartedAt = System.nanoTime();
                        List<ExchangeGateway.TradeSnapshot> trades;
                        try {
                            // queryTrades 内部会拆分饱和时间窗口；不完整结果会抛异常，不能被解释为空成交。
                            trades = gateway.queryTrades(credential, runtime.symbol.getSymbol(), new ExchangeGateway.TimeRange(proofFrom, proofTo));
                        } finally {
                            timing.tradeHistoryMs += StrategyPendingOrderFacts.elapsedMillis(queryStartedAt);
                        }

                        StrategyPendingExecutionProofEvaluator.CloseNotExecutedProofResult proof = StrategyPendingExecutionProofEvaluator.evaluatePendingCloseNotExecutedProof(
                            runtime.symbol.getSymbol(), expectedDirection, expectedState.getPositionQty(),
                            positionMode, openOrders, trades, snapshots, closeAttemptStartedAt, proofFrom, proofTo);
                        closeNotExecutedReason = proof.reason();
                        if (proof.proven()) {
                            closeNotExecutedProven = executionRecordService.recordVerifiedCloseAbsence(
                                execution, "完整交易所核验确认本次 CLOSE 请求未产生任何成交",
                                LocalDateTime.now(java.time.ZoneOffset.UTC));
                            if (closeNotExecutedProven) {
                                closeNotExecutedReason = "VERIFIED_AFTER_TWO_CHECKS";
                            } else if (executionRecordService.hasVerifiedAbsencePending(execution)) {
                                closeNotExecutedReason = "FIRST_CONFIRMATION_RECORDED";
                            } else {
                                closeNotExecutedReason = "VERIFICATION_NOT_PERSISTED";
                            }
                        }
                    } catch (RuntimeException ex) {
                        closeNotExecutedReason = "EXCHANGE_QUERY_FAILED:" + ex.getClass().getSimpleName();
                    }
                }
            }
            int closeProofConfirmations = expectedState.getPendingNotFoundConfirmations() == null ? 0 : expectedState.getPendingNotFoundConfirmations();
            if (closeOrderTerminal && supportsCloseProof && !"OPEN".equalsIgnoreCase(expectedPending.pendingAction())
                && closeProofConfirmations % 6 == 0) {
                log.warn("未知退出恢复核验诊断 instanceId={} symbol={} reason={} flatSnapshot={} tradeCount={} closeQty={} increaseQty={} remainingQty={} expectedCycleQty={} positionOpenedAt={} pendingOrderId={} clientOrderId={} executionId={} timeSource={} pendingOrderTime={} executionCreatedAt={} from={} to={} cutoff={} windowAgeMillis={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), closeProofReason, exchangeFlatSnapshot, closeProofTradeCount,
                    closeProofCloseQuantity, closeProofIncreaseQuantity, closeProofRemainingQuantity,
                    expectedState.getInitialPositionQty(), expectedState.getOpenedAt(), orderId, clientOrderId,
                    execution == null ? null : execution.getId(), closeProofTimeSource, pendingOrderInstant, executionCreatedAtInstant,
                    from, to, Instant.ofEpochMilli(closeProofCutoffEpochMillis), closeProofWindowAgeMillis);
            }
            runtime.recordPendingOrderQueryFailure(orderQueryFailure);
            timing.orderFound = order != null;
            timing.orderStatus = order == null ? null : order.status();
            timing.queryFailure = orderQueryFailure;
            if (decisionLogs != null && order != null) {
                long decisionLogStartedAt = System.nanoTime();
                try {
                    decisionLogs.order(runtime.credential.getId(), order);
                } finally {
                    timing.decisionLogMs += StrategyPendingOrderFacts.elapsedMillis(decisionLogStartedAt);
                }
            }
            synchronized (runtime) {
                if (runtime.isClosed() || runtime.state != expectedState || !Objects.equals(expectedPending, PendingExecutionSnapshot.from(runtime.state))) {
                    runtime.requestReconciliation();
                    return true;
                }
                long leaseStartedAt = System.nanoTime();
                boolean leaseAcquired;
                try {
                    leaseAcquired = leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                        runtime.credential.getCredentialRuntimeVersion());
                } finally {
                    timing.finalLeaseCheckMs += StrategyPendingOrderFacts.elapsedMillis(leaseStartedAt);
                }
                if (!leaseAcquired) {
                    return true;
                }
                long applyStartedAt = System.nanoTime();
                try {
                    return applyPendingExecution(callbacks, runtime, execution, order, snapshots, closedOpenProven, closedCloseProven,
                        closeNotExecutedProven, historicalOrderAbsenceConfirmed);
                } finally {
                    timing.stateApplyMs += StrategyPendingOrderFacts.elapsedMillis(applyStartedAt);
                }
            }
        } catch (RuntimeException ex) {
            timing.failure = ex.getClass().getSimpleName();
            throw ex;
        } finally {
            long totalMs = StrategyPendingOrderFacts.elapsedMillis(timing.startedAt);
            if (totalMs >= 1_000L) {
                log.warn("待确认执行核实耗时拆分 instanceId={} credentialId={} symbol={} runMode={} action={} totalMs={} executionRecordMs={} credentialResolveMs={} exactOrderMs={} openOrdersMs={} historicalOrderMs={} positionSnapshotMs={} positionSnapshotQueries={} positionModeMs={} tradeHistoryMs={} decisionLogMs={} finalLeaseCheckMs={} stateApplyMs={} executionFound={} orderFound={} orderStatus={} queryFailure={} closeNotExecutedProven={} closeNotExecutedReason={} failure={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(), expectedPending.pendingAction(),
                    totalMs, timing.executionRecordMs, timing.credentialResolveMs, timing.exactOrderMs, timing.openOrdersMs, timing.historicalOrderMs,
                    timing.positionSnapshotMs, timing.positionSnapshotQueries, timing.positionModeMs, timing.tradeHistoryMs, timing.decisionLogMs,
                    timing.finalLeaseCheckMs, timing.stateApplyMs, timing.executionFound,
                    timing.orderFound, timing.orderStatus, timing.queryFailure, closeNotExecutedProven, closeNotExecutedReason, timing.failure);
            }
        }
    }

    private boolean hasExactPartialOpenPosition(List<ExchangeGateway.PositionSnapshot> snapshots,
                                                ExchangeGateway.OrderSnapshot order, String direction) {
        if (snapshots == null || order.executedQuantity() == null || order.executedQuantity().signum() <= 0) {
            return false;
        }
        boolean matched = false;
        for (ExchangeGateway.PositionSnapshot snapshot : snapshots) {
            if (snapshot == null || snapshot.quantity() == null || !order.symbol().equalsIgnoreCase(snapshot.symbol())) {
                return false;
            }
            if (snapshot.quantity().signum() == 0) {
                continue;
            }
            String side = "BOTH".equalsIgnoreCase(snapshot.side())
                ? snapshot.quantity().signum() > 0 ? "LONG" : "SHORT" : snapshot.side();
            if (matched || !direction.equalsIgnoreCase(side) || snapshot.quantity().abs().compareTo(order.executedQuantity()) != 0) {
                return false;
            }
            matched = true;
        }
        return matched;
    }

    /**
     * 根据已确认的订单与成交推进等待中的策略动作。
     */
    private boolean applyPendingExecution(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, QuantExecutionRecord execution, ExchangeGateway.OrderSnapshot order,
     List<ExchangeGateway.PositionSnapshot> snapshots) {
        return applyPendingExecution(callbacks, runtime, execution, order, snapshots, false);
    }

    private boolean applyPendingExecution(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, QuantExecutionRecord execution, ExchangeGateway.OrderSnapshot order,
                                          List<ExchangeGateway.PositionSnapshot> snapshots, boolean closedOpenProven) {
        return applyPendingExecution(callbacks, runtime, execution, order, snapshots, closedOpenProven, false);
    }

    private boolean applyPendingExecution(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, QuantExecutionRecord execution, ExchangeGateway.OrderSnapshot order,
                                          List<ExchangeGateway.PositionSnapshot> snapshots, boolean closedOpenProven,
                                          boolean closedCloseProven) {
        return applyPendingExecution(callbacks, runtime, execution, order, snapshots, closedOpenProven, closedCloseProven, false);
    }

    private boolean applyPendingExecution(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, QuantExecutionRecord execution, ExchangeGateway.OrderSnapshot order,
                                          List<ExchangeGateway.PositionSnapshot> snapshots, boolean closedOpenProven,
                                          boolean closedCloseProven, boolean closeNotExecutedProven) {
        return applyPendingExecution(callbacks, runtime, execution, order, snapshots, closedOpenProven, closedCloseProven,
            closeNotExecutedProven, false);
    }

    private boolean applyPendingExecution(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, QuantExecutionRecord execution, ExchangeGateway.OrderSnapshot order,
                                          List<ExchangeGateway.PositionSnapshot> snapshots, boolean closedOpenProven,
                                          boolean closedCloseProven, boolean closeNotExecutedProven,
                                          boolean historicalOrderAbsenceConfirmed) {
        if (!runtime.hasPendingAction() || runtime.state == null) {
            return false;
        }
        if ("PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
            return reconcilePaperPendingExecution(callbacks, runtime);
        }
        ExchangeGateway.Credential credential = ExchangeCredentialFactory.from(runtime.credential);
        String pendingKey = runtime.state.getPendingIdempotencyKey();
        if (pendingKey != null && !pendingKey.isBlank()) {
            if (execution != null) {
                boolean changed = false;
                if (runtime.state.getPendingOrderId() == null && execution.getExchangeOrderId() != null) {
                    runtime.state.setPendingOrderId(execution.getExchangeOrderId());
                    changed = true;
                }
                if ((runtime.state.getPendingClientOrderId() == null || runtime.state.getPendingClientOrderId().isBlank()) && execution.getClientOrderId() != null && !execution.getClientOrderId().isBlank()) {
                    runtime.state.setPendingClientOrderId(execution.getClientOrderId());
                    changed = true;
                }
                if (changed) {
                    stateService.save(runtime.state);
                }
            }
        }
        if (runtime.state.getPendingOrderId() == null && (runtime.state.getPendingClientOrderId() == null || runtime.state.getPendingClientOrderId().isBlank())) {
            if (!refreshPendingPosition(runtime, credential, snapshots, null)) {
                return true;
            }
            if (runtime.position != null && "OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                // 只有持仓不是本次订单成交证明；缺少订单身份时保留 pending，不猜测初始数量或归属。
                positionService.updateOtherRecoveryState(runtime.state, true, true);
                stateService.save(runtime.state);
                return true;
            }
            if (execution != null && "FAILED".equalsIgnoreCase(execution.getExecutionStatus())) {
                if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                    releaseFailedOpenEntryGuard(runtime);
                    stateService.markClosedClearingOtherRecovery(runtime.state);
                } else {
                    StrategyRuntimeExecutionState.clearPending(runtime.state);
                    runtime.state.setStatus("OPEN");
                    stateService.save(runtime.state);
                }
                return true;
            }
            positionService.updateOtherRecoveryState(runtime.state, true, "OPEN".equalsIgnoreCase(runtime.state.getPendingAction()));
            stateService.save(runtime.state);
            return true;
        }
        if (order == null) {
            return reconcilePendingExecutionWithoutOrder(callbacks, runtime, execution, snapshots, credential,
                closedCloseProven, closeNotExecutedProven, historicalOrderAbsenceConfirmed);
        }
        if (runtime.plugin instanceof ExclusiveSymbolStrategy) {
            boolean opening = "OPEN".equals(runtime.state.getPendingAction());
            boolean buy = opening ? "LONG".equals(runtime.state.getDirection()) : "SHORT".equals(runtime.state.getDirection());
            if (!StrategyPendingOrderFacts.hasExactOrderIdentity(order, runtime.symbol.getSymbol(),
                    runtime.state.getPendingOrderId(), runtime.state.getPendingClientOrderId())
                || !(buy ? "BUY" : "SELL").equalsIgnoreCase(order.side())) {
                positionService.updateOtherRecoveryState(runtime.state, true, true);
                return true;
            }
        }
        StrategyPendingOrderFacts.OrderStatus orderStatus = StrategyPendingOrderFacts.classifyOrderStatus(order.status());
        if (orderStatus == StrategyPendingOrderFacts.OrderStatus.ACTIVE) {
            return reconcileActivePendingOrder(callbacks, runtime, order, snapshots, credential);
        }
        if (orderStatus == StrategyPendingOrderFacts.OrderStatus.FILLED) {
            return reconcileFilledPendingOrder(callbacks, runtime, execution, order, snapshots, credential, pendingKey,
                closedOpenProven, closedCloseProven);
        }
        if (orderStatus == StrategyPendingOrderFacts.OrderStatus.TERMINAL) {
            return reconcileTerminalPendingOrder(callbacks, runtime, execution, order, snapshots, credential, pendingKey,
                closedCloseProven, order.status());
        }
        return true;
    }

    /** 订单未知时，交易对有仓并不能证明本次开仓成交。退出恢复也不能换用同方向的新仓。 */
    private boolean refreshPendingPosition(ActiveRuntime runtime, ExchangeGateway.Credential credential,
                                           List<ExchangeGateway.PositionSnapshot> snapshots, ExchangeGateway.OrderSnapshot order) {
        QuantPosition position = positionService.loadPosition(runtime.credential, runtime.symbol.getSymbol(), credential, snapshots);
        if (position != null && runtime.plugin instanceof ExclusiveSymbolStrategy) {
            var state = runtime.state;
            boolean opening = "OPEN".equals(state.getPendingAction());
            boolean matches = opening
                ? order != null && order.executedQuantity() != null && order.executedQuantity().signum() > 0
                    && position.getPositionSide().equals(state.getDirection()) && position.getQuantity().compareTo(order.executedQuantity()) == 0
                    && (state.getPositionId() == null || state.getPositionId().equals(position.getId()))
                : !StrategyRuntimePositionService.isExternalPosition(runtime, position);
            if (!matches) {
                runtime.position = null;
                runtime.protection.setPartialOpenVerified(false);
                runtime.invalidatePositionFacts();
                positionService.updateOtherRecoveryState(state, true, true);
                stateService.save(state);
                return false;
            }
        }
        runtime.position = position;
        return true;
    }

    private boolean reconcileActivePendingOrder(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, ExchangeGateway.OrderSnapshot order,
            List<ExchangeGateway.PositionSnapshot> snapshots, ExchangeGateway.Credential credential) {
        if (!refreshPendingPosition(runtime, credential, snapshots, order)) {
            return true;
        }
        runtime.protection.setPartialOpenVerified(false);
        if ("OPEN".equals(runtime.state.getPendingAction()) && order.executedQuantity() != null && order.executedQuantity().signum() > 0
            && runtime.position != null && runtime.state.getDirection() != null
            && runtime.state.getDirection().equalsIgnoreCase(runtime.position.getPositionSide())
            && runtime.symbol.getSymbol().equalsIgnoreCase(order.symbol())
            && ("LONG".equalsIgnoreCase(runtime.state.getDirection()) ? "BUY" : "SELL").equalsIgnoreCase(order.side())
            && runtime.position.getQuantity().compareTo(order.executedQuantity()) == 0
            && order.orderId() != null && order.orderId().equals(runtime.state.getPendingOrderId())
            && (runtime.state.getPendingClientOrderId() == null || runtime.state.getPendingClientOrderId().equals(order.clientOrderId()))
            && runtime.position.getEntryPrice() != null && runtime.position.getEntryPrice().signum() > 0
            && runtime.state.getPositionCycleKey() != null && runtime.state.getFrozenLeverage() != null
            && runtime.state.getFrozenLeverage() > 0) {
            boolean firstVerifiedPartial = runtime.state.getPositionId() == null;
            runtime.state.setPositionId(runtime.position.getId());
            runtime.state.setPositionQty(runtime.position.getQuantity());
            runtime.state.setEntryPrice(runtime.position.getEntryPrice());
            if (firstVerifiedPartial) {
                // Discard the planned quote. The exact owned exchange quantity is confirmed above.
                runtime.state.setHighestPriceSinceEntry(runtime.position.getEntryPrice());
                runtime.state.setLowestPriceSinceEntry(runtime.position.getEntryPrice());
                Instant verifiedAt = order.updateTime() == null
                    ? Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode())) : order.updateTime();
                runtime.state.setOpenedAt(LocalDateTime.ofInstant(verifiedAt, ZoneId.of("Asia/Shanghai")));
            }
            StrategyRuntimeExecutionState.freezeOrderEntryPrice(runtime.state, order, !firstVerifiedPartial);
            runtime.protection.setPartialOpenVerified(runtime.state.getEntryPrice() != null && runtime.state.getEntryPrice().signum() > 0);
            runtime.position.setProtectionCycleKey(runtime.state.getPositionCycleKey());
        }
        runtime.state.setPendingNotFoundConfirmations(0);
        stateService.save(runtime.state);
        if (runtime.protection.isPartialOpenVerified()) {
            // 首次部分成交已与交易所持仓事实精确匹配：立即异步建立覆盖当前实际持仓量的硬止损，
            // 不等待开仓订单完全 FILLED；动态止盈仍等待完整成交及冻结参数。
            protectionService.ensureHardStop(callbacks, runtime);
            log.info("开仓部分成交已核实，立即提交硬止损保护 instanceId={} credentialId={} symbol={} orderId={} executedQuantity={} positionQuantity={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), order.orderId(),
                order.executedQuantity(), runtime.position.getQuantity());
        }
        return true;
    }

    private boolean reconcileFilledPendingOrder(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, QuantExecutionRecord execution,
            ExchangeGateway.OrderSnapshot order, List<ExchangeGateway.PositionSnapshot> snapshots,
            ExchangeGateway.Credential credential, String pendingKey, boolean closedOpenProven, boolean closedCloseProven) {
        runtime.state.setPendingNotFoundConfirmations(0);
        if (!refreshPendingPosition(runtime, credential, snapshots, order)) {
            return true;
        }
        ProtectionOrderJournalService.ConfirmedProtectionFill concurrentProtectionFill = null;
        if (runtime.position == null && "MANUAL_CLOSE".equalsIgnoreCase(runtime.state.getPendingAction())) {
            BigDecimal beforeQty = runtime.state.getPositionQty();
            BigDecimal executedQty = order.executedQuantity();
            if (beforeQty == null || executedQty == null || executedQty.signum() <= 0 || executedQty.compareTo(beforeQty) > 0) {
                positionService.updateOtherRecoveryState(runtime.state, true, true);
                stateService.save(runtime.state);
                return true;
            }
            BigDecimal additionalProtectedClose = beforeQty.subtract(executedQty);
            if (additionalProtectedClose.signum() > 0) {
                concurrentProtectionFill = manualCloseProtectionFillService.confirmedManualCloseProtectionFill(runtime, execution, additionalProtectedClose);
                if (concurrentProtectionFill == null) {
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
                    stateService.save(runtime.state);
                    log.warn("人工平仓订单已成交且交易所空仓，但额外减仓缺少精确保护子订单事实，继续保留恢复门禁 instanceId={} symbol={} orderId={} manualExecuted={} additionalClosed={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), order.orderId(), executedQty, additionalProtectedClose);
                    return true;
                }
            }
        } else if (runtime.position == null && !"OPEN".equalsIgnoreCase(runtime.state.getPendingAction())
            && runtime.state.getPositionQty() != null && order.executedQuantity() != null
            && order.executedQuantity().signum() > 0
            && order.executedQuantity().compareTo(runtime.state.getPositionQty()) < 0) {
            positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
            return true;
        }
        if (!"OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
            positionSettlementService.blockCloseCandleAtExchangeTime(runtime, order.updateTime());
        }
        if (runtime.position != null) {
            return reconcileFilledOrderWithPosition(callbacks, runtime, execution, order, pendingKey, closedCloseProven, concurrentProtectionFill);
        }
        return reconcileFilledOrderWithoutPosition(runtime, order, closedOpenProven, closedCloseProven, concurrentProtectionFill);
    }

    private boolean reconcileFilledOrderWithoutPosition(ActiveRuntime runtime, ExchangeGateway.OrderSnapshot order,
            boolean closedOpenProven, boolean closedCloseProven,
            ProtectionOrderJournalService.ConfirmedProtectionFill concurrentProtectionFill) {
        if (!"OPEN".equalsIgnoreCase(runtime.state.getPendingAction()) && !closedCloseProven) {
            positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
            log.warn("退出订单已终态但完整平仓证明未成立，继续保留策略名额 instanceId={} symbol={} orderId={} status={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), order.orderId(), order.status());
            return true;
        }
        if ("OPEN".equals(runtime.state.getPendingAction())) {
            if (closedOpenProven) {
                // 成交归属已确认，保护单清理失败时只保留保护恢复来源。
                positionSettlementService.blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime());
                positionService.updateOtherRecoveryState(runtime.state, false, false);
                if (protectionCleanupService.cancelStaleProtection(runtime)) {
                    stateService.markClosedClearingOtherRecovery(runtime.state);
                    runtime.state = stateService.findByInstance(runtime.instance.getId());
                    log.info("待确认开仓恢复完成：开平仓成交完整且交易所空仓 instanceId={} symbol={} orderId={}", runtime.instance.getId(), runtime.symbol.getSymbol(), order.orderId());
                }
                return true;
            }
            positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
            return true;
        }
        BigDecimal closedQuantity = order.executedQuantity();
        BigDecimal entryPrice = runtime.state.getEntryPrice();
        BigDecimal closePrice = order.averagePrice();
        BigDecimal profitAmount = StrategyRuntimeCalculations.calculateProfitAmount(runtime.state.getDirection(), closePrice, entryPrice, closedQuantity);
        BigDecimal profitRate = closePrice == null || entryPrice == null ? null
            : StrategyRuntimeCalculations.leveragedReturnRate(runtime, runtime.state.getDirection(), closePrice, entryPrice);
        Instant closeTime = order.updateTime() == null ? Instant.now() : order.updateTime();
        Instant closeKlineOpenTime = StrategyRuntimeCalculations.klineOpenAt(closeTime, runtime.strategySymbol.getIntervalCode());
        if (runtime.state.getPendingOrderId() == null) {
            runtime.state.setPendingOrderId(order.orderId());
        }
        if (!positionSettlementService.completeConfirmedClose(runtime, closeKlineOpenTime, runtime.state.getDirection(), closedQuantity,
            entryPrice, closePrice, profitAmount, profitRate, runtime.state.getPendingAction(),
            "策略平仓订单经异步恢复确认全部成交",
            "FIRST_TAKE_PROFIT".equalsIgnoreCase(runtime.state.getPendingAction()), closedQuantity)) {
            return true;
        }
        if (concurrentProtectionFill != null) {
            manualCloseProtectionFillService.notifyConcurrentProtectionFillSafely(runtime, concurrentProtectionFill);
        }
        return true;
    }

    /**
     * 处理交易所仍有持仓时的已成交订单恢复；开仓确认与减仓确认均保留原有状态转换顺序。
     */
    private boolean reconcileFilledOrderWithPosition(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, QuantExecutionRecord execution,
            ExchangeGateway.OrderSnapshot order, String pendingKey, boolean closedCloseProven,
            ProtectionOrderJournalService.ConfirmedProtectionFill concurrentProtectionFill) {
        if ("OPEN".equals(runtime.state.getPendingAction())) {
            return reconcileFilledOpenOrderWithPosition(callbacks, runtime, execution, order, pendingKey);
        }
        return reconcileFilledCloseOrderWithPosition(callbacks, runtime, execution, order, closedCloseProven, concurrentProtectionFill);
    }

    private boolean reconcileFilledOpenOrderWithPosition(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, QuantExecutionRecord execution,
            ExchangeGateway.OrderSnapshot order, String pendingKey) {
                runtime.state.setPositionId(runtime.position.getId());
                runtime.state.setPositionQty(runtime.position.getQuantity());
                runtime.state.setEntryPrice(runtime.position.getEntryPrice());
                Long expectedOpenOrderId = runtime.state.getPendingOrderId() == null && execution != null
                    ? execution.getExchangeOrderId() : runtime.state.getPendingOrderId();
                String expectedOpenClientOrderId = runtime.state.getPendingClientOrderId() == null && execution != null
                    ? execution.getClientOrderId() : runtime.state.getPendingClientOrderId();
                if (!StrategyPendingOrderFacts.isConfirmedOpenFill(order, runtime.symbol.getSymbol(), runtime.state.getDirection(),
                        expectedOpenOrderId, expectedOpenClientOrderId, runtime.position.getPositionSide(), runtime.position.getQuantity())) {
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
                    stateService.save(runtime.state);
                    return true;
                }
                if (org.dromara.quant.execution.TradeTimingTelemetry.enabled(runtime.credential.getRunMode()) && "FILLED".equalsIgnoreCase(order.status())
                    && "SINGLE".equals(runtime.state.getLegKey())) {
                    org.dromara.quant.execution.TradeTimingTelemetry.stage(runtime.credential.getRunMode(),"OPEN_FILLED_RECOVERY_VERIFIED",
                        runtime.instance.getId(), null, runtime.state.getDirection(), runtime.position.getId(),
                        runtime.state.getPositionCycleKey(), null, order.clientOrderId(), order.orderId(), null);
                }
                runtime.state.setInitialPositionQty(order.executedQuantity());
                runtime.state.setInitialMargin(runtime.position.getMargin());
                protectionService.freezeFilledProtection(runtime);
                StrategyRuntimeExecutionState.freezeOrderEntryPrice(runtime.state, order, runtime.protection.isPartialOpenVerified());
                runtime.state.setStatus("OPEN");
                runtime.state.setProtectionRecoveryRequired(true);
                runtime.state.setRecoveryRequired(true);
                runtime.protection.setDegraded(true);
                BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
                int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
                Instant openTime = order.updateTime() != null ? order.updateTime()
                    : Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
                runtime.state.setOpenedAt(LocalDateTime.ofInstant(openTime, ZoneId.of("Asia/Shanghai")));
                String confirmedOpenKey = pendingKey == null || pendingKey.isBlank()
                    ? execution == null ? null : execution.getIdempotencyKey() : pendingKey;
                if (confirmedOpenKey == null || confirmedOpenKey.isBlank()) {
                    log.warn("未知开仓恢复已确认成交，但缺少原始幂等键，跳过开仓通知 instanceId={} symbol={} orderId={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), order.orderId());
                } else {
                    ConfirmedOpenExecution confirmedOpen = StrategyRuntimeExecutionState.createConfirmedOpenExecution(runtime, confirmedOpenKey, order, openTime);
                    StrategyContext notificationContext = contextService.recoveryContext(runtime);
                    StrategyOpenNotification notification = protectionService.openNotificationSnapshot(confirmedOpen, runtime, leverage,
                        openRatio, "未知执行恢复后确认开仓成交", notificationContext);
                    runtimeNotificationService.appendOpenNotificationSnapshot(runtime.state, notification);
                }
                StrategyRuntimeExecutionState.clearPending(runtime.state);
                runtime.protection.setPartialOpenVerified(false);
                positionService.updateOtherRecoveryState(runtime.state, false, false);
                try (var timing = org.dromara.quant.runtime.telemetry.SingleOpenCommitTelemetry.begin(
                    "FILLED".equalsIgnoreCase(order.status()) ? runtime.credential.getRunMode() : null,
                    runtime.state, order.clientOrderId(), order.orderId())) {
                    stateService.save(runtime.state);
                }
                protectionService.ensureHardStop(callbacks, runtime);
                BigDecimal current = runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) != null ? runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) : runtime.position.getMarkPrice();
                if (current != null && current.signum() > 0) {
                    protectionService.syncPluginProtections(callbacks, runtime, contextService.buildContext(runtime, current, new ExchangeGateway.MarketEvent("RECOVERY", runtime.symbol.getSymbol(),
                     runtime.strategySymbol.getIntervalCode(), current, null, Instant.now())));
                }
                if (runtime.state.getOpenNotificationSnapshot() != null) {
                    runtimeNotificationService.notifyOpenSafely(null, runtime);
                }
        return true;
    }

    private boolean reconcileFilledCloseOrderWithPosition(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, QuantExecutionRecord execution,
            ExchangeGateway.OrderSnapshot order, boolean closedCloseProven,
            ProtectionOrderJournalService.ConfirmedProtectionFill concurrentProtectionFill) {
                BigDecimal beforeQty = runtime.state.getPositionQty();
                BigDecimal executedQty = order.executedQuantity();
                BigDecimal actualRemaining = runtime.position == null ? BigDecimal.ZERO : runtime.position.getQuantity();
                StrategyPendingOrderFacts.CloseFillQuantities quantities =
                    StrategyPendingOrderFacts.calculateConfirmedCloseFillQuantities(beforeQty, executedQty, actualRemaining,
                        runtime.state.getDirection(), runtime.position == null ? null : runtime.position.getPositionSide(),
                        closedCloseProven);
                if (quantities == null) {
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
                    stateService.save(runtime.state);
                    return true;
                }
                BigDecimal additionalProtectedClose = quantities.additionalProtectedClose();
                String completedAction = runtime.state.getPendingAction();
                if (additionalProtectedClose.signum() > 0 && "MANUAL_CLOSE".equalsIgnoreCase(completedAction)) {
                    concurrentProtectionFill = manualCloseProtectionFillService.confirmedManualCloseProtectionFill(runtime, execution, additionalProtectedClose);
                    if (concurrentProtectionFill == null) {
                        positionService.updateOtherRecoveryState(runtime.state, true, true);
                        stateService.save(runtime.state);
                        log.warn("人工平仓订单成交量与实际持仓减少量不一致，未找到数量完全匹配的保护子订单事实，继续保留恢复门禁 instanceId={} symbol={} orderId={} manualExecuted={} additionalClosed={}",
                            runtime.instance.getId(), runtime.symbol.getSymbol(), order.orderId(), executedQty, additionalProtectedClose);
                        return true;
                    }
                } else if (additionalProtectedClose.signum() > 0) {
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
                    stateService.save(runtime.state);
                    log.warn("非人工退出订单成交量与实际持仓减少量不一致，拒绝吞并未归属减仓 instanceId={} symbol={} orderId={} action={} executed={} additionalClosed={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), order.orderId(), completedAction, executedQty, additionalProtectedClose);
                    return true;
                }
                if (runtime.state.getPendingOrderId() == null) {
                    runtime.state.setPendingOrderId(order.orderId());
                }
                BigDecimal closePrice = order.averagePrice();
                BigDecimal entryPrice = runtime.state.getEntryPrice();
                BigDecimal profitAmount = StrategyRuntimeCalculations.calculateProfitAmount(runtime.state.getDirection(), closePrice, entryPrice, executedQty);
                BigDecimal profitRate = closePrice == null || entryPrice == null ? null
                    : StrategyRuntimeCalculations.leveragedReturnRate(runtime, runtime.state.getDirection(), closePrice, entryPrice);
                Instant closeTime = order.updateTime() == null ? Instant.now() : order.updateTime();
                Instant closeKlineOpenTime = StrategyRuntimeCalculations.klineOpenAt(closeTime, runtime.strategySymbol.getIntervalCode());
                if (!positionSettlementService.completeConfirmedClose(runtime, closeKlineOpenTime, runtime.state.getDirection(), executedQty,
                    entryPrice, closePrice, profitAmount, profitRate, completedAction, "策略平仓订单经异步恢复确认成交",
                    "FIRST_TAKE_PROFIT".equalsIgnoreCase(completedAction), executedQty)) {
                    return true;
                }
                if (concurrentProtectionFill != null) {
                    manualCloseProtectionFillService.notifyConcurrentProtectionFillSafely(runtime, concurrentProtectionFill);
                }
                if (runtime.position != null) {
                    protectionService.ensureHardStop(callbacks, runtime);
                    BigDecimal current = runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) != null ? runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) : runtime.position.getMarkPrice();
                    if (current != null && current.signum() > 0) {
                        protectionService.syncPluginProtections(callbacks, runtime, contextService.buildContext(runtime, current, new ExchangeGateway.MarketEvent("RECOVERY", runtime.symbol.getSymbol(),
                         runtime.strategySymbol.getIntervalCode(), current, null, Instant.now())));
                    }
                }
        return true;
    }

    private boolean reconcileTerminalOpenFill(ActiveRuntime runtime, QuantExecutionRecord execution,
            ExchangeGateway.OrderSnapshot order, BigDecimal executed) {
        Long expectedOpenOrderId = runtime.state.getPendingOrderId() == null && execution != null
            ? execution.getExchangeOrderId() : runtime.state.getPendingOrderId();
        String expectedOpenClientOrderId = runtime.state.getPendingClientOrderId() == null && execution != null
            ? execution.getClientOrderId() : runtime.state.getPendingClientOrderId();
        if (!StrategyPendingOrderFacts.matchesConfirmedOpenOrder(order, runtime.symbol.getSymbol(), runtime.state.getDirection(),
                expectedOpenOrderId, expectedOpenClientOrderId)
            || runtime.position == null || runtime.state.getDirection() == null
            || !runtime.state.getDirection().equalsIgnoreCase(runtime.position.getPositionSide())
            || runtime.position.getQuantity().compareTo(executed) != 0) {
            positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
            return false;
        }
        runtime.state.setPositionId(runtime.position.getId());
        runtime.state.setPositionQty(executed);
        runtime.state.setInitialPositionQty(executed);
        runtime.state.setEntryPrice(runtime.position.getEntryPrice());
        runtime.state.setInitialMargin(runtime.position.getMargin());
        protectionService.freezeFilledProtection(runtime);
        // The terminal update is at or after the partial fills. Without exact first-fill time,
        // use that conservative watermark, never the earlier reservation timestamp.
        Instant openTime = order.updateTime() == null
            ? Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode())) : order.updateTime();
        runtime.state.setOpenedAt(LocalDateTime.ofInstant(openTime, ZoneId.of("Asia/Shanghai")));
        return true;
    }

    private record TerminalCloseFillReconciliation(boolean confirmed,
            ProtectionOrderJournalService.ConfirmedProtectionFill concurrentProtectionFill) {
    }

    private TerminalCloseFillReconciliation reconcileTerminalCloseFill(ActiveRuntime runtime,
            QuantExecutionRecord execution, ExchangeGateway.OrderSnapshot order, BigDecimal executed,
            BigDecimal beforeQty) {
        BigDecimal actualRemaining = runtime.position == null ? BigDecimal.ZERO : runtime.position.getQuantity();
        StrategyPendingOrderFacts.CloseFillQuantities quantities =
            StrategyPendingOrderFacts.calculateCloseFillQuantities(beforeQty, executed, actualRemaining);
        if (runtime.state.getDirection() == null
            || runtime.position != null && !runtime.state.getDirection().equalsIgnoreCase(runtime.position.getPositionSide())
            || quantities == null) {
            positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
            return new TerminalCloseFillReconciliation(false, null);
        }
        BigDecimal additionalProtectedClose = quantities.additionalProtectedClose();
        ProtectionOrderJournalService.ConfirmedProtectionFill concurrentProtectionFill = null;
        if (additionalProtectedClose.signum() > 0 && "MANUAL_CLOSE".equalsIgnoreCase(runtime.state.getPendingAction())) {
            concurrentProtectionFill = manualCloseProtectionFillService.confirmedManualCloseProtectionFill(runtime, execution, additionalProtectedClose);
            if (concurrentProtectionFill == null) {
                positionService.updateOtherRecoveryState(runtime.state, true, true);
                stateService.save(runtime.state);
                log.warn("人工平仓订单部分成交后持仓额外减少，但缺少精确保护子订单事实，继续保留恢复门禁 instanceId={} symbol={} orderId={} manualExecuted={} additionalClosed={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), order.orderId(), executed, additionalProtectedClose);
                return new TerminalCloseFillReconciliation(false, null);
            }
        } else if (additionalProtectedClose.signum() > 0) {
            positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
            log.warn("非人工退出订单终态部分成交后持仓额外减少，拒绝吞并未归属减仓 instanceId={} symbol={} orderId={} action={} manualExecuted={} additionalClosed={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), order.orderId(), runtime.state.getPendingAction(), executed, additionalProtectedClose);
            return new TerminalCloseFillReconciliation(false, null);
        }
        if ("FIRST_TAKE_PROFIT".equalsIgnoreCase(runtime.state.getPendingAction())) {
            PositionProtectionState.confirmLocalFirstProfit(runtime.state, executed);
        }
        return new TerminalCloseFillReconciliation(true, concurrentProtectionFill);
    }

    private TerminalCloseFillReconciliation reconcileTerminalZeroFillClose(ActiveRuntime runtime,
            QuantExecutionRecord execution, BigDecimal beforeQty) {
        BigDecimal actualRemaining = runtime.position == null ? BigDecimal.ZERO : runtime.position.getQuantity();
        StrategyPendingOrderFacts.CloseFillQuantities quantities =
            StrategyPendingOrderFacts.calculateCloseFillQuantities(beforeQty, BigDecimal.ZERO, actualRemaining);
        if (runtime.state.getDirection() == null || quantities == null) {
            positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
            return new TerminalCloseFillReconciliation(false, null);
        }
        BigDecimal additionalProtectedClose = quantities.additionalProtectedClose();
        ProtectionOrderJournalService.ConfirmedProtectionFill concurrentProtectionFill = null;
        if (additionalProtectedClose.signum() > 0 && "MANUAL_CLOSE".equalsIgnoreCase(runtime.state.getPendingAction())) {
            concurrentProtectionFill = manualCloseProtectionFillService.confirmedManualCloseProtectionFill(runtime, execution, additionalProtectedClose);
            if (concurrentProtectionFill == null) {
                positionService.updateOtherRecoveryState(runtime.state, true, true);
                stateService.save(runtime.state);
                log.warn("人工平仓订单未成交但持仓已减少，缺少精确保护子订单事实，继续保留恢复门禁 instanceId={} symbol={} additionalClosed={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), additionalProtectedClose);
                return new TerminalCloseFillReconciliation(false, null);
            }
        } else if (additionalProtectedClose.signum() > 0) {
            positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
            return new TerminalCloseFillReconciliation(false, null);
        }
        return new TerminalCloseFillReconciliation(true, concurrentProtectionFill);
    }

    private boolean reconcileTerminalPendingOrder(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, QuantExecutionRecord execution,
            ExchangeGateway.OrderSnapshot order, List<ExchangeGateway.PositionSnapshot> snapshots,
            ExchangeGateway.Credential credential, String pendingKey, boolean closedCloseProven, String status) {
        BigDecimal executed = order.executedQuantity();
        if (executed == null) {
            positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
            return true;
        }
        BigDecimal beforeQty = runtime.state.getPositionQty();
        if (!refreshPendingPosition(runtime, credential, snapshots, order)) {
            return true;
        }
        ProtectionOrderJournalService.ConfirmedProtectionFill concurrentProtectionFill = null;
        if (executed.signum() > 0) {
            if (!"OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                positionSettlementService.blockCloseCandleAtExchangeTime(runtime, order.updateTime());
            }
            if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                if (!reconcileTerminalOpenFill(runtime, execution, order, executed)) {
                    return true;
                }
            } else {
                TerminalCloseFillReconciliation closeFill = reconcileTerminalCloseFill(runtime, execution, order, executed, beforeQty);
                if (!closeFill.confirmed()) {
                    return true;
                }
                concurrentProtectionFill = closeFill.concurrentProtectionFill();
            }
            if (runtime.position == null && !"OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                positionSettlementService.blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime());
            }
        } else {
            if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                if (runtime.position != null) {
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
                    stateService.save(runtime.state);
                    return true;
                }
            } else if (!closedCloseProven || runtime.position != null || "MANUAL_CLOSE".equalsIgnoreCase(runtime.state.getPendingAction())) {
                // 普通退出可以用完整周期成交和最终空仓证明结案，人工平仓仍需独立归属核验。
                TerminalCloseFillReconciliation closeFill = reconcileTerminalZeroFillClose(runtime, execution, beforeQty);
                if (!closeFill.confirmed()) {
                    return true;
                }
                concurrentProtectionFill = closeFill.concurrentProtectionFill();
            } else {
                positionSettlementService.blockCloseCandleAtExchangeTime(runtime, Instant.now());
            }
        }
        if (!"OPEN".equalsIgnoreCase(runtime.state.getPendingAction()) && runtime.position == null && !closedCloseProven) {
            positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
            log.warn("退出订单终态但空仓成交证明未成立，继续保留策略名额 instanceId={} symbol={} orderId={} status={} executedQuantity={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), order.orderId(), status, executed);
            return true;
        }
        if (!"OPEN".equalsIgnoreCase(runtime.state.getPendingAction()) && executed.signum() > 0) {
            if (runtime.state.getPendingOrderId() == null) {
                runtime.state.setPendingOrderId(order.orderId());
            }
            runtimeNotificationService.notifyClose(runtime, runtime.state.getDirection(), executed, runtime.state.getEntryPrice(),
                order.averagePrice(), null, null, runtime.state.getPendingAction(), "策略平仓订单部分成交后终止，经交易所确认");
        }
        boolean recoveredOpenFill = "OPEN".equalsIgnoreCase(runtime.state.getPendingAction())
            && executed.signum() > 0 && runtime.position != null;
        boolean recoveredCloseFill = !"OPEN".equalsIgnoreCase(runtime.state.getPendingAction())
            && (executed.signum() > 0 || concurrentProtectionFill != null) && runtime.position != null;
        if (recoveredOpenFill) {
            runtime.state.setProtectionRecoveryRequired(true);
            runtime.state.setRecoveryRequired(true);
            runtime.protection.setDegraded(true);
            String confirmedOpenKey = pendingKey == null || pendingKey.isBlank()
                ? execution == null ? null : execution.getIdempotencyKey() : pendingKey;
            if (confirmedOpenKey != null && !confirmedOpenKey.isBlank()) {
                BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null
                    ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
                int leverage = runtime.strategySymbol.getLeverage() == null
                    ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
                ConfirmedOpenExecution confirmedOpen = StrategyRuntimeExecutionState.createConfirmedOpenExecution(runtime, confirmedOpenKey, order,
                    order.updateTime() == null ? Instant.now() : order.updateTime());
                StrategyOpenNotification notification = protectionService.openNotificationSnapshot(confirmedOpen, runtime, leverage,
                    openRatio, "开仓订单终态部分成交后确认持仓", contextService.recoveryContext(runtime));
                runtimeNotificationService.appendOpenNotificationSnapshot(runtime.state, notification);
            }
        }
        if (recoveredOpenFill) {
            StrategyRuntimeExecutionState.freezeOrderEntryPrice(runtime.state, order, true);
            positionService.updateOtherRecoveryState(runtime.state, true, false);
            runtime.protection.setDegraded(true);
        }
        StrategyRuntimeExecutionState.clearPending(runtime.state);
        runtime.protection.setPartialOpenVerified(false);
        if (runtime.position != null) {
            runtime.state.setStatus("OPEN");
            if (!recoveredOpenFill) {
                // 退出订单终态部分成交后，以已核实的最新持仓数量覆盖旧数量，
                // 否则人工部分平仓会留下过期 positionQty，后续保护同步也会沿用旧目标。
                if (executed.signum() > 0 || concurrentProtectionFill != null) {
                    StrategyManualCloseReservationFacts.syncRecoveredClosePositionQuantity(runtime.state, runtime.position);
                }
                positionService.updateOtherRecoveryState(runtime.state, false, false);
            }
            stateService.save(runtime.state);
            if (recoveredOpenFill) {
                String confirmedOpenKey = pendingKey == null || pendingKey.isBlank()
                    ? execution == null ? null : execution.getIdempotencyKey() : pendingKey;
                BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null
                    ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
                int leverage = runtime.strategySymbol.getLeverage() == null
                    ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
                protectionService.ensureHardStop(callbacks, runtime);
                BigDecimal current = runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) != null ? runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) : runtime.position.getMarkPrice();
                if (current != null && current.signum() > 0) {
                    protectionService.syncPluginProtections(callbacks, runtime, contextService.buildContext(runtime, current, new ExchangeGateway.MarketEvent("RECOVERY",
                        runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(), current, null, Instant.now())));
                }
                if (confirmedOpenKey == null || confirmedOpenKey.isBlank()) {
                    log.warn("终态部分成交恢复已确认持仓，但缺少原始幂等键，跳过开仓通知 instanceId={} symbol={} orderId={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), order.orderId());
                } else if (runtime.state.getOpenNotificationSnapshot() != null) {
                runtimeNotificationService.notifyOpenSafely(null, runtime);
                }
            } else if (recoveredCloseFill) {
                protectionService.ensureHardStop(callbacks, runtime);
                BigDecimal current = runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) != null ? runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) : runtime.position.getMarkPrice();
                if (current != null && current.signum() > 0) {
                    protectionService.syncPluginProtections(callbacks, runtime, contextService.buildContext(runtime, current, new ExchangeGateway.MarketEvent("RECOVERY",
                        runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(), current, null, Instant.now())));
                }
            }
        } else {
            if (!protectionCleanupService.cancelStaleProtection(runtime)) {
                return true;
            }
            stateService.markClosed(runtime.state);
        }
        if (concurrentProtectionFill != null) {
            manualCloseProtectionFillService.notifyConcurrentProtectionFillSafely(runtime, concurrentProtectionFill);
        }
        return true;
    }

    private boolean reconcilePendingExecutionWithoutOrder(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, QuantExecutionRecord execution,
            List<ExchangeGateway.PositionSnapshot> snapshots, ExchangeGateway.Credential credential,
            boolean closedCloseProven, boolean closeNotExecutedProven, boolean historicalOrderAbsenceConfirmed) {
        if (closeNotExecutedProven && execution != null
            && executionRecordService.hasVerifiedCloseAbsence(execution)
            && "TESTNET".equalsIgnoreCase(runtime.credential.getRunMode())
            && runtime.state.getPositionId() != null
            && runtime.state.getPositionCycleKey() != null && !runtime.state.getPositionCycleKey().isBlank()) {
            QuantPosition verifiedPosition = positionService.loadPosition(runtime.credential, runtime.symbol.getSymbol(), credential, snapshots);
            boolean positionMatches = verifiedPosition != null
                && runtime.state.getPositionId().equals(verifiedPosition.getId())
                && runtime.symbol.getSymbol().equalsIgnoreCase(verifiedPosition.getSymbol())
                && runtime.state.getDirection() != null
                && runtime.state.getDirection().equalsIgnoreCase(verifiedPosition.getPositionSide())
                && runtime.state.getPositionQty() != null
                && verifiedPosition.getQuantity() != null
                && verifiedPosition.getQuantity().compareTo(runtime.state.getPositionQty()) == 0;
            if (!positionMatches) {
                positionService.updateOtherRecoveryState(runtime.state, true, true);
                stateService.save(runtime.state);
                log.warn("CLOSE 未执行证明已成立，但本地持仓身份或数量与策略周期不一致，继续保留恢复阻断 instanceId={} symbol={} positionId={} stateQuantity={} localPositionId={} localQuantity={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.state.getPositionId(), runtime.state.getPositionQty(),
                    verifiedPosition == null ? null : verifiedPosition.getId(),
                    verifiedPosition == null ? null : verifiedPosition.getQuantity());
                return true;
            }

            QuantStrategyPositionState recoveredState = new QuantStrategyPositionState();
            BeanUtils.copyProperties(runtime.state, recoveredState);
            StrategyRuntimeExecutionState.clearPending(recoveredState);
            recoveredState.setStatus("OPEN");
            recoveredState.setPositionQty(verifiedPosition.getQuantity());
            // 先解除未知执行身份，但保持恢复标志，直到硬止损和动态保护整轮重新确认。
            positionService.updateOtherRecoveryState(recoveredState, true, false);
            stateService.save(recoveredState);

            runtime.state = recoveredState;
            runtime.position = verifiedPosition;
            runtime.position.setProtectionCycleKey(recoveredState.getPositionCycleKey());
            runtime.protection.setDegraded(true);
            protectionService.ensureHardStop(callbacks, runtime);
            BigDecimal current = runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) != null ? runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) : runtime.position.getMarkPrice();
            if (current != null && current.signum() > 0) {
                protectionService.syncPluginProtections(callbacks, runtime, contextService.buildContext(runtime, current,
                    new ExchangeGateway.MarketEvent("RECOVERY", runtime.symbol.getSymbol(),
                        runtime.strategySymbol.getIntervalCode(), current, null, Instant.now())));
            }
            log.warn("未知 CLOSE 请求已通过双重完整核验确认未执行，恢复原持仓并重新同步保护 instanceId={} symbol={} positionId={} positionCycleKey={} quantity={} pendingAction={} executionId={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), recoveredState.getPositionId(),
                recoveredState.getPositionCycleKey(), recoveredState.getPositionQty(), runtime.state.getPendingAction(),
                execution.getId());
            return false;
        }
        if (closedCloseProven && snapshots != null && snapshots.stream().allMatch(p -> runtime.symbol.getSymbol().equalsIgnoreCase(p.symbol())

            && p.quantity() != null && p.quantity().signum() == 0)) {
            // 仅在账户空仓、完整成交数量与原持仓完全吻合且普通活动订单为空后，才允许结束未知退出。
            BigDecimal recoveredPositionQty = runtime.state.getPositionQty();
            if ("MANUAL_CLOSE".equalsIgnoreCase(runtime.state.getPendingAction())) {
                boolean closeAbsenceAlreadyVerified = execution != null
                    && executionRecordService.hasVerifiedCloseAbsence(execution);
                boolean manualCloseIdentityMatches = execution != null
                    && "CLOSE".equalsIgnoreCase(execution.getOperationType())
                    && execution.getExchangeOrderId() == null
                    && (execution.getExchangeOrderStatus() == null || execution.getExchangeOrderStatus().isBlank())
                    && Objects.equals(execution.getCredentialId(), runtime.credential.getId())
                    && Objects.equals(execution.getStrategyInstanceId(), runtime.instance.getId())
                    && Objects.equals(execution.getSymbol(), runtime.symbol.getSymbol())
                    && Objects.equals(execution.getPositionId(), runtime.state.getPositionId())
                    && Objects.equals(execution.getPositionCycleKey(), runtime.state.getPositionCycleKey())
                    && Objects.equals(execution.getIdempotencyKey(), runtime.state.getPendingIdempotencyKey())
                    && Objects.equals(execution.getClientOrderId(), runtime.state.getPendingClientOrderId());
                if (!manualCloseIdentityMatches
                    || !closeAbsenceAlreadyVerified && !historicalOrderAbsenceConfirmed) {
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
                    stateService.save(runtime.state);
                    log.warn("未知人工平仓订单未取得完整缺失证明，禁止仅凭空仓成交总量清除人工恢复门禁 instanceId={} symbol={} executionId={} historicalOrderAbsent={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), execution == null ? null : execution.getId(),
                        historicalOrderAbsenceConfirmed);
                    return true;
                }
                ProtectionOrderJournalService.ConfirmedProtectionFill protectionFill =
                    manualCloseProtectionFillService.confirmedManualCloseProtectionFill(runtime, execution, recoveredPositionQty);
                if (protectionFill == null || protectionFill.quantity().compareTo(recoveredPositionQty) != 0) {
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
                    stateService.save(runtime.state);
                    log.warn("未知人工平仓订单导致空仓，但完整保护子订单成交无法精确覆盖原持仓数量，继续保留人工恢复门禁 instanceId={} symbol={} executionId={} positionQuantity={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), execution.getId(), recoveredPositionQty);
                    return true;
                }
                manualCloseProtectionFillService.notifyConcurrentProtectionFillSafely(runtime, protectionFill);
                if (!closeAbsenceAlreadyVerified) {
                    closeAbsenceAlreadyVerified = executionRecordService.recordVerifiedCloseAbsence(execution,
                        "完整保护子订单成交精确覆盖本持仓周期全部减仓，且交易所订单/成交历史完整核验未发现人工平仓成交",
                        LocalDateTime.now(java.time.ZoneOffset.UTC));
                }
                if (!closeAbsenceAlreadyVerified && !executionRecordService.hasVerifiedCloseAbsence(execution)) {
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
                    stateService.save(runtime.state);
                    log.info("保护子订单已证明完整平仓，人工平仓订单缺失证明尚未成熟，继续保留恢复门禁 instanceId={} symbol={} executionId={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), execution.getId());
                    return true;
                }
            }
            if (!protectionCleanupService.cancelStaleProtection(runtime)) {
                return true;
            }
            try {
                List<ExchangeGateway.ProtectionOrderSnapshot> remainingProtections =
                    gateway.queryProtectionOrders(credential, runtime.symbol.getSymbol());
                if (remainingProtections == null || !remainingProtections.isEmpty()) {
                    runtime.protection.setCleanupPending(true);
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
                    stateService.save(runtime.state);
                    log.warn("未知退出已核实空仓，但交易所仍有活动保护单，继续阻断策略 instanceId={} symbol={} remainingProtections={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), remainingProtections == null ? "UNKNOWN" : remainingProtections.size());
                    return true;
                }
            } catch (RuntimeException ex) {
                runtime.protection.setCleanupPending(true);
                positionService.updateOtherRecoveryState(runtime.state, true, true);
                stateService.save(runtime.state);
                log.warn("未知退出已核实空仓，但保护单最终核查失败，继续阻断策略 instanceId={} symbol={} errorType={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName());
                return true;
            }
            runtime.position = null;
            positionSettlementService.blockCloseCandleAtExchangeTime(runtime, Instant.now());
            stateService.markClosed(runtime.state);
            runtime.state = stateService.findByInstance(runtime.instance.getId());
            log.warn("未知退出恢复完成：交易所空仓、成交数量匹配且无活动订单/保护单 instanceId={} symbol={} pendingAction={} positionQty={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.state == null ? null : runtime.state.getPendingAction(),
                recoveredPositionQty);
            return true;
        }
        if (snapshots != null && !snapshots.isEmpty()) {
            // 查不到订单不代表没有敞口：刷新实际持仓，外层继续挂载硬止损，保留待确认身份。
            if (!refreshPendingPosition(runtime, credential, snapshots, null)) {
                return true;
            }
            if (runtime.position != null && execution != null
                && "MANUAL_CLOSE".equalsIgnoreCase(runtime.state.getPendingAction())
                && runtime.state.getPositionQty() != null && runtime.state.getPositionQty().signum() > 0
                && runtime.position.getQuantity() != null
                && runtime.position.getQuantity().compareTo(runtime.state.getPositionQty()) < 0) {
                BigDecimal protectedDecrease = runtime.state.getPositionQty().subtract(runtime.position.getQuantity());
                ProtectionOrderJournalService.ConfirmedProtectionFill concurrentProtectionFill =
                    manualCloseProtectionFillService.confirmedManualCloseProtectionFill(runtime, execution, protectedDecrease);
                if (concurrentProtectionFill != null) {
                    runtime.position.setProtectionCycleKey(runtime.state.getPositionCycleKey());
                    runtime.state.setPositionQty(runtime.position.getQuantity());
                    // 只确认保护成交事实；未知人工订单身份及其恢复门禁必须继续保留。
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
                    stateService.save(runtime.state);
                    manualCloseProtectionFillService.notifyConcurrentProtectionFillSafely(runtime, concurrentProtectionFill);
                    log.info("人工平仓订单仍未知期间已独立确认保护单减仓，保留人工执行恢复门禁 instanceId={} symbol={} positionId={} positionCycleKey={} protectedQuantity={} remainingQuantity={} executionId={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.state.getPositionId(),
                        runtime.state.getPositionCycleKey(), concurrentProtectionFill.quantity(),
                        runtime.state.getPositionQty(), execution.getId());
                } else {
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
                    stateService.save(runtime.state);
                    log.warn("人工平仓订单仍未知且持仓已减少，但保护子订单成交无法精确匹配，保留原持仓数量和人工恢复门禁 instanceId={} symbol={} positionId={} positionCycleKey={} stateQuantity={} exchangeQuantity={} executionId={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.state.getPositionId(),
                        runtime.state.getPositionCycleKey(), runtime.state.getPositionQty(),
                        runtime.position.getQuantity(), execution.getId());
                }
            }
        }
        if (runtime.pendingOrderQueryFailure() != null) {
            // A timeout, rate limit, or other query error is not evidence that the order
            // was absent. Keep the original pending identity and recovery block; do not
            // increase not-found confirmations based on a failed read.
            positionService.updateOtherRecoveryState(runtime.state, true, Boolean.TRUE.equals(runtime.state.getOtherUnsafeRecovery()));
            stateService.save(runtime.state);
            long now = System.currentTimeMillis();
            if (runtime.shouldLogPendingOrderQueryFailure(now)) {
                log.warn("待确认订单查询失败，保留 UNKNOWN 身份且不累计未找到次数 instanceId={} credentialId={} symbol={} runMode={} orderId={} clientOrderId={} queryFailure={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
                    runtime.state.getPendingOrderId(), runtime.state.getPendingClientOrderId(), runtime.pendingOrderQueryFailure());
            }
            return true;
        }
        int confirmations = runtime.state.getPendingNotFoundConfirmations() == null ? 0 : runtime.state.getPendingNotFoundConfirmations();
        confirmations++;
        runtime.state.setPendingNotFoundConfirmations(confirmations);
        if (confirmations < 3) {
            stateService.save(runtime.state);
            return true;
        }
        if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction()) && execution != null && "FAILED".equalsIgnoreCase(execution.getExecutionStatus()) && snapshots != null && snapshots.isEmpty() && !runtime.protection.isSyncing() && !runtime.protection.isCleanupPending()) {
            runtime.position = null;
            releaseFailedOpenEntryGuard(runtime);
            stateService.markClosedClearingOtherRecovery(runtime.state);
            log.info("待确认开仓恢复完成：执行已明确失败且交易所空仓 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return true;
        }
        positionService.updateOtherRecoveryState(runtime.state, true, Boolean.TRUE.equals(runtime.state.getOtherUnsafeRecovery()));
            stateService.save(runtime.state);
        // UNKNOWN 可能是交易所请求已受理但响应丢失，不能仅凭多次未找到就清除保护。
        // 将重复诊断降为每 6 次一次，避免恢复卡住时持续刷 WARN；每次恢复仍会查询订单事实。
        if (confirmations % 6 == 0) {
            log.warn("待确认订单仍未在活动/历史订单中找到，保留交易保护 instanceId={} credentialId={} symbol={} runMode={} pendingAction={} executionStatus={} executionId={} idempotencyKey={} pendingOrderId={} pendingClientOrderId={} positionCount={} orderQueryFailure={} notFoundConfirmations={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
                runtime.state.getPendingAction(), execution == null ? "MISSING" : execution.getExecutionStatus(),
                execution == null ? null : execution.getId(), runtime.state.getPendingIdempotencyKey(),
                runtime.state.getPendingOrderId(), runtime.state.getPendingClientOrderId(),
                snapshots == null ? null : snapshots.size(), runtime.pendingOrderQueryFailure(), confirmations);
        }
        return true;
    }

    /**
     * 只在执行记录明确证明开仓请求未发送时，释放该次请求占用的准确 K 线保护记录。
     */
    private void releaseFailedOpenEntryGuard(ActiveRuntime runtime) {
        if (runtime == null || runtime.state == null) {
            return;
        }
        entryGuardService.releaseFailedOpenEntry(runtime.instance.getId(), runtime.credential.getId(),
            runtime.symbol.getSymbol(), runtime.state.getPendingAction(), runtime.state.getPendingIdempotencyKey());
    }

    /**
     * 恢复 PAPER 待确认执行并防止重复结算。
     */
    private boolean reconcilePaperPendingExecution(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime) {
        String key = runtime.state.getPendingIdempotencyKey();
        if (key == null || key.isBlank()) {
            positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
            return true;
        }
        try {
            var execution = executionRecordService.find(runtime.credential.getId(), key);
            String executionStatus = execution == null ? "MISSING" : execution.getExecutionStatus();
            if ("MISSING".equals(executionStatus)) {
                positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
                return true;
            }
            if ("PENDING".equalsIgnoreCase(executionStatus)) {
                if (runtime.state.getPendingOrderTime() == null || System.currentTimeMillis() - runtime.state.getPendingOrderTime() <= 30_000L) {
                    return true;
                }
                if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                    runtime.position = positionService.loadPosition(runtime.credential, runtime.symbol.getSymbol(), null);
                    if (runtime.position != null) {
                        positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
                        return true;
                    }
                    boolean failed = paperTradingService.failPendingOpen(runtime.credential.getId(), key,
                        runtime.state.getInitialMargin(), "PAPER 执行在确认成交前中断，已按无外部副作用安全回滚");
                    var failedExecution = executionRecordService.find(runtime.credential.getId(), key);
                    if (!failed && (failedExecution == null || !"FAILED".equalsIgnoreCase(failedExecution.getExecutionStatus()))) {
                        positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
                        return true;
                    }
                    runtime.position = positionService.loadPosition(runtime.credential, runtime.symbol.getSymbol(), null);
                    if (runtime.position != null) {
                        positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
                        return true;
                    }
                    if (failedExecution != null && !Boolean.TRUE.equals(failedExecution.getPaperSettled())) {
                        paperTradingService.refundFailedOpenMargin(runtime.credential.getId(), key, runtime.state.getInitialMargin());
                    }
                    releaseFailedOpenEntryGuard(runtime);
                    stateService.markClosedClearingOtherRecovery(runtime.state);
                } else {
                    executionRecordService.markRecoveryAttempt(execution);
                    executionRecordService.failed(execution, "PAPER 平仓在本地结算前中断，未发生外部副作用");
                    var latest = executionRecordService.find(runtime.credential.getId(), key);
                    if (latest == null || !"FAILED".equalsIgnoreCase(latest.getExecutionStatus())) {
                        positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
                        return true;
                    }
                    runtime.position = positionService.loadPosition(runtime.credential, runtime.symbol.getSymbol(), null);
                    if (runtime.position == null || !Objects.equals(runtime.position.getId(), runtime.state.getPositionId())
                        || !Objects.equals(runtime.position.getPositionSide(), runtime.state.getDirection())
                        || runtime.state.getPositionQty() == null
                        || runtime.position.getQuantity().compareTo(runtime.state.getPositionQty()) != 0) {
                        positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
                        return true;
                    }
                    StrategyRuntimeExecutionState.clearPending(runtime.state);
                    runtime.state.setStatus("OPEN");
                    positionService.updateOtherRecoveryState(runtime.state, false, false);
            stateService.save(runtime.state);
                }
                return true;
            }
            if ("FAILED".equalsIgnoreCase(executionStatus)) {
                if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                    runtime.position = positionService.loadPosition(runtime.credential, runtime.symbol.getSymbol(), null);
                    if (runtime.position != null) {
                        positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
                        return true;
                    }
                    if (!Boolean.TRUE.equals(execution.getPaperSettled())) {
                        paperTradingService.refundFailedOpenMargin(runtime.credential.getId(), key, runtime.state.getInitialMargin());
                    }
                    releaseFailedOpenEntryGuard(runtime);
                    stateService.markClosedClearingOtherRecovery(runtime.state);
                } else {
                    runtime.position = positionService.loadPosition(runtime.credential, runtime.symbol.getSymbol(), null);
                    if (runtime.position == null || !Objects.equals(runtime.position.getId(), runtime.state.getPositionId())
                        || !Objects.equals(runtime.position.getPositionSide(), runtime.state.getDirection())
                        || runtime.state.getPositionQty() == null
                        || runtime.position.getQuantity().compareTo(runtime.state.getPositionQty()) != 0) {
                        positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
                        return true;
                    }
                    StrategyRuntimeExecutionState.clearPending(runtime.state);
                    runtime.state.setStatus("OPEN");
                    positionService.updateOtherRecoveryState(runtime.state, false, false);
            stateService.save(runtime.state);
                }
                return true;
            }
            if (!"CONFIRMED".equalsIgnoreCase(executionStatus)) {
                positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
                return true;
            }
            if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                QuantPosition position = positionService.loadPosition(runtime.credential, runtime.symbol.getSymbol(), null);
                if (position != null && runtime.plugin instanceof ExclusiveSymbolStrategy
                    && (!Boolean.TRUE.equals(execution.getPaperSettled()) || !position.getId().equals(execution.getPositionId())
                        || !runtime.state.getDirection().equals(position.getPositionSide()))) {
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
                    return true;
                }
                if (position == null) {
                    position = paperTradingService.recordOpenFill(runtime.credential.getId(), key, runtime.symbol.getSymbol(),
                        runtime.state.getDirection(), runtime.state.getPositionQty(), runtime.state.getEntryPrice(),
                        runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage(),
                        new PaperTradeNotificationContext(runtime.strategy.getId(), runtime.instance.getId(),
                            runtime.state.getPositionCycleKey(), runtime.symbol.getSymbol(), runtime.state.getDirection(), runtime.credential.getRunMode()));
                }
                if (position == null) {
                    positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
                    return true;
                }
                runtime.position = position;
                runtime.state.setPositionId(position.getId());
                runtime.state.setPositionQty(position.getQuantity());
                runtime.state.setInitialPositionQty(position.getQuantity());
                runtime.state.setEntryPrice(position.getEntryPrice());
                runtime.state.setInitialMargin(position.getMargin());
                protectionService.freezeFilledProtection(runtime);
                // PAPER records its exact UTC settlement time. Re-read after the potential
                // idempotent settlement above; if unavailable use current confirmation time.
                var settledExecution = executionRecordService.find(runtime.credential.getId(), key);
                Instant confirmedAt = settledExecution != null && settledExecution.getPaperOpenTime() != null
                    ? settledExecution.getPaperOpenTime().toInstant(java.time.ZoneOffset.UTC) : Instant.now();
                runtime.state.setOpenedAt(LocalDateTime.ofInstant(confirmedAt, ZoneId.of("Asia/Shanghai")));
                runtime.state.setStatus("OPEN");
                positionService.updateOtherRecoveryState(runtime.state, true, false);
                runtime.protection.setDegraded(true);
                StrategyRuntimeExecutionState.clearPending(runtime.state);
                stateService.save(runtime.state);
                BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null
                    ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
                int leverage = runtime.strategySymbol.getLeverage() == null
                    ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
                ConfirmedOpenExecution confirmedOpen = StrategyRuntimeExecutionState.createConfirmedOpenExecution(runtime, key, null, confirmedAt);
                BigDecimal current = runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) != null ? runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis())
                    : position.getMarkPrice() != null ? position.getMarkPrice() : position.getEntryPrice();
                StrategyContext openedContext = contextService.buildContext(runtime, current, new ExchangeGateway.MarketEvent("RECOVERY",
                    runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(), current, null, confirmedAt));
                if (StrategyRuntimeContextService.positionLifecyclePolicy(runtime.plugin).evaluateExitAfterOpen()) {
                    callbacks.exit(runtime, openedContext);
                }
                if (!runtime.isExitCoordinating()) {
                    protectionService.syncPluginProtections(callbacks, runtime, openedContext);
                }
                return true;
            }
            // 幂等重放必须沿用原指令数量。半仓成交后余量会变化，整仓结算后持仓行已经删除。
            Long positionId = runtime.state.getPositionId();
            BigDecimal closeQty = execution.getTargetQuantity();
            if (positionId == null || closeQty == null || closeQty.signum() <= 0
                || execution.getPositionId() != null && !positionId.equals(execution.getPositionId())
                || StrategyRuntimePositionService.isExternalPosition(runtime, runtime.position)) {
                positionService.updateOtherRecoveryState(runtime.state, true, true);
                return true;
            }
            BigDecimal price = execution.getPaperClosePrice();
            if (price == null || price.signum() <= 0) {
                positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
                log.error("PAPER 平仓执行已确认，但缺少持久化成交价格，禁止使用当前行情或开仓价代替 instanceId={} executionRecordId={} symbol={} idempotencyKey={}",
                    runtime.instance.getId(), execution.getId(), runtime.symbol.getSymbol(), key);
                return true;
            }
            PaperTradingService.PaperCloseSettlement settlement = paperTradingService.settlePaperExecution(runtime.credential.getId(), key,
                positionId, closeQty, price, new PaperTradeNotificationContext(
                    runtime.strategy.getId(), runtime.instance.getId(), runtime.state.getPositionCycleKey(), runtime.symbol.getSymbol(),
                    runtime.state.getDirection(), runtime.credential.getRunMode()));
            runtime.position = settlement.position();
            BigDecimal closePrice = settlement.fillPrice();
            BigDecimal entryPrice = runtime.state.getEntryPrice();
            BigDecimal profitRate = closePrice == null || entryPrice == null ? null
                : StrategyRuntimeCalculations.leveragedReturnRate(runtime, runtime.state.getDirection(), closePrice, entryPrice);
            Instant closeTime = execution.getUpdatedAt() == null ? Instant.now()
                : execution.getUpdatedAt().toInstant(java.time.ZoneOffset.UTC);
            Instant closeKlineOpenTime = StrategyRuntimeCalculations.klineOpenAt(closeTime, runtime.strategySymbol.getIntervalCode());
            if (!positionSettlementService.completeConfirmedClose(runtime, closeKlineOpenTime, runtime.state.getDirection(), settlement.closedQuantity(),
                entryPrice, closePrice, settlement.realizedPnl(), profitRate, runtime.state.getPendingAction(),
                "PAPER 未知执行恢复后确认本地结算成交",
                "FIRST_TAKE_PROFIT".equalsIgnoreCase(runtime.state.getPendingAction()), settlement.closedQuantity())) {
                return true;
            }
            return true;
        } catch (RuntimeException ex) {
            positionService.updateOtherRecoveryState(runtime.state, true, true);
            stateService.save(runtime.state);
            return true;
        }
    }

    private static final class PendingExecutionTiming {
        private final long startedAt = System.nanoTime();
        private long executionRecordMs;
        private long credentialResolveMs;
        private long exactOrderMs;
        private long openOrdersMs;
        private long historicalOrderMs;
        private long positionSnapshotMs;
        private int positionSnapshotQueries;
        private long positionModeMs;
        private long tradeHistoryMs;
        private long decisionLogMs;
        private long finalLeaseCheckMs;
        private long stateApplyMs;
        private boolean executionFound;
        private boolean orderFound;
        private String orderStatus;
        private String queryFailure;
        private String failure;
    }
    /**
     * Preserve exchange/scheduler retry windows during reconciliation. Retrying at the generic
     * five-second interval while Binance has explicitly deferred requests only creates a local
     * retry loop; entry remains blocked until facts are verified.
     */

    /** 仅影响当前交易对仓位或保护单的私有事件才使空仓清理证明失效。 */
    public boolean affectsRuntimePositionFacts(ActiveRuntime runtime, ExchangeGateway.UserDataEvent event) {
        String eventType = event.eventType();
        if (eventType == null || "DISCONNECTED".equalsIgnoreCase(eventType) || "listenKeyExpired".equalsIgnoreCase(eventType)) {
            return true;
        }
        if (!Set.of("ORDER_TRADE_UPDATE", "ACCOUNT_UPDATE", "ALGO_UPDATE", "ALGO_ORDER_TRADE_UPDATE",
            "CONDITIONAL_ORDER_TRADE_UPDATE").contains(eventType)) {
            return false;
        }
        if (event.rawJson() == null || event.rawJson().isBlank()) {
            return true;
        }
        try {
            Object payload = QuantJsonMapper.readMap(event.rawJson());
            if (containsPrivateEventSymbol(payload, runtime.symbol.getSymbol())) {
                return true;
            }
            // ACCOUNT_UPDATE 可能只是余额变化；没有目标交易对持仓项时不影响该交易对的保护清理证明。
            return !"ACCOUNT_UPDATE".equals(eventType) && !containsAnyPrivateEventSymbol(payload);
        } catch (Exception ex) {
            // 相关事件无法解析时按相关事件处理，不能因格式异常沿用旧清理证明。
            return true;
        }
    }

    private static boolean containsPrivateEventSymbol(Object value, String symbol) {
        if (value instanceof Map<?, ?> map) {
            Object eventSymbol = map.get("s");
            if (eventSymbol != null && symbol.equalsIgnoreCase(String.valueOf(eventSymbol))) {
                return true;
            }
            for (Object nested : map.values()) {
                if (containsPrivateEventSymbol(nested, symbol)) {
                    return true;
                }
            }
        } else if (value instanceof Collection<?> values) {
            for (Object nested : values) {
                if (containsPrivateEventSymbol(nested, symbol)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsAnyPrivateEventSymbol(Object value) {
        if (value instanceof Map<?, ?> map) {
            if (map.containsKey("s") && map.get("s") != null) {
                return true;
            }
            for (Object nested : map.values()) {
                if (containsAnyPrivateEventSymbol(nested)) {
                    return true;
                }
            }
        } else if (value instanceof Collection<?> values) {
            for (Object nested : values) {
                if (containsAnyPrivateEventSymbol(nested)) {
                    return true;
                }
            }
        }
        return false;
    }
}
