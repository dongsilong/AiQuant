package org.dromara.quant.strategy.dualhedge.runtime.service;

import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class DualHedgeLegClosePersistenceServiceTest {
    private final QuantPositionMapper positionMapper = mock(QuantPositionMapper.class);
    private final StrategyHedgeRoundService roundService = mock(StrategyHedgeRoundService.class);
    private final StrategyPositionStateService stateService = mock(StrategyPositionStateService.class);
    private final DualHedgeLegClosePersistenceService service =
        new DualHedgeLegClosePersistenceService(positionMapper, roundService, stateService);

    @Test
    void persistsPositionRoundAndStrategyStateAsOneCloseTransition() {
        QuantStrategyPositionState state = state();
        QuantPosition position = position();
        when(positionMapper.updatePositionQuantityIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(roundService.findByRoundKey("round-1")).thenReturn(round());

        service.persistClosed(state, position);

        verify(positionMapper).updatePositionQuantityIfUnchanged(eq(201L), eq(3L), eq("BTCUSDT"), eq("LONG"),
            eq(new BigDecimal("2")), eq(LocalDateTime.of(2026, 12, 4, 12, 0)), eq(BigDecimal.ZERO), any());
        verify(roundService).markLegClosed("round-1", "LONG");
        verify(stateService).markClosedAwaitingCandleFence(state);
        InOrder order = inOrder(positionMapper, roundService, stateService);
        order.verify(positionMapper).updatePositionQuantityIfUnchanged(eq(201L), eq(3L), eq("BTCUSDT"), eq("LONG"),
            eq(new BigDecimal("2")), eq(LocalDateTime.of(2026, 12, 4, 12, 0)), eq(BigDecimal.ZERO), any());
        order.verify(roundService).markLegClosed("round-1", "LONG");
        order.verify(stateService).markClosedAwaitingCandleFence(state);
    }

    @Test
    void acceptsExitPendingOnlyForAnExactWholeLegCloseIntent() {
        QuantStrategyPositionState state = state();
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("HARD_STOP");
        state.setPendingIdempotencyKey("close-long");
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setPendingTargetQuantity(new BigDecimal("2"));
        QuantPosition position = position();
        when(positionMapper.updatePositionQuantityIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(roundService.findByRoundKey("round-1")).thenReturn(round());

        service.persistClosed(state, position);

        assertEquals(null, state.getPendingTargetQuantity());
        verify(roundService).markLegClosed("round-1", "LONG");
        verify(stateService).markClosedAwaitingCandleFence(state);
    }

    @Test
    void finalizesExchangeFlatStateOnlyWhenRecoveryFenceFlagsAreStillSet() {
        QuantStrategyPositionState state = state();
        state.setStatus("CLOSED");
        state.setPositionQty(BigDecimal.ZERO);
        state.setRecoveryRequired(true);
        state.setUnsafeRecovery(true);
        QuantPosition position = position();
        position.setQuantity(BigDecimal.ZERO);
        var persistedRound = round();
        persistedRound.setVersion(1);
        var updatedRound = round();
        updatedRound.setVersion(2);
        when(roundService.findByRoundKey("round-1")).thenReturn(persistedRound, updatedRound, updatedRound);

        service.persistRecoveredClosed(state, position, round(), "LONG");

        verify(positionMapper, never()).updatePositionQuantityIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any());
        verify(roundService).markLegClosed("round-1", "LONG");
        verify(stateService).markClosedAwaitingCandleFence(state);
    }

    @Test
    void refusesAlreadyClosedStateWithoutRecoveryFenceFlags() {
        QuantStrategyPositionState state = state();
        state.setStatus("CLOSED");
        state.setPositionQty(BigDecimal.ZERO);
        state.setRecoveryRequired(false);
        state.setUnsafeRecovery(false);
        QuantPosition position = position();
        position.setQuantity(BigDecimal.ZERO);

        assertThrows(IllegalStateException.class,
            () -> service.persistRecoveredClosed(state, position, round(), "LONG"));

        verifyNoInteractions(positionMapper, roundService, stateService);
    }

    @Test
    void persistsVerifiedPartialFirstProfitOnceAndClearsPendingIntentAtomically() {
        QuantStrategyPositionState state = state();
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("FIRST_TAKE_PROFIT");
        state.setPendingIdempotencyKey("partial-close");
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setPendingTargetQuantity(new BigDecimal("2"));
        state.setFirstTakeProfitTargetQty(BigDecimal.ONE);
        state.setFirstTakeProfitExecutedQty(BigDecimal.ZERO);
        state.setFirstTakeProfitLocalExecutedQty(BigDecimal.ZERO);
        QuantPosition position = position();
        when(positionMapper.updatePositionQuantityIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(roundService.findByRoundKey("round-1")).thenReturn(round());
        doAnswer(invocation -> {
            QuantStrategyPositionState pending = invocation.getArgument(0);
            pending.setPendingAction(null);
            pending.setPendingIdempotencyKey(null);
            pending.setPendingClientOrderId(null);
            pending.setPendingOrderId(null);
            pending.setPendingOrderTime(null);
            return null;
        }).when(stateService).clearPendingOrderFacts(state);

        service.persistRecoveredPartialClose(state, position, round(), "LONG",
            BigDecimal.ONE, BigDecimal.ONE);

        assertEquals(BigDecimal.ONE, position.getQuantity());
        assertEquals(BigDecimal.ONE, state.getPositionQty());
        assertEquals(BigDecimal.ONE, state.getFirstTakeProfitExecutedQty());
        assertEquals(BigDecimal.ONE, state.getFirstTakeProfitLocalExecutedQty());
        assertEquals("OPEN", state.getStatus());
        assertEquals(true, state.getRecoveryRequired());
        assertEquals(false, state.getUnsafeRecovery());
        assertEquals(null, state.getPendingAction());
        assertEquals(null, state.getPendingTargetQuantity());
        verify(stateService).clearPendingOrderFacts(state);
        verify(stateService).save(state);
        verify(roundService, never()).markLegClosed(anyString(), anyString());

        assertThrows(IllegalStateException.class, () -> service.persistRecoveredPartialClose(
            state, position, round(), "LONG", BigDecimal.ONE, BigDecimal.ONE));
        assertEquals(BigDecimal.ONE, state.getFirstTakeProfitExecutedQty());
        verify(positionMapper).updatePositionQuantityIfUnchanged(eq(201L), eq(3L), eq("BTCUSDT"), eq("LONG"),
            eq(new BigDecimal("2")), eq(LocalDateTime.of(2026, 12, 4, 12, 0)), eq(BigDecimal.ONE), any());
    }

    @Test
    void refusesRecoveredPartialCloseWhenLocalPositionChangedConcurrently() {
        QuantStrategyPositionState state = state();
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("FIRST_TAKE_PROFIT");
        state.setPendingIdempotencyKey("partial-close");
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setPendingTargetQuantity(new BigDecimal("2"));
        QuantPosition position = position();
        when(roundService.findByRoundKey("round-1")).thenReturn(round());
        when(positionMapper.updatePositionQuantityIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.persistRecoveredPartialClose(
            state, position, round(), "LONG", BigDecimal.ONE, BigDecimal.ONE));

        assertEquals("EXIT_PENDING", state.getStatus());
        verify(positionMapper).updatePositionQuantityIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(stateService);
        verify(roundService, never()).markLegClosed(anyString(), anyString());
    }

    @Test
    void refusesExitPendingWhenTargetDoesNotCoverWholeLeg() {
        QuantStrategyPositionState state = state();
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("FIRST_TAKE_PROFIT");
        state.setPendingIdempotencyKey("partial-close");
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setPendingTargetQuantity(BigDecimal.ONE);

        assertThrows(IllegalStateException.class, () -> service.persistClosed(state, position()));

        verifyNoInteractions(positionMapper, roundService, stateService);
    }

    @Test
    void refusesMismatchedPositionCycleBeforeWritingAnyCloseState() {
        QuantStrategyPositionState state = state();
        state.setPositionCycleKey(DualHedgePositionCycleKey.of("previous-round", "LONG"));

        assertThrows(IllegalStateException.class, () -> service.persistClosed(state, position()));

        verifyNoInteractions(positionMapper, roundService, stateService);
    }

    @Test
    void refusesToAdvanceRoundWhenLocalPositionUpdateFails() {
        when(roundService.findByRoundKey("round-1")).thenReturn(round());
        when(positionMapper.updatePositionQuantityIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.persistClosed(state(), position()));

        verify(roundService).findByRoundKey("round-1");
        verify(positionMapper).updatePositionQuantityIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any());
        verify(roundService, never()).markLegClosed(anyString(), anyString());
        verifyNoInteractions(stateService);
    }

    @Test
    void persistsVerifiedExchangeFirstProfitQuantityAndStrategyStateTogether() {
        QuantStrategyPositionState state = state();
        QuantPosition position = position();
        when(roundService.findByRoundKey("round-1")).thenReturn(round());
        when(positionMapper.updatePositionQuantityIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        doAnswer(invocation -> {
            QuantStrategyPositionState pending = invocation.getArgument(0);
            pending.setPendingAction(null);
            pending.setPendingIdempotencyKey(null);
            return null;
        }).when(stateService).clearPendingOrderFacts(state);

        service.persistVerifiedExchangePositionQuantity(state, position, BigDecimal.ONE);

        assertEquals(BigDecimal.ONE, position.getQuantity());
        assertEquals(BigDecimal.ONE, state.getPositionQty());
        assertEquals("OPEN", state.getStatus());
        assertEquals(true, state.getRecoveryRequired());
        assertEquals(false, state.getUnsafeRecovery());
        assertEquals(false, state.getExchangeProtectionReady());
        verify(positionMapper).updatePositionQuantityIfUnchanged(eq(201L), eq(3L), eq("BTCUSDT"), eq("LONG"),
            eq(new BigDecimal("2")), eq(LocalDateTime.of(2026, 12, 4, 12, 0)), eq(BigDecimal.ONE), any());
        verify(stateService).clearPendingOrderFacts(state);
        verify(stateService).save(state);
    }

    @Test
    void refusesVerifiedExchangeQuantityWhenPositionChangedConcurrently() {
        QuantStrategyPositionState state = state();
        QuantPosition position = position();
        when(roundService.findByRoundKey("round-1")).thenReturn(round());
        when(positionMapper.updatePositionQuantityIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0);

        assertThrows(IllegalStateException.class,
            () -> service.persistVerifiedExchangePositionQuantity(state, position, BigDecimal.ONE));

        verify(positionMapper).updatePositionQuantityIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(stateService);
    }

    @Test
    void persistsVerifiedExternalPartialPositionAndStrategyStateTogether() {
        QuantStrategyPositionState state = state();
        QuantPosition position = position();
        var round = round();
        when(roundService.findByRoundKey("round-1")).thenReturn(round);
        when(positionMapper.updateVerifiedPartialPosition(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        var snapshot = new org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot(
            "BTCUSDT", "LONG", new BigDecimal("1"), new BigDecimal("100"),
            new BigDecimal("101"), BigDecimal.ONE, null, new BigDecimal("10"),
            10, null, null, java.time.Instant.now());

        service.persistVerifiedExchangePartialPosition(state, position, BigDecimal.ONE, snapshot);

        assertEquals(new BigDecimal("1"), position.getQuantity());
        assertEquals(new BigDecimal("1"), state.getPositionQty());
        verify(positionMapper).updateVerifiedPartialPosition(eq(201L), eq(3L), eq("BTCUSDT"), eq("LONG"),
            eq(new BigDecimal("2")), eq(LocalDateTime.of(2026, 12, 4, 12, 0)), eq(BigDecimal.ONE), any(), any(), any(), any(), eq(10), any());
        verify(stateService).save(state);
        verify(roundService, never()).markLegClosed(anyString(), anyString());
    }

    @Test
    void refusesExternalPartialPositionWhenExchangeSnapshotDirectionDoesNotMatch() {
        QuantStrategyPositionState state = state();
        QuantPosition position = position();
        var snapshot = new org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot(
            "BTCUSDT", "SHORT", new BigDecimal("1"), new BigDecimal("100"),
            null, null, null, null, 10, null, null, java.time.Instant.now());

        assertThrows(IllegalStateException.class, () ->
            service.persistVerifiedExchangePartialPosition(state, position, BigDecimal.ONE, snapshot));

        verifyNoInteractions(positionMapper, roundService, stateService);
    }

    @Test
    void doesNotSaveStrategyStateWhenLocalPositionProjectionUpdateFails() {
        QuantStrategyPositionState state = state();
        QuantPosition position = position();
        position.setUpdatedAt(LocalDateTime.of(2026, 12, 4, 12, 0));
        when(roundService.findByRoundKey("round-1")).thenReturn(round());
        when(positionMapper.updateVerifiedPartialPosition(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0);
        var snapshot = new org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot(
            "BTCUSDT", "LONG", new BigDecimal("1"), new BigDecimal("100"),
            null, null, null, null, 10, null, null, java.time.Instant.now());

        assertThrows(IllegalStateException.class, () ->
            service.persistVerifiedExchangePartialPosition(state, position, BigDecimal.ONE, snapshot));

        verify(positionMapper).updateVerifiedPartialPosition(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(stateService, never()).save(any());
    }

    private static org.dromara.quant.strategy.dualhedge.runtime.domain.QuantStrategyHedgeRound round() {
        var round = new org.dromara.quant.strategy.dualhedge.runtime.domain.QuantStrategyHedgeRound();
        round.setHedgeRoundKey("round-1");
        round.setInstanceId(2L);
        round.setCredentialId(3L);
        round.setSymbol("BTCUSDT");
        return round;
    }

    private static QuantStrategyPositionState state() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(2L);
        state.setPositionId(201L);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setStrategyCycleKey("round-1");
        state.setPositionCycleKey(DualHedgePositionCycleKey.of("round-1", "LONG"));
        state.setPositionQty(new BigDecimal("2"));
        state.setStatus("OPEN");
        return state;
    }

    private static QuantPosition position() {
        QuantPosition position = new QuantPosition();
        position.setId(201L);
        position.setCredentialId(3L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        position.setQuantity(new BigDecimal("2"));
        position.setUpdatedAt(LocalDateTime.of(2026, 12, 4, 12, 0));
        return position;
    }
}
