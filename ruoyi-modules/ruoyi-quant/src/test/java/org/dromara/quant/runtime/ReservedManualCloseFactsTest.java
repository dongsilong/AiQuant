package org.dromara.quant.runtime;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.recovery.StrategyManualCloseReservationFacts;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReservedManualCloseFactsTest {

    @Test
    void acceptsMatchingReservedManualCloseFacts() {
        Facts facts = facts();

        assertTrue(matches(facts));
    }

    @Test
    void rejectsDirectionMismatch() {
        Facts facts = facts();
        facts.persistedState.setDirection("SHORT");

        assertFalse(matches(facts));
    }

    @Test
    void rejectsPositionQuantityMismatch() {
        Facts facts = facts();
        facts.position.setQuantity(new BigDecimal("0.9"));

        assertFalse(matches(facts));
    }

    @Test
    void rejectsPositionCycleMismatch() {
        Facts facts = facts();
        facts.currentState.setPositionCycleKey("another-cycle");

        assertFalse(matches(facts));
    }

    @Test
    void rejectsNonManualExitPendingState() {
        Facts facts = facts();
        facts.persistedState.setPendingAction("AUTO_TAKE_PROFIT");

        assertFalse(matches(facts));
    }

    @Test
    void rejectsWrongExecutionIdentityOrStatus() {
        Facts facts = facts();
        facts.record.setStrategyInstanceId(999L);

        assertFalse(matches(facts));

        facts = facts();
        facts.record.setExecutionStatus("UNKNOWN");

        assertFalse(matches(facts));
    }

    @Test
    void rejectsTargetQuantityGreaterThanCurrentPosition() {
        Facts facts = facts();
        facts.record.setTargetQuantity(new BigDecimal("1.01"));

        assertFalse(matches(facts));
    }

    @Test
    void acceptsMatchingReservedAndExchangePositionFacts() {
        PositionFacts facts = positionFacts();

        assertTrue(StrategyManualCloseReservationFacts.matchesReservedManualClosePositionFacts(
            facts.reservedPosition, facts.state, facts.record, facts.exchangePosition));
    }

    @Test
    void rejectsExchangePositionQuantityMismatch() {
        PositionFacts facts = positionFacts();
        facts.exchangePosition.setQuantity(new BigDecimal("0.40"));

        assertFalse(StrategyManualCloseReservationFacts.matchesReservedManualClosePositionFacts(
            facts.reservedPosition, facts.state, facts.record, facts.exchangePosition));
    }

    @Test
    void rejectsExchangePositionDirectionMismatch() {
        PositionFacts facts = positionFacts();
        facts.exchangePosition.setPositionSide("SHORT");

        assertFalse(StrategyManualCloseReservationFacts.matchesReservedManualClosePositionFacts(
            facts.reservedPosition, facts.state, facts.record, facts.exchangePosition));
    }

    @Test
    void recoveredPartialCloseUsesConfirmedRemainingPositionQuantity() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setPositionQty(new BigDecimal("1.00"));
        QuantPosition remaining = new QuantPosition();
        remaining.setQuantity(new BigDecimal("0.40"));

        StrategyManualCloseReservationFacts.syncRecoveredClosePositionQuantity(state, remaining);

        assertEquals(0, new BigDecimal("0.40").compareTo(state.getPositionQty()));
    }

    private static boolean matches(Facts facts) {
        return StrategyManualCloseReservationFacts.matchesReservedManualCloseFacts(facts.instance, facts.credential,
            facts.strategy, facts.symbol, facts.position, facts.currentState, facts.persistedState, facts.record);
    }

    private static Facts facts() {
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(3L);
        QuantCredential credential = new QuantCredential();
        credential.setId(1L);
        QuantStrategy strategy = new QuantStrategy();
        strategy.setId(2L);
        QuantSymbol symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        QuantPosition position = new QuantPosition();
        position.setId(5L);
        position.setQuantity(new BigDecimal("1.00"));
        position.setPositionSide("LONG");
        QuantStrategyPositionState currentState = new QuantStrategyPositionState();
        currentState.setPositionCycleKey("cycle-1");
        QuantStrategyPositionState persistedState = new QuantStrategyPositionState();
        persistedState.setInstanceId(3L);
        persistedState.setStatus("EXIT_PENDING");
        persistedState.setPendingAction("MANUAL_CLOSE_RESERVED");
        persistedState.setPositionId(5L);
        persistedState.setPositionCycleKey("cycle-1");
        persistedState.setPositionQty(new BigDecimal("1"));
        persistedState.setDirection("LONG");
        persistedState.setPendingIdempotencyKey("manual-key");
        persistedState.setPendingClientOrderId("manual-client");
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setId(99L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setSymbol("btcusdt");
        record.setPositionId(5L);
        record.setPositionCycleKey("cycle-1");
        record.setTargetQuantity(new BigDecimal("0.5"));
        record.setIdempotencyKey("manual-key");
        record.setClientOrderId("manual-client");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("RESERVED");
        return new Facts(instance, credential, strategy, symbol, position, currentState, persistedState, record);
    }

    private static PositionFacts positionFacts() {
        QuantPosition reservedPosition = new QuantPosition();
        reservedPosition.setId(5L);
        reservedPosition.setQuantity(new BigDecimal("1.00"));
        reservedPosition.setPositionSide("LONG");
        reservedPosition.setSymbol("BTCUSDT");
        QuantPosition exchangePosition = new QuantPosition();
        exchangePosition.setId(5L);
        exchangePosition.setQuantity(new BigDecimal("1.00"));
        exchangePosition.setPositionSide("LONG");
        exchangePosition.setSymbol("BTCUSDT");
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setPositionId(5L);
        state.setPositionCycleKey("cycle-1");
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("MANUAL_CLOSE_RESERVED");
        state.setPendingIdempotencyKey("manual-key");
        state.setPendingClientOrderId("manual-client");
        state.setPositionQty(new BigDecimal("1.00"));
        state.setDirection("LONG");
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setPositionId(5L);
        record.setPositionCycleKey("cycle-1");
        record.setExecutionStatus("RESERVED");
        record.setIdempotencyKey("manual-key");
        record.setClientOrderId("manual-client");
        record.setTargetQuantity(new BigDecimal("0.50"));
        record.setSymbol("BTCUSDT");
        return new PositionFacts(reservedPosition, state, record, exchangePosition);
    }

    private record PositionFacts(QuantPosition reservedPosition, QuantStrategyPositionState state,
                                 QuantExecutionRecord record, QuantPosition exchangePosition) {
    }

    private record Facts(QuantStrategyInstance instance, QuantCredential credential, QuantStrategy strategy,
                         QuantSymbol symbol, QuantPosition position, QuantStrategyPositionState currentState,
                         QuantStrategyPositionState persistedState, QuantExecutionRecord record) {
    }
}
