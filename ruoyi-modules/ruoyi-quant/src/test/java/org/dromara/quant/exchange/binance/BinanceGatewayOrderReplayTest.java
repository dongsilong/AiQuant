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
    @ValueSource(strings = {"ordinary", "guarded", "protection", "priority-close"})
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

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"TESTNET,true", "TESTNET,false", "LIVE,true"})
    void timeSensitiveMarketOrderDoesNotWaitBehindBulkBackgroundRead(String mode, boolean close) throws Exception {
        var writes = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String response;
                if ("/fapi/v1/time".equals(exchange.getRequestURI().getPath())) {
                    response = "{\"serverTime\":" + System.currentTimeMillis() + "}";
                } else {
                    assertEquals("POST", exchange.getRequestMethod());
                    writes.incrementAndGet();
                    response = "{\"orderId\":7,\"clientOrderId\":\"priority-close\",\"status\":\"FILLED\"}";
                }
                byte[] data = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, data.length);
                exchange.getResponseBody().write(data);
            }
        });
        server.start();
        var properties = new QuantProperties();
        properties.getBinance().setTestnetUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.getBinance().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        var gateway = new BinanceGatewayAdapter(properties);
        var scheduler = (RestRequestScheduler) org.springframework.test.util.ReflectionTestUtils.getField(gateway, "restScheduler");
        gateway.exchangeTimeOffsetMillis(mode);
        // The time sample consumed one token; reserve the remaining capacity before queuing a bulk read.
        scheduler.acquire(RestRequestScheduler.Kind.TRADE, 79);
        var bulkDone = new java.util.concurrent.CountDownLatch(1);
        Thread bulk = Thread.startVirtualThread(() -> {
            try { scheduler.acquire("127.0.0.1", RestRequestScheduler.Kind.BACKGROUND, 40); }
            catch (org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException ignored) { }
            finally { bulkDone.countDown(); }
        });
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
            while (!scheduler.diagnostics().contains("BACKGROUND_LIVE=1(") && System.nanoTime() < deadline) Thread.sleep(5);
            assertTrue(scheduler.diagnostics().contains("BACKGROUND_LIVE=1("));
            // Let the already-queued background read become eligible to reserve tokens.
            Thread.sleep(300);
            var credential = new ExchangeGateway.Credential("synthetic","synthetic","HMAC",mode);
            var request = new ExchangeGateway.OrderRequest(credential,"ONDOUSDT","SELL","MARKET",BigDecimal.ONE,
                null,close,close ? "LONG" : "SHORT","priority-close",true,close ? null : Instant.now().plusSeconds(30));
            long start = System.nanoTime();
            var future = executor.submit(() -> gateway.placeOrder(request));
            assertEquals("FILLED", future.get(1200, java.util.concurrent.TimeUnit.MILLISECONDS).status());
            System.out.println("queued bulk read, time-sensitive market order ms=" + java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start));
            assertEquals(1,writes.get());
            assertEquals(1,bulkDone.getCount(),"time-sensitive market order must not wait behind a 40-weight read");
            assertTrue(bulkDone.await(5,java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            bulk.interrupt();
            bulk.join(1000);
            gateway.shutdownClockOffsetRefreshExecutor();
            server.stop(0);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "TESTNET,false,400,-2019,true",
        "TESTNET,true,400,-2019,false",
        "LIVE,false,400,-2019,false",
        "TESTNET,false,503,-2019,false",
        "TESTNET,false,400,-1000,false"
    })
    void onlyExplicitTestnetOpeningMarginRejectionIsTerminal(String mode, boolean close, int http, int code, boolean rejected) throws Exception {
        var writes = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                boolean clock = exchange.getRequestURI().getPath().endsWith("/time");
                if (!clock) {
                    assertEquals("POST", exchange.getRequestMethod());
                    exchange.getRequestBody().readAllBytes();
                    writes.incrementAndGet();
                }
                String response = clock ? "{\"serverTime\":" + System.currentTimeMillis() + "}"
                    : "{\"code\":" + code + ",\"msg\":\"Margin is insufficient.\"}";
                byte[] data = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(clock ? 200 : http, data.length);
                exchange.getResponseBody().write(data);
            }
        });
        server.start();
        var properties = new QuantProperties();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        properties.getBinance().setTestnetUrl(url);
        properties.getBinance().setBaseUrl(url);
        var gateway = new BinanceGatewayAdapter(properties);
        try {
            var credential = new ExchangeGateway.Credential("synthetic", "synthetic", "HMAC", mode);
            var request = new ExchangeGateway.OrderRequest(credential, "ONDOUSDT", "SELL", "MARKET", BigDecimal.ONE,
                null, close, close ? "LONG" : "SHORT", "margin-reject", true, Instant.now().plusSeconds(30));
            RuntimeException failure = assertThrows(RuntimeException.class, () -> gateway.placeGuardedOrder(request, () -> true));
            assertEquals(1, writes.get(), "No POST replay");
            if (rejected) {
                assertEquals(Integer.valueOf(-2019), assertInstanceOf(ExchangeTradingPort.OrderRejectedException.class, failure).code());
            } else {
                assertInstanceOf(ExchangeTradingPort.ExchangeRequestException.class, failure);
            }
        } finally {
            gateway.shutdownClockOffsetRefreshExecutor();
            server.stop(0);
        }
    }

    private void submit(BinanceGatewayAdapter gateway, String kind, String clientId) {
        var credential = new ExchangeGateway.Credential("synthetic", "synthetic", "HMAC", "TESTNET");
        if ("protection".equals(kind)) {
            gateway.placeProtectionOrder(new ExchangeGateway.ProtectionOrderRequest(credential, "ONDOUSDT", "SELL", "BOTH", "STOP_MARKET",
                BigDecimal.ONE, BigDecimal.ONE, clientId, true));
        } else {
            var request = new ExchangeGateway.OrderRequest(credential, "ONDOUSDT", "BUY", "MARKET", BigDecimal.ONE, null,
                "priority-close".equals(kind), "BOTH", clientId, true, Instant.now().plusSeconds(30));
            if ("guarded".equals(kind)) {
                gateway.placeGuardedOrder(request, () -> true);
            } else {
                gateway.placeOrder(request);
            }
        }
    }
}
