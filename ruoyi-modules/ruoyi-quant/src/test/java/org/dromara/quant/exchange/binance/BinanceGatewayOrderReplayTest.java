package org.dromara.quant.exchange.binance;

import com.sun.net.httpserver.HttpServer;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.ExchangeTradingPort;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
class BinanceGatewayOrderReplayTest {
    @ParameterizedTest
    @ValueSource(strings = {"ordinary", "guarded", "protection"})
    void ambiguous503NeverSendsTheSameOrderTwice(String kind) throws Exception {
        var writes = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String response;
                int status = 200;
                if (exchange.getRequestURI().getPath().endsWith("/time")) {
                    response = "{\"serverTime\":" + System.currentTimeMillis() + "}";
                } else {
                    exchange.getRequestBody().readAllBytes();
                    int n = writes.incrementAndGet();
                    if (n == 1) {
                        status = 503;
                        exchange.getResponseHeaders().set("Retry-After", "0");
                        response = "{\"code\":-1000,\"msg\":\"Unknown error\"}";
                    } else {
                        response = "protection".equals(kind)
                            ? "{\"algoId\":2,\"clientAlgoId\":\"second\",\"algoStatus\":\"NEW\"}"
                            : "{\"orderId\":2,\"clientOrderId\":\"second\",\"status\":\"FILLED\"}";
                    }
                }
                byte[] data = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, data.length);
                exchange.getResponseBody().write(data);
            }
        });
        server.start();
        try {
            var properties = new QuantProperties();
            properties.getBinance().setTestnetUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var gateway = new BinanceGatewayAdapter(properties);
            RuntimeException failure = null;
            try {
                submit(gateway, kind, "first");
            } catch (RuntimeException ex) {
                failure = ex;
            }
            assertEquals(1, writes.get(), "physical POST must never be replayed even if the response was ambiguous");
            assertInstanceOf(ExchangeTradingPort.ExchangeRequestException.class, failure);
            assertFalse(failure instanceof ExchangeTradingPort.OrderNotSentException);
            assertFalse(failure instanceof ExchangeTradingPort.OrderRejectedException);
            submit(gateway, kind, "second");
            assertEquals(2, writes.get(), "independent subsequent order must remain available");
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void protectionFailureBeforeAnyPhysicalRequestIsNotUnknown(boolean warmClock) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var writes = new AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                if ("POST".equals(exchange.getRequestMethod())) writes.incrementAndGet();
                byte[] data = ("{\"serverTime\":" + System.currentTimeMillis() + "}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Connection", "close");
                exchange.sendResponseHeaders(200, data.length); exchange.getResponseBody().write(data);
            }
        });
        int port = server.getAddress().getPort(); server.start();
        var properties = new QuantProperties();
        properties.getBinance().setTestnetUrl("http://127.0.0.1:" + port);
        var gateway = new BinanceGatewayAdapter(properties);
        try { if (warmClock) gateway.exchangeTimeOffsetMillis("TESTNET"); }
        finally { server.stop(0); }
        assertThrows(ExchangeTradingPort.OrderNotSentException.class, () -> submit(gateway,"protection","never-written"));
        assertEquals(0,writes.get());
    }

    @org.junit.jupiter.api.Test
    void protectionResponseTimeoutAfterPhysicalSendRemainsUnknown() throws Exception {
        var writes = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                if ("POST".equals(exchange.getRequestMethod())) {
                    exchange.getRequestBody().readAllBytes(); writes.incrementAndGet();
                    try { Thread.sleep(3800); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    return;
                }
                byte[] data = ("{\"serverTime\":" + System.currentTimeMillis() + "}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200,data.length); exchange.getResponseBody().write(data);
            }
        });
        server.start();
        try {
            var properties = new QuantProperties();
            properties.getBinance().setTestnetUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var gateway = new BinanceGatewayAdapter(properties);
            assertThrows(ExchangeTradingPort.ExchangeRequestException.class, () -> submit(gateway,"protection","written-timeout"));
            assertEquals(1,writes.get());
        } finally { server.stop(0); }
    }

    private void submit(BinanceGatewayAdapter gateway, String kind, String clientId) {
        var credential = new ExchangeGateway.Credential("synthetic", "synthetic", "HMAC", "TESTNET");
        if ("protection".equals(kind)) {
            gateway.placeProtectionOrder(new ExchangeGateway.ProtectionOrderRequest(credential, "ONDOUSDT", "SELL", "BOTH", "STOP_MARKET",
                BigDecimal.ONE, BigDecimal.ONE, clientId, true));
        } else {
            var request = new ExchangeGateway.OrderRequest(credential, "ONDOUSDT", "BUY", "MARKET", BigDecimal.ONE, null,
                false, "BOTH", clientId, true, Instant.now().plusSeconds(30));
            if ("guarded".equals(kind)) {
                gateway.placeGuardedOrder(request, () -> true);
            } else {
                gateway.placeOrder(request);
            }
        }
    }
}
