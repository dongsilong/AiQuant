package org.dromara.test;


import com.binance.connector.client.common.ApiResponse;
import com.binance.connector.client.common.configuration.ClientConfiguration;
import com.binance.connector.client.common.configuration.SignatureConfiguration;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.api.DerivativesTradingUsdsFuturesRestApi;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.model.PositionInformationV3Response;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.model.CurrentAllOpenOrdersResponse;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.model.QueryOrderResponse;

public class BinancePositionCheckMain2 {

    private static final String BASE_URL = "https://demo-fapi.binance.com";

    private static final String SYMBOL = "ENAUSDT";

    private static final String CLIENT_ORDER_ID = "DHLd5249cee1eb9353fa3565178fa0ccb11";

    private static final Long RECV_WINDOW = 10000L;

    private static DerivativesTradingUsdsFuturesRestApi createClient() {
        String apiKey = "9hKRLOiXLEHCiRHKN8qswRAvpYUPpFjM5i1WdOuOd9e3SUAZRLZOCugDgbKbg2cb";
        String secretKey = "JtfL6iQ9RjH6WSsvsNVSdhR25OkitaD96ln3p0v6pUjBWELUes0y3OyaBjny2C1U";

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
     * 核查一：查询 ENAUSDT 实际持仓。
     *
     * 对应 GET /fapi/v3/positionRisk
     */
    private static void queryPosition(
            DerivativesTradingUsdsFuturesRestApi client) throws Exception {

        System.out.println("\n========== 1. 实际持仓查询 ==========");

        ApiResponse<PositionInformationV3Response> response =
            client.positionInformationV3(SYMBOL, RECV_WINDOW);

        System.out.println(response.getData());
    }

    /**
     * 核查二：查询 ENAUSDT 当前普通活动订单。
     *
     * 对应 GET /fapi/v1/openOrders
     */
    private static void queryOpenOrders(
            DerivativesTradingUsdsFuturesRestApi client) throws Exception {

        System.out.println("\n========== 2. 当前活动订单查询 ==========");

        ApiResponse<CurrentAllOpenOrdersResponse> response =
            client.currentAllOpenOrders(SYMBOL, RECV_WINDOW);

        System.out.println(response.getData());
    }

    /**
     * 核查三：按原始 clientOrderId 查询开仓订单。
     *
     * 对应 GET /fapi/v1/order
     */
    private static void queryOriginalOrder(
            DerivativesTradingUsdsFuturesRestApi client) throws Exception {

        System.out.println("\n========== 3. 原始开仓订单查询 ==========");

        ApiResponse<QueryOrderResponse> response =
            client.queryOrder(
                SYMBOL,
                null,
                CLIENT_ORDER_ID,
                RECV_WINDOW
            );

        System.out.println(response.getData());
    }

    public static void main(String[] args) throws Exception {

        DerivativesTradingUsdsFuturesRestApi client = createClient();

        // 三个查询独立执行，某一项失败不影响后续查询。
        try {
            queryPosition(client);
        } catch (Exception e) {
            System.err.println("持仓查询失败：" + e.getMessage());
        }

        try {
            queryOpenOrders(client);
        } catch (Exception e) {
            System.err.println("活动订单查询失败：" + e.getMessage());
        }

        try {
            queryOriginalOrder(client);
        } catch (Exception e) {
            System.err.println("原始订单查询失败：" + e.getMessage());
        }
    }
}
