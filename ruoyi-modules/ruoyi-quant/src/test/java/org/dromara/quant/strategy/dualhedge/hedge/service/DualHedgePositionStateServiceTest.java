package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgePositionStateMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.*;

class DualHedgePositionStateServiceTest {

    private final StrategyPositionStateService commonStateService = mock(StrategyPositionStateService.class);
    private final QuantStrategyHedgePositionStateMapper mapper = mock(QuantStrategyHedgePositionStateMapper.class);
    private final DualHedgePositionStateService service =
        new DualHedgePositionStateService(commonStateService, mapper);

    @Test
    void preparesIndependentHedgeLegOpenStateInStrategyPackage() {
        when(commonStateService.findByInstanceForUpdate(7L, "LONG")).thenReturn(null);

        QuantStrategyPositionState state = service.prepareHedgeLegOpen(
            7L, "LONG", "open-long", "client-long", new BigDecimal("2"),
            new BigDecimal("100"), 10, new BigDecimal("20"), "{\"entryAngleDegrees\":45}");

        assertEquals("LONG", state.getLegKey());
        assertEquals("LONG", state.getDirection());
        assertEquals("OPEN_PENDING", state.getStatus());
        assertEquals(new BigDecimal("0.03"), state.getFrozenStopLossRatio());
        assertEquals("OPEN", state.getPendingAction());
        assertEquals("open-long", state.getPendingIdempotencyKey());
        assertEquals("client-long", state.getPendingClientOrderId());
        assertTrue(state.getPositionCycleKey() != null && !state.getPositionCycleKey().isBlank());
        verify(commonStateService).save(state);
    }

    @Test
    void confirmsReducedOpenWithSeparateInitialAndLiveQuantitiesWithoutRecordingATakeProfit() {
        var state = new QuantStrategyPositionState();
        state.setId(11L);
        state.setVersion(3);
        state.setInstanceId(7L);
        state.setLegKey("SHORT");
        state.setDirection("SHORT");
        state.setPositionCycleKey("short-cycle");
        state.setStatus("OPEN_PENDING");
        state.setPendingAction("OPEN");
        state.setPendingIdempotencyKey("open-short");
        state.setPendingClientOrderId("client-short");
        state.setFirstTakeProfitTargetQty(new BigDecimal("8976"));
        state.setOpenedAt(java.time.LocalDateTime.parse("2026-12-21T08:30:01.123"));

        var confirmed = service.confirmHedgeLegOpenWithVerifiedRemainder(state, "SHORT",
            "open-short", "client-short", 277109250L, 91L,
            new BigDecimal("17952"), new BigDecimal("9061"), new BigDecimal("100"));

        assertEquals("OPEN", confirmed.getStatus());
        assertEquals(java.time.LocalDateTime.parse("2026-12-21T08:30:01.123"), confirmed.getOpenedAt());
        assertEquals(91L, confirmed.getPositionId());
        assertEquals(new BigDecimal("17952"), confirmed.getInitialPositionQty());
        assertEquals(new BigDecimal("9061"), confirmed.getPositionQty());
        assertEquals(new BigDecimal("8976"), confirmed.getFirstTakeProfitTargetQty());
        assertNull(confirmed.getFirstTakeProfitExecutedQty());
        assertNull(confirmed.getPendingAction());
        verify(commonStateService).save(confirmed);
    }

