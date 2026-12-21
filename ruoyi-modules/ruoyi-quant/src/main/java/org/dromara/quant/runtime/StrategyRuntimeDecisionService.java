package org.dromara.quant.runtime;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.decision.spi.StrategyDecisionLogCapability;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.market.AccountBalanceCache;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.paper.PaperTradingService;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.risk.LiveTradingGate;
import org.dromara.quant.risk.OpenCapacityService;
import org.dromara.quant.runtime.coordination.StrategyEntryGuardService;
import org.dromara.quant.runtime.coordination.StrategyRuntimeKeys;
import org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLedgerMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.runtime.telemetry.SlopeContextSnapshot;
import org.dromara.quant.strategy.*;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.strategy.spi.StrategyMarketDataCapability;
import org.dromara.quant.strategy.spi.telemetry.StrategySlopeEvaluation;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** 消费行情事件并根据当前持仓和门禁编排策略决策。 */
@Slf4j
@RequiredArgsConstructor
@Service
class StrategyRuntimeDecisionService {
    private final QuantProperties properties;
    private final RedissonClient redissonClient;
    private final QuantStrategySymbolMapper strategySymbolMapper;
    private final AccountBalanceCache balanceCache;
    private final OpenCapacityService openCapacityService;
    private final StrategyEntryGuardService entryGuardService;
    private final StrategyPositionStateService stateService;
    private final StrategyRuntimeExecutionCapability executionService;
    private final StrategyTradeNotificationCapability notificationService;
    private final StrategyRuntimeLedgerMapper runtimeLedgerMapper;
    private final Map<Long, Long> nextExposureDiagnosticLogAt = new ConcurrentHashMap<>();
    private final StrategyRuntimePositionSettlementService positionSettlementService;
    private final ExchangeGateway gateway;
    private final StrategyPositionPerformanceService positionPerformanceService;
    private final StrategyMarketDataReadinessService marketDataReadinessService;
    private final StrategyRuntimeTelemetryService runtimeTelemetryService;
    private final StrategyRuntimeProtectionStatusService protectionStatusService;
    private final PaperTradingService paperTradingService;
    private final Set<String> restProtectionPriceQueries = ConcurrentHashMap.newKeySet();
    private final StrategyDecisionLogCapability decisionLogs;
    private final StrategyRuntimeProtectionService protectionService;
    private final StrategyRuntimeExecutionService executionServiceCoordinator;
    private final StrategyRuntimePositionService positionService;
    private final StrategyRuntimeContextService contextService;

    /**
     * 行情流断开或成交价过期时，低频查询最新成交价，仅驱动已有持仓的本地保护退出。
     */
    void checkStaleMarketProtectionPrices(StrategyRuntimeCallbacks callbacks, Collection<ActiveRuntime> activeRuntimes) {
        long nowMillis = System.currentTimeMillis();
        long maxEventAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
        // 先记录本轮持仓引用，避免复用在该持仓变化前就已开始查询的价格。
        List<RestProtectionPoll> polls = new ArrayList<>();
        for (ActiveRuntime runtime : activeRuntimes) {
            if (runtime != null) {
                polls.add(new RestProtectionPoll(runtime, runtime.position, runtime.state, runtime.credential.getRunMode()));
            }
        }
        // 只复用本轮已完成的有效公开价格。其他账户的查询未完成或失败时，各自正常查询。
        Map<RestProtectionMarket, ExchangeGateway.PriceSnapshot> roundPrices = new ConcurrentHashMap<>();
        for (RestProtectionPoll poll : polls) {
            ActiveRuntime runtime = poll.runtime();
            if (!canEvaluateRestProtection(runtime) || !isMarketPriceStale(runtime, Instant.now(), maxEventAgeMillis)) {
                continue;
            }
            synchronized (runtime) {
                if (!canEvaluateRestProtection(runtime) || !isMarketPriceStale(runtime, Instant.now(), maxEventAgeMillis)
                    || nowMillis < runtime.nextRestProtectionPollAt) {
                    continue;
                }
                runtime.nextRestProtectionPollAt = nowMillis + 2_000L;
            }
            String queryKey = runtime.credential.getId() + ":" + runtime.symbol.getSymbol().toUpperCase(Locale.ROOT);
            if (!restProtectionPriceQueries.add(queryKey)) {
                continue;
            }
            try {
                callbacks.executor().execute(() -> {
                    try {
                        QuantPosition expectedPosition;
                        QuantStrategyPositionState expectedState;
                        String runMode;
                        synchronized (runtime) {
                            if (!canEvaluateRestProtection(runtime)) {
                                return;
                            }
                            expectedPosition = runtime.position;
                            expectedState = runtime.state;
                            runMode = runtime.credential.getRunMode();
                        }
                        String symbol = runtime.symbol.getSymbol();
                        boolean mark = usesMarkProtection(runtime);
                        var market = new RestProtectionMarket(runMode, symbol.toUpperCase(Locale.ROOT), mark);
                        ExchangeGateway.PriceSnapshot snapshot = expectedPosition == poll.position() && expectedState == poll.state()
                            && Objects.equals(runMode, poll.runMode()) ? roundPrices.get(market) : null;
                        if (!isUsableRestProtectionPrice(snapshot, runMode, symbol, maxEventAgeMillis, mark)) {
                            long requestStartedAt = System.nanoTime();
                            snapshot = mark ? gateway.queryMarkPriceForProtection(runMode, symbol) : gateway.queryLastTradePrice(runMode, symbol);
                            long requestDurationMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - requestStartedAt);
                            if (requestDurationMillis > maxEventAgeMillis
                                || !isUsableRestProtectionPrice(snapshot, runMode, symbol, maxEventAgeMillis, mark)) {
                                return;
                            }
                            roundPrices.merge(market, snapshot,
                                (previous, latest) -> previous.observedAt().isAfter(latest.observedAt()) ? previous : latest);
                        }
                        Instant observedAt = snapshot.observedAt();
                        BigDecimal price = mark ? snapshot.markPrice() : snapshot.lastTradePrice();
                        StrategyContext context;
                        synchronized (runtime) {
                            if (runtime.position != expectedPosition || runtime.state != expectedState
                                || !Objects.equals(runMode, runtime.credential.getRunMode())
                                || !canEvaluateRestProtection(runtime)
                                || !isMarketPriceStale(runtime, Instant.now(), maxEventAgeMillis)) {
                                return;
                            }
                            if (!mark && !positionService.updateRuntimeExtrema(callbacks, runtime, price)) {
                                return;
                            }
                            ExchangeGateway.MarketEvent event = new ExchangeGateway.MarketEvent(mark ? "MARK" : "TRADE", runtime.symbol.getSymbol(),
                                runtime.strategySymbol.getIntervalCode(), price, null, observedAt);
                            context = contextService.buildContext(runtime, price, event, mark ? price : null);
                        }
                        // 只调用退出判断，不进入 evaluate()，因此不会触发开仓或普通策略信号。
                        executionServiceCoordinator.evaluateExit(callbacks, runtime, context);
                    } catch (RuntimeException ex) {
                        long logNow = System.currentTimeMillis();
                        if (logNow >= runtime.nextRestProtectionPriceLogAt) {
                            runtime.nextRestProtectionPriceLogAt = logNow + 60_000L;
                            log.warn("行情流不可用时 REST 本地保护价格查询失败 instanceId={} credentialId={} symbol={} errorType={}",
                                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName());
                        }
                    } finally {
                        restProtectionPriceQueries.remove(queryKey);
                    }
                });
            } catch (RuntimeException ex) {
                restProtectionPriceQueries.remove(queryKey);
                log.warn("REST 本地保护价格查询任务无法提交 instanceId={} symbol={} errorType={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName());
            }
        }
    }

