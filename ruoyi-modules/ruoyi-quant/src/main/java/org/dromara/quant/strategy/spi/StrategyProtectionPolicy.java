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

    default boolean usesUnifiedProtection(Map<String, Object> params) { return false; }

    default boolean usesMarkPriceProtection(Map<String, Object> params) { return false; }

    default BigDecimal protectionPrice(BigDecimal entryPrice, String direction, BigDecimal returnRate,
                                       int leverage, Map<String, Object> params) {
        BigDecimal priceRate = returnRate.divide(BigDecimal.valueOf(Math.max(1, leverage)), 12,
            RoundingMode.HALF_UP);
        return "SHORT".equalsIgnoreCase(direction)
            ? entryPrice.multiply(BigDecimal.ONE.subtract(priceRate))
            : entryPrice.multiply(BigDecimal.ONE.add(priceRate));
    }

    default boolean supportsSymbolStopLossProtection(Map<String, Object> params) { return false; }

    default String protectionExitType(String protectionType) { return protectionType + "_LOSS"; }

    default boolean isFirstTakeProfitProtection(ProtectionSignal signal) { return false; }

    default List<ProtectionSignal> evaluateProtection(StrategyContext context, Map<String, Object> params) {
        return List.of();
    }
}
