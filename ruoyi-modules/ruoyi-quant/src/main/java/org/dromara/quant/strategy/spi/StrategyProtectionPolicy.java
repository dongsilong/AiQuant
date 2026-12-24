package org.dromara.quant.strategy.spi;

import org.dromara.quant.strategy.StrategyPlugin;
import org.dromara.quant.strategy.ProtectionSignal;
import org.dromara.quant.strategy.StrategyContext;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;

/**
 * 可选的策略保护单、止盈止损和保护阶梯规则。
 */
public interface StrategyProtectionPolicy {
    StrategyProtectionPolicy NONE = new StrategyProtectionPolicy() {};

    static StrategyProtectionPolicy resolve(StrategyPlugin plugin) {
        return plugin instanceof StrategyProtectionPolicy policy ? policy : NONE;
    }

    default boolean supportsStepProtection(Map<String, Object> params) { return false; }

    default int reachedProtectionStep(StrategyContext context, Map<String, Object> params) { return 0; }

    /** 仅在阶梯与持久化的标记价峰值使用同一口径时恢复。峰值单位为百分数。 */
    default int stepFromMarkPeak(BigDecimal peakPercent) { return 0; }

    default int stepFromMarkPeak(BigDecimal peakPercent, Map<String, Object> params) {
        return stepFromMarkPeak(peakPercent);
    }

    default boolean usesUnifiedProtection(Map<String, Object> params) { return false; }

    default boolean usesMarkPriceProtection(Map<String, Object> params) { return false; }

    default BigDecimal protectionPrice(BigDecimal entryPrice, String direction, BigDecimal returnRate,
                                       int leverage, Map<String, Object> params) {
        return contractPriceForReturn(entryPrice, direction, returnRate, leverage);
    }

    static BigDecimal contractPriceForReturn(BigDecimal entryPrice, String direction, BigDecimal returnRate, int leverage) {
        BigDecimal priceRate = returnRate.divide(BigDecimal.valueOf(Math.max(1, leverage)), 12,
            RoundingMode.HALF_UP);
        return "SHORT".equalsIgnoreCase(direction)
            ? entryPrice.multiply(BigDecimal.ONE.subtract(priceRate))
            : entryPrice.multiply(BigDecimal.ONE.add(priceRate));
    }

    static BigDecimal markPriceForReturn(BigDecimal entryPrice, String direction, BigDecimal returnRate, int leverage) {
        if (entryPrice == null || entryPrice.signum() <= 0 || returnRate == null) {
            throw new IllegalArgumentException("MARK_PRICE 回报率换算缺少有效开仓价或目标回报率");
        }
        BigDecimal priceRate = returnRate.divide(BigDecimal.valueOf(Math.max(1, leverage)), 16, RoundingMode.HALF_UP);
        BigDecimal denominator = "SHORT".equalsIgnoreCase(direction) ? BigDecimal.ONE.add(priceRate) : BigDecimal.ONE.subtract(priceRate);
        if (denominator.signum() <= 0) {
            throw new IllegalArgumentException("MARK_PRICE 回报率目标超出可换算价格范围");
        }
        return entryPrice.divide(denominator, 16, RoundingMode.HALF_UP);
    }

    default boolean supportsSymbolStopLossProtection(Map<String, Object> params) { return false; }

    default String protectionExitType(String protectionType) { return protectionType + "_LOSS"; }

    default boolean isFirstTakeProfitProtection(ProtectionSignal signal) { return false; }

    default List<ProtectionSignal> evaluateProtection(StrategyContext context, Map<String, Object> params) {
        return List.of();
    }
}
