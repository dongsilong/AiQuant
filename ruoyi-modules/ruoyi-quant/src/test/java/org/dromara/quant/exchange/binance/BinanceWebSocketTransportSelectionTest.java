package org.dromara.quant.exchange.binance;

import org.dromara.quant.config.QuantProperties;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
class BinanceWebSocketTransportSelectionTest {
    @Test
    void sdkSwitchWithConfiguredProxyReestablishesLiveStreams() {
        var config = new QuantProperties();
        config.getProxy().setHost("127.0.0.1");
        config.getProxy().setPort(7890);
        config.getBinance().setWebsocketTransport("RAW_OKHTTP");
        var gateway = new BinanceGatewayAdapter(config);
        var closed = new java.util.concurrent.atomic.AtomicInteger();
        var notified = new java.util.concurrent.atomic.AtomicInteger();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(gateway, "trackWebsocket", (Runnable) closed::incrementAndGet, (Runnable) notified::incrementAndGet);

        assertEquals(1, gateway.switchWebsocketTransport("BINANCE_SDK"));
        assertEquals("BINANCE_SDK", gateway.websocketTransport());
        assertTrue(gateway.sdkStreamsEnabled());
        assertEquals(1, closed.get(), "switch must reconnect existing LIVE sockets");
        assertEquals(1, notified.get(), "switch must signal controlled recovery");
    }

    @Test
    void invalidSdkProxySwitchPreservesExistingRawStreams() {
        var config = new QuantProperties();
        config.getBinance().setWebsocketTransport("RAW_OKHTTP");
        var gateway = new BinanceGatewayAdapter(config);
        assertFalse(gateway.sdkStreamsEnabled());
        assertEquals("RAW_OKHTTP", gateway.websocketTransport());
        config.getProxy().setHost("localhost");
        var closed = new java.util.concurrent.atomic.AtomicInteger();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(gateway, "trackWebsocket", (Runnable) closed::incrementAndGet, (Runnable) () -> {
        });
        assertThrows(IllegalArgumentException.class, () -> gateway.switchWebsocketTransport("BINANCE_SDK"));
        assertEquals(0, closed.get());
    }

    @Test
    void sdkBootstrapFailureDowngradesNewConnectionsAndPreservesExistingStreams() {
        var config = new QuantProperties();
        config.getBinance().setWebsocketTransport("BINANCE_SDK");
        var gateway = new BinanceGatewayAdapter(config);
        var closed = new java.util.concurrent.atomic.AtomicInteger();
        var notified = new java.util.concurrent.atomic.AtomicInteger();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(gateway, "trackWebsocket",
            (Runnable) closed::incrementAndGet, (Runnable) notified::incrementAndGet);

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(gateway, "fallbackToRawWebsocketTransport",
            new IllegalStateException("simulated SDK/Jetty bootstrap conflict"));

        assertEquals("RAW_OKHTTP", gateway.websocketTransport());
        assertFalse(gateway.sdkStreamsEnabled());
        assertEquals(0, closed.get(), "healthy streams remain connected until natural reconnect");
        assertEquals(0, notified.get(), "healthy stream owners must not receive a spurious disconnect");
    }

    @Test
    void rawTransportCanBeExplicitlySelected() {
        var config = new QuantProperties();
        config.getBinance().setWebsocketTransport("RAW_OKHTTP");
        var gateway = new BinanceGatewayAdapter(config);
        assertFalse(gateway.sdkStreamsEnabled());
        var closed = new java.util.concurrent.atomic.AtomicInteger();
        var notified = new java.util.concurrent.atomic.AtomicInteger();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(gateway, "trackWebsocket", (Runnable) closed::incrementAndGet, (Runnable) notified::incrementAndGet);
        assertEquals(1, gateway.switchWebsocketTransport("BINANCE_SDK"));
        assertEquals(1, closed.get());
        assertEquals(1, notified.get());
        assertTrue(gateway.sdkStreamsEnabled());
        assertEquals("BINANCE_SDK", gateway.websocketTransport());
        assertEquals(0, gateway.switchWebsocketTransport("RAW_OKHTTP"));
        assertFalse(gateway.sdkStreamsEnabled());
        assertThrows(IllegalArgumentException.class, () -> gateway.switchWebsocketTransport("unsupported"));
        assertFalse(gateway.sdkStreamsEnabled());
    }
}
