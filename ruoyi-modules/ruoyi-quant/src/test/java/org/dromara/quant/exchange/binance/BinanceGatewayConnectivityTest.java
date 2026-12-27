package org.dromara.quant.exchange.binance;

import com.sun.net.httpserver.HttpServer;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
class BinanceGatewayConnectivityTest {

    @Test
    void credentialTradingAccessDoesNotDependOnAccountTransferCapability() {
        var enabled = BinanceGatewayAdapter.tradingPermissions(true, true);
        assertTrue(enabled.success());
        assertTrue(enabled.canTrade());
        assertFalse(enabled.withdrawalDisabled());

        var missing = BinanceGatewayAdapter.tradingPermissions(true, null);
        assertTrue(missing.success());
        assertFalse(missing.withdrawalDisabled());

        var safe = BinanceGatewayAdapter.tradingPermissions(true, false);
        assertTrue(safe.success());
        assertTrue(safe.withdrawalDisabled());

        var denied = BinanceGatewayAdapter.tradingPermissions(false, false);
        assertFalse(denied.success());
        assertFalse(denied.canTrade());
        var unknown = BinanceGatewayAdapter.tradingPermissions(null, false);
        assertFalse(unknown.success());
        assertTrue(unknown.message().contains("未提供"));
        assertTrue(denied.message().contains("canTrade=false"));
    }

    @Test
    void testnetMissingAccountConfigCanUseExplicitLegacyEvidenceWithoutTrading() throws IOException {
        assertCredentialValidation("TESTNET", null, true, true, 1);
        assertCredentialValidation("TESTNET", null, false, false, 1);
        assertCredentialValidation("TESTNET", null, null, false, 1);
        assertTrue(assertCredentialValidation("TESTNET", false, true, false, 1).message().contains("两个接口结果不一致"));
        assertTrue(assertCredentialValidation("TESTNET", false, false, false, 1).message().contains("account V2.canTrade=false"));
        assertTrue(assertCredentialValidation("TESTNET", false, null, false, 1).message().contains("account V2.canTrade=未提供"));
        assertTrue(assertCredentialValidation("TESTNET", null, null, false, 1).message().contains("accountConfig.canTrade=未提供"));
        assertCredentialValidation("TESTNET", true, false, true, 0);
        assertCredentialValidation("LIVE", null, true, false, 0);
        assertCredentialValidation("LIVE", false, true, false, 0);
        assertCredentialValidation("LIVE", true, false, true, 0);
    }

    @Test
    void explicitJsonNullRemainsMissingAndReadFailureCannotOverrideFalse() throws IOException {
        var missing = assertCredentialValidation("TESTNET", "{\"canTrade\":null,\"canWithdraw\":false}",
            tradePayload(true), 200, true, 1);
        assertTrue(missing.canTrade());
        var unavailable = assertCredentialValidation("TESTNET", tradePayload(false),
            "{\"code\":-2015,\"msg\":\"denied\"}", 400, false, 1);
        assertTrue(unavailable.message().contains("accountConfig.canTrade=false"));
        assertTrue(unavailable.message().contains("account V2.canTrade=未取得"));
        assertFalse(unavailable.canTrade());
    }

    private static ExchangeGateway.ConnectivityResult assertCredentialValidation(String mode, Boolean config, Boolean legacy,
                                                  boolean expected, int expectedLegacyCalls) throws IOException {
        return assertCredentialValidation(mode, tradePayload(config), tradePayload(legacy), 200, expected, expectedLegacyCalls);
    }

