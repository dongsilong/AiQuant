package org.dromara.quant.exchange.binance;

import com.binance.connector.client.common.websocket.adapter.stream.StreamConnectionInterface;
import com.binance.connector.client.common.websocket.configuration.WebSocketClientConfiguration;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BinanceSdkStreamTransportTest {
    @Test
    void leavesMarketReconnectToTheHubBeforeSdkPeriodicRotation() {
        WebSocketClientConfiguration configuration = BinanceSdkStreamTransport.marketConfiguration("wss://example.test/stream", null);

        assertEquals(24 * 60 * 60 * 1000, configuration.getReconnectIntervalTime());
    }

    @Test
    void usesPublicConcreteJettyListenerType() {
        assertTrue(Modifier.isPublic(MarketStreamConnectionWrapper.class.getModifiers()));
    }

    @Test
    void exposesJettyCallbackBasedMarketCloseSignature() throws Exception {
        var close = MarketStreamConnectionWrapper.class.getMethod("onWebSocketClose", int.class, String.class,
            org.eclipse.jetty.websocket.api.Callback.class);
        assertTrue(Modifier.isPublic(close.getModifiers()));
    }

    @Test
    void notifiesTheMarketOwnerWhenSdkSocketClosesInsteadOfAllowingSdkReconnect() {
        AtomicBoolean disconnected = new AtomicBoolean();

        var connection = new MarketStreamConnectionWrapper(BinanceSdkStreamTransport.marketConfiguration("wss://example.test/stream", null),
            new com.google.gson.Gson(), () -> disconnected.set(true), "BTCUSDT", "1m");
        var callback = org.mockito.Mockito.mock(org.eclipse.jetty.websocket.api.Callback.class);
        connection.onWebSocketClose(1006, "Session Closed", callback);
        org.mockito.Mockito.verify(callback).succeed();

        assertTrue(disconnected.get());
    }

    @Test
    void drainsSdkQueuesWithoutWaitingOnEmptyStreamsAndKeepsFairOrder() {
        BlockingQueue<String> trades = new LinkedBlockingQueue<>();
        BlockingQueue<String> marks = new LinkedBlockingQueue<>();
        BlockingQueue<String> klines = new LinkedBlockingQueue<>();
        trades.addAll(List.of("trade-1", "trade-2"));
        marks.add("mark-1");
        klines.add("kline-1");
        List<String> received = new ArrayList<>();

        int drained = BinanceSdkStreamTransport.drainAvailable(List.of(trades, marks, klines), received::add, 8);

        assertEquals(4, drained);
        assertEquals(List.of("trade-1", "mark-1", "kline-1", "trade-2"), received);
        assertEquals(0, BinanceSdkStreamTransport.drainAvailable(List.of(trades, marks, klines), received::add, 8));
    }

    @Test
    void connectsSdkBeforeCreatingStreamSubscriptions() {
        AtomicBoolean connected = new AtomicBoolean();
        List<String> calls = new ArrayList<>();
        StreamConnectionInterface connection = org.mockito.Mockito.mock(StreamConnectionInterface.class);
        org.mockito.Mockito.when(connection.isConnected()).thenAnswer(invocation -> {
            calls.add("isConnected");
            return connected.get();
        });
        org.mockito.Mockito.doAnswer(invocation -> {
            calls.add("connect");
            connected.set(true);
            return null;
        }).when(connection).connect();

        BinanceSdkStreamTransport.ensureConnected(connection);

        assertEquals(List.of("isConnected", "connect", "isConnected"), calls);
    }
}
