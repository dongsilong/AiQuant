package org.dromara.quant.exchange.binance;

import com.binance.connector.client.derivatives_trading_usds_futures.rest.api.DerivativesTradingUsdsFuturesRestApi;
import com.binance.connector.client.derivatives_trading_usds_futures.websocket.stream.api.DerivativesTradingUsdsFuturesWebSocketStreams;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 无需账户、无需网络的官方 Java Connector 契约检查。
 * 项目固定使用 io.github.binance:binance-derivatives-trading-usds-futures:13.0.0。
 * 新增直连 REST/WS 前必须核实 SDK 是否已有该接口。
 */
@Tag("dev")
class BinanceSdkContractTest {
    @Test
    void officialRestSdkProvidesAllRequiredTradingAndAccountOperations() {
        Set<String> methods = Arrays.stream(DerivativesTradingUsdsFuturesRestApi.class.getMethods()).map(Method::getName).collect(Collectors.toSet());
        for (String required : new String[]{"symbolPriceTickerV2", "markPrice", "klineCandlestickData", "compressedAggregateTradesList", "checkServerTime", "newOrder",
            "newAlgoOrder", "queryOrder", "accountTradeList", "positionInformationV3", "currentAllOpenOrders", "startUserDataStream", "keepaliveUserDataStream",
            "closeUserDataStream", "positionInformationV2", "symbolConfiguration"}) {
            assertTrue(methods.contains(required), "SDK 13.0.0 lacks required REST method: " + required);
        }
    }

    @Test
    void incomeHistoryUsesSdk13SignatureWithoutRemovedPageParameter() {
        assertTrue(Arrays.stream(DerivativesTradingUsdsFuturesRestApi.class.getMethods())
            .anyMatch(method -> method.getName().equals("getIncomeHistory") && method.getParameterCount() == 6),
            "SDK 13.0.0 getIncomeHistory must expose the six-parameter signature without page");
    }

    @Test
    void officialWebSocketSdkExposesKlineAndUserDataStreams() {
        Set<String> methods = Arrays.stream(DerivativesTradingUsdsFuturesWebSocketStreams.class.getMethods()).map(Method::getName).collect(Collectors.toSet());
        assertTrue(methods.contains("klineCandlestickStreams"));
        assertTrue(methods.contains("aggregateTradeStreams"));
        assertTrue(methods.contains("markPriceStream"));
        assertTrue(methods.contains("userData"));
        // SDK API 存在不等于证明消息队列、重连、原始事件兼容性满足实盘要求。
    }
}
