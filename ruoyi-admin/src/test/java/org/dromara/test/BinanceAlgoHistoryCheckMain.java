package org.dromara.test;

import com.binance.connector.client.common.ApiResponse;
import com.binance.connector.client.common.configuration.ClientConfiguration;
import com.binance.connector.client.common.configuration.SignatureConfiguration;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.api.DerivativesTradingUsdsFuturesRestApi;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.model.QueryAllAlgoOrdersResponse;

import java.time.Instant;

public class BinanceAlgoHistoryCheckMain {

    private static final String BASE_URL =
        "https://testnet.binancefuture.com";

    private static final String SYMBOL = "ENAUSDT";

    private static final Long RECV_WINDOW = 10000L;

    public static void main(String[] args) throws Exception {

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

        DerivativesTradingUsdsFuturesRestApi client =
            new DerivativesTradingUsdsFuturesRestApi(config);

        long endTime = System.currentTimeMillis();
        long startTime = endTime - 6L * 24 * 60 * 60 * 1000;

        System.out.println("========== 历史条件单查询 ==========");
        System.out.println("交易对：" + SYMBOL);
        System.out.println("查询开始：" + Instant.ofEpochMilli(startTime));
        System.out.println("查询结束：" + Instant.ofEpochMilli(endTime));
        System.out.println("查询环境：" + BASE_URL);

        ApiResponse<QueryAllAlgoOrdersResponse> response =
            client.queryAllAlgoOrders(
                SYMBOL,
                null,
                startTime,
                endTime,
                1000L,
                RECV_WINDOW
            );

        System.out.println(response.getData());

        System.out.println("========== 查询结束 ==========");
    }
}
