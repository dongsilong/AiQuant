package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.market.AccountBalanceSnapshot;
import org.dromara.quant.risk.OpenCapacityService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class QuantStrategyHedgeOpeningCoordinatorTest {

    private final OpenCapacityService capacity = mock(OpenCapacityService.class);
    private final ExecutionRecordService executions = mock(ExecutionRecordService.class);
    private final QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
    private final DualHedgePositionStateService positions = mock(DualHedgePositionStateService.class);
    private final QuantStrategyHedgeOpeningCoordinator coordinator =
        new QuantStrategyHedgeOpeningCoordinator(capacity, executions, rounds, positions);

    @Test
    void staleComputeEpochFailsOnlyAnUnsentReservedLegAndReleasesItsLocalReservations() {
        QuantStrategyHedgeRound round = round();
        QuantExecutionRecord record = reservedOpen();
        when(rounds.findByIdForUpdate(11L)).thenReturn(round);
        when(executions.findForUpdate(8L, "long-open")).thenReturn(record);
        when(executions.claimReservedOpen(eq(record), anyString(), any(LocalDateTime.class), any(LocalDateTime.class)))
            .thenAnswer(invocation -> {
                record.setClaimToken(invocation.getArgument(1));
                record.setClaimUntil(invocation.getArgument(3));
                return true;
            });
        when(executions.failReservedOpen(eq(record), anyString(), anyString())).thenAnswer(invocation -> {
            assertEquals(record.getClaimToken(), invocation.getArgument(1));
            record.setExecutionStatus("FAILED");
            return true;
        });

        assertTrue(coordinator.abandonUnsentOpenForStaleComputeEpoch(11L, "LONG", 17L, 18L));

        verify(executions).claimReservedOpen(eq(record), anyString(), any(LocalDateTime.class), any(LocalDateTime.class));
        verify(executions).failReservedOpen(eq(record), anyString(), contains("COMPUTE epoch"));
        verify(capacity).releaseFailed(8L, "long-open");
        verify(positions).failUnexecutedHedgeLegOpen(7L, "LONG", "long-open", "long-open");
        verify(rounds).updateLegStatus(11L, "LONG", "FAILED", 4);
    }

    @Test
    void clearsOnlyTheExactFailedUnsentOpenAfterRelockingTheExecutionRecord() {
        QuantExecutionRecord failed = failedOpen();
        when(executions.findForUpdate(8L, "long-open")).thenReturn(failed);

        assertTrue(coordinator.clearFailedUnsentOpenPending(7L, "LONG", failed));

        verify(executions).findForUpdate(8L, "long-open");
        verify(positions).failUnexecutedHedgeLegOpen(7L, "LONG", "long-open", "long-open");
    }

    @Test
    void doesNotClearWhenTheLockedExecutionRecordIsNoLongerFailed() {
        QuantExecutionRecord expected = failedOpen();
        QuantExecutionRecord current = failedOpen();
        current.setExecutionStatus("UNKNOWN");
        when(executions.findForUpdate(8L, "long-open")).thenReturn(current);

        assertFalse(coordinator.clearFailedUnsentOpenPending(7L, "LONG", expected));

        verifyNoInteractions(positions);
    }

    @Test
    void refusesUnknownBeforeLockingTheExecutionRecord() {
        QuantExecutionRecord unknown = failedOpen();
        unknown.setExecutionStatus("UNKNOWN");

        assertFalse(coordinator.clearFailedUnsentOpenPending(7L, "LONG", unknown));

        verifyNoInteractions(executions, positions);
    }

    @Test
    void expiredSignalDoesNotModifyAnUnknownOrderEvenWithItsOriginalIdentity() {
        var round = round();
        round.setSignalEventTime(LocalDateTime.of(2026, 12, 21, 8, 30));
        var record = reservedOpen();
        record.setExecutionStatus("UNKNOWN");
        when(rounds.findByIdForUpdate(11L)).thenReturn(round);
        when(executions.findForUpdate(8L, "long-open")).thenReturn(record);

        assertFalse(coordinator.abandonUnsentOpenForExpiredSignal(11L, "LONG",
            round.getSignalEventTime().toInstant(java.time.ZoneOffset.UTC)));

        verify(executions, never()).claimReservedOpen(any(), anyString(), any(), any());
        verifyNoInteractions(capacity, positions);
    }

    private static QuantExecutionRecord failedOpen() {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setId(21L);
        record.setCredentialId(8L);
        record.setStrategyId(9L);
        record.setStrategyInstanceId(7L);
        record.setSymbol("BTCUSDT");
        record.setOperationType("OPEN");
        record.setExecutionStatus("FAILED");
        record.setTargetQuantity(new BigDecimal("0.1"));
        record.setIdempotencyKey("long-open");
        record.setClientOrderId("long-open");
        return record;
    }

    @Test
    void staleComputeEpochNeverChangesPendingOrUnknownExecution() {
        QuantStrategyHedgeRound round = round();
        QuantExecutionRecord record = reservedOpen();
        record.setExecutionStatus("UNKNOWN");
        record.setErrorMessage("response lost");
        when(rounds.findByIdForUpdate(11L)).thenReturn(round);
        when(executions.findForUpdate(8L, "long-open")).thenReturn(record);

        assertFalse(coordinator.abandonUnsentOpenForStaleComputeEpoch(11L, "LONG", 17L, 18L));

        verify(executions, never()).claimReservedOpen(any(), anyString(), any(), any());
        verify(executions, never()).failReservedOpen(any(), anyString(), anyString());
        verifyNoInteractions(capacity, positions);
        verify(rounds, never()).updateLegStatus(anyLong(), anyString(), anyString(), anyInt());
    }

    private void stoppedLeg(QuantStrategyHedgeRound r, String leg, boolean pending) {
        String key = "LONG".equals(leg) ? r.getLongIdempotencyKey() : r.getShortIdempotencyKey();
        var e = reservedOpen();
        e.setExecutionStatus("FAILED"); e.setIdempotencyKey(key); e.setClientOrderId(key);
        e.setErrorMessage(ExecutionRecordService.VERIFIED_OPEN_ABSENCE_REASON);
        when(executions.findForUpdate(8L,key)).thenReturn(e);
        var s = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        s.setInstanceId(7L); s.setLegKey(leg); s.setDirection(leg); s.setStatus(pending ? "OPEN_PENDING" : "CLOSED");
        s.setInitialPositionQty(BigDecimal.ZERO); s.setPositionQty(pending ? e.getTargetQuantity() : BigDecimal.ZERO);
        s.setPositionCycleKey("cycle-"+leg);
        if(pending) { s.setPendingAction("OPEN"); s.setPendingIdempotencyKey(key); s.setPendingClientOrderId(key); }
        when(positions.lockOpenOutcomeLeg(7L,leg)).thenReturn(s);
        when(rounds.hasZeroFillProof(r,leg,key,"cycle-"+leg,true,false)).thenReturn(true);
        doAnswer(c -> { if("LONG".equals(leg)) r.setLongLegStatus("FAILED"); else r.setShortLegStatus("FAILED");
            r.setVersion(r.getVersion()+1);return null; }).when(rounds).projectFailedOpenLeg(r,leg);
    }

    @Test
    void reconcilesHistoricalAlreadyClosedLegAndPendingLegFromTwoExactFactsWithoutRedispatch() {
        var r=round(); when(rounds.findByIdForUpdate(11L)).thenReturn(r);
        stoppedLeg(r,"LONG",true); stoppedLeg(r,"SHORT",false);
        when(rounds.finishVerifiedTerminal(r,"ABORTED")).thenAnswer(c -> {r.setStatus("ABORTED");return true;});
        assertTrue(coordinator.reconcileTerminalOpenFacts(11L));
        assertFalse(coordinator.reconcileTerminalOpenFacts(11L));
        verify(positions).failUnexecutedHedgeLegOpen(7L,"LONG","long-open","long-open");
        verify(positions,never()).failUnexecutedHedgeLegOpen(eq(7L),eq("SHORT"),anyString(),anyString());
        verify(rounds,times(1)).projectFailedOpenLeg(r,"SHORT"); verifyNoInteractions(capacity);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void mixedTerminalNeedsExactFullySettledSiblingInEitherDirection(boolean failedLong) {
        var r=round(); String failed=failedLong?"LONG":"SHORT", other=failedLong?"SHORT":"LONG";
        String key=failedLong?"short-open":"long-open"; when(rounds.findByIdForUpdate(11L)).thenReturn(r);
        if(failedLong){r.setShortLegStatus("CLOSED");r.setShortOrderId(101L);r.setShortPositionId(303L);}
        else {r.setLongLegStatus("CLOSED");r.setLongOrderId(101L);r.setLongPositionId(303L);}
        stoppedLeg(r,failed,false);
        var settled=new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        settled.setInstanceId(7L); settled.setLegKey(other);settled.setDirection(other);
        settled.setStatus("CLOSED");settled.setPositionId(303L);
        when(positions.lockOpenOutcomeLeg(7L,other)).thenReturn(settled);
        assertFalse(coordinator.reconcileTerminalOpenFacts(11L));
        verify(rounds,never()).finishVerifiedTerminal(any(),anyString());
        when(rounds.hasSettledCycle(r,other,101L,303L,key)).thenReturn(true);
        when(rounds.finishVerifiedTerminal(r,"CLOSED")).thenReturn(true);
        assertTrue(coordinator.reconcileTerminalOpenFacts(11L)); verifyNoInteractions(capacity);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"LONG,true", "SHORT,true", "LONG,false", "SHORT,false"})
    void externalCloseReusesVerifiedFailedOpenWithoutProjectingAnyLeg(String leg, boolean proven) {
        var r=round();
        if ("LONG".equals(leg)) r.setLongLegStatus("FAILED"); else r.setShortLegStatus("FAILED");
        stoppedLeg(r,leg,false);
        var key="LONG".equals(leg)?r.getLongIdempotencyKey():r.getShortIdempotencyKey();
        when(rounds.hasZeroFillProof(r,leg,key,"cycle-"+leg,true,false)).thenReturn(proven);
        assertEquals(proven,coordinator.verifyFailedClosedLegForExternalClose(r,leg));
        verify(rounds,never()).projectFailedOpenLeg(any(),anyString());
        verify(positions,never()).failUnexecutedHedgeLegOpen(anyLong(),anyString(),anyString(),anyString());
        verify(rounds,never()).finishVerifiedTerminal(any(),anyString());
        verifyNoInteractions(capacity);
    }
    
    @Test
    void externalCloseCannotTurnPendingLegIntoFailedLeg() {
        var r=round();r.setLongLegStatus("FAILED");
        stoppedLeg(r,"LONG",true);
        assertFalse(coordinator.verifyFailedClosedLegForExternalClose(r,"LONG"));
        verify(positions,never()).failUnexecutedHedgeLegOpen(anyLong(),anyString(),anyString(),anyString());
        verify(rounds,never()).projectFailedOpenLeg(any(),anyString());
    }

    @Test
    void bothClosedLegsNeedBothExactSettledCyclesAndTerminalGuards() {
        var r = round();
        r.setStatus("CLOSING");
        r.setLongLegStatus("CLOSED"); r.setShortLegStatus("CLOSED");
        r.setLongPositionId(301L); r.setShortPositionId(302L);
        r.setLongOrderId(101L); r.setShortOrderId(102L);
        when(rounds.findByIdForUpdate(11L)).thenReturn(r);
        for (String leg : java.util.List.of("LONG", "SHORT")) {
            var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
            state.setInstanceId(7L); state.setLegKey(leg); state.setDirection(leg);
            state.setStatus("CLOSED"); state.setPositionId("LONG".equals(leg) ? 301L : 302L);
            when(positions.lockOpenOutcomeLeg(7L, leg)).thenReturn(state);
        }
        when(rounds.hasSettledCycle(r, "LONG", 101L, 301L, "long-open")).thenReturn(true);
        assertFalse(coordinator.reconcileTerminalOpenFacts(11L));
        verify(rounds, never()).finishVerifiedTerminal(any(), anyString());
        when(rounds.hasSettledCycle(r, "SHORT", 102L, 302L, "short-open")).thenReturn(true);
        // Even both settled cycles must not override a pending/unknown execution or protection guard.
        when(rounds.finishVerifiedTerminal(r, "CLOSED")).thenReturn(false, true);
        assertFalse(coordinator.reconcileTerminalOpenFacts(11L));
        assertTrue(coordinator.reconcileTerminalOpenFacts(11L));
        verifyNoInteractions(executions, capacity);
        verify(rounds, never()).projectFailedOpenLeg(any(), anyString());
    }

    @Test
    void pendingOrUnknownExecutionAndPartialOrMismatchedPositionNeverReleaseScope() {
        var r=round(); when(rounds.findByIdForUpdate(11L)).thenReturn(r);
        r.setLongLegStatus("PARTIALLY_FILLED");r.setShortLegStatus("UNKNOWN");
        var e=reservedOpen();e.setExecutionStatus("UNKNOWN");e.setIdempotencyKey("short-open");e.setClientOrderId("short-open");
        when(executions.findForUpdate(8L,"short-open")).thenReturn(e);
        assertFalse(coordinator.reconcileTerminalOpenFacts(11L));
        verifyNoInteractions(positions,capacity);
        verify(rounds,never()).projectFailedOpenLeg(any(),anyString());
        verify(rounds,never()).finishVerifiedTerminal(any(),anyString());
    }

    private static QuantStrategyHedgeRound round() {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(11L);
        round.setCredentialId(8L);
        round.setStrategyId(9L);
        round.setInstanceId(7L);
        round.setSymbol("BTCUSDT");
        round.setStatus("OPENING");
        round.setVersion(4);
        round.setLongLegStatus("DISPATCHING");
        round.setShortLegStatus("DISPATCHING");
        round.setLongIdempotencyKey("long-open");
        round.setShortIdempotencyKey("short-open");
        round.setLongClientOrderId("long-open");
        round.setShortClientOrderId("short-open");
        return round;
    }

    private static QuantExecutionRecord reservedOpen() {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setId(21L);
        record.setCredentialId(8L);
        record.setStrategyId(9L);
        record.setStrategyInstanceId(7L);
        record.setSymbol("BTCUSDT");
        record.setOperationType("OPEN");
        record.setExecutionStatus("RESERVED");
        record.setTargetQuantity(new BigDecimal("0.1"));
        record.setIdempotencyKey("long-open");
        record.setClientOrderId("long-open");
        return record;
    }
}
