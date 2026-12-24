package org.dromara.quant.strategy.spi;

import org.dromara.quant.strategy.StrategyPlugin;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 可选的持仓周期冻结与生命周期策略规则。
 */
public interface StrategyPositionLifecyclePolicy {
    StrategyPositionLifecyclePolicy NONE = new StrategyPositionLifecyclePolicy() {};

    static StrategyPositionLifecyclePolicy resolve(StrategyPlugin plugin) {
        return plugin instanceof StrategyPositionLifecyclePolicy policy ? policy : NONE;
    }

    default boolean requiresFrozenProtectionFacts() { return false; }

    default BigDecimal initialTakeProfitTargetQuantity(BigDecimal initialPositionQty, Map<String, Object> params) {
        return null;
    }

    default Map<String, Object> snapshotPositionParams(Map<String, Object> params) {
        return new LinkedHashMap<>(params);
    }

    /** New cycles may freeze a strategy-specific stop loss from the configured binding/default. */
    default Map<String, Object> snapshotPositionParams(Map<String, Object> params, BigDecimal bindingStopLossRatio,
                                                       BigDecimal defaultStopLossRatio) {
        return snapshotPositionParams(params);
    }

    default Map<String, Object> legacyPositionParams(Map<String, Object> params) {
        return new LinkedHashMap<>(params);
    }

    default Integer protectionPolicyVersion(Map<String, Object> params) { return null; }

    default BigDecimal frozenStopLossRatio(Map<String, Object> params) { return null; }

    default boolean requiresEntryProtectionCleanup() { return false; }

    default boolean evaluateExitAfterOpen() { return false; }
}
