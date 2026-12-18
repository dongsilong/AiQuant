package org.dromara.test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;

public class BinanceAlgoOrderQuery {

    private static final long ALGO_ID = 1000000291021551L;
    private static final long RECV_WINDOW = 60000L;

    public static void main(String[] args) throws Exception {

        String apiKey = "fkKxnvX17F9omG5d1LXH1VeWhovDfa23RhQvHZneWej7bXCYbjftnyh3gdcG2uqg";
        String apiSecret = "iGTc2QK5aVSkksfsF9FqYtvFYFWSp4f8i8qOCzMoC01XzAU2ikMuPEUsdNEatOXU";

        // 使用项目实际配置的 TESTNET Base URL
        String baseUrl = "https://demo-fapi.binance.com";

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

        // 1. 获取 Binance 服务器时间
        long serverTime = getBinanceServerTime(client, baseUrl);

        System.out.println("========== Binance 服务器时间 ==========");
        System.out.println("本地时间: " + System.currentTimeMillis());
        System.out.println("服务器时间: " + serverTime);
        System.out.println("时间偏移: " + (serverTime - System.currentTimeMillis()) + " ms");
        System.out.println("========================================");

        // 2. 使用服务器时间生成签名
        String queryString = "algoId=" + ALGO_ID + "&recvWindow=" + RECV_WINDOW + "&timestamp=" + serverTime;

        String signature = hmacSha256(queryString, apiSecret);

        String url = baseUrl + "/fapi/v1/algoOrder?" + queryString + "&signature=" + signature;

        // 3. 查询指定 Algo 条件单
        HttpRequest request =
            HttpRequest.newBuilder().uri(URI.create(url)).timeout(Duration.ofSeconds(20)).header("X-MBX-APIKEY", apiKey).header("Accept", "application/json").GET().build();

        System.out.println();
        System.out.println("========== Binance Algo 条件单查询 ==========");
        System.out.println("环境地址: " + baseUrl);
        System.out.println("交易对: ZROUSDT");
        System.out.println("Algo ID: " + ALGO_ID);
        System.out.println("==============================================");

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        System.out.println("HTTP Status: " + response.statusCode());
        System.out.println("Binance Response:");
        System.out.println(response.body());

        System.out.println("==============================================");

        if (response.statusCode() != 200) {
            System.err.println("条件单查询失败。");
        }
    }

    /**
     * 获取 Binance USDⓈ-M Futures 服务器时间。
     */
    private static long getBinanceServerTime(HttpClient client, String baseUrl) throws Exception {

        HttpRequest request = HttpRequest.newBuilder().uri(URI.create(baseUrl + "/fapi/v1/time")).timeout(Duration.ofSeconds(10)).GET().build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        if (response.statusCode() != 200) {
            throw new IllegalStateException("获取 Binance 服务器时间失败，HTTP " + response.statusCode() + "，响应: " + response.body());
        }

        String body = response.body();

        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("\"serverTime\"\\s*:\\s*(\\d+)").matcher(body);

        if (!matcher.find()) {
            throw new IllegalStateException("Binance 服务器时间响应格式异常: " + body);
        }

        return Long.parseLong(matcher.group(1));
    }

    /**
     * HMAC SHA256 签名。
     */
    private static String hmacSha256(String data, String secret) throws Exception {

        Mac mac = Mac.getInstance("HmacSHA256");

        SecretKeySpec secretKey = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");

        mac.init(secretKey);

        byte[] hash = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));

        return HexFormat.of().formatHex(hash);
    }

    private static String requiredEnv(String name) {

        String value = System.getenv(name);

        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少环境变量: " + name);
        }

        return value.trim();
    }
}
