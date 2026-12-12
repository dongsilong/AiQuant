package org.dromara.quant.strategy.dualhedge.runtime.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.execution.TradingPreparationService;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.MarketEventFreshness;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.runtime.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.DualHedgeSlopeSignalEvaluator;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 从持久化信号接管双开订单派发；各节点通过策略运行租约和轮次乐观锁竞争唯一执行权。
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class DualHedgeSignalDispatchService {
    private static final String MARGIN_MODE = "ISOLATED";
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    private final StrategyHedgeRoundService roundService;
    private final StrategyPositionStateService positionStateService;
    private final StrategyHedgeRoundExecutionService executionService;
    private final TradeExecutionApplicationService tradeExecutionService;
    private final TradingPreparationService preparationService;
    private final StrategyRuntimeLeaseService leaseService;
    private final QuantStrategyInstanceMapper instanceMapper;
    private final QuantStrategyMapper strategyMapper;
    private final QuantStrategySymbolMapper strategySymbolMapper;
    private final QuantCredentialMapper credentialMapper;
    private final QuantSymbolMapper symbolMapper;
    private final QuantProperties properties;
    private final MarketStreamHub marketStreamHub;
    private final ExchangeGateway gateway;
    private final ConcurrentHashMap<String, Long> nextLeaseFailureDiagnosticAt = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> nextDispatchWaitDiagnosticAt = new ConcurrentHashMap<>();

    /**
     * 未决双开订单必须持续占有账户交易租约，避免 UNKNOWN/部分成交期间其他策略接管同一交易对。
     */
    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    public void renewPendingExecutionLeases() {
        for (QuantStrategyHedgeRound round : roundService.findPendingRecoveryRounds()) {
            QuantCredential credential = credentialMapper.selectById(round.getCredentialId());
            if (credential == null || credential.getCredentialRuntimeVersion() == null) {
                continue;
            }
            if (!leaseService.acquireOrRenew(round.getInstanceId(), round.getCredentialId(),
                round.getSymbol(), credential.getCredentialRuntimeVersion())) {
                long now = System.currentTimeMillis();
                Long nextLogAt = nextLeaseFailureDiagnosticAt.get(round.getHedgeRoundKey());
                if (nextLogAt == null || now >= nextLogAt) {
                    nextLeaseFailureDiagnosticAt.put(round.getHedgeRoundKey(), now + 60_000L);
                    var activeLeaseOwner = leaseService.inspectActiveLeaseOwner(
                        round.getCredentialId(), round.getSymbol(), round.getInstanceId());
                    String blockerReasons = leaseService.inspectTradeLeaseAcquireBlockers(round.getInstanceId(),
                        round.getCredentialId(), round.getSymbol(), credential.getCredentialRuntimeVersion());
                    log.error("双开未决轮次未取得账户交易租约，继续保持订单恢复阻断 hedgeRoundKey={} instanceId={} credentialId={} symbol={} status={} credentialRuntimeVersion={} activeTradeLeaseOwner={} blockerReasons={} nextDiagnosticAfterSeconds=60",
                        round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId(), round.getSymbol(),
                        round.getStatus(), credential.getCredentialRuntimeVersion(), activeLeaseOwner, blockerReasons);
                }
            } else {
                nextLeaseFailureDiagnosticAt.remove(round.getHedgeRoundKey());
            }
        }
    }

    /**
     * 扫描持久化的待执行信号；节点故障后可由仍持有运行租约的节点继续接管。
     */
    @Scheduled(fixedDelay = 1000, initialDelay = 1000)
    public void dispatchReadySignals() {
        Instant scanStartedAt = Instant.now();
        List<QuantStrategyHedgeRound> readyRounds = roundService.findSignalReady();
        for (QuantStrategyHedgeRound round : readyRounds) {
            Instant dispatchStartedAt = Instant.now();
            long scanQueueDelayMillis = Math.max(0L, Duration.between(scanStartedAt, dispatchStartedAt).toMillis());
            try {
                dispatchSignal(round);
            } catch (RuntimeException ex) {
                log.warn("双开信号自动派发暂未完成 hedgeRoundKey={} instanceId={} symbol={}",
                    round.getHedgeRoundKey(), round.getInstanceId(), round.getSymbol(), ex);
            } finally {
                long processingMillis = Duration.between(dispatchStartedAt, Instant.now()).toMillis();
                if (scanQueueDelayMillis >= 1_000L || processingMillis >= 1_000L) {
                    long signalAgeMillis = round.getSignalEventTime() == null ? -1L
                        : Math.max(0L, Duration.between(round.getSignalEventTime().atZone(BUSINESS_ZONE).toInstant(),
                            Instant.now()).toMillis());
                    log.warn("双开信号扫描处理耗时偏高 hedgeRoundKey={} symbol={} signalEventTime={} createdAt={} scanStartedAt={} scanQueueDelayMillis={} signalAgeMillis={} processingMillis={} scanElapsedMillis={} status={}",
                        round.getHedgeRoundKey(), round.getSymbol(), round.getSignalEventTime(), round.getCreatedAt(),
                        scanStartedAt, scanQueueDelayMillis, signalAgeMillis, processingMillis,
                        Duration.between(scanStartedAt, Instant.now()).toMillis(), round.getStatus());
                }
            }
        }
    }

    private static boolean hasUnresolvedPositionState(QuantStrategyPositionState state) {
        return state != null && (!"CLOSED".equals(state.getStatus())
            || state.getPositionQty() == null || state.getPositionQty().signum() > 0
            || state.getPendingAction() != null
            || Boolean.TRUE.equals(state.getRecoveryRequired())
            || Boolean.TRUE.equals(state.getUnsafeRecovery()));
    }

    private void logDispatchWait(QuantStrategyHedgeRound round, String reason, String detail) {
        long now = System.currentTimeMillis();
        Long nextLogAt = nextDispatchWaitDiagnosticAt.get(round.getHedgeRoundKey());
        if (nextLogAt == null || now >= nextLogAt) {
            nextDispatchWaitDiagnosticAt.put(round.getHedgeRoundKey(), now + 60_000L);
            log.warn("双开信号等待派发前置条件 hedgeRoundKey={} instanceId={} credentialId={} symbol={} waitReason={} detail={} roundStatus={} signalEventTime={}",
                round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId(), round.getSymbol(),
                reason, detail, round.getStatus(), round.getSignalEventTime());
        }
    }

    void dispatchSignal(QuantStrategyHedgeRound round) {
        if (round == null || !StrategyHedgeRoundService.STATUS_SIGNAL_READY.equals(round.getStatus())) {
            return;
        }
        if (round.getSignalEventTime() == null) {
            roundService.abortSignalReady(round);
            return;
        }
        Instant signalTime = round.getSignalEventTime().atZone(BUSINESS_ZONE).toInstant();
        Instant dispatchEventTime = signalTime;

        QuantStrategyInstance instance = instanceMapper.selectById(round.getInstanceId());
        QuantStrategy strategy = strategyMapper.selectById(round.getStrategyId());
        QuantStrategySymbol binding = instance == null ? null : strategySymbolMapper.selectById(instance.getStrategySymbolId());
        QuantSymbol symbol = binding == null ? null : symbolMapper.selectById(binding.getSymbolId());
        QuantCredential credential = credentialMapper.selectById(round.getCredentialId());
        if (instance == null || !"RUNNING".equals(instance.getStatus())
            || !round.getInstanceId().equals(instance.getId())
            || !round.getStrategyId().equals(instance.getStrategyId())
            || !round.getCredentialId().equals(instance.getCredentialId())
            || strategy == null || !"1".equals(strategy.getStatus())
            || !DualHedgeSlopeSignalEvaluator.CODE.equals(strategy.getPluginCode())
            || binding == null || !round.getStrategyId().equals(binding.getStrategyId())
            || !"0".equals(binding.getStatus()) || Boolean.FALSE.equals(binding.getRuntimeEnabled())
            || !"15m".equalsIgnoreCase(binding.getIntervalCode())
            || symbol == null || !"0".equals(symbol.getStatus()) || symbol.getSymbol() == null
            || !round.getSymbol().equalsIgnoreCase(symbol.getSymbol())
            || credential == null || !"0".equals(credential.getStatus())
            || "PAPER".equalsIgnoreCase(credential.getRunMode())
            || credential.getCredentialRuntimeVersion() == null) {
            roundService.abortSignalReady(round);
            log.warn("双开信号对应的实例、账户或交易对配置已失效，取消未派发信号 hedgeRoundKey={} instanceId={} credentialId={}",
                round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId());
            return;
        }

        String configuredMarginMode = binding.getMarginMode() == null
            ? strategy.getDefaultMarginMode() : binding.getMarginMode();
        if (configuredMarginMode != null && !MARGIN_MODE.equalsIgnoreCase(configuredMarginMode)) {
            roundService.abortSignalReady(round);
            log.warn("双开策略要求逐仓模式，配置不一致，取消未派发信号 hedgeRoundKey={} configuredMarginMode={}",
                round.getHedgeRoundKey(), configuredMarginMode);
            return;
        }

        Integer configuredLeverage = binding.getLeverage() == null
            ? strategy.getDefaultLeverage() : binding.getLeverage();
        if (configuredLeverage == null || !configuredLeverage.equals(round.getLeverage())) {
            roundService.abortSignalReady(round);
            log.warn("双开信号的杠杆配置已变化，取消旧信号 hedgeRoundKey={} signalLeverage={} configuredLeverage={}",
                round.getHedgeRoundKey(), round.getLeverage(), configuredLeverage);
            return;
        }

        try {
            leaseService.requireCurrentComputeOwner(round.getInstanceId(), round.getStrategyId(), round.getCredentialId(),
                round.getSymbol(), credential.getCredentialRuntimeVersion());
        } catch (RuntimeException ex) {
            logDispatchWait(round, "COMPUTE_LEASE_NOT_OWNED", ex.getMessage());
            return;
        }
        if (!leaseService.acquireOrRenew(round.getInstanceId(), round.getCredentialId(),
            round.getSymbol(), credential.getCredentialRuntimeVersion())) {
            logDispatchWait(round, "TRADE_LEASE_NOT_ACQUIRED", "交易对当前由其他持仓或策略占用");
            return;
        }
        boolean openingClaimed = false;
        try {
            try {
                leaseService.requireCurrentOwner(round.getInstanceId(), round.getCredentialId(),
                    round.getSymbol(), credential.getCredentialRuntimeVersion());
            } catch (RuntimeException ex) {
                logDispatchWait(round, "TRADE_LEASE_OWNERSHIP_NOT_CONFIRMED", ex.getMessage());
                return;
            }

            if (!"PAPER".equalsIgnoreCase(credential.getRunMode())) {
                tradeExecutionService.prepareOpenForRuntime(round.getCredentialId(), round.getSymbol(),
                    round.getLeverage(), MARGIN_MODE);
                TradingPreparationService.Prepared prepared;
                try {
                    prepared = preparationService.requireReady(round.getCredentialId(), round.getSymbol(),
                        round.getLeverage(), MARGIN_MODE);
                } catch (RuntimeException ex) {
                    logDispatchWait(round, "TRADING_PREPARATION_NOT_READY",
                        ex.getClass().getSimpleName() + ": " + ex.getMessage());
                    return;
                }
                if (prepared == null || prepared.positionMode() == null) {
                    logDispatchWait(round, "POSITION_MODE_SNAPSHOT_MISSING", "交易准备尚未返回持仓模式快照");
                    return;
                }
                if (!prepared.positionMode().hedgeMode()) {
                    roundService.abortSignalReady(round);
                    log.error("双开策略要求 Binance HEDGE 双向持仓模式，账户当前不是双向模式，信号已取消 hedgeRoundKey={} credentialId={} symbol={}",
                        round.getHedgeRoundKey(), round.getCredentialId(), round.getSymbol());
                    return;
                }
            }

            Instant localNow = Instant.now();
            Instant exchangeNow = localNow.plusMillis(gateway.exchangeTimeOffsetMillis(credential.getRunMode()));
            long signalAgeMillis = Duration.between(signalTime, exchangeNow).toMillis();
            boolean signalExpired = signalAgeMillis > properties.getMarket().getMaxEventAgeMillis();
            if (signalExpired) {
                Instant entryKlineOpenTime = round.getEntryKlineOpenTime() == null ? null
                    : round.getEntryKlineOpenTime().atZone(BUSINESS_ZONE).toInstant();
                MarketStreamHub.ProtectionPriceSnapshot latestPrice = marketStreamHub.protectionPriceAt(
                    credential.getRunMode(), round.getSymbol(), exchangeNow);
                Instant markTime = latestPrice == null ? null : latestPrice.markPriceTime();
                Instant currentPeriodOpen = Instant.ofEpochSecond(Math.floorDiv(exchangeNow.getEpochSecond(), 900L) * 900L);
                if (entryKlineOpenTime == null || round.getReferenceOpenPrice() == null
                    || round.getReferenceOpenPrice().signum() <= 0
                    || !entryKlineOpenTime.equals(currentPeriodOpen)
                    || latestPrice == null || latestPrice.markPrice() == null
                    || !MarketEventFreshness.isExchangeTimeFresh(markTime, exchangeNow,
                        properties.getMarket().getMaxEventAgeMillis())
                    || markTime == null
                    || !Instant.ofEpochSecond(Math.floorDiv(markTime.getEpochSecond(), 900L) * 900L)
                        .equals(entryKlineOpenTime)) {
                    roundService.abortSignalReady(round);
                    log.warn("双开超龄信号无法通过最新MARK行情复核，取消派发 hedgeRoundKey={} signalAgeMillis={} entryKlineOpenTime={} currentPeriodOpen={} markTime={} markPrice={}",
                        round.getHedgeRoundKey(), signalAgeMillis, entryKlineOpenTime, currentPeriodOpen,
                        markTime, latestPrice == null ? null : latestPrice.markPrice());
                    return;
                }
                Map<String, Object> signalParams;
                try {
                    signalParams = QuantJsonMapper.readMap(round.getStrategyParamsSnapshot());
                } catch (Exception ex) {
                    roundService.abortSignalReady(round);
                    log.error("双开超龄信号参数快照无法解析，取消派发 hedgeRoundKey={}",
                        round.getHedgeRoundKey(), ex);
                    return;
                }
                DualHedgeSlopeSignalEvaluator.LiveEvaluation evaluation =
                    DualHedgeSlopeSignalEvaluator.evaluateLive("15m", entryKlineOpenTime,
                        latestPrice.markPrice(), round.getReferenceOpenPrice(), signalParams).orElse(null);
                if (evaluation == null || !evaluation.entryApproved()) {
                    roundService.abortSignalReady(round);
                    log.warn("双开超龄信号最新MARK斜率未达到开仓阈值，取消派发 hedgeRoundKey={} latestMarkPrice={} referenceOpenPrice={} latestAngleDegrees={} thresholdDegrees={}",
                        round.getHedgeRoundKey(), latestPrice.markPrice(), round.getReferenceOpenPrice(),
                        evaluation == null ? null : evaluation.angleDegrees(),
                        evaluation == null ? null : evaluation.entryThresholdDegrees());
                    return;
                }
                round.setReferencePrice(latestPrice.markPrice());
                roundService.save(round);
                dispatchEventTime = markTime;
                log.info("双开超龄信号通过最新MARK斜率复核，继续交易准备与派发 hedgeRoundKey={} signalAgeMillis={} markTime={} markPrice={} referenceOpenPrice={} refreshedAngleDegrees={} thresholdDegrees={}",
                    round.getHedgeRoundKey(), signalAgeMillis, markTime, latestPrice.markPrice(),
                    round.getReferenceOpenPrice(), evaluation.angleDegrees(), evaluation.entryThresholdDegrees());
            }

            try {
                leaseService.requireCurrentComputeOwner(round.getInstanceId(), round.getStrategyId(),
                    round.getCredentialId(), round.getSymbol(), credential.getCredentialRuntimeVersion());
            } catch (RuntimeException ex) {
                logDispatchWait(round, "COMPUTE_LEASE_LOST_DURING_PREPARATION", ex.getMessage());
                return;
            }

            QuantStrategyPositionState longState = positionStateService.findByInstanceAndLeg(round.getInstanceId(), "LONG");
            QuantStrategyPositionState shortState = positionStateService.findByInstanceAndLeg(round.getInstanceId(), "SHORT");
            if (hasUnresolvedPositionState(longState) || hasUnresolvedPositionState(shortState)) {
                logDispatchWait(round, "POSITION_STATE_RECOVERY_PENDING",
                    "旧持仓周期尚未完成平仓、保护清理或恢复封锁");
                return;
            }

            if (!roundService.tryBeginOpening(round)) {
                log.warn("双开信号未能取得轮次执行权，等待后续恢复或其他节点接管 hedgeRoundKey={} instanceId={} credentialId={} symbol={} roundStatus={} version={} longLegStatus={} shortLegStatus={}",
                    round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId(), round.getSymbol(),
                    round.getStatus(), round.getVersion(), round.getLongLegStatus(), round.getShortLegStatus());
                return;
            }
            openingClaimed = true;
            nextDispatchWaitDiagnosticAt.remove(round.getHedgeRoundKey());
            StrategyHedgeRoundExecutionService.DispatchResult result = executionService.dispatchOpening(
                round, round.getReferencePrice(), dispatchEventTime, credential.getCredentialRuntimeVersion());
            log.info("双开信号自动派发完成 hedgeRoundKey={} symbol={} status={} message={}",
                round.getHedgeRoundKey(), round.getSymbol(), result.status(), result.message());
        } finally {
            if (!openingClaimed) {
                leaseService.release(round.getInstanceId(), round.getCredentialId(), round.getSymbol());
            }
        }
    }
}
