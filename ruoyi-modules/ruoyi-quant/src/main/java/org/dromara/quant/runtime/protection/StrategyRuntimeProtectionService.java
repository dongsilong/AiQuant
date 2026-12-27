package org.dromara.quant.runtime.protection;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.ConfirmedOpenExecution;
import org.dromara.quant.notification.StrategyOpenNotification;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.execution.StrategyRuntimeNotificationService;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.StrategyRuntimeCallbacks;
import org.dromara.quant.runtime.market.StrategyRuntimeContextService;
import org.dromara.quant.runtime.position.StrategyPositionPerformanceService;
import org.dromara.quant.runtime.position.StrategyRuntimePositionService;
import org.dromara.quant.runtime.position.StrategyRuntimePositionSettlementService;
import org.dromara.quant.runtime.protection.PositionProtectionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.*;
import org.dromara.quant.strategy.spi.StrategyProtectionPolicy;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 维护持仓保护并在保护结果未确认时保留恢复责任。 */
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyRuntimeProtectionService {
    // 保留首版收盘退出快照的字段名，旧周期重启后仍能按原信号处理。
    private static final String FULL_EXIT = "_confirmedCandleExit";
    private static final long UNPROTECTED_EXIT_DELAY_MILLIS = 5_000L;
    private final QuantProperties properties;
    private final StrategyRuntimePositionSettlementService positionSettlementService;
    private final ExchangeGateway gateway;
    private final StrategyRuntimeLeaseService leaseService;
    private final StrategyPositionStateService stateService;
    private final StrategyPositionPerformanceService positionPerformanceService;
    private final StrategyProtectionCapability protectionOrderService;
    private final StrategyRuntimeProtectionCleanupService protectionCleanupService;
    private final StrategyRuntimeProtectionStatusService protectionStatusService;
    private final StrategyRuntimeNotificationService runtimeNotificationService;
    private final StrategyRuntimePositionService positionService;
    private final StrategyRuntimeContextService contextService;

    /** Runtime 启动或确认平仓后提前准备清理证明，避免等到开仓信号出现才启动交易所核验。 */
    public void warmEntryProtectionCleanupIfReady(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime) {
        if (!StrategyRuntimeContextService.positionLifecyclePolicy(runtime.plugin).requiresEntryProtectionCleanup()) {
            return;
        }
        synchronized (runtime) {
            if (runtime.isClosed() || runtime.isProtectionOnly() || runtime.isEntrySetupBlocked() || runtime.position != null || runtime.hasPendingAction()
                || !runtime.isPositionFactsReady() || runtime.protection.isCleanupPending() || runtime.protection.isDegraded()
                || runtime.state != null && (!"CLOSED".equals(runtime.state.getStatus())
                    || Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
                return;
            }
        }
        entryProtectionReady(callbacks, runtime);
    }

    /** 私有事件或新周期准备使旧清理证明失效；在途清理只能完成核实，不能放行开仓。 */
    public void invalidateEntryProtectionCleanup(ActiveRuntime runtime) {
        // 行情评估可能正持有 runtime 锁等待准入；私有事件必须立即使证明失效。
        runtime.protection.invalidateEntryCleanup();
    }

    /** 清理只在恢复线程执行；证明绑定旧周期、私有事件代次和租约代次，不把清理前的信号重放成开仓。 */
    private boolean entryProtectionReady(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime) {
        if (!StrategyRuntimeContextService.positionLifecyclePolicy(runtime.plugin).requiresEntryProtectionCleanup()) {
            return true;
        }
        synchronized (runtime) {
            if (runtime.isClosed() || runtime.position != null || runtime.hasPendingAction() || !runtime.isPositionFactsReady()) {
                return false;
            }
            StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot = runtime.leaseSnapshot();
            if (runtime.protection.entryProtectionCleanupReady && runtime.protection.entryProtectionCleanupProofGeneration == runtime.protection.entryProtectionCleanupGeneration.get()
                && leaseSnapshot != null && leaseSnapshot.isValid() && runtime.protection.entryProtectionCleanupEpoch == leaseSnapshot.epoch()) return true;
            if (System.currentTimeMillis() < runtime.protection.nextEntryProtectionCleanupAt || runtime.protection.entryProtectionCleanupRunning) {
                return false;
            }
            runtime.protection.entryProtectionCleanupReady = false;
            runtime.protection.entryProtectionCleanupRunning = true;
            long generation = runtime.protection.entryProtectionCleanupGeneration.get();
            String cycle = runtime.state == null ? null : runtime.state.getPositionCycleKey();
            long submittedAt = System.nanoTime();
            runtime.protection.entryProtectionPostCleanupEventWaitLogged = false;
            runtime.protection.entryProtectionCleanupTask = callbacks.executor().submit(() -> {
                long startedAt = System.nanoTime();
                long cleanupStartedAt = 0L;
                long cleanupElapsedMs = -1L;
                boolean leaseAcquired = false;
                boolean cleaned = false;
                boolean proofEstablished = false;
                String result = "NOT_STARTED";
                String proofFailureReason = null;
                long currentGeneration = -1L;
                String currentCycle = null;
                Long currentEpoch = null;
                Long cleanupEpoch = null;
                String errorType = null;
                try {
                    StrategyRuntimeLeaseService.LeaseSnapshot cleanupLeaseSnapshot = leaseService.acquireOrRenewSnapshot(
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion());
                    if (cleanupLeaseSnapshot == null) {
                        result = "LEASE_NOT_ACQUIRED";
                        return;
                    }
                    leaseAcquired = true;
                    long epoch = cleanupLeaseSnapshot.epoch();
                    cleanupEpoch = epoch;
                    synchronized (runtime) {
                        if (!runtime.isClosed()) runtime.updateLeaseSnapshot(cleanupLeaseSnapshot);
                    }
                    cleanupStartedAt = System.nanoTime();
                    cleaned = protectionOrderService.prepareEntryProtectionCleanup(runtime.credential.getId(), runtime.symbol.getSymbol(),
                        !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode()));
                    cleanupElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cleanupStartedAt);
                    if (!cleaned) {
                        result = "CLEANUP_NOT_CONFIRMED";
                        return;
                    }
                    synchronized (runtime) {
                        currentGeneration = runtime.protection.entryProtectionCleanupGeneration.get();
                        currentCycle = runtime.state == null ? null : runtime.state.getPositionCycleKey();
                        proofFailureReason = entryProtectionProofStateFailureReason(runtime.isClosed(), runtime.position != null,
                            runtime.hasPendingAction(), runtime.isPositionFactsReady(), generation, currentGeneration, cycle, currentCycle);
                        if (proofFailureReason == null) {
                            try {
                                currentEpoch = leaseService.requireCurrentEpoch(runtime.instance.getId(), runtime.credential.getId(),
                                    runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion());
                                proofFailureReason = entryProtectionProofLeaseFailureReason(epoch, currentEpoch);
                            } catch (RuntimeException ex) {
                                proofFailureReason = "LEASE_EPOCH_UNAVAILABLE";
                            }
                        }
                        if (proofFailureReason == null) {
                            runtime.protection.entryProtectionCleanupEpoch = epoch;
                            runtime.protection.entryProtectionCleanupProofGeneration = generation;
                            runtime.protection.entryProtectionCleanupConfirmedAt = Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
                            runtime.protection.entryProtectionCleanupConfirmedAtNanos = System.nanoTime();
                            runtime.protection.entryProtectionCleanupReady = true;
                            proofEstablished = true;
                            result = "PROOF_ESTABLISHED";
                        } else {
                            result = "PROOF_NOT_ESTABLISHED";
                        }
                    }
                } catch (RuntimeException ex) {
                    result = "EXCEPTION";
                    errorType = ex.getClass().getSimpleName();
                } finally {
                    synchronized (runtime) {
                        runtime.protection.nextEntryProtectionCleanupAt = System.currentTimeMillis() + 2000L;
                        runtime.protection.entryProtectionCleanupRunning = false;
                    }
                    long finishedAt = System.nanoTime();
                    long queueWaitMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(startedAt - submittedAt);
                    long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(finishedAt - startedAt);
                    long leaseWaitMs = cleanupStartedAt == 0L
                        ? elapsedMs : java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(cleanupStartedAt - startedAt);
                    if (proofEstablished) {
                        log.info("开仓前保护清理完成 instanceId={} credentialId={} symbol={} cycle={} generation={} leaseAcquired={} cleanupResult={} proofEstablished={} executorQueueWaitMs={} leaseWaitMs={} cleanupExecutionMs={} totalExecutionMs={}",
                            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), cycle, generation, leaseAcquired, cleaned, true,
                            queueWaitMs, leaseWaitMs, cleanupElapsedMs, elapsedMs);
                    } else {
                        log.warn("开仓前保护清理未建立有效证明 instanceId={} credentialId={} symbol={} cycle={} generation={} currentGeneration={} currentCycle={} cleanupEpoch={} currentEpoch={} leaseAcquired={} cleanupResult={} proofEstablished={} result={} proofFailureReason={} errorType={} executorQueueWaitMs={} leaseWaitMs={} cleanupExecutionMs={} totalExecutionMs={}",
                            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), cycle, generation, currentGeneration, currentCycle, cleanupEpoch,
                            currentEpoch, leaseAcquired, cleaned, false, result, proofFailureReason == null ? result : proofFailureReason, errorType,
                            queueWaitMs, leaseWaitMs, cleanupElapsedMs, elapsedMs);
                    }
                }
            });
            return false;
        }
    }

    /** 清理期间排队的行情不能作为清理完成后的新信号；时间口径与既有行情新鲜度门禁一致。 */
    public boolean entryProtectionReadyForEvent(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context) {
        if (!StrategyRuntimeContextService.positionLifecyclePolicy(runtime.plugin).requiresEntryProtectionCleanup()) {
            return true;
        }
        if (!entryProtectionReady(callbacks, runtime) || runtime.protection.entryProtectionCleanupConfirmedAt == null
            || context.eventTime() == null || !context.eventTime().isAfter(runtime.protection.entryProtectionCleanupConfirmedAt)) {
            return false;
        }
        synchronized (runtime) {
            if (!runtime.protection.entryProtectionPostCleanupEventWaitLogged && runtime.protection.entryProtectionCleanupConfirmedAtNanos > 0L) {
                runtime.protection.entryProtectionPostCleanupEventWaitLogged = true;
                long waitMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - runtime.protection.entryProtectionCleanupConfirmedAtNanos);
                log.info("保护清理后收到首个有效行情 instanceId={} credentialId={} symbol={} eventTime={} marketWaitMs={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), waitMs);
            }
        }
        return true;
    }

    /** 仅比较清理证明建立所需的本地状态；返回首个失败原因，不改变原有准入条件。 */
    public static String entryProtectionProofStateFailureReason(boolean runtimeClosed, boolean positionExists, boolean pendingAction,
                                                          boolean positionFactsReady, long expectedGeneration, long currentGeneration,
                                                          String expectedCycle, String currentCycle) {
        if (runtimeClosed) return "RUNTIME_CLOSED";
        if (positionExists) return "POSITION_EXISTS";
        if (pendingAction) return "PENDING_ACTION";
        if (!positionFactsReady) return "POSITION_FACTS_NOT_READY";
        if (expectedGeneration != currentGeneration) return "GENERATION_CHANGED";
        if (!Objects.equals(expectedCycle, currentCycle)) return "CYCLE_CHANGED";
        return null;
    }

    /** 返回租约 fencing epoch 的证明失败原因。 */
    public static String entryProtectionProofLeaseFailureReason(long expectedEpoch, Long currentEpoch) {
        if (currentEpoch == null) return "LEASE_EPOCH_UNAVAILABLE";
        return expectedEpoch == currentEpoch ? null : "LEASE_EPOCH_CHANGED";
    }

    /** 返回历史保护清理门禁的具体阻塞原因；仅读取本地状态，不触发 REST 或状态变更。 */
    public String entryProtectionBlockReason(ActiveRuntime runtime, StrategyContext context) {
        synchronized (runtime) {
            if (runtime.isClosed()) {
                return "RUNTIME_CLOSED";
            }
            if (runtime.position != null) {
                return "POSITION_EXISTS";
            }
            if (runtime.hasPendingAction()) {
                return "PENDING_ACTION";
            }
            if (!runtime.isPositionFactsReady()) {
                return "POSITION_FACTS_NOT_READY";
            }
            if (runtime.protection.entryProtectionCleanupRunning) {
                return "CLEANUP_PENDING";
            }
            if (!runtime.protection.entryProtectionCleanupReady) {
                return System.currentTimeMillis() < runtime.protection.nextEntryProtectionCleanupAt
                    ? "CLEANUP_RETRY_BACKOFF" : "CLEANUP_REQUIRED";
            }
            if (runtime.protection.entryProtectionCleanupConfirmedAt == null) {
                return "CLEANUP_CONFIRMATION_MISSING";
            }
            if (context.eventTime() == null) {
                return "EVENT_TIME_MISSING";
            }
            if (!context.eventTime().isAfter(runtime.protection.entryProtectionCleanupConfirmedAt)) {
                return "WAITING_POST_CLEANUP_MARKET_EVENT";
            }
            return "CLEANUP_PROOF_INVALID";
        }
    }

    /**
     * 推送与本轮策略决策共用的斜率结果和均线快照。
     */
    public void freezeFilledProtection(ActiveRuntime runtime) {
        QuantStrategyPositionState state = runtime.state;
        if (state.getPositionCycleKey() == null) {
            state.setOtherRecoveryRequired(true);
            state.setOtherUnsafeRecovery(true);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            stateService.updateOtherRecoveryState(state.getId(), true, true);
            throw new IllegalStateException("历史持仓缺少周期及冻结事实，保留现有保护，需人工核查");
        }
        state.setEntryPrice(runtime.position.getEntryPrice());
        if (runtime.position.getLeverage() != null && runtime.position.getLeverage() > 0) {
            state.setFrozenLeverage(runtime.position.getLeverage());
        }
        state.setHighestPriceSinceEntry(runtime.protection.isPartialOpenVerified() && state.getHighestPriceSinceEntry() != null
            ? state.getHighestPriceSinceEntry().max(state.getEntryPrice()) : state.getEntryPrice());
        state.setLowestPriceSinceEntry(runtime.protection.isPartialOpenVerified() && state.getLowestPriceSinceEntry() != null
            ? state.getLowestPriceSinceEntry().min(state.getEntryPrice()) : state.getEntryPrice());
        runtime.position.setProtectionCycleKey(state.getPositionCycleKey());
        BigDecimal target = StrategyRuntimeContextService.positionLifecyclePolicy(runtime.plugin).initialTakeProfitTargetQuantity(state.getInitialPositionQty(), contextService.frozenParams(runtime));
        if (target != null) {
            if (target.signum() < 0) {
                throw new IllegalStateException("首次止盈目标数量不能为负数");
            }
            if (runtime.protectionRule != null && target.signum() > 0) {
                target = org.dromara.quant.exchange.QuantityNormalizer.executablePartialCloseQuantity(
                    target, state.getInitialPositionQty(), runtime.protectionRule);
            }
            // 数量低于交易所最小步长时，明确冻结为 0：跳过不可执行的首次分批止盈，
            // 但不能因此阻断独立的整仓硬止损和后续阶梯保护同步。
            state.setFirstTakeProfitTargetQty(target);
        }
    }

    /**
     * 判断保护状态是否已有不可逆成交事实，避免再按旧周期覆盖。
     */

    /**
     * 三层止损并存；插件仍只负责自身信号，不访问交易所。
     */
    private List<ProtectionSignal> protectionSignals(ActiveRuntime runtime, StrategyContext context, Map<String, Object> params) {
        List<ProtectionSignal> signals = StrategyRuntimeProtectionCalculations.evaluateProtectionSignals(runtime.plugin, context, params,
            runtime.state == null ? null : runtime.state.getFrozenSymbolStopLossRatio());
        if (runtime.state != null && runtime.state.getFirstTakeProfitTargetQty() != null
            && runtime.state.getFirstTakeProfitTargetQty().signum() == 0) {
            signals.removeIf(StrategyRuntimeContextService.protectionPolicy(runtime.plugin)::isFirstTakeProfitProtection);
        }
        return signals;
    }

    /** 保存本轮一次性全平信号。首止盈尚在途时，不能覆盖其订单身份。 */
    public void recordFullExit(ActiveRuntime runtime, ExitSignal exit, Instant closeTime) {
        QuantStrategyPositionState state = runtime.state;
        if (state == null || state.getPositionCycleKey() == null || "CLOSED".equals(state.getStatus())
            || closeTime == null || exit == null || exit.markFirstTakeProfitTriggered()
            || exit.quantityRate() == null || exit.quantityRate().compareTo(BigDecimal.ONE) < 0) {
            return;
        }
        Map<String, Object> snapshot = new LinkedHashMap<>(contextService.frozenParams(runtime));
        if (confirmedFullExit(runtime, snapshot) != null) {
            return;
        }
        Map<String, Object> intent = new LinkedHashMap<>();
        intent.put("cycle", state.getPositionCycleKey());
        intent.put("type", exit.type());
        intent.put("reason", exit.reason());
        intent.put("time", closeTime.toEpochMilli());
        if (exit.exchangeProtectionType() != null) {
            intent.put("exchangeProtectionType", exit.exchangeProtectionType());
        }
        snapshot.put(FULL_EXIT, intent);
        state.setStrategyParamsSnapshot(StrategyRuntimeContextService.writeParams(snapshot));
        stateService.save(state);
    }

    /**
     * 本地按与 Binance 相同的规范化触发价格判断，方向和杠杆均来自开仓冻结事实。
     */
    public List<ExitSignal> protectionExits(ActiveRuntime runtime, StrategyContext context) {
        Map<String, Object> params = contextService.frozenParams(runtime);
        if (!StrategyRuntimeContextService.positionLifecyclePolicy(runtime.plugin).requiresFrozenProtectionFacts()) {
            return runtime.plugin.evaluateExit(context, params);
        }
        if (!contextService.hasFrozenProtectionFacts(runtime)) {
            return List.of();
        }
        StrategyProtectionPolicy policy = StrategyRuntimeContextService.protectionPolicy(runtime.plugin);
        BigDecimal hard = contextService.resolveHardStopRatio(runtime);
        if (hard != null) {
            var hardStop = new ProtectionSignal("HARD_STOP", "STOP_MARKET", BigDecimal.ONE, ProtectionSignal.QuantityBase.CURRENT,
                policy.usesUnifiedProtection(params) && runtime.state.getStopLossPrice() != null ? runtime.state.getStopLossPrice()
                    : policy.protectionPrice(context.entryPrice(), context.direction(), hard.negate(), context.leverage(), params), "固定硬止损");
            var hardExit = StrategyRuntimeProtectionCalculations.evaluateProtectionExits(policy, List.of(hardStop),
                context, runtime.protectionRule, params);
            if (!hardExit.isEmpty()) {
                return hardExit;
            }
        }
        List<ProtectionSignal> signals = protectionSignals(runtime, context, params);
        if (runtime.state.getFirstTakeProfitTargetQty() != null
            && (PositionProtectionState.remainingFirstProfit(runtime.state).signum() <= 0
                || runtime.protectionRule != null && runtime.position != null
                    && org.dromara.quant.exchange.QuantityNormalizer.executablePartialCloseQuantity(
                        PositionProtectionState.remainingFirstProfit(runtime.state), runtime.position.getQuantity(), runtime.protectionRule).signum() == 0)) {
            signals.removeIf(policy::isFirstTakeProfitProtection);
        }
        List<ExitSignal> exits = StrategyRuntimeProtectionCalculations.evaluateProtectionExits(policy, signals, context, runtime.protectionRule, params);
        if (runtime.plugin instanceof org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy && (exits.isEmpty() || exits.getFirst().markFirstTakeProfitTriggered())) {
            ExitSignal full = confirmedFullExit(runtime, params);
            if (full != null) {
                return List.of(full);
            }
        }
        return exits;
    }

    public ExitSignal confirmedFullExit(ActiveRuntime runtime, Map<String, Object> params) {
        if (params.get(FULL_EXIT) instanceof Map<?, ?> confirmed && runtime.state.getPositionCycleKey() != null
            && runtime.state.getPositionCycleKey().equals(confirmed.get("cycle"))) {
            return new ExitSignal((String) confirmed.get("type"), BigDecimal.ONE, (String) confirmed.get("reason"), false, (String) confirmed.get("exchangeProtectionType"));
        }
        return null;
    }

    /**
     * 通知属于交易事实的旁路投递；通知设施故障不得跳过开仓后的硬止损和动态保护同步。
     */
    public StrategyOpenNotification openNotificationSnapshot(ConfirmedOpenExecution execution, ActiveRuntime runtime,
                                                               int leverage, BigDecimal openRatio, String reason,
                                                               StrategyContext context) {
        List<ProtectionSignal> signals = List.of();
        if (context != null) {
            try {
                signals = protectionSignals(runtime, context, contextService.frozenParams(runtime));
            } catch (RuntimeException ex) {
                log.warn("开仓通知保护目标暂不能计算，保留恢复快照并继续保护同步 instanceId={} symbol={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), ex);
            }
        }
        return runtimeNotificationService.createOpenNotificationSnapshot(execution, runtime, leverage, openRatio, reason, signals);
    }

    /**
     * 确保当前持仓存在正确数量和触发价的固定硬止损。
     */
    public void ensureHardStop(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime) {
        requestProtectionSync(callbacks, runtime, false);
    }

    /**
     * 只在短锁内捕获持仓快照；所有交易所保护 REST 在锁外运行。
     */
    public void requestProtectionSync(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, boolean dynamic) {
        synchronized (runtime) {
            if (runtime.isClosed() || runtime.isStateRefreshRequired() || runtime.position == null || runtime.isExitCoordinating()
                || !contextService.hasFrozenProtectionFacts(runtime) && !(runtime.protection.isPartialOpenVerified() && runtime.state != null && "OPEN".equals(runtime.state.getPendingAction()))) {
                return;
            }
            runtime.protection.protectionRequested.set(true);
            // 首次同步必须携带 dynamic，确保插件信号（含 localStopLossRate 镜像）与硬止损一次挂上
            if (dynamic || runtime.protection.lastProtectionTarget == null) {
                runtime.protection.dynamicProtectionRequested.set(true);
            }
            if (!runtime.protection.protectionSyncing.compareAndSet(false, true)) {
                return;
            }
        }
        synchronized (runtime) {
            if (runtime.isClosed()) {
                runtime.protection.protectionSyncing.set(false);
                return;
            }
            runtime.protection.protectionTask = callbacks.executor().submit(() -> {
                Thread heartbeat = null;
                var finished = new java.util.concurrent.CountDownLatch(1);
                AtomicBoolean leaseHeld = new AtomicBoolean(true);
                AtomicBoolean protectionSyncFailed = new AtomicBoolean(false);
                try {
                    do {
                        runtime.protection.protectionRequested.set(false);
                        ProtectionWork work;
                        synchronized (runtime) {
                            if (runtime.isClosed() || runtime.position == null || runtime.isExitCoordinating()
                                || runtime.isStateRefreshRequired()) {
                                break;
                            }
                            QuantPosition snapshot = new QuantPosition();
                            BeanUtils.copyProperties(runtime.position, snapshot);
                            snapshot.setProtectionCycleKey(runtime.state == null ? null : runtime.state.getPositionCycleKey());
                            Map<String, Object> protectionParams = contextService.frozenParams(runtime);
                            Integer protectionPolicyVersion = StrategyRuntimeContextService.positionLifecyclePolicy(runtime.plugin).protectionPolicyVersion(protectionParams);
                            snapshot.setProtectionPolicyVersion(protectionPolicyVersion);
                            if (runtime.state != null && runtime.state.getFrozenLeverage() != null) {
                                snapshot.setLeverage(runtime.state.getFrozenLeverage());
                                snapshot.setEntryPrice(runtime.state.getEntryPrice());
                            }
                            boolean includeDynamic = consumeDynamicProtectionRequest(runtime.protection.dynamicProtectionRequested,
                                runtime.hasPendingAction());
                            BigDecimal hardStopRatio = contextService.resolveHardStopRatio(runtime);
                            if (snapshot.getProtectionPolicyVersion() != null && snapshot.getProtectionPolicyVersion() >= 2 && hardStopRatio != null
                                && hardStopRatio.signum() > 0 && hardStopRatio.compareTo(BigDecimal.ONE) < 0) {
                                if (runtime.state.getStopLossPrice() == null) {
                                    BigDecimal stop = StrategyRuntimeContextService.protectionPolicy(runtime.plugin).protectionPrice(snapshot.getEntryPrice(), snapshot.getPositionSide(),
                                        hardStopRatio.negate(), snapshot.getLeverage(), protectionParams);
                                    runtime.state.setStopLossPrice(runtime.protectionRule == null ? stop
                                        : org.dromara.quant.exchange.QuantityNormalizer.protectionPrice(stop, runtime.protectionRule, snapshot.getPositionSide(), "STOP_MARKET"));
                                    try {
                                        stateService.save(runtime.state);
                                    } catch (RuntimeException ex) {
                                        // 冻结落库未确认时不能派发，也不能把内存值当成已持久化；先重载以处理提交结果不明。
                                        runtime.state.setStopLossPrice(null);
                                        runtime.requireStateRefresh();
                                        runtime.invalidatePositionFacts();
                                        runtime.clearReconciliationBackoff();
                                        callbacks.reconcile(runtime);
                                        throw ex;
                                    }
                                }
                                snapshot.setProtectionStopLossPrice(runtime.state.getStopLossPrice());
                            }
                            BigDecimal current = runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) != null ? runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) : snapshot.getMarkPrice();
                            List<ProtectionSignal> signals = List.of();
                            RuntimeException signalFailure = null;
                            try {
                                if (includeDynamic) {
                                    if (current == null || current.signum() <= 0) {
                                        throw new IllegalStateException("缺少有效行情价格，不能确认策略止盈止损目标");
                                    }
                                    var event = new ExchangeGateway.MarketEvent("PROTECTION_SYNC", runtime.symbol.getSymbol(),
                                        runtime.strategySymbol.getIntervalCode(), current, null, Instant.now());
                                    var context = contextService.buildPositionContext(runtime, current, event, protectionParams);
                                    signals = protectionSignals(runtime, context, protectionParams);
                                }
                            } catch (RuntimeException ex) {
                                // 目标计算失败不能阻断硬止损，也不能以空目标撤掉已有动态保护。
                                signalFailure = ex;
                            }
                            work = new ProtectionWork(runtime.credential.getId(), snapshot, runtime.state, hardStopRatio, runtime.state == null ? snapshot.getQuantity() :
                             runtime.state.getInitialPositionQty(), signals, includeDynamic, !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode()), signalFailure);
                        }
                        if (runtime.isClosed() || !leaseHeld.get()) {
                            break;
                        }
                        if (!leaseService.acquireOrRenew(runtime.instance.getId(), work.credentialId(), work.position().getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
                            runtime.decision.markMarketUnhealthy();
                            // The generation change did not fulfill any protection target.
                            if (work.dynamic()) runtime.protection.dynamicProtectionRequested.set(true);
                            runtime.protection.protectionRequested.set(false);
                            break;
                        }
                        if (heartbeat == null) {
                            heartbeat = Thread.ofVirtual().name("quant-protection-lease").start(() -> {
                                try {
                                    while (!finished.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                                        if (!leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
                                            leaseHeld.set(false);
                                            runtime.decision.markMarketUnhealthy();
                                            break;
                                        }
                                    }
                                } catch (InterruptedException ex) {
                                    Thread.currentThread().interrupt();
                                } catch (RuntimeException ex) {
                                    leaseHeld.set(false);
                                    runtime.decision.markMarketUnhealthy();
                                }
                            });
                        }
                        if (!protectionWorkCanDispatch(runtime, work)) {
                            break;
                        }
                        RuntimeException failure = null;
                        boolean hardStopConfirmed = false;
                        boolean dynamicConfirmed = false;
                        int confirmedStep = 0;
                        // 硬止损优先并独立确认；止盈等其他目标失败不能跳过硬止损。
                        try {
                            if (work.ratio() == null || work.ratio().signum() <= 0) {
                                throw new IllegalStateException("缺少有效硬止损比例");
                            }
                            if (protectionOrderService.ensureMarginHardStop(work.credentialId(), work.position(), work.ratio(), work.live()) == null) {
                                throw new IllegalStateException("持仓字段不足，硬止损未创建");
                            }
                            hardStopConfirmed = true;
                        } catch (RuntimeException ex) {
                            failure = ex;
                        }
                        boolean hardStopAlreadyTriggered = failure instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException rejected
                            && Integer.valueOf(-2021).equals(rejected.code());
                        if (!hardStopConfirmed) {
                            // 整仓硬止损未确认时，不再串行提交动态止盈/阶梯保护。
                            // 本地镜像退出必须尽快接管；其它已有交易所保护单保持不动，
                            // 后续持仓核验再恢复缺失的交易所保护，不能用非硬止损请求拖延兜底。
                            log.error("Binance 硬止损尚未确认，跳过本轮非紧急保护同步并保留本地镜像保护 instanceId={} credentialId={} symbol={} positionId={} triggerPrice={} currentPrice={}",
                                runtime.instance.getId(), work.credentialId(), work.position().getSymbol(), work.position().getId(),
                                work.position().getProtectionStopLossPrice(), runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()), failure);
                        } else {
                            try {
                                if (work.signalFailure() != null) {
                                    throw work.signalFailure();
                                }
                                if (work.dynamic() && !runtime.isClosed() && leaseHeld.get() && leaseService.acquireOrRenew(runtime.instance.getId(), work.credentialId(),
                                 work.position().getSymbol(), runtime.credential.getCredentialRuntimeVersion()) && protectionWorkCanDispatch(runtime, work)) {
                                    // 硬止损价可能已冻结；跨类型覆盖必须由保护服务精确核实实际委托，不能用重算价格提前过滤。
                                    List<ProtectionSignal> exchangeSignals = StrategyRuntimeProtectionCalculations.deduplicateExchangeProtectionSignals(work.signals(), work.position(), work.initialQuantity(),
                                     null, runtime.protectionRule, work.state() != null && work.state().getFrozenLeverage() != null ?
                                      work.state().getFrozenLeverage() : work.position().getLeverage() == null ? 1 : work.position().getLeverage());
                                    protectionOrderService.syncStrategyProtections(work.credentialId(), work.position(), work.initialQuantity(), exchangeSignals,
                                work.state() == null ? null : work.state().getFirstTakeProfitTargetQty() == null ? null :
                                      PositionProtectionState.remainingFirstProfit(work.state()),
                                        work.state() == null ? null : work.state().getFirstTakeProfitLocalExecutedQty(), work.live());
                                    dynamicConfirmed = true;
                                }
                            } catch (RuntimeException ex) {
                                if (failure == null) {
                                    failure = ex;
                                } else if (failure != ex) {
                                    failure.addSuppressed(ex);
                                }
                            }
                            // 仅支持阶梯保护的策略才核实 STEP_TP，避免读取其他策略持仓周期中的遗留阶梯状态。
                            if (StrategyRuntimeContextService.protectionPolicy(runtime.plugin).supportsStepProtection(contextService.frozenParams(runtime))) {
                                try {
                                    confirmedStep = protectionOrderService.confirmedStep(work.credentialId(), work.position());
                                } catch (RuntimeException ex) {
                                    if (failure == null) {
                                        failure = ex;
                                    } else if (failure != ex) {
                                        failure.addSuppressed(ex);
                                    }
                                }
                            }
                        }
                        if (!leaseHeld.get() || !leaseService.acquireOrRenew(runtime.instance.getId(), work.credentialId(), work.position().getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
                            runtime.decision.markMarketUnhealthy();
                            runtime.protection.protectionRequested.set(false);
                            break;
                        }
                        boolean obsolete;
                        synchronized (runtime) {
                            obsolete =
                             runtime.position == null || !Objects.equals(runtime.position.getId(), work.position().getId()) || runtime.state == null || !Objects.equals(runtime.state.getPositionCycleKey(), work.position().getProtectionCycleKey());
                            boolean current =
                             !runtime.isClosed() && !runtime.isExitCoordinating() && !obsolete && runtime.state == work.state() && runtime.position.getQuantity().compareTo(work.position().getQuantity()) == 0;
                            if (!runtime.isClosed() && !obsolete && work.dynamic() && (!dynamicConfirmed || failure != null || !current)) {
                                // Retry through the existing reconciliation/backoff path. Do not spin the worker
                                // or attempt dynamic exchange orders before a hard stop has been confirmed.
                                runtime.protection.dynamicProtectionRequested.set(true);
                            }
                            if (current) {
                                runtime.protection.hardStopConfirmed = hardStopConfirmed;
                                if (hardStopConfirmed) {
                                    runtime.protection.hardStopUnprotectedSince = 0L;
                                    runtime.protection.hardStopConfirmationPending = false;
                                } else {
                                    runtime.protection.hardStopConfirmationPending = isProtectionStatePending(failure);
                                    // UNKNOWN/触发中状态只做精确核验，不启动 5 秒容忍计时；从明确确认未生效后开始计时。
                                    if (!runtime.protection.hardStopConfirmationPending) {
                                        scheduleHardStopFailureExit(callbacks, runtime, work.position(), work.state());
                                    }
                                }
                                if (StrategyRuntimeContextService.protectionPolicy(runtime.plugin).supportsStepProtection(contextService.frozenParams(runtime))) {
                                    int previousStep = runtime.state.getConfirmedProtectionStep() == null ? 0 : runtime.state.getConfirmedProtectionStep();
                                    int highestStep = runtime.state.getHighestStep() == null ? 0 : runtime.state.getHighestStep();
                                    if (confirmedStep > previousStep || confirmedStep > highestStep) {
                                        runtime.state.setConfirmedProtectionStep(Math.max(previousStep, confirmedStep));
                                        runtime.state.setHighestStep(Math.max(highestStep, confirmedStep));
                                        stateService.save(runtime.state);
                                        positionPerformanceService.publish(runtime);
                                    }
                                }
                                if (failure != null) {
                                    protectionSyncFailed.set(true);
                                    markProtectionDegraded(runtime, "交易所保护创建/同步失败", failure);
                                } else if (dynamicConfirmed && runtime.protection.isDegraded() && !runtime.hasPendingAction()) {
                                    // 保护恢复只能解除自身降级；未知成交/持仓归属必须由事实恢复链路核实。
                                    runtime.state.setProtectionRecoveryRequired(false);
                                    runtime.state.setProtectionUnsafeRecovery(false);
                                    runtime.state.setRecoveryRequired(Boolean.TRUE.equals(runtime.state.getOtherRecoveryRequired()));
                                    runtime.state.setUnsafeRecovery(Boolean.TRUE.equals(runtime.state.getOtherUnsafeRecovery()));
                                    stateService.save(runtime.state);
                                    stateService.updateProtectionRecoveryState(runtime.state.getId(), false, false);
                                    runtime.protection.setDegraded(false);
                                    clearProtectionErrorAfterConfirmedSync(runtime);
                                }
                            } else if (!runtime.isClosed() && !obsolete) {
                                // 同一持仓数量改变：下一轮先挂正确保护再撤旧，不能清空全部保护。
                                runtime.protection.protectionRequested.set(true);
                            }
                        }
                        boolean protectionAlreadyTriggered = hardStopAlreadyTriggered
                            || failure instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException rejected
                            && Integer.valueOf(-2021).equals(rejected.code());
                        if (protectionAlreadyTriggered && !obsolete) {
                            StrategyContext emergencyContext = null;
                            synchronized (runtime) {
                                if (!runtime.isClosed() && runtime.state != null && runtime.state == work.state() && runtime.position != null
                                    && Objects.equals(runtime.position.getId(), work.position().getId())
                                    && Objects.equals(runtime.state.getPositionCycleKey(), work.position().getProtectionCycleKey())
                                    && !runtime.hasPendingAction()) {
                                    BigDecimal emergencyPrice = runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) != null ? runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis())
                                        : runtime.position.getMarkPrice() != null ? runtime.position.getMarkPrice() : runtime.position.getEntryPrice();
                                    if (emergencyPrice != null && emergencyPrice.signum() > 0) {
                                        emergencyContext = contextService.buildContext(runtime, emergencyPrice, new ExchangeGateway.MarketEvent(
                                            hardStopAlreadyTriggered ? "HARD_STOP_REJECTED" : "DYNAMIC_PROTECTION_REJECTED",
                                            runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(), emergencyPrice, null, Instant.now()));
                                    }
                                }
                            }
                            if (emergencyContext != null) {
                                callbacks.exit(runtime, emergencyContext, hardStopAlreadyTriggered);
                            }
                        }
                        if (obsolete) {
                            QuantStrategyPositionState cleanupState;
                            synchronized (runtime) {
                                runtime.protection.setCleanupPending(true);
                                cleanupState = runtime.state;
                                if (runtime.position == null && cleanupState != null) {
                                    // 旧保护任务已过期，先阻止开仓并标记待清理；此时不能仅凭本地 position=null 判定交易所空仓。
                                    cleanupState.setStatus("PROTECTION_CLEANUP");
                                    cleanupState.setProtectionRecoveryRequired(true);
                                    cleanupState.setProtectionUnsafeRecovery(true);
                                    cleanupState.setRecoveryRequired(true);
                                    cleanupState.setUnsafeRecovery(true);
                                    stateService.save(cleanupState);
                                    stateService.updateProtectionRecoveryState(cleanupState.getId(), true, true);
                                }
                            }
                            // 先确认交易所确实空仓，再撤保护单；本地持仓过期不能作为撤单依据。
                            QuantStrategyPositionState cleanupProofState = cleanupState == null ? null
                                : stateService.findByInstance(runtime.instance.getId());
                            StrategyRuntimeProtectionCleanupService.ProtectionCleanupResult cleanup = protectionCleanupService.cleanupProtectionIfExchangeFlat(runtime, work.position().getId(), work.position().getProtectionCycleKey(),
                             work.live(), "迟到保护清理");
                            boolean exchangeFlat = cleanup.exchangeFlat();
                            boolean cleaned = cleanup.cleaned();

                            synchronized (runtime) {
                                runtime.protection.setCleanupPending(!cleaned);
                                // 防止异步期间状态/持仓被另一条执行路径更新：仅处理同一状态对象且仍确认本地无持仓的情况。
                                if (exchangeFlat && !runtime.isClosed() && runtime.position == null && runtime.state == cleanupState && cleanupState != null && !runtime.hasPendingAction()) {
                                    positionSettlementService.blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime());
                                    stateService.markClosedPreservingRecovery(cleanupState);
                                    if (cleaned) {
                                        // 仅清除本次已完成的保护恢复来源，不能连带清除普通成交/持仓核实门禁。
                                        QuantStrategyPositionState confirmedCleanupState = stateService.findByInstance(runtime.instance.getId());
                                        if (cleanupProofState == null || confirmedCleanupState == null
                                            || !java.util.Objects.equals(cleanupProofState.getId(), confirmedCleanupState.getId())
                                            || !java.util.Objects.equals(cleanupProofState.getPositionId(), confirmedCleanupState.getPositionId())
                                            || !java.util.Objects.equals(cleanupProofState.getPositionCycleKey(), confirmedCleanupState.getPositionCycleKey())
                                            || !java.util.Objects.equals(cleanupProofState.getProtectionRecoveryRevision(), confirmedCleanupState.getProtectionRecoveryRevision())
                                            || !stateService.clearProtectionRecoveryStateIfUnchanged(confirmedCleanupState)) {
                                            log.warn("迟到保护单已清理，但保护恢复来源 CAS 未命中，继续保留恢复门禁 instanceId={} positionId={}",
                                                runtime.instance.getId(), work.position().getId());
                                        }
                                    } else {
                                        cleanupState.setProtectionRecoveryRequired(true);
                                        cleanupState.setProtectionUnsafeRecovery(true);
                                        cleanupState.setRecoveryRequired(true);
                                        cleanupState.setUnsafeRecovery(true);
                                        stateService.updateProtectionRecoveryState(cleanupState.getId(), true, true);
                                    }
                                    runtime.state = stateService.findByInstance(runtime.instance.getId());
                                    // 保护恢复来源未能安全清除时继续阻止开仓；已确认空仓不占用最大持仓数。
                                    runtime.protection.setCleanupPending(!cleaned
                                        || (runtime.state != null && (Boolean.TRUE.equals(runtime.state.getProtectionRecoveryRequired())
                                            || Boolean.TRUE.equals(runtime.state.getProtectionUnsafeRecovery()))));
                                    log.info("迟到保护清理后已确认交易所空仓，释放策略持仓名额 instanceId={} symbol={} protectionCleaned={}", runtime.instance.getId(), runtime.symbol.getSymbol(),
                                     cleaned);
                                }
                            }
                            if (!exchangeFlat) {
                                log.error("交易所持仓未确认空仓，保留保护单并禁止下一次开仓 instanceId={} positionId={}", runtime.instance.getId(), work.position().getId());
                            } else if (!cleaned) {
                                log.error("迟到保护未清理，禁止下一次开仓 instanceId={} positionId={}", runtime.instance.getId(), work.position().getId());
                            }
                            callbacks.reconcile(runtime);
                        }
                    } while (!runtime.isClosed() && !runtime.isExitCoordinating() && runtime.protection.protectionRequested.get());
                } catch (RuntimeException ex) {
                    synchronized (runtime) {
                        if (!runtime.isClosed()) {
                            markProtectionDegraded(runtime, "异步保护恢复失败", ex);
                        }
                    }
                } finally {
                    finished.countDown();
                    if (heartbeat != null) {
                        // 不主动中断心跳线程，避免在 JDBC 调用期间关闭数据库 Socket。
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
                    }
                    runtime.protection.protectionSyncing.set(false);
                    if (!runtime.isClosed() && protectionSyncFailed.get()) {
                        // 保护同步失败后立即触发一次账户事实核验；核验完成后沿用既有节流重试，
                        // 由 requestProtectionSync 复用原保护意图/客户端 ID 恢复 Binance 保护。
                        callbacks.reconcile(runtime);
                    }
                    if (!runtime.isClosed() && runtime.protection.protectionRequested.get()) {
                        requestProtectionSync(callbacks, runtime, runtime.protection.dynamicProtectionRequested.get());
                    }
                }
            });
        }
    }

    /**
     * 标记保护链路降级并阻止后续开仓，等待保护状态恢复确认。
     */
    private void markProtectionDegraded(ActiveRuntime runtime, String reason, RuntimeException ex) {
        protectionStatusService.markProtectionDegraded(runtime, reason, ex);
    }

    private void clearProtectionErrorAfterConfirmedSync(ActiveRuntime runtime) {
        protectionStatusService.clearProtectionErrorAfterConfirmedSync(runtime);
    }

    private boolean isProtectionStatePending(RuntimeException ex) {
        return protectionStatusService.isProtectionStatePending(ex);
    }

    /**
     * 硬止损连续未确认时启动 5 秒安全窗口。未知派发结果必须先核实，不能直接按拒绝处理。
     */
    private void scheduleHardStopFailureExit(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, QuantPosition position, QuantStrategyPositionState state) {
        long delay;
        synchronized (runtime) {
            if (runtime.isClosed() || runtime.position == null || runtime.state != state
                || !Objects.equals(runtime.position.getId(), position.getId())
                || !Objects.equals(runtime.state.getPositionCycleKey(), position.getProtectionCycleKey())
                || runtime.protection.hardStopConfirmed) {
                return;
            }
            if (runtime.protection.hardStopUnprotectedSince == 0L) {
                runtime.protection.hardStopUnprotectedSince = System.currentTimeMillis();
            }
            // 5 秒窗口到期后仍在核验时按 1 秒间隔重试，避免 UNKNOWN 状态形成毫秒级调度循环。
            delay = Math.max(1_000L, UNPROTECTED_EXIT_DELAY_MILLIS - (System.currentTimeMillis() - runtime.protection.hardStopUnprotectedSince));
        }
        java.util.concurrent.CompletableFuture.delayedExecutor(delay, java.util.concurrent.TimeUnit.MILLISECONDS)
            .execute(() -> checkHardStopFailureExit(callbacks, runtime, position.getId(), position.getProtectionCycleKey(), state));
    }

    public static boolean shouldRecoverUnprotectedPartialOpen(ActiveRuntime runtime) {
        return runtime.protection.isPartialOpenVerified() && runtime.position != null && runtime.state != null
            && "OPEN".equals(runtime.state.getPendingAction())
            && runtime.state.getPositionCycleKey() != null
            && runtime.state.getPositionCycleKey().equals(runtime.position.getProtectionCycleKey())
            && !runtime.protection.hardStopConfirmed && !runtime.protection.hardStopConfirmationPending && !runtime.protection.protectionSyncing.get()
            && runtime.protection.hardStopUnprotectedSince > 0L
            && System.currentTimeMillis() - runtime.protection.hardStopUnprotectedSince >= UNPROTECTED_EXIT_DELAY_MILLIS;
    }

    /** Last local fence before network submission. The exchange dispatch gate still owns concurrent sends. */
    private boolean protectionWorkCanDispatch(ActiveRuntime runtime, ProtectionWork work) {
        synchronized (runtime) {
            boolean current = !runtime.isClosed() && !runtime.isStateRefreshRequired() && !runtime.isExitCoordinating()
                && runtime.position != null && runtime.state != null && runtime.state == work.state()
                && Objects.equals(runtime.position.getId(), work.position().getId())
                && Objects.equals(runtime.state.getPositionCycleKey(), work.position().getProtectionCycleKey())
                && runtime.position.getQuantity().compareTo(work.position().getQuantity()) == 0;
            if (!current && !runtime.isClosed() && runtime.position != null) {
                if (work.dynamic()) runtime.protection.dynamicProtectionRequested.set(true);
                runtime.protection.protectionRequested.set(true);
            }
            return current;
        }
    }

    private void checkHardStopFailureExit(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, Long positionId, String cycleKey, QuantStrategyPositionState expectedState) {
        StrategyContext emergencyContext = null;
        boolean retryVerification = false;
        boolean reconcilePartialOpen = false;
        synchronized (runtime) {
            if (runtime.isClosed() || runtime.state != expectedState || runtime.position == null
                || !Objects.equals(runtime.position.getId(), positionId)
                || !Objects.equals(runtime.state.getPositionCycleKey(), cycleKey) || runtime.protection.hardStopConfirmed) {
                return;
            }
            if (runtime.protection.protectionSyncing.get() || runtime.protection.hardStopConfirmationPending) {
                retryVerification = true;
            } else if (System.currentTimeMillis() - runtime.protection.hardStopUnprotectedSince < UNPROTECTED_EXIT_DELAY_MILLIS) {
                retryVerification = true;
            } else if (shouldRecoverUnprotectedPartialOpen(runtime)) {
                reconcilePartialOpen = true;
            } else if (!runtime.hasPendingAction() && !runtime.isExitCoordinating()) {
                BigDecimal price = runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) != null ? runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis())
                    : runtime.position.getMarkPrice() != null ? runtime.position.getMarkPrice() : runtime.position.getEntryPrice();
                if (price != null && price.signum() > 0) {
                    emergencyContext = contextService.buildContext(runtime, price, new ExchangeGateway.MarketEvent(
                        "HARD_STOP_UNPROTECTED_TIMEOUT", runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(),
                        price, null, Instant.now()));
                } else {
                    retryVerification = true;
                }
            }
        }
        if (retryVerification) {
            callbacks.reconcile(runtime);
            scheduleHardStopFailureExit(callbacks, runtime, runtime.position, expectedState);
        } else if (reconcilePartialOpen) {
            // 仍有开仓余量时由对账精确撤单，待订单终态及持仓确认后再走退出。
            callbacks.reconcile(runtime);
        } else if (emergencyContext != null) {
            log.error("硬止损超过 5 秒仍未确认生效，对未保护持仓启动紧急市价平仓 instanceId={} credentialId={} symbol={} positionId={} cycle={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), positionId, cycleKey);
            callbacks.exit(runtime, emergencyContext, true);
        }
    }

    /**
     * 对已确认空仓但保护单仍未清理完成的状态进行重试。
     * <p>该重试不依赖 position 状态仍为 OPEN，避免状态归零后失去后续清理机会。
     */
    public boolean retryProtectionCleanupIfNeeded(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime) {
        final QuantStrategyPositionState expectedState;
        final Long positionId;
        synchronized (runtime) {
            if (runtime.isClosed() || !runtime.protection.isCleanupPending() || runtime.position != null || runtime.state == null || runtime.state.getPositionId() == null || runtime.hasPendingAction()) {
                return false;
            }
            expectedState = runtime.state;
            positionId = expectedState.getPositionId();
        }
        boolean cleaned;
        try {
            boolean live = !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
            StrategyRuntimeProtectionCleanupService.ProtectionCleanupResult cleanup = protectionCleanupService.cleanupProtectionIfExchangeFlat(runtime, positionId, expectedState.getPositionCycleKey(), live, "残留保护单重试");
            if (!cleanup.exchangeFlat()) {
                callbacks.reconcile(runtime);
                return false;
            }
            cleaned = cleanup.cleaned();
        } catch (RuntimeException ex) {
            log.warn("残留保护单重试清理失败，继续阻止开仓 instanceId={} positionId={} error={}", runtime.instance.getId(), positionId, ex.getMessage());
            return false;
        }
        synchronized (runtime) {
            if (runtime.state == expectedState && runtime.position == null && !runtime.isClosed()) {
                runtime.protection.setCleanupPending(!cleaned);
                if (cleaned) {
                    runtime.state.setProtectionRecoveryRequired(false);
                    runtime.state.setProtectionUnsafeRecovery(false);
                    runtime.state.setRecoveryRequired(Boolean.TRUE.equals(runtime.state.getOtherRecoveryRequired()));
                    runtime.state.setUnsafeRecovery(Boolean.TRUE.equals(runtime.state.getOtherUnsafeRecovery()));
                    try {
                        stateService.save(runtime.state);
                        stateService.updateProtectionRecoveryState(runtime.state.getId(), false, false);
                    } catch (org.dromara.quant.runtime.service.StrategyPositionStateService.StateConflictException ex) {
                        QuantStrategyPositionState latestState = stateService.findByInstance(runtime.instance.getId());
                        if (latestState != null && Objects.equals(latestState.getPositionId(), positionId)
                            && Objects.equals(latestState.getPositionCycleKey(), expectedState.getPositionCycleKey())
                            && "CLOSED".equals(latestState.getStatus())
                            && (latestState.getPositionQty() == null || latestState.getPositionQty().signum() == 0)
                            && latestState.getPendingAction() == null) {
                            runtime.state = latestState;
                            if (!Boolean.TRUE.equals(latestState.getRecoveryRequired()) && !Boolean.TRUE.equals(latestState.getUnsafeRecovery())) {
                                runtime.protection.setCleanupPending(false);
                                log.info("残留保护清理期间状态已被并发核实更新，采用最新状态 instanceId={} positionId={}", runtime.instance.getId(), positionId);
                                return false;
                            }
                        } else if (latestState != null) {
                            positionService.replaceRuntimeStatePreservingExtrema(runtime, latestState);
                        }
                        runtime.requireStateRefresh();
                        runtime.invalidatePositionFacts();
                        runtime.protection.setCleanupPending(true);
                        runtime.scheduleReconciliationAt(System.currentTimeMillis() + 1_000L);
                        runtime.requestReconciliation();
                        log.warn("残留保护清理状态遇到并发更新，保留开仓阻断并重新核实 instanceId={} positionId={} latestVersion={}",
                            runtime.instance.getId(), positionId, latestState == null ? null : latestState.getVersion());
                        return true;
                    }
                    log.info("残留保护单重试清理成功，解除开仓阻断 instanceId={} positionId={}", runtime.instance.getId(), positionId);
                }
            }
        }
        return false;
    }

    /**
     * 同步 StrategyPlugin 计算出的动态保护单。
     */
    public void syncPluginProtections(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context) {
        if (runtime.position == null || runtime.state == null || runtime.hasPendingAction()) {
            return;
        }
        List<ProtectionSignal> signals = protectionSignals(runtime, context, contextService.frozenParams(runtime));
        String target = StrategyRuntimeProtectionCalculations.buildProtectionTargetKey(runtime.position.getId(),
            runtime.position.getPositionSide(), runtime.position.getQuantity(), signals);
        long now = System.nanoTime();
        // 正常状态下合并相同目标；保护降级时缩短重试间隔，避免失败目标被 15 秒去重窗口延迟恢复。
        long retryIntervalNanos = java.util.concurrent.TimeUnit.SECONDS.toNanos(runtime.protection.isDegraded() ? 2 : 15);
        if (target.equals(runtime.protection.lastProtectionTarget) && now - runtime.protection.lastProtectionRequestNanos < retryIntervalNanos) {
            return;
        }
        runtime.protection.lastProtectionTarget = target;
        runtime.protection.lastProtectionRequestNanos = now;
        requestProtectionSync(callbacks, runtime, true);
    }

    public static boolean consumeDynamicProtectionRequest(AtomicBoolean requested, boolean pendingAction) {
        // Do not drop a request just because the current tick is still settling an order.
        return !pendingAction && requested.getAndSet(false);
    }

    private record ProtectionWork(Long credentialId, QuantPosition position, QuantStrategyPositionState state, BigDecimal ratio, BigDecimal initialQuantity,
                                  List<ProtectionSignal> signals, boolean dynamic, boolean live, RuntimeException signalFailure) {
    }
}
