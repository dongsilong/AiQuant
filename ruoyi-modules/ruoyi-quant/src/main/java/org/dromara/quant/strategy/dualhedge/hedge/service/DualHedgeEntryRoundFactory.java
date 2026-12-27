package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.market.AccountBalanceCache;
import org.dromara.quant.market.AccountPositionCache;
import org.dromara.quant.market.MarketEventFreshness;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeTradingAccess;
import org.dromara.quant.strategy.spi.StrategyRuntimeDefinitionSnapshot;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceSnapshot;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.dualhedge.DualHedgeSignalSession;
import org.dromara.quant.strategy.dualhedge.DualHedgeSlopeSignalEvaluator;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 双向策略入场轮次创建；两条腿共享同一权益、行情和参数快照。
 *
 * <p>本服务只保存 SIGNAL_READY 轮次，不派发订单，也不推进执行状态。</p>
 */
@Service
@RequiredArgsConstructor
public class DualHedgeEntryRoundFactory {
    public enum EntryBlock { MARKET_STALE, SNAPSHOT_SKEW, ZERO_QTY, BELOW_MIN_QTY, ABOVE_MAX_QTY, BELOW_MIN_NOTIONAL }

    public static final class EntryBlocked extends IllegalStateException {
        private final EntryBlock reason;
        EntryBlocked(EntryBlock reason, String detail) { super(detail); this.reason = reason; }
        public EntryBlock reason() { return reason; }
    }

    static void requireMarketQuantity(BigDecimal qty, BigDecimal price, BigDecimal min,
                                      BigDecimal max, BigDecimal minNotional) {
        BigDecimal notional = qty.multiply(price);
        EntryBlock reason = qty.signum() <= 0 ? EntryBlock.ZERO_QTY
            : min != null && min.signum() > 0 && qty.compareTo(min) < 0 ? EntryBlock.BELOW_MIN_QTY
            : max != null && max.signum() > 0 && qty.compareTo(max) > 0 ? EntryBlock.ABOVE_MAX_QTY
            : notional.compareTo(minNotional) < 0 ? EntryBlock.BELOW_MIN_NOTIONAL : null;
        if (reason != null) throw new EntryBlocked(reason, "qty=" + qty + " markPrice=" + price
            + " minQty=" + min + " maxQty=" + max + " notional=" + notional + " minNotional=" + minNotional);
    }

    private static final int SNAPSHOT_SCALE = 16;

    private final QuantProperties properties;
    private final AccountBalanceCache balanceCache;
    private final AccountPositionCache positionCache;
    private final StrategyRuntimeTradingAccess tradingAccess;
    private final QuantStrategyHedgeRoundService roundService;
    private final ExchangeGateway gateway;

    public QuantStrategyHedgeRound create(String runMode, StrategyRuntimeDefinitionSnapshot strategy, StrategyRuntimeInstanceSnapshot instance,
                                          QuantStrategySymbol strategySymbol,
                                          RuntimeTradingPreparationSnapshot prepared,
                                          DualHedgeSignalSession.EvaluatedSnapshot evaluatedSnapshot,
                                          long computeEpoch, Map<String, Object> params) {
        return create(runMode, strategy, instance, strategySymbol, prepared, evaluatedSnapshot, computeEpoch, params, null);
    }

