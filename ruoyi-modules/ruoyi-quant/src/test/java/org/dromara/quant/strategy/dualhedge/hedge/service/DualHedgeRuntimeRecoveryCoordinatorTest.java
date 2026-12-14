package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.strategy.dualhedge.DualHedgeRuntimeAdmissionFactsService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.Mockito.*;

class DualHedgeRuntimeRecoveryCoordinatorTest {

    private final ExecutionRecordService executions = mock(ExecutionRecordService.class);
    private final QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
    private final QuantStrategyHedgeRecoveryService recovery = mock(QuantStrategyHedgeRecoveryService.class);
    private final QuantStrategyHedgeCloseSettlementCoordinator settlement =
        mock(QuantStrategyHedgeCloseSettlementCoordinator.class);
    private final DualHedgeProtectionCoordinator protection = mock(DualHedgeProtectionCoordinator.class);
    private final DualHedgeCloseReservationConsumer closeReservations =
        mock(DualHedgeCloseReservationConsumer.class);
    private final DualHedgeRuntimeAdmissionFactsService admission = mock(DualHedgeRuntimeAdmissionFactsService.class);
    private final DualHedgeRuntimeRecoveryCoordinator coordinator =
        new DualHedgeRuntimeRecoveryCoordinator(executions, rounds, recovery, settlement, protection, closeReservations, admission);

    @Test
    void exposesPersistedUnresolvedInstancesForRuntimeRestartDiscovery() {
        when(rounds.findUnresolvedInstanceIds()).thenReturn(java.util.Set.of(7L, 8L));

        org.junit.jupiter.api.Assertions.assertEquals(java.util.Set.of(7L, 8L),
            coordinator.unresolvedInstanceIds());

        verify(rounds).findUnresolvedInstanceIds();
        verifyNoMoreInteractions(rounds);
    }

    @Test
    void exposesUnresolvedRoundOwnershipByStrategyIdAfterInstanceDeletion() {
        when(rounds.hasUnresolvedRoundsForStrategy(20L)).thenReturn(true);

        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasUnresolvedRoundsForStrategy(20L));

