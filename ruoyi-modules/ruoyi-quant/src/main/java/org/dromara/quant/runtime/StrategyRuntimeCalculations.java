package org.dromara.quant.runtime;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 策略运行时使用的纯计算逻辑。
 */
final class StrategyRuntimeCalculations {
    private StrategyRuntimeCalculations() {
    }

    static String effectiveMarginMode(ActiveRuntime runtime) {
        String mode = runtime.strategySymbol.getMarginMode();
        if (mode == null || mode.isBlank()) {
            mode = runtime.strategy.getDefaultMarginMode();
        }
        return mode == null || mode.isBlank() ? "ISOLATED" : mode.toUpperCase(java.util.Locale.ROOT);
    }

    static BigDecimal calculateReturnRate(String direction, BigDecimal closePrice, BigDecimal entryPrice) {
        if (closePrice == null || entryPrice == null || entryPrice.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal delta = "SHORT".equalsIgnoreCase(direction)
            ? entryPrice.subtract(closePrice) : closePrice.subtract(entryPrice);
        return delta.divide(entryPrice, 12, RoundingMode.HALF_UP);
    }

    static BigDecimal leveragedReturnRate(ActiveRuntime runtime, String direction,
                                          BigDecimal closePrice, BigDecimal entryPrice) {
        BigDecimal raw = calculateReturnRate(direction, closePrice, entryPrice);
        int leverage = runtime == null || runtime.strategySymbol == null
            || runtime.strategySymbol.getLeverage() == null
            ? (runtime == null || runtime.strategy == null ? 1 : Math.max(1, runtime.strategy.getDefaultLeverage()))
            : Math.max(1, runtime.strategySymbol.getLeverage());
        if (runtime != null && runtime.state != null && runtime.state.getFrozenLeverage() != null) {
            leverage = runtime.state.getFrozenLeverage();
        }
        return raw.multiply(BigDecimal.valueOf(leverage));
    }

    static BigDecimal calculateProfitAmount(String direction, BigDecimal closePrice,
                                            BigDecimal entryPrice, BigDecimal quantity) {
        if (closePrice == null || entryPrice == null || quantity == null) {
            return null;
        }
        BigDecimal delta = "SHORT".equalsIgnoreCase(direction)
            ? entryPrice.subtract(closePrice) : closePrice.subtract(entryPrice);
        return delta.multiply(quantity);
    }
}
