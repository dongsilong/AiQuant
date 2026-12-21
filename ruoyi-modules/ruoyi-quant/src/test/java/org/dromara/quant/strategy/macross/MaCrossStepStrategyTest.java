package org.dromara.quant.strategy.macross;

import org.dromara.quant.strategy.EntrySignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.spi.RealtimeCrossoverPolicy.Window;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
class MaCrossStepStrategyTest {
    private static final Instant OPEN = Instant.parse("2026-01-05T10:00:00Z");
    private static final BigDecimal BASE = BigDecimal.valueOf(100);
    private final MaCrossStepStrategy strategy = new MaCrossStepStrategy();

    private Window history(String interval, int count, int oldest, int recent) {
        var window = strategy.newWindow(interval);
        int seconds = "15m".equals(interval) ? 900 : 3600;
        for (int age = count; age > 0; age--) {
            window.close(OPEN.minusSeconds((long) age * seconds), BigDecimal.valueOf(age >= 60 ? oldest : age <= 4 ? recent : 100));
        }
        return window;
    }

    @Test
    void registrationAndFixedParameters() {
        var registry = new StrategyPluginRegistry(List.of(strategy));
        assertSame(strategy, registry.require("ma_cross_step"));
        strategy.validateConfig(strategy.descriptor().paramsExample());
        strategy.validateConfig(Map.of());
        assertThrows(IllegalArgumentException.class, () -> strategy.validateConfig(Map.of("stepRatio", 0.2)));
        assertThrows(IllegalArgumentException.class, () -> strategy.newWindow("1m"));
        assertThrows(IllegalArgumentException.class, () -> strategy.newWindow("4h"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"15m", "1h"})
    void crossesOnTradeBeforeCloseAndOnlyOnce(String interval) {
        Window window = history(interval, 63, 100, 100);
        assertTrue(window.trade(OPEN, BASE, 1L).isEmpty());
        assertEquals(EntrySignal.Direction.LONG, window.trade(OPEN, BASE.add(BigDecimal.ONE), 2L).orElseThrow().direction());
        assertTrue(window.trade(OPEN, BASE.add(BigDecimal.TEN), 3L).isEmpty());
        assertEquals(EntrySignal.Direction.SHORT, window.trade(OPEN, BASE.subtract(BigDecimal.ONE), 4L).orElseThrow().direction());
        assertTrue(window.trade(OPEN, BASE, 5L).isEmpty());
        assertTrue(window.closeExit("LONG").isEmpty());
        window.close(OPEN, BASE.subtract(BigDecimal.ONE));
        assertEquals("MA60_EXIT", window.closeExit("LONG").orElseThrow().type());
        assertTrue(window.closeExit("SHORT").isEmpty());
    }

    @Test
    void rolloverUsesOneCloseAndDoesNotMixIntervals() {
        Window quarter = history("15m", 63, 100, 100);
        Window hour = history("1h", 63, 100, 100);
        quarter.trade(OPEN, BASE, 10L);
        quarter.close(OPEN, BASE);
        assertEquals(EntrySignal.Direction.LONG,
            quarter.trade(OPEN.plusSeconds(900), BASE.add(BigDecimal.ONE), 11L).orElseThrow().direction());
        assertTrue(hour.trade(OPEN, BASE.add(BigDecimal.ONE), 11L).isEmpty());
        assertEquals(EntrySignal.Direction.SHORT, hour.trade(OPEN, BASE.subtract(BigDecimal.ONE), 12L).orElseThrow().direction());
        assertTrue(quarter.trade(OPEN.plusSeconds(900), BASE.add(BigDecimal.ONE), 12L).isEmpty());
    }

    @Test
    void directionMustBeStrictAndRejectedCrossIsConsumed() {
        Window window = history("15m", 63, 101, 100);
        window.trade(OPEN, BASE, 10L);
        // 最近 59 根均为 100，当前 104 恰好抵消四根 101 的差额。
        assertTrue(window.trade(OPEN, BigDecimal.valueOf(104), 11L).isEmpty());
        assertTrue(window.trade(OPEN, BigDecimal.valueOf(105), 12L).isEmpty());
        Window down = history("15m", 63, 99, 100);
        down.trade(OPEN, BASE, 1L);
        assertTrue(down.trade(OPEN, BigDecimal.valueOf(99), 2L).isEmpty());
    }

    @Test
    void goldCrossBelowSlowAverageCannotBeBoughtLaterAndReverseForShort() {
        for (int movement : new int[]{1, -1}) {
            Window window = history("15m", 63, 100 - 4 * movement, 100 + movement);
            window.trade(OPEN, BigDecimal.valueOf(100 - 5 * movement), 1L);
            assertTrue(window.trade(OPEN, BigDecimal.valueOf(100 - 3 * movement), 2L).isEmpty());
            assertTrue(window.trade(OPEN, BigDecimal.valueOf(100 + movement), 3L).isEmpty());
        }
    }

    @Test
    void insufficientOrBrokenHistoryAndMissingTradeNeverProduceCatchUpSignals() {
        Window warming = history("15m", 62, 100, 100);
        warming.trade(OPEN, BASE, 1L);
        assertTrue(warming.trade(OPEN, BigDecimal.valueOf(101), 2L).isEmpty());
        Window window = history("15m", 63, 100, 100);
        window.trade(OPEN, BASE, 1L);
        assertTrue(window.trade(OPEN, BigDecimal.valueOf(101), 3L).isEmpty());
        assertTrue(window.trade(OPEN, BigDecimal.valueOf(99), 3L).isEmpty());
        window.resetTrade();
        assertTrue(window.trade(OPEN, BigDecimal.valueOf(99), 4L).isEmpty());
        window.close(OPEN.plusSeconds(900), BASE);
        window.trade(OPEN.plusSeconds(1800), BASE, 5L);
        assertTrue(window.trade(OPEN.plusSeconds(1800), BigDecimal.valueOf(101), 6L).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"LONG", "SHORT"})
    void markReturnSetsStepsAndProtectsPreviousTierDespiteDifferentTradePrice(String direction) {
        int sign = "LONG".equals(direction) ? 1 : -1;
        var params = strategy.snapshotPositionParams(Map.of());
        BigDecimal trade = BigDecimal.valueOf(100 + 10 * sign);
        for (int tier : new int[]{0, 1, 2, 3}) {
            var entry = BigDecimal.valueOf(100 - tier * sign);
            var context = new StrategyContext("BTCUSDT", direction, entry, trade, BASE, BASE, OPEN, false, OPEN,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.TEN, 10, trade.max(entry), trade.min(entry), false, 0, BASE);
            assertEquals(tier, strategy.reachedProtectionStep(context, params));
            var exits = strategy.evaluateExit(context, params);
            if (tier == 0) {
                assertTrue(exits.isEmpty());
                continue;
            }
            assertTrue(exits.getFirst().markFirstTakeProfitTriggered());
            assertEquals(0, new BigDecimal("0.50").compareTo(exits.getFirst().quantityRate()));
            var trailing = strategy.evaluateProtection(context, params).getFirst();
            assertEquals(tier, trailing.stepIndex());
            var locked = BigDecimal.valueOf(tier - 1, 1);
            assertEquals(0, strategy.protectionPrice(entry, direction, locked, 10, params).compareTo(trailing.triggerPrice()));
        }
    }

    @Test
    void closedCandleIsCountedOnceAndEqualityDoesNotExit() {
        Window window = history("1h", 63, 100, 100);
        window.close(OPEN, BASE);
        window.close(OPEN, BigDecimal.valueOf(101));
        assertTrue(window.closeExit("LONG").isEmpty());
        assertTrue(window.closeExit("SHORT").isEmpty());
        window.close(OPEN.plusSeconds(3600), BigDecimal.valueOf(101));
        assertTrue(window.closeExit("SHORT").isPresent());
        assertTrue(window.closeExit("LONG").isEmpty());
    }
}
