package org.dromara.quant.market.controller;

import org.dromara.common.json.config.JacksonConfig;
import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ContextConfiguration(classes = QuantRealtimeMarketMvcJsonContractTest.TestApplication.class)
@WebMvcTest(controllers = QuantRealtimeMarketController.class)
@Import({JacksonConfig.class, QuantRealtimeMarketController.class,
    QuantRealtimeMarketMvcJsonContractTest.GatewayTestConfiguration.class})
class QuantRealtimeMarketMvcJsonContractTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ExchangeGateway gateway;

    @Test
    void writesRestKlineDecimalsAsStringsThroughSpringMvcMessageConverters() throws Exception {
        Instant openTime = Instant.parse("2026-12-12T00:00:00Z");
        ExchangeGateway.Kline kline = new ExchangeGateway.Kline(
            openTime,
            openTime.plusSeconds(900),
            new BigDecimal("9007199254740993.123456789"),
            new BigDecimal("9007199254740994.123456789"),
            new BigDecimal("9007199254740992.123456789"),
            new BigDecimal("9007199254740993.000000001"),
            new BigDecimal("0.00000000000000000001"),
            false);
        when(gateway.queryKlines("TESTNET", "BTCUSDT", "15m", 100))
            .thenReturn(List.of(kline));

        mockMvc.perform(get("/quant/market/klines")
                .param("symbol", "BTCUSDT")
                .param("interval", "15m")
                .param("limit", "100")
                .param("runMode", "TESTNET"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data[0].open").value("9007199254740993.123456789"))
            .andExpect(jsonPath("$.data[0].high").value("9007199254740994.123456789"))
            .andExpect(jsonPath("$.data[0].low").value("9007199254740992.123456789"))
            .andExpect(jsonPath("$.data[0].close").value("9007199254740993.000000001"))
            .andExpect(jsonPath("$.data[0].volume").value("0.00000000000000000001"));
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApplication {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class GatewayTestConfiguration {
        @Bean
        ExchangeGateway exchangeGateway() {
            return mock(ExchangeGateway.class);
        }
    }
}
