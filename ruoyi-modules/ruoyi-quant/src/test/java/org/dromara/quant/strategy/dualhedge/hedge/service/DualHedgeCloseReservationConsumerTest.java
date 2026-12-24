package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DualHedgeCloseReservationConsumerTest {

    private final ExecutionRecordService executions = mock(ExecutionRecordService.class);
    private final QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
    private final StrategyPositionStateService positionStates = mock(StrategyPositionStateService.class);
    private final StrategyRuntimeLeaseService leases = mock(StrategyRuntimeLeaseService.class);
    private final StrategyRuntimeExecutionCapability execution = mock(StrategyRuntimeExecutionCapability.class);
    private final StrategyProtectionCapability protection = mock(StrategyProtectionCapability.class);
    private final DualHedgeCloseReservationConsumer consumer = new DualHedgeCloseReservationConsumer(
        executions, rounds, positionStates, leases, execution, protection);

    @org.junit.jupiter.api.BeforeEach
    void noFirstProfitUnlessSpecified() {
        when(positionStates.findByInstance(7L, "LONG")).thenReturn(positionState());
        when(protection.quiesceHedgeFirstTakeProfit(anyLong(), anyLong(), anyString(), anyString(), anyString()))
            .thenReturn(StrategyProtectionCapability.HedgeFirstProfitQuiescence.NONE);
    }

    @Test
    void hardStopWinsBetweenLocalSignalAndFinalDispatch() {
        var record = reservation();
        record.setClaimToken("claim-token");
        when(execution.requireRuntimeCredential(8L)).thenReturn(new RuntimeCredentialSnapshot(8L, "TESTNET", "0", 4L));
        when(leases.acquireOrRenew(7L, 8L, "BTCUSDT", 4L)).thenReturn(true);
        // The opposite leg is still open; the live LONG quantity is zero.
        when(execution.queryClosePositionsForRuntime(8L, "BTCUSDT")).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "SHORT", new BigDecimal("2"),
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null)));
        when(executions.failReservedManualClose(eq(record), eq("claim-token"),
            startsWith(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX))).thenReturn(true);

        org.junit.jupiter.api.Assertions.assertTrue(consumer.dispatch(List.of(
            new DualHedgeCloseReservationConsumer.ClaimedClose(record, "LONG", "claim-token", new BigDecimal("2")))));

        verify(execution, never()).closeReservedByRuntime(any(), anyString(), anyString(), anyLong(), any());
    }

    @Test
    void definiteReduceOnlyRejectRequestsReconciliationWithoutResending() {
        var record = reservation();
        record.setClaimToken("claim-token");
        when(execution.requireRuntimeCredential(8L)).thenReturn(new RuntimeCredentialSnapshot(8L, "TESTNET", "0", 4L));
        when(leases.acquireOrRenew(7L, 8L, "BTCUSDT", 4L)).thenReturn(true);
        when(execution.queryClosePositionsForRuntime(8L, "BTCUSDT")).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("2"),
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null)));
        when(execution.closeReservedByRuntime(record, "LONG", "claim-token", 4L, null)).thenThrow(
            new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-2022, "ReduceOnly Order is rejected."));

        org.junit.jupiter.api.Assertions.assertTrue(consumer.dispatch(List.of(
            new DualHedgeCloseReservationConsumer.ClaimedClose(record, "LONG", "claim-token", new BigDecimal("2")))));

        verify(execution).closeReservedByRuntime(record, "LONG", "claim-token", 4L, null);
        verify(executions, never()).failReservedManualClose(any(), anyString(), anyString());
        verify(executions, never()).releaseReservedManualCloseClaim(any(), anyString());
    }

    @Test
    void pendingExchangeFirstTakeProfitBlocksLocalCloseDispatch() {
        var record = reservation();
        record.setClaimToken("claim-token");
        when(execution.requireRuntimeCredential(8L)).thenReturn(new RuntimeCredentialSnapshot(8L, "TESTNET", "0", 4L));
        when(leases.acquireOrRenew(7L, 8L, "BTCUSDT", 4L)).thenReturn(true);
        when(execution.queryClosePositionsForRuntime(8L, "BTCUSDT")).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("2"),
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null)));
        when(protection.quiesceHedgeFirstTakeProfit(eq(8L), anyLong(), eq("cycle-long"), eq("BTCUSDT"), eq("LONG")))
            .thenReturn(StrategyProtectionCapability.HedgeFirstProfitQuiescence.PENDING);

        consumer.dispatch(List.of(new DualHedgeCloseReservationConsumer.ClaimedClose(
            record, "LONG", "claim-token", new BigDecimal("2"))));

        verify(execution, never()).closeReservedByRuntime(any(), anyString(), anyString(), anyLong(), any());
    }

    @Test
    void preDispatchFailureReleasesOnlyCurrentClaimAndNeverCallsCloseEntry() {
        var r = reservation(); r.setClaimToken("claim-token");
        when(execution.requireRuntimeCredential(8L)).thenThrow(new IllegalStateException("temporary read failure"));
        consumer.dispatch(List.of(new DualHedgeCloseReservationConsumer.ClaimedClose(r, "LONG", "claim-token", new BigDecimal("2"))));
        verify(executions).releaseReservedManualCloseClaim(r, "claim-token");
        verify(execution, never()).closeReservedByRuntime(any(), anyString(), anyString(), any(), any());
    }

    @Test
    void claimsOnlyTheExactClosingLegAndPositionCycle() {
        QuantStrategyHedgeRound round = round();
        QuantStrategyPositionState state = positionState();
        QuantExecutionRecord record = reservation();
        when(executions.findReservedManualCloses(eq(List.of(7L)), any(LocalDateTime.class), eq(100)))
            .thenReturn(List.of(record));
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findByIdForUpdate(10L)).thenReturn(round);
        when(positionStates.findByInstanceForUpdate(7L, "LONG")).thenReturn(state);
        when(executions.findForUpdate(8L, "close-key")).thenReturn(record);
        when(executions.claimReservedManualClose(eq(record), anyString(), any(LocalDateTime.class),
            any(LocalDateTime.class))).thenAnswer(invocation -> {
                record.setClaimToken(invocation.getArgument(1));
                record.setClaimUntil(invocation.getArgument(3));
                return true;
            });

        List<DualHedgeCloseReservationConsumer.ClaimedClose> claimed = consumer.claimReservedCloses(7L);

        assertEquals(1, claimed.size());
        assertEquals("LONG", claimed.get(0).legKey());
        assertEquals("cycle-long", record.getPositionCycleKey());
        assertEquals(claimed.get(0).claimToken(), record.getClaimToken());
        verify(positionStates).findByInstanceForUpdate(7L, "LONG");
    }

    @Test
    void dispatchesOnlyWhenTheTrustedExchangePositionMatchesThePersistedLegQuantity() {
        QuantExecutionRecord record = reservation();
        record.setClaimToken("claim-token");
        RuntimeCredentialSnapshot credential = new RuntimeCredentialSnapshot(8L, "TESTNET", "0", 4L);
        when(execution.requireRuntimeCredential(8L)).thenReturn(credential);
        when(leases.acquireOrRenew(7L, 8L, "BTCUSDT", 4L)).thenReturn(true);
        when(execution.queryClosePositionsForRuntime(8L, "BTCUSDT")).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("2.00"),
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null)));

        consumer.dispatch(List.of(new DualHedgeCloseReservationConsumer.ClaimedClose(
            record, "LONG", "claim-token", new BigDecimal("2.00"))));

        verify(execution).closeReservedByRuntime(record, "LONG", "claim-token", 4L, null);
    }

    @Test
    void doesNotDispatchWhenExchangeQuantityDiffersFromTheReservedPositionState() {
        QuantExecutionRecord record = reservation();
        record.setClaimToken("claim-token");
        RuntimeCredentialSnapshot credential = new RuntimeCredentialSnapshot(8L, "TESTNET", "0", 4L);
        when(execution.requireRuntimeCredential(8L)).thenReturn(credential);
        when(leases.acquireOrRenew(7L, 8L, "BTCUSDT", 4L)).thenReturn(true);
        when(execution.queryClosePositionsForRuntime(8L, "BTCUSDT")).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("1.99"),
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null)));

        consumer.dispatch(List.of(new DualHedgeCloseReservationConsumer.ClaimedClose(
            record, "LONG", "claim-token", new BigDecimal("2.00"))));

        verify(execution, never()).closeReservedByRuntime(any(), anyString(), anyString(), any(), any());
    }

    @Test
    void confirmedStopTriggerReservationIsConsumedDespiteProtectionRecovery() {
        var claimed = claimStopClose(false);
        assertEquals(1, claimed.size());
        stubShortExchangePosition();

        consumer.dispatch(claimed);

        verify(protection).hasActiveProtectionOrdersForPositionSide(8L, "BTCUSDT", "SHORT");
        verify(execution).closeReservedByRuntime(claimed.getFirst().record(), "SHORT", claimed.getFirst().claimToken(), 4L, null);
    }

    @Test
    void stopCloseCannotBeClaimedWhenOtherRecoveryIsPending() {
        assertEquals(List.of(), claimStopClose(true));
        verify(executions, never()).claimReservedManualClose(any(), anyString(), any(), any());
    }

    @Test
    void claimedStopCloseIsNotSentWhileExchangeProtectionIsActive() {
        var claimed = claimStopClose(false);
        assertEquals(1, claimed.size());
        stubShortExchangePosition();
        when(protection.hasActiveProtectionOrdersForPositionSide(8L, "BTCUSDT", "SHORT")).thenReturn(true);

        consumer.dispatch(claimed);

        verify(execution, never()).closeReservedByRuntime(any(), anyString(), anyString(), any(), any());
        verify(executions).releaseReservedManualCloseClaim(claimed.getFirst().record(), claimed.getFirst().claimToken());
    }

    @Test
    void immediateTriggerCloseQuiescesOnlyTheReservedLegThenRechecksExchangePosition() {
        var claimed = claimStopClose(false);
        stubShortExchangePosition();
        when(protection.hasActiveProtectionOrdersForPositionSide(8L, "BTCUSDT", "SHORT"))
            .thenReturn(true, false);
        when(protection.quiesceHedgeStopCloseProtections(8L, 502L, "cycle-short", "BTCUSDT", "SHORT"))
            .thenReturn(true);

        consumer.dispatch(claimed);

        var order = inOrder(execution, protection);
        order.verify(execution).queryPositionsForRuntime(8L);
        order.verify(protection).hasActiveProtectionOrdersForPositionSide(8L, "BTCUSDT", "SHORT");
        order.verify(protection).quiesceHedgeStopCloseProtections(8L, 502L, "cycle-short", "BTCUSDT", "SHORT");
        order.verify(protection).hasActiveProtectionOrdersForPositionSide(8L, "BTCUSDT", "SHORT");
        order.verify(execution).queryClosePositionsForRuntime(8L, "BTCUSDT");
        order.verify(execution).closeReservedByRuntime(claimed.getFirst().record(), "SHORT", claimed.getFirst().claimToken(), 4L, null);
    }

    @Test
    void noCloseIfTheOtherProtectionRemainsActiveAfterScopedCancellation() {
        var claimed = claimStopClose(false);
        stubShortExchangePosition();
        when(protection.hasActiveProtectionOrdersForPositionSide(8L, "BTCUSDT", "SHORT")).thenReturn(true);
        when(protection.quiesceHedgeStopCloseProtections(8L, 502L, "cycle-short", "BTCUSDT", "SHORT"))
            .thenReturn(true);

        consumer.dispatch(claimed);

        verify(protection, times(2)).hasActiveProtectionOrdersForPositionSide(8L, "BTCUSDT", "SHORT");
        verify(execution, never()).closeReservedByRuntime(any(), anyString(), anyString(), any(), any());
    }

    @Test
    void noCloseWhenExistingProtectionFillsDuringCancellation() {
        var claimed = claimStopClose(false);
        stubShortExchangePosition();
        var opening = new ExchangeGateway.PositionSnapshot("BTCUSDT", "SHORT", new BigDecimal("2.00"),
            BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null);
        when(execution.queryClosePositionsForRuntime(8L, "BTCUSDT")).thenReturn(List.of());
        when(protection.hasActiveProtectionOrdersForPositionSide(8L, "BTCUSDT", "SHORT")).thenReturn(true, false);
        when(protection.quiesceHedgeStopCloseProtections(8L, 502L, "cycle-short", "BTCUSDT", "SHORT"))
            .thenReturn(true);

        consumer.dispatch(claimed);

        verify(execution).queryClosePositionsForRuntime(8L, "BTCUSDT");
        verify(execution, never()).closeReservedByRuntime(any(), anyString(), anyString(), any(), any());
    }

    @Test
    void concurrentFullCloseRequiresDefinitiveRejectionBeforeDispatch() {
        var claimed = claimStopClose(false, false);
        assertEquals(1, claimed.size());
        stubShortExchangePosition();

        consumer.dispatch(claimed);
        verify(execution, never()).closeReservedByRuntime(any(), anyString(), anyString(), any(), any());

        when(protection.hasRejectedHardStop(8L, 502L, "cycle-short")).thenReturn(true);
        consumer.dispatch(claimed);

        verify(execution).closeReservedByRuntime(claimed.getFirst().record(), "SHORT", claimed.getFirst().claimToken(), 4L, null);
    }

    private List<DualHedgeCloseReservationConsumer.ClaimedClose> claimStopClose(boolean otherRecovery) {
        return claimStopClose(otherRecovery, true);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"safe", "ticket", "target", "active", "no-mark", "not-crossed", "entry-mismatch"})
    void legacyNeverSentUnprotectedHardStopRecoversOnlyWithAllIndependentEvidence(String scenario) {
        var claims = claimStopClose(false, false, true);
        assertEquals(1, claims.size());
        var c=claims.getFirst();
        stubShortExchangePosition();
        when(executions.provesNeverSentClose(eq(c.record()), eq(c.claimToken()))).thenReturn(!"ticket".equals(scenario));
        when(protection.provesPristineHedgeProtection(8L,502L,"cycle-short","BTCUSDT","SHORT")).thenReturn(!"target".equals(scenario));
        when(protection.hasAnyActiveOrderForPositionSide(8L,"BTCUSDT","SHORT")).thenReturn("active".equals(scenario));
        if (!"no-mark".equals(scenario)) when(protection.freshHedgeRecoveryMark("TESTNET","BTCUSDT")).thenReturn(
            new StrategyProtectionCapability.CloseDecisionMark(new BigDecimal("not-crossed".equals(scenario)?"10":"10.4"), java.time.Instant.now()));
        if ("entry-mismatch".equals(scenario)) when(execution.queryClosePositionsForRuntime(8L,"BTCUSDT")).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT","SHORT",new BigDecimal("2.00"),new BigDecimal("11"),BigDecimal.TEN,BigDecimal.ZERO,null,null,10,null,null)));
        consumer.dispatch(claims);
        verify(execution, times("safe".equals(scenario)?1:0)).closeReservedByRuntime(c.record(),"SHORT",c.claimToken(),4L,null);
        verify(protection, never()).quiesceHedgeStopCloseProtections(anyLong(),anyLong(),anyString(),anyString(),anyString());
        verify(protection, never()).quiesceHedgeFirstTakeProfit(anyLong(),anyLong(),anyString(),anyString(),anyString());
    }

    private List<DualHedgeCloseReservationConsumer.ClaimedClose> claimStopClose(boolean otherRecovery, boolean generatedByStop) {
        return claimStopClose(otherRecovery, generatedByStop, false);
    }

    private List<DualHedgeCloseReservationConsumer.ClaimedClose> claimStopClose(boolean otherRecovery, boolean generatedByStop, boolean legacyLocal) {
        var round = round();
        round.setLongLegStatus("CLOSED");
        round.setShortLegStatus("CLOSING");
        var record = reservation();
        record.setPositionId(502L);
        record.setPositionCycleKey("cycle-short");
        record.setTargetQuantity(new BigDecimal("2.00"));
        if (legacyLocal) record.setIdempotencyKey("dh-exit:legacy-unprotected");
        if (generatedByStop) {
            record.setIdempotencyKey("dualhedge-stop-trigger:502:cycle-short");
            record.setClientOrderId("QHST502");
        }
        var state = positionState();
        state.setPositionId(502L);
        state.setPositionCycleKey("cycle-short");
        state.setEntryPrice(BigDecimal.TEN); state.setFrozenLeverage(10);
        state.setLegKey("SHORT");
        state.setDirection("SHORT");
        state.setPendingAction("CLOSE");
        state.setPendingIdempotencyKey(record.getIdempotencyKey());
        state.setPendingClientOrderId(record.getClientOrderId());
        state.setRecoveryRequired(true);
        state.setProtectionRecoveryRequired(true);
        state.setOtherRecoveryRequired(otherRecovery);
        when(executions.findReservedManualCloses(eq(List.of(7L)), any(LocalDateTime.class), eq(100))).thenReturn(List.of(record));
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findByIdForUpdate(10L)).thenReturn(round);
        when(executions.findForUpdate(8L, record.getIdempotencyKey())).thenReturn(record);
        when(positionStates.findByInstanceForUpdate(7L, "SHORT")).thenReturn(state);
        when(positionStates.findByInstance(7L, "SHORT")).thenReturn(state);
        when(executions.claimReservedManualClose(eq(record), anyString(), any(LocalDateTime.class),
            any(LocalDateTime.class))).thenAnswer(call -> {
                record.setClaimToken(call.getArgument(1));
                return true;
            });
        return consumer.claimReservedCloses(7L);
    }

    private void stubShortExchangePosition() {
        when(execution.requireRuntimeCredential(8L)).thenReturn(new RuntimeCredentialSnapshot(8L, "TESTNET", "0", 4L));
        when(leases.acquireOrRenew(7L, 8L, "BTCUSDT", 4L)).thenReturn(true);
        var snapshots = List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "SHORT", new BigDecimal("2.00"),
            BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null));
        when(execution.queryPositionsForRuntime(8L)).thenReturn(snapshots);
        when(execution.queryClosePositionsForRuntime(8L, "BTCUSDT")).thenReturn(snapshots);
    }

    private static QuantStrategyHedgeRound round() {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(10L);
        round.setCredentialId(8L);
        round.setStrategyId(9L);
        round.setInstanceId(7L);
        round.setSymbol("BTCUSDT");
        round.setStatus("CLOSING");
        round.setLongLegStatus("CLOSING");
        round.setShortLegStatus("OPEN");
        round.setLongPositionId(501L);
        round.setShortPositionId(502L);
        return round;
    }

    private static QuantStrategyPositionState positionState() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(7L);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setStatus("EXIT_PENDING");
        state.setPositionId(501L);
        state.setPositionCycleKey("cycle-long");
        state.setPositionQty(new BigDecimal("2.00"));
        state.setPendingAction("FIRST_TAKE_PROFIT");
        state.setPendingIdempotencyKey("close-key");
        state.setPendingClientOrderId("close-client");
        state.setRecoveryRequired(false);
        state.setUnsafeRecovery(false);
        return state;
    }

    private static QuantExecutionRecord reservation() {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setId(90L);
        record.setCredentialId(8L);
        record.setStrategyId(9L);
        record.setStrategyInstanceId(7L);
        record.setOperationType("CLOSE");
        record.setSymbol("BTCUSDT");
        record.setPositionId(501L);
        record.setPositionCycleKey("cycle-long");
        record.setTargetQuantity(BigDecimal.ONE);
        record.setIdempotencyKey("close-key");
        record.setClientOrderId("close-client");
        record.setExecutionStatus("RESERVED");
        return record;
    }
}
