package org.dromara.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

public class BinanceTestnetOrderQuery {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    /**
     * 经典 Binance USDⓈ-M Futures Testnet 地址。
     * <p>
     * 如果 AiQuant 的 TESTNET 配置使用其他地址，
     * 通过 BINANCE_FUTURES_BASE_URL 环境变量覆盖。
     */
    private static final String BASE_URL = getEnv("BINANCE_FUTURES_BASE_URL", "https://demo-fapi.binance.com");

    private static final String API_KEY = "fkKxnvX17F9omG5d1LXH1VeWhovDfa23RhQvHZneWej7bXCYbjftnyh3gdcG2uqg";

    private static final String API_SECRET = "iGTc2QK5aVSkksfsF9FqYtvFYFWSp4f8i8qOCzMoC01XzAU2ikMuPEUsdNEatOXU";

    /**
     * 本次需要排查的订单。
     */
    private static final String SYMBOL = "AKEUSDT";

    private static final String CLIENT_ORDER_ID = "Q438850ea72d9759248fc14aa8b36ca9b2c";

    /**
     * quant_strategy_position_state.pending_order_time
     * Unix 时间戳，毫秒。
     */
    private static final long PENDING_ORDER_TIME = 1794982517357L;

    public static void main(String[] args) throws Exception {

        System.out.println("========== Binance Testnet 订单查询 ==========");
        System.out.println("BASE_URL       : " + BASE_URL);
        System.out.println("SYMBOL         : " + SYMBOL);
        System.out.println("CLIENT_ORDER_ID: " + CLIENT_ORDER_ID);
        System.out.println("PENDING_TIME   : " + PENDING_ORDER_TIME);

        /*
         * 第一步：通过 Client Order ID 查询订单。
         *
         * GET /fapi/v1/order
         */
        System.out.println("\n========== 1. 查询指定订单 ==========");

        Map<String, String> orderParams = new LinkedHashMap<>();
        orderParams.put("symbol", SYMBOL);
        orderParams.put("origClientOrderId", CLIENT_ORDER_ID);

        String orderResponse = signedGet("/fapi/v1/order", orderParams);

        printJson("指定订单查询结果", orderResponse);

        JsonNode orderJson = OBJECT_MAPPER.readTree(orderResponse);

        /*
         * 查询成功：取得 Binance orderId，继续查询成交。
         */
        if (orderJson.hasNonNull("orderId")) {

            String orderId = orderJson.get("orderId").asText();

            System.out.println("\n找到订单，Binance orderId = " + orderId);

            queryTradesByOrderId(orderId);

            return;
        }

        /*
         * 第二步：指定订单查询没有取得 orderId。
         *
         * 继续使用订单创建时间查询历史订单，
         * 不直接将 -2013 当成订单从未存在的证明。
         *
         * GET /fapi/v1/allOrders
         */
        System.out.println("\n========== 2. 查询时间窗口内的历史订单 ==========");

        long startTime = PENDING_ORDER_TIME - Duration.ofMinutes(30).toMillis();
        long endTime = PENDING_ORDER_TIME + Duration.ofMinutes(30).toMillis();

        Map<String, String> allOrderParams = new LinkedHashMap<>();
        allOrderParams.put("symbol", SYMBOL);
        allOrderParams.put("startTime", String.valueOf(startTime));
        allOrderParams.put("endTime", String.valueOf(endTime));
        allOrderParams.put("limit", "1000");

        String allOrdersResponse = signedGet("/fapi/v1/allOrders", allOrderParams);

        printJson("历史订单查询结果", allOrdersResponse);

        JsonNode allOrdersJson = OBJECT_MAPPER.readTree(allOrdersResponse);

        boolean matched = false;

        if (allOrdersJson.isArray()) {

            for (JsonNode item : allOrdersJson) {

                String clientOrderId = item.path("clientOrderId").asText();

                if (!CLIENT_ORDER_ID.equals(clientOrderId)) {
                    continue;
                }

                matched = true;

                System.out.println("\n========== 找到目标历史订单 ==========");
                System.out.println(OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(item));

                String orderId = item.path("orderId").asText();

                if (!orderId.isBlank()) {
                    queryTradesByOrderId(orderId);
                }
            }
        }

        /*
         * 第三步：如果历史订单列表仍未找到目标 Client Order ID，
         * 查询同一时间窗口内的账户成交记录。
         *
         * 这里返回的是候选成交，需要通过 orderId、
         * symbol、时间、方向和数量进一步核对。
         */
        if (!matched) {

            System.out.println("\n未在历史订单列表中匹配到目标 Client Order ID。");
            System.out.println("继续查询同一时间窗口内的成交记录。");

            Map<String, String> tradeParams = new LinkedHashMap<>();
            tradeParams.put("symbol", SYMBOL);
            tradeParams.put("startTime", String.valueOf(startTime));
            tradeParams.put("endTime", String.valueOf(endTime));
            tradeParams.put("limit", "1000");

            String tradesResponse = signedGet("/fapi/v1/userTrades", tradeParams);

            printJson("时间窗口内的候选成交记录", tradesResponse);
        }

        System.out.println("\n========== 查询结束 ==========");
    }

