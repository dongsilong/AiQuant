package org.dromara.quant.strategy.dualhedge.runtime;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.AccountBalanceCache;
import org.dromara.quant.market.AccountBalanceSnapshot;
import org.dromara.quant.market.MarketEventFreshness;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.market.UserDataStreamHub;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.coordination.StrategyEntryGuardService;
import org.dromara.quant.strategy.dualhedge.runtime.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.runtime.service.StrategyHedgeRoundService;
import org.dromara.quant.strategy.dualhedge.DualHedgeSlopeSignalEvaluator;
import org.dromara.quant.strategy.dualhedge.DualHedgeRuntimePort;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.StrategyMarketTelemetryPublisher;
import org.dromara.quant.strategy.StrategyMarketTelemetrySnapshot;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 双开对敲策略独立的行情订阅与运行租约生命周期。
 *
 * <p>本服务计算并持久化双开入场信号，但不执行下单、持仓管理或保护单操作。
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class DualHedgeRuntimeService implements DualHedgeRuntimePort {
    private final QuantStrategySymbolMapper strategySymbolMapper;
    private final QuantCredentialMapper credentialMapper;
    private final QuantSymbolMapper symbolMapper;
    private final StrategyRuntimeLeaseService leaseService;
    private final StrategyEntryGuardService entryGuardService;
    private final MarketStreamHub marketStreamHub;
    private final UserDataStreamHub userDataStreamHub;
    private final ExchangeGateway gateway;
    private final QuantProperties properties;
    private final AccountBalanceCache balanceCache;
    private final StrategyHedgeRoundService hedgeRoundService;
    private final StrategyMarketTelemetryPublisher slopeTelemetryHub;

    private static final int LIFECYCLE_LOCK_STRIPE_COUNT = 64;
    private final ReentrantLock[] lifecycleLocks = createLifecycleLocks();
    private final Map<Long, DualHedgeRuntime> runtimes = new ConcurrentHashMap<>();
    private final Map<Long, Long> nextLeaseAcquireDiagnosticLogAt = new ConcurrentHashMap<>();
    private final ExecutorService leaseRenewalExecutor = Executors.newVirtualThreadPerTaskExecutor();

    /**
     * 由双开策略插件调用，维护双开策略自己的行情订阅和运行租约。
     */
    @Override
    public boolean ensureRuntime(QuantStrategyInstance instance, QuantStrategy strategy,
                                 Map<String, Object> params) {
        if (instance == null || instance.getId() == null) {
            return false;
        }
        ReentrantLock lifecycleLock = lifecycleLock(instance.getId());
        lifecycleLock.lock();
        try {
            return startOrRefreshRuntime(instance, strategy, params);
        } finally {
            lifecycleLock.unlock();
        }
    }

    @Override
    public boolean hasUnresolvedRuntimeState(Long strategyId) {
        return hedgeRoundService.hasUnresolvedRounds(strategyId);
    }

    private boolean startOrRefreshRuntime(QuantStrategyInstance instance, QuantStrategy strategy,
                                          Map<String, Object> params) {
        if (instance == null || instance.getId() == null || strategy == null
            || !Objects.equals(instance.getStrategyId(), strategy.getId())
            || !"RUNNING".equals(instance.getStatus())) {
            if (instance != null) {
                stopInstance(instance.getId(), "INSTANCE_NOT_RUNNING_OR_STRATEGY_MISMATCH");
            }
            return false;
        }
        QuantStrategySymbol strategySymbol = strategySymbolMapper.selectById(instance.getStrategySymbolId());
        QuantCredential credential = credentialMapper.selectById(instance.getCredentialId());
        if (strategySymbol == null || credential == null || strategySymbol.getSymbolId() == null
            || !Objects.equals(strategy.getId(), strategySymbol.getStrategyId())
            || !"1".equals(strategy.getStatus()) || !"0".equals(strategySymbol.getStatus())
            || Boolean.FALSE.equals(strategySymbol.getRuntimeEnabled()) || !"0".equals(credential.getStatus())
            || !"15m".equalsIgnoreCase(strategySymbol.getIntervalCode())
            || "PAPER".equalsIgnoreCase(credential.getRunMode())) {
            stopInstance(instance.getId(), "UNSUPPORTED_BINDING_OR_RUN_MODE");
            return false;
        }
        QuantSymbol symbol = symbolMapper.selectById(strategySymbol.getSymbolId());
        params = new HashMap<>(params == null ? Map.of() : params);
        Integer leverage = strategySymbol.getLeverage() == null
            ? strategy.getDefaultLeverage() : strategySymbol.getLeverage();
        if (leverage == null || leverage <= 0) {
            log.error("双开策略杠杆配置无效，拒绝启动 Runtime instanceId={}", instance.getId());
            stopInstance(instance.getId(), "INVALID_LEVERAGE");
            return false;
        }
        if (symbol == null || symbol.getSymbol() == null || symbol.getSymbol().isBlank() || !"0".equals(symbol.getStatus())) {
            stopInstance(instance.getId(), "SYMBOL_UNAVAILABLE");
            return false;
        }
        if ("LIVE".equalsIgnoreCase(credential.getRunMode())
            && !userDataStreamHub.hasLiveStreamOwnership(credential.getId())) {
            stopInstance(instance.getId(), "LIVE_PRIVATE_STREAM_OWNERSHIP_MISSING");
            return false;
        }

        DualHedgeRuntime current = runtimes.get(instance.getId());
        if (current != null && current.matches(credential, symbol.getSymbol(), strategySymbol.getIntervalCode())) {
            StrategyRuntimeLeaseService.LeaseSnapshot snapshot = null;
            current.leaseOperationLock.lock();
            try {
                if (!current.closed) {
                    snapshot = leaseService.acquireOrRenewComputeSnapshot(instance.getId(), strategy.getId(), credential.getId(),
                        symbol.getSymbol(), credential.getCredentialRuntimeVersion());
                }
                if (snapshot != null && !current.closed) {
                    current.leaseSnapshot = snapshot;
                    current.credential = credential;
                    current.strategy = strategy;
                    current.strategySymbol = strategySymbol;
                    current.params = params;
                }
            } finally {
                current.leaseOperationLock.unlock();
            }
            return snapshot != null || isLeaseSnapshotValid(current.leaseSnapshot);
        }

        if (current != null) {
            closeRuntime(current);
            runtimes.remove(instance.getId(), current);
        }
        StrategyRuntimeLeaseService.LeaseSnapshot snapshot = leaseService.acquireOrRenewComputeSnapshot(
            instance.getId(), strategy.getId(), credential.getId(), symbol.getSymbol(), credential.getCredentialRuntimeVersion());
        if (snapshot == null) {
            long now = System.currentTimeMillis();
            Long nextLogAt = nextLeaseAcquireDiagnosticLogAt.get(instance.getId());
            if (nextLogAt == null || now >= nextLogAt) {
                nextLeaseAcquireDiagnosticLogAt.put(instance.getId(), now + 60_000L);
                Map<String, Object> owner = leaseService.inspectActiveComputeLeaseOwner(
                    credential.getId(), symbol.getSymbol(), instance.getId(), strategy.getId());
                Object ownerInstanceId = owner == null ? null : owner.get("ownerInstanceId");
                Object ownerTokenMatches = owner == null ? null : owner.get("ownerTokenMatches");
                boolean sameOwnerToken = Boolean.TRUE.equals(ownerTokenMatches)
                    || "1".equals(String.valueOf(ownerTokenMatches))
                    || "true".equalsIgnoreCase(String.valueOf(ownerTokenMatches));
                String reason = owner == null ? "NO_ACTIVE_LEASE_ROW_OR_INSTANCE_CREDENTIAL_VERSION_MISMATCH"
                    : !String.valueOf(instance.getId()).equals(String.valueOf(ownerInstanceId))
                        ? "SAME_CREDENTIAL_SYMBOL_OWNED_BY_ANOTHER_INSTANCE"
                        : sameOwnerToken ? "LEASE_OWNER_MATCHES_BUT_CONDITIONAL_UPDATE_REJECTED"
                            : "SAME_INSTANCE_LEASE_OWNED_BY_ANOTHER_NODE";
                log.warn("双开策略运行租约未取得，保留监督重试 instanceId={} credentialId={} symbol={} reason={} leaseOwnerInstanceId={} leaseUntil={} ownerTokenMatches={} retryAfterMillis=60000",
                    instance.getId(), credential.getId(), symbol.getSymbol(), reason, ownerInstanceId,
                    owner == null ? null : owner.get("leaseUntil"), ownerTokenMatches);
            }
            return false;
        }
        nextLeaseAcquireDiagnosticLogAt.remove(instance.getId());

        DualHedgeRuntime runtime = new DualHedgeRuntime(instance, strategy, strategySymbol, credential, symbol, snapshot, params);
        try {
            slopeTelemetryHub.registerRuntime(strategy.getId(), credential.getId(), symbol.getSymbol(),
                strategySymbol.getIntervalCode(), instance.getId());
            if (!"PAPER".equalsIgnoreCase(credential.getRunMode())) {
                runtime.userSubscription = userDataStreamHub.subscribe(credential, event -> {
                    // UserDataStreamHub centrally updates AccountBalanceCache before notifying subscribers.
                });
            }
            runtime.subscription = marketStreamHub.subscribe(credential.getRunMode(), symbol.getSymbol(),
                strategySymbol.getIntervalCode(), event -> onMarketEvent(runtime, event),
                ready -> runtime.marketStreamReady = ready);
            runtimes.put(instance.getId(), runtime);
            log.info("双开策略独立 Runtime 已启动 instanceId={} credentialId={} symbol={} interval={} runMode={}",
                instance.getId(), credential.getId(), symbol.getSymbol(), strategySymbol.getIntervalCode(), credential.getRunMode());
            return true;
        } catch (RuntimeException ex) {
            closeRuntime(runtime);
            throw ex;
        }
    }

    private void onMarketEvent(DualHedgeRuntime runtime, ExchangeGateway.MarketEvent event) {
        if (event == null) {
            return;
        }
        runtime.eventProcessingLock.lock();
        try {
            if (runtime.closed) {
                return;
            }
            if (!isLeaseSnapshotValid(runtime.leaseSnapshot)) {
                log.warn("双开策略运行租约已失效，停止处理行情信号 instanceId={} credentialId={} symbol={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                runtime.stopRequested.set(true);
            } else {
                handleMarketEventLocked(runtime, event);
            }
        } finally {
            runtime.eventProcessingLock.unlock();
        }
        if (runtime.stopRequested.compareAndSet(true, false)) {
            stopInstance(runtime.instance.getId());
        }
    }

    private void handleMarketEventLocked(DualHedgeRuntime runtime, ExchangeGateway.MarketEvent event) {
        if (runtime.closed) {
            return;
        }
        if ("CONNECTING".equals(event.type()) || "DISCONNECTED".equals(event.type()) || "ERROR".equals(event.type())) {
            runtime.marketStreamStatus = event.type();
            return;
        }
        if ("CONNECTED".equals(event.type())) {
            runtime.marketStreamStatus = event.type();
            return;
        }

        Instant localNow = Instant.now();
        Instant exchangeNow = localNow.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
        boolean fresh = event.eventTime() != null && event.receivedAt() != null
            && runtime.symbol.getSymbol().equalsIgnoreCase(event.symbol())
            && "15m".equalsIgnoreCase(event.interval())
            && MarketEventFreshness.isFresh(event.eventTime(), event.receivedAt(), localNow, exchangeNow,
                properties.getMarket().getMaxEventAgeMillis());
        if (event.kline() != null && (event.replay() || fresh
            || isClosed15mKlineEvent(event, runtime.symbol.getSymbol()))) {
            runtime.rememberKline(event.kline());
        }
        if (event.replay()) {
            return;
        }
        if (runtime.pendingSignal != null && !isPendingSignalFresh(runtime.pendingSignalEventTime,
            runtime.pendingSignalReceivedAt, localNow, exchangeNow, properties.getMarket().getMaxEventAgeMillis())) {
            runtime.clearPendingSignal();
        }

        boolean displayEvent = isLiveDisplayEvent(event);
        if (displayEvent) {
            BigDecimal currentPrice = "KLINE".equalsIgnoreCase(event.type()) && event.kline() != null
                ? event.kline().close() : event.price();
            Instant currentKlineOpenTime = fresh ? current15mKlineOpenTime(event) : null;
            BigDecimal referenceOpenPrice = runtime.liveReferenceOpenPrice(currentKlineOpenTime);
            DualHedgeSlopeSignalEvaluator.LiveEvaluation evaluation = fresh
                ? DualHedgeSlopeSignalEvaluator.evaluateLive("15m", currentKlineOpenTime, currentPrice,
                    referenceOpenPrice, runtime.params).orElse(null)
                : null;
            long freshnessMillis = evaluation == null ? 0L : remainingFreshnessMillis(
                event.eventTime(), event.receivedAt(), localNow, exchangeNow, properties.getMarket().getMaxEventAgeMillis());
            boolean decisionFresh = evaluation != null && freshnessMillis > 0;
            long diagnosticNow = System.currentTimeMillis();
            boolean pendingSignalPresent = runtime.pendingSignal != null;
            boolean blockedRoundRecheckDue = evaluation != null
                && evaluation.klineOpenTime().equals(runtime.blockedSignalKlineOpenTime)
                && diagnosticNow >= runtime.nextBlockingRoundRecheckAt;
            boolean sameKlineAlreadyPersisted = evaluation != null
                && isSameKlineSignalSuppressed(evaluation.klineOpenTime(),
                    runtime.lastSignalHandledKlineOpenTime, runtime.blockedSignalKlineOpenTime,
                    runtime.nextBlockingRoundRecheckAt, diagnosticNow);
            boolean signalGenerationEligible = decisionFresh && evaluation.entryApproved()
                && !pendingSignalPresent && !sameKlineAlreadyPersisted;
            String signalGateReason = evaluation == null ? "EVALUATION_NOT_READY"
                : !evaluation.entryApproved() ? "ANGLE_BELOW_THRESHOLD"
                : !decisionFresh ? "SIGNAL_STALE"
                : pendingSignalPresent ? "PENDING_SIGNAL_EXISTS"
                : sameKlineAlreadyPersisted ? "KLINE_ALREADY_PERSISTED"
                : blockedRoundRecheckDue ? "BLOCKING_ROUND_RECHECK" : "ELIGIBLE";
            if (diagnosticNow >= runtime.nextDisplayDiagnosticLogAt) {
                runtime.nextDisplayDiagnosticLogAt = diagnosticNow + 10_000L;
                log.info("双开实时斜率决策诊断 instanceId={} credentialId={} symbol={} interval=15m currentKlineOpenTime={} eventType={} decisionSource={} eventPrice={} decisionPrice={} referenceOpenPrice={} slopePercent={} decisionAngleDegrees={} absoluteAngleDegrees={} entryThresholdDegrees={} angleApproved={} fresh={} decisionFresh={} signalGenerationEligible={} signalGateReason={} pendingSignalPresent={} lastSignalHandledKlineOpenTime={} replay={} marketStreamReady={} marketStreamStatus={} klineHistorySize={} evaluationReady={} eventTime={} receivedAt={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                    currentKlineOpenTime, event.type(),
                    "MARK".equalsIgnoreCase(event.type()) ? "MARK" : "TRADE_KLINE",
                    event.price(), evaluation == null ? currentPrice : evaluation.currentPrice(),
                    evaluation == null ? referenceOpenPrice : evaluation.referenceOpenPrice(),
                    evaluation == null ? null : evaluation.slopePercent(),
                    evaluation == null ? null : evaluation.angleDegrees(),
                    evaluation == null ? null : evaluation.angleDegrees().abs(),
                    evaluation == null ? DualHedgeSlopeSignalEvaluator.entryAngleDegrees(runtime.params)
                        : evaluation.entryThresholdDegrees(),
                    evaluation != null && evaluation.entryApproved(), fresh, decisionFresh, signalGenerationEligible,
                    signalGateReason, pendingSignalPresent, runtime.lastSignalHandledKlineOpenTime, event.replay(),
                    runtime.marketStreamReady, runtime.marketStreamStatus, runtime.klineHistorySize(),
                    evaluation != null, event.eventTime(), event.receivedAt());
            }
            if (evaluation != null) {
                if (decisionFresh) {
                    Instant publishedAt = Instant.now();
                    long sequence = runtime.telemetrySequence.incrementAndGet();
                    String displaySource = "MARK".equalsIgnoreCase(event.type()) ? "MARK" : "TRADE_KLINE";
                    slopeTelemetryHub.publish(new StrategyMarketTelemetrySnapshot(
                        runtime.strategy.getId(), runtime.instance.getId(), runtime.credential.getId(),
                        runtime.symbol.getSymbol(), "15m",
                        evaluation.currentPrice(), evaluation.referenceOpenPrice(), evaluation.slopePercent(),
                        evaluation.angleDegrees(), evaluation.entryThresholdDegrees(),
                        evaluation.entryApproved(), event.eventTime(), event.receivedAt(), sequence, true,
                        null, null, null, false, "NOT_REQUIRED", null, null, null,
                        freshnessMillis, 0L, publishedAt,
                        evaluation.currentPrice(), evaluation.referenceOpenPrice(), evaluation.slopePercent(),
                        evaluation.angleDegrees(), event.eventTime(), event.receivedAt(), freshnessMillis,
                        displaySource, "RUNTIME", null
                    ));
                }
                if (signalGenerationEligible) {
                    runtime.pendingSignal = evaluation.toSignal();
                    runtime.pendingSignalEventTime = event.eventTime();
                    runtime.pendingSignalReceivedAt = event.receivedAt();
                    log.info("双开策略实时斜率达到开仓阈值，生成双腿信号 instanceId={} credentialId={} symbol={} interval=15m klineOpenTime={} decisionSource={} currentPrice={} referenceOpenPrice={} slopePercent={} angleDegrees={} entryThresholdDegrees={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                        evaluation.klineOpenTime(), "MARK".equalsIgnoreCase(event.type()) ? "MARK" : "TRADE_KLINE",
                        evaluation.currentPrice(), evaluation.referenceOpenPrice(), evaluation.slopePercent(),
                        evaluation.angleDegrees(), evaluation.entryThresholdDegrees());
                }
            }
        }

        if (fresh && runtime.pendingSignal != null) {
            persistPendingSignal(runtime, localNow, exchangeNow);
        }
    }

    private static long remainingFreshnessMillis(Instant eventTime, Instant receivedAt, Instant localNow,
                                                  Instant exchangeNow, long maxAgeMillis) {
        long eventAgeMillis = Math.max(0L, java.time.Duration.between(eventTime, exchangeNow).toMillis());
        long receivedAgeMillis = Math.max(0L, java.time.Duration.between(receivedAt, localNow).toMillis());
        return Math.max(0L, maxAgeMillis - Math.max(eventAgeMillis, receivedAgeMillis));
    }

    private void persistPendingSignal(DualHedgeRuntime runtime, Instant localNow, Instant exchangeNow) {
        DualHedgeSlopeSignalEvaluator.Signal signal = runtime.pendingSignal;
        Instant signalEventTime = runtime.pendingSignalEventTime;
        Instant receivedAt = runtime.pendingSignalReceivedAt;
        if (signal == null || runtime.closed) {
            return;
        }
        if (!isLeaseSnapshotValid(runtime.leaseSnapshot)) {
            runtime.clearPendingSignal();
            runtime.stopRequested.set(true);
            return;
        }
        if (!isPendingSignalFresh(signalEventTime, receivedAt, localNow, exchangeNow,
            properties.getMarket().getMaxEventAgeMillis())) {
            runtime.clearPendingSignal();
            log.warn("双开信号超过有效窗口，放弃持久化 instanceId={} symbol={} klineOpenTime={} signalEventTime={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), signal.klineOpenTime(), signalEventTime);
            return;
        }
        try {
            QuantStrategyHedgeRound blockingRound = hedgeRoundService.findBlockingRound(
                runtime.instance.getId(), runtime.symbol.getSymbol());
            if (blockingRound != null) {
                runtime.lastSignalHandledKlineOpenTime = signal.klineOpenTime();
                runtime.blockedSignalKlineOpenTime = signal.klineOpenTime();
                runtime.nextBlockingRoundRecheckAt = System.currentTimeMillis() + 5_000L;
                log.info("双开信号因未结束轮次被阻止，5秒后重新检查轮次状态 instanceId={} credentialId={} symbol={} signalKlineOpenTime={} blockingRoundKey={} blockingRoundId={} blockingStatus={} longLegStatus={} shortLegStatus={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                    signal.klineOpenTime(), blockingRound.getHedgeRoundKey(), blockingRound.getId(),
                    blockingRound.getStatus(), blockingRound.getLongLegStatus(), blockingRound.getShortLegStatus());
                runtime.clearPendingSignal();
                return;
            }
            AccountBalanceSnapshot balance = balanceCache.requireTotalEquitySnapshot(runtime.credential.getId());
            BigDecimal equity = balance.totalEquity();
            BigDecimal marginRatio = DualHedgeSlopeSignalEvaluator.marginRatio(runtime.params);
            Integer leverage = runtime.strategySymbol.getLeverage() == null
                ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
            if (leverage == null || leverage <= 0) {
                throw new IllegalArgumentException("双开策略杠杆必须大于0");
            }
            BigDecimal marginPerLeg = equity.multiply(marginRatio);
            if (!entryGuardService.tryClaim(runtime.instance.getId(), runtime.credential.getId(),
                runtime.symbol.getSymbol(), signal.klineOpenTime())) {
                runtime.lastSignalHandledKlineOpenTime = signal.klineOpenTime();
                runtime.clearPendingSignal();
                log.info("双开信号因账户交易对K线保护已占用而阻止 instanceId={} credentialId={} symbol={} klineOpenTime={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                    signal.klineOpenTime());
                return;
            }
            QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
            round.setStrategyId(runtime.instance.getStrategyId());
            round.setInstanceId(runtime.instance.getId());
            round.setCredentialId(runtime.credential.getId());
            round.setSymbol(runtime.symbol.getSymbol());
            round.setEntryKlineOpenTime(LocalDateTime.ofInstant(signal.klineOpenTime(), ZoneId.of("Asia/Shanghai")));
            round.setStatus(StrategyHedgeRoundService.STATUS_SIGNAL_READY);
            round.setEntryAngleDegrees(signal.angleDegrees());
            round.setReferenceOpenPrice(signal.referenceOpenPrice());
            round.setReferencePrice(signal.decisionPrice());
            round.setSignalEventTime(LocalDateTime.ofInstant(signalEventTime, ZoneId.of("Asia/Shanghai")));
            round.setEntryEquitySnapshot(equity);
            round.setMarginRatio(marginRatio);
            round.setLeverage(leverage);
            round.setTargetMarginPerLeg(marginPerLeg);
            round.setTargetNotionalPerLeg(marginPerLeg.multiply(BigDecimal.valueOf(leverage)));
            round.setStrategyParamsSnapshot(QuantJsonMapper.writeMap(runtime.params));
            if (hedgeRoundService.claim(round)) {
                log.info("双开入场信号已持久化，等待执行阶段接管 instanceId={} symbol={} hedgeRoundKey={} klineOpenTime={} angle={} equity={} marginPerLeg={} notionalPerLeg={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), round.getHedgeRoundKey(),
                    signal.klineOpenTime(), signal.angleDegrees(), equity, marginPerLeg,
                    round.getTargetNotionalPerLeg());
                runtime.lastSignalHandledKlineOpenTime = signal.klineOpenTime();
                runtime.blockedSignalKlineOpenTime = null;
            } else {
                QuantStrategyHedgeRound existingRound = hedgeRoundService.findByEntryKline(
                    runtime.instance.getId(), runtime.symbol.getSymbol(),
                    LocalDateTime.ofInstant(signal.klineOpenTime(), ZoneId.of("Asia/Shanghai")));
                QuantStrategyHedgeRound activeRound = existingRound == null
                    ? hedgeRoundService.findBlockingRound(runtime.instance.getId(), runtime.symbol.getSymbol())
                    : null;
                log.warn("双开入场信号创建未成功 instanceId={} credentialId={} symbol={} klineOpenTime={} reason={} existingRoundKey={} existingRoundStatus={} activeRoundKey={} activeRoundStatus={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                    signal.klineOpenTime(),
                    existingRound != null ? "同一根K线已存在轮次"
                        : activeRound != null ? "存在其他未结束轮次" : "数据库唯一约束冲突但未查到对应轮次",
                    existingRound == null ? null : existingRound.getHedgeRoundKey(),
                    existingRound == null ? null : existingRound.getStatus(),
                    activeRound == null ? null : activeRound.getHedgeRoundKey(),
                    activeRound == null ? null : activeRound.getStatus());
                runtime.lastSignalHandledKlineOpenTime = signal.klineOpenTime();
                if (existingRound != null) {
                    runtime.blockedSignalKlineOpenTime = null;
                } else {
                    runtime.blockedSignalKlineOpenTime = signal.klineOpenTime();
                    runtime.nextBlockingRoundRecheckAt = System.currentTimeMillis() + 5_000L;
                }
            }
            runtime.clearPendingSignal();
        } catch (RuntimeException ex) {
            long now = System.currentTimeMillis();
            if (now >= runtime.nextSignalPersistLogAt) {
                runtime.nextSignalPersistLogAt = now + 10_000L;
                log.warn("双开入场信号暂未持久化，保留待处理信号等待账户权益或数据库恢复 instanceId={} credentialId={} symbol={} klineOpenTime={} errorType={} errorMessage={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                    signal.klineOpenTime(), ex.getClass().getSimpleName(), ex.getMessage(), ex);
            }
        } catch (Exception ex) {
            log.error("双开入场信号参数快照序列化失败 instanceId={} symbol={} klineOpenTime={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), signal.klineOpenTime(), ex);
        }
    }

    static boolean isSameKlineSignalSuppressed(Instant currentKlineOpenTime,
                                                 Instant lastSignalHandledKlineOpenTime,
                                                 Instant blockedSignalKlineOpenTime,
                                                 long nextBlockingRoundRecheckAt,
                                                 long nowMillis) {
        return currentKlineOpenTime != null && currentKlineOpenTime.equals(lastSignalHandledKlineOpenTime)
            && !(currentKlineOpenTime.equals(blockedSignalKlineOpenTime)
                && nowMillis >= nextBlockingRoundRecheckAt);
    }

    static boolean isPendingSignalFresh(Instant signalEventTime, Instant receivedAt,
                                        Instant localNow, Instant exchangeNow, long maxAgeMillis) {
        return MarketEventFreshness.isFresh(signalEventTime, receivedAt, localNow, exchangeNow, maxAgeMillis);
    }

    static BigDecimal referenceOpenPrice(NavigableMap<Instant, ExchangeGateway.Kline> history,
                                         ExchangeGateway.Kline kline) {
        if (history == null || kline == null || kline.openTime() == null) {
            return null;
        }
        Map.Entry<Instant, ExchangeGateway.Kline> previous = history.lowerEntry(kline.openTime());
        if (previous == null) {
            return null;
        }
        ExchangeGateway.Kline reference = previous.getValue();
        if (!reference.closed() || reference.closeTime() == null
            || !reference.closeTime().plusMillis(1).equals(kline.openTime())
            || reference.open() == null || reference.open().signum() <= 0) {
            return null;
        }
        return reference.open();
    }

    static boolean isLiveDisplayEvent(ExchangeGateway.MarketEvent event) {
        if (event == null) {
            return false;
        }
        return "TRADE".equalsIgnoreCase(event.type()) || "MARK".equalsIgnoreCase(event.type())
            || "KLINE".equalsIgnoreCase(event.type()) && event.kline() != null && !event.kline().closed();
    }

    static BigDecimal displayReferenceOpenPrice(NavigableMap<Instant, ExchangeGateway.Kline> history) {
        if (history == null || history.isEmpty()) {
            return null;
        }
        ExchangeGateway.Kline latest = history.lastEntry().getValue();
        if (latest == null) {
            return null;
        }
        if (latest.closed()) {
            return latest.open() != null && latest.open().signum() > 0 ? latest.open() : null;
        }
        return referenceOpenPrice(history, latest);
    }

    static Instant current15mKlineOpenTime(ExchangeGateway.MarketEvent event) {
        if (event == null || event.replay() || event.eventTime() == null
            || !"15m".equalsIgnoreCase(event.interval()) || !isLiveDisplayEvent(event)) {
            return null;
        }
        if ("KLINE".equalsIgnoreCase(event.type()) && event.kline() != null
            && !event.kline().closed() && event.kline().openTime() != null) {
            return event.kline().openTime();
        }
        long bucketSeconds = Math.floorDiv(event.eventTime().getEpochSecond(), 900L) * 900L;
        return Instant.ofEpochSecond(bucketSeconds);
    }

    static BigDecimal liveReferenceOpenPrice(NavigableMap<Instant, ExchangeGateway.Kline> history,
                                              Instant currentKlineOpenTime) {
        if (history == null || currentKlineOpenTime == null) {
            return null;
        }
        ExchangeGateway.Kline current = history.get(currentKlineOpenTime);
        if (current != null && !current.closed()) {
            return referenceOpenPrice(history, current);
        }
        Map.Entry<Instant, ExchangeGateway.Kline> previous = history.lowerEntry(currentKlineOpenTime);
        if (previous == null) {
            return null;
        }
        ExchangeGateway.Kline reference = previous.getValue();
        if (reference == null || !reference.closed() || reference.closeTime() == null
            || !reference.closeTime().plusMillis(1).equals(currentKlineOpenTime)
            || reference.open() == null || reference.open().signum() <= 0) {
            return null;
        }
        return reference.open();
    }

    static boolean isClosed15mKlineEvent(ExchangeGateway.MarketEvent event, String expectedSymbol) {
        return event != null && "KLINE".equals(event.type()) && !event.replay()
            && event.kline() != null && event.kline().closed() && event.kline().openTime() != null
            && "15m".equalsIgnoreCase(event.interval()) && expectedSymbol != null
            && expectedSymbol.equalsIgnoreCase(event.symbol());
    }

    static boolean isFreshClosed15mKlineEvent(ExchangeGateway.MarketEvent event, String expectedSymbol,
                                               Instant localNow, Instant exchangeNow, long maxAgeMillis) {
        return isClosed15mKlineEvent(event, expectedSymbol)
            && MarketEventFreshness.isFresh(event.eventTime(), event.receivedAt(), localNow, exchangeNow, maxAgeMillis);
    }

    /**
     * 双开实例不在本轮监督结果中时，关闭其订阅并释放租约。
     */
    @Override
    public void retainOnly(Set<Long> activeInstanceIds) {
        lockAllLifecycleStripes();
        try {
            List<DualHedgeRuntime> closing = new ArrayList<>();
            synchronized (this) {
                for (Map.Entry<Long, DualHedgeRuntime> entry : runtimes.entrySet()) {
                    if (activeInstanceIds == null || !activeInstanceIds.contains(entry.getKey())) {
                        DualHedgeRuntime runtime = entry.getValue();
                        if (runtimes.remove(entry.getKey(), runtime)) {
                            runtime.closed = true;
                            log.warn("双开策略Runtime被监督器释放订阅 instanceId={} credentialId={} symbol={} activeInstanceCount={} reason=NOT_IN_ACTIVE_SET",
                                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                                activeInstanceIds == null ? 0 : activeInstanceIds.size());
                            closing.add(runtime);
                        }
                    }
                }
            }
            closing.forEach(this::closeRuntime);
        } finally {
            unlockAllLifecycleStripes();
        }
    }

    @Override
    public void stopInstance(Long instanceId) {
        stopInstance(instanceId, "EXPLICIT_STOP");
    }

    private void stopInstance(Long instanceId, String reason) {
        if (instanceId == null) {
            return;
        }
        ReentrantLock lifecycleLock = lifecycleLock(instanceId);
        lifecycleLock.lock();
        try {
            DualHedgeRuntime runtime;
            synchronized (this) {
                runtime = runtimes.remove(instanceId);
                if (runtime != null) {
                    runtime.closed = true;
                }
            }
            if (runtime != null) {
                log.warn("双开策略Runtime停止并释放订阅 instanceId={} credentialId={} symbol={} reason={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), reason);
            }
            closeRuntime(runtime);
        } finally {
            lifecycleLock.unlock();
        }
    }

    @Override
    public void invalidateCredential(Long credentialId) {
        closeCredentialRuntimes(credentialId);
    }

    @Override
    public void setStrategySymbolRuntimeEnabled(Long strategySymbolId, boolean enabled) {
        if (strategySymbolId == null || enabled) {
            return;
        }
        List<Map.Entry<Long, DualHedgeRuntime>> runtimeSnapshot = new ArrayList<>(runtimes.entrySet());
        for (Map.Entry<Long, DualHedgeRuntime> entry : runtimeSnapshot) {
            ReentrantLock lifecycleLock = lifecycleLock(entry.getKey());
            lifecycleLock.lock();
            try {
                DualHedgeRuntime runtime = entry.getValue();
                if (runtime.strategySymbol != null && strategySymbolId.equals(runtime.strategySymbol.getId())) {
                    synchronized (this) {
                        if (runtimes.remove(entry.getKey(), runtime)) {
                            runtime.closed = true;
                        } else {
                            runtime = null;
                        }
                    }
                    closeRuntime(runtime);
                }
            } finally {
                lifecycleLock.unlock();
            }
        }
    }

    @Override
    public void disableCredential(Long credentialId) {
        closeCredentialRuntimes(credentialId);
    }

    private void closeCredentialRuntimes(Long credentialId) {
        if (credentialId == null) {
            return;
        }
        List<Map.Entry<Long, DualHedgeRuntime>> runtimeSnapshot = new ArrayList<>(runtimes.entrySet());
        for (Map.Entry<Long, DualHedgeRuntime> entry : runtimeSnapshot) {
            ReentrantLock lifecycleLock = lifecycleLock(entry.getKey());
            lifecycleLock.lock();
            try {
                DualHedgeRuntime runtime = entry.getValue();
                if (Objects.equals(runtime.credential.getId(), credentialId)) {
                    synchronized (this) {
                        if (runtimes.remove(entry.getKey(), runtime)) {
                            runtime.closed = true;
                        } else {
                            runtime = null;
                        }
                    }
                    closeRuntime(runtime);
                }
            } finally {
                lifecycleLock.unlock();
            }
        }
    }

    /**
     * 周期核对凭证生命周期版本；只读取凭证 ID、版本和状态，不读取 API Key/Secret。
     */
    @Override
    public void refreshCredentialVersions() {
        Map<Long, RuntimeCredentialSnapshot> runtimeSnapshot;
        synchronized (this) {
            if (runtimes.isEmpty()) {
                return;
            }
            runtimeSnapshot = new HashMap<>();
            runtimes.forEach((instanceId, runtime) -> runtimeSnapshot.put(instanceId,
                new RuntimeCredentialSnapshot(runtime, runtime.credential.getId(),
                    runtime.credential.getCredentialRuntimeVersion())));
        }
        Set<Long> credentialIds = runtimeSnapshot.values().stream()
            .map(RuntimeCredentialSnapshot::credentialId).collect(java.util.stream.Collectors.toSet());
        List<QuantCredential> credentials = credentialMapper.selectList(new LambdaQueryWrapper<QuantCredential>()
            .select(QuantCredential::getId, QuantCredential::getCredentialRuntimeVersion, QuantCredential::getStatus)
            .in(QuantCredential::getId, credentialIds));
        Map<Long, QuantCredential> latestById = new HashMap<>();
        credentials.forEach(credential -> latestById.put(credential.getId(), credential));
        for (Map.Entry<Long, RuntimeCredentialSnapshot> entry : runtimeSnapshot.entrySet()) {
            ReentrantLock lifecycleLock = lifecycleLock(entry.getKey());
            lifecycleLock.lock();
            try {
                RuntimeCredentialSnapshot snapshot = entry.getValue();
                DualHedgeRuntime runtime = snapshot.runtime();
                QuantCredential latest = latestById.get(snapshot.credentialId());
                if (Objects.equals(runtime.credential.getId(), snapshot.credentialId())
                    && Objects.equals(runtime.credential.getCredentialRuntimeVersion(), snapshot.credentialRuntimeVersion())
                    && (latest == null || !"0".equals(latest.getStatus())
                        || !Objects.equals(latest.getCredentialRuntimeVersion(), snapshot.credentialRuntimeVersion()))) {
                    synchronized (this) {
                        if (runtimes.remove(entry.getKey(), runtime)) {
                            runtime.closed = true;
                        } else {
                            runtime = null;
                        }
                    }
                    closeRuntime(runtime);
                }
            } finally {
                lifecycleLock.unlock();
            }
        }
    }

    /**
     * 双开 Runtime 使用策略级计算租约，与账户交易租约分离并独立续期。
     */
    @Override
    public void renewActiveRuntimeLeases() {
        for (DualHedgeRuntime runtime : runtimes.values()) {
            if (runtime.closed || "PAPER".equalsIgnoreCase(runtime.credential.getRunMode())
                || !runtime.leaseRenewing.compareAndSet(false, true)) {
                continue;
            }
            try {
                leaseRenewalExecutor.execute(() -> {
                    try {
                        StrategyRuntimeLeaseService.LeaseSnapshot snapshot = null;
                        runtime.leaseOperationLock.lock();
                        try {
                            if (!runtime.closed) {
                                snapshot = leaseService.acquireOrRenewComputeSnapshot(runtime.instance.getId(), runtime.instance.getStrategyId(),
                                    runtime.credential.getId(), runtime.symbol.getSymbol(),
                                    runtime.credential.getCredentialRuntimeVersion());
                            }
                            if (!runtime.closed && snapshot != null) {
                                runtime.leaseSnapshot = snapshot;
                            }
                        } finally {
                            runtime.leaseOperationLock.unlock();
                        }
                        if (snapshot == null && !runtime.closed) {
                            log.error("双开策略运行租约续期未确认，保留原有效期并在到期后停止行情决策 instanceId={}",
                                runtime.instance.getId());
                        }
                    } finally {
                        runtime.leaseRenewing.set(false);
                    }
                });
            } catch (RuntimeException ex) {
                runtime.leaseRenewing.set(false);
                log.error("双开策略租约续期任务提交失败 instanceId={}", runtime.instance.getId(), ex);
            }
        }
    }

    @Override
    public void stopAll() {
        lockAllLifecycleStripes();
        try {
            List<DualHedgeRuntime> closing;
            synchronized (this) {
                closing = new ArrayList<>(runtimes.values());
                runtimes.clear();
                closing.forEach(runtime -> runtime.closed = true);
            }
            closing.forEach(this::closeRuntime);
        } finally {
            unlockAllLifecycleStripes();
        }
    }

    private static ReentrantLock[] createLifecycleLocks() {
        ReentrantLock[] locks = new ReentrantLock[LIFECYCLE_LOCK_STRIPE_COUNT];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new ReentrantLock();
        }
        return locks;
    }

    private ReentrantLock lifecycleLock(Long instanceId) {
        return lifecycleLocks[Math.floorMod(Long.hashCode(instanceId), lifecycleLocks.length)];
    }

    private void lockAllLifecycleStripes() {
        for (ReentrantLock lock : lifecycleLocks) {
            lock.lock();
        }
    }

    private void unlockAllLifecycleStripes() {
        for (int i = lifecycleLocks.length - 1; i >= 0; i--) {
            lifecycleLocks[i].unlock();
        }
    }

    private void closeRuntime(DualHedgeRuntime runtime) {
        if (runtime == null) {
            return;
        }
        nextLeaseAcquireDiagnosticLogAt.remove(runtime.instance.getId());
        runtime.closed = true;
        slopeTelemetryHub.unregisterRuntime(runtime.strategy.getId(), runtime.credential.getId(),
            runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(), runtime.instance.getId());
        if (runtime.subscription != null) {
            try {
                runtime.subscription.close();
            } catch (Exception ex) {
                log.warn("关闭双开策略行情订阅失败 instanceId={}", runtime.instance.getId(), ex);
            }
            runtime.subscription = null;
        }
        if (runtime.userSubscription != null) {
            try {
                runtime.userSubscription.close();
            } catch (Exception ex) {
                log.warn("关闭双开策略用户数据订阅失败 instanceId={}", runtime.instance.getId(), ex);
            }
            runtime.userSubscription = null;
        }
        awaitEventProcessingWithLeaseRenewal(runtime);
        boolean acquired = false;
        try {
            acquired = runtime.leaseOperationLock.tryLock(2, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        if (!acquired) {
            runtime.leaseSnapshot = null;
            log.error("双开策略租约操作仍在途，停止释放并等待租约自然过期 instanceId={}",
                runtime.instance.getId());
            return;
        }
        try {
            leaseService.releaseCompute(runtime.instance.getId(), runtime.instance.getStrategyId(), runtime.credential.getId(), runtime.symbol.getSymbol());
            runtime.leaseSnapshot = null;
        } finally {
            runtime.leaseOperationLock.unlock();
        }
    }

    private void awaitEventProcessingWithLeaseRenewal(DualHedgeRuntime runtime) {
        AtomicBoolean interrupted = new AtomicBoolean();
        awaitEventProcessingLock(runtime.eventProcessingLock, () -> {
            boolean leaseLockAcquired = false;
            try {
                leaseLockAcquired = runtime.leaseOperationLock.tryLock(1, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                interrupted.set(true);
            }
            if (!leaseLockAcquired) {
                runtime.leaseSnapshot = null;
                log.error("双开策略关闭期间行情回调仍在执行且租约续期锁不可用，继续等待回调结束 instanceId={}",
                    runtime.instance.getId());
                return;
            }
            try {
                StrategyRuntimeLeaseService.LeaseSnapshot snapshot = leaseService.acquireOrRenewComputeSnapshot(
                    runtime.instance.getId(), runtime.instance.getStrategyId(), runtime.credential.getId(),
                    runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion());
                runtime.leaseSnapshot = snapshot;
                if (snapshot == null) {
                    log.error("双开策略关闭期间行情回调仍在执行且租约续期未确认，继续等待回调结束 instanceId={}",
                        runtime.instance.getId());
                }
            } catch (RuntimeException ex) {
                runtime.leaseSnapshot = null;
                log.error("双开策略关闭期间行情回调仍在执行且租约续期异常，继续等待回调结束 instanceId={}",
                    runtime.instance.getId(), ex);
            } finally {
                runtime.leaseOperationLock.unlock();
            }
        });
        if (interrupted.get()) {
            Thread.currentThread().interrupt();
        }
    }

    static void awaitEventProcessingLock(ReentrantLock eventProcessingLock, Runnable renewLease) {
        boolean interrupted = false;
        for (;;) {
            try {
                if (eventProcessingLock.tryLock(3, TimeUnit.SECONDS)) {
                    eventProcessingLock.unlock();
                    break;
                }
            } catch (InterruptedException ex) {
                interrupted = true;
            }
            renewLease.run();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    static boolean isLeaseSnapshotValid(StrategyRuntimeLeaseService.LeaseSnapshot snapshot) {
        return snapshot != null && snapshot.epoch() > 0 && System.nanoTime() - snapshot.validUntilNanos() < 0;
    }

    @PreDestroy
    public void destroy() {
        stopAll();
        leaseRenewalExecutor.shutdownNow();
    }

    private record RuntimeCredentialSnapshot(DualHedgeRuntime runtime, Long credentialId,
                                             Long credentialRuntimeVersion) {
    }

    private static final class DualHedgeRuntime {
        private final QuantStrategyInstance instance;
        private volatile QuantStrategy strategy;
        private volatile QuantStrategySymbol strategySymbol;
        private volatile QuantCredential credential;
        private final QuantSymbol symbol;
        private volatile StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot;
        private volatile AutoCloseable subscription;
        private volatile AutoCloseable userSubscription;
        private final AtomicBoolean leaseRenewing = new AtomicBoolean();
        private final ReentrantLock leaseOperationLock = new ReentrantLock();
        private final ReentrantLock eventProcessingLock = new ReentrantLock();
        private final AtomicBoolean stopRequested = new AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicLong telemetrySequence = new java.util.concurrent.atomic.AtomicLong();
        private volatile boolean marketStreamReady;
        private volatile String marketStreamStatus = "CONNECTING";
        private volatile long nextDisplayDiagnosticLogAt;
        private volatile Map<String, Object> params;
        private final NavigableMap<Instant, ExchangeGateway.Kline> klineHistory = new TreeMap<>();
        private volatile DualHedgeSlopeSignalEvaluator.Signal pendingSignal;
        private volatile Instant pendingSignalEventTime;
        private volatile Instant pendingSignalReceivedAt;
        private volatile Instant lastSignalHandledKlineOpenTime;
        private volatile Instant blockedSignalKlineOpenTime;
        private volatile long nextBlockingRoundRecheckAt;
        private volatile long nextSignalPersistLogAt;
        private volatile boolean closed;

        private DualHedgeRuntime(QuantStrategyInstance instance, QuantStrategy strategy, QuantStrategySymbol strategySymbol,
                                 QuantCredential credential, QuantSymbol symbol,
                                 StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot, Map<String, Object> params) {
            this.instance = instance;
            this.strategy = strategy;
            this.strategySymbol = strategySymbol;
            this.credential = credential;
            this.symbol = symbol;
            this.leaseSnapshot = leaseSnapshot;
            this.params = params;
        }

        private void clearPendingSignal() {
            pendingSignal = null;
            pendingSignalEventTime = null;
            pendingSignalReceivedAt = null;
        }

        private synchronized void rememberKline(ExchangeGateway.Kline kline) {
            if (kline == null || kline.openTime() == null) {
                return;
            }
            klineHistory.put(kline.openTime(), kline);
            while (klineHistory.size() > 8) {
                klineHistory.pollFirstEntry();
            }
        }

        private synchronized BigDecimal referenceOpenPrice(ExchangeGateway.Kline kline) {
            return DualHedgeRuntimeService.referenceOpenPrice(klineHistory, kline);
        }

        private synchronized BigDecimal displayReferenceOpenPrice() {
            return DualHedgeRuntimeService.displayReferenceOpenPrice(klineHistory);
        }

        private synchronized BigDecimal liveReferenceOpenPrice(Instant currentKlineOpenTime) {
            return DualHedgeRuntimeService.liveReferenceOpenPrice(klineHistory, currentKlineOpenTime);
        }

        private synchronized int klineHistorySize() {
            return klineHistory.size();
        }

        private boolean matches(QuantCredential credential, String symbol, String interval) {
            return !closed && Objects.equals(this.credential.getId(), credential.getId())
                && Objects.equals(this.credential.getCredentialRuntimeVersion(), credential.getCredentialRuntimeVersion())
                && this.symbol.getSymbol().equalsIgnoreCase(symbol)
                && Objects.equals(this.strategySymbol.getIntervalCode(), interval)
                && Objects.equals(this.credential.getRunMode(), credential.getRunMode());
        }
    }
}