    @Test
    void retainsDeferredHardStopOnlyForExactPositionCycle() {
        var state = new QuantStrategyPositionState();
        state.setId(11L); state.setVersion(3); state.setInstanceId(7L); state.setLegKey("SHORT");
        state.setDirection("SHORT"); state.setPositionId(91L); state.setPositionCycleKey("short-cycle");
        state.setStatus("EXIT_PENDING"); state.setPendingAction("FIRST_TAKE_PROFIT");
        state.setStrategyParamsSnapshot("{}");
        when(commonStateService.findByInstanceForUpdate(7L, "SHORT")).thenReturn(state);
        when(mapper.recordDeferredFullExit(eq(11L),eq(91L),eq("short-cycle"),eq(3),anyString(), any())).thenAnswer(call -> {
            state.setStrategyParamsSnapshot(call.getArgument(4)); return 1;
        });
        var event = java.time.Instant.parse("2026-12-21T08:30:01Z");
        var trigger = new org.dromara.quant.runtime.telemetry.CloseTriggerFacts(91L, "short-cycle", new BigDecimal("104"),
            event.toEpochMilli(), 10, new BigDecimal("-0.3846153846"), "REALTIME_MARK");
        assertTrue(service.recordDeferredFullExit(7L,"SHORT",91L,"short-cycle",event,true,BigDecimal.TEN, trigger));
        assertEquals(trigger, DualHedgePositionStateService.deferredExit(state).trigger());
        assertTrue(DualHedgePositionStateService.deferredExit(state).hardStop());
        org.junit.jupiter.api.Assertions.assertFalse(service.recordDeferredFullExit(7L,"SHORT",91L,"short-cycle",event,true,BigDecimal.TEN));
        state.setPositionCycleKey("another-cycle");
        assertNull(DualHedgePositionStateService.deferredExit(state));
        org.junit.jupiter.api.Assertions.assertFalse(service.recordDeferredFullExit(7L,"SHORT",91L,"short-cycle",event,true,BigDecimal.TEN));
        verify(mapper).recordDeferredFullExit(eq(11L),eq(91L),eq("short-cycle"),eq(3),anyString(),any());
    }

    @Test
    void persistsOpenProtectionRecoveryRetracementWithoutChangingPositionOrConfirmedStep() {
        var state = new QuantStrategyPositionState();
        state.setId(11L); state.setVersion(3); state.setInstanceId(7L); state.setLegKey("SHORT");
        state.setDirection("SHORT"); state.setPositionId(91L); state.setPositionCycleKey("short-cycle");
        state.setStatus("OPEN"); state.setProtectionRecoveryRequired(true); state.setRecoveryRequired(true);
        state.setPositionQty(BigDecimal.ONE); state.setFirstTakeProfitTriggered(true);
        state.setHighestStep(2); state.setConfirmedProtectionStep(0); state.setStrategyParamsSnapshot("{}");
        when(commonStateService.findByInstanceForUpdate(7L,"SHORT")).thenReturn(state);
        when(mapper.recordDeferredFullExit(eq(11L),eq(91L),eq("short-cycle"),eq(3),anyString(),any())).thenAnswer(call -> {
            state.setStrategyParamsSnapshot(call.getArgument(4)); return 1;
        });
        var event = java.time.Instant.parse("2026-12-21T08:30:01Z");
        var trigger = new org.dromara.quant.runtime.telemetry.CloseTriggerFacts(91L,"short-cycle",new BigDecimal("99.1"),event.toEpochMilli(),10,new BigDecimal("0.0908"),"REALTIME_MARK");
        assertTrue(service.recordDeferredFullExit(7L,"SHORT",91L,"short-cycle",event,false,new BigDecimal("17.71"),trigger));
        assertEquals(trigger,DualHedgePositionStateService.deferredExit(state).trigger());
        assertFalse(DualHedgePositionStateService.deferredExit(state).hardStop());
        assertEquals("OPEN",state.getStatus()); assertEquals(0,state.getConfirmedProtectionStep());
        assertFalse(service.recordDeferredFullExit(7L,"SHORT",91L,"short-cycle",event,false,new BigDecimal("17.71"),trigger));
        state.setPositionCycleKey("new-cycle");
        assertNull(DualHedgePositionStateService.deferredExit(state));
        verify(mapper,times(1)).recordDeferredFullExit(anyLong(),anyLong(),anyString(),anyInt(),anyString(),any());
    }

