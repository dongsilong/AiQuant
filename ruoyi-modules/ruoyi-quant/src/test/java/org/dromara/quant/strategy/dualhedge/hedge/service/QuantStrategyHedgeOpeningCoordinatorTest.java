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
