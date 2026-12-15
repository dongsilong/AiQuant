package org.dromara.quant.runtime.service;

import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StrategyPendingOrderFactsReaderTest {
    @Mock
    private ExchangeGateway gateway;

    @Test
    void openOrdersRequiresExactSymbolOrderAndClientIdentity() {
        var reader = new StrategyPendingOrderFactsReader(gateway);
        var credential = new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET");
        var matching = order("BTCUSDT", 11L, "client-11");
        var wrongClient = order("BTCUSDT", 11L, "other-client");
        when(gateway.queryOrders(credential, "BTCUSDT")).thenReturn(List.of(wrongClient, matching));

        assertEquals(matching, reader.findInOpenOrders(credential, "BTCUSDT", 11L, "client-11"));
    }

    @Test
    void openOrdersRejectsAmbiguousOrMismatchedIdentity() {
        var reader = new StrategyPendingOrderFactsReader(gateway);
        var credential = new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET");
        when(gateway.queryOrders(credential, "BTCUSDT")).thenReturn(List.of(
            order("BTCUSDT", 12L, "client-12"),
            order("BTCUSDT", 12L, "client-12")));

        assertNull(reader.findInOpenOrders(credential, "BTCUSDT", 12L, "client-12"));
        assertNull(reader.findInOpenOrders(credential, "BTCUSDT", null, " "));
    }

    @Test
    void historyUsesBoundedWindowAndExactOrderIdentity() {
        var reader = new StrategyPendingOrderFactsReader(gateway);
        var credential = new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET");
        var matching = order("BTCUSDT", 13L, "client-13");
        when(gateway.queryOrderHistory(eq(credential), eq("BTCUSDT"), any(), eq(1000L))).thenReturn(List.of(matching));

        assertEquals(matching, reader.findInHistory(credential, "BTCUSDT", 13L, "client-13",
            System.currentTimeMillis()));
        verify(gateway).queryOrderHistory(eq(credential), eq("BTCUSDT"), any(), eq(1000L));
    }

    private static ExchangeGateway.OrderSnapshot order(String symbol, Long orderId, String clientOrderId) {
        return new ExchangeGateway.OrderSnapshot(symbol, orderId, clientOrderId, "BUY", "MARKET", "NEW",
            BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ZERO, Instant.now());
    }
}
