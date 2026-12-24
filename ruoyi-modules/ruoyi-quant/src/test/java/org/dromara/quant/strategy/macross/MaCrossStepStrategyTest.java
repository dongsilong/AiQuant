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
    void extremeMarkReturnNeverWrapsStepToNegative() {
        assertEquals(Integer.MAX_VALUE, strategy.stepFromMarkPeak(new BigDecimal("999999999999999999999")));
        assertEquals(0, strategy.stepFromMarkPeak(new BigDecimal("-100")));
        assertEquals(2, strategy.stepFromMarkPeak(new BigDecimal("20")));
    }

    @Test
    void restartHistoryRetainsAnExitEvenWhenLaterCandleRecovers() {
        var bars = new java.util.ArrayList<org.dromara.quant.exchange.ExchangeGateway.Kline>();
        for (int age = 64; age >= 0; age--) {
            Instant open = OPEN.minusSeconds(age * 900L);
            BigDecimal close = age == 1 ? BASE.subtract(BigDecimal.TEN) : BASE;
            bars.add(new org.dromara.quant.exchange.ExchangeGateway.Kline(open, open.plusSeconds(900).minusMillis(1),
                BASE, BASE, close, close, BigDecimal.ONE, true));
        }
        var market = org.dromara.quant.runtime.internal.MarketRuntime.fromHistory(bars, strategy.newWindow("15m"));
        Instant previousClose = OPEN.minusMillis(1);
        assertEquals(previousClose, market.crossoverExitAfter("LONG", OPEN.minusSeconds(1800)).closeTime());
        assertNull(market.crossoverExitAfter("LONG", previousClose));
        assertNull(market.crossoverExitAfter("LONG", OPEN));
    }

    @Test
    void registrationAndEditableValidatedParameters() {
        var registry = new StrategyPluginRegistry(List.of(strategy));
        assertSame(strategy, registry.require("ma_cross_step"));
        strategy.validateConfig(strategy.descriptor().paramsExample());
        strategy.validateConfig(Map.of());
        strategy.validateConfig(Map.of("stepRatio", 0.2, "firstProfitTakingRate", 0.15, "firstClosePositionRate", 0.25, "localStopLossRate", 0.04));
        assertThrows(IllegalArgumentException.class, () -> strategy.validateConfig(Map.of("stepRatio", 0)));
        assertThrows(IllegalArgumentException.class, () -> strategy.validateConfig(Map.of("firstClosePositionRate", 1)));
        assertThrows(IllegalArgumentException.class, () -> strategy.validateConfig(Map.of("firstProfitTakingRate", -0.1)));
        assertThrows(IllegalArgumentException.class, () -> strategy.validateConfig(Map.of("unknown", 0.1)));
        assertThrows(IllegalArgumentException.class, () -> strategy.newWindow("1m"));
        assertThrows(IllegalArgumentException.class, () -> strategy.newWindow("4h"));
    }

    @Test
    void newCycleFreezesBindingStopBeforeDefaultAndKeepsOtherRules() {
        var params = strategy.descriptor().paramsExample();
        var old = strategy.snapshotPositionParams(params);
        var bound = strategy.snapshotPositionParams(params, new BigDecimal("0.03"), new BigDecimal("0.07"));
        var inherited = strategy.snapshotPositionParams(params, null, new BigDecimal("0.07"));
        var fallback = strategy.snapshotPositionParams(params, null, null);
        assertEquals(new BigDecimal("0.03"), strategy.frozenStopLossRatio(bound));
        assertEquals(new BigDecimal("0.07"), strategy.frozenStopLossRatio(inherited));
        assertEquals(new BigDecimal("0.05"), strategy.frozenStopLossRatio(fallback));
        assertEquals(new BigDecimal("0.05"), strategy.frozenStopLossRatio(old));
        assertEquals(new BigDecimal("0.05"), params.get("localStopLossRate"));
        assertEquals(old.get("stepRatio"), bound.get("stepRatio"));
        assertEquals(old.get("firstProfitTakingRate"), bound.get("firstProfitTakingRate"));
        assertEquals(old.get("firstClosePositionRate"), bound.get("firstClosePositionRate"));
        assertEquals(strategy.protectionPolicyVersion(old), strategy.protectionPolicyVersion(bound));
        assertThrows(IllegalArgumentException.class, () -> strategy.snapshotPositionParams(params, BigDecimal.ZERO, new BigDecimal("0.05")));
        assertThrows(IllegalArgumentException.class, () -> strategy.snapshotPositionParams(params, null, BigDecimal.ONE));
    }

    @Test
    void editableProfitParametersDriveBothMarkPeakAndProtectionOrders() {
        var config = Map.<String, Object>of("localStopLossRate", "0.04", "firstProfitTakingRate", "0.15",
            "firstClosePositionRate", "0.25", "stepRatio", "0.05");
        strategy.validateConfig(config);
        var params = strategy.snapshotPositionParams(config, null, null);
        assertEquals(new BigDecimal("0.04"), strategy.frozenStopLossRatio(params));
        assertEquals(new BigDecimal("0.03"), strategy.frozenStopLossRatio(
            strategy.snapshotPositionParams(config, new BigDecimal("0.03"), new BigDecimal("0.07"))));
        assertEquals(0, strategy.stepFromMarkPeak(new BigDecimal("14.99"), params));
        assertEquals(3, strategy.stepFromMarkPeak(new BigDecimal("15.00"), params));
        assertEquals(4, strategy.stepFromMarkPeak(new BigDecimal("21"), params));
        assertEquals(0, new BigDecimal("2.5").compareTo(strategy.initialTakeProfitTargetQuantity(BigDecimal.TEN, params)));
        for (String direction : List.of("LONG", "SHORT")) {
            int sign = "LONG".equals(direction) ? 1 : -1;
            BigDecimal mark = BigDecimal.valueOf(100);
            BigDecimal entry = BigDecimal.valueOf(100 - 2 * sign);
            var context = new StrategyContext("BTCUSDT", direction, entry, mark, BASE, BASE, OPEN, false, OPEN,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.TEN, 10, entry.max(mark), entry.min(mark), false, 0, mark);
            assertEquals(4, strategy.reachedProtectionStep(context, params));
            assertEquals(2, strategy.reachedProtectionStep(context, strategy.snapshotPositionParams(Map.of())));
            var nativeOrders = strategy.evaluateProtection(context, params);
            var first = nativeOrders.stream().filter(order -> "FIRST_TP".equals(order.type())).findFirst().orElseThrow();
            assertEquals(0, new BigDecimal("0.25").compareTo(first.quantityRate()));
            assertEquals(0, strategy.protectionPrice(entry, direction, new BigDecimal("0.15"), 10, params).compareTo(first.triggerPrice()));
            var step = nativeOrders.stream().filter(order -> "STEP_TP".equals(order.type())).findFirst().orElseThrow();
            assertEquals(4, step.stepIndex());
            assertEquals(0, strategy.protectionPrice(entry, direction, new BigDecimal("0.15"), 10, params).compareTo(step.triggerPrice()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"LONG", "SHORT"})
    void configuredStopTriggersLocalExitWithoutChangingFirstProfit(String direction) {
        int sign = "LONG".equals(direction) ? 1 : -1;
        var params = strategy.snapshotPositionParams(strategy.descriptor().paramsExample(), new BigDecimal("0.03"), null);
        BigDecimal mark = new BigDecimal("100").subtract(new BigDecimal("0.4").multiply(BigDecimal.valueOf(sign)));
        var context = new StrategyContext("BTCUSDT", direction, BASE, mark, BASE, BASE, OPEN, false, OPEN,
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.TEN, 10, BASE.max(mark), BASE.min(mark), false, 0, mark);
        assertEquals("LOCAL_STOP_LOSS", strategy.evaluateExit(context, params).getFirst().type());
        assertTrue(strategy.evaluateExit(context, strategy.snapshotPositionParams(Map.of())).isEmpty());
        assertEquals(0, strategy.initialTakeProfitTargetQuantity(BigDecimal.TEN, params).compareTo(new BigDecimal("5")));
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
    void filteredGoldCrossRecordsOnlyActualEdgeAndNeverTurnsLaterPriceIntoEntry() {
        Window window = strategy.newWindow("15m");
        // The fifth-last close puts closed MA5 below MA60; the live gold cross is genuinely opposite.
        for (int age = 63; age > 0; age--) {
            window.close(OPEN.minusSeconds(age * 900L), BigDecimal.valueOf(age == 5 ? 80 : age >= 60 ? 90 : age <= 4 ? 101 : 100));
        }
        assertTrue(window.trade(OPEN, BigDecimal.valueOf(93), 10L).isEmpty());
        assertTrue(window.rejectedCross().isEmpty());
        assertTrue(window.trade(OPEN, BigDecimal.valueOf(95), 11L).isEmpty());
        var rejected = window.rejectedCross().orElseThrow();
        assertEquals(EntrySignal.Direction.LONG, rejected.direction());
        assertTrue(rejected.trendApproved());
        assertFalse(rejected.priceApproved());
        assertTrue(window.trade(OPEN, BigDecimal.valueOf(101), 12L).isEmpty());
        assertTrue(window.rejectedCross().isEmpty());
        assertTrue(window.trade(OPEN, BigDecimal.valueOf(95), 14L).isEmpty());
        assertTrue(window.rejectedCross().isEmpty(), "A gap is not a proven crossover");
    }

    @Test
    void asyncCandidateRevisionInvalidatesOnOppositeCrossOrLostContinuity() {
        Window window = history("15m", 63, 100, 100);
        window.trade(OPEN, BASE, 1L);
        var longSignal = window.trade(OPEN, BASE.add(BigDecimal.ONE), 2L).orElseThrow();
        long firstRevision = window.entryRevision();
        assertTrue(window.entryStillApproved(longSignal.direction()));
        assertTrue(window.trade(OPEN, BASE.add(BigDecimal.TEN), 3L).isEmpty());
        assertEquals(firstRevision, window.entryRevision());
        assertEquals(EntrySignal.Direction.SHORT,
            window.trade(OPEN, BASE.subtract(BigDecimal.ONE), 4L).orElseThrow().direction());
        assertNotEquals(firstRevision, window.entryRevision());
        assertFalse(window.entryStillApproved(longSignal.direction()));
        assertEquals(EntrySignal.Direction.LONG,
            window.trade(OPEN, BASE.add(BigDecimal.ONE), 5L).orElseThrow().direction());
        assertNotEquals(firstRevision, window.entryRevision());
        long nextRevision = window.entryRevision();
        assertTrue(window.trade(OPEN, BASE.add(BigDecimal.TEN), 7L).isEmpty());
        assertNotEquals(nextRevision, window.entryRevision());
        assertFalse(window.entryStillApproved(EntrySignal.Direction.LONG));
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

    @ParameterizedTest
    @ValueSource(ints = {1, -1})
    void failedIntrabarCrossCannotTurnReturnToClosedTrendIntoEntry(int sign) {
        Window window = history("15m", 63, 100 - 10 * sign, 100 + sign);
        BigDecimal original = BigDecimal.valueOf(100 + sign);
        BigDecimal opposite = BigDecimal.valueOf(100 - 5 * sign);
        assertTrue(window.trade(OPEN, original, 1L).isEmpty());
        assertTrue(window.trade(OPEN, opposite, 2L).isEmpty());
        assertEquals(sign > 0 ? EntrySignal.Direction.SHORT : EntrySignal.Direction.LONG,
            window.rejectedCross().orElseThrow().direction());
        assertTrue(window.trade(OPEN, original, 3L).isEmpty(), "return to the last closed MA side is not an entry");
        assertFalse(window.entryStillApproved(sign > 0 ? EntrySignal.Direction.LONG : EntrySignal.Direction.SHORT));
        window.resetTrade();
        assertTrue(window.trade(OPEN, opposite, 8L).isEmpty());
        assertTrue(window.trade(OPEN, original, 9L).isEmpty(), "reconnection retains closed MA side");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, -1})
    void freshCrossAgainstClosedTrendCanBeReevaluatedAfterRejection(int sign) {
        Window window = history("15m", 63, 100 + 10 * sign, 100 + sign);
        BigDecimal original = BigDecimal.valueOf(100 + sign);
        BigDecimal opposite = BigDecimal.valueOf(100 - 5 * sign);
        var direction = sign > 0 ? EntrySignal.Direction.SHORT : EntrySignal.Direction.LONG;
        assertTrue(window.trade(OPEN, original, 1L).isEmpty());
        assertEquals(direction, window.trade(OPEN, opposite, 2L).orElseThrow().direction());
        long revision = window.entryRevision();
        assertTrue(window.trade(OPEN, opposite, 3L).isEmpty());
        assertEquals(revision, window.entryRevision());
        assertTrue(window.trade(OPEN, original, 4L).isEmpty());
        assertFalse(window.entryStillApproved(direction));
        assertNotEquals(revision, window.entryRevision());
        assertEquals(direction, window.trade(OPEN, opposite, 5L).orElseThrow().direction());
        assertTrue(window.entryStillApproved(direction));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, -1})
    void confirmedNewCloseReplacesAnchorForNextCandle(int sign) {
        Window window = history("15m", 63, 100 + 10 * sign, 100 + sign);
        BigDecimal original = BigDecimal.valueOf(100 + sign);
        BigDecimal opposite = BigDecimal.valueOf(100 - 5 * sign);
        window.trade(OPEN, original, 1L);
        assertTrue(window.trade(OPEN, opposite, 2L).isPresent());
        window.close(OPEN, opposite);
        Instant next = OPEN.plusSeconds(900);
        assertTrue(window.trade(next, BigDecimal.valueOf(100 + 5 * sign), 3L).isEmpty());
        assertTrue(window.trade(next, opposite, 4L).isEmpty(), "new closed trend becomes the anchor");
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
