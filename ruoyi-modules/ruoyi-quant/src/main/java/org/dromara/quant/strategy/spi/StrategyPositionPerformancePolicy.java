package org.dromara.quant.strategy.spi;

import org.dromara.quant.strategy.StrategyPlugin;

import java.math.BigDecimal;

/**
 * 可选的策略持仓收益率展示口径。
 */
public interface StrategyPositionPerformancePolicy {
    StrategyPositionPerformancePolicy NONE = new StrategyPositionPerformancePolicy() {};

    static StrategyPositionPerformancePolicy resolve(StrategyPlugin plugin) {
        return plugin instanceof StrategyPositionPerformancePolicy policy ? policy : NONE;
    }

    default boolean usesMarkPricePeak() { return false; }

    default boolean usesMarkPricePeak(java.util.Map<String, Object> params) { return usesMarkPricePeak(); }

    default BigDecimal positionPerformanceReturnRate(String direction, BigDecimal price, BigDecimal entryPrice,
                                                     int leverage, java.util.Map<String, Object> params) {
        return positionPerformanceReturnRate(direction, price, entryPrice, leverage);
    }

    default BigDecimal positionPerformanceReturnRate(String direction, BigDecimal favorablePrice,
                                                     BigDecimal entryPrice, int leverage) {
        return null;
    }
}
