package org.dromara.quant.runtime;

import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfirmedOpenOrderValidationTest {
    private ExchangeGateway.OrderSnapshot order(String symbol, Long orderId, String clientOrderId, String side) {
        return new ExchangeGateway.OrderSnapshot(symbol, orderId, clientOrderId, side, "MARKET", "FILLED",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, Instant.now());
    }

    @Test
    void acceptsOnlyExactLongAndShortOrderIdentity() {
        assertTrue(StrategyRuntimeService.matchesConfirmedOpenOrder(
            order("BTCUSDT", 101L, "open-101", "BUY"), "BTCUSDT", "LONG", 101L, "open-101"));
        assertTrue(StrategyRuntimeService.matchesConfirmedOpenOrder(
            order("ETHUSDT", 102L, "open-102", "SELL"), "ETHUSDT", "SHORT", 102L, "open-102"));
    }

    @Test
    void rejectsWrongSymbolOrderClientIdOrSide() {
        var order = order("BTCUSDT", 101L, "open-101", "BUY");
        assertFalse(StrategyRuntimeService.matchesConfirmedOpenOrder(order, "ETHUSDT", "LONG", 101L, "open-101"));
        assertFalse(StrategyRuntimeService.matchesConfirmedOpenOrder(order, "BTCUSDT", "LONG", 102L, "open-101"));
        assertFalse(StrategyRuntimeService.matchesConfirmedOpenOrder(order, "BTCUSDT", "LONG", 101L, "other-client"));
        assertFalse(StrategyRuntimeService.matchesConfirmedOpenOrder(order, "BTCUSDT", "SHORT", 101L, "open-101"));
    }

    @Test
    void rejectsMissingOrderIdentityAndUnsupportedDirection() {
        var order = order("BTCUSDT", 101L, "open-101", "BUY");
        assertFalse(StrategyRuntimeService.matchesConfirmedOpenOrder(order, "BTCUSDT", "LONG", null, null));
        assertFalse(StrategyRuntimeService.matchesConfirmedOpenOrder(order, "BTCUSDT", "BOTH", 101L, "open-101"));
        assertFalse(StrategyRuntimeService.matchesConfirmedOpenOrder(null, "BTCUSDT", "LONG", 101L, "open-101"));
    }
}
