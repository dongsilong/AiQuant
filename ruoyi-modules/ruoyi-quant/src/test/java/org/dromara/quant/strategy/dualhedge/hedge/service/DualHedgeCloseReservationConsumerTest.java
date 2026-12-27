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

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"safe","entry-storage-rounding","entry-next-unit","busy","unknown","entry","quantity","unsafe","other-close","live","second-proof","bad-trigger","hard-stop","hard-stop-busy"})
    void independentFirstProfitNeedsTwoProofsAndExactReservedPartialOwnership(String scenario) throws Exception {
        var record=reservation(); record.setClaimToken("claim-token");
        var state=positionState();state.setInitialPositionQty(new BigDecimal("2"));
        state.setFirstTakeProfitTargetQty(BigDecimal.ONE);state.setEntryPrice(BigDecimal.TEN);state.setFrozenLeverage(10);
        state.setRecoveryRequired(true);state.setProtectionRecoveryRequired(true);
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}");
        state.setOtherUnsafeRecovery("unsafe".equals(scenario));
        String key=DualHedgeIndependentFirstProfitIntent.key(),client=DualHedgeIndependentFirstProfitIntent.client(key);
        record.setIdempotencyKey(key);record.setClientOrderId(client);
        state.setPendingIdempotencyKey(key);state.setPendingClientOrderId(client);
        var trig=org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(state,new BigDecimal("10.1"),java.time.Instant.now(),"PRECHECK_MARK");
        record.setCloseTriggerMarkPrice(trig.markPrice()); record.setCloseTriggerAtEpochMs(trig.markAtEpochMs());
        record.setCloseTriggerLeverage(trig.leverage());record.setCloseTriggerReturnRate("bad-trigger".equals(scenario)?BigDecimal.ZERO:trig.returnRate());
        record.setCloseTriggerSource(trig.source());
        if ("hard-stop".equals(scenario)||"hard-stop-busy".equals(scenario)) {
            var stop=org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(state,new BigDecimal("9.9"),java.time.Instant.now(),"REALTIME_MARK");
            var params=new java.util.LinkedHashMap<>(org.dromara.quant.util.QuantJsonMapper.readMapOrThrow(state.getStrategyParamsSnapshot()));
            params.put("_hedgeDeferredFullExit",java.util.Map.of("cycle","cycle-long","hardStop",true,"time",stop.markAtEpochMs(),"trigger",stop.toMap()));
            state.setStrategyParamsSnapshot(org.dromara.quant.util.QuantJsonMapper.writeMap(params));
            when(executions.failReservedManualClose(eq(record),eq("claim-token"),startsWith(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX))).thenReturn(true);
        }
        when(positionStates.findByInstance(7L,"LONG")).thenReturn(state);
        when(execution.requireRuntimeCredential(8L)).thenReturn(new RuntimeCredentialSnapshot(8L,"live".equals(scenario)?"LIVE":"TESTNET","0",4L));
        when(leases.acquireOrRenew(7L,8L,"BTCUSDT",4L)).thenReturn(true);
        when(executions.provesNeverSentClose(record,"claim-token")).thenReturn(!"unknown".equals(scenario));
        when(protection.provesIndependentFirstProfitSafe(eq(8L),eq(7L),eq(501L),eq("cycle-long"),eq("BTCUSDT"),eq("LONG"),any()))
            .thenReturn(!"busy".equals(scenario)&&!"hard-stop-busy".equals(scenario),!"second-proof".equals(scenario));
        when(execution.queryClosePositionsForRuntime(8L,"BTCUSDT")).thenReturn(List.of(new ExchangeGateway.PositionSnapshot(
            "BTCUSDT","LONG",new BigDecimal("quantity".equals(scenario)?"1":"2.00"),new BigDecimal("entry".equals(scenario)?"11":"entry-storage-rounding".equals(scenario)?"10.0000000049":"entry-next-unit".equals(scenario)?"10.0000000051":"10"),
            BigDecimal.TEN,BigDecimal.ZERO,null,null,10,null,null)));
        if ("other-close".equals(scenario)) {
            var competing=reservation(); competing.setId(91L);
            when(executions.findUnresolvedByStrategyInstance(7L)).thenReturn(List.of(competing));
        }
        consumer.dispatch(List.of(new DualHedgeCloseReservationConsumer.ClaimedClose(record,"LONG","claim-token",new BigDecimal("2.00"))));
        verify(execution,times("safe".equals(scenario)||"entry-storage-rounding".equals(scenario)?1:0)).closeReservedByRuntime(record,"LONG","claim-token",4L,null);
        if ("hard-stop".equals(scenario)||"hard-stop-busy".equals(scenario)) verify(executions).failReservedManualClose(eq(record),eq("claim-token"),startsWith(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX));
        verify(protection,never()).quiesceHedgeFirstTakeProfit(anyLong(),anyLong(),anyString(),anyString(),anyString());
        verify(protection,never()).quiesceHedgeStopCloseProtections(anyLong(),anyLong(),anyString(),anyString(),anyString());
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

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"flat", "unknown-ticket", "active-order", "reopened", "uncertain"})
    void flatLegRetiresOnlyNeverSentReservationAndRequestsReconciliation(String scenario) {
        var claims=claimStopClose(false,false,true);
        var c=claims.getFirst();
        stubShortExchangePosition();
        when(executions.provesNeverSentClose(eq(c.record()),eq(c.claimToken()))).thenReturn(!"unknown-ticket".equals(scenario));
        when(protection.provesPristineHedgeProtection(8L,502L,"cycle-short","BTCUSDT","SHORT")).thenReturn(false);
        when(protection.hasAnyActiveOrderForPositionSide(8L,"BTCUSDT","SHORT")).thenReturn("active-order".equals(scenario));
        var flat=java.util.List.<ExchangeGateway.PositionSnapshot>of();
        var open=List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT","SHORT",new BigDecimal("2.00"),BigDecimal.TEN,BigDecimal.TEN,BigDecimal.ZERO,null,null,10,null,null));
        if ("reopened".equals(scenario)) when(execution.queryClosePositionsForRuntime(8L,"BTCUSDT")).thenReturn(flat,open);
        else if ("uncertain".equals(scenario)) when(execution.queryClosePositionsForRuntime(8L,"BTCUSDT")).thenReturn(null);
        else when(execution.queryClosePositionsForRuntime(8L,"BTCUSDT")).thenReturn(flat);
        when(executions.failReservedManualClose(eq(c.record()),eq(c.claimToken()),startsWith(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX))).thenReturn(true);
        assertEquals("flat".equals(scenario),consumer.dispatch(claims));
        verify(executions,times("flat".equals(scenario)?1:0)).failReservedManualClose(eq(c.record()),eq(c.claimToken()),startsWith(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX));
        verify(execution,never()).closeReservedByRuntime(any(),anyString(),anyString(),anyLong(),any());
        verify(protection,never()).quiesceHedgeStopCloseProtections(anyLong(),anyLong(),anyString(),anyString(),anyString());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"flat", "unknown-ticket", "active-order", "reopened", "uncertain", "live"})
    void flatExactStopCloseRetiresOnlyNeverSentReservation(String scenario) {
        var claims=claimStopClose(false,true);
        assertEquals(1,claims.size());
        var c=claims.getFirst();
        stubShortExchangePosition();
        when(execution.queryPositionsForRuntime(8L)).thenReturn(List.of());
        if ("live".equals(scenario)) when(execution.requireRuntimeCredential(8L))
            .thenReturn(new RuntimeCredentialSnapshot(8L,"LIVE","0",4L));
        when(executions.provesNeverSentClose(eq(c.record()),eq(c.claimToken()))).thenReturn(!"unknown-ticket".equals(scenario));
        when(protection.hasAnyActiveOrderForPositionSide(8L,"BTCUSDT","SHORT")).thenReturn("active-order".equals(scenario));
        var flat=java.util.List.<ExchangeGateway.PositionSnapshot>of();
        var open=List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT","SHORT",new BigDecimal("2.00"),BigDecimal.TEN,BigDecimal.TEN,BigDecimal.ZERO,null,null,10,null,null));
        if ("reopened".equals(scenario)) when(execution.queryClosePositionsForRuntime(8L,"BTCUSDT")).thenReturn(flat,open);
        else if ("uncertain".equals(scenario)) when(execution.queryClosePositionsForRuntime(8L,"BTCUSDT")).thenReturn(null);
        else when(execution.queryClosePositionsForRuntime(8L,"BTCUSDT")).thenReturn(flat);
        when(executions.failReservedManualClose(eq(c.record()),eq(c.claimToken()),startsWith(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX))).thenReturn(true);
        assertEquals("flat".equals(scenario),consumer.dispatch(claims));
        verify(executions,times("flat".equals(scenario)?1:0)).failReservedManualClose(eq(c.record()),eq(c.claimToken()),startsWith(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX));
        verify(execution,never()).closeReservedByRuntime(any(),anyString(),anyString(),anyLong(),any());
        verify(protection,never()).quiesceHedgeStopCloseProtections(anyLong(),anyLong(),anyString(),anyString(),anyString());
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
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "LONG,safe","LONG,proof-invalid","LONG,unknown","LONG,quantity-change","LONG,hard-stop-latched",
        "SHORT,safe","SHORT,proof-invalid","SHORT,unknown","SHORT,quantity-change","SHORT,hard-stop-latched"
    })
    void coordinatorGeneratedIndependentIntentSurvivesDispatchOnlyWithCurrentProof(String side, String scenario) throws Exception {
        var record=reservation(); record.setClaimToken("claim-token");
        var state=positionState();
        state.setLegKey(side);state.setDirection(side);state.setStatus("OPEN");state.setPendingAction(null);state.setPendingIdempotencyKey(null);state.setPendingClientOrderId(null);
        state.setInitialPositionQty(new BigDecimal("2.00"));state.setFirstTakeProfitTargetQty(BigDecimal.ONE);
        state.setEntryPrice(BigDecimal.TEN);state.setFrozenLeverage(10);
        state.setRecoveryRequired(true);state.setProtectionRecoveryRequired(true);
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}");
        var position=new org.dromara.quant.position.domain.QuantPosition();
        position.setId(501L);position.setCredentialId(8L);position.setSymbol("BTCUSDT");position.setPositionSide(side);
        position.setProtectionCycleKey("cycle-long");position.setQuantity(new BigDecimal("2.00"));position.setEntryPrice(BigDecimal.TEN);
        var resolver=mock(DualHedgeProtectionPositionResolver.class);
        var trading=mock(org.dromara.quant.execution.spi.StrategyRuntimeTradingAccess.class);
        var notify=mock(org.dromara.quant.notification.spi.StrategyTradeNotificationCapability.class);
        var closeService=mock(QuantStrategyHedgeCloseService.class);
        var coordinator=new DualHedgeProtectionCoordinator(resolver,protection,positionStates,trading,notify,closeService);
        when(resolver.requireProtectionPositionForRecovery(1L,side)).thenReturn(new DualHedgeProtectionPositionResolver.ProtectionPosition(22L,position,new BigDecimal("0.03"),state));
        when(trading.requireRuntimeCredential(8L)).thenReturn(new RuntimeCredentialSnapshot(8L,"TESTNET","0",4L));
        when(positionStates.updateHedgeProtectionRecoveryByCycle(22L,501L,"cycle-long",true)).thenReturn(true);
        when(protection.ensureMarginHardStop(eq(8L),same(position),any(),eq(true))).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException("mock exchange native stop not sent"));
        when(protection.freshHedgeRecoveryMark("TESTNET","BTCUSDT")).thenReturn(new StrategyProtectionCapability.CloseDecisionMark(new BigDecimal("LONG".equals(side)?"10.1":"9.9"),java.time.Instant.now()));
        when(protection.provesIndependentFirstProfitSafe(eq(8L),eq(7L),eq(501L),eq("cycle-long"),eq("BTCUSDT"),eq(side),any())).thenReturn(true,true,!"proof-invalid".equals(scenario));
        when(protection.executableFirstProfitFallbackQuantity(eq(8L),same(position),eq(new BigDecimal("2.00")),eq(BigDecimal.ZERO),eq(BigDecimal.ONE))).thenReturn(BigDecimal.ONE);
        // Simulated persistence boundary transfers the actual generated identity and trigger unchanged.
        when(closeService.beginLegClose(eq(1L),eq(side),eq(501L),eq("cycle-long"),eq(BigDecimal.ONE),anyString(),anyString(),eq("FIRST_TAKE_PROFIT"),any())).thenAnswer(call -> {
            String key=call.getArgument(5), client=call.getArgument(6);
            var trigger=(org.dromara.quant.runtime.telemetry.CloseTriggerFacts)call.getArgument(8);
            record.setIdempotencyKey(key);record.setClientOrderId(client);
            record.setCloseTriggerMarkPrice(trigger.markPrice());record.setCloseTriggerAtEpochMs(trigger.markAtEpochMs());
            record.setCloseTriggerLeverage(trigger.leverage());record.setCloseTriggerReturnRate(trigger.returnRate());record.setCloseTriggerSource(trigger.source());
            state.setStatus("EXIT_PENDING");state.setPendingAction("FIRST_TAKE_PROFIT");state.setPendingIdempotencyKey(key);state.setPendingClientOrderId(client);
            return new QuantStrategyHedgeRound();
        });
        org.junit.jupiter.api.Assertions.assertFalse(coordinator.ensureHardStop(1L,side));
        org.junit.jupiter.api.Assertions.assertTrue(DualHedgeIndependentFirstProfitIntent.reserved(state,record));
        when(positionStates.findByInstance(7L,side)).thenReturn(state);
        when(execution.requireRuntimeCredential(8L)).thenReturn(new RuntimeCredentialSnapshot(8L,"TESTNET","0",4L));
        when(leases.acquireOrRenew(7L,8L,"BTCUSDT",4L)).thenReturn(true);
        when(executions.provesNeverSentClose(record,"claim-token")).thenReturn(!"unknown".equals(scenario));
        when(execution.queryClosePositionsForRuntime(8L,"BTCUSDT")).thenReturn(List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT",side,new BigDecimal("quantity-change".equals(scenario)?"1.00":"2.00"),BigDecimal.TEN,BigDecimal.TEN,BigDecimal.ZERO,null,null,10,null,null)));
        if ("hard-stop-latched".equals(scenario)) {
            var stop=org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(state,new BigDecimal("LONG".equals(side)?"9.9":"10.1"),java.time.Instant.now(),"REALTIME_MARK");
            var params=new java.util.LinkedHashMap<>(org.dromara.quant.util.QuantJsonMapper.readMapOrThrow(state.getStrategyParamsSnapshot()));
            params.put("_hedgeDeferredFullExit",java.util.Map.of("cycle","cycle-long","hardStop",true,"time",stop.markAtEpochMs(),"trigger",stop.toMap()));
            state.setStrategyParamsSnapshot(org.dromara.quant.util.QuantJsonMapper.writeMap(params));
            when(executions.failReservedManualClose(eq(record),eq("claim-token"),startsWith(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX))).thenReturn(true);
        }
        consumer.dispatch(List.of(new DualHedgeCloseReservationConsumer.ClaimedClose(record,side,"claim-token",new BigDecimal("2.00"))));
        if ("hard-stop-latched".equals(scenario)) verify(executions).failReservedManualClose(eq(record),eq("claim-token"),startsWith(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX));
        verify(execution,times("safe".equals(scenario)?1:0)).closeReservedByRuntime(record,side,"claim-token",4L,null);
        verify(protection,never()).quiesceHedgeFirstTakeProfit(anyLong(),anyLong(),anyString(),anyString(),anyString());
        verify(protection,never()).quiesceHedgeStopCloseProtections(anyLong(),anyLong(),anyString(),anyString(),anyString());
    }
}
