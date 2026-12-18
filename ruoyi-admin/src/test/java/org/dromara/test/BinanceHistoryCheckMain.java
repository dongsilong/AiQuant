package org.dromara.test;


import com.binance.connector.client.common.ApiResponse;
import com.binance.connector.client.common.configuration.ClientConfiguration;
import com.binance.connector.client.common.configuration.SignatureConfiguration;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.api.DerivativesTradingUsdsFuturesRestApi;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.model.CurrentAllAlgoOpenOrdersResponse;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.model.AllOrdersResponse;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.model.AccountTradeListResponse;

import java.time.Instant;

public class BinanceHistoryCheckMain {

    private static final String BASE_URL =
        "https://testnet.binancefuture.com";

    private static final String SYMBOL = "ENAUSDT";

    private static final String CLIENT_ORDER_ID =
        "DHLd5249cee1eb9353fa3565178fa0ccb11";

    private static final Long RECV_WINDOW = 10000L;

    private static DerivativesTradingUsdsFuturesRestApi createClient() {

        String apiKey = "9hKRLOiXLEHCiRHKN8qswRAvpYUPpFjM5i1WdOuOd9e3SUAZRLZOCugDgbKbg2cb";
        String secretKey = "JtfL6iQ9RjH6WSsvsNVSdhR25OkitaD96ln3p0v6pUjBWELUes0y3OyaBjny2C1U";

        if (apiKey == null || apiKey.isBlank()
                || secretKey == null || secretKey.isBlank()) {
            throw new IllegalStateException(
                "请设置 BINANCE_API_KEY 和 BINANCE_API_SECRET"
            );
        }

        ClientConfiguration config = new ClientConfiguration();
        config.setUrl(BASE_URL);
        config.setRetries(0);

        SignatureConfiguration signature = new SignatureConfiguration();
        signature.setApiKey(apiKey);
        signature.setSecretKey(secretKey);

        config.setSignatureConfiguration(signature);

        return new DerivativesTradingUsdsFuturesRestApi(config);
    }

    /**
     * 核查一：查询活动条件单。
     *
     * GET /fapi/v1/openAlgoOrders
     */
    private static void queryAlgoOpenOrders(
            DerivativesTradingUsdsFuturesRestApi client) throws Exception {

        System.out.println("\n========== 1. 活动条件单查询 ==========");

        String algoType = "CONDITIONAL";

        ApiResponse<CurrentAllAlgoOpenOrdersResponse> response =
            client.currentAllAlgoOpenOrders(
                algoType,
                SYMBOL,
                null,
                RECV_WINDOW
            );

        System.out.println(response.getData());
    }

    /**
     * 核查二：查询最近六天历史订单。
     *
     * GET /fapi/v1/allOrders
     *
     * Binance 此接口要求查询时间区间小于 7 天。
     */
    private static void queryAllOrders(
            DerivativesTradingUsdsFuturesRestApi client,
            long startTime,
            long endTime) throws Exception {

        System.out.println("\n========== 2. 历史订单查询 ==========");

        ApiResponse<AllOrdersResponse> response =
            client.allOrders(
                SYMBOL,
                null,
                startTime,
                endTime,
                1000L,
                RECV_WINDOW
            );

        System.out.println(response.getData());

        System.out.println(
            "请重点查找 clientOrderId = " + CLIENT_ORDER_ID
        );
    }

    /**
     * 核查三：查询最近六天历史成交。
     *
     * GET /fapi/v1/userTrades
     */
    private static void queryUserTrades(
            DerivativesTradingUsdsFuturesRestApi client,
            long startTime,
            long endTime) throws Exception {

        System.out.println("\n========== 3. 历史成交查询 ==========");

        ApiResponse<AccountTradeListResponse> response =
            client.accountTradeList(
                SYMBOL,
                null,
                startTime,
                endTime,
                null,
                1000L,
                RECV_WINDOW
            );

        System.out.println(response.getData());
    }

    public static void main(String[] args) throws Exception {

        DerivativesTradingUsdsFuturesRestApi client = createClient();

        // 使用最近六天，满足 Binance 小于七天的查询窗口限制。
        long endTime = System.currentTimeMillis();
        long startTime = endTime - 6L * 24 * 60 * 60 * 1000;

        System.out.println("========== Binance TESTNET 历史核查 ==========");
        System.out.println("交易对：" + SYMBOL);
        System.out.println("原始订单：" + CLIENT_ORDER_ID);
        System.out.println("查询开始：" + Instant.ofEpochMilli(startTime));
        System.out.println("查询结束：" + Instant.ofEpochMilli(endTime));
        System.out.println("查询环境：" + BASE_URL);

        try {
            queryAlgoOpenOrders(client);
        } catch (Exception e) {
            System.err.println("条件单查询失败：" + e.getMessage());
        }

        try {
            queryAllOrders(client, startTime, endTime);
        } catch (Exception e) {
            System.err.println("历史订单查询失败：" + e.getMessage());
        }

        try {
            queryUserTrades(client, startTime, endTime);
        } catch (Exception e) {
            System.err.println("历史成交查询失败：" + e.getMessage());
        }

        System.out.println("\n========== 核查结束 ==========");
    }
}
