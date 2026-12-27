package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.exchange.ExchangeGateway;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * 双向斜率策略的纯信号计算器，不访问账户、订单、数据库或交易所。
 */
public final class DualHedgeSlopeSignalEvaluator {
    public static final String CODE = "dual_hedge_slope";
    public static final BigDecimal DEFAULT_ENTRY_ANGLE_DEGREES = new BigDecimal("45");
    public static final BigDecimal DEFAULT_MARGIN_RATIO = new BigDecimal("0.10");

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private DualHedgeSlopeSignalEvaluator() {
    }

    public static Optional<LiveEvaluation> evaluateLive(String interval, Instant klineOpenTime,
                                                        BigDecimal currentPrice, BigDecimal referenceOpenPrice,
                                                        Map<String, Object> params) {
        if (!"15m".equalsIgnoreCase(interval) || klineOpenTime == null
            || currentPrice == null || currentPrice.signum() <= 0
            || referenceOpenPrice == null || referenceOpenPrice.signum() <= 0) {
            return Optional.empty();
        }

        BigDecimal slopePercent = currentPrice.subtract(referenceOpenPrice)
            .multiply(HUNDRED).divide(referenceOpenPrice, 2, RoundingMode.HALF_EVEN);
        double rawDegrees = Math.toDegrees(Math.atan(slopePercent.doubleValue()));
        BigDecimal degrees = BigDecimal.valueOf(rawDegrees).setScale(2, RoundingMode.HALF_UP);
        BigDecimal threshold = entryAngleDegrees(params);
        boolean entryApproved = BigDecimal.valueOf(Math.abs(rawDegrees)).compareTo(threshold) > 0;
        return Optional.of(new LiveEvaluation(klineOpenTime, currentPrice, referenceOpenPrice,
            slopePercent, degrees, threshold, entryApproved));
    }

    /**
     * 使用同一份不可变的15m K线与MARK价格快照计算双腿信号。
     * 快照由行情订阅侧组合；评估器不自行读取行情或拼接不同时间点的数据。
     */
    public static Optional<LiveEvaluation> evaluateLive(MarketSnapshot snapshot, Map<String, Object> params) {
        if (snapshot == null || snapshot.symbol() == null || snapshot.symbol().isBlank()
            || !"15m".equalsIgnoreCase(snapshot.interval())
            || snapshot.klineOpenTime() == null || snapshot.markEventTime() == null
            || snapshot.markReceivedAt() == null || snapshot.markEventTime().isBefore(snapshot.klineOpenTime())
            || !snapshot.markEventTime().isBefore(snapshot.klineOpenTime().plusSeconds(15 * 60L))
            || snapshot.replay() || snapshot.stale()) {
            return Optional.empty();
        }
        return evaluateLive(snapshot.interval(), snapshot.klineOpenTime(),
            snapshot.markPrice(), snapshot.klineOpenPrice(), params);
    }

    public static Optional<DisplayEvaluation> evaluateDisplay(BigDecimal currentPrice,
                                                               BigDecimal referenceOpenPrice,
                                                               Map<String, Object> params) {
        if (currentPrice == null || currentPrice.signum() <= 0
            || referenceOpenPrice == null || referenceOpenPrice.signum() <= 0) {
            return Optional.empty();
        }
        BigDecimal slopePercent = currentPrice.subtract(referenceOpenPrice)
            .multiply(HUNDRED).divide(referenceOpenPrice, 2, RoundingMode.HALF_EVEN);
        double rawDegrees = Math.toDegrees(Math.atan(slopePercent.doubleValue()));
        BigDecimal degrees = BigDecimal.valueOf(rawDegrees).setScale(2, RoundingMode.HALF_UP);
        BigDecimal threshold = entryAngleDegrees(params);
        boolean entryApproved = BigDecimal.valueOf(Math.abs(rawDegrees)).compareTo(threshold) > 0;
        return Optional.of(new DisplayEvaluation(currentPrice, referenceOpenPrice, slopePercent,
            degrees, threshold, entryApproved));
    }

    public static BigDecimal entryAngleDegrees(Map<String, Object> params) {
        BigDecimal value = decimal(params, "entryAngleDegrees", DEFAULT_ENTRY_ANGLE_DEGREES);
        if (value.signum() <= 0 || value.compareTo(BigDecimal.valueOf(90)) >= 0) {
            throw new IllegalArgumentException("entryAngleDegrees 必须 > 0 且 < 90");
        }
        return value;
    }

    public static BigDecimal marginRatio(Map<String, Object> params) {
        BigDecimal value = decimal(params, "marginRatio", DEFAULT_MARGIN_RATIO);
        if (value.signum() <= 0 || value.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException("marginRatio 必须 > 0 且 < 1");
        }
        return value;
    }

    private static BigDecimal decimal(Map<String, Object> params, String key, BigDecimal fallback) {
        Object raw = params == null ? null : params.get(key);
        if (raw == null) {
            return fallback;
        }
        try {
            return new BigDecimal(String.valueOf(raw));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("策略参数无效: " + key, ex);
        }
    }

    public record LiveEvaluation(Instant klineOpenTime, BigDecimal currentPrice, BigDecimal referenceOpenPrice,
                                 BigDecimal slopePercent, BigDecimal angleDegrees, BigDecimal entryThresholdDegrees,
                                 boolean entryApproved) {
        public Signal toSignal() {
            return new Signal(klineOpenTime, referenceOpenPrice, currentPrice, slopePercent,
                angleDegrees, entryThresholdDegrees, entryApproved, entryApproved);
        }
    }

    public record MarketSnapshot(String symbol, String interval, Instant klineOpenTime,
                                 BigDecimal klineOpenPrice, BigDecimal markPrice,
                                 Instant markEventTime, Instant markReceivedAt,
                                 boolean replay, boolean stale) {
    }

    public record DisplayEvaluation(BigDecimal currentPrice, BigDecimal referenceOpenPrice,
                                    BigDecimal slopePercent, BigDecimal angleDegrees,
                                    BigDecimal entryThresholdDegrees, boolean entryApproved) {
    }

    public record Signal(Instant klineOpenTime, BigDecimal referenceOpenPrice, BigDecimal decisionPrice,
                         BigDecimal slopePercent, BigDecimal angleDegrees, BigDecimal entryThresholdDegrees,
                         boolean openLong, boolean openShort) {
    }
}
