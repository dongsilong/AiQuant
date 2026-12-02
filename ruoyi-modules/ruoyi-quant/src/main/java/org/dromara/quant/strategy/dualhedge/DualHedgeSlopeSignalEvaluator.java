package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.exchange.ExchangeGateway;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * 双开对敲策略的 15 分钟实时斜率入场信号计算。
 *
 * <p>该计算器只负责判断是否触发双向开仓，不生成单方向 EntrySignal，
 * 也不参与既有单持仓策略的插件执行路径。
 */
public final class DualHedgeSlopeSignalEvaluator {
    public static final String CODE = "dual_hedge_slope";
    public static final BigDecimal DEFAULT_ENTRY_ANGLE_DEGREES = new BigDecimal("45");
    public static final BigDecimal DEFAULT_MARGIN_RATIO = new BigDecimal("0.10");

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private DualHedgeSlopeSignalEvaluator() {
    }

    /**
     * 兼容的已收盘 15m K 线斜率计算入口；策略运行时的实时开仓使用 evaluateLive。
     *
     * @param interval 行情周期
     * @param kline 已收盘 K 线
     * @param referenceOpenPrice 与既有斜率算法一致的回看参考开盘价
     * @param params 合并后的策略参数
     */
    public static Optional<Signal> evaluate(String interval, ExchangeGateway.Kline kline,
                                            BigDecimal referenceOpenPrice, Map<String, Object> params) {
        return evaluateTelemetry(interval, kline, referenceOpenPrice, params)
            .filter(Evaluation::entryApproved)
            .map(Evaluation::toSignal);
    }

    /**
     * 计算已收盘 15m K 线的斜率快照；未达到开仓阈值时仍返回计算数据。
     */
    public static Optional<Evaluation> evaluateTelemetry(String interval, ExchangeGateway.Kline kline,
                                                          BigDecimal referenceOpenPrice, Map<String, Object> params) {
        if (!"15m".equalsIgnoreCase(interval) || kline == null || !kline.closed()
            || kline.openTime() == null || kline.close() == null || kline.close().signum() <= 0
            || referenceOpenPrice == null || referenceOpenPrice.signum() <= 0) {
            return Optional.empty();
        }

        BigDecimal threshold = entryAngleDegrees(params);
        BigDecimal slopePercent = kline.close().subtract(referenceOpenPrice)
            .multiply(HUNDRED).divide(referenceOpenPrice, 2, RoundingMode.HALF_EVEN);
        double rawDegrees = Math.toDegrees(Math.atan(slopePercent.doubleValue()));
        BigDecimal degrees = BigDecimal.valueOf(rawDegrees).setScale(2, RoundingMode.HALF_UP);
        boolean entryApproved = BigDecimal.valueOf(Math.abs(rawDegrees)).compareTo(threshold) > 0;
        return Optional.of(new Evaluation(kline.openTime(), referenceOpenPrice, kline.close(), slopePercent,
            degrees, threshold, entryApproved));
    }

    /**
     * 仅供终端展示：用实时价格计算当前角度，不代表已收盘K线，也不生成交易信号。
     */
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

    /**
     * 使用当前 15m 周期实时价格计算开仓斜率；正负角度均触发 LONG + SHORT。
     *
     * @param interval 行情周期
     * @param klineOpenTime 当前 15m K 线的开盘时间
     * @param currentPrice 当前实时价格（KLINE 未收盘 close、TRADE 或 MARK）
     * @param referenceOpenPrice 与既有斜率算法一致的上一根已收盘 K 线开盘价
     * @param params 合并后的策略参数
     */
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

    public record Evaluation(Instant klineOpenTime, BigDecimal referenceOpenPrice, BigDecimal closePrice,
                             BigDecimal slopePercent, BigDecimal angleDegrees, BigDecimal entryThresholdDegrees,
                             boolean entryApproved) {
        public Signal toSignal() {
            return new Signal(klineOpenTime, referenceOpenPrice, closePrice, slopePercent,
                angleDegrees, entryThresholdDegrees, true, true);
        }
    }

    public record LiveEvaluation(Instant klineOpenTime, BigDecimal currentPrice, BigDecimal referenceOpenPrice,
                                 BigDecimal slopePercent, BigDecimal angleDegrees, BigDecimal entryThresholdDegrees,
                                 boolean entryApproved) {
        public Signal toSignal() {
            return new Signal(klineOpenTime, referenceOpenPrice, currentPrice, slopePercent,
                angleDegrees, entryThresholdDegrees, true, true);
        }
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