        verify(rounds).hasUnresolvedRoundsForStrategy(20L);
        verifyNoMoreInteractions(rounds);
    }

    @Test
    void degradedRoundProtectsOnlyTheRemainingOpenLeg() {
        QuantStrategyHedgeRound round = round("DEGRADED", "CLOSED", "OPEN");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(closeReservations.claimReservedCloses(7L)).thenReturn(List.of());

        coordinator.reconcileManagedPositions(7L);

        verify(closeReservations).claimReservedCloses(7L);
        verify(closeReservations).dispatch(anyList());
        verify(protection).ensureHardStop(11L, "SHORT");
        verify(protection, never()).ensureHardStop(11L, "LONG");
        verifyNoInteractions(settlement, executions, recovery, admission);
    }

    @Test
    void oneLegProtectionFailureDoesNotPreventTheOtherOpenLegFromBeingManaged() {
        QuantStrategyHedgeRound round = round("OPEN", "OPEN", "OPEN");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(protection.ensureHardStop(11L, "LONG"))
            .thenThrow(new IllegalStateException("LONG protection unavailable"));

        coordinator.reconcileManagedPositions(7L);

        verify(protection).ensureHardStop(11L, "LONG");
        verify(protection).ensureHardStop(11L, "SHORT");
    }

    @Test
    void roundBecomesOpenOnlyAfterBothOpenLegHardStopsAreConfirmed() {
        QuantStrategyHedgeRound round = round("DEGRADED", "OPEN", "OPEN");
        round.setVersion(4);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(protection.ensureHardStop(11L, "LONG")).thenReturn(true);
        when(protection.ensureHardStop(11L, "SHORT")).thenReturn(true);

        coordinator.reconcileManagedPositions(7L);

        verify(rounds).transition(11L, "DEGRADED", "OPEN", 4);
    }

    @Test
    void openRoundIsDegradedWhenEitherLegHardStopIsNotConfirmed() {
        QuantStrategyHedgeRound round = round("OPEN", "OPEN", "OPEN");
        round.setVersion(5);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(protection.ensureHardStop(11L, "LONG")).thenReturn(true);
        when(protection.ensureHardStop(11L, "SHORT")).thenReturn(false);

        coordinator.reconcileManagedPositions(7L);

        verify(rounds).transition(11L, "OPEN", "DEGRADED", 5);
    }

    @Test
    void settlesClosingLegThenProtectsRemainingOpenLegFromFreshRoundState() {
        QuantStrategyHedgeRound closing = round("CLOSING", "CLOSING", "OPEN");
        QuantStrategyHedgeRound settled = round("DEGRADED", "CLOSED", "OPEN");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(closing));
        when(rounds.findById(11L)).thenReturn(settled);

        coordinator.reconcileManagedPositions(7L);

        verify(settlement).settle(11L, "LONG");
        verify(protection).ensureHardStop(11L, "SHORT");
        verify(protection, never()).ensureHardStop(11L, "LONG");
    }

    @Test
    void periodicManagedReconciliationRecoversBothTerminalConfirmedOpenLegs() {
        QuantStrategyHedgeRound round = round("OPENING", "ACCEPTED", "ACCEPTED");
        round.setCredentialId(9L);
        round.setLongIdempotencyKey("long-open-key");
        round.setShortIdempotencyKey("short-open-key");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(executions.find(9L, "long-open-key")).thenReturn(recoveredExecution(101L));
        when(executions.find(9L, "short-open-key")).thenReturn(recoveredExecution(102L));

        coordinator.reconcileManagedPositions(7L);

        verify(recovery).recoverConfirmedOpenLeg(11L, "LONG");
        verify(recovery).recoverConfirmedOpenLeg(11L, "SHORT");
        verify(protection, never()).ensureHardStop(anyLong(), anyString());
    }

    @Test
    void oneLegRecoveryFailureDoesNotPreventTheOtherTerminalLegFromRecovering() {
        QuantStrategyHedgeRound round = round("OPENING", "ACCEPTED", "ACCEPTED");
        round.setCredentialId(9L);
        round.setLongIdempotencyKey("long-open-key");
        round.setShortIdempotencyKey("short-open-key");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(executions.find(9L, "long-open-key")).thenReturn(recoveredExecution(101L));
        when(executions.find(9L, "short-open-key")).thenReturn(recoveredExecution(102L));
        doThrow(new IllegalStateException("LONG fill attribution pending"))
            .when(recovery).recoverConfirmedOpenLeg(11L, "LONG");

        coordinator.reconcileManagedPositions(7L);

        verify(recovery).recoverConfirmedOpenLeg(11L, "LONG");
        verify(recovery).recoverConfirmedOpenLeg(11L, "SHORT");
    }

    private org.dromara.quant.execution.domain.QuantExecutionRecord recoveredExecution(Long orderId) {
        org.dromara.quant.execution.domain.QuantExecutionRecord execution =
            new org.dromara.quant.execution.domain.QuantExecutionRecord();
        execution.setExecutionStatus("RECOVERED");
        execution.setExchangeOrderId(orderId);
        execution.setExchangeOrderStatus("FILLED");
        return execution;
    }

    @Test
    void ignoresRoundReturnedForAnotherInstanceBeforeSettlingOrProtectingIt() {
        QuantStrategyHedgeRound foreign = round("CLOSING", "CLOSING", "OPEN");
        foreign.setInstanceId(99L);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(foreign));

        coordinator.reconcileManagedPositions(7L);

        verify(rounds, never()).findById(anyLong());
        verifyNoInteractions(protection, settlement, executions, recovery, admission);
    }

    @Test
    void rejectsMissingInstanceIdBeforeReadingRounds() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> coordinator.reconcileManagedPositions(null));
        verifyNoInteractions(rounds, protection, settlement);
    }

    private QuantStrategyHedgeRound round(String status, String longStatus, String shortStatus) {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(11L);
        round.setInstanceId(7L);
        round.setStatus(status);
        round.setLongLegStatus(longStatus);
        round.setShortLegStatus(shortStatus);
        return round;
    }
}
