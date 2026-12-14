package org.dromara.quant.strategy;

import org.dromara.quant.strategy.realtimekline.RealtimeKlineMomentumStrategy;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StrategyMarketDataContractTest {
    @Test
    void currentMarketProviderRejectsUnsupportedIntervalsAndMaPeriods() {
        assertFalse(new StrategyMarketDataRequirement("5m", java.util.List.of(5, 7), 7, true)
            .supportedByCurrentMarketProvider());
        assertFalse(new StrategyMarketDataRequirement(null, java.util.List.of(5, 7), 7, true)
            .supportedByCurrentMarketProvider());
        assertFalse(new StrategyMarketDataRequirement("1m", java.util.List.of(5, 10), 10, true)
            .supportedByCurrentMarketProvider());
        assertFalse(new StrategyMarketDataRequirement("1m", java.util.List.of(5, 7), 7, false)
            .supportedByCurrentMarketProvider());
    }

    @Test
    void snapshotRequiresHistoryStreamWindowAndEveryDeclaredAverage() {
        StrategyMarketDataRequirement requirement =
            new StrategyMarketDataRequirement("1m", java.util.List.of(5, 7), 7, true);
        StrategyMarketDataSnapshot complete = new StrategyMarketDataSnapshot(
            true, true, new java.math.BigDecimal("10"), new java.math.BigDecimal("9"), 7,
            java.time.Instant.ofEpochMilli(1_000), java.time.Instant.ofEpochMilli(1_010),
            java.time.Instant.ofEpochMilli(60_000));

        assertTrue(complete.ready(requirement));
        assertFalse(new StrategyMarketDataSnapshot(true, true, new java.math.BigDecimal("10"),
            new java.math.BigDecimal("9"), 6, complete.eventTime(), complete.receivedAt(),
            complete.lastClosedKlineOpenTime()).ready(requirement));
        assertFalse(new StrategyMarketDataSnapshot(true, true, new java.math.BigDecimal("10"),
            null, 7, complete.eventTime(), complete.receivedAt(),
            complete.lastClosedKlineOpenTime()).ready(requirement));
        assertFalse(StrategyMarketDataSnapshot.EMPTY.ready(requirement));
    }

    @Test
    void legacyPluginDoesNotRequireAdditionalMarketData() {
        StrategyPlugin plugin = new RealtimeKlineMomentumStrategy();
        StrategyMarketDataCapability marketData = (StrategyMarketDataCapability) plugin;

        assertSame(StrategyMarketDataRequirement.NONE, marketData.marketDataRequirement(Map.of()));
        assertFalse(marketData.requiresEntryMarketData(Map.of()));
        assertEquals(plugin.evaluateEntry(null, Map.of()),
            marketData.evaluateEntry(null, Map.of(), StrategyMarketDataSnapshot.EMPTY));
    }
}
