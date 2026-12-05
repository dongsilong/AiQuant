package org.dromara.quant.strategy;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

class StrategyMarketDataContractTest {
    @Test
    void legacyPluginDoesNotRequireAdditionalMarketData() {
        StrategyPlugin plugin = new RealtimeKlineMomentumStrategy();

        assertSame(StrategyMarketDataRequirement.NONE, plugin.marketDataRequirement(Map.of()));
        assertFalse(plugin.requiresEntryMarketData(Map.of()));
    }
}
