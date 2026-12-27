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
    void bothPendingClosesBlockStartupUntilAConfirmedLegCanBeManaged() {
        var longState = position("EXIT_PENDING", "1");
        longState.setPositionId(41L);
        longState.setPendingAction("CLOSE");
        var shortState = position("EXIT_PENDING", "1");
        shortState.setPositionId(42L);
        shortState.setPendingAction("CLOSE");
        var round = new QuantStrategyHedgeRound();
        round.setStatus("CLOSING");
        round.setLongLegStatus("CLOSING");
        round.setLongPositionId(41L);
        round.setShortLegStatus("CLOSING");
        round.setShortPositionId(42L);
        when(positions.findByInstance(33L, "LONG")).thenReturn(longState);
        when(positions.findByInstance(33L, "SHORT")).thenReturn(shortState);
        when(rounds.findUnfinishedByInstance(33L)).thenReturn(List.of(round));

        var blocked = service.inspect(33L);
        assertEquals(DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED, blocked.classification());
        assertTrue(blocked.runtimeAdmission(true).isEmpty());

        longState.setStatus("OPEN");
        longState.setPendingAction(null);
        round.setLongLegStatus("OPEN");
        var admission = service.inspect(33L).runtimeAdmission(true).orElseThrow();
        assertTrue(admission.allowPositionManagement());
        assertFalse(admission.allowNewEntries());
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
    void independentFirstProfitReservationResumesOnlyManagementAfterRestart() {
        var state=position("EXIT_PENDING","2");
        state.setInstanceId(33L);state.setLegKey("SHORT");state.setDirection("SHORT");state.setPositionId(42L);
        state.setPositionCycleKey("cycle-short");state.setPendingAction("FIRST_TAKE_PROFIT");
        state.setInitialPositionQty(new BigDecimal("2"));state.setEntryPrice(BigDecimal.TEN);state.setFrozenLeverage(10);
        state.setFirstTakeProfitTargetQty(BigDecimal.ONE);state.setProtectionRecoveryRequired(true);state.setRecoveryRequired(true);
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}");
        String key=org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeIndependentFirstProfitIntent.key();
        String client=org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeIndependentFirstProfitIntent.client(key);
        state.setPendingIdempotencyKey(key);state.setPendingClientOrderId(client);
        var round=new QuantStrategyHedgeRound();round.setInstanceId(33L);round.setCredentialId(3L);round.setStrategyId(2L);
        round.setSymbol("FRAXUSDT");round.setStatus("CLOSING");round.setLongLegStatus("CLOSED");
        round.setShortLegStatus("CLOSING");round.setShortPositionId(42L);
        var execution=new QuantExecutionRecord();execution.setId(51L);execution.setStrategyInstanceId(33L);
        execution.setStrategyId(2L);execution.setCredentialId(3L);execution.setSymbol("FRAXUSDT");execution.setPositionId(42L);
        execution.setPositionCycleKey("cycle-short");execution.setOperationType("CLOSE");execution.setExecutionStatus("RESERVED");
        execution.setTargetQuantity(BigDecimal.ONE);execution.setIdempotencyKey(key);execution.setClientOrderId(client);
        var trigger=org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(state,new BigDecimal("9.9"),java.time.Instant.now(),"PRECHECK_MARK");
        execution.setCloseTriggerMarkPrice(trigger.markPrice());execution.setCloseTriggerAtEpochMs(trigger.markAtEpochMs());
        execution.setCloseTriggerLeverage(trigger.leverage());execution.setCloseTriggerReturnRate(trigger.returnRate());execution.setCloseTriggerSource(trigger.source());
        when(positions.findByInstance(33L,"SHORT")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(33L)).thenReturn(List.of(round));
        when(executions.findUnresolvedByStrategyInstance(33L)).thenReturn(List.of(execution));
        var admission=service.inspect(33L).runtimeAdmission(true).orElseThrow();
        assertTrue(admission.allowPositionManagement());assertFalse(admission.allowNewEntries());
        execution.setExecutionStatus("UNKNOWN");
        assertTrue(service.inspect(33L).runtimeAdmission(true).isEmpty());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"CLOSE", "FIRST_TAKE_PROFIT"})
    void lastLegUnsentReservationMayResumeManagementOnly(String action) {
        boolean full = "CLOSE".equals(action);
        var state = position("EXIT_PENDING", "3");
        state.setInstanceId(33L);
        state.setLegKey("SHORT");
        state.setDirection("SHORT");
        state.setPositionId(42L);
        state.setPositionCycleKey("cycle-short");
        state.setPendingAction(action);
        state.setFirstTakeProfitTargetQty(new BigDecimal("2"));
        state.setFirstTakeProfitExecutedQty(BigDecimal.ONE);
        state.setPendingIdempotencyKey((full ? "dh-exit:" : "dh-first-tp:") + java.util.UUID.randomUUID());
        state.setPendingClientOrderId(java.util.UUID.randomUUID().toString());
        var round = new QuantStrategyHedgeRound();
        round.setId(8L);
        round.setInstanceId(33L);
        round.setCredentialId(3L);
        round.setStrategyId(2L);
        round.setSymbol("BTCUSDT");
        round.setStatus("CLOSING");
        round.setLongLegStatus("CLOSED");
        round.setShortLegStatus("CLOSING");
        round.setShortPositionId(42L);
        var record = new QuantExecutionRecord();
        record.setId(51L);
        record.setStrategyInstanceId(33L);
        record.setStrategyId(2L);
        record.setCredentialId(3L);
        record.setSymbol("BTCUSDT");
        record.setPositionId(42L);
        record.setPositionCycleKey("cycle-short");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("RESERVED");
        record.setTargetQuantity(full ? new BigDecimal("3") : BigDecimal.ONE);
        record.setIdempotencyKey(state.getPendingIdempotencyKey());
        record.setClientOrderId(state.getPendingClientOrderId());
        when(positions.findByInstance(33L, "SHORT")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(33L)).thenReturn(List.of(round));
        when(executions.findUnresolvedByStrategyInstance(33L)).thenReturn(List.of(record));

        var admission = service.inspect(33L).runtimeAdmission(false).orElseThrow();
        assertTrue(admission.allowPositionManagement());
        assertFalse(service.inspect(33L).runtimeAdmission(true).orElseThrow().allowNewEntries());
        for (var status : List.of("PENDING", "UNKNOWN")) {
            record.setExecutionStatus(status);
            assertTrue(service.inspect(33L).runtimeAdmission(true).isEmpty());
        }
        record.setExecutionStatus("RESERVED");
        record.setPositionCycleKey("previous");
        assertTrue(service.inspect(33L).runtimeAdmission(true).isEmpty());
        record.setPositionCycleKey("cycle-short");
        record.setClientOrderId("different");
        assertTrue(service.inspect(33L).runtimeAdmission(true).isEmpty());
        record.setClientOrderId(state.getPendingClientOrderId());
        record.setTargetQuantity(new BigDecimal("2"));
        assertTrue(service.inspect(33L).runtimeAdmission(true).isEmpty());
    }

    @Test
    void exactReservedStopCloseCanResumeInManagementModeAfterRestart() {
        var state = position("EXIT_PENDING", "2");
        state.setInstanceId(33L);
        state.setLegKey("SHORT");
        state.setDirection("SHORT");
        state.setPositionId(42L);
        state.setPositionCycleKey("cycle-short");
        state.setPendingAction("CLOSE");
        state.setPendingIdempotencyKey("dualhedge-stop-trigger:42:cycle-short");
        state.setPendingClientOrderId("QHST42");
        state.setProtectionRecoveryRequired(true);
        state.setRecoveryRequired(true);
        var round = new QuantStrategyHedgeRound();
        round.setInstanceId(33L);
        round.setCredentialId(3L);
        round.setStrategyId(2L);
        round.setSymbol("FRAXUSDT");
        round.setStatus("CLOSING");
        round.setLongLegStatus("CLOSED");
        round.setShortLegStatus("CLOSING");
        round.setShortPositionId(42L);
        var execution = new QuantExecutionRecord();
        execution.setId(51L);
        execution.setStrategyInstanceId(33L);
        execution.setStrategyId(2L);
        execution.setCredentialId(3L);
        execution.setSymbol("FRAXUSDT");
        execution.setPositionId(42L);
        execution.setPositionCycleKey("cycle-short");
        execution.setOperationType("CLOSE");
        execution.setExecutionStatus("RESERVED");
        execution.setTargetQuantity(new BigDecimal("2"));
        execution.setIdempotencyKey(state.getPendingIdempotencyKey());
        execution.setClientOrderId(state.getPendingClientOrderId());
        when(positions.findByInstance(33L, "SHORT")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(33L)).thenReturn(List.of(round));
        when(executions.findUnresolvedByStrategyInstance(33L)).thenReturn(List.of(execution));

        var admission = service.inspect(33L).runtimeAdmission(true).orElseThrow();
        assertTrue(admission.allowPositionManagement());
        assertFalse(admission.allowNewEntries());

        execution.setExecutionStatus("UNKNOWN");
        assertTrue(service.inspect(33L).runtimeAdmission(true).isEmpty());
        execution.setExecutionStatus("RESERVED");
        state.setOtherRecoveryRequired(true);
        assertTrue(service.inspect(33L).runtimeAdmission(true).isEmpty());
        state.setOtherRecoveryRequired(false);
        state.setProtectionRecoveryRequired(false);
        state.setRecoveryRequired(false);
        assertFalse(service.inspect(33L).runtimeAdmission(true).orElseThrow().allowNewEntries());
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