    public QuantStrategyHedgeRound create(String runMode, StrategyRuntimeDefinitionSnapshot strategy, StrategyRuntimeInstanceSnapshot instance,
                                          QuantStrategySymbol strategySymbol, RuntimeTradingPreparationSnapshot prepared,
                                          DualHedgeSignalSession.EvaluatedSnapshot evaluatedSnapshot,
                                          long computeEpoch, Map<String, Object> params, Long expiredOriginalId) {
        if (!("LIVE".equalsIgnoreCase(runMode) || "TESTNET".equalsIgnoreCase(runMode))
            || computeEpoch <= 0 || strategy == null || strategy.id() == null
            || !DualHedgeSlopeSignalEvaluator.CODE.equals(strategy.pluginCode())
            || instance == null || instance.id() == null
            || !Objects.equals(strategy.id(), instance.strategyId())
            || instance.credentialId() == null
            || strategySymbol == null || strategySymbol.getId() == null
            || !Objects.equals(strategy.id(), strategySymbol.getStrategyId())
            || !Objects.equals(instance.strategySymbolId(), strategySymbol.getId())
            || prepared == null || evaluatedSnapshot == null) {
            throw new IllegalArgumentException("双向策略轮次缺少有效策略、实例、交易对或信号身份");
        }

        var snapshot = evaluatedSnapshot.snapshot();
        var evaluation = expiredOriginalId == null ? evaluatedSnapshot.evaluation()
            : DualHedgeSlopeSignalEvaluator.evaluateLive(snapshot, params).orElse(null);
        if (snapshot == null || evaluation == null || snapshot.symbol() == null || snapshot.symbol().isBlank()
            || !"15m".equalsIgnoreCase(snapshot.interval()) || snapshot.klineOpenTime() == null
            || snapshot.markPrice() == null || snapshot.markPrice().signum() <= 0
            || snapshot.klineOpenPrice() == null || snapshot.klineOpenPrice().signum() <= 0
            || snapshot.markEventTime() == null || snapshot.markReceivedAt() == null
            || snapshot.replay() || snapshot.stale()
            || snapshot.markEventTime().isBefore(snapshot.klineOpenTime())
            || !snapshot.markEventTime().isBefore(snapshot.klineOpenTime().plusSeconds(15 * 60L))
            || evaluation.currentPrice() == null || evaluation.referenceOpenPrice() == null
            || !evaluation.entryApproved()
            || !Objects.equals(snapshot.klineOpenTime(), evaluation.klineOpenTime())
            || snapshot.markPrice().compareTo(evaluation.currentPrice()) != 0
            || snapshot.klineOpenPrice().compareTo(evaluation.referenceOpenPrice()) != 0) {
            throw new IllegalArgumentException("双向策略入场信号未通过同一份有效15m行情快照核验");
        }
        requireFreshMarketSnapshot(snapshot, runMode);

        if (prepared.positionMode() == null || !prepared.positionMode().hedgeMode()
            || prepared.rule() == null || !symbolMatches(prepared.rule().symbol(), snapshot.symbol())
            || prepared.rule().minNotional() == null || prepared.rule().minNotional().signum() <= 0
            || !validMarginMode(strategySymbol.getMarginMode())) {
            throw new IllegalStateException("双向策略交易模式或交易规则无效，拒绝创建入场轮次");
        }
        tradingAccess.requireCurrentPreparationForRuntime(instance.credentialId(), snapshot.symbol(), prepared);
        AccountBalanceCache.SnapshotView balanceView = balanceCache.requireSnapshotView(instance.credentialId());
        AccountPositionCache.SnapshotView positionView = positionCache.requireSnapshotView(instance.credentialId());
        var balance = balanceView.snapshot();
        if (balance == null || !Objects.equals(balance.credentialId(), instance.credentialId())
            || !balance.fresh() || balance.equityBalance() == null || balance.equityBalance().signum() <= 0) {
            throw new IllegalStateException("双向策略缺少当前账户可信总权益快照，拒绝创建入场轮次");
        }
        long capturedAtNanos = System.nanoTime();
        long maxSnapshotSkewNanos = balance.expiresAtNanos() - balanceView.snapshotAtNanos();
        long snapshotSkewNanos = Math.abs(balanceView.snapshotAtNanos() - positionView.snapshotAtNanos());
        if (balanceView.snapshotAtNanos() > capturedAtNanos || positionView.snapshotAtNanos() > capturedAtNanos
            || maxSnapshotSkewNanos <= 0L || snapshotSkewNanos > maxSnapshotSkewNanos) {
            throw new EntryBlocked(EntryBlock.SNAPSHOT_SKEW, "snapshotSkewMs="
                + TimeUnit.NANOSECONDS.toMillis(snapshotSkewNanos) + " maxSkewMs="
                + TimeUnit.NANOSECONDS.toMillis(maxSnapshotSkewNanos));
        }
        long expiresAtNanos = Math.min(balance.expiresAtNanos(), Math.min(
            positionView.snapshotAtNanos() + TimeUnit.SECONDS.toNanos(90), prepared.expiresAtNanos()));
        if (capturedAtNanos >= expiresAtNanos) {
            throw new IllegalStateException("双向策略共同入场准备上下文已过期，拒绝创建入场轮次");
        }
        EntryContext entryContext = new EntryContext(balanceView, positionView, prepared, snapshot,
            capturedAtNanos, expiresAtNanos);

        Integer leverage = strategySymbol.getLeverage() == null
            ? strategy.defaultLeverage() : strategySymbol.getLeverage();
        if (leverage == null || leverage <= 0) {
            throw new IllegalArgumentException("双向策略杠杆必须配置为正整数");
        }
        BigDecimal marginRatio = DualHedgeSlopeSignalEvaluator.marginRatio(params);
        BigDecimal equity = balance.equityBalance().setScale(SNAPSHOT_SCALE, RoundingMode.HALF_UP);
        BigDecimal marginPerLeg = equity.multiply(marginRatio).setScale(SNAPSHOT_SCALE, RoundingMode.HALF_UP);
        BigDecimal notionalPerLeg = marginPerLeg.multiply(BigDecimal.valueOf(leverage))
            .setScale(SNAPSHOT_SCALE, RoundingMode.HALF_UP);
        String symbol = snapshot.symbol().trim().toUpperCase(java.util.Locale.ROOT);
        LocalDateTime klineOpenTime = LocalDateTime.ofInstant(snapshot.klineOpenTime(), ZoneOffset.UTC);
        String identity = instance.id() + ":" + instance.credentialId() + ":" + symbol + ":" + snapshot.klineOpenTime();
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        QuantStrategyHedgeRoundService.assignSignalKeys(round, identity);
        round.setStrategyId(strategy.id());
        round.setInstanceId(instance.id());
        round.setCredentialId(instance.credentialId());
        round.setSymbol(symbol);
        round.setEntryKlineOpenTime(klineOpenTime);
        round.setEntryAngleDegrees(evaluation.angleDegrees());
        round.setEntryEquitySnapshot(equity);
        round.setMarginRatio(marginRatio);
        round.setLeverage(leverage);
        round.setTargetMarginPerLeg(marginPerLeg);
        round.setTargetNotionalPerLeg(notionalPerLeg);
        BigDecimal marketStep = prepared.rule().marketStepSize();
        if (marketStep == null || marketStep.signum() <= 0) {
            throw new IllegalStateException("双向策略市价数量步进缺失或无效，拒绝创建入场轮次");
        }
        BigDecimal legQuantity = notionalPerLeg.divide(snapshot.markPrice().multiply(marketStep), 0, RoundingMode.DOWN)
            .multiply(marketStep);
        requireMarketQuantity(legQuantity, snapshot.markPrice(), prepared.rule().marketMinQuantity(),
            prepared.rule().marketMaxQuantity(), prepared.rule().minNotional());
        Map<String, Object> snapshotParams = new LinkedHashMap<>(params == null ? Map.of() : params);
        Map<String, Object> executionSnapshot = new LinkedHashMap<>(Map.of(
            "marginMode", normalizedMarginMode(strategySymbol.getMarginMode()),
            "marketQuantityStep", marketStep,
            "marketMinQuantity", prepared.rule().marketMinQuantity() == null ? BigDecimal.ZERO : prepared.rule().marketMinQuantity(),
            "marketMaxQuantity", prepared.rule().marketMaxQuantity() == null ? BigDecimal.ZERO : prepared.rule().marketMaxQuantity(),
            "minNotional", prepared.rule().minNotional(),
            "quantityPerLeg", legQuantity,
            "computeEpoch", computeEpoch));
        DualHedgeFirstProfitPolicy.freeze(executionSnapshot, prepared.rule());
        DualHedgeWholeLegHardStopPolicy.freeze(executionSnapshot, runMode, properties.getProtection().isTestnetWholeLegHardStopEnabled());
        snapshotParams.put("_executionSnapshot", executionSnapshot);
        try {
            round.setStrategyParamsSnapshot(QuantJsonMapper.writeMap(snapshotParams));
        } catch (Exception ex) {
            throw new IllegalStateException("双向策略参数快照序列化失败，拒绝创建入场轮次", ex);
        }
        round.setReferencePrice(snapshot.markPrice());
        round.setSignalEventTime(LocalDateTime.ofInstant(snapshot.markEventTime(), ZoneOffset.UTC));

        if (System.nanoTime() >= entryContext.expiresAtNanos()) {
            throw new IllegalStateException("双向策略创建入场轮次期间共同准备上下文过期，拒绝保存轮次");
        }
        tradingAccess.requireCurrentPreparationForRuntime(instance.credentialId(), snapshot.symbol(), prepared);
        AccountBalanceCache.SnapshotView latestBalance = balanceCache.requireSnapshotView(instance.credentialId());
        AccountPositionCache.SnapshotView latestPositions = positionCache.requireSnapshotView(instance.credentialId());
        if (latestBalance.snapshot() != entryContext.balanceView().snapshot()
            || latestBalance.revision() != entryContext.balanceView().revision()
            || latestBalance.generation() != entryContext.balanceView().generation()
            || latestBalance.snapshotAtNanos() != entryContext.balanceView().snapshotAtNanos()
            || !latestPositions.positions().equals(entryContext.positionView().positions())
            || latestPositions.revision() != entryContext.positionView().revision()
            || latestPositions.generation() != entryContext.positionView().generation()
            || latestPositions.snapshotAtNanos() != entryContext.positionView().snapshotAtNanos()) {
            throw new IllegalStateException("双向策略创建入场轮次期间账户余额或持仓快照发生变化，拒绝保存轮次");
        }
        requireFreshMarketSnapshot(snapshot, runMode);
        if (expiredOriginalId == null) return roundService.createNewSignal(round);
        return roundService.createAfterUnsentExpiry(expiredOriginalId, round, snapshot.markReceivedAt(), () ->
            System.nanoTime() < entryContext.expiresAtNanos() && marketFreshnessFailure(snapshot, runMode, true) == null);

    }

