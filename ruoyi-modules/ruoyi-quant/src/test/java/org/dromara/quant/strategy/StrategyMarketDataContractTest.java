package org.dromara.quant.strategy;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

class StrategyMarketDataContractTest {
    @Test
    void legacyPluginDoesNotRequireAdditionalMarketData() {
        StrategyPlugin plugin = new RealtimeKlineMomentumStrategy();

        assertSame(StrategyMarketDataRequirement.NONE, plugin.marketDataRequirement(Map.of()));
        assertFalse(plugin.requiresEntryMarketData(Map.of()));
        assertEquals(plugin.evaluateEntry(null, Map.of()),
            plugin.evaluateEntry(null, Map.of(), StrategyMarketDataSnapshot.EMPTY));
    }
}
