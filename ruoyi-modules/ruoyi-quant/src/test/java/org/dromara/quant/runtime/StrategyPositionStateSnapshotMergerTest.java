package org.dromara.quant.runtime;

import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateSnapshotMerger;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class StrategyPositionStateSnapshotMergerTest {
    @Test
    void preservesUnpersistedExtremaOnlyForTheSameOpenPositionCycle() {
        QuantStrategyPositionState previous = state("cycle-1", "100", "115", "90", 3, "0.35", 10);
        QuantStrategyPositionState latest = state("cycle-1", "100", "110", "95", 2, "0.30", 10);
        latest.setPositionQty(new BigDecimal("0.4"));

        StrategyPositionStateSnapshotMerger.MergeResult merged = StrategyPositionStateSnapshotMerger.merge(
            7L, previous, latest, true, true, true);

        assertSame(latest, merged.state());
        assertEquals(new BigDecimal("115"), latest.getHighestPriceSinceEntry());
        assertEquals(new BigDecimal("90"), latest.getLowestPriceSinceEntry());
        assertEquals(3, latest.getHighestStep());
        assertEquals(new BigDecimal("0.35"), latest.getMaximumReturnRate());
        assertTrue(merged.extremaPersistencePending());
        assertTrue(merged.extremaPriceEventPending());
        assertTrue(merged.maximumReturnRatePersistencePending());
        assertEquals(new BigDecimal("0.4"), latest.getPositionQty());
    }

    @Test
    void doesNotCarryPositionExtremaOrPendingFlagsIntoANewCycle() {
        QuantStrategyPositionState previous = state("cycle-1", "100", "115", "90", 3, "0.35", 10);
        QuantStrategyPositionState latest = state("cycle-2", "102", "112", "92", 1, "0.25", 10);

        StrategyPositionStateSnapshotMerger.MergeResult merged = StrategyPositionStateSnapshotMerger.merge(
            7L, previous, latest, true, true, true);

        assertEquals(new BigDecimal("112"), latest.getHighestPriceSinceEntry());
        assertEquals(new BigDecimal("92"), latest.getLowestPriceSinceEntry());
        assertEquals(1, latest.getHighestStep());
        assertEquals(new BigDecimal("0.25"), latest.getMaximumReturnRate());
        assertFalse(merged.extremaPersistencePending());
        assertFalse(merged.extremaPriceEventPending());
        assertFalse(merged.maximumReturnRatePersistencePending());
    }

    @Test
    void doesNotCarryThePreviousLadderStepWhenEntryPriceOrLeverageChanges() {
        QuantStrategyPositionState previous = state("cycle-1", "100", "115", "90", 4, "0.35", 10);
        QuantStrategyPositionState latest = state("cycle-1", "101", "112", "92", 1, "0.25", 10);

        StrategyPositionStateSnapshotMerger.MergeResult merged = StrategyPositionStateSnapshotMerger.merge(
            7L, previous, latest, true, true, true);

        assertEquals(new BigDecimal("115"), latest.getHighestPriceSinceEntry());
        assertEquals(new BigDecimal("90"), latest.getLowestPriceSinceEntry());
        assertEquals(1, latest.getHighestStep());
        assertEquals(new BigDecimal("0.35"), latest.getMaximumReturnRate());
        assertTrue(merged.extremaPersistencePending());
        assertTrue(merged.extremaPriceEventPending());
        assertTrue(merged.maximumReturnRatePersistencePending());
    }

    @Test
    void rejectsMissingPersistedStateInsteadOfRestoringTheStaleLocalSnapshot() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
            () -> StrategyPositionStateSnapshotMerger.merge(19L, null, null, true, true, true));

        assertTrue(error.getMessage().contains("instanceId=19"));
    }

    private static QuantStrategyPositionState state(String cycleKey, String entryPrice, String highestPrice,
                                                    String lowestPrice, int highestStep, String maximumReturnRate,
                                                    int frozenLeverage) {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setPositionId(11L);
        state.setPositionCycleKey(cycleKey);
        state.setDirection("LONG");
        state.setStatus("OPEN");
        state.setPositionQty(BigDecimal.ONE);
        state.setEntryPrice(new BigDecimal(entryPrice));
        state.setHighestPriceSinceEntry(new BigDecimal(highestPrice));
        state.setLowestPriceSinceEntry(new BigDecimal(lowestPrice));
        state.setHighestStep(highestStep);
        state.setMaximumReturnRate(new BigDecimal(maximumReturnRate));
        state.setFrozenLeverage(frozenLeverage);
        return state;
    }
}