    private boolean isUsableRestProtectionPrice(ExchangeGateway.PriceSnapshot snapshot, String runMode, String symbol, long maxAgeMillis, boolean mark) {
        BigDecimal price = snapshot == null ? null : mark ? snapshot.markPrice() : snapshot.lastTradePrice();
        if (snapshot == null || !symbol.equalsIgnoreCase(snapshot.symbol()) || price == null
            || price.signum() <= 0 || snapshot.observedAt() == null) {
            return false;
        }
        Instant exchangeNow = Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(runMode));
        long ageMillis = java.time.Duration.between(snapshot.observedAt(), exchangeNow).toMillis();
        return ageMillis >= 0 && ageMillis <= maxAgeMillis;
    }

    private record RestProtectionPoll(ActiveRuntime runtime, QuantPosition position, QuantStrategyPositionState state,
                                      String runMode) { }

    private record RestProtectionMarket(String runMode, String symbol, boolean mark) { }

    private boolean canEvaluateRestProtection(ActiveRuntime runtime) {
        return runtime != null && !runtime.closed && runtime.position != null && runtime.state != null
            && runtime.positionFactsReady && !runtime.positionReconciling && !runtime.stateRefreshRequired
            && !runtime.hasPendingAction() && !runtime.exitCoordinating.get() && StrategyRuntimeLeaseSnapshots.ensureEventLease(runtime);
    }

    private boolean usesMarkProtection(ActiveRuntime runtime) {
        return StrategyRuntimeContextService.protectionPolicy(runtime.plugin).usesMarkPriceProtection(contextService.frozenParams(runtime));
    }

    private boolean isMarketPriceStale(ActiveRuntime runtime, Instant localNow, long maxAgeMillis) {
        if (!runtime.marketHealthy || !runtime.marketStreamReady) {
            return true;
        }
        final boolean markPolicy;
        try {
            markPolicy = usesMarkProtection(runtime);
        } catch (IllegalStateException | IllegalArgumentException invalidPolicy) {
            // Let the per-position REST worker report the invalid policy. It must not stop other positions polling.
            return true;
        }
        if (markPolicy) {
            var mark = runtime.latestMarkEvent;
            return mark == null || !org.dromara.quant.market.MarketEventFreshness.isFresh(mark.eventTime(), mark.receivedAt(), localNow,
                localNow.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode())), maxAgeMillis);
        }
        Instant latestTradeEventAt = runtime.latestTradeEventAt;
        if (latestTradeEventAt == null) {
            return true;
        }
        Instant exchangeNow = localNow.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
        return isMarketPriceStale(true, true, latestTradeEventAt, exchangeNow, maxAgeMillis);
    }

    static boolean isMarketPriceStale(boolean marketHealthy, boolean marketStreamReady, Instant latestTradeEventAt, Instant exchangeNow,
                                      long maxAgeMillis) {
        if (!marketHealthy || !marketStreamReady || latestTradeEventAt == null) {
            return true;
        }
        java.time.Duration age = java.time.Duration.between(latestTradeEventAt, exchangeNow);
        return age.isNegative() || age.toMillis() > Math.max(1, maxAgeMillis);
    }

    /**
     * 将行情流状态事件映射为仅用于斜率面板的阻断原因；不改变行情健康状态。
     */
    static boolean shouldInvalidateSlopeForExpiredEvent(String eventType) {
        return "TRADE".equalsIgnoreCase(eventType) || "KLINE".equalsIgnoreCase(eventType);
    }

    static String slopeBlockReasonForStreamStatus(String eventType) {
        return switch (eventType == null ? "" : eventType.toUpperCase(Locale.ROOT)) {
            case "CONNECTING" -> "STREAM_CONNECTING_OR_RECOVERING";
            case "DISCONNECTED" -> "STREAM_DISCONNECTED";
            case "ERROR" -> "STREAM_TERMINAL_ERROR";
            case "CONNECTED" -> "WAITING_FOR_LIVE_MARKET_EVENT";
            default -> "STREAM_READINESS_NOT_CONFIRMED";
        };
    }

    /**
     * A fresh live trade/kline proves data is flowing only after the shared stream has
     * completed its own recovery handshake. Replay and status events cannot reopen the gate.
     */
    static boolean shouldRestoreMarketHealth(boolean marketStreamReady, boolean replay, String eventType) {
        return marketStreamReady && !replay && eventType != null
            && ("TRADE".equalsIgnoreCase(eventType) || "KLINE".equalsIgnoreCase(eventType));
    }

    /**
     * MA门禁从阻断恢复后，仅重新评估最近一次因MA被阻断的原始行情事件。
     * 重新进入主行情入口，重新执行新鲜度、租约、持仓和全部开仓门禁。
     */
    void scheduleEntryMaRecoveryEvaluation(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime) {
        if (runtime == null || !StrategyRuntimeContextService.requiresEntryMarketData(runtime.plugin, runtime.params)
            || runtime.closed || !runtime.entryMaEnabled) {
            return;
        }
        ExchangeGateway.MarketEvent candidate;
        synchronized (runtime) {
            candidate = runtime.latestMaBlockedEntryEvent;
            if (candidate == null || candidate.replay() || !runtime.marketHealthy || !runtime.marketStreamReady
                || !("TRADE".equalsIgnoreCase(candidate.type()) || "KLINE".equalsIgnoreCase(candidate.type()))
                || candidate != runtime.latestDecisionMarketEvent
                || runtime.lastEntryMaRecoveryEvaluationEvent == candidate
                || !runtime.entryMaRecoveryEvaluationPending.compareAndSet(false, true)) {
                return;
            }
            runtime.lastEntryMaRecoveryEvaluationEvent = candidate;
        }
        Thread.ofVirtual().name("quant-entry-ma-recovery").start(() -> {
            try {
                synchronized (runtime) {
                    if (!runtime.closed && runtime.latestDecisionMarketEvent == candidate) {
                        onMarketEvent(callbacks, runtime, candidate);
                        if (runtime.latestMaBlockedEntryEvent == candidate
                            && marketDataReadinessService.marketEventFreshnessFailure(runtime, candidate) == null) {
                            // 若评估期间恰逢1m收盘边界，允许该事件在闭合K线水位补齐后再尝试一次。
                            runtime.lastEntryMaRecoveryEvaluationEvent = null;
                        }
                    }
                }
            } finally {
                runtime.entryMaRecoveryEvaluationPending.set(false);
            }
        });
    }

    /**
     * 处理实时行情事件并驱动策略计算。
     */
    void onMarketEvent(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, ExchangeGateway.MarketEvent event) {
        if (runtime == null || event == null) {
            return;
        }
        if (!event.replay() && event.price() != null) {
            log.info("策略收到实时行情 instanceId={} symbol={} price={} eventType={}", runtime.instance.getId(),
                runtime.symbol.getSymbol(), event.price(), event.type());
        }
        long callbackStartedNanos = System.nanoTime();
        String freshnessFailure = marketDataReadinessService.marketEventFreshnessFailure(runtime, event);
        if (freshnessFailure != null) {
            reportExpiredMarketEvent(runtime, event, freshnessFailure, "STRATEGY_ENTRY", callbackStartedNanos, -1L, -1L);
            return;
        }
        long runtimeLockRequestedNanos = System.nanoTime();
        long runtimeLockAcquiredNanos = -1L;
        try {
            synchronized (runtime) {
                runtimeLockAcquiredNanos = System.nanoTime();
                if (runtime.closed) {
                    return;
                }
                String lockFreshnessFailure = marketDataReadinessService.marketEventFreshnessFailure(runtime, event);
                if (lockFreshnessFailure != null) {
                    reportExpiredMarketEvent(runtime, event, lockFreshnessFailure, "RUNTIME_LOCK", callbackStartedNanos,
                        runtimeLockRequestedNanos, runtimeLockAcquiredNanos);
                    return;
                }
                if ("CONNECTING".equals(event.type()) || "DISCONNECTED".equals(event.type())
                    || "ERROR".equals(event.type()) || "CONNECTED".equals(event.type())) {
                    runtime.marketStreamStatus = event.type();
                }
                if (!StrategyRuntimeLeaseSnapshots.ensureEventLease(runtime)) {
                    // 租约失效继续阻断策略事件，只发布状态，不更新交易决策输入。
                    runtimeTelemetryService.publishSlopeUnavailable(runtime, "RUNTIME_LEASE_NOT_READY", event.eventTime(), event.receivedAt());
                    return;
                }
                if ("CONNECTING".equals(event.type())) {
                    // 包括K线换周期后的REST校验；WS仍可能保持连接，不能报告为断线。
                    // 必须保留交易门控，直到MarketStreamHub重新确认行情就绪。
                    runtime.marketHealthy = false;
                    runtime.latestTradePrice = null;
                    runtime.latestTradeEventAt = null;
                    runtime.latestMarkEvent = null;
                    runtimeTelemetryService.publishSlopeUnavailable(runtime, slopeBlockReasonForStreamStatus(event.type()), event.eventTime(), event.receivedAt());
                    return;
                }
                if ("DISCONNECTED".equals(event.type()) || "ERROR".equals(event.type())) {
                    log.warn("策略行情流断开 instanceId={} symbol={} status={}", runtime.instance.getId(), runtime.symbol.getSymbol(), event.type());
                    runtime.marketHealthy = false;
                    runtime.latestTradePrice = null;
                    runtime.latestTradeEventAt = null;
                    runtime.latestMarkEvent = null;
                    runtimeTelemetryService.publishSlopeUnavailable(runtime, slopeBlockReasonForStreamStatus(event.type()), event.eventTime(), event.receivedAt());
                    return;
                }
                if ("CONNECTED".equals(event.type())) {
                    runtime.marketHealthy = true;
                    // CONNECTED 只证明流已恢复；仍需等待首条通过新鲜度门禁的实时 TRADE/KLINE。
                    runtimeTelemetryService.publishSlopeUnavailable(runtime, slopeBlockReasonForStreamStatus(event.type()), event.eventTime(), event.receivedAt());
                    return;
                }
                // CONNECTED may have reached this runtime while its strategy lease was temporarily
                // fenced. Once the hub reports ready, the next fresh live data event is also a safe
                // recovery signal; otherwise this runtime could remain marketHealthy=false forever.
                if (shouldRestoreMarketHealth(runtime.marketStreamReady, event.replay(), event.type())) {
                    if (!runtime.marketHealthy) {
                        log.info("策略行情健康门控随实时行情恢复 instanceId={} mode={} symbol={} eventType={}",
                            runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), event.type());
                    }
                    runtime.marketHealthy = true;
                }
                if (event.kline() != null) {
                    runtime.updateKline(event.kline());
                    runtime.market.lastKlineEventAt = event.eventTime();
                    runtime.market.lastKlineReceivedAt = event.receivedAt();
                    runtime.lastEvaluatedKlineOpenTime = event.kline().openTime();
                }
                if (!event.replay() && "MARK".equalsIgnoreCase(event.type()) && event.price() != null && event.price().signum() > 0) {
                    if (runtime.latestMarkEvent != null
                        && event.eventTime().isBefore(runtime.latestMarkEvent.eventTime())) {
                        return;
                    }
                    runtime.latestMarkEvent = event;
                    if (runtime.marketHealthy && runtime.marketStreamReady && runtimeTelemetryService.supports(runtime.plugin)) {
                        // MARK 仅刷新面板展示快照；决策斜率仍保留最近一次 TRADE/KLINE 输入。
                        SlopeContextSnapshot displaySnapshot = new SlopeContextSnapshot(
                            contextService.buildContext(runtime, event.price(), event), event.receivedAt(), "MARK", "MARK");
                        synchronized (runtime.slopeTelemetryLock) {
                            runtimeTelemetryService.publishSlopeTelemetry(runtime, runtime.latestSlopeContext, runtime.entryMa.snapshot(), displaySnapshot);
                        }
                    }
                    if (runtime.position != null && !runtime.exitCoordinating.get()) {
                        positionPerformanceService.updateMaximumReturnRate(runtime, event.price());
                    }
                }
                if (event.replay()) {
                    // 成交补偿仅恢复开仓后的峰值，不产生回溯下单。
                    Instant localEventTime = event.eventTime() == null ? null : event.eventTime().minusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
                    if (!runtime.exitCoordinating.get() && event.price() != null && runtime.state != null && runtime.state.getOpenedAt() != null && localEventTime != null &&
                        !localEventTime.isBefore(runtime.state.getOpenedAt().atZone(java.time.ZoneId.systemDefault()).toInstant())) {
                        positionService.updateRuntimeExtrema(callbacks, runtime, event.price());
                    }
                    runtimeTelemetryService.publishSlopeUnavailable(runtime, "REPLAY_EVENT", event.eventTime(), event.receivedAt());
                    return;
                }
                if (event.price() != null && "TRADE".equals(event.type())) {
                    runtime.latestTradePrice = event.price();
                    runtime.latestTradeEventAt = event.eventTime();
                    if (runtime.position != null && !runtime.exitCoordinating.get()) {
                        int previousHighestStep = runtime.state == null || runtime.state.getHighestStep() == null ? 0 : runtime.state.getHighestStep();
                        if (!positionService.updateRuntimeExtrema(callbacks, runtime, event.price())) {
                            return;
                        }
                        int currentHighestStep = runtime.state == null || runtime.state.getHighestStep() == null ? 0 : runtime.state.getHighestStep();
                        if (StrategyRuntimeContextService.protectionPolicy(runtime.plugin).supportsStepProtection(contextService.frozenParams(runtime)) && currentHighestStep > previousHighestStep) {
                            protectionService.syncPluginProtections(callbacks, runtime, contextService.buildContext(runtime, event.price(), event));
                        }
                    }
                    if (runtime.exitCoordinating.get()) {
                        runtime.exitWindowHigh = runtime.exitWindowHigh == null ? event.price() : runtime.exitWindowHigh.max(event.price());
                        runtime.exitWindowLow = runtime.exitWindowLow == null ? event.price() : runtime.exitWindowLow.min(event.price());
                    }
                }
                if (event.price() != null || event.kline() != null) {
                    if (runtime.position != null && !runtime.exitCoordinating.get() && "PAPER".equalsIgnoreCase(runtime.credential.getRunMode()) && event.price() != null) {
                        paperTradingService.updateMarkPrice(runtime.position, event.price());
                    }
                    if ("TRADE".equalsIgnoreCase(event.type()) || "KLINE".equalsIgnoreCase(event.type())) {
                        runtime.latestDecisionMarketEvent = event;
                        runtime.latestMaBlockedEntryEvent = null;
                    }
                    evaluate(callbacks, runtime, event, callbackStartedNanos, runtimeLockRequestedNanos, runtimeLockAcquiredNanos);
                }
            }
        } finally {
            long callbackElapsedMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - callbackStartedNanos);
            if (runtimeLockAcquiredNanos >= 0 && callbackElapsedMillis >= 1_000L) {
                long now = System.currentTimeMillis();
                if (now >= runtime.nextSlowMarketCallbackLogAt) {
                    runtime.nextSlowMarketCallbackLogAt = now + 10_000L;
                    log.warn("策略Runtime行情消费者耗时拆分 instanceId={} mode={} symbol={} interval={} eventType={} replay={} stale={} callbackElapsedMs={} runtimeLockWaitMs={} runtimeLockProcessingMs={}",
                        runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(),
                        event.type(), event.replay(), event.stale(), callbackElapsedMillis,
                        java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(runtimeLockAcquiredNanos - runtimeLockRequestedNanos),
                        java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - runtimeLockAcquiredNanos));
                }
            }
        }
    }

    /**
     * 根据共享行情流状态区分主行情决策门禁的阻断原因；只用于诊断，不改变门禁条件。
     */
    private static String marketDecisionBlockReason(ActiveRuntime runtime, ExchangeGateway.MarketEvent event) {
        if (event.replay()) {
            return "REPLAY_EVENT";
        }
        if (!runtime.marketStreamReady) {
            return switch (runtime.marketStreamStatus == null ? "" : runtime.marketStreamStatus) {
                case "DISCONNECTED" -> "STREAM_DISCONNECTED";
                case "ERROR" -> "STREAM_TERMINAL_ERROR";
                case "CONNECTING" -> "STREAM_CONNECTING_OR_RECOVERING";
                default -> "STREAM_READINESS_NOT_CONFIRMED";
            };
        }
        if (!runtime.marketHealthy) {
            return "RUNTIME_HEALTH_NOT_RESTORED";
        }
        return "MARKET_UNREADY";
    }

    /** 当前状态是否仍有恢复来源；保护单独立恢复不等同于普通订单/持仓归属恢复。 */
    static String entryRecoveryBlockCode(QuantStrategyPositionState state) {
        if (state == null) {
            return null;
        }
        boolean recoveryRequired = Boolean.TRUE.equals(state.getRecoveryRequired())
            || Boolean.TRUE.equals(state.getUnsafeRecovery())
            || Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            || Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(state.getProtectionRecoveryRequired())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery());
        if (!recoveryRequired) {
            return null;
        }
        boolean protectionOnly = "CLOSED".equals(state.getStatus())
            && state.getPositionQty() != null && state.getPositionQty().signum() == 0
            && state.getPendingAction() == null
            && !Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            && !Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            && (Boolean.TRUE.equals(state.getProtectionRecoveryRequired())
                || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery()));
        return protectionOnly ? "PROTECTION_CLEANUP_RECOVERY_REQUIRED" : "RECOVERY_REQUIRED";
    }

    static boolean shouldRequestEntryRecoveryVerification(QuantStrategyPositionState state, boolean positionReconciling) {
        return !positionReconciling && entryRecoveryBlockCode(state) != null;
    }

    /**
     * 基于最新行情、持仓和策略状态执行一次决策。
     */
    private void evaluate(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, ExchangeGateway.MarketEvent event, long callbackStartedNanos, long runtimeLockRequestedNanos, long runtimeLockAcquiredNanos) {
        long nowMillis = System.currentTimeMillis();
        long maxEventAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
        if (!event.replay()) {
            if (runtime.marketHealthy && runtime.marketStreamReady) {
                runtime.marketUnreadySinceAt = 0;
            } else if (runtime.marketUnreadySinceAt == 0) {
                runtime.marketUnreadySinceAt = nowMillis;
            }
        }
        if (!runtime.marketHealthy || !runtime.marketStreamReady || event.replay()) {
            String marketBlockReason = marketDecisionBlockReason(runtime, event);
            // 只发布阻断原因，不携带价格/角度，避免把未通过行情门禁的数据展示成决策输入。
            if (!event.replay()) {
                runtimeTelemetryService.publishSlopeUnavailable(runtime, marketBlockReason, event.eventTime(), event.receivedAt());
                logUnavailableEntry(runtime, event, marketBlockReason,
                    "行情尚未就绪，暂停策略决策；阻断原因=" + marketBlockReason
                        + "；streamStatus=" + runtime.marketStreamStatus
                        + "；marketHealthy=" + runtime.marketHealthy
                        + "；marketStreamReady=" + runtime.marketStreamReady);
            }
            // 所有交易环境共用该门控；斜率遥测可更新不代表行情已满足交易决策条件。
            long unreadyGraceMillis = Math.max(1, properties.getMarket().getIdleTimeoutSeconds()) * 1_000L;
            if (!event.replay() && ("TRADE".equals(event.type()) || "KLINE".equals(event.type())) && runtime.marketUnreadySinceAt > 0 &&
                nowMillis - runtime.marketUnreadySinceAt >= unreadyGraceMillis && nowMillis >= runtime.nextMarketUnreadyLogAt) {
                runtime.nextMarketUnreadyLogAt = nowMillis + 60_000L;
                Instant lastTradeAt = runtime.latestTradeEventAt;
                long lastTradeAgeMillis = lastTradeAt == null ? -1L
                    : java.time.Duration.between(lastTradeAt,
                        Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()))).toMillis();
                log.warn("策略行情门控持续未就绪 instanceId={} mode={} symbol={} eventType={} blockReason={} streamStatus={} marketHealthy={} marketStreamReady={} unreadyDurationMillis={} lastTradeEventAt={} lastTradeAgeMillis={} maxEventAgeMillis={} eventTime={}",
                    runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), event.type(), marketBlockReason,
                    runtime.marketStreamStatus, runtime.marketHealthy, runtime.marketStreamReady,
                    nowMillis - runtime.marketUnreadySinceAt, lastTradeAt, lastTradeAgeMillis, maxEventAgeMillis, event.eventTime());
            }
            // 限频输出行情未就绪的调试信息，避免高频行情事件刷屏。
            if (log.isDebugEnabled() && System.currentTimeMillis() >= runtime.nextLatencyLogAt) {
                runtime.nextLatencyLogAt = System.currentTimeMillis() + 5_000L;
                log.debug("evaluate 早退[MARKET_UNREADY] instanceId={} symbol={} marketHealthy={} marketStreamReady={} replay={} eventType={}", runtime.instance.getId(),
                 runtime.symbol.getSymbol(), runtime.marketHealthy, runtime.marketStreamReady, event.replay(), event.type());
            }
            return;
        }
        long exchangeOffsetMillis = gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode());
        Instant decisionAt = Instant.now();
        Instant exchangeNow = decisionAt.plusMillis(exchangeOffsetMillis);
        if (log.isDebugEnabled() && System.currentTimeMillis() >= runtime.nextLatencyLogAt) {
            runtime.nextLatencyLogAt = System.currentTimeMillis() + 5_000L;
            log.debug("策略行情分段延迟 instanceId={} symbol={} receiveDelayMillis={} queueWaitMillis={} eventAgeMillis={}", runtime.instance.getId(), runtime.symbol.getSymbol(),
                event.eventTime() == null || event.receivedAt() == null ? null : java.time.Duration.between(event.eventTime(), event.receivedAt().plusMillis(exchangeOffsetMillis)).toMillis(),
                java.time.Duration.between(event.receivedAt(), decisionAt).toMillis(), event.eventTime() == null ? null : java.time.Duration.between(event.eventTime(), exchangeNow).toMillis());
        }
        String freshnessFailure = org.dromara.quant.market.MarketEventFreshness.rejectionReason(event.eventTime(), event.receivedAt(), decisionAt, exchangeNow, maxEventAgeMillis);
        if (freshnessFailure != null) {
            if (!event.replay() && shouldInvalidateSlopeForExpiredEvent(event.type())) {
                runtimeTelemetryService.publishSlopeUnavailable(runtime, freshnessFailure, event.eventTime(), event.receivedAt());
            }
            reportExpiredMarketEvent(runtime, event, freshnessFailure, "EVALUATE", callbackStartedNanos, runtimeLockRequestedNanos, runtimeLockAcquiredNanos);
            return;
        }
        if ("MARK".equalsIgnoreCase(event.type())) {
            // MARK never enters entry evaluation and never updates the contract-price ladder.
            if (canEvaluateRestProtection(runtime) && usesMarkProtection(runtime)
                && event.price() != null && event.price().signum() > 0) {
                executionServiceCoordinator.evaluateExit(callbacks, runtime,
                    contextService.buildContext(runtime, event.price(), event, event.price()));
            }
            return;
        }
        if (!"TRADE".equalsIgnoreCase(event.type()) && !"KLINE".equalsIgnoreCase(event.type())) {
            return;
        }
        BigDecimal price = event.price() != null ? event.price() : runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis());
        if (price == null || price.signum() <= 0) {
            runtimeTelemetryService.publishSlopeUnavailable(runtime, "CURRENT_PRICE_MISSING", event.eventTime(), event.receivedAt());
            return;
        }
        if (runtime.position != null && !runtime.exitCoordinating.get()) {
            if (!positionService.updateRuntimeExtrema(callbacks, runtime, price)) {
                return;
            }
        }
        if (runtime.stateRefreshRequired) {
            runtimeTelemetryService.publishSlopeUnavailable(runtime, "STRATEGY_STATE_REFRESH_REQUIRED", event.eventTime(), event.receivedAt());
            return;
        }
        StrategyContext context = contextService.buildContext(runtime, price, event);
        EntryMaSnapshot decisionMaSnapshot = runtime.entryMa.snapshot();
        StrategySlopeEvaluation decisionSlope = runtimeTelemetryService.supports(runtime.plugin)
            ? runtimeTelemetryService.evaluate(runtime.plugin, context, runtime.params) : null;
        if (decisionSlope != null) {
            log.info("****** ++++策略实时斜率 instanceId={} symbol={} price={} slopePercent={} degrees={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), price,
                decisionSlope.slopePercent(), decisionSlope.degrees());
        }
        if (decisionLogs != null && runtimeTelemetryService.supports(runtime.plugin)) {
            if (decisionSlope == null || !decisionSlope.entryApproved()) {
                runtime.decisionLogCursor.reset();
            }
        }
        if (log.isDebugEnabled() && System.currentTimeMillis() >= runtime.nextLatencyLogAt) {
            log.debug("evaluate 到达遥测 instanceId={} symbol={} eventType={} price={} prevKlineOpen={} klineOpen={} klineClosed={}", runtime.instance.getId(),
            runtime.symbol.getSymbol(), event.type(), price, context.previousKlineOpenPrice(), context.klineOpenTime(), context.klineClosed());
        }
        runtimeTelemetryService.publishSlopeTelemetry(runtime, context, event.receivedAt(), event.type(), decisionMaSnapshot, decisionSlope);
        fenceSnapshotClosedCandle(callbacks, runtime, context);
        protectionStatusService.clearProtectionDegradedAfterConfirmedFlat(runtime);
        // 待确认交易或退出协调会暂停本轮开仓、退出和保护同步；实时斜率仍随有效行情更新。
        if (runtime.hasPendingAction() || runtime.exitCoordinating.get()) {
            if (runtime.hasPendingAction() && !runtime.positionReconciling) {
                callbacks.reconcile(runtime);
            }
            logEntryDecision(runtime, context, "PENDING_ACTION", "存在待确认交易或退出协调尚未完成，等待状态恢复");
            long now = System.currentTimeMillis();
            if (now >= runtime.nextPendingActionWarnAt) {
                runtime.nextPendingActionWarnAt = now + 30_000L;
                log.warn("策略决策暂停：存在待确认交易或退出协调尚未完成 instanceId={} credentialId={} symbol={} runMode={} pendingAction={} pendingOrderId={} pendingClientOrderId={} idempotencyKey={} exitCoordinating={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
                    runtime.state == null ? null : runtime.state.getPendingAction(),
                    runtime.state == null ? null : runtime.state.getPendingOrderId(),
                    runtime.state == null ? null : runtime.state.getPendingClientOrderId(),
                    runtime.state == null ? null : runtime.state.getPendingIdempotencyKey(), runtime.exitCoordinating.get());
            }
            return;
        }
        if (runtime.position == null) {
            if (runtime.positionReconciling && !runtime.positionFactsReady) {
                logEntryDecision(runtime, context, "POSITION_RECONCILING", "正在核实交易所持仓");
                long now = System.currentTimeMillis();
                if (now >= runtime.nextPositionReconcilingLogAt) {
                    runtime.nextPositionReconcilingLogAt = now + 30_000L;
                    log.warn("开仓暂停：正在核实交易所持仓 instanceId={} credentialId={} symbol={} runMode={} reason={} reconcileRequested={} nextRetryAt={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
                        runtime.positionReconciliationBlockReason, runtime.reconcileRequested.get(), runtime.nextReconcileAt);
                }
                return;
            }
            if (!runtime.positionFactsReady) {
                if (!runtime.positionReconciling) {
                    callbacks.reconcile(runtime);
                }
                logEntryDecision(runtime, context, "POSITION_FACTS_UNVERIFIED", "账户持仓事实核验未完成，已请求重新核实账户持仓");
                long now = System.currentTimeMillis();
                if (now >= runtime.nextPositionReconcilingLogAt) {
                    runtime.nextPositionReconcilingLogAt = now + 30_000L;
                    log.info("开仓暂停：账户持仓事实尚未完成核验 instanceId={} credentialId={} symbol={}", runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                }
                return;
            }
            // Allow bounded scheduler/network jitter while retaining fail-closed behavior for sustained staleness.
            long positionFactsMaxAgeMillis = Math.max(1, properties.getReconcile().getIntervalSeconds()) * 1_000L + 15_000L;
            if (System.currentTimeMillis() - runtime.positionFactsVerifiedAt > positionFactsMaxAgeMillis) {
                logEntryDecision(runtime, context, "POSITION_FACTS_STALE", "账户持仓事实已过期，等待新快照后再开仓");
                // Staleness must actively trigger reconciliation; otherwise an idle or low-volume
                // symbol can remain blocked indefinitely because no later event requests a refresh.
                // requestReconciliation is bounded by nextReconcileAt and coalesces concurrent requests.
                callbacks.reconcile(runtime);
                long now = System.currentTimeMillis();
                if (now >= runtime.nextPositionReconcilingLogAt) {
                    runtime.nextPositionReconcilingLogAt = now + 30_000L;
                    log.warn("开仓暂停：账户级持仓快照已过期 instanceId={} credentialId={} symbol={} ageMs={} maxAgeMs={}", runtime.instance.getId(), runtime.credential.getId(),
                        runtime.symbol.getSymbol(), now - runtime.positionFactsVerifiedAt, positionFactsMaxAgeMillis);
                }
                return;
            }
            if (!"RUNNING".equals(runtime.instance.getStatus())) {
                logEntryDecision(runtime, context, "INSTANCE_NOT_RUNNING", "策略实例未处于 RUNNING 状态，是：" + runtime.instance.getStatus());
                log.warn("开仓暂停：策略实例状态不是 RUNNING instanceId={} symbol={} status={}", runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.instance.getStatus());
                return;
            }
            String recoveryBlockCode = entryRecoveryBlockCode(runtime.state);
            if (recoveryBlockCode != null) {
                String recoveryMessage = "PROTECTION_CLEANUP_RECOVERY_REQUIRED".equals(recoveryBlockCode)
                    ? "持仓已确认关闭，旧周期保护单尚未完成交易所核验和清理"
                    : "遗留订单或持仓状态尚未完成恢复核实";
                logEntryDecision(runtime, context, recoveryBlockCode, recoveryMessage);
                if (shouldRequestEntryRecoveryVerification(runtime.state, runtime.positionReconciling)) {
                    callbacks.reconcile(runtime);
                }
                long now = System.currentTimeMillis();
                if (now >= runtime.nextRecoveryRequiredLogAt) {
                    runtime.nextRecoveryRequiredLogAt = now + 30_000L;
                    log.warn("开仓暂停：交易状态恢复门禁仍未解除 instanceId={} credentialId={} symbol={} stateId={} stateVersion={} positionState={} positionId={} positionCycleKey={} positionQty={} pendingAction={} pendingOrderId={} pendingClientOrderId={} idempotencyKey={} recoveryRequired={} unsafeRecovery={} otherRecoveryRequired={} otherUnsafeRecovery={} protectionRecoveryRequired={} protectionUnsafeRecovery={} protectionCleanupPending={} protectionDegraded={} positionFactsReady={} reconcileBlockReason={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.state.getId(), runtime.state.getVersion(),
                        runtime.state.getStatus(), runtime.state.getPositionId(), runtime.state.getPositionCycleKey(), runtime.state.getPositionQty(),
                        runtime.state.getPendingAction(), runtime.state.getPendingOrderId(), runtime.state.getPendingClientOrderId(),
                        runtime.state.getPendingIdempotencyKey(), runtime.state.getRecoveryRequired(), runtime.state.getUnsafeRecovery(),
                        runtime.state.getOtherRecoveryRequired(), runtime.state.getOtherUnsafeRecovery(),
                        runtime.state.getProtectionRecoveryRequired(), runtime.state.getProtectionUnsafeRecovery(),
                        runtime.protectionCleanupPending, runtime.protectionDegraded, runtime.positionFactsReady,
                        runtime.positionReconciliationBlockReason);
                }
                return;
            }
            if (runtime.state != null && !"CLOSED".equals(runtime.state.getStatus()) && runtime.state.getPositionQty() != null && runtime.state.getPositionQty().signum() > 0) {
                logEntryDecision(runtime, context, "LOCAL_POSITION_PENDING", "本地存在尚未确认关闭的持仓");
                log.warn("计算是否产生开仓信号前判断问题4：{}，交易对：{}", "本地存在尚未确认关闭的持仓", runtime.symbol);
                return;
            }
            evaluateEntry(callbacks, runtime, context, decisionMaSnapshot, decisionSlope);
        } else {
            logEntryDecision(runtime, context, "POSITION_OPEN", "该策略实例已有持仓，不重复开仓");
            log.debug("持仓处理：跳过开仓并检查退出条件和保护单 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            // 先处理已经越过阈值的本地退出，避免先挂已穿价的条件单。
            executionServiceCoordinator.evaluateExit(callbacks, runtime, context, decisionSlope);
            if (runtime.position != null && !runtime.hasPendingAction() && System.currentTimeMillis() >= runtime.nextProtectionSyncAt) {
                runtime.nextProtectionSyncAt = System.currentTimeMillis() + 2000;
                protectionService.syncPluginProtections(callbacks, runtime, context);
            }
        }
    }

    /**
     * 全账户快照可能在运行时未活跃时确认平仓；首次收到新鲜行情时封锁当前 K 线并重启保护清理对账。
     */
    private void fenceSnapshotClosedCandle(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context) {
        QuantStrategyPositionState state = runtime.state;
        if (runtime.position != null || state == null || !"CLOSED".equals(state.getStatus()) || context.klineOpenTime() == null
            || !Boolean.TRUE.equals(state.getRecoveryRequired()) && !Boolean.TRUE.equals(state.getUnsafeRecovery())) {
            return;
        }
        positionSettlementService.blockCloseCandle(runtime, context.klineOpenTime());
        runtime.nextReconcileAt = 0L;
        callbacks.reconcile(runtime);
    }

    private void reportExpiredMarketEvent(ActiveRuntime runtime, ExchangeGateway.MarketEvent event, String reason, String stage, long callbackStartedNanos,
                                          long runtimeLockRequestedNanos, long runtimeLockAcquiredNanos) {
        synchronized (runtime) {
            if (runtime.closed) {
                return;
            }
            if (shouldInvalidateSlopeForExpiredEvent(event.type())) {
                runtimeTelemetryService.publishSlopeUnavailable(runtime, reason, event.eventTime(), event.receivedAt());
            }
        }
        long now = System.currentTimeMillis();
        if (now < runtime.nextExpiredMarketLogAt) {
            return;
        }
        runtime.nextExpiredMarketLogAt = now + 10_000L;
        long observedNanos = System.nanoTime();
        Instant observedAt = Instant.now();
        long offsetMillis = gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode());
        Instant observedExchangeTime = observedAt.plusMillis(offsetMillis);
        long callbackElapsedMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(observedNanos - callbackStartedNanos);
        Long runtimeLockWaitMillis = runtimeLockRequestedNanos < 0 ? null
            : java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(runtimeLockAcquiredNanos - runtimeLockRequestedNanos);
        Long preEvaluateMillis = runtimeLockAcquiredNanos < 0 ? null
            : java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(observedNanos - runtimeLockAcquiredNanos);
        synchronized (runtime) {
            if (runtime.closed) {
                return;
            }
            logUnavailableEntry(runtime, event, "STALE_MARKET", "行情事件过期或时间异常，已丢弃本次决策；原因=" + reason);
        }
        log.warn("策略丢弃过期或时间异常行情，未更新本地行情状态 instanceId={} mode={} symbol={} eventType={} stage={} reason={} eventTime={} receivedAt={} observedAt={} exchangeOffsetMillis={} exchangeNow={} eventAgeMillis={} localReceiveAgeMillis={} callbackElapsedMillis={} runtimeLockWaitMillis={} preEvaluateMillis={} maxEventAgeMillis={}",
            runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), event.type(), stage, reason, event.eventTime(), event.receivedAt(), observedAt,
            offsetMillis, observedExchangeTime, event.eventTime() == null ? null : java.time.Duration.between(event.eventTime(), observedExchangeTime).toMillis(),
            event.receivedAt() == null ? null : java.time.Duration.between(event.receivedAt(), observedAt).toMillis(), callbackElapsedMillis, runtimeLockWaitMillis,
            preEvaluateMillis, Math.max(1, properties.getMarket().getMaxEventAgeMillis()));
    }

    private void logUnavailableEntry(ActiveRuntime runtime, ExchangeGateway.MarketEvent event, String code, String reason) {
        if (decisionLogs == null || event.replay() || !("TRADE".equals(event.type()) || "KLINE".equals(event.type()))) {
            return;
        }
        BigDecimal price = event.price() == null ? runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis()) : event.price();
        if (price != null && price.signum() > 0) {
            logEntryDecision(runtime, contextService.buildContext(runtime, price, event), code, reason);
        }
    }
    private Optional<EntrySignal> evaluateEntry( StrategyPlugin plugin, StrategyContext context,
                                                        Map<String, Object> params, StrategyMarketDataSnapshot marketData) {
        StrategyMarketDataCapability capability = StrategyRuntimeContextService.marketDataCapability(plugin);
        return capability == null ? plugin.evaluateEntry(context, params)
            : capability.evaluateEntry(context, params, marketData);
    }

    /** 在原有准入门禁后核实历史保护清理证明，再使用当前有效行情开仓。 */
    void evaluateEntry(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                               StrategySlopeEvaluation decisionSlope) {
        Long strategySymbolId = runtime.strategySymbol == null ? null : runtime.strategySymbol.getId();
        if (strategySymbolId == null) {
            // 未持久化的测试/构造上下文不应发起分布式锁请求；生产实例始终有绑定 ID。
            synchronized (runtime.entryDispatchLock) {
                evaluateEntryLocked(callbacks, runtime, context, decisionMaSnapshot, decisionSlope);
            }
            return;
        }
        RLock distributedLock = redissonClient.getLock(StrategyRuntimeKeys.strategySymbolLock(strategySymbolId));
        distributedLock.lock();
        try {
            synchronized (runtime.entryDispatchLock) {
                evaluateEntryLocked(callbacks, runtime, context, decisionMaSnapshot, decisionSlope);
            }
        } finally {
            if (distributedLock.isHeldByCurrentThread()) distributedLock.unlock();
        }
    }

    /** 开仓决策与实际派单共用同一临界区，避免暂停请求与开仓请求交错。 */
    private void evaluateEntryLocked(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategySlopeEvaluation decisionSlope) {
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly || runtime.entrySetupBlocked) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        String recoveryBlockCode = entryRecoveryBlockCode(runtime.state);
        if (runtime.hasPendingAction() || recoveryBlockCode != null) {
            if (!runtime.positionReconciling) {
                callbacks.reconcile(runtime);
            }
            String reason = runtime.hasPendingAction() ? "PENDING_ACTION" : recoveryBlockCode;
            logEntryDecision(runtime, context, reason, "存在待确认交易或未完成的交易恢复，禁止新开仓");
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            if (runtime.protectionCleanupPending && !runtime.positionReconciling) {
                callbacks.reconcile(runtime);
            }
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        long strategyEvaluationStartedAt = System.nanoTime();
        Optional<EntrySignal> signal;
        if (StrategyRuntimeContextService.requiresEntryMarketData(runtime.plugin, runtime.params)
            && decisionSlope != null && decisionSlope.entryApproved()) {
            String entryMaBlockReason = marketDataReadinessService.entryMaMarketBlockReason(runtime, decisionMaSnapshot);
            if (entryMaBlockReason != null) {
                runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
                logEntryDecision(runtime, context, "ENTRY_MA_" + entryMaBlockReason,
                    contextService.entryMaMarketDiagnostic(runtime, decisionMaSnapshot, entryMaBlockReason));
                return;
            }
        }
        StrategyMarketDataSnapshot marketData = new StrategyMarketDataSnapshot(
            decisionMaSnapshot.historyReady(), decisionMaSnapshot.streamReady(), decisionMaSnapshot.ma5(),
            decisionMaSnapshot.ma7(), decisionMaSnapshot.closedKlines(), decisionMaSnapshot.eventTime(),
            decisionMaSnapshot.receivedAt(), decisionMaSnapshot.lastClosedKlineOpenTime());
        signal = evaluateEntry(runtime.plugin, context, runtime.params, marketData);
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            if (decisionSlope != null && decisionSlope.entryApproved() && StrategyRuntimeContextService.requiresEntryMarketData(runtime.plugin, runtime.params)) {
                EntrySignal.Direction candidateDirection = decisionSlope.rawDegrees() > 0
                    ? EntrySignal.Direction.LONG : EntrySignal.Direction.SHORT;
                StrategyMarketDataCapability capability = StrategyMarketDataCapability.resolve(runtime.plugin);
                String marketDataRejection = capability == null ? null
                    : capability.entryMarketDataRejectionReason(runtime.params, marketData, candidateDirection);
                if (marketDataRejection != null) {
                    String expectedDirection = candidateDirection == EntrySignal.Direction.LONG ? "MA5>MA7" : "MA5<MA7";
                    logEntryDecision(runtime, context, "ENTRY_MA_" + marketDataRejection,
                        "斜率方向=" + candidateDirection + "；角度=" + decisionSlope.degrees()
                            + "；MA5=" + marketData.ma5() + "；MA7=" + marketData.ma7()
                            + "；要求=" + expectedDirection + "；过滤原因=" + marketDataRejection);
                } else {
                    logEntryDecision(runtime, context, "ENTRY_PLUGIN_FILTER_REJECTED",
                        "斜率达到开仓阈值，但插件未产生开仓信号；请检查插件自身过滤条件和本次市场数据快照");
                }
            }
            return;
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            logEntryDecision(runtime, context, "ENTRY_RETRY_BACKOFF", "开仓失败退避尚未到期，暂不重复派单");
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = runtime.strategy.getMaxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            Long openCount;
            try {
                // FIXED: 统计状态包含 OPEN_PENDING，避免并发下突破最大开仓数。
                openCount = runtimeLedgerMapper.countStrategyExposures(runtime.strategy.getId(), runtime.credential.getId());
                if (openCount == null) {
                    throw new org.springframework.dao.DataRetrievalFailureException("无法获取策略敞口数量");
                }
            } catch (org.springframework.dao.DataAccessException ex) {
                // 持仓事实不可读时必须停止本次开仓，不能在数据库连接异常期间放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行");
                log.warn("策略开仓跳过：最大持仓数查询失败 instanceId={} symbol={} error={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
                return;
            }
            if (openCount != null && openCount >= maxOpenCount) {
                List<Map<String, Object>> exposures = null;
                String reason = "达到策略最大持仓数";
                try {
                    exposures = runtimeLedgerMapper.findStrategyExposures(runtime.strategy.getId(), runtime.credential.getId());
                    reason += formatStrategyExposureDetails(exposures);
                } catch (RuntimeException ex) {
                    reason += "；占用持仓明细查询失败";
                    log.warn("策略最大持仓占用明细查询失败 instanceId={} strategyId={} credentialId={} error={}", runtime.instance.getId(),
                        runtime.strategy.getId(), runtime.credential.getId(), ex.getMessage());
                }
                logEntryDecision(runtime, context, "MAX_POSITIONS", reason);
                log.warn("策略开仓跳过：达到最大持仓数 instanceId={} symbol={} openCount={} maxOpenCount={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), openCount, maxOpenCount, reason);
                logExposureDiagnostic(runtime, openCount, maxOpenCount, exposures);
                return;
            }
        }

        // 先保留并核实旧关闭事实，不能等 OPEN_PENDING 覆盖后才尝试释放历史预留。
        if (runtime.state != null && "CLOSED".equals(runtime.state.getStatus()) && !runtime.hasPendingAction()) {
            try {
                executionService.releaseClosedOpenReservationsForRuntime(runtime.credential.getId(), runtime.instance.getId(), runtime.symbol.getSymbol(),
                 runtime.credential.getRunMode());
            } catch (RuntimeException ex) {
                logEntryDecision(runtime, context, "CLOSED_RESERVATION_UNAVAILABLE", org.dromara.quant.decision.TradeDecisionLogSupport.safeReason(ex));
                log.warn("策略开仓等待历史预留核实 instanceId={} symbol={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
                return;
            }
        }

        boolean paper = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        BigDecimal availableBalance;
        org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot;
        if (paper) {
            balanceSnapshot = null;
            availableBalance = paperTradingService.availableBalance(runtime.credential.getId());
        } else {
            try {
                balanceSnapshot = balanceCache.requireSnapshot(runtime.credential.getId());
                availableBalance = openCapacityService.availableBalance(runtime.credential.getId(), balanceSnapshot);
                executionService.requireReadyForRuntime(runtime.credential.getId(), runtime.symbol.getSymbol(), leverage, StrategyRuntimeCalculations.effectiveMarginMode(runtime));
            } catch (RuntimeException ex) {
                logEntryDecision(runtime, context, "ACCOUNT_NOT_READY", org.dromara.quant.decision.TradeDecisionLogSupport.safeReason(ex));
                log.debug("策略开仓等待账户余额或交易设置校准 instanceId={} symbol={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
                if (ex instanceof LiveTradingGate.LiveTradingBlockedException) {
                    notifyPreparationBlocked(runtime, ex.getMessage());
                }
                return;
            }
        }
        if (availableBalance == null || availableBalance.signum() <= 0) {
            logEntryDecision(runtime, context, "INSUFFICIENT_BALANCE", "可用余额不足");
            log.debug("策略开仓跳过：可用余额不足 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        BigDecimal targetMargin = availableBalance.multiply(openRatio);
        BigDecimal targetNotional = targetMargin.multiply(BigDecimal.valueOf(leverage));
        BigDecimal quantity = targetNotional.divide(context.currentPrice(), 16, RoundingMode.DOWN);
        if (quantity.signum() <= 0) {
            logEntryDecision(runtime, context, "ZERO_QUANTITY", "下单数量为零");
            log.debug("策略开仓跳过：下单数量为零 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }
        if (runtime.protectionRule != null) {
            BigDecimal firstCloseQuantity = null;
            try {
                quantity = org.dromara.quant.exchange.QuantityNormalizer.quantity(quantity, runtime.protectionRule, "MARKET");
                firstCloseQuantity = StrategyRuntimeContextService.positionLifecyclePolicy(runtime.plugin).initialTakeProfitTargetQuantity(quantity, runtime.params);
                if (firstCloseQuantity != null) {
                    org.dromara.quant.exchange.QuantityNormalizer.quantity(firstCloseQuantity, runtime.protectionRule, "MARKET");
                }
            } catch (IllegalArgumentException ex) {
                String reason = "开仓或首次止盈数量不满足交易规则：" + ex.getMessage();
                logEntryDecision(runtime, context, "PROTECTION_QUANTITY_INVALID", reason + "；计划开仓数量=" + quantity.toPlainString()
                    + "；首次止盈计划数量=" + (firstCloseQuantity == null ? "N/A" : firstCloseQuantity.toPlainString()));
                log.warn("策略开仓数量不符合交易所过滤器 instanceId={} symbol={} plannedQuantity={} firstCloseQuantity={} lotMaxQty={} marketMaxQty={} reason={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), quantity, firstCloseQuantity, runtime.protectionRule.maxQuantity(),
                    runtime.protectionRule.marketMaxQuantity(), ex.getMessage());
                return;
            }
        }
        BigDecimal margin = quantity.multiply(context.currentPrice()).divide(BigDecimal.valueOf(leverage), 16, RoundingMode.HALF_UP);
        if (margin.signum() <= 0) {
            logEntryDecision(runtime, context, "INVALID_MARGIN", "计算保证金非正数");
            log.warn("策略开仓跳过：计算保证金非正数 instanceId={} symbol={} margin={} quantity={} currentPrice={} leverage={}", runtime.instance.getId(), runtime.symbol.getSymbol(), margin,
             quantity, context.currentPrice(), leverage);
            return;
        }
        BigDecimal retryQuantity = quantity;
        try {
            if (!runtime.entryRetryGate.allow(System.currentTimeMillis(), () -> executionService.requireOpenCapacityForRuntime(runtime.credential.getId(),
             runtime.strategy.getId(), runtime.instance.getId(), runtime.symbol.getSymbol(), signal.get().direction() == EntrySignal.Direction.LONG ? "BUY" : "SELL",
        retryQuantity, context.currentPrice(), leverage, StrategyRuntimeCalculations.effectiveMarginMode(runtime), runtime.credential.getRunMode(), balanceSnapshot))) {
                return;
            }
        } catch (RuntimeException ex) {
            logEntryDecision(runtime, context, "RETRY_STATE_UNAVAILABLE", org.dromara.quant.decision.TradeDecisionLogSupport.safeReason(ex));
            return;
        }

        // 资金与风控准入后再次验证原始行情时间，禁止按过期点位追单。
        long exchangeOffsetMillis = gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode());
        Instant exchangeNow = Instant.now().plusMillis(exchangeOffsetMillis);
        if (!runtime.marketHealthy || !runtime.marketStreamReady || !org.dromara.quant.market.MarketEventFreshness.isExchangeTimeFresh(context.eventTime(), exchangeNow,
            properties.getMarket().getMaxEventAgeMillis())) {
            logEntryDecision(runtime, context, "STALE_AFTER_ADMISSION", "资金准入后行情不可用或事件已过期");
            log.warn("策略开仓跳过：资金准入后行情不可用或事件已过期 instanceId={} symbol={} marketHealthy={} marketStreamReady={} eventTime={} maxEventAgeMillis={}", runtime.instance.getId(),
             runtime.symbol.getSymbol(), runtime.marketHealthy, runtime.marketStreamReady, context.eventTime(), Math.max(1, properties.getMarket().getMaxEventAgeMillis()));
            return;
        }
        // 准备期间的私有事件或租约转移会使清理证明失效，不能沿用旧证明开仓。
        if (!protectionService.entryProtectionReadyForEvent(callbacks, runtime, context)) {
            String blockReason = protectionService.entryProtectionBlockReason(runtime, context);
            logEntryDecision(runtime, context, "ENTRY_PROTECTION_" + blockReason, "开仓前保护清理门禁未放行：" + blockReason);
            log.info("策略开仓被保护清理门禁拦截 instanceId={} symbol={} reason={} cleanupReady={} cleanupRunning={} cleanupGeneration={} proofGeneration={} cleanupConfirmedAt={} eventTime={} positionFactsReady={} hasPendingAction={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), blockReason, runtime.entryProtectionCleanupReady, runtime.entryProtectionCleanupRunning,
                runtime.entryProtectionCleanupGeneration.get(), runtime.entryProtectionCleanupProofGeneration, runtime.entryProtectionCleanupConfirmedAt,
                context.eventTime(), runtime.positionFactsReady, runtime.hasPendingAction());
            return;
        }
        // 开仓前重新读取持久化开关，避免其他节点/监督周期尚未刷新缓存时沿用旧状态。
        // 查询失败时必须 fail closed；不能因数据库暂时不可读而放行新开仓。
        // 生产 Runtime 必须有持久化绑定 ID；无 ID 仅用于单元测试/内部构造上下文，不能查询 null 主键并误判为绑定不存在。
        Long persistedBindingId = runtime.strategySymbol.getId();
        if (persistedBindingId != null) {
            QuantStrategySymbol latestBinding;
            try {
                latestBinding = strategySymbolMapper.selectById(persistedBindingId);
            } catch (RuntimeException ex) {
                log.warn("开仓暂停：无法核实交易对运行开关 instanceId={} strategySymbolId={} errorType={}",
                    runtime.instance.getId(), persistedBindingId, ex.getClass().getSimpleName());
                return;
            }
            if (latestBinding == null || Boolean.FALSE.equals(latestBinding.getRuntimeEnabled())) {
                runtime.runtimeEnabled = false;
                runtime.strategySymbol.setRuntimeEnabled(false);
                logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "数据库中的交易对运行开关已关闭或绑定已不存在");
                return;
            }
            runtime.runtimeEnabled = true;
            runtime.strategySymbol.setRuntimeEnabled(latestBinding.getRuntimeEnabled());
        }

        // 仅在开仓前置条件满足后占用本根 K 线；余额或持仓条件暂不满足时允许后续行情重新评估。
        if (!entryGuardService.tryClaim(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.klineOpenTime())) {
            logEntryDecision(runtime, context, "KLINE_ALREADY_CLAIMED", "本根 K 线已占用开仓保护记录");
            log.debug("策略开仓跳过：本根K线已占用开仓保护记录 instanceId={} symbol={} klineOpenTime={}", runtime.instance.getId(), runtime.symbol.getSymbol(), context.klineOpenTime());
            return;
        }

        executionServiceCoordinator.dispatchOpen(callbacks, runtime, context, decisionSlope,
            signal.get(), quantity, margin, leverage, openRatio, paper);
    }

    static String formatStrategyExposureDetails(List<Map<String, Object>> exposures) {
        if (exposures == null) {
            return "；占用持仓明细暂不可用";
        }
        if (exposures.isEmpty()) {
            return "；占用持仓明细为空";
        }
        String details = exposures.stream().map(exposure -> {
            String symbol = Objects.toString(exposure.get("symbol"), "未知交易对");
            String side = Objects.toString(exposure.get("positionSide"), "");
            String status = Objects.toString(exposure.get("positionStatus"), "状态未知");
            StringBuilder detail = new StringBuilder(symbol);
            if (!side.isBlank()) {
                detail.append(" ").append("LONG".equalsIgnoreCase(side) ? "多头" : "SHORT".equalsIgnoreCase(side) ? "空头" : side);
            }
            detail.append("（状态=").append(status);
            String strategyQuantity = formatExposureValue(exposure.get("strategyQty"));
            if (strategyQuantity != null) {
                detail.append("，策略数量=").append(strategyQuantity);
            }
            String localQuantity = formatExposureValue(exposure.get("localPositionQty"));
            if (localQuantity != null) {
                detail.append("，本地数量=").append(localQuantity);
            }
            String openTime = "OPEN_PENDING".equalsIgnoreCase(status) ? null : formatExposureOpenTime(exposure.get("openedAt"));
            if (openTime != null) {
                detail.append("，开仓时间=").append(openTime);
            }
            if (exposure.get("positionId") != null) {
                detail.append("，持仓ID=").append(exposure.get("positionId"));
            }
            if (exposure.get("pendingAction") != null) {
                detail.append("，待确认动作=").append(exposure.get("pendingAction"));
            }
            if (exposure.get("instanceId") != null) {
                detail.append("，实例ID=").append(exposure.get("instanceId"));
            }
            return detail.append("）").toString();
        }).collect(java.util.stream.Collectors.joining("；"));
        return "；占用持仓：" + details;
    }

    private static String formatExposureValue(Object value) {
        return value instanceof BigDecimal decimal ? decimal.stripTrailingZeros().toPlainString() : Objects.toString(value, null);
    }

    private static String formatExposureOpenTime(Object value) {
        if (value instanceof LocalDateTime time) {
            return time.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toLocalDateTime().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        }
        return value == null ? null : Objects.toString(value).replace('T', ' ');
    }

    private void logExposureDiagnostic(ActiveRuntime runtime, Long openCount, Integer maxOpenCount, List<Map<String, Object>> exposures) {
        if (exposures == null) {
            return;
        }
        long now = System.currentTimeMillis();
        Long nextLogAt = nextExposureDiagnosticLogAt.get(runtime.instance.getId());
        if (nextLogAt != null && now < nextLogAt) {
            return;
        }
        nextExposureDiagnosticLogAt.put(runtime.instance.getId(), now + 60_000L);
        log.warn("策略最大持仓占用明细 instanceId={} symbol={} runMode={} strategyId={} credentialId={} openCount={} maxOpenCount={} exposures={}", runtime.instance.getId(),
            runtime.symbol.getSymbol(), runtime.credential.getRunMode(), runtime.strategy.getId(), runtime.credential.getId(), openCount, maxOpenCount, exposures);
    }

    private void logEntryDecision(ActiveRuntime runtime, StrategyContext context, String code, String reason) {
        if (decisionLogs == null || !runtimeTelemetryService.supports(runtime.plugin)) {
            return;
        }
        // 仅当前交易对已有实际持仓时过滤开仓阻止日志；OPEN_PENDING 的预期数量不代表已成交持仓。
        boolean hasPosition = runtime.position != null && runtime.position.getQuantity() != null
            && runtime.position.getQuantity().signum() > 0;
        if (!hasPosition && runtime.state != null && runtime.state.getPositionId() != null
            && !"CLOSED".equals(runtime.state.getStatus()) && !"OPEN".equalsIgnoreCase(runtime.state.getPendingAction())
            && runtime.state.getPositionQty() != null && runtime.state.getPositionQty().signum() > 0) {
            hasPosition = true;
        }
        if (hasPosition) {
            return;
        }
        try {
            var slope = runtimeTelemetryService.evaluate(runtime.plugin, context, runtime.params);
            if (slope == null || !slope.entryApproved()) {
                runtime.decisionLogCursor.reset();
                return;
            }
            decisionLogs.record(runtimeTelemetryService.decisionSnapshot(runtime, context).eventKey(runtime.decisionLogCursor.key(context.klineOpenTime(), code + ":" + reason.replaceAll("[+-]?\\d+(?:\\" +
             ".\\d+)?", "#"))).recordType("EVALUATION").operation("OPEN").direction(slope.rawDegrees() > 0 ? "LONG" : "SHORT").status("BLOCKED").reasonCode(code).reason(reason).build());
        } catch (RuntimeException ignored) { /* 日志不能影响策略。 */ }
    }

    /**
     * 后台发送准备阶段拒绝原因；数据库通知写入不得阻塞行情，按实例限频。
     */
    private void notifyPreparationBlocked(ActiveRuntime runtime, String reason) {
        long now = System.currentTimeMillis();
        if (now < runtime.nextPreparationNoticeAt) {
            return;
        }
        runtime.nextPreparationNoticeAt = now + 60_000L;
        Thread.ofVirtual().name("quant-preparation-notice").start(() -> notificationService.notifyLiveBlocked(runtime.credential.getId(), runtime.symbol.getSymbol(), reason));
    }
}
