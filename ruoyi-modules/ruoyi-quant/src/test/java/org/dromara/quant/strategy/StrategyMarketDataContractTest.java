package org.dromara.quant.strategy;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

class StrategyMarketDataContractTest {
    @Test
    void currentMarketProviderRejectsUnsupportedIntervalsAndMaPeriods() {
        assertFalse(new StrategyMarketDataRequirement("5m", java.util.List.of(5, 7), 7, true)
            .supportedByCurrentMarketProvider());
        assertFalse(new StrategyMarketDataRequirement("1m", java.util.List.of(5, 10), 10, true)
            .supportedByCurrentMarketProvider());
        assertFalse(new StrategyMarketDataRequirement("1m", java.util.List.of(5, 7), 7, false)
            .supportedByCurrentMarketProvider());
    }

    @Test
    void legacyPluginDoesNotRequireAdditionalMarketData() {
        StrategyPlugin plugin = new RealtimeKlineMomentumStrategy();

        assertSame(StrategyMarketDataRequirement.NONE, plugin.marketDataRequirement(Map.of()));
        assertFalse(plugin.requiresEntryMarketData(Map.of()));
        assertEquals(plugin.evaluateEntry(null, Map.of()),
            plugin.evaluateEntry(null, Map.of(), StrategyMarketDataSnapshot.EMPTY));
    }
}
