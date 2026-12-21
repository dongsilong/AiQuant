package org.dromara.quant.runtime;

import org.dromara.quant.runtime.execution.StrategyRuntimeExecutionState;
import org.dromara.quant.runtime.recovery.StrategyPendingOrderFacts;
import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfirmedOpenOrderValidationTest {
    private ExchangeGateway.OrderSnapshot order(String symbol, Long orderId, String clientOrderId, String side) {
        return new ExchangeGateway.OrderSnapshot(symbol, orderId, clientOrderId, side, "MARKET", "FILLED",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, Instant.now());
    }

    private ExchangeGateway.OrderSnapshot orderWithStatus(String status) {
        return new ExchangeGateway.OrderSnapshot("BTCUSDT", 101L, "open-101", "BUY", "MARKET", status,
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, Instant.now());
    }

    @Test
    void mapsFilledAndTerminalPartialOrderStatesToDistinctOpenFacts() {
        assertEquals(org.dromara.quant.execution.ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER,
            StrategyRuntimeExecutionState.confirmedOpenSource(false, orderWithStatus("FILLED")));
        for (String status : java.util.List.of("CANCELED", "EXPIRED", "REJECTED")) {
            assertEquals(org.dromara.quant.execution.ConfirmedOpenExecution.Source.EXCHANGE_TERMINAL_PARTIAL_ORDER,
                StrategyRuntimeExecutionState.confirmedOpenSource(false, orderWithStatus(status)));
        }
    }

    @Test
    void refusesNonTerminalOrdersAsConfirmedOpenFacts() {
        for (String status : java.util.List.of("NEW", "PARTIALLY_FILLED", "PENDING_CANCEL")) {
            assertThrows(IllegalArgumentException.class,
                () -> StrategyRuntimeExecutionState.confirmedOpenSource(false, orderWithStatus(status)));
        }
        assertThrows(IllegalArgumentException.class,
            () -> StrategyRuntimeExecutionState.confirmedOpenSource(false, null));
    }

    @Test
    void acceptsOnlyExactLongAndShortOrderIdentity() {
        assertTrue(StrategyPendingOrderFacts.matchesConfirmedOpenOrder(
            order("BTCUSDT", 101L, "open-101", "BUY"), "BTCUSDT", "LONG", 101L, "open-101"));
        assertTrue(StrategyPendingOrderFacts.matchesConfirmedOpenOrder(
            order("ETHUSDT", 102L, "open-102", "SELL"), "ETHUSDT", "SHORT", 102L, "open-102"));
    }

    @Test
    void rejectsWrongSymbolOrderClientIdOrSide() {
        var order = order("BTCUSDT", 101L, "open-101", "BUY");
        assertFalse(StrategyPendingOrderFacts.matchesConfirmedOpenOrder(order, "ETHUSDT", "LONG", 101L, "open-101"));
        assertFalse(StrategyPendingOrderFacts.matchesConfirmedOpenOrder(order, "BTCUSDT", "LONG", 102L, "open-101"));
        assertFalse(StrategyPendingOrderFacts.matchesConfirmedOpenOrder(order, "BTCUSDT", "LONG", 101L, "other-client"));
        assertFalse(StrategyPendingOrderFacts.matchesConfirmedOpenOrder(order, "BTCUSDT", "SHORT", 101L, "open-101"));
    }

    @Test
    void rejectsMissingOrderIdentityAndUnsupportedDirection() {
        var order = order("BTCUSDT", 101L, "open-101", "BUY");
        assertFalse(StrategyPendingOrderFacts.matchesConfirmedOpenOrder(order, "BTCUSDT", "LONG", null, null));
        assertFalse(StrategyPendingOrderFacts.matchesConfirmedOpenOrder(order, "BTCUSDT", "BOTH", 101L, "open-101"));
        assertFalse(StrategyPendingOrderFacts.matchesConfirmedOpenOrder(null, "BTCUSDT", "LONG", 101L, "open-101"));
    }
}
