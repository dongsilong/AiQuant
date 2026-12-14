package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.market.AccountBalanceCache;
import org.dromara.quant.market.AccountPositionCache;
import org.dromara.quant.market.MarketEventFreshness;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeTradingAccess;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.dualhedge.DualHedgeSignalSession;
import org.dromara.quant.strategy.dualhedge.DualHedgeSlopeSignalEvaluator;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 双向策略入场轮次创建；两条腿共享同一权益、行情和参数快照。
 *
 * <p>本服务只保存 SIGNAL_READY 轮次，不派发订单，也不推进执行状态。</p>
 */
@Service
@RequiredArgsConstructor
public class DualHedgeEntryRoundFactory {
    private static final int SNAPSHOT_SCALE = 16;

    private final QuantProperties properties;
    private final AccountBalanceCache balanceCache;
    private final AccountPositionCache positionCache;
    private final StrategyRuntimeTradingAccess tradingAccess;
    private final QuantStrategyHedgeRoundService roundService;

    public QuantStrategyHedgeRound create(QuantStrategy strategy, QuantStrategyInstance instance,
                                          QuantStrategySymbol strategySymbol,
                                          RuntimeTradingPreparationSnapshot prepared,
                                          DualHedgeSignalSession.EvaluatedSnapshot evaluatedSnapshot,
                                          long computeEpoch, Map<String, Object> params) {
        if (computeEpoch <= 0 || strategy == null || strategy.getId() == null
            || !DualHedgeSlopeSignalEvaluator.CODE.equals(strategy.getPluginCode())
            || instance == null || instance.getId() == null
            || !Objects.equals(strategy.getId(), instance.getStrategyId())
            || instance.getCredentialId() == null
            || strategySymbol == null || strategySymbol.getId() == null
            || !Objects.equals(strategy.getId(), strategySymbol.getStrategyId())
            || !Objects.equals(instance.getStrategySymbolId(), strategySymbol.getId())
            || prepared == null || evaluatedSnapshot == null) {
            throw new IllegalArgumentException("双向策略轮次缺少有效策略、实例、交易对或信号身份");
        }

        var snapshot = evaluatedSnapshot.snapshot();
        var evaluation = evaluatedSnapshot.evaluation();
        if (snapshot == null || evaluation == null || snapshot.symbol() == null || snapshot.symbol().isBlank()
            || !"15m".equalsIgnoreCase(snapshot.interval()) || snapshot.klineOpenTime() == null
            || snapshot.markPrice() == null || snapshot.markPrice().signum() <= 0
            || snapshot.klineOpenPrice() == null || snapshot.klineOpenPrice().signum() <= 0
            || snapshot.markEventTime() == null || snapshot.markReceivedAt() == null
            || snapshot.replay() || snapshot.stale()
            || snapshot.markEventTime().isBefore(snapshot.klineOpenTime())
            || !snapshot.markEventTime().isBefore(snapshot.klineOpenTime().plusSeconds(15 * 60L))
            || !isMarketSnapshotFresh(snapshot)
            || evaluation.currentPrice() == null || evaluation.referenceOpenPrice() == null
            || !evaluation.entryApproved()
            || !Objects.equals(snapshot.klineOpenTime(), evaluation.klineOpenTime())
            || snapshot.markPrice().compareTo(evaluation.currentPrice()) != 0
            || snapshot.klineOpenPrice().compareTo(evaluation.referenceOpenPrice()) != 0) {
            throw new IllegalArgumentException("双向策略入场信号未通过同一份有效15m行情快照核验");
        }

        if (prepared.positionMode() == null || !prepared.positionMode().hedgeMode()
            || prepared.rule() == null || !symbolMatches(prepared.rule().symbol(), snapshot.symbol())
            || prepared.rule().minNotional() == null || prepared.rule().minNotional().signum() <= 0
            || !validMarginMode(strategySymbol.getMarginMode())) {
            throw new IllegalStateException("双向策略交易模式或交易规则无效，拒绝创建入场轮次");
        }
        tradingAccess.requireCurrentPreparationForRuntime(instance.getCredentialId(), snapshot.symbol(), prepared);
        AccountBalanceCache.SnapshotView balanceView = balanceCache.requireSnapshotView(instance.getCredentialId());
        AccountPositionCache.SnapshotView positionView = positionCache.requireSnapshotView(instance.getCredentialId());
        var balance = balanceView.snapshot();
        if (balance == null || !Objects.equals(balance.credentialId(), instance.getCredentialId())
            || !balance.fresh() || balance.equityBalance() == null || balance.equityBalance().signum() <= 0) {
            throw new IllegalStateException("双向策略缺少当前账户可信总权益快照，拒绝创建入场轮次");
        }
        long capturedAtNanos = System.nanoTime();
        long maxSnapshotSkewNanos = balance.expiresAtNanos() - balanceView.snapshotAtNanos();
        long snapshotSkewNanos = Math.abs(balanceView.snapshotAtNanos() - positionView.snapshotAtNanos());
        if (balanceView.snapshotAtNanos() > capturedAtNanos || positionView.snapshotAtNanos() > capturedAtNanos
            || maxSnapshotSkewNanos <= 0L || snapshotSkewNanos > maxSnapshotSkewNanos) {
            throw new IllegalStateException("双向策略余额与持仓快照采样时间偏差超过余额快照有效窗口，拒绝创建入场轮次");
        }
        long expiresAtNanos = Math.min(balance.expiresAtNanos(), Math.min(
            positionView.snapshotAtNanos() + TimeUnit.SECONDS.toNanos(90), prepared.expiresAtNanos()));
        if (capturedAtNanos >= expiresAtNanos) {
            throw new IllegalStateException("双向策略共同入场准备上下文已过期，拒绝创建入场轮次");
        }
        EntryContext entryContext = new EntryContext(balanceView, positionView, prepared, snapshot,
            capturedAtNanos, expiresAtNanos);

        Integer leverage = strategySymbol.getLeverage() == null
            ? strategy.getDefaultLeverage() : strategySymbol.getLeverage();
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
        String identity = instance.getId() + ":" + instance.getCredentialId() + ":" + symbol + ":" + snapshot.klineOpenTime();
        String roundKey = UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString();
        String longIdempotencyKey = "DHL" + UUID.nameUUIDFromBytes(
            (roundKey + ":LONG:OPEN").getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
        String shortIdempotencyKey = "DHS" + UUID.nameUUIDFromBytes(
            (roundKey + ":SHORT:OPEN").getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");

        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setHedgeRoundKey(roundKey);
        round.setLongIdempotencyKey(longIdempotencyKey);
        round.setShortIdempotencyKey(shortIdempotencyKey);
        round.setLongClientOrderId(longIdempotencyKey);
        round.setShortClientOrderId(shortIdempotencyKey);
        round.setStrategyId(strategy.getId());
        round.setInstanceId(instance.getId());
        round.setCredentialId(instance.getCredentialId());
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
        if (legQuantity.signum() <= 0
            || (prepared.rule().marketMinQuantity() != null && prepared.rule().marketMinQuantity().signum() > 0
                && legQuantity.compareTo(prepared.rule().marketMinQuantity()) < 0)
            || (prepared.rule().marketMaxQuantity() != null && prepared.rule().marketMaxQuantity().signum() > 0
                && legQuantity.compareTo(prepared.rule().marketMaxQuantity()) > 0)
            || legQuantity.multiply(snapshot.markPrice()).compareTo(prepared.rule().minNotional()) < 0) {
            throw new IllegalStateException("双向策略按市价数量步进规范化后不满足交易所数量或最小名义金额规则");
        }
        Map<String, Object> snapshotParams = new LinkedHashMap<>(params == null ? Map.of() : params);
        snapshotParams.put("_executionSnapshot", Map.of(
            "marginMode", normalizedMarginMode(strategySymbol.getMarginMode()),
            "marketQuantityStep", marketStep,
            "marketMinQuantity", prepared.rule().marketMinQuantity() == null ? BigDecimal.ZERO : prepared.rule().marketMinQuantity(),
            "marketMaxQuantity", prepared.rule().marketMaxQuantity() == null ? BigDecimal.ZERO : prepared.rule().marketMaxQuantity(),
            "minNotional", prepared.rule().minNotional(),
            "quantityPerLeg", legQuantity,
            "computeEpoch", computeEpoch));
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
        tradingAccess.requireCurrentPreparationForRuntime(instance.getCredentialId(), snapshot.symbol(), prepared);
        AccountBalanceCache.SnapshotView latestBalance = balanceCache.requireSnapshotView(instance.getCredentialId());
        AccountPositionCache.SnapshotView latestPositions = positionCache.requireSnapshotView(instance.getCredentialId());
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
        if (!isMarketSnapshotFresh(snapshot)) {
            throw new IllegalStateException("双向策略创建入场轮次期间MARK行情超过允许年龄，拒绝保存轮次");
        }
        return roundService.create(round);
    }

    private boolean isMarketSnapshotFresh(DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot) {
        java.time.Instant now = java.time.Instant.now();
        return MarketEventFreshness.isFresh(snapshot.markEventTime(), snapshot.markReceivedAt(),
            now, now, properties.getMarket().getMaxEventAgeMillis());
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
