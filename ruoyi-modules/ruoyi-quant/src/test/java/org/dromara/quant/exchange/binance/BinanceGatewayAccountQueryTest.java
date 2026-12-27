package org.dromara.quant.exchange.binance;

import com.sun.net.httpserver.HttpServer;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class BinanceGatewayAccountQueryTest {

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {-2013, -2015})
    void onlyMissingOrderIsReturnedAsAbsent(int code) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            boolean time = exchange.getRequestURI().getPath().endsWith("/time");
            byte[] body = (time ? "{\"serverTime\":" + System.currentTimeMillis() + "}" : "{\"code\":" + code + ",\"msg\":\"query failed\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(time ? 200 : 400, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var properties = new QuantProperties();
            properties.getBinance().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var adapter = new BinanceGatewayAdapter(properties);
            var credential = new ExchangeGateway.Credential("key", "secret", "HMAC", "LIVE");
            if (code == -2013) {
                org.junit.jupiter.api.Assertions.assertNull(adapter.queryOrder(credential, "BRUSDT", 55L, "entry"));
            } else {
                org.junit.jupiter.api.Assertions.assertThrows(org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException.class, () -> adapter.queryOrder(credential,
                    "BRUSDT", 55L, "entry"));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void protectionPositionModeUsesRealResponseAndRejectsMissingMode() throws IOException {
        var payload = new AtomicReference<String>("{\"dualSidePosition\":true}");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = exchange.getRequestURI().getPath().endsWith("/time")
                ? "{\"serverTime\":" + System.currentTimeMillis() + "}" : payload.get();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var properties = new QuantProperties();
            properties.getBinance().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var gateway = new BinanceGatewayAdapter(properties);
            var credential = new ExchangeGateway.Credential("key", "secret", "HMAC", "LIVE");
            assertTrue(gateway.queryPositionModeForProtection(credential).hedgeMode());
            payload.set("{\"dualSidePosition\":false}");
            org.junit.jupiter.api.Assertions.assertFalse(gateway.queryPositionModeForProtection(credential).hedgeMode());
            payload.set("{}");
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> gateway.queryPositionModeForProtection(credential));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void orderQueriesPreserveFillAverageInsteadOfMarketOrderPriceZero() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String order = "{\"symbol\":\"BTCUSDT\",\"orderId\":88,\"clientOrderId\":\"client\",\"side\":\"BUY\"," + "\"type\":\"MARKET\",\"status\":\"FILLED\",\"price\":\"0\"," +
                "\"avgPrice\":\"101.25\",\"positionSide\":\"BOTH\",\"reduceOnly\":false," + "\"origQty\":\"2\",\"executedQty\":\"2\",\"updateTime\":" + System.currentTimeMillis() + "}";
            String response = path.endsWith("/time") ? "{\"serverTime\":" + System.currentTimeMillis() + "}" : path.endsWith("/order") ? order : "[" + order + "]";
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var properties = new QuantProperties();
            properties.getBinance().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var gateway = new BinanceGatewayAdapter(properties);
            var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");
            var order = gateway.queryOrder(credential, "BTCUSDT", 88L, "client");
            assertEquals(0, new BigDecimal("101.25").compareTo(order.averagePrice()));
            assertEquals(0, BigDecimal.ZERO.compareTo(order.price()));
            assertEquals(0, new BigDecimal("2").compareTo(order.executedQuantity()));
            assertEquals("BOTH", order.positionSide());
            assertEquals(Boolean.FALSE, order.reduceOnly());
            var now = java.time.Instant.now();
            var history = gateway.queryOrderHistory(credential, "BTCUSDT", new ExchangeGateway.TimeRange(now.minusSeconds(60), now), 10L);
            assertEquals(0, new BigDecimal("101.25").compareTo(history.getFirst().averagePrice()));
            assertEquals("BOTH", history.getFirst().positionSide());
            assertEquals(Boolean.FALSE, history.getFirst().reduceOnly());
            assertEquals(0, new BigDecimal("101.25").compareTo(gateway.queryOrders(credential, "BTCUSDT").getFirst().averagePrice()));
            assertEquals("BOTH", gateway.queryOrders(credential, "BTCUSDT").getFirst().positionSide());
            assertEquals(Boolean.FALSE, gateway.queryOrders(credential, "BTCUSDT").getFirst().reduceOnly());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void emptyPositionsDoNotRequestLeverageEndpoint() throws IOException {
        var paths = new java.util.concurrent.CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            paths.add(path);
            byte[] body = (path.endsWith("/time") ? "{\"serverTime\":" + System.currentTimeMillis() + "}" : "[]").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var properties = new QuantProperties();
            properties.getBinance().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            assertTrue(new BinanceGatewayAdapter(properties).queryPositions(new ExchangeGateway.Credential("key", "secret", "HMAC", "LIVE"), "BTCUSDT").isEmpty());
            assertTrue(paths.contains("/fapi/v3/positionRisk"));
            assertTrue(!paths.contains("/fapi/v2/positionRisk"), "empty positions must not consume another REST slot");
        } finally {
            server.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"ONE", "BOTH", "MULTIPLE", "MISSING_SIDE"})
    void accountPositionLeverageUsesExactSymbolOnlyWhenEquivalent(String scenario) throws IOException {
        var v2Symbols = new java.util.concurrent.CopyOnWriteArrayList<String>();
        String longRow = positionRow("BTCUSDT","LONG","1");
        String shortRow = positionRow("BTCUSDT","SHORT","-2");
        String ethRow = positionRow("ETHUSDT","LONG","3");
        String v3 = switch (scenario) {
            case "BOTH", "MISSING_SIDE" -> "["+longRow+","+shortRow+"]";
            case "MULTIPLE" -> "["+longRow+","+ethRow+"]";
            default -> "["+longRow+"]";
        };
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();
            String body;
            if (path.endsWith("/time")) body = "{\"serverTime\":" + System.currentTimeMillis() + "}";
            else if (path.contains("/v3/positionRisk")) body = v3;
            else if (path.contains("/v2/positionRisk")) {
                boolean scoped = query != null && query.contains("symbol=BTCUSDT");
                v2Symbols.add(scoped ? "BTCUSDT" : "ALL");
                String longLeverage = "{\"symbol\":\"BTCUSDT\",\"positionSide\":\"LONG\",\"leverage\":\"10\"}";
                String shortLeverage = "{\"symbol\":\"BTCUSDT\",\"positionSide\":\"SHORT\",\"leverage\":\"10\"}";
                String ethLeverage = "{\"symbol\":\"ETHUSDT\",\"positionSide\":\"LONG\",\"leverage\":\"5\"}";
                if (scoped && "MISSING_SIDE".equals(scenario)) body = "["+longLeverage+"]";
                else body = "["+longLeverage+","+shortLeverage+(scoped?"":","+ethLeverage)+"]";
            } else body = "[]";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var properties = new QuantProperties();
            properties.getBinance().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var positions = new BinanceGatewayAdapter(properties).queryPositions(new ExchangeGateway.Credential("key","secret","HMAC","LIVE"),null);
            assertEquals("ONE".equals(scenario)?1:2,positions.size());
            assertEquals(Integer.valueOf(10),positions.getFirst().leverage());
            if (positions.size()==2) assertEquals(Integer.valueOf("MULTIPLE".equals(scenario)?5:10),positions.get(1).leverage());
            assertEquals(switch(scenario) {
                case "MULTIPLE" -> List.of("ALL");
                case "MISSING_SIDE" -> List.of("BTCUSDT","ALL");
                default -> List.of("BTCUSDT");
            },v2Symbols);
        } finally { server.stop(0); }
    }

    private static String positionRow(String symbol,String side,String quantity) {
        return "{\"symbol\":\""+symbol+"\",\"positionSide\":\""+side+"\",\"positionAmt\":\""+quantity
            +"\",\"entryPrice\":\"100\",\"markPrice\":\"101\",\"unRealizedProfit\":\"1\",\"liquidationPrice\":\"90\",\"positionInitialMargin\":\"10\",\"updateTime\":1000}";
    }

    @Test
    void queriesOnlyOpenOrdersForCurrentOrders() throws IOException {
        AtomicReference<String> orderPath = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/openOrders") || path.endsWith("/allOrders")) {
                orderPath.set(path);
            }
            byte[] response = path.endsWith("/time") ? ("{\"serverTime\":" + System.currentTimeMillis() + "}").getBytes(StandardCharsets.UTF_8) :
                "[]".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            QuantProperties properties = new QuantProperties();
            properties.getBinance().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());

            List<ExchangeGateway.OrderSnapshot> orders = new BinanceGatewayAdapter(properties).queryOrders(new ExchangeGateway.Credential("key", "secret", "HMAC", "LIVE"), null);

            assertTrue(orders.isEmpty());
            assertEquals("/fapi/v1/openOrders", orderPath.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void queriesConditionalOrdersAndRetainsProtectionFlags() throws IOException {
        AtomicReference<String> requestedPath = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body;
            if (path.endsWith("/time")) {
                body = "{\"serverTime\":" + System.currentTimeMillis() + "}";
            } else {
                requestedPath.set(path);
                body = "[{\"algoId\":123,\"clientAlgoId\":\"protect\",\"symbol\":\"PUMPUSDT\",\"side\":\"SELL\",\"positionSide\":\"BOTH\",\"orderType\":\"STOP_MARKET\"," +
                    "\"algoStatus\":\"NEW\",\"quantity\":\"100\",\"triggerPrice\":\"1.8\",\"reduceOnly\":true,\"closePosition\":false,\"updateTime\":1000}]";
            }
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            QuantProperties properties = new QuantProperties();
            properties.getBinance().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var orders = new BinanceGatewayAdapter(properties).queryProtectionOrders(new ExchangeGateway.Credential("key", "secret", "HMAC", "LIVE"), null);
            assertEquals("/fapi/v1/openAlgoOrders", requestedPath.get());
            assertEquals(1, orders.size());
            assertTrue(orders.getFirst().reduceOnly());
            assertEquals(new java.math.BigDecimal("1.8"), orders.getFirst().triggerPrice());
        } finally {
            server.stop(0);
        }
    }


    @Test
    void signedHistoryReadRefreshesClockAndRetriesOnceAfterInvalidTimestamp() throws IOException {
        var timeCalls = new java.util.concurrent.atomic.AtomicInteger();
        var historyCalls = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fapi/v1/time", exchange -> {
            long skewMillis = timeCalls.incrementAndGet() == 1 ? 1_500L : 0L;
            byte[] body = ("{\"serverTime\":" + (System.currentTimeMillis() + skewMillis) + "}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/fapi/v1/allOrders", exchange -> {
            int attempt = historyCalls.incrementAndGet();
            long timestamp = java.util.Arrays.stream(exchange.getRequestURI().getRawQuery().split("&"))
                .filter(value -> value.startsWith("timestamp="))
                .map(value -> value.substring("timestamp=".length()))
                .mapToLong(Long::parseLong)
                .findFirst()
                .orElseThrow();
            int status = attempt == 1 && timestamp > System.currentTimeMillis() + 999 ? 400 : 200;
            String body = status == 400
                ? "{\"code\":-1021,\"msg\":\"Timestamp for this request was 1000ms ahead of the server's time.\"}"
                : "[]";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var properties = new QuantProperties();
            properties.getBinance().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var gateway = new BinanceGatewayAdapter(properties);
            var now = java.time.Instant.now();

            var history = gateway.queryOrderHistory(
                new ExchangeGateway.Credential("test-key", "test-secret", "HMAC", "LIVE"),
                "BTCUSDT", new ExchangeGateway.TimeRange(now.minusSeconds(60), now), 10L);

            assertTrue(history.isEmpty());
            assertEquals(2, timeCalls.get(), "initial sync and one forced refresh are expected");
            assertEquals(2, historyCalls.get(), "the read should be retried once after -1021");
        } finally {
            server.stop(0);
        }
    }


    @Test
    void queriesTradingSettingsForUnicodeSymbolAndEncodesItInSignedRequest() throws IOException {
        AtomicReference<String> rawQuery = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body;
            if (path.endsWith("/time")) {
                body = "{\"serverTime\":" + System.currentTimeMillis() + "}";
            } else {
                rawQuery.set(exchange.getRequestURI().getRawQuery());
                body = "[{\"symbol\":\"牛来USDT\",\"leverage\":\"5\",\"marginType\":\"ISOLATED\"}]";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var properties = new QuantProperties();
            properties.getBinance().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var gateway = new BinanceGatewayAdapter(properties);
            var credential = new ExchangeGateway.Credential("test-key", "test-secret", "HMAC", "LIVE");

            var settings = gateway.querySymbolTradingSettings(credential, "牛来USDT");

            assertEquals("牛来USDT", settings.symbol());
            assertEquals("ISOLATED", settings.marginMode());
            assertEquals(5, settings.leverage());
            assertTrue(rawQuery.get().contains("%E7%89%9B%E6%9D%A5USDT"), rawQuery.get());
            assertTrue(java.net.URLDecoder.decode(rawQuery.get(), StandardCharsets.UTF_8).contains("symbol=牛来USDT"));
        } finally {
            server.stop(0);
        }
    }


    @Test
    void freshAccountSnapshotDoesNotJoinEarlierSharedAccountQuery() throws Exception {
        var accountCalls = new java.util.concurrent.atomic.AtomicInteger();
        var firstAccountEntered = new java.util.concurrent.CountDownLatch(1);
        var secondAccountEntered = new java.util.concurrent.CountDownLatch(1);
        var releaseFirstAccount = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body;
            if (path.endsWith("/time")) {
                body = "{\"serverTime\":" + System.currentTimeMillis() + "}";
            } else if (path.endsWith("/account")) {
                int count = accountCalls.incrementAndGet();
                if (count == 1) {
                    firstAccountEntered.countDown();
                    try {
                        releaseFirstAccount.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IOException(ex);
                    }
                } else if (count == 2) {
                    secondAccountEntered.countDown();
                }
                body = "{\"totalWalletBalance\":\"100\",\"availableBalance\":\"90\","
                    + "\"totalMarginBalance\":\"100\",\"totalUnrealizedProfit\":\"0\"}";
            } else {
                body = "{}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var properties = new QuantProperties();
            properties.getBinance().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var gateway = new BinanceGatewayAdapter(properties);
            var credential = new ExchangeGateway.Credential("key", "secret", "HMAC", "LIVE");

            var first = java.util.concurrent.CompletableFuture.supplyAsync(() -> gateway.queryAccount(credential));
            assertTrue(firstAccountEntered.await(5, java.util.concurrent.TimeUnit.SECONDS));

            var fresh = java.util.concurrent.CompletableFuture.supplyAsync(() -> gateway.queryAccountFresh(credential));
            assertTrue(secondAccountEntered.await(5, java.util.concurrent.TimeUnit.SECONDS),
                "fresh balance query must start independently while an earlier shared query is pending");

            var position = java.util.concurrent.CompletableFuture.supplyAsync(() -> gateway.queryAccountForPosition(credential));
            releaseFirstAccount.countDown();

            assertTrue(first.get(5, java.util.concurrent.TimeUnit.SECONDS) != null);
            assertTrue(fresh.get(5, java.util.concurrent.TimeUnit.SECONDS) != null);
            assertTrue(position.get(5, java.util.concurrent.TimeUnit.SECONDS) != null);
            assertEquals(3, accountCalls.get(), "普通查询、余额新鲜查询和持仓核验必须分别保留各自的请求边界");
        } finally {
            releaseFirstAccount.countDown();
            server.stop(0);
            executor.shutdownNow();
        }
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"TESTNET", "LIVE"})
    void openingProtectionReadsKeepBothExactEndpointsAndOnlyElevateTestnet(String mode) throws Exception {
        var calls = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath(); calls.add(path);
            String payload = path.endsWith("/time") ? "{\"serverTime\":" + System.currentTimeMillis() + "}"
                : path.endsWith("/account") ? "{\"totalWalletBalance\":\"100\",\"availableBalance\":\"90\",\"totalMarginBalance\":\"100\",\"totalUnrealizedProfit\":\"0\"}" : "[]";
            byte[] data = payload.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, data.length); exchange.getResponseBody().write(data); exchange.close();
        });
        server.start();
        var properties = new QuantProperties();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        properties.getBinance().setBaseUrl(url); properties.getBinance().setTestnetUrl(url);
        var gateway = new BinanceGatewayAdapter(properties);
        try {
            gateway.exchangeTimeOffsetMillis(mode);
            var scheduler = org.mockito.Mockito.mock(RestRequestScheduler.class);
            org.springframework.test.util.ReflectionTestUtils.setField(gateway, "restScheduler", scheduler);
            var credential = new ExchangeGateway.Credential("test", "test", "HMAC", mode);
            assertEquals(0, BigDecimal.valueOf(100).compareTo(gateway.queryAccountForOpeningProtection(credential).walletBalance()));
            assertTrue(gateway.queryPositionsForOpeningProtection(credential).isEmpty());
            var expected = "TESTNET".equals(mode) ? RestRequestScheduler.Kind.PROTECTION_VERIFY : RestRequestScheduler.Kind.POSITION_VERIFY;
            org.mockito.Mockito.verify(scheduler, org.mockito.Mockito.times(2)).acquire(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(expected), org.mockito.ArgumentMatchers.eq(5));
            assertEquals(1, calls.stream().filter(x -> x.equals("/fapi/v3/account")).count());
            assertEquals(1, calls.stream().filter(x -> x.equals("/fapi/v3/positionRisk")).count());
        } finally { gateway.shutdownClockOffsetRefreshExecutor(); server.stop(0); }
    }

    @Test
    void filledOpeningProtectionReadDoesNotWaitForAgedFortyWeightAccountRequest() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String payload = path.endsWith("/time") ? "{\"serverTime\":" + System.currentTimeMillis() + "}"
                : path.endsWith("/account") ? "{\"totalWalletBalance\":\"100\",\"availableBalance\":\"90\",\"totalMarginBalance\":\"100\",\"totalUnrealizedProfit\":\"0\"}" : "[]";
            byte[] data = payload.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, data.length); exchange.getResponseBody().write(data); exchange.close();
        });
        server.start();
        var properties = new QuantProperties(); properties.getBinance().setTestnetUrl("http://127.0.0.1:" + server.getAddress().getPort());
        var gateway = new BinanceGatewayAdapter(properties);
        var scheduler = new RestRequestScheduler(100);
        var bulkDone = new java.util.concurrent.CountDownLatch(1);
        var bulkError = new AtomicReference<Throwable>();
        Thread bulk = null;
        try {
            gateway.exchangeTimeOffsetMillis("TESTNET");
            org.springframework.test.util.ReflectionTestUtils.setField(gateway, "restScheduler", scheduler);
            scheduler.acquire("127.0.0.1", RestRequestScheduler.Kind.TRADE, 80);
            bulk = Thread.startVirtualThread(() -> {
                try { scheduler.acquire("127.0.0.1", RestRequestScheduler.Kind.ACCOUNT, 40); }
                catch (Throwable ex) { bulkError.set(ex); } finally { bulkDone.countDown(); }
            });
            long queuedDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
            while (!scheduler.diagnostics().contains("ACCOUNT_LIVE=1(") && System.nanoTime() < queuedDeadline) Thread.sleep(2);
            assertTrue(scheduler.diagnostics().contains("ACCOUNT_LIVE=1("));
            Thread.sleep(2100); // Exercise the aged ACCOUNT reservation with insufficient weight for its bulk request.
            var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
            long started = System.nanoTime();
            try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var account = executor.submit(() -> gateway.queryAccountForOpeningProtection(credential));
                var positions = executor.submit(() -> gateway.queryPositionsForOpeningProtection(credential));
                assertEquals(0, BigDecimal.valueOf(100).compareTo(account.get(1200,java.util.concurrent.TimeUnit.MILLISECONDS).walletBalance()));
                assertTrue(positions.get(1200,java.util.concurrent.TimeUnit.MILLISECONDS).isEmpty());
                assertEquals(1, bulkDone.getCount(), "exact opening facts must precede the aged bulk query");
            }
            System.out.println("Opening protection parallel HTTP bounded latency ms=" + java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
            assertTrue(bulkDone.await(5,java.util.concurrent.TimeUnit.SECONDS)); assertEquals(null,bulkError.get());
        } finally { if (bulk!=null) { bulk.interrupt(); bulk.join(1000); } gateway.shutdownClockOffsetRefreshExecutor(); server.stop(0); }
    }

}