    private void requireFreshMarketSnapshot(DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot, String runMode) {
        String failure = marketFreshnessFailure(snapshot, runMode, false);
        if (failure != null) throw new EntryBlocked(EntryBlock.MARKET_STALE, failure);
    }

    private String marketFreshnessFailure(DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot, String runMode,
                                          boolean requireCurrentCandle) {
        java.time.Instant now = java.time.Instant.now();
        // Exchange event/candle time is calibrated per environment; local receive age keeps its own clock.
        java.time.Instant exchangeNow = now.plusMillis(gateway.exchangeTimeOffsetMillis(runMode));
        String rejection = MarketEventFreshness.rejectionReason(snapshot.markEventTime(), snapshot.markReceivedAt(),
            now, exchangeNow, properties.getMarket().getMaxEventAgeMillis());
        if (rejection != null) return rejection;
        return requireCurrentCandle && !exchangeNow.isBefore(snapshot.klineOpenTime().plusSeconds(900))
            ? "KLINE_EXPIRED" : null;
    }

    private static String normalizedMarginMode(String mode) {
        return "CROSS".equalsIgnoreCase(mode.trim()) ? "CROSSED" : mode.trim().toUpperCase(java.util.Locale.ROOT);
    }

    private static boolean validMarginMode(String mode) {
        return mode != null && ("ISOLATED".equalsIgnoreCase(mode.trim())
            || "CROSSED".equalsIgnoreCase(mode.trim()) || "CROSS".equalsIgnoreCase(mode.trim()));
    }

    private static boolean symbolMatches(String first, String second) {
        return first != null && second != null && first.trim().equalsIgnoreCase(second.trim());
    }

    private record EntryContext(AccountBalanceCache.SnapshotView balanceView,
                                 AccountPositionCache.SnapshotView positionView,
                                 RuntimeTradingPreparationSnapshot prepared,
                                 DualHedgeSlopeSignalEvaluator.MarketSnapshot marketSnapshot,
                                 long capturedAtNanos, long expiresAtNanos) {
    }
}
