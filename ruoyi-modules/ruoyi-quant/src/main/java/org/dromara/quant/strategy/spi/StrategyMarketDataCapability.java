package org.dromara.quant.strategy.spi;

import org.dromara.quant.strategy.EntrySignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyMarketDataRequirement;
import org.dromara.quant.strategy.StrategyMarketDataSnapshot;
import org.dromara.quant.strategy.StrategyPlugin;

import java.util.Map;
import java.util.Optional;

/**
 * 可选的策略行情数据能力；不需要附加行情的策略无需实现。
 */
public interface StrategyMarketDataCapability {
    static StrategyMarketDataCapability resolve(StrategyPlugin plugin) {
        return plugin instanceof StrategyMarketDataCapability capability ? capability : null;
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

    /**
     * 返回插件附加行情过滤的明确拒绝原因；null 表示没有可识别的行情过滤拒绝。
     * 仅用于决策诊断，不替代 evaluateEntry 的实际过滤。
     */
    default String entryMarketDataRejectionReason(Map<String, Object> params,
                                                   StrategyMarketDataSnapshot marketData,
                                                   EntrySignal.Direction candidateDirection) {
        return null;
    }

    Optional<EntrySignal> evaluateEntry(StrategyContext context, Map<String, Object> params,
                                        StrategyMarketDataSnapshot marketData);
}
