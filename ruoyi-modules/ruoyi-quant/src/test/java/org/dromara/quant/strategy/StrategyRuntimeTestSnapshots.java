package org.dromara.quant.strategy;

import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.spi.StrategyRuntimeDefinitionSnapshot;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceSnapshot;

public final class StrategyRuntimeTestSnapshots {
    private StrategyRuntimeTestSnapshots() {
    }

    public static StrategyRuntimeInstanceSnapshot instance(QuantStrategyInstance value) {
        return new StrategyRuntimeInstanceSnapshot(value.getId(), value.getStrategyId(),
            value.getStrategySymbolId(), value.getCredentialId());
    }

    public static StrategyRuntimeDefinitionSnapshot definition(QuantStrategy value) {
        return new StrategyRuntimeDefinitionSnapshot(value.getId(), value.getPluginCode(),
            value.getDefaultLeverage(), value.getDefaultMarginMode());
    }
}