    @Test
    void reservesCloseIntentThroughHedgeMapper() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setId(11L);
        state.setInstanceId(7L);
        state.setLegKey("SHORT");
        state.setDirection("SHORT");
        state.setPositionId(91L);
        state.setPositionCycleKey("short-cycle");
        state.setStatus("OPEN");
        state.setPositionQty(new BigDecimal("2"));
        state.setVersion(3);
        when(commonStateService.findByInstanceForUpdate(7L, "SHORT")).thenReturn(state);
        when(mapper.reserveHedgeLegClose(eq(11L), eq(7L), eq("SHORT"), eq(91L), eq("short-cycle"),
            eq(3), eq("close-short"), eq("client-close-short"), eq(new BigDecimal("1")),
            eq("CLOSE"), any())).thenReturn(1);

        QuantStrategyPositionState reserved = service.reserveHedgeLegClose(
            7L, "SHORT", 91L, "short-cycle", BigDecimal.ONE, "close-short", "client-close-short");

        assertEquals("EXIT_PENDING", reserved.getStatus());
        assertEquals("CLOSE", reserved.getPendingAction());
        assertEquals(4, reserved.getVersion());
        verify(mapper).reserveHedgeLegClose(eq(11L), eq(7L), eq("SHORT"), eq(91L), eq("short-cycle"),
            eq(3), eq("close-short"), eq("client-close-short"), eq(BigDecimal.ONE), eq("CLOSE"), any());
    }

    @Test
    void reservesRiskReducingCloseWhenOnlyProtectionRecoveryIsPending() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setId(16L);
        state.setInstanceId(7L);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setPositionId(96L);
        state.setPositionCycleKey("long-cycle");
        state.setStatus("OPEN");
        state.setPositionQty(BigDecimal.ONE);
        state.setVersion(9);
        state.setRecoveryRequired(true);
        state.setProtectionRecoveryRequired(true);
        state.setUnsafeRecovery(false);
        state.setOtherRecoveryRequired(false);
        state.setOtherUnsafeRecovery(false);
        state.setProtectionUnsafeRecovery(false);
        when(commonStateService.findByInstanceForUpdate(7L, "LONG")).thenReturn(state);
        when(mapper.reserveHedgeLegClose(eq(16L), eq(7L), eq("LONG"), eq(96L), eq("long-cycle"),
            eq(9), eq("stop-close"), eq("client-stop-close"), eq(BigDecimal.ONE),
            eq("CLOSE"), any())).thenReturn(1);

        QuantStrategyPositionState reserved = service.reserveHedgeLegClose(
            7L, "LONG", 96L, "long-cycle", BigDecimal.ONE, "stop-close", "client-stop-close");

        assertEquals("EXIT_PENDING", reserved.getStatus());
        assertEquals("CLOSE", reserved.getPendingAction());
        assertEquals(10, reserved.getVersion());
        verify(mapper).reserveHedgeLegClose(eq(16L), eq(7L), eq("LONG"), eq(96L), eq("long-cycle"),
            eq(9), eq("stop-close"), eq("client-stop-close"), eq(BigDecimal.ONE), eq("CLOSE"), any());
    }

    @Test
    void rejectsCloseWhenRecoveryIsNotLimitedToProtection() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setId(17L);
        state.setInstanceId(7L);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setPositionId(97L);
        state.setPositionCycleKey("long-cycle");
        state.setStatus("OPEN");
        state.setPositionQty(BigDecimal.ONE);
        state.setVersion(10);
        state.setRecoveryRequired(true);
        state.setProtectionRecoveryRequired(false);
        when(commonStateService.findByInstanceForUpdate(7L, "LONG")).thenReturn(state);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.reserveHedgeLegClose(
                7L, "LONG", 97L, "long-cycle", BigDecimal.ONE, "stop-close", "client-stop-close"));

        verify(mapper, never()).reserveHedgeLegClose(
            anyLong(), anyLong(), anyString(), anyLong(), anyString(), anyInt(),
            anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void closeReservationSqlAllowsOnlyProtectionRecoveryAndNoUnsafeSource() throws java.io.IOException {
        var sql = MapperXmlTestSupport.statement(
            "mapper/quant/strategy/dualhedge/hedge/QuantStrategyHedgePositionStateMapper.xml",
            "org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgePositionStateMapper",
            "reserveHedgeLegClose");
        assertTrue(sql.contains("(recovery_required='0' OR protection_recovery_required='1')"));
        assertTrue(sql.contains("other_recovery_required='0'"));
        assertTrue(sql.contains("other_unsafe_recovery='0'"));
        assertTrue(sql.contains("unsafe_recovery='0'"));
        assertTrue(sql.contains("protection_unsafe_recovery='0'"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void settlesOnlyVerifiedFirstTakeProfitExecutionQuantity(boolean rounded) {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setId(12L);
        state.setInstanceId(7L);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setPositionId(92L);
        state.setPositionCycleKey("long-cycle");
        state.setStatus("EXIT_PENDING");
        state.setPositionQty(new BigDecimal("1"));
        state.setVersion(5);
        state.setPendingAction("FIRST_TAKE_PROFIT");
        state.setPendingIdempotencyKey("tp-long");
        state.setPendingClientOrderId("client-tp-long");
        state.setFirstTakeProfitExecutedQty(new BigDecimal("0.1"));
        state.setFirstTakeProfitTargetQty(new BigDecimal(rounded ? "0.55" : "0.5"));
        when(commonStateService.findByInstanceForUpdate(7L, "LONG")).thenReturn(state);
        when(mapper.settleConfirmedHedgeLegClose(eq(12L), eq(7L), eq("LONG"), eq(92L), eq("long-cycle"),
            eq(5), eq("tp-long"), eq("client-tp-long"), eq(new BigDecimal("0.6")),
            eq("FIRST_TAKE_PROFIT"), eq(new BigDecimal("0.5")), eq(true), any())).thenReturn(1);

        QuantStrategyPositionState settled = service.settleConfirmedHedgeLegClose(
            7L, "LONG", 92L, "long-cycle", "tp-long", "client-tp-long",
            new BigDecimal("0.6"), "FIRST_TAKE_PROFIT", new BigDecimal("0.4"), rounded);

        assertEquals("OPEN", settled.getStatus());
        assertEquals(new BigDecimal("0.6"), settled.getPositionQty());
        assertEquals(new BigDecimal("0.5"), settled.getFirstTakeProfitExecutedQty());
        assertTrue(settled.getFirstTakeProfitTriggered());
        assertEquals(6, settled.getVersion());
    }

    @Test
    void wholePositionLadderSettlementNeverPretendsZeroFirstProfitWasFilled() {
        var state = new QuantStrategyPositionState();
        state.setId(12L); state.setInstanceId(7L); state.setLegKey("LONG"); state.setDirection("LONG");
        state.setPositionId(92L); state.setPositionCycleKey("long-cycle"); state.setStatus("EXIT_PENDING");
        state.setPositionQty(BigDecimal.ONE); state.setVersion(5); state.setPendingAction("CLOSE");
        state.setPendingIdempotencyKey("whole-close"); state.setPendingClientOrderId("whole-client");
        state.setFirstTakeProfitTargetQty(BigDecimal.ZERO); state.setFirstTakeProfitExecutedQty(BigDecimal.ZERO);
        state.setFirstTakeProfitTriggered(false);
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"firstProfitQuantityPolicyVersion\":1}}");
        DualHedgeFirstProfitPolicy.freezeWholePositionDecision(state);
        when(commonStateService.findByInstanceForUpdate(7L,"LONG")).thenReturn(state);
        when(mapper.settleConfirmedHedgeLegClose(eq(12L),eq(7L),eq("LONG"),eq(92L),eq("long-cycle"),eq(5),
            eq("whole-close"),eq("whole-client"),eq(BigDecimal.ZERO),eq("CLOSE"),eq(BigDecimal.ZERO),eq(false),any())).thenReturn(1);
        var result = service.settleConfirmedHedgeLegClose(7L,"LONG",92L,"long-cycle","whole-close","whole-client",
            BigDecimal.ZERO,"CLOSE",BigDecimal.ONE,false);
        assertEquals("CLOSED",result.getStatus());
        assertEquals(BigDecimal.ZERO,result.getFirstTakeProfitExecutedQty());
        org.junit.jupiter.api.Assertions.assertFalse(result.getFirstTakeProfitTriggered());
    }

    @Test
    void closesOrderedTakeProfitAndStopAtomicallyWithoutCountingTheStopAsTakeProfit() {
        var state = new QuantStrategyPositionState();
        state.setId(12L);
        state.setInstanceId(7L);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setPositionId(92L);
        state.setPositionCycleKey("long-cycle");
        state.setStatus("EXIT_PENDING");
        state.setPositionQty(new BigDecimal("38471"));
        state.setVersion(5);
        state.setPendingAction("FIRST_TAKE_PROFIT");
        state.setPendingIdempotencyKey("tp-long");
        state.setPendingClientOrderId("client-tp-long");
        state.setFirstTakeProfitTargetQty(new BigDecimal("19235.5"));
        when(commonStateService.findByInstanceForUpdate(7L, "LONG")).thenReturn(state);
        when(mapper.settleConfirmedHedgeLegClose(eq(12L), eq(7L), eq("LONG"), eq(92L), eq("long-cycle"),
            eq(5), eq("tp-long"), eq("client-tp-long"), eq(BigDecimal.ZERO),
            eq("FIRST_TAKE_PROFIT"), eq(new BigDecimal("19235")), eq(true), any())).thenReturn(1);

        var settled = service.settleOrderedHedgeLegClose(7L, "LONG", 92L, "long-cycle", "tp-long", "client-tp-long",
            BigDecimal.ZERO, "FIRST_TAKE_PROFIT", new BigDecimal("19235"), true, new BigDecimal("19236"));

        assertEquals("CLOSED", settled.getStatus());
        assertEquals(BigDecimal.ZERO, settled.getPositionQty());
        assertEquals(new BigDecimal("19235"), settled.getFirstTakeProfitExecutedQty());
        assertTrue(settled.getProtectionRecoveryRequired());
    }

    @Test
    void reconcilesProtectionTriggeredPartialCloseOnlyWithExactPendingIdentityAndVersion() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setId(13L);
        state.setInstanceId(7L);
        state.setLegKey("SHORT");
        state.setDirection("SHORT");
        state.setPositionId(93L);
        state.setPositionCycleKey("short-cycle");
        state.setStatus("EXIT_PENDING");
        state.setPositionQty(new BigDecimal("2"));
        state.setVersion(6);
        state.setPendingAction("CLOSE");
        state.setPendingIdempotencyKey("reserved-close");
        state.setPendingClientOrderId("reserved-client");
        state.setFirstTakeProfitExecutedQty(new BigDecimal("0.2"));
        state.setFirstTakeProfitTargetQty(new BigDecimal("0.5"));
        when(commonStateService.findByInstanceForUpdate(7L, "SHORT")).thenReturn(state);
        when(mapper.reconcileProtectionTriggeredClose(eq(13L), eq(7L), eq("SHORT"), eq(93L),
            eq("short-cycle"), eq(6), eq("EXIT_PENDING"),
            org.mockito.ArgumentMatchers.<BigDecimal>eq(new BigDecimal("2")),
            org.mockito.ArgumentMatchers.<String>eq("CLOSE"),
            org.mockito.ArgumentMatchers.<String>eq("reserved-close"),
            org.mockito.ArgumentMatchers.<String>eq("reserved-client"),
            org.mockito.ArgumentMatchers.<BigDecimal>eq(new BigDecimal("1.4")),
            org.mockito.ArgumentMatchers.<BigDecimal>eq(new BigDecimal("0.2")), eq(false),
            any(java.time.LocalDateTime.class))).thenReturn(1);

        QuantStrategyPositionState recovered = service.reconcileProtectionTriggeredClose(
            7L, "SHORT", 93L, "short-cycle", "EXIT_PENDING", new BigDecimal("2"), 6,
            "CLOSE", "reserved-close", "reserved-client", new BigDecimal("1.4"));

        assertEquals("OPEN", recovered.getStatus());
        assertEquals(new BigDecimal("1.4"), recovered.getPositionQty());
        assertEquals(new BigDecimal("0.2"), recovered.getFirstTakeProfitExecutedQty());
        assertTrue(recovered.getRecoveryRequired());
        assertTrue(recovered.getProtectionRecoveryRequired());
        assertNull(recovered.getPendingAction());
        assertTrue(recovered.getRecoveryRequired());
        assertTrue(recovered.getProtectionRecoveryRequired());
        assertEquals(7, recovered.getVersion());
        verify(mapper).reconcileProtectionTriggeredClose(eq(13L), eq(7L), eq("SHORT"), eq(93L),
            eq("short-cycle"), eq(6), eq("EXIT_PENDING"),
            org.mockito.ArgumentMatchers.<BigDecimal>eq(new BigDecimal("2")),
            org.mockito.ArgumentMatchers.<String>eq("CLOSE"),
            org.mockito.ArgumentMatchers.<String>eq("reserved-close"),
            org.mockito.ArgumentMatchers.<String>eq("reserved-client"),
            org.mockito.ArgumentMatchers.<BigDecimal>eq(new BigDecimal("1.4")),
            org.mockito.ArgumentMatchers.<BigDecimal>eq(new BigDecimal("0.2")), eq(false),
            any(java.time.LocalDateTime.class));
    }

    @Test
    void addsOnlyExactExchangeFirstProfitToPreviouslySettledLocalFirstProfit() {
        var state = new QuantStrategyPositionState();
        state.setId(15L);
        state.setInstanceId(7L);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setPositionId(95L);
        state.setPositionCycleKey("long-cycle");
        state.setStatus("OPEN");
        state.setVersion(8);
        state.setInitialPositionQty(new BigDecimal("2"));
        state.setPositionQty(new BigDecimal("1.8"));
        state.setFirstTakeProfitTargetQty(BigDecimal.ONE);
        state.setFirstTakeProfitExecutedQty(new BigDecimal("0.2"));
        state.setFirstTakeProfitLocalExecutedQty(new BigDecimal("0.2"));
        when(commonStateService.findByInstanceForUpdate(7L, "LONG")).thenReturn(state);
        when(mapper.reconcileProtectionTriggeredClose(eq(15L), eq(7L), eq("LONG"), eq(95L), eq("long-cycle"), eq(8),
            eq("OPEN"), eq(new BigDecimal("1.8")), isNull(), isNull(), isNull(), eq(BigDecimal.ONE),
            eq(new BigDecimal("1.0")), eq(true), any())).thenReturn(1);

        var recovered = service.reconcileProtectionTriggeredClose(7L, "LONG", 95L, "long-cycle", "OPEN",
            new BigDecimal("1.8"), 8, null, null, null, BigDecimal.ONE, new BigDecimal("0.8"));

        assertEquals(new BigDecimal("1.0"), recovered.getFirstTakeProfitExecutedQty());
        assertEquals(new BigDecimal("0.2"), recovered.getFirstTakeProfitLocalExecutedQty());
        assertTrue(recovered.getFirstTakeProfitTriggered());
    }

    @Test
    void rejectsProtectionTriggeredCloseWhenAnotherRecoverySourceIsActive() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setId(15L);
        state.setInstanceId(7L);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setPositionId(95L);
        state.setPositionCycleKey("long-cycle");
        state.setStatus("OPEN");
        state.setPositionQty(BigDecimal.ONE);
        state.setVersion(8);
        state.setRecoveryRequired(true);
        state.setOtherRecoveryRequired(true);
        when(commonStateService.findByInstanceForUpdate(7L, "LONG")).thenReturn(state);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.reconcileProtectionTriggeredClose(
                7L, "LONG", 95L, "long-cycle", "OPEN", BigDecimal.ONE, 8,
                null, null, null, BigDecimal.ZERO));

        verify(mapper, never()).reconcileProtectionTriggeredClose(
            anyLong(), anyLong(), anyString(), anyLong(), anyString(), anyInt(), anyString(),
            any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void rejectsProtectionTriggeredCloseWhenThePositionStateVersionChanged() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setId(14L);
        state.setInstanceId(7L);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setPositionId(94L);
        state.setPositionCycleKey("long-cycle");
        state.setStatus("OPEN");
        state.setPositionQty(BigDecimal.ONE);
        state.setVersion(8);
        when(commonStateService.findByInstanceForUpdate(7L, "LONG")).thenReturn(state);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.reconcileProtectionTriggeredClose(
                7L, "LONG", 94L, "long-cycle", "OPEN", BigDecimal.ONE, 7,
                null, null, null, BigDecimal.ZERO));

        verify(mapper, never()).reconcileProtectionTriggeredClose(
            anyLong(), anyLong(), anyString(), anyLong(), anyString(), anyInt(), anyString(),
            any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void protectionTriggeredStateSqlUsesPendingIdentityAndVersionCas() throws java.io.IOException {
        var sql = MapperXmlTestSupport.statement(
            "mapper/quant/strategy/dualhedge/hedge/QuantStrategyHedgePositionStateMapper.xml",
            "org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgePositionStateMapper",
            "reconcileProtectionTriggeredClose");
        assertTrue(sql.contains("version=#{version}"));
        assertTrue(sql.contains("position_qty=#{expectedPositionQty}"));
        assertTrue(sql.contains("pending_action <=> #{pendingAction}"));
        assertTrue(sql.contains("pending_idempotency_key <=> #{pendingIdempotencyKey}"));
        assertTrue(sql.contains("pending_order_id IS NULL"));
        assertTrue(sql.contains("status IN ('OPEN','CLOSED','EXIT_PENDING')"));
        assertTrue(sql.contains("other_recovery_required='0'"));
        assertTrue(sql.contains("other_unsafe_recovery='0'"));
        assertTrue(sql.contains("protection_recovery_required='1'"));
        assertTrue(sql.contains("recovery_required='1'"));
        assertTrue(sql.contains("AND other_recovery_required='0'"));
        assertTrue(sql.contains("AND other_unsafe_recovery='0'"));
        assertTrue(sql.contains("AND unsafe_recovery='0'"));
        assertTrue(sql.contains("AND protection_unsafe_recovery='0'"));
        assertTrue(sql.contains("protection_recovery_required='1'"));
        assertTrue(sql.contains("recovery_required='1'"));
        assertTrue(!sql.contains("other_recovery_required='0',"));
    }

    @Test
    void failedUnsentOpenClearsOnlyExactPendingHedgeLeg() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(7L);
        state.setLegKey("SHORT");
        state.setStatus("OPEN_PENDING");
        state.setPendingAction("OPEN");
        state.setPendingIdempotencyKey("open-short");
        state.setPendingClientOrderId("client-open-short");
        state.setPositionCycleKey("short-cycle");
        state.setPositionQty(BigDecimal.ONE);
        when(commonStateService.findByInstanceForUpdate(7L, "SHORT")).thenReturn(state);

        service.failUnexecutedHedgeLegOpen(7L, "SHORT", "open-short", "client-open-short");

        verify(commonStateService).markClosedClearingOtherRecovery(state);
    }
}