    private static ExchangeGateway.ConnectivityResult assertCredentialValidation(String mode, String config, String legacy,
                                                  int legacyStatus, boolean expected, int expectedLegacyCalls) throws IOException {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var unexpected = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (!"GET".equals(exchange.getRequestMethod())) unexpected.incrementAndGet();
            if (!"/fapi/v1/time".equals(path)
                && !"test-only-key".equals(exchange.getRequestHeaders().getFirst("X-MBX-APIKEY"))) unexpected.incrementAndGet();
            String body = switch (path) {
                case "/fapi/v1/time" -> "{\"serverTime\":" + System.currentTimeMillis() + "}";
                case "/fapi/v3/account" -> "{}";
                case "/fapi/v1/accountConfig" -> config;
                case "/fapi/v2/account" -> { calls.incrementAndGet(); yield legacy; }
                default -> { unexpected.incrementAndGet(); yield "{}"; }
            };
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders("/fapi/v2/account".equals(path) ? legacyStatus : 200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            var properties = new QuantProperties();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            properties.getBinance().setBaseUrl("LIVE".equals(mode) ? base : "http://127.0.0.1:1");
            properties.getBinance().setTestnetUrl("TESTNET".equals(mode) ? base : "http://127.0.0.1:1");
            var result = new BinanceGatewayAdapter(properties).validateCredential(
                new ExchangeGateway.Credential("test-only-key", "test-only-secret", "HMAC", mode));
            assertEquals(expected, result.success(), result.message());
            assertEquals(expected, result.canTrade(), result.message());
            assertEquals(expectedLegacyCalls, calls.get());
            assertEquals(0, unexpected.get());
            assertTrue(result.withdrawalDisabled());
            return result;
        } finally {
            server.stop(0);
        }
    }

    private static String tradePayload(Boolean value) {
        return value == null ? "{\"canWithdraw\":false}" : "{\"canTrade\":" + value + ",\"canWithdraw\":false}";
    }

    @Test
    void sdkTestOrderTargetsOnlyDemoTestEndpointWithOfflineInterceptor() throws Exception {
        var config = new com.binance.connector.client.common.configuration.ClientConfiguration();
        config.setUrl("https://demo-fapi.binance.com");
        var signature = new com.binance.connector.client.common.configuration.SignatureConfiguration();
        signature.setApiKey("offline-test-key");
        signature.setSecretKey("offline-test-secret");
        config.setSignatureConfiguration(signature);
        var client = new com.binance.connector.client.common.ApiClient(config);
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        client.setHttpClient(client.getHttpClient().newBuilder()
            .dns(host -> { throw new java.net.UnknownHostException("Offline SDK test: no network allowed"); })
            .addInterceptor(chain -> {
                requests.incrementAndGet();
                assertEquals("POST", chain.request().method());
                assertEquals("https", chain.request().url().scheme());
                assertEquals("demo-fapi.binance.com", chain.request().url().host());
                assertEquals("/fapi/v1/order/test", chain.request().url().encodedPath());
                return new okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("OK").body(okhttp3.ResponseBody.create("{}", okhttp3.MediaType.get("application/json")))
                    .build();
            }).build());
        var api = new com.binance.connector.client.derivatives_trading_usds_futures.rest.api.DerivativesTradingUsdsFuturesRestApi(client);
        var request = new com.binance.connector.client.derivatives_trading_usds_futures.rest.model.TestOrderRequest()
            .symbol("BTCUSDT").side(com.binance.connector.client.derivatives_trading_usds_futures.rest.model.Side.BUY)
            .type(com.binance.connector.client.derivatives_trading_usds_futures.rest.model.OrderType.MARKET).quantity(0.001);
        assertNotNull(api.testOrder(request));
        assertEquals(1, requests.get());
    }

    @Test
    void testsBinanceNetworkWithoutCredentialHeaders() throws IOException {
        AtomicReference<String> requestPath = new AtomicReference<>();
        AtomicReference<String> apiKeyHeader = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requestPath.set(exchange.getRequestURI().getPath());
            apiKeyHeader.set(exchange.getRequestHeaders().getFirst("X-MBX-APIKEY"));
            byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            QuantProperties properties = new QuantProperties();
            properties.getBinance().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());

            ExchangeGateway.ConnectivityResult result = new BinanceGatewayAdapter(properties).testConnectivity();

            assertTrue(result.success());
            assertEquals("/fapi/v1/ping", requestPath.get());
            assertFalse(apiKeyHeader.get() != null);
        } finally {
            server.stop(0);
        }
    }
}
