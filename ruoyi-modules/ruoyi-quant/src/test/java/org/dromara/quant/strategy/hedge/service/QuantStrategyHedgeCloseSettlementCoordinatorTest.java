package org.dromara.quant.strategy.hedge.service;

import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QuantStrategyHedgeCloseSettlementCoordinatorTest {

    private final QuantStrategyHedgeCloseFactVerifier verifier = mock(QuantStrategyHedgeCloseFactVerifier.class);
    private final StrategyPositionStateService positions = mock(StrategyPositionStateService.class);
    private final QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
    private final QuantStrategyHedgeCloseSettlementCoordinator coordinator =
        new QuantStrategyHedgeCloseSettlementCoordinator(verifier, positions, rounds);

    @Test
    void partialCloseReturnsLegToOpenAndUsesVerifiedCloseIdentity() {
        var facts = facts("LONG", new BigDecimal("3"));
        when(verifier.verify(7L, "LONG")).thenReturn(facts);

        assertSame(facts, coordinator.settle(7L, "LONG"));

        var order = inOrder(verifier, positions, rounds);
        order.verify(verifier).verify(7L, "LONG");
        order.verify(positions).settleConfirmedHedgeLegClose(
            30L, "LONG", 101L, "cycle-a", "close-key", "client-close", new BigDecimal("3"), "CLOSE", new BigDecimal("7"));
        order.verify(rounds).settleLegClose(7L, "LONG", 101L, "OPEN", 12);
        order.verifyNoMoreInteractions();
    }

    @Test
    void fullyClosedLegUsesClosedState() {
        var facts = facts("SHORT", BigDecimal.ZERO);
        when(verifier.verify(7L, "SHORT")).thenReturn(facts);

        coordinator.settle(7L, "SHORT");

        verify(positions).settleConfirmedHedgeLegClose(
            30L, "SHORT", 101L, "cycle-a", "close-key", "client-close", BigDecimal.ZERO, "CLOSE", new BigDecimal("10"));
        verify(rounds).settleLegClose(7L, "SHORT", 101L, "CLOSED", 12);
    }


    @Test
    void firstTakeProfitActionIsPassedToPositionSettlement() {
        var facts = new QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts(
            7L, 30L, "LONG", 101L, "cycle-a", "tp-key", "client-tp", 12,
            501L, new BigDecimal("5"), new BigDecimal("5"), "FIRST_TAKE_PROFIT");
        when(verifier.verify(7L, "LONG")).thenReturn(facts);

        coordinator.settle(7L, "LONG");

        verify(positions).settleConfirmedHedgeLegClose(
            30L, "LONG", 101L, "cycle-a", "tp-key", "client-tp",
            new BigDecimal("5"), "FIRST_TAKE_PROFIT", new BigDecimal("5"));
        verify(rounds).settleLegClose(7L, "LONG", 101L, "OPEN", 12);
    }

    @Test
    void settlementMethodRunsInRollbackOnExceptionTransaction() throws Exception {
        var annotation = QuantStrategyHedgeCloseSettlementCoordinator.class
            .getMethod("settle", Long.class, String.class)
            .getAnnotation(Transactional.class);

        assertNotNull(annotation);
        assertArrayEquals(new Class<?>[]{Exception.class}, annotation.rollbackFor());
    }

    @Test
    void roundSettlementFailurePropagatesAfterPositionUpdateAttempt() {
        var facts = facts("LONG", BigDecimal.ZERO);
        when(verifier.verify(7L, "LONG")).thenReturn(facts);
        doThrow(new QuantStrategyHedgeRoundService.RoundConflictException(7L))
            .when(rounds).settleLegClose(7L, "LONG", 101L, "CLOSED", 12);

        assertThrows(QuantStrategyHedgeRoundService.RoundConflictException.class,
            () -> coordinator.settle(7L, "LONG"));

        verify(positions).settleConfirmedHedgeLegClose(
            30L, "LONG", 101L, "cycle-a", "close-key", "client-close", BigDecimal.ZERO, "CLOSE", new BigDecimal("10"));
    }

    private QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts facts(String legKey, BigDecimal remaining) {
        return new QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts(
            7L, 30L, legKey, 101L, "cycle-a", "close-key", "client-close", 12,
            500L, new BigDecimal("10").subtract(remaining), remaining, "CLOSE");
    }
}
