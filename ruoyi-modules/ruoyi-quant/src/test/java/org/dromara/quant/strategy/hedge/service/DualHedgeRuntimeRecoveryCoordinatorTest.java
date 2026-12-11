package org.dromara.quant.strategy.hedge.service;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.runtime.service.DualHedgeRuntimeAdmissionFactsService;
import org.dromara.quant.strategy.hedge.domain.QuantStrategyHedgeRound;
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
    private final DualHedgeRuntimeAdmissionFactsService admission = mock(DualHedgeRuntimeAdmissionFactsService.class);
    private final DualHedgeRuntimeRecoveryCoordinator coordinator =
        new DualHedgeRuntimeRecoveryCoordinator(executions, rounds, recovery, settlement, protection, admission);

    @Test
    void exposesPersistedUnresolvedInstancesForRuntimeRestartDiscovery() {
        when(rounds.findUnresolvedInstanceIds()).thenReturn(java.util.Set.of(7L, 8L));

        org.junit.jupiter.api.Assertions.assertEquals(java.util.Set.of(7L, 8L),
            coordinator.unresolvedInstanceIds());

        verify(rounds).findUnresolvedInstanceIds();
        verifyNoMoreInteractions(rounds);
    }

    @Test
    void degradedRoundProtectsOnlyTheRemainingOpenLeg() {
        QuantStrategyHedgeRound round = round("DEGRADED", "CLOSED", "OPEN");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);

        coordinator.reconcileManagedPositions(7L);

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
