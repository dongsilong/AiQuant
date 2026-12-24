package org.dromara.quant.account;

import org.dromara.quant.account.domain.vo.TradeCycleFillRecord;
import org.dromara.quant.account.domain.vo.TradeCycleSourceFill;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TradeCycleAssemblerTest {

    @Test
    void hedgeLongConflictDoesNotBlockShortCycle() {
        TradeCycleAssembler.Result result = TradeCycleAssembler.assemble(List.of(
            fill(1L, 101L, "SELL", "LONG", "LONG", true, "1"),
            fill(2L, 102L, "SELL", "SHORT", "SHORT", false, "2"),
            fill(3L, 103L, "BUY", "SHORT", "SHORT", true, "2")
        ));

        assertEquals(1, result.incompleteCount());
        assertEquals(3, result.allocations().size());
        assertEquals("UNKNOWN", result.allocations().get(0).getFillRole());
        assertTrue(result.cycles().stream().anyMatch(cycle ->
            "SHORT".equals(cycle.getPositionSide()) && "CLOSED".equals(cycle.getStatus())
                && cycle.getFillCount() == 2));
        assertTrue(result.cycles().stream().anyMatch(cycle ->
            "LONG".equals(cycle.getPositionSide()) && "RECONCILE_REQUIRED".equals(cycle.getStatus())));
    }

    @Test
    void hedgeConflictBlocksOnlyTheSameDirection() {
        TradeCycleAssembler.Result result = TradeCycleAssembler.assemble(List.of(
            fill(11L, 111L, "SELL", "LONG", "LONG", true, "1"),
            fill(12L, 112L, "BUY", "LONG", "LONG", false, "1"),
            fill(13L, 113L, "SELL", "SHORT", "SHORT", false, "2"),
            fill(14L, 114L, "BUY", "SHORT", "SHORT", true, "2")
        ));

        assertEquals(3, result.allocations().size());
        assertFalse(result.allocations().stream().anyMatch(allocation ->
            allocation.getExchangeTradeId().equals(12L)));
        assertTrue(result.cycles().stream().anyMatch(cycle ->
            "SHORT".equals(cycle.getPositionSide()) && "CLOSED".equals(cycle.getStatus())));
    }

    @Test
    void hedgeShortConflictDoesNotBlockLongCycle() {
        TradeCycleAssembler.Result result = TradeCycleAssembler.assemble(List.of(
            fill(31L, 131L, "BUY", "SHORT", "SHORT", true, "1"),
            fill(32L, 132L, "BUY", "LONG", "LONG", false, "2"),
            fill(33L, 133L, "SELL", "LONG", "LONG", true, "2")
        ));

        assertEquals(3, result.allocations().size());
        assertTrue(result.cycles().stream().anyMatch(cycle ->
            "LONG".equals(cycle.getPositionSide()) && "CLOSED".equals(cycle.getStatus())
                && cycle.getFillCount() == 2));
    }

    @Test
    void oneWayConflictStillBlocksTheWholePositionStream() {
        TradeCycleAssembler.Result result = TradeCycleAssembler.assemble(List.of(
            fill(21L, 121L, "SELL", "LONG", "BOTH", true, "1"),
            fill(22L, 122L, "BUY", "LONG", "BOTH", false, "1")
        ));

        assertEquals(1, result.allocations().size());
        assertEquals("UNKNOWN", result.allocations().get(0).getFillRole());
    }

    @Test
    void unknownPositionModeConflictBlocksBothDirections() {
        TradeCycleAssembler.Result result = TradeCycleAssembler.assemble(List.of(
            fill(41L, 141L, "SELL", "LONG", null, true, "1"),
            fill(42L, 142L, "SELL", "SHORT", "SHORT", false, "2"),
            fill(43L, 143L, "BUY", "SHORT", "SHORT", true, "2")
        ));

        assertEquals(1, result.allocations().size());
        assertEquals("UNKNOWN", result.allocations().get(0).getFillRole());
    }

    @Test
    void explicitCycleKeyCannotMergeOppositeHedgeDirection() {
        TradeCycleSourceFill longOpen = fill(51L, 151L, "BUY", "LONG", "LONG", false, "1");
        longOpen.setPositionCycleKey("shared-cycle");
        TradeCycleSourceFill shortOpen = fill(52L, 152L, "SELL", "SHORT", "SHORT", false, "2");
        shortOpen.setPositionCycleKey("shared-cycle");

        TradeCycleAssembler.Result result = TradeCycleAssembler.assemble(List.of(longOpen, shortOpen));

        assertEquals(1, result.incompleteCount());
        assertTrue(result.cycles().stream().anyMatch(cycle ->
            "LONG".equals(cycle.getPositionSide())
                && new BigDecimal("1").compareTo(cycle.getOpeningQuantity()) == 0));
        assertTrue(result.cycles().stream().anyMatch(cycle ->
            "SHORT".equals(cycle.getPositionSide())
                && "RECONCILE_REQUIRED".equals(cycle.getStatus())));
        assertEquals("UNKNOWN", result.allocations().getLast().getFillRole());
    }

    @Test
    void explicitCycleKeyCannotMergeDifferentPositionModes() {
        TradeCycleSourceFill hedgeOpen = fill(61L, 161L, "BUY", "LONG", "LONG", false, "1");
        hedgeOpen.setPositionCycleKey("shared-cycle");
        TradeCycleSourceFill oneWayOpen = fill(62L, 162L, "BUY", "LONG", "BOTH", false, "2");
        oneWayOpen.setPositionCycleKey("shared-cycle");

        TradeCycleAssembler.Result result = TradeCycleAssembler.assemble(List.of(hedgeOpen, oneWayOpen));

        assertEquals(1, result.incompleteCount());
        assertTrue(result.cycles().stream().anyMatch(cycle ->
            "LONG".equals(cycle.getPositionSide())
                && new BigDecimal("1").compareTo(cycle.getOpeningQuantity()) == 0));
        assertEquals("UNKNOWN", result.allocations().getLast().getFillRole());
    }

        @Test
    void sessionCarriesOneWayCycleAndReturnsOnlyCurrentBatchAllocations() {
        TradeCycleSourceFill open = fill(71L, 171L, "BUY", "LONG", "BOTH", false, "1");
        open.setId(71L);
        open.setFillRole("OPEN");
        open.setPositionCycleKey("stream-cycle");
        open.setCommission(new BigDecimal("0.01"));

        TradeCycleSourceFill partialClose = fill(72L, 172L, "SELL", "LONG", "BOTH", true, "0.4");
        partialClose.setId(72L);
        partialClose.setFillRole("CLOSE");
        partialClose.setPositionCycleKey("stream-cycle");
        partialClose.setCommission(new BigDecimal("0.02"));
        partialClose.setRealizedPnl(new BigDecimal("0.4"));

        TradeCycleSourceFill finalClose = fill(73L, 173L, "SELL", "LONG", "BOTH", true, "0.6");
        finalClose.setId(73L);
        finalClose.setFillRole("CLOSE");
        finalClose.setPositionCycleKey("stream-cycle");
        finalClose.setCommission(new BigDecimal("0.03"));
        finalClose.setRealizedPnl(new BigDecimal("0.6"));

        TradeCycleAssembler.Result expected = TradeCycleAssembler.assemble(List.of(open, partialClose, finalClose));
        TradeCycleAssembler.Session session = TradeCycleAssembler.newSessionAfterOrderFillPreflight();

        TradeCycleAssembler.BatchResult first = session.acceptBatch(List.of(open));
        TradeCycleAssembler.BatchResult second = session.acceptBatch(List.of(partialClose, finalClose));
        TradeCycleAssembler.Summary actual = session.finish();

        assertEquals(1, first.allocations().size());
        assertEquals(2, second.allocations().size());
        assertEquals("OPEN", first.changedCycles().getFirst().getStatus());
        assertEquals("CLOSED", second.changedCycles().getFirst().getStatus());
        assertEquals(1, actual.cycles().size());
        assertEquals(expected.incompleteCount(), actual.incompleteCount());
        assertEquals(expected.inferredCount(), actual.inferredCount());

        var expectedCycle = expected.cycles().getFirst();
        var actualCycle = actual.cycles().getFirst();
        assertEquals(expectedCycle.getOpeningQuantity().compareTo(actualCycle.getOpeningQuantity()), 0);
        assertEquals(expectedCycle.getClosingQuantity().compareTo(actualCycle.getClosingQuantity()), 0);
        assertEquals(expectedCycle.getRemainingQuantity().compareTo(actualCycle.getRemainingQuantity()), 0);
        assertEquals(expectedCycle.getRealizedPnl().compareTo(actualCycle.getRealizedPnl()), 0);
        assertEquals(expectedCycle.getCommissionByAssetJson(), actualCycle.getCommissionByAssetJson());
        assertEquals(expectedCycle.getFillCount(), actualCycle.getFillCount());
        assertEquals(expected.allocations().stream().map(TradeCycleFillRecord::getExchangeTradeId).toList(),
            java.util.stream.Stream.concat(first.allocations().stream(), second.allocations().stream())
                .map(TradeCycleFillRecord::getExchangeTradeId).toList());
    }

    @Test
    void sessionKeepsHedgeDirectionConflictGateAcrossBatches() {
        TradeCycleSourceFill longConflict = fill(81L, 181L, "SELL", "LONG", "LONG", false, "1");
        longConflict.setId(81L);
        TradeCycleSourceFill blockedLongOpen = fill(82L, 182L, "BUY", "LONG", "LONG", false, "1");
        blockedLongOpen.setId(82L);
        TradeCycleSourceFill shortOpen = fill(83L, 183L, "SELL", "SHORT", "SHORT", false, "1");
        shortOpen.setId(83L);
        TradeCycleSourceFill shortClose = fill(84L, 184L, "BUY", "SHORT", "SHORT", true, "1");
        shortClose.setId(84L);

        TradeCycleAssembler.Session session = TradeCycleAssembler.newSessionAfterOrderFillPreflight();
        TradeCycleAssembler.BatchResult first = session.acceptBatch(List.of(longConflict));
        TradeCycleAssembler.BatchResult second = session.acceptBatch(List.of(blockedLongOpen, shortOpen, shortClose));
        TradeCycleAssembler.Summary summary = session.finish();

        assertEquals(1, first.allocations().size());
        assertEquals("UNKNOWN", first.allocations().getFirst().getFillRole());
        assertFalse(second.allocations().stream().anyMatch(allocation ->
            allocation.getExchangeTradeId().equals(82L)));
        assertTrue(summary.cycles().stream().anyMatch(cycle ->
            "SHORT".equals(cycle.getPositionSide()) && "CLOSED".equals(cycle.getStatus())));
        assertEquals(1, summary.incompleteCount());
    }

    @Test
    void sessionMarksPreflightConflictAsUnknownAndRequiresMarkerToBePresent() {
        TradeCycleSourceFill inconsistent = fill(95L, 195L, "BUY", "LONG", "BOTH", false, "1");
        inconsistent.setId(950L);
        inconsistent.setSourceConflict(false);

        TradeCycleAssembler.Session session = TradeCycleAssembler.newSessionAfterOrderFillPreflight(950L);
        TradeCycleAssembler.BatchResult batch = session.acceptBatch(List.of(inconsistent));
        TradeCycleAssembler.Summary summary = session.finish();

        assertTrue(inconsistent.getSourceConflict());
        assertEquals(1, summary.incompleteCount());
        assertEquals("UNKNOWN", batch.allocations().getFirst().getFillRole());
        assertTrue(summary.cycles().stream().anyMatch(cycle ->
            "RECONCILE_REQUIRED".equals(cycle.getStatus())));

        TradeCycleAssembler.Session missingMarker = TradeCycleAssembler.newSessionAfterOrderFillPreflight(951L);
        missingMarker.acceptBatch(List.of(fill(96L, 196L, "BUY", "LONG", "BOTH", false, "1")));
        assertThrows(IllegalStateException.class, missingMarker::finish);

        TradeCycleAssembler.Session noMarker = TradeCycleAssembler.newSessionAfterOrderFillPreflight();
        TradeCycleSourceFill legacyFillWithoutId = fill(97L, 197L, "BUY", "LONG", "BOTH", false, "1");
        noMarker.acceptBatch(List.of(legacyFillWithoutId));
        assertNull(legacyFillWithoutId.getSourceConflict());
        assertEquals(0, noMarker.finish().incompleteCount());

        TradeCycleAssembler.Session duplicateMarker = TradeCycleAssembler.newSessionAfterOrderFillPreflight(952L);
        TradeCycleSourceFill duplicateFirst = fill(98L, 198L, "BUY", "LONG", "BOTH", false, "1");
        TradeCycleSourceFill duplicateSecond = fill(99L, 199L, "BUY", "LONG", "BOTH", false, "1");
        duplicateFirst.setId(952L);
        duplicateSecond.setId(952L);
        assertThrows(IllegalArgumentException.class,
            () -> duplicateMarker.acceptBatch(List.of(duplicateFirst, duplicateSecond)));
    }

    @Test
    void sessionRejectsOutOfOrderOrMixedScopeBatches() {
        TradeCycleAssembler.Session outOfOrder = TradeCycleAssembler.newSessionAfterOrderFillPreflight();
        TradeCycleSourceFill later = fill(92L, 192L, "BUY", "LONG", "BOTH", false, "1");
        TradeCycleSourceFill earlier = fill(91L, 191L, "BUY", "LONG", "BOTH", false, "1");
        later.setId(92L);
        earlier.setId(91L);
        outOfOrder.acceptBatch(List.of(later));
        assertThrows(IllegalArgumentException.class, () -> outOfOrder.acceptBatch(List.of(earlier)));

        TradeCycleAssembler.Session mixedScope = TradeCycleAssembler.newSessionAfterOrderFillPreflight();
        mixedScope.acceptBatch(List.of(fill(93L, 193L, "BUY", "LONG", "BOTH", false, "1")));
        TradeCycleSourceFill otherSymbol = fill(94L, 194L, "BUY", "LONG", "BOTH", false, "1");
        otherSymbol.setId(94L);
        otherSymbol.setSymbol("ETHUSDT");
        assertThrows(IllegalArgumentException.class, () -> mixedScope.acceptBatch(List.of(otherSymbol)));
    }

    private static TradeCycleSourceFill fill(long tradeId, long orderId, String side,
                                             String positionSide, String exchangePositionSide,
                                             boolean reduceOnly, String quantity) {
        TradeCycleSourceFill fill = new TradeCycleSourceFill();
        fill.setCredentialId(1L);
        fill.setSymbol("BTCUSDT");
        fill.setExchangeTradeId(tradeId);
        fill.setExchangeOrderId(orderId);
        fill.setSide(side);
        fill.setPositionSide(positionSide);
        fill.setExchangePositionSide(exchangePositionSide);
        fill.setReduceOnly(reduceOnly);
        fill.setClosePosition(false);
        fill.setOrderExecutedQuantity(new BigDecimal(quantity));
        fill.setQuantity(new BigDecimal(quantity));
        fill.setPrice(BigDecimal.TEN);
        fill.setCommission(BigDecimal.ZERO);
        fill.setCommissionAsset("USDT");
        fill.setRealizedPnl(BigDecimal.ZERO);
        fill.setTradeTime(LocalDateTime.of(2026, 11, 19, 10, 0).plusSeconds(tradeId));
        return fill;
    }
}
