package org.dromara.quant.runtime.market;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.decision.spi.StrategyDecisionLogCapability;
import org.dromara.quant.exchange.ExchangeCredentialFactory;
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
import org.dromara.quant.runtime.execution.StrategyRuntimeExecutionService;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.EntryMaSnapshot;
import org.dromara.quant.runtime.internal.StrategyRuntimeCalculations;
import org.dromara.quant.runtime.internal.StrategyRuntimeCallbacks;
import org.dromara.quant.runtime.position.StrategyPositionPerformanceService;
import org.dromara.quant.runtime.position.StrategyRuntimePositionService;
import org.dromara.quant.runtime.position.StrategyRuntimePositionSettlementService;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionService;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionStatusService;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.runtime.telemetry.SlopeContextSnapshot;
import org.dromara.quant.runtime.telemetry.StrategyRuntimeTelemetryService;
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
public class StrategyRuntimeDecisionService {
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
    public void checkStaleMarketProtectionPrices(StrategyRuntimeCallbacks callbacks, Collection<ActiveRuntime> activeRuntimes) {
        long nowMillis = System.currentTimeMillis();
        long maxEventAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
        // 先记录本轮持仓引用，避免复用在该持仓变化前就已开始查询的价格。
        List<RestProtectionPoll> polls = new ArrayList<>();
        for (ActiveRuntime runtime : activeRuntimes) {
            if (runtime != null) {
                // Best-effort only: collecting cache-reuse hints must not wait on a later runtime.
                // The worker captures authoritative identity under its own lock before querying.
                var first = RestProtectionIdentity.capture(runtime);
                var second = RestProtectionIdentity.capture(runtime);
                polls.add(new RestProtectionPoll(runtime, first.sameObservation(second) ? first : null));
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
                    || nowMillis < runtime.decision.nextRestProtectionPollAt) {
                    continue;
                }
                runtime.decision.nextRestProtectionPollAt = nowMillis + 2_000L;
            }
            String queryKey = runtime.credential.getId() + ":" + runtime.symbol.getSymbol().toUpperCase(Locale.ROOT);
            if (!restProtectionPriceQueries.add(queryKey)) {
                continue;
            }
            try {
                callbacks.executor().execute(() -> {
                    try {
                        RestProtectionIdentity expected;
                        String runMode;
                        String symbol;
                        boolean mark;
                        synchronized (runtime) {
                            if (!canEvaluateRestProtection(runtime)) {
                                return;
                            }
                            expected = RestProtectionIdentity.capture(runtime);
                            runMode = expected.runMode();
                            symbol = runtime.symbol.getSymbol();
                            mark = usesMarkProtection(runtime);
                            // An independent live MARK may arrive while this REST worker waits in the queue.
                            if (mark && !isMarketPriceStale(runtime, Instant.now(), maxEventAgeMillis)) return;
                        }
                        var market = new RestProtectionMarket(runMode, symbol.toUpperCase(Locale.ROOT), mark);
                        // Public prices shared across accounts must not be reused if this cycle/version changed
                        // between the initial poll snapshot and worker capture.
                        ExchangeGateway.PriceSnapshot snapshot = expected.sameObservation(poll.identity())
                            ? roundPrices.get(market) : null;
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
                        synchronized (runtime) {
                            if (!canEvaluateRestProtection(runtime) || !expected.matches(runtime)
                                || !isMarketPriceStale(runtime, Instant.now(), maxEventAgeMillis)) {
                                return;
                            }
                            // Even if a newer WS MARK has since aged out, a delayed REST observation
                            // must never rewind protection decisions within the same position cycle.
                            var latestMark = runtime.market.latestMarkEvent();
                            if (mark && isPositionMarkObservation(runtime, latestMark)
                                && !observedAt.isAfter(latestMark.eventTime())) {
                                return;
                            }
                            boolean markPeak = mark && contextService.usesMarkPricePeak(runtime);
                            if (!contextService.isPositionPriceAfterEntry(runtime, observedAt)) {
                                return;
                            }
                            int previousStep = runtime.state.getHighestStep() == null ? 0 : runtime.state.getHighestStep();
                            if (markPeak && positionPerformanceService.updateMaximumReturnRate(runtime, price)) {
                                runtime.decision.nextProtectionSyncAt = 0L;
                            }
                            if (runtime.isStateRefreshRequired()) {
                                callbacks.reconcile(runtime);
                                return;
                            }
                            if ((!mark || markPeak) && !positionService.updateRuntimeExtrema(callbacks, runtime, price)) {
                                return;
                            }
                            if (markPeak && runtime.state.getHighestStep() != null && runtime.state.getHighestStep() > previousStep) {
                                runtime.decision.nextProtectionSyncAt = 0L;
                            }
                            ExchangeGateway.MarketEvent event = new ExchangeGateway.MarketEvent(mark ? "MARK" : "TRADE", runtime.symbol.getSymbol(),
                                runtime.strategySymbol.getIntervalCode(), price, null, observedAt);
                            StrategyContext context = contextService.buildContext(runtime, price, event, mark ? price : null);
                            // Keep verified cycle ownership, immutable context and exit intent in the same runtime critical section.
                            // evaluateExit only prepares the exit and submits its asynchronous worker.
                            executionServiceCoordinator.evaluateExit(callbacks, runtime, context);
                            if (mark && contextService.usesMarkPricePeak(runtime) && expected.sameCycle(runtime)
                                && !runtime.hasPendingAction() && !runtime.isExitCoordinating()
                                && runtime.decision.nextProtectionSyncAt == 0L) {
                                runtime.decision.nextProtectionSyncAt = System.currentTimeMillis() + 2000;
                                protectionService.syncPluginProtections(callbacks, runtime, context);
                            }
                        }
                    } catch (RuntimeException ex) {
                        long logNow = System.currentTimeMillis();
                        if (logNow >= runtime.decision.nextRestProtectionPriceLogAt) {
                            runtime.decision.nextRestProtectionPriceLogAt = logNow + 60_000L;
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

    private record RestProtectionPoll(ActiveRuntime runtime, RestProtectionIdentity identity) { }

    /** Capture scalar cycle identity as well as references: a single-position state object is reused for a later cycle. */
    private record RestProtectionIdentity(QuantPosition position, QuantStrategyPositionState state,
            String cycleKey, Long statePositionId, Long positionId, String stateDirection, String positionDirection,
            Integer version, BigDecimal stateQuantity, BigDecimal positionQuantity, BigDecimal entryPrice,
            String pendingAction, Long credentialId, Long credentialVersion, String runMode,
            long positionFactsGeneration, Long leaseEpoch) {
        static RestProtectionIdentity capture(ActiveRuntime runtime) {
            var p = runtime.position;
            var s = runtime.state;
            var lease = runtime.leaseSnapshot();
            var credential = runtime.credential;
            return new RestProtectionIdentity(p, s, s == null ? null : s.getPositionCycleKey(),
                s == null ? null : s.getPositionId(), p == null ? null : p.getId(),
                s == null ? null : s.getDirection(), p == null ? null : p.getPositionSide(),
                s == null ? null : s.getVersion(), s == null ? null : s.getPositionQty(),
                p == null ? null : p.getQuantity(), p == null ? null : p.getEntryPrice(), s == null ? null : s.getPendingAction(),
                credential == null ? null : credential.getId(), credential == null ? null : credential.getCredentialRuntimeVersion(),
                credential == null ? null : credential.getRunMode(), runtime.positionFactsGeneration(), lease == null ? null : lease.epoch());
        }

        boolean sameObservation(RestProtectionIdentity latest) {
            return latest != null && position == latest.position && state == latest.state
                && Objects.equals(cycleKey, latest.cycleKey) && Objects.equals(statePositionId, latest.statePositionId)
                && Objects.equals(positionId, latest.positionId) && Objects.equals(stateDirection, latest.stateDirection)
                && Objects.equals(positionDirection, latest.positionDirection) && Objects.equals(version, latest.version)
                && sameDecimal(stateQuantity, latest.stateQuantity) && sameDecimal(positionQuantity, latest.positionQuantity)
                && sameDecimal(entryPrice, latest.entryPrice) && Objects.equals(pendingAction, latest.pendingAction)
                && Objects.equals(credentialId, latest.credentialId) && Objects.equals(credentialVersion, latest.credentialVersion)
                && Objects.equals(runMode, latest.runMode) && positionFactsGeneration == latest.positionFactsGeneration
                && Objects.equals(leaseEpoch, latest.leaseEpoch);
        }

        private static boolean sameDecimal(BigDecimal left, BigDecimal right) {
            return left == null || right == null ? left == right : left.compareTo(right) == 0;
        }

        boolean matches(ActiveRuntime runtime) {
            return sameObservation(capture(runtime));
        }

        // The current evaluation may itself have advanced the durable optimistic-lock version.
        boolean sameCycle(ActiveRuntime runtime) {
            return position == runtime.position && state == runtime.state && runtime.state != null && runtime.position != null
                && Objects.equals(cycleKey, runtime.state.getPositionCycleKey())
                && Objects.equals(statePositionId, runtime.state.getPositionId())
                && Objects.equals(positionId, runtime.position.getId())
                && Objects.equals(credentialId, runtime.credential.getId());
        }
    }

    private record RestProtectionMarket(String runMode, String symbol, boolean mark) { }

    private boolean canEvaluateRestProtection(ActiveRuntime runtime) {
        return runtime != null && !runtime.isClosed() && runtime.position != null && runtime.state != null
            && !StrategyRuntimePositionService.isExternalPosition(runtime, runtime.position)
            && runtime.isPositionFactsReady() && !runtime.isPositionReconciling() && !runtime.isStateRefreshRequired()
            && (!runtime.hasPendingAction() || runtime.plugin instanceof org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy
                && "FIRST_TAKE_PROFIT".equals(runtime.state.getPendingAction()))
            && (!runtime.isExitCoordinating() || runtime.plugin instanceof org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy)
            && runtime.ensureEventLease();
    }

    private boolean canObservePendingFullExit(ActiveRuntime runtime) {
        return runtime.position != null && runtime.state != null
            && runtime.plugin instanceof org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy
            && "FIRST_TAKE_PROFIT".equals(runtime.state.getPendingAction())
            && !runtime.isStateRefreshRequired() && !StrategyRuntimePositionService.isExternalPosition(runtime, runtime.position)
            && runtime.ensureEventLease();
    }

    private boolean usesMarkProtection(ActiveRuntime runtime) {
        return StrategyRuntimeContextService.protectionPolicy(runtime.plugin).usesMarkPriceProtection(contextService.frozenParams(runtime));
    }

    private boolean isMarketPriceStale(ActiveRuntime runtime, Instant localNow, long maxAgeMillis) {
        final boolean markPolicy;
        try {
            markPolicy = usesMarkProtection(runtime);
        } catch (IllegalStateException | IllegalArgumentException invalidPolicy) {
            return true;
        }
        if (markPolicy) {
            var mark = runtime.market.latestMarkEvent();
            // The protection MARK stream is independent of KLINE/TRADE entry readiness.
            return !isPositionMarkObservation(runtime, mark)
                || !org.dromara.quant.market.MarketEventFreshness.isFresh(mark.eventTime(), mark.receivedAt(), localNow,
                    localNow.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode())), maxAgeMillis);
        }
        Instant latestTradeEventAt = runtime.market.latestTradeEventAt();
        if (!runtime.decision.isMarketReadyForDecision() || latestTradeEventAt == null) {
            return true;
        }
        Instant exchangeNow = localNow.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
        return isMarketPriceStale(true, true, latestTradeEventAt, exchangeNow, maxAgeMillis);
    }

    private boolean isPositionMarkObservation(ActiveRuntime runtime, ExchangeGateway.MarketEvent mark) {
        var state = runtime.state;
        var openedAt = state == null ? null : state.getOpenedAt();
        return runtime.position != null && openedAt != null && mark != null && !mark.replay() && !mark.stale()
            && "MARK".equalsIgnoreCase(mark.type()) && mark.price() != null && mark.price().signum() > 0
            && runtime.symbol.getSymbol().equalsIgnoreCase(mark.symbol()) && mark.eventTime() != null
            && !mark.eventTime().isBefore(openedAt.atZone(java.time.ZoneId.of("Asia/Shanghai")).toInstant());
    }

    public static boolean isMarketPriceStale(boolean marketHealthy, boolean marketStreamReady, Instant latestTradeEventAt, Instant exchangeNow,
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
    public static boolean shouldInvalidateSlopeForExpiredEvent(String eventType) {
        return "TRADE".equalsIgnoreCase(eventType) || "KLINE".equalsIgnoreCase(eventType);
    }

    public static String slopeBlockReasonForStreamStatus(String eventType) {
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
    public static boolean shouldRestoreMarketHealth(boolean marketStreamReady, boolean replay, String eventType) {
        return marketStreamReady && !replay && eventType != null
            && ("TRADE".equalsIgnoreCase(eventType) || "KLINE".equalsIgnoreCase(eventType));
    }

    /**
     * MA门禁从阻断恢复后，仅重新评估最近一次因MA被阻断的原始行情事件。
     * 重新进入主行情入口，重新执行新鲜度、租约、持仓和全部开仓门禁。
     */
    public void scheduleEntryMaRecoveryEvaluation(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime) {
        if (runtime == null || !StrategyRuntimeContextService.requiresEntryMarketData(runtime.plugin, runtime.params)
            || runtime.isClosed() || !runtime.decision.entryMaEnabled) {
            return;
        }
        ExchangeGateway.MarketEvent candidate;
        synchronized (runtime) {
            candidate = runtime.decision.latestMaBlockedEntryEvent;
            if (candidate == null || candidate.replay() || !runtime.decision.isMarketReadyForDecision()
                || !("TRADE".equalsIgnoreCase(candidate.type()) || "KLINE".equalsIgnoreCase(candidate.type()))
                || candidate != runtime.decision.latestDecisionMarketEvent
                || runtime.decision.lastEntryMaRecoveryEvaluationEvent == candidate
                || !runtime.decision.entryMaRecoveryEvaluationPending.compareAndSet(false, true)) {
                return;
            }
            runtime.decision.lastEntryMaRecoveryEvaluationEvent = candidate;
        }
        Thread.ofVirtual().name("quant-entry-ma-recovery").start(() -> {
            try {
                synchronized (runtime) {
                    if (!runtime.isClosed() && runtime.position == null && !runtime.hasPendingAction()
                        && runtime.market.crossover() == null && runtime.decision.latestDecisionMarketEvent == candidate
                        && runtime.ensureEventLease()
                        && marketDataReadinessService.marketEventFreshnessFailure(runtime, candidate) == null) {
                        // The original TRADE was already accepted once. Re-evaluate the recovering MA gate,
                        // not the market cursor (which correctly rejects duplicate sequences).
                        runtime.decision.latestMaBlockedEntryEvent = null;
                        long started = System.nanoTime();
                        evaluate(callbacks, runtime, candidate, started, started, started, true);
                        if (runtime.decision.latestMaBlockedEntryEvent == candidate
                            && marketDataReadinessService.marketEventFreshnessFailure(runtime, candidate) == null) {
                            // 若评估期间恰逢1m收盘边界，允许该事件在闭合K线水位补齐后再尝试一次。
                            runtime.decision.lastEntryMaRecoveryEvaluationEvent = null;
                        }
                    }
                }
            } finally {
                runtime.decision.entryMaRecoveryEvaluationPending.set(false);
            }
        });
    }

    /**
     * 处理实时行情事件并驱动策略计算。
     */
    public void onProtectionMarkEvent(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, ExchangeGateway.MarketEvent event) {
        // Never let an independent protection channel alter Kline/TRADE readiness or generate entry.
        if (runtime == null || event == null || event.replay() || event.stale()
            || !"MARK".equalsIgnoreCase(event.type()) || event.price() == null || event.price().signum() <= 0
            || !runtime.symbol.getSymbol().equalsIgnoreCase(event.symbol())
            || !runtime.strategySymbol.getIntervalCode().equalsIgnoreCase(event.interval())) {
            return;
        }
        onMarketEvent(callbacks, runtime, event);
    }

    public void onMarketEvent(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, ExchangeGateway.MarketEvent event) {
        if (runtime == null || event == null) {
            return;
        }
        if (!event.replay() && event.price() != null && log.isDebugEnabled()) {
            log.debug("策略收到实时行情 instanceId={} symbol={} price={} eventType={}", runtime.instance.getId(),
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
                if (runtime.isClosed()) {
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
                    runtime.decision.marketStreamStatus = event.type();
                }
                if (!runtime.ensureEventLease()) {
                    // 租约失效继续阻断策略事件，只发布状态，不更新交易决策输入。
                    runtimeTelemetryService.publishSlopeUnavailable(runtime, "RUNTIME_LEASE_NOT_READY", event.eventTime(), event.receivedAt());
                    return;
                }
                if ("CONNECTING".equals(event.type())) {
                    // 包括K线换周期后的REST校验；WS仍可能保持连接，不能报告为断线。
                    // 必须保留交易门控，直到MarketStreamHub重新确认行情就绪。
                    runtime.decision.marketHealthy = false;
                    runtime.market.clearLivePrices();
                    runtime.decision.latestDecisionMarketEvent = null;
                    runtime.decision.latestDecisionPriceEvent = null;
                    runtime.decision.latestDecisionPriceKlineOpen = null;
                    runtime.decision.latestMaBlockedEntryEvent = null;
                    runtimeTelemetryService.publishSlopeUnavailable(runtime, slopeBlockReasonForStreamStatus(event.type()), event.eventTime(), event.receivedAt());
                    return;
                }
                if ("DISCONNECTED".equals(event.type()) || "ERROR".equals(event.type())) {
                    log.warn("策略行情流断开 instanceId={} symbol={} status={}", runtime.instance.getId(), runtime.symbol.getSymbol(), event.type());
                    runtime.decision.marketHealthy = false;
                    runtime.market.clearLivePrices();
                    runtime.decision.latestDecisionMarketEvent = null;
                    runtime.decision.latestDecisionPriceEvent = null;
                    runtime.decision.latestDecisionPriceKlineOpen = null;
                    runtime.decision.latestMaBlockedEntryEvent = null;
                    runtimeTelemetryService.publishSlopeUnavailable(runtime, slopeBlockReasonForStreamStatus(event.type()), event.eventTime(), event.receivedAt());
                    return;
                }
                if ("CONNECTED".equals(event.type())) {
                    runtime.decision.marketHealthy = true;
                    // CONNECTED 只证明流已恢复；仍需等待首条通过新鲜度门禁的实时 TRADE/KLINE。
                    runtimeTelemetryService.publishSlopeUnavailable(runtime, slopeBlockReasonForStreamStatus(event.type()), event.eventTime(), event.receivedAt());
                    return;
                }
                // CONNECTED may have reached this runtime while its strategy lease was temporarily
                // fenced. Once the hub reports ready, the next fresh live data event is also a safe
                // recovery signal; otherwise this runtime could remain marketHealthy=false forever.
                if (shouldRestoreMarketHealth(runtime.decision.marketStreamReady, event.replay(), event.type())) {
                    if (!runtime.decision.marketHealthy) {
                        log.info("策略行情健康门控随实时行情恢复 instanceId={} mode={} symbol={} eventType={}",
                            runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), event.type());
                    }
                    runtime.decision.marketHealthy = true;
                }
                if (event.kline() != null) {
                    runtime.updateKline(event.kline(), event.eventTime());
                    // 下一周期成交可能先到并暂时关闭行情门禁。保留已通过新鲜度校验的收盘事实，派单仍需通过门禁。
                    if (event.kline().closed()) {
                        recordRecoveredCrossoverExit(runtime);
                    }
                }
                if (!event.replay() && "MARK".equalsIgnoreCase(event.type()) && event.price() != null && event.price().signum() > 0) {
                    if (!runtime.market.recordMarkEvent(event)) {
                        return;
                    }
                    if (runtime.decision.isMarketReadyForDecision() && runtimeTelemetryService.supports(runtime.plugin)) {
                        // MARK 仅刷新面板展示快照；决策斜率仍保留最近一次 TRADE/KLINE 输入。
                        SlopeContextSnapshot displaySnapshot = new SlopeContextSnapshot(
                            contextService.buildContext(runtime, event.price(), event), event.receivedAt(), "MARK", "MARK");
                        synchronized (runtime.telemetry.lock()) {
                            runtimeTelemetryService.publishSlopeTelemetry(runtime, runtime.telemetry.latestContext(), runtime.entryMa.snapshot(), displaySnapshot);
                        }
                    }
                    if (runtime.position != null && (!runtime.isExitCoordinating() || contextService.usesMarkPricePeak(runtime))
                        && contextService.isPositionPriceAfterEntry(runtime, event.eventTime())) {
                        if (positionPerformanceService.updateMaximumReturnRate(runtime, event.price())) {
                            runtime.decision.nextProtectionSyncAt = 0L;
                        }
                        if (runtime.isStateRefreshRequired()) {
                            callbacks.reconcile(runtime);
                            return;
                        }
                    }
                }
                if (event.replay()) {
                    // 成交补偿仅恢复开仓后的峰值，不产生回溯下单。
                    if (!runtime.isExitCoordinating() && "TRADE".equalsIgnoreCase(event.type()) && event.price() != null
                        && runtime.position != null && runtime.state != null && runtime.state.getOpenedAt() != null
                        && contextService.isPositionPriceAfterEntry(runtime, event.eventTime())) {
                        positionService.updateRuntimeExtrema(callbacks, runtime, event.price());
                    }
                    runtimeTelemetryService.publishSlopeUnavailable(runtime, "REPLAY_EVENT", event.eventTime(), event.receivedAt());
                    return;
                }
                boolean decisionQuote = "TRADE".equalsIgnoreCase(event.type()) || "KLINE".equalsIgnoreCase(event.type());
                // Late closing candles may repair MA history above, but never become a new entry price.
                if (decisionQuote && (event.eventTime() == null
                    || runtime.position != null && !contextService.isPositionPriceAfterEntry(runtime, event.eventTime())
                    || runtime.decision.latestDecisionMarketEvent != null
                        && event.eventTime().isBefore(runtime.decision.latestDecisionMarketEvent.eventTime())
                    || event.kline() != null && !event.kline().openTime().equals(runtime.market.currentKlineOpen()))) {
                    return;
                }
                boolean tradeExtremaAlreadyProcessed = false;
                if (event.price() != null && "TRADE".equals(event.type())) {
                    if (runtime.market.currentKlineOpen() != null && !runtime.market.inCurrentCandle(event.eventTime())
                        || !runtime.market.recordTrade(event.price(), event.eventTime(), event.sequenceId())) {
                        return;
                    }
                    if (runtime.position != null && !runtime.isExitCoordinating()
                        && contextService.isPositionPriceAfterEntry(runtime, event.eventTime())) {
                        int previousHighestStep = runtime.state == null || runtime.state.getHighestStep() == null ? 0 : runtime.state.getHighestStep();
                        if (!positionService.updateRuntimeExtrema(callbacks, runtime, event.price())) {
                            return;
                        }
                        tradeExtremaAlreadyProcessed = true;
                        int currentHighestStep = runtime.state == null || runtime.state.getHighestStep() == null ? 0 : runtime.state.getHighestStep();
                        if (StrategyRuntimeContextService.protectionPolicy(runtime.plugin).supportsStepProtection(contextService.frozenParams(runtime)) && currentHighestStep > previousHighestStep) {
                            protectionService.syncPluginProtections(callbacks, runtime, contextService.buildContext(runtime, event.price(), event));
                        }
                    }
                    if (runtime.isExitCoordinating() && contextService.isPositionPriceAfterEntry(runtime, event.eventTime())) {
                        runtime.recordExitWindowPrice(event.price());
                    }
                }
                if (event.price() != null || event.kline() != null) {
                    if (runtime.position != null && !runtime.isExitCoordinating() && "PAPER".equalsIgnoreCase(runtime.credential.getRunMode())
                        && event.price() != null && (!contextService.usesMarkPricePeak(runtime) || "MARK".equals(event.type()))) {
                        paperTradingService.updateMarkPrice(runtime.position, event.price());
                    }
                    if ("TRADE".equalsIgnoreCase(event.type()) || "KLINE".equalsIgnoreCase(event.type())) {
                        runtime.decision.latestDecisionMarketEvent = event;
                        if (event.price() != null && event.price().signum() > 0) {
                            runtime.decision.latestDecisionPriceEvent = event;
                            runtime.decision.latestDecisionPriceKlineOpen = runtime.market.currentKlineOpen();
                        }
                        runtime.decision.latestMaBlockedEntryEvent = null;
                    }
                    evaluate(callbacks, runtime, event, callbackStartedNanos, runtimeLockRequestedNanos, runtimeLockAcquiredNanos,
                        tradeExtremaAlreadyProcessed);
                }
            }
        } finally {
            long callbackElapsedMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - callbackStartedNanos);
            if (runtimeLockAcquiredNanos >= 0 && callbackElapsedMillis >= 1_000L) {
                long now = System.currentTimeMillis();
                if (now >= runtime.decision.nextSlowMarketCallbackLogAt) {
                    runtime.decision.nextSlowMarketCallbackLogAt = now + 10_000L;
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
    public void recordRecoveredCrossoverExit(ActiveRuntime runtime) {
        if (runtime.market.crossover() == null || runtime.state == null || runtime.position == null
            || runtime.state.getOpenedAt() == null || "OPEN".equals(runtime.state.getPendingAction())
            || StrategyRuntimePositionService.isExternalPosition(runtime, runtime.position)) {
            return;
        }
        var exit = runtime.market.crossoverExitAfter(runtime.state.getDirection(),
            runtime.state.getOpenedAt().atZone(java.time.ZoneId.of("Asia/Shanghai")).toInstant());
        if (exit != null) {
            protectionService.recordFullExit(runtime, exit.signal(), exit.closeTime());
        }
    }

    private static String marketDecisionBlockReason(ActiveRuntime runtime, ExchangeGateway.MarketEvent event) {
        if (event.replay()) {
            return "REPLAY_EVENT";
        }
        if (!runtime.decision.marketStreamReady) {
            return switch (runtime.decision.marketStreamStatus == null ? "" : runtime.decision.marketStreamStatus) {
                case "DISCONNECTED" -> "STREAM_DISCONNECTED";
                case "ERROR" -> "STREAM_TERMINAL_ERROR";
                case "CONNECTING" -> "STREAM_CONNECTING_OR_RECOVERING";
                default -> "STREAM_READINESS_NOT_CONFIRMED";
            };
        }
        if (!runtime.decision.marketHealthy) {
            return "RUNTIME_HEALTH_NOT_RESTORED";
        }
        return "MARKET_UNREADY";
    }

    /** 当前状态是否仍有恢复来源；保护单独立恢复不等同于普通订单/持仓归属恢复。 */
    public static String entryRecoveryBlockCode(QuantStrategyPositionState state) {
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

    public static boolean shouldRequestEntryRecoveryVerification(QuantStrategyPositionState state, boolean positionReconciling) {
        return !positionReconciling && entryRecoveryBlockCode(state) != null;
    }

    /**
     * 基于最新行情、持仓和策略状态执行一次决策。
     */
    /** A fresh exchange MARK can protect an owned position even while the entry Kline stream is recovering. */
    private void evaluateMarkProtectionWhileEntryBlocked(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime,
                                                          ExchangeGateway.MarketEvent event) {
        if (event.price() == null || event.price().signum() <= 0
            || marketDataReadinessService.marketEventFreshnessFailure(runtime, event) != null
            || !(canEvaluateRestProtection(runtime) || canObservePendingFullExit(runtime))
            || StrategyRuntimePositionService.isExternalPosition(runtime, runtime.position)
            || !usesMarkProtection(runtime)
            || !contextService.isPositionPriceAfterEntry(runtime, event.eventTime())) {
            return;
        }
        int previousStep = runtime.state.getHighestStep() == null ? 0 : runtime.state.getHighestStep();
        if (contextService.usesMarkPricePeak(runtime) && !runtime.isExitCoordinating()
            && !positionService.updateRuntimeExtrema(callbacks, runtime, event.price())) {
            return;
        }
        if (runtime.isStateRefreshRequired()) return;
        StrategyContext context = contextService.buildContext(runtime, event.price(), event, event.price());
        if (runtime.hasPendingAction() || runtime.isExitCoordinating()) {
            if (runtime.plugin instanceof org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy
                && (!runtime.hasPendingAction() || "FIRST_TAKE_PROFIT".equals(runtime.state.getPendingAction()))) {
                var exits = protectionService.protectionExits(runtime, context);
                if (!exits.isEmpty() && !exits.getFirst().markFirstTakeProfitTriggered()) {
                    protectionService.recordFullExit(runtime, exits.getFirst(), event.eventTime());
                }
            }
            if (runtime.hasPendingAction() && !runtime.isPositionReconciling()) callbacks.reconcile(runtime);
            return;
        }
        executionServiceCoordinator.evaluateExit(callbacks, runtime, context);
        if (runtime.position != null && !runtime.hasPendingAction() && !runtime.isExitCoordinating()
            && (System.currentTimeMillis() >= runtime.decision.nextProtectionSyncAt
                || runtime.state.getHighestStep() != null && runtime.state.getHighestStep() > previousStep)) {
            runtime.decision.nextProtectionSyncAt = System.currentTimeMillis() + 2000;
            protectionService.syncPluginProtections(callbacks, runtime, context);
        }
    }

    private void evaluate(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, ExchangeGateway.MarketEvent event,
                          long callbackStartedNanos, long runtimeLockRequestedNanos, long runtimeLockAcquiredNanos) {
        evaluate(callbacks, runtime, event, callbackStartedNanos, runtimeLockRequestedNanos, runtimeLockAcquiredNanos, false);
    }

    private void evaluate(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, ExchangeGateway.MarketEvent event,
                          long callbackStartedNanos, long runtimeLockRequestedNanos, long runtimeLockAcquiredNanos,
                          boolean tradeExtremaAlreadyProcessed) {
        long nowMillis = System.currentTimeMillis();
        long maxEventAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
        if (!event.replay()) {
            if (runtime.decision.isMarketReadyForDecision()) {
                runtime.decision.marketUnreadySinceAt = 0;
            } else if (runtime.decision.marketUnreadySinceAt == 0) {
                runtime.decision.marketUnreadySinceAt = nowMillis;
            }
        }
        if (!runtime.decision.isMarketReadyForDecision() || event.replay()) {
            if (!event.replay() && "MARK".equalsIgnoreCase(event.type())) {
                evaluateMarkProtectionWhileEntryBlocked(callbacks, runtime, event);
            }
            String marketBlockReason = marketDecisionBlockReason(runtime, event);
            // 只发布阻断原因，不携带价格/角度，避免把未通过行情门禁的数据展示成决策输入。
            if (!event.replay()) {
                runtimeTelemetryService.publishSlopeUnavailable(runtime, marketBlockReason, event.eventTime(), event.receivedAt());
                logUnavailableEntry(runtime, event, marketBlockReason,
                    "行情尚未就绪，暂停策略决策；阻断原因=" + marketBlockReason
                        + "；streamStatus=" + runtime.decision.marketStreamStatus
                        + "；marketHealthy=" + runtime.decision.marketHealthy
                        + "；marketStreamReady=" + runtime.decision.marketStreamReady);
            }
            // 所有交易环境共用该门控；斜率遥测可更新不代表行情已满足交易决策条件。
            long unreadyGraceMillis = Math.max(1, properties.getMarket().getIdleTimeoutSeconds()) * 1_000L;
            if (!event.replay() && ("TRADE".equals(event.type()) || "KLINE".equals(event.type())) && runtime.decision.marketUnreadySinceAt > 0 &&
                nowMillis - runtime.decision.marketUnreadySinceAt >= unreadyGraceMillis && nowMillis >= runtime.decision.nextMarketUnreadyLogAt) {
                runtime.decision.nextMarketUnreadyLogAt = nowMillis + 60_000L;
                Instant lastTradeAt = runtime.market.latestTradeEventAt();
                long lastTradeAgeMillis = lastTradeAt == null ? -1L
                    : java.time.Duration.between(lastTradeAt,
                        Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()))).toMillis();
                log.warn("策略行情门控持续未就绪 instanceId={} mode={} symbol={} eventType={} blockReason={} streamStatus={} marketHealthy={} marketStreamReady={} unreadyDurationMillis={} lastTradeEventAt={} lastTradeAgeMillis={} maxEventAgeMillis={} eventTime={}",
                    runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), event.type(), marketBlockReason,
                    runtime.decision.marketStreamStatus, runtime.decision.marketHealthy, runtime.decision.marketStreamReady,
                    nowMillis - runtime.decision.marketUnreadySinceAt, lastTradeAt, lastTradeAgeMillis, maxEventAgeMillis, event.eventTime());
            }
            // 限频输出行情未就绪的调试信息，避免高频行情事件刷屏。
            if (log.isDebugEnabled() && System.currentTimeMillis() >= runtime.decision.nextLatencyLogAt) {
                runtime.decision.nextLatencyLogAt = System.currentTimeMillis() + 5_000L;
                log.debug("evaluate 早退[MARKET_UNREADY] instanceId={} symbol={} marketHealthy={} marketStreamReady={} replay={} eventType={}", runtime.instance.getId(),
                 runtime.symbol.getSymbol(), runtime.decision.marketHealthy, runtime.decision.marketStreamReady, event.replay(), event.type());
            }
            return;
        }
        long exchangeOffsetMillis = gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode());
        Instant decisionAt = Instant.now();
        Instant exchangeNow = decisionAt.plusMillis(exchangeOffsetMillis);
        if (log.isDebugEnabled() && System.currentTimeMillis() >= runtime.decision.nextLatencyLogAt) {
            runtime.decision.nextLatencyLogAt = System.currentTimeMillis() + 5_000L;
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
        // 标记价只驱动实时保护，不参与均线交叉和收盘信号。
        if ("MARK".equalsIgnoreCase(event.type()) && runtime.market.crossover() == null) {
            if ((canEvaluateRestProtection(runtime) || canObservePendingFullExit(runtime)) && usesMarkProtection(runtime)
                && contextService.isPositionPriceAfterEntry(runtime, event.eventTime())
                && event.price() != null && event.price().signum() > 0) {
                int previousStep = runtime.state.getHighestStep() == null ? 0 : runtime.state.getHighestStep();
                boolean markPeak = contextService.usesMarkPricePeak(runtime);
                if (markPeak && !runtime.isExitCoordinating() && !positionService.updateRuntimeExtrema(callbacks, runtime, event.price())) {
                    return;
                }
                StrategyContext markContext = contextService.buildContext(runtime, event.price(), event, event.price());
                executionServiceCoordinator.evaluateExit(callbacks, runtime, markContext);
                if (markPeak && !runtime.hasPendingAction() && !runtime.isExitCoordinating()
                    && (runtime.decision.nextProtectionSyncAt == 0L
                        || runtime.state.getHighestStep() != null && runtime.state.getHighestStep() > previousStep)) {
                    runtime.decision.nextProtectionSyncAt = System.currentTimeMillis() + 2000;
                    protectionService.syncPluginProtections(callbacks, runtime, markContext);
                }
            }
            return;
        }
        boolean markProtection = runtime.position != null && runtime.market.crossover() != null && "MARK".equals(event.type());
        if (!markProtection && !"TRADE".equalsIgnoreCase(event.type()) && !"KLINE".equalsIgnoreCase(event.type())) {
            return;
        }
        LevelPrice levelPrice = runtime.position == null && runtime.market.crossover() == null
            && runtimeTelemetryService.supports(runtime.plugin) && "KLINE".equalsIgnoreCase(event.type()) && event.price() == null
            ? currentLevelPrice(runtime) : null;
        boolean structuralLevelEvent = runtime.position == null && runtime.market.crossover() == null
            && runtimeTelemetryService.supports(runtime.plugin) && "KLINE".equalsIgnoreCase(event.type()) && event.price() == null;
        BigDecimal price = structuralLevelEvent ? levelPrice == null ? null : levelPrice.price()
            : !markProtection && event.price() != null ? event.price() : runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis());
        if (price == null || price.signum() <= 0) {
            runtimeTelemetryService.publishSlopeUnavailable(runtime, "CURRENT_PRICE_MISSING", event.eventTime(), event.receivedAt());
            return;
        }
        if (runtime.position != null && !runtime.isExitCoordinating() && !tradeExtremaAlreadyProcessed
            && contextService.isPositionPriceAfterEntry(runtime, event.eventTime())) {
            Integer previousStep = runtime.state == null ? null : runtime.state.getHighestStep();
            BigDecimal extremaPrice = markProtection ? event.price() : price;
            if (!positionService.updateRuntimeExtrema(callbacks, runtime, extremaPrice)) {
                return;
            }
            if (markProtection && runtime.state != null && runtime.state.getHighestStep() != null
                && runtime.state.getHighestStep() > (previousStep == null ? 0 : previousStep)) {
                // 新阶梯不等待下一轮定时同步，本轮退出判断仍优先。
                runtime.decision.nextProtectionSyncAt = 0L;
            }
        }
        if (runtime.isStateRefreshRequired()) {
            runtimeTelemetryService.publishSlopeUnavailable(runtime, "STRATEGY_STATE_REFRESH_REQUIRED", event.eventTime(), event.receivedAt());
            return;
        }
        EntrySignal crossing = null;
        org.dromara.quant.strategy.spi.RealtimeCrossoverPolicy.RejectedCross rejectedCross = null;
        var window = runtime.market.crossover();
        // 即使当前持仓或订单在途，也推进交叉基准，禁止恢复后补执行。
        if (window != null && "TRADE".equals(event.type())) {
            if (runtime.market.inCurrentCandle(event.eventTime())) {
                crossing = window.trade(runtime.market.currentKlineOpen(), price, event.sequenceId()).orElse(null);
                if (runtime.position == null && !runtime.hasPendingAction() && decisionLogs != null) {
                    rejectedCross = window.rejectedCross().orElse(null);
                }
            } else {
                // 换根时迟到的上一周期成交不能作为新周期交叉基准。
                window.resetTrade();
            }
        }
        StrategyContext context = contextService.buildContext(runtime, price, levelPrice == null ? event : levelPrice.event());
        if (rejectedCross != null) {
            logRejectedCross(runtime, context, rejectedCross);
        }
        EntryMaSnapshot decisionMaSnapshot = runtime.entryMa.snapshot();
        StrategySlopeEvaluation decisionSlope = runtimeTelemetryService.supports(runtime.plugin)
            ? runtimeTelemetryService.evaluate(runtime.plugin, context, runtime.params) : null;
        if (decisionSlope != null && log.isDebugEnabled()) {
            log.debug("****** ++++策略实时斜率 instanceId={} symbol={} price={} slopePercent={} degrees={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), price,
                decisionSlope.slopePercent(), decisionSlope.degrees());
        }
        if (decisionLogs != null && runtimeTelemetryService.supports(runtime.plugin)) {
            if (decisionSlope == null || !decisionSlope.entryApproved()) {
                runtime.decision.resetDecisionLogCursor();
            }
        }
        if (log.isDebugEnabled() && System.currentTimeMillis() >= runtime.decision.nextLatencyLogAt) {
            log.debug("evaluate 到达遥测 instanceId={} symbol={} eventType={} price={} prevKlineOpen={} klineOpen={} klineClosed={}", runtime.instance.getId(),
            runtime.symbol.getSymbol(), event.type(), price, context.previousKlineOpenPrice(), context.klineOpenTime(), context.klineClosed());
        }
        var decisionPriceEvent = levelPrice == null ? event : levelPrice.event();
        runtimeTelemetryService.publishSlopeTelemetry(runtime, context, decisionPriceEvent.receivedAt(), decisionPriceEvent.type(),
            decisionMaSnapshot, decisionSlope);
        fenceSnapshotClosedCandle(callbacks, runtime, context);
        protectionStatusService.clearProtectionDegradedAfterConfirmedFlat(runtime);
        // 待确认交易或退出协调会暂停本轮开仓、退出和保护同步；实时斜率仍随有效行情更新。
        if (runtime.hasPendingAction() || runtime.isExitCoordinating()) {
            // 首止盈等待交易所回报时，回撤可能仅持续一笔标记价。先记录全平，不并发派单。
            if (runtime.position != null && runtime.plugin instanceof org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy
                && (!runtime.hasPendingAction() || "FIRST_TAKE_PROFIT".equals(runtime.state.getPendingAction()))) {
                var exits = protectionService.protectionExits(runtime, context);
                if (!exits.isEmpty() && !exits.getFirst().markFirstTakeProfitTriggered()) {
                    protectionService.recordFullExit(runtime, exits.getFirst(), event.eventTime());
                }
            }
            if (runtime.hasPendingAction() && !runtime.isPositionReconciling()) {
                callbacks.reconcile(runtime);
            }
            logEntryDecision(runtime, context, "PENDING_ACTION", "存在待确认交易或退出协调尚未完成，等待状态恢复", decisionSlope, true);
            long now = System.currentTimeMillis();
            if (now >= runtime.decision.nextPendingActionWarnAt) {
                runtime.decision.nextPendingActionWarnAt = now + 30_000L;
                log.warn("策略决策暂停：存在待确认交易或退出协调尚未完成 instanceId={} credentialId={} symbol={} runMode={} pendingAction={} pendingOrderId={} pendingClientOrderId={} idempotencyKey={} exitCoordinating={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
                    runtime.state == null ? null : runtime.state.getPendingAction(),
                    runtime.state == null ? null : runtime.state.getPendingOrderId(),
                    runtime.state == null ? null : runtime.state.getPendingClientOrderId(),
                    runtime.state == null ? null : runtime.state.getPendingIdempotencyKey(), runtime.isExitCoordinating());
            }
            return;
        }
        if (runtime.position == null) {
            if (window != null && !window.ready()) {
                logEntryDecision(runtime, context, "MA_HISTORY_WARMING", "MA history not yet continuous and ready", decisionSlope, true);
                return;
            }
            if (runtime.isPositionReconciling() && !runtime.isPositionFactsReady()) {
                logEntryDecision(runtime, context, "POSITION_RECONCILING", "正在核实交易所持仓", decisionSlope, true);
                long now = System.currentTimeMillis();
                if (now >= runtime.decision.nextPositionReconcilingLogAt) {
                    runtime.decision.nextPositionReconcilingLogAt = now + 30_000L;
                    log.warn("开仓暂停：正在核实交易所持仓 instanceId={} credentialId={} symbol={} runMode={} reason={} reconcileRequested={} nextRetryAt={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
                        runtime.positionReconciliationBlockReason(), runtime.isReconciliationRequested(), runtime.nextReconcileAt());
                }
                return;
            }
            if (!runtime.isPositionFactsReady()) {
                if (!runtime.isPositionReconciling()) {
                    callbacks.reconcile(runtime);
                }
                logEntryDecision(runtime, context, "POSITION_FACTS_UNVERIFIED", "账户持仓事实核验未完成，已请求重新核实账户持仓", decisionSlope, true);
                long now = System.currentTimeMillis();
                if (now >= runtime.decision.nextPositionReconcilingLogAt) {
                    runtime.decision.nextPositionReconcilingLogAt = now + 30_000L;
                    log.info("开仓暂停：账户持仓事实尚未完成核验 instanceId={} credentialId={} symbol={}", runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                }
                return;
            }
            // Allow bounded scheduler/network jitter while retaining fail-closed behavior for sustained staleness.
            long positionFactsMaxAgeMillis = Math.max(1, properties.getReconcile().getIntervalSeconds()) * 1_000L + 15_000L;
            if (System.currentTimeMillis() - runtime.positionFactsVerifiedAt() > positionFactsMaxAgeMillis) {
                logEntryDecision(runtime, context, "POSITION_FACTS_STALE", "账户持仓事实已过期，等待新快照后再开仓", decisionSlope, true);
                // Staleness must actively trigger reconciliation; otherwise an idle or low-volume
                // symbol can remain blocked indefinitely because no later event requests a refresh.
                // requestReconciliation is bounded by nextReconcileAt and coalesces concurrent requests.
                callbacks.reconcile(runtime);
                long now = System.currentTimeMillis();
                if (now >= runtime.decision.nextPositionReconcilingLogAt) {
                    runtime.decision.nextPositionReconcilingLogAt = now + 30_000L;
                    log.warn("开仓暂停：账户级持仓快照已过期 instanceId={} credentialId={} symbol={} ageMs={} maxAgeMs={}", runtime.instance.getId(), runtime.credential.getId(),
                        runtime.symbol.getSymbol(), now - runtime.positionFactsVerifiedAt(), positionFactsMaxAgeMillis);
                }
                return;
            }
            if (!"RUNNING".equals(runtime.instance.getStatus())) {
                logEntryDecision(runtime, context, "INSTANCE_NOT_RUNNING", "策略实例未处于 RUNNING 状态，是：" + runtime.instance.getStatus(), decisionSlope, true);
                log.warn("开仓暂停：策略实例状态不是 RUNNING instanceId={} symbol={} status={}", runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.instance.getStatus());
                return;
            }
            String recoveryBlockCode = entryRecoveryBlockCode(runtime.state);
            if (recoveryBlockCode != null) {
                String recoveryMessage = "PROTECTION_CLEANUP_RECOVERY_REQUIRED".equals(recoveryBlockCode)
                    ? "持仓已确认关闭，旧周期保护单尚未完成交易所核验和清理"
                    : "遗留订单或持仓状态尚未完成恢复核实";
                logEntryDecision(runtime, context, recoveryBlockCode, recoveryMessage, decisionSlope, true);
                if (shouldRequestEntryRecoveryVerification(runtime.state, runtime.isPositionReconciling())) {
                    callbacks.reconcile(runtime);
                }
                long now = System.currentTimeMillis();
                if (now >= runtime.decision.nextRecoveryRequiredLogAt) {
                    runtime.decision.nextRecoveryRequiredLogAt = now + 30_000L;
                    log.warn("开仓暂停：交易状态恢复门禁仍未解除 instanceId={} credentialId={} symbol={} stateId={} stateVersion={} positionState={} positionId={} positionCycleKey={} positionQty={} pendingAction={} pendingOrderId={} pendingClientOrderId={} idempotencyKey={} recoveryRequired={} unsafeRecovery={} otherRecoveryRequired={} otherUnsafeRecovery={} protectionRecoveryRequired={} protectionUnsafeRecovery={} protectionCleanupPending={} protectionDegraded={} positionFactsReady={} reconcileBlockReason={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.state.getId(), runtime.state.getVersion(),
                        runtime.state.getStatus(), runtime.state.getPositionId(), runtime.state.getPositionCycleKey(), runtime.state.getPositionQty(),
                        runtime.state.getPendingAction(), runtime.state.getPendingOrderId(), runtime.state.getPendingClientOrderId(),
                        runtime.state.getPendingIdempotencyKey(), runtime.state.getRecoveryRequired(), runtime.state.getUnsafeRecovery(),
                        runtime.state.getOtherRecoveryRequired(), runtime.state.getOtherUnsafeRecovery(),
                        runtime.state.getProtectionRecoveryRequired(), runtime.state.getProtectionUnsafeRecovery(),
                        runtime.protection.isCleanupPending(), runtime.protection.isDegraded(), runtime.isPositionFactsReady(),
                        runtime.positionReconciliationBlockReason());
                }
                return;
            }
            if (runtime.state != null && !"CLOSED".equals(runtime.state.getStatus()) && runtime.state.getPositionQty() != null && runtime.state.getPositionQty().signum() > 0) {
                logEntryDecision(runtime, context, "LOCAL_POSITION_PENDING", "本地存在尚未确认关闭的持仓", decisionSlope, true);
                log.warn("计算是否产生开仓信号前判断问题4：{}，交易对：{}", "本地存在尚未确认关闭的持仓", runtime.symbol);
                return;
            }
            if (window == null || crossing != null) {
                evaluateEntry(callbacks, runtime, context, decisionMaSnapshot, decisionSlope, crossing);
            }
        } else {
            logEntryDecision(runtime, context, "POSITION_OPEN", "该策略实例已有持仓，不重复开仓", decisionSlope, true);
            log.debug("持仓处理：跳过开仓并检查退出条件和保护单 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            // 先处理已经越过阈值的本地退出，避免先挂已穿价的条件单。
            executionServiceCoordinator.evaluateExit(callbacks, runtime, context, decisionSlope);
            if (runtime.position != null && !runtime.hasPendingAction() && System.currentTimeMillis() >= runtime.decision.nextProtectionSyncAt) {
                runtime.decision.nextProtectionSyncAt = System.currentTimeMillis() + 2000;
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
        // Fresh market ticks are not new execution facts; honor the bounded recovery retry delay.
        // Private ORDER_TRADE_UPDATE and actual state invalidation retain their immediate wakeups.
        callbacks.reconcile(runtime);
    }

    private void reportExpiredMarketEvent(ActiveRuntime runtime, ExchangeGateway.MarketEvent event, String reason, String stage, long callbackStartedNanos,
                                          long runtimeLockRequestedNanos, long runtimeLockAcquiredNanos) {
        synchronized (runtime) {
            if (runtime.isClosed()) {
                return;
            }
            if (shouldInvalidateSlopeForExpiredEvent(event.type())) {
                runtimeTelemetryService.publishSlopeUnavailable(runtime, reason, event.eventTime(), event.receivedAt());
            }
        }
        long now = System.currentTimeMillis();
        if (now < runtime.decision.nextExpiredMarketLogAt) {
            return;
        }
        runtime.decision.nextExpiredMarketLogAt = now + 10_000L;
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
            if (runtime.isClosed()) {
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
    public void evaluateEntry(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                               StrategySlopeEvaluation decisionSlope) {
        evaluateEntry(callbacks, runtime, context, decisionMaSnapshot, decisionSlope, null);
    }

    private void evaluateEntry(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                               StrategySlopeEvaluation decisionSlope, EntrySignal crossing) {
        Long strategySymbolId = runtime.strategySymbol == null ? null : runtime.strategySymbol.getId();
        if (strategySymbolId != null && !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode())
            && runtime.plugin instanceof org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy) {
            synchronized (runtime) {
                if (runtime.isClosed() || runtime.position != null || runtime.hasPendingAction()
                    || crossing == null && decisionSlope != null && !decisionSlope.entryApproved()
                    || !runtime.tryBeginEntryEvaluation()) return;
                var fence = EntryFence.capture(runtime, crossing);
                try {
                    runtime.publishEntryTask(callbacks.executor().submit(() -> {
                        try {
                            evaluateEntryWithLock(callbacks, runtime, context, decisionMaSnapshot, decisionSlope, crossing, fence);
                        } catch (RuntimeException ex) {
                            log.warn("Asynchronous entry interrupted instanceId={} errorType={}", runtime.instance.getId(), ex.getClass().getSimpleName());
                        } finally {
                            runtime.finishEntryEvaluation();
                            if (!runtime.isClosed() && (runtime.hasPendingAction() || runtime.isReconciliationRequested())) {
                                runtime.clearReconciliationBackoff();
                                callbacks.reconcile(runtime);
                            }
                        }
                    }));
                } catch (java.util.concurrent.RejectedExecutionException ex) {
                    runtime.finishEntryEvaluation();
                }
            }
            return;
        }
        evaluateEntryWithLock(callbacks, runtime, context, decisionMaSnapshot, decisionSlope, crossing, null);
    }

    private record EntryFence(QuantStrategyPositionState state, Integer version, Object credential, Object strategy,
                              Object binding, Object instance, Object parameters, long generation, long leaseEpoch,
                              Object crossoverWindow, Long crossoverRevision, EntrySignal.Direction crossoverDirection) {
        static EntryFence capture(ActiveRuntime runtime, EntrySignal crossing) {
            var lease = runtime.leaseSnapshot();
            return new EntryFence(runtime.state, runtime.state == null ? null : runtime.state.getVersion(),
                runtime.credential, runtime.strategy, runtime.strategySymbol, runtime.instance, runtime.params,
                runtime.positionFactsGeneration(), lease == null ? 0L : lease.epoch(),
                crossing == null ? null : runtime.market.crossover(),
                crossing == null || runtime.market.crossover() == null ? null : runtime.market.crossover().entryRevision(),
                crossing == null ? null : crossing.direction());
        }
        boolean matches(ActiveRuntime runtime, StrategyContext context) {
            var lease = runtime.leaseSnapshot();
            return !runtime.isClosed() && runtime.isRuntimeEnabled() && !runtime.isProtectionOnly() && !runtime.isEntrySetupBlocked()
                && runtime.position == null && !runtime.hasPendingAction() && runtime.isPositionFactsReady()
                && !runtime.isPositionReconciling() && !runtime.isStateRefreshRequired()
                && entryRecoveryBlockCode(runtime.state) == null && !runtime.protection.isSyncing()
                && !runtime.protection.isCleanupPending() && !runtime.protection.isDegraded()
                && runtime.state == state && Objects.equals(version, state == null ? null : state.getVersion())
                && runtime.credential == credential && runtime.strategy == strategy && runtime.strategySymbol == binding
                && runtime.instance == instance && runtime.params == parameters && runtime.positionFactsGeneration() == generation
                && lease != null && lease.isValid() && lease.epoch() == leaseEpoch && runtime.decision.isMarketReadyForDecision()
                && Objects.equals(runtime.market.currentKlineOpen(), context.klineOpenTime())
                && (crossoverRevision == null || runtime.market.crossover() != null
                    && runtime.market.crossover() == crossoverWindow
                    && runtime.market.crossover().entryRevision() == crossoverRevision
                    && runtime.market.crossover().entryStillApproved(crossoverDirection));
        }
    }

    private record LevelCandidate(StrategyContext context, EntryMaSnapshot ma, StrategySlopeEvaluation slope) { }

    private record LevelPrice(ExchangeGateway.MarketEvent event, BigDecimal price) { }

    private boolean validLevelPriceEvent(ActiveRuntime runtime, ExchangeGateway.MarketEvent event) {
        return event != null && !event.replay() && !event.stale() && event.eventTime() != null
            && ("TRADE".equalsIgnoreCase(event.type()) || "KLINE".equalsIgnoreCase(event.type()))
            && runtime.market.inCurrentCandle(event.eventTime())
            && (event.kline() == null || Objects.equals(runtime.market.currentKlineOpen(), event.kline().openTime()))
            && marketDataReadinessService.marketEventFreshnessFailure(runtime, event) == null;
    }

    /** A fresh structural KLINE must not discard a still-valid quote or extend an expired trade's age. */
    private LevelPrice currentLevelPrice(ActiveRuntime runtime) {
        var latest = runtime.decision.latestDecisionMarketEvent;
        if (validLevelPriceEvent(runtime, latest) && latest.price() != null && latest.price().signum() > 0)
            return new LevelPrice(latest, latest.price());
        var priced = runtime.decision.latestDecisionPriceEvent;
        if (Objects.equals(runtime.market.currentKlineOpen(), runtime.decision.latestDecisionPriceKlineOpen)
            && validLevelPriceEvent(runtime, priced) && priced.price() != null && priced.price().signum() > 0)
            return new LevelPrice(priced, priced.price());
        // Binance KLINE frames carry the current candle's close separately from MarketEvent.price.
        // In the absence of a valid trade, a live forming candle close has its own exchange observation time.
        if (validLevelPriceEvent(runtime, latest) && "KLINE".equalsIgnoreCase(latest.type())
            && latest.kline() != null && !latest.kline().closed() && latest.kline().close() != null
            && latest.kline().close().signum() > 0)
            return new LevelPrice(latest, latest.kline().close());
        return null;
    }

    /** Level strategies may refresh a still-live candidate; a crossover is never reconstructed here. */
    private LevelCandidate latestLevelCandidate(ActiveRuntime runtime, StrategyContext original) {
        if (!runtime.decision.isMarketReadyForDecision() || runtime.market.crossover() != null
            || !Objects.equals(runtime.market.currentKlineOpen(), original.klineOpenTime())
            || !runtime.market.inCurrentCandle(Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()))))
            return null;
        var price = currentLevelPrice(runtime);
        if (price == null || price.event().eventTime().isBefore(original.eventTime())) return null;
        var context = contextService.buildContext(runtime, price.price(), price.event());
        var ma = runtime.entryMa.snapshot();
        var slope = runtimeTelemetryService.evaluate(runtime.plugin, context, runtime.params);
        return slope == null ? null : new LevelCandidate(context, ma, slope);
    }

    /** Recheck the live level including plugin and MA requirements, without reconstructing a crossing. */
    private LevelCandidate approvedLevelCandidate(ActiveRuntime runtime, StrategyContext original,
            EntrySignal.Direction direction) {
        LevelCandidate latest = latestLevelCandidate(runtime, original);
        if (latest == null || !latest.slope().entryApproved()
            || (latest.slope().rawDegrees() > 0 ? EntrySignal.Direction.LONG : EntrySignal.Direction.SHORT) != direction) return null;
        var ma = latest.ma();
        if (StrategyRuntimeContextService.requiresEntryMarketData(runtime.plugin, runtime.params)
            && marketDataReadinessService.entryMaMarketBlockReason(runtime, ma) != null) return null;
        var snapshot = new StrategyMarketDataSnapshot(ma.historyReady(), ma.streamReady(), ma.ma5(), ma.ma7(),
            ma.closedKlines(), ma.eventTime(), ma.receivedAt(), ma.lastClosedKlineOpenTime());
        if (evaluateEntry(runtime.plugin, latest.context(), runtime.params, snapshot)
            .filter(entry -> entry.direction() == direction).isEmpty()) return null;
        return latest;
    }

    /** Revalidate the current level and quantity, never resize an already prepared reservation. */
    private StrategyContext validLevelDispatchContext(ActiveRuntime runtime, StrategyContext original,
            EntrySignal.Direction direction, BigDecimal targetNotional, BigDecimal admittedQuantity) {
        LevelCandidate latest = approvedLevelCandidate(runtime, original, direction);
        if (latest == null) {
            logEntryDecision(runtime, original, "LEVEL_SIGNAL_CHANGED", "最新斜率、均线、方向或行情时效已变化");
            return null;
        }
        try {
            BigDecimal proposed = targetNotional.divide(latest.context().currentPrice(), 16, RoundingMode.DOWN);
            if (runtime.protectionRule != null) {
                proposed = org.dromara.quant.exchange.QuantityNormalizer.quantity(proposed, runtime.protectionRule, "MARKET");
            }
            // A changed normalized quantity requires a new (not yet sent) candidate and capacity check.
            if (proposed.compareTo(admittedQuantity) == 0) return latest.context();
            logEntryDecision(runtime, latest.context(), "LEVEL_QUANTITY_CHANGED",
                "最新报价导致归一数量变化，等待实时新信号：原数量=" + admittedQuantity.toPlainString()
                    + "，最新数量=" + proposed.toPlainString() + "，原报价时间=" + original.eventTime());
            return null;
        } catch (IllegalArgumentException ex) {
            logEntryDecision(runtime, latest.context(), "LEVEL_QUANTITY_INVALID", "最新报价计算的数量不符合交易规则");
            return null;
        }
    }

    private void evaluateEntryWithLock(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context,
            EntryMaSnapshot decisionMaSnapshot, StrategySlopeEvaluation decisionSlope, EntrySignal crossing, EntryFence fence) {
        Long strategySymbolId = runtime.strategySymbol == null ? null : runtime.strategySymbol.getId();
        if (fence != null) {
            synchronized (runtime) {
                if (!fence.matches(runtime, context)) return;
            }
        }
        if (strategySymbolId == null) {
            // 未持久化的测试/构造上下文不应发起分布式锁请求；生产实例始终有绑定 ID。
            synchronized (runtime.entryDispatchLock) {
                evaluateEntryLocked(callbacks, runtime, context, decisionMaSnapshot, decisionSlope, crossing, fence);
            }
            return;
        }
        RLock distributedLock = redissonClient.getLock(StrategyRuntimeKeys.strategySymbolLock(strategySymbolId));
        if (fence == null) {
            distributedLock.lock();
        } else if (!distributedLock.tryLock()) {
            return; // An old crossing must not wait behind another admission or a toggle operation.
        }
        try {
            synchronized (runtime.entryDispatchLock) {
                if (fence != null && crossing == null && runtimeTelemetryService.supports(runtime.plugin)) {
                    synchronized (runtime) {
                        LevelCandidate latest = latestLevelCandidate(runtime, context);
                        if (latest == null) return;
                        context = latest.context();
                        decisionMaSnapshot = latest.ma();
                        decisionSlope = latest.slope();
                    }
                }
                evaluateEntryLocked(callbacks, runtime, context, decisionMaSnapshot, decisionSlope, crossing, fence);
            }
        } finally {
            if (distributedLock.isHeldByCurrentThread()) distributedLock.unlock();
        }
    }

    /** 开仓决策与实际派单共用同一临界区，避免暂停请求与开仓请求交错。 */
    private void evaluateEntryLocked(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategySlopeEvaluation decisionSlope, EntrySignal crossing, EntryFence fence) {
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.isRuntimeEnabled() || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.isProtectionOnly() || runtime.isEntrySetupBlocked()) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        String recoveryBlockCode = entryRecoveryBlockCode(runtime.state);
        if (runtime.hasPendingAction() || recoveryBlockCode != null) {
            if (!runtime.isPositionReconciling()) {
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
        if (runtime.protection.isSyncing() || runtime.protection.isCleanupPending()) {
            if (runtime.protection.isCleanupPending() && !runtime.isPositionReconciling()) {
                callbacks.reconcile(runtime);
            }
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protection.isDegraded()) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        long strategyEvaluationStartedAt = System.nanoTime();
        Optional<EntrySignal> signal;
        if (StrategyRuntimeContextService.requiresEntryMarketData(runtime.plugin, runtime.params)
            && decisionSlope != null && decisionSlope.entryApproved()) {
            String entryMaBlockReason = marketDataReadinessService.entryMaMarketBlockReason(runtime, decisionMaSnapshot);
            if (entryMaBlockReason != null) {
                runtime.decision.latestMaBlockedEntryEvent = runtime.decision.latestDecisionMarketEvent;
                logEntryDecision(runtime, context, "ENTRY_MA_" + entryMaBlockReason,
                    contextService.entryMaMarketDiagnostic(runtime, decisionMaSnapshot, entryMaBlockReason));
                return;
            }
        }
        StrategyMarketDataSnapshot marketData = new StrategyMarketDataSnapshot(
            decisionMaSnapshot.historyReady(), decisionMaSnapshot.streamReady(), decisionMaSnapshot.ma5(),
            decisionMaSnapshot.ma7(), decisionMaSnapshot.closedKlines(), decisionMaSnapshot.eventTime(),
            decisionMaSnapshot.receivedAt(), decisionMaSnapshot.lastClosedKlineOpenTime());
        signal = crossing == null ? evaluateEntry(runtime.plugin, context, runtime.params, marketData) : Optional.of(crossing);
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.decision.nextEntryProtectionMetricLogAt) {
            runtime.decision.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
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
                if (crossing != null) {
                    var credential = ExchangeCredentialFactory.from(runtime.credential);
                    String symbol = runtime.symbol.getSymbol();
                    var orders = gateway.queryOrders(credential, symbol);
                    if (orders == null || !orders.isEmpty()) {
                        logEntryDecision(runtime, context, "OPEN_ORDERS_PENDING", "存在活动委托或未能核实，放弃本次交叉");
                        return;
                    }
                    var conditional = gateway.queryProtectionOrders(credential, symbol);
                    if (conditional == null || !conditional.isEmpty()) {
                        logEntryDecision(runtime, context, "CONDITIONAL_ORDERS_PENDING", "存在活动条件单或未能核实，放弃本次交叉");
                        return;
                    }
                }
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

        // Refresh a same-candle candidate once after preparation, before computing or freezing quantity.
        boolean refreshLevel = fence != null && crossing == null && runtimeTelemetryService.supports(runtime.plugin);
        StrategyContext sizingContext = context;
        if (refreshLevel) {
            synchronized (runtime) {
                if (!fence.matches(runtime, context)) return;
                if (!org.dromara.quant.market.MarketEventFreshness.isExchangeTimeFresh(context.eventTime(),
                    Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode())),
                    properties.getMarket().getMaxEventAgeMillis())) {
                    logEntryDecision(runtime, context, "STALE_AFTER_ADMISSION", "资金准备期间原始信号已过期，等待实时新信号");
                    return;
                }
                LevelCandidate latest = approvedLevelCandidate(runtime, context, signal.get().direction());
                if (latest == null) {
                    logEntryDecision(runtime, context, "LEVEL_SIGNAL_CHANGED", "资金准备后最新斜率、均线或方向已变化");
                    return;
                }
                sizingContext = latest.context();
            }
        }
        var quantityContext = sizingContext;
        BigDecimal targetMargin = availableBalance.multiply(openRatio);
        BigDecimal targetNotional = targetMargin.multiply(BigDecimal.valueOf(leverage));
        BigDecimal quantity = targetNotional.divide(quantityContext.currentPrice(), 16, RoundingMode.DOWN);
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
                if (firstCloseQuantity != null && !(runtime.plugin instanceof org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy)) {
                    org.dromara.quant.exchange.QuantityNormalizer.quantity(firstCloseQuantity, runtime.protectionRule, "MARKET");
                }
                // 允许小仓位省略无法交易的半仓单，实际目标由成交后的数量归一化确定。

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
        BigDecimal margin = quantity.multiply(quantityContext.currentPrice()).divide(BigDecimal.valueOf(leverage), 16, RoundingMode.HALF_UP);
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
        retryQuantity, quantityContext.currentPrice(), leverage, StrategyRuntimeCalculations.effectiveMarginMode(runtime), runtime.credential.getRunMode(), balanceSnapshot))) {
                return;
            }
        } catch (RuntimeException ex) {
            logEntryDecision(runtime, context, "RETRY_STATE_UNAVAILABLE", org.dromara.quant.decision.TradeDecisionLogSupport.safeReason(ex));
            return;
        }

        // 资金与风控准入后再次验证原始行情时间，禁止按过期点位追单。
        Runnable deferredOpen = null;
        synchronized (runtime) {
            if (fence != null && !fence.matches(runtime, context)) return;
            long exchangeOffsetMillis = gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode());
            Instant exchangeNow = Instant.now().plusMillis(exchangeOffsetMillis);
            if (!runtime.decision.isMarketReadyForDecision() || !org.dromara.quant.market.MarketEventFreshness.isExchangeTimeFresh(context.eventTime(), exchangeNow,
                properties.getMarket().getMaxEventAgeMillis())) {
                logEntryDecision(runtime, context, "STALE_AFTER_ADMISSION", "资金准入后行情不可用或事件已过期");
                log.warn("策略开仓跳过：资金准入后行情不可用或事件已过期 instanceId={} symbol={} marketHealthy={} marketStreamReady={} eventTime={} maxEventAgeMillis={}", runtime.instance.getId(),
                 runtime.symbol.getSymbol(), runtime.decision.marketHealthy, runtime.decision.marketStreamReady, context.eventTime(), Math.max(1, properties.getMarket().getMaxEventAgeMillis()));
                return;
            }
            // 准备期间的私有事件或租约转移会使清理证明失效，不能沿用旧证明开仓。
            if (!protectionService.entryProtectionReadyForEvent(callbacks, runtime, context)) {
                String blockReason = protectionService.entryProtectionBlockReason(runtime, context);
                logEntryDecision(runtime, context, "ENTRY_PROTECTION_" + blockReason, "开仓前保护清理门禁未放行：" + blockReason);
                log.info("策略开仓被保护清理门禁拦截 instanceId={} symbol={} reason={} cleanupReady={} cleanupRunning={} cleanupGeneration={} proofGeneration={} cleanupConfirmedAt={} eventTime={} positionFactsReady={} hasPendingAction={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), blockReason, runtime.protection.cleanupReady(), runtime.protection.cleanupRunning(),
                    runtime.protection.cleanupGeneration(), runtime.protection.cleanupProofGeneration(), runtime.protection.cleanupConfirmedAt(),
                    context.eventTime(), runtime.isPositionFactsReady(), runtime.hasPendingAction());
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
                    runtime.setRuntimeEnabled(false);
                    runtime.strategySymbol.setRuntimeEnabled(false);
                    logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "数据库中的交易对运行开关已关闭或绑定已不存在");
                    return;
                }
                runtime.setRuntimeEnabled(true);
                runtime.strategySymbol.setRuntimeEnabled(latestBinding.getRuntimeEnabled());
            }

            // 查单和读取绑定可能跨过收盘边界，不能把上一根的信号派到下一根。
            if (crossing != null && (!runtime.decision.marketStreamReady || !runtime.decision.marketHealthy
                || !runtime.market.inCurrentCandle(Instant.now().plusMillis(exchangeOffsetMillis)))) {
                logEntryDecision(runtime, context, "CROSS_EXPIRED", "交叉所属周期已结束或行情未就绪");
                return;
            }
            // 仅在开仓前置条件满足后占用本根 K 线；余额或持仓条件暂不满足时允许后续行情重新评估。
            if (fence != null && !fence.matches(runtime, context)) return;
            StrategyContext claimContext = context;
            if (refreshLevel) {
                claimContext = validLevelDispatchContext(runtime, quantityContext, signal.get().direction(), targetNotional, quantity);
                if (claimContext == null) return;
            }
            if (!entryGuardService.tryClaim(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.klineOpenTime())) {
                logEntryDecision(runtime, context, "KLINE_ALREADY_CLAIMED", "本根 K 线已占用开仓保护记录");
                log.debug("策略开仓跳过：本根K线已占用开仓保护记录 instanceId={} symbol={} klineOpenTime={}", runtime.instance.getId(), runtime.symbol.getSymbol(), context.klineOpenTime());
                return;
            }

            if (fence == null) {
                executionServiceCoordinator.dispatchOpen(callbacks, runtime, context, decisionSlope,
                    signal.get(), quantity, margin, leverage, openRatio, paper);
            } else {
                if (refreshLevel) {
                    var admittedContext = claimContext;
                    var admittedQuantity = quantity;
                    var admittedDirection = signal.get().direction();
                    var admittedMargin = admittedQuantity.multiply(admittedContext.currentPrice())
                        .divide(BigDecimal.valueOf(leverage), 16, RoundingMode.HALF_UP);
                    deferredOpen = executionServiceCoordinator.prepareDeferredSingleOpen(callbacks, runtime, admittedContext,
                        signal.get(), admittedQuantity, admittedMargin, leverage,
                        () -> validLevelDispatchContext(runtime, admittedContext, admittedDirection, targetNotional, admittedQuantity));
                } else {
                    deferredOpen = executionServiceCoordinator.prepareDeferredSingleOpen(callbacks, runtime, context, signal.get(),
                        quantity, margin, leverage);
                }
            }
        }
        if (deferredOpen != null) deferredOpen.run();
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

    private void logRejectedCross(ActiveRuntime runtime, StrategyContext context,
            org.dromara.quant.strategy.spi.RealtimeCrossoverPolicy.RejectedCross cross) {
        try {
            String reason = (cross.direction() == EntrySignal.Direction.LONG ? "金叉" : "死叉")
                + "未通过过滤：MA60趋势=" + (cross.trendApproved() ? "通过" : "不通过")
                + "，成交价位置=" + (cross.priceApproved() ? "通过" : "不通过")
                + "；成交价=" + cross.price().stripTrailingZeros().toPlainString()
                + "，MA5=" + cross.fastMa().stripTrailingZeros().toPlainString()
                + "，MA60=" + cross.slowMa().stripTrailingZeros().toPlainString()
                + "，前三根MA60=" + cross.historicalSlowMa().stripTrailingZeros().toPlainString();
            String key = runtime.decision.decisionLogCursor.key(context.klineOpenTime(),
                "MA_CROSS_FILTER:" + cross.direction() + ":" + cross.trendApproved() + ":" + cross.priceApproved());
            decisionLogs.record(runtimeTelemetryService.decisionSnapshot(runtime, context).eventKey(key)
                .recordType("EVALUATION").operation("OPEN").direction(cross.direction().name()).status("BLOCKED")
                .reasonCode("MA_CROSS_FILTER_REJECTED").reason(reason).build());
        } catch (RuntimeException ignored) { /* Diagnostics cannot affect trading. */ }
    }

    private void logEntryDecision(ActiveRuntime runtime, StrategyContext context, String code, String reason) {
        logEntryDecision(runtime, context, code, reason, null, false);
    }

    private void logEntryDecision(ActiveRuntime runtime, StrategyContext context, String code, String reason,
            StrategySlopeEvaluation evaluatedSlope, boolean alreadyEvaluated) {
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
            var slope = alreadyEvaluated ? evaluatedSlope : runtimeTelemetryService.evaluate(runtime.plugin, context, runtime.params);
            if (slope == null || !slope.entryApproved()) {
                runtime.decision.resetDecisionLogCursor();
                return;
            }
            decisionLogs.record(runtimeTelemetryService.decisionSnapshot(runtime, context, slope).eventKey(runtime.decision.decisionLogCursor.key(context.klineOpenTime(), code + ":" + reason.replaceAll("[+-]?\\d+(?:\\" +
             ".\\d+)?", "#"))).recordType("EVALUATION").operation("OPEN").direction(slope.rawDegrees() > 0 ? "LONG" : "SHORT").status("BLOCKED").reasonCode(code).reason(reason).build());
        } catch (RuntimeException ignored) { /* 日志不能影响策略。 */ }
    }

    /**
     * 后台发送准备阶段拒绝原因；数据库通知写入不得阻塞行情，按实例限频。
     */
    private void notifyPreparationBlocked(ActiveRuntime runtime, String reason) {
        long now = System.currentTimeMillis();
        if (now < runtime.decision.nextPreparationNoticeAt) {
            return;
        }
        runtime.decision.nextPreparationNoticeAt = now + 60_000L;
        Thread.ofVirtual().name("quant-preparation-notice").start(() -> notificationService.notifyLiveBlocked(runtime.credential.getId(), runtime.symbol.getSymbol(), reason));
    }
}