    /**
     * 根据 Binance 订单 ID 查询该订单的全部成交。
     * <p>
     * GET /fapi/v1/userTrades
     */
    private static void queryTradesByOrderId(String orderId) throws Exception {

        System.out.println("\n========== 3. 查询订单成交 ==========");
        System.out.println("Binance orderId = " + orderId);

        Map<String, String> params = new LinkedHashMap<>();
        params.put("symbol", SYMBOL);
        params.put("orderId", orderId);
        params.put("limit", "1000");

        String response = signedGet("/fapi/v1/userTrades", params);

        printJson("该订单对应的成交记录", response);
    }

    /**
     * Binance 签名 GET 请求。
     */

    private static String signedGet(
        String path,
        Map<String, String> originalParams
    ) throws Exception {

        // 每次签名请求前重新获取服务器时间偏移量。
        long serverTimeOffset = queryServerTimeOffsetMillis();

        Map<String, String> params = new LinkedHashMap<>(originalParams);

        // 使用 Binance 服务器时间计算签名时间戳。
        params.put(
            "timestamp",
            String.valueOf(System.currentTimeMillis() + serverTimeOffset)
        );

        params.put("recvWindow", "10000");

        String queryString = buildQueryString(params);

        String signature = hmacSha256(queryString, API_SECRET);

        String url = BASE_URL
            + path
            + "?"
            + queryString
            + "&signature="
            + signature;

        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(20))
            .header("X-MBX-APIKEY", API_KEY)
            .header("Accept", "application/json")
            .GET()
            .build();

        HttpResponse<String> response = HTTP_CLIENT.send(
            request,
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        );

        System.out.println("\n请求接口：" + path);
        System.out.println("HTTP Status：" + response.statusCode());

        return response.body();
    }


    /**
     * 构造 URL 查询参数。
     */
    private static String buildQueryString(Map<String, String> params) {

        StringBuilder result = new StringBuilder();

        for (Map.Entry<String, String> entry : params.entrySet()) {

            if (result.length() > 0) {
                result.append("&");
            }

            result.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8));

            result.append("=");

            result.append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }

        return result.toString();
    }

    /**
     * HMAC SHA256 签名。
     */
    private static String hmacSha256(String data, String secret) throws Exception {

        Mac mac = Mac.getInstance("HmacSHA256");

        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));

        byte[] bytes = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));

        StringBuilder result = new StringBuilder();

        for (byte b : bytes) {
            result.append(String.format("%02x", b & 0xff));
        }

        return result.toString();
    }

    /**
     * 格式化输出 JSON。
     */
    private static void printJson(String title, String response) {

        System.out.println("\n---------- " + title + " ----------");

        try {

            JsonNode json = OBJECT_MAPPER.readTree(response);

            System.out.println(OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(json));

        } catch (Exception e) {

            System.out.println(response);
        }
    }

    private static String getEnv(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static String getRequiredEnv(String name) {

        String value = System.getenv(name);

        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少环境变量：" + name);
        }

        return value;
    }

    /**
     * 获取 Binance 服务器时间偏移量。
     *
     * 通过请求发送前后的本机时间中点估算网络延迟，
     * 避免直接使用存在偏差的 Windows 系统时间。
     */
    private static long queryServerTimeOffsetMillis() throws Exception {

        long requestStart = System.currentTimeMillis();

        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(BASE_URL + "/fapi/v1/time"))
            .timeout(Duration.ofSeconds(10))
            .GET()
            .build();

        HttpResponse<String> response = HTTP_CLIENT.send(
            request,
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        );

        long responseEnd = System.currentTimeMillis();

        if (response.statusCode() != 200) {
            throw new IllegalStateException(
                "获取 Binance 服务器时间失败，HTTP "
                    + response.statusCode()
                    + "，响应："
                    + response.body()
            );
        }

        JsonNode json = OBJECT_MAPPER.readTree(response.body());

        if (!json.hasNonNull("serverTime")) {
            throw new IllegalStateException(
                "Binance 服务器时间响应缺少 serverTime：" + response.body()
            );
        }

        long serverTime = json.get("serverTime").asLong();

        // 使用请求往返时间的中点估算本机时间对应的服务器时间。
        long localMidpoint = requestStart
            + (responseEnd - requestStart) / 2;

        long offset = serverTime - localMidpoint;

        System.out.println("\n========== Binance 时间同步 ==========");
        System.out.println("本机发送时间：" + requestStart);
        System.out.println("服务器时间  ：" + serverTime);
        System.out.println("本机接收时间：" + responseEnd);
        System.out.println("时间偏移量  ：" + offset + " ms");

        return offset;
    }
}
