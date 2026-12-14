package org.dromara.quant.strategy;

import java.util.Map;
import java.util.Optional;

/**
 * 可选的策略行情数据能力；不需要附加行情的策略无需实现。
 */
public interface StrategyMarketDataCapability extends StrategyPlugin {
    StrategyMarketDataCapability NONE = new StrategyMarketDataCapability() {};

    static StrategyMarketDataCapability resolve(StrategyPlugin plugin) {
        return plugin instanceof StrategyMarketDataCapability capability ? capability : NONE;
    }

    default int referenceKlineLookbackBars(Map<String, Object> params) {
        return 0;
    }

    default StrategyMarketDataRequirement marketDataRequirement(Map<String, Object> params) {
        return StrategyMarketDataRequirement.NONE;
    }

    default boolean requiresEntryMarketData(Map<String, Object> params) {
        return false;
    }

    default Optional<EntrySignal> evaluateEntry(StrategyContext context, Map<String, Object> params,
                                                  StrategyMarketDataSnapshot marketData) {
        return evaluateEntry(context, params);
    }
}
