package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.runtime.service.StrategyPositionStateService;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeRoundService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DualHedgeRuntimeAdmissionFactsServiceTest {
    private final StrategyPositionStateService positions = mock(StrategyPositionStateService.class);
    private final QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
    private final ExecutionRecordService executions = mock(ExecutionRecordService.class);
    private final DualHedgeRuntimeAdmissionFactsService service =
        new DualHedgeRuntimeAdmissionFactsService(positions, rounds, executions);

    @Test
    void clearInstanceMayStartSignalCalculationOnlyWhenAllFactsAreAbsent() {
        when(rounds.findUnfinishedByInstance(1L)).thenReturn(List.of());
        when(executions.findUnresolvedByStrategyInstance(1L)).thenReturn(List.of());

        var result = service.inspect(1L);

        assertEquals(DualHedgeRuntimeAdmissionFactsService.Classification.CLEAR, result.classification());
        assertTrue(result.mayStartSignalCalculation());
        verify(positions).findByInstance(1L, "LONG");
        verify(positions).findByInstance(1L, "SHORT");
    }

    @Test
    void openPositionRequiresPositionManagementAndCannotStartNewSignalCalculation() {
        QuantStrategyPositionState state = position("OPEN", "0.25");
        when(positions.findByInstance(2L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(2L)).thenReturn(List.of());
        when(executions.findUnresolvedByStrategyInstance(2L)).thenReturn(List.of());

        var result = service.inspect(2L);

        assertEquals(DualHedgeRuntimeAdmissionFactsService.Classification.POSITION_MANAGEMENT_REQUIRED,
            result.classification());
        assertFalse(result.mayStartSignalCalculation());
    }

    @Test
    void confirmedOpenLegKeepsManagementAdmissionWhileOtherLegExecutionIsUnknown() {
        QuantStrategyPositionState longState = position("OPEN", "0.25");
        longState.setPositionId(21L);
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setStatus("DEGRADED");
        round.setLongLegStatus("OPEN");
        round.setLongPositionId(21L);
        round.setShortLegStatus("UNKNOWN");
        round.setShortIdempotencyKey("short-key");
        round.setShortClientOrderId("short-client");
        QuantExecutionRecord unknown = new QuantExecutionRecord();
        unknown.setIdempotencyKey("short-key");
        unknown.setClientOrderId("short-client");
        unknown.setExecutionStatus("UNKNOWN");
        when(positions.findByInstance(31L, "LONG")).thenReturn(longState);
        when(rounds.findUnfinishedByInstance(31L)).thenReturn(List.of(round));
        when(executions.findUnresolvedByStrategyInstance(31L)).thenReturn(List.of(unknown));

        var result = service.inspect(31L);

        assertEquals(DualHedgeRuntimeAdmissionFactsService.Classification.POSITION_MANAGEMENT_REQUIRED,
            result.classification());
        var admission = result.runtimeAdmission(true).orElseThrow();
        assertFalse(admission.allowNewEntries());
        assertTrue(admission.allowPositionManagement());
    }

    @Test
    void degradedRoundWithOneClosedLegKeepsManagementAdmissionForRemainingOpenLeg() {
        QuantStrategyPositionState longState = position("CLOSED", "0");
        longState.setPositionId(41L);
        QuantStrategyPositionState shortState = position("OPEN", "0.18");
        shortState.setPositionId(42L);
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setStatus("DEGRADED");
        round.setLongLegStatus("CLOSED");
        round.setLongPositionId(41L);
        round.setShortLegStatus("OPEN");
        round.setShortPositionId(42L);

        when(positions.findByInstance(32L, "LONG")).thenReturn(longState);
        when(positions.findByInstance(32L, "SHORT")).thenReturn(shortState);
        when(rounds.findUnfinishedByInstance(32L)).thenReturn(List.of(round));
        when(executions.findUnresolvedByStrategyInstance(32L)).thenReturn(List.of());

        var result = service.inspect(32L);

        assertEquals(DualHedgeRuntimeAdmissionFactsService.Classification.POSITION_MANAGEMENT_REQUIRED,
            result.classification());
        var admission = result.runtimeAdmission(true).orElseThrow();
        assertFalse(admission.allowNewEntries());
        assertTrue(admission.allowPositionManagement());
    }

    @Test
    void closedPositionWithProtectionRecoveryStillRequiresRecovery() {
        QuantStrategyPositionState state = position("CLOSED", "0");
        state.setProtectionRecoveryRequired(true);
        when(positions.findByInstance(3L, "SHORT")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(3L)).thenReturn(List.of());
        when(executions.findUnresolvedByStrategyInstance(3L)).thenReturn(List.of());

        var result = service.inspect(3L);

        assertEquals(DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED,
            result.classification());
    }

    @Test
    void openRoundWithMismatchedPositionIdentityIsRejectedAsConflict() {
        QuantStrategyPositionState state = position("OPEN", "0.25");
        state.setPositionId(10L);
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setStatus("OPEN");
        round.setLongLegStatus("OPEN");
        round.setLongPositionId(11L);
        round.setShortLegStatus("OPEN");
        round.setShortPositionId(22L);
        QuantStrategyPositionState shortState = position("OPEN", "0.30");
        shortState.setPositionId(22L);
        when(positions.findByInstance(4L, "LONG")).thenReturn(state);
        when(positions.findByInstance(4L, "SHORT")).thenReturn(shortState);
        when(rounds.findUnfinishedByInstance(4L)).thenReturn(List.of(round));
        when(executions.findUnresolvedByStrategyInstance(4L)).thenReturn(List.of());

        var result = service.inspect(4L);

        assertEquals(DualHedgeRuntimeAdmissionFactsService.Classification.CONFLICT, result.classification());
    }

    @Test
    void unresolvedExecutionIntentBlocksRuntimeAdmission() {
        when(rounds.findUnfinishedByInstance(5L)).thenReturn(List.of());
        when(executions.findUnresolvedByStrategyInstance(5L)).thenReturn(List.of(new QuantExecutionRecord()));

        var result = service.inspect(5L);

        assertEquals(DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED,
            result.classification());
    }

    @Test
    void mapsClearFactsToEntryAdmissionOnlyWhenTradingIsAllowed() {
        var clear = new DualHedgeRuntimeAdmissionFactsService.Inspection(
            6L, DualHedgeRuntimeAdmissionFactsService.Classification.CLEAR,
            null, null, List.of(), List.of());

        assertTrue(clear.runtimeAdmission(true).orElseThrow().allowNewEntries());
        assertTrue(clear.runtimeAdmission(true).orElseThrow().allowPositionManagement());
        assertTrue(clear.runtimeAdmission(false).isEmpty());
    }

    @Test
    void mapsOpenPositionFactsToManagementOnlyAdmission() {
        var position = new DualHedgeRuntimeAdmissionFactsService.Inspection(
            7L, DualHedgeRuntimeAdmissionFactsService.Classification.POSITION_MANAGEMENT_REQUIRED,
            position("OPEN", "1"), null, List.of(), List.of());

        var admission = position.runtimeAdmission(true).orElseThrow();

        assertFalse(admission.allowNewEntries());
        assertTrue(admission.allowPositionManagement());
    }

    @Test
    void recoveryAndConflictFactsNeverProduceRuntimeAdmission() {
        for (var classification : List.of(
            DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED,
            DualHedgeRuntimeAdmissionFactsService.Classification.CONFLICT)) {
            var inspection = new DualHedgeRuntimeAdmissionFactsService.Inspection(
                8L, classification, null, null, List.of(), List.of());

            assertTrue(inspection.runtimeAdmission(true).isEmpty());
        }
    }

    @Test
    void nullInstanceIdIsRejectedBeforeReadingAnyFacts() {
        assertThrows(IllegalArgumentException.class, () -> service.inspect(null));
        verifyNoInteractions(positions, rounds, executions);
    }

    private QuantStrategyPositionState position(String status, String quantity) {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setStatus(status);
        state.setPositionQty(new BigDecimal(quantity));
        state.setRecoveryRequired(false);
        state.setUnsafeRecovery(false);
        state.setOtherRecoveryRequired(false);
        state.setOtherUnsafeRecovery(false);
        state.setProtectionRecoveryRequired(false);
        state.setProtectionUnsafeRecovery(false);
        return state;
    }
}
