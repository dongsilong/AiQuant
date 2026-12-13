package org.dromara.quant.market.controller;

import org.dromara.common.json.config.JacksonConfig;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.runtime.StrategyPositionPerformanceEvent;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.time.Instant;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ContextConfiguration(classes = QuantMarketSseMvcJsonContractTest.TestApplication.class)
@WebMvcTest(controllers = QuantMarketSseMvcJsonContractTest.SseContractController.class)
@Import({JacksonConfig.class, QuantMarketSseMvcJsonContractTest.SseContractController.class})
class QuantMarketSseMvcJsonContractTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void writesMarketEventDecimalsAsStringsThroughSpringMvcSseMessageConverters() throws Exception {
        MvcResult pending = mockMvc.perform(get("/test/quant-market-stream"))
            .andExpect(request().asyncStarted())
            .andReturn();

        mockMvc.perform(asyncDispatch(pending))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
            .andExpect(content().string(containsString("\"price\":\"9007199254740993.123456789\"")));
    }

    @Test
    void writesStrategyPositionPerformanceDecimalsAsStringsThroughSpringMvcSseMessageConverters() throws Exception {
        MvcResult pending = mockMvc.perform(get("/test/quant-position-performance-stream"))
            .andExpect(request().asyncStarted())
            .andReturn();

        mockMvc.perform(asyncDispatch(pending))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
            .andExpect(content().string(containsString("\"maximumReturnRate\":\"0.12345678901234567890\"")))
            .andExpect(content().string(containsString("\"entryPrice\":\"9007199254740993.123456789\"")));
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApplication {
    }

    @RestController
    static class SseContractController {
        @GetMapping(value = "/test/quant-position-performance-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        SseEmitter positionPerformanceStream() throws Exception {
            SseEmitter emitter = new SseEmitter(0L);
            StrategyPositionPerformanceEvent event = StrategyPositionPerformanceEvent.builder()
                .credentialId(1L)
                .instanceId(2L)
                .positionId(3L)
                .symbol("BTCUSDT")
                .entryPrice(new BigDecimal("9007199254740993.123456789"))
                .initialPositionQty(new BigDecimal("0.00000000000000000001"))
                .maximumReturnRate(new BigDecimal("0.12345678901234567890"))
                .build();
            emitter.send(SseEmitter.event().name("quant.position.performance").data(event));
            emitter.complete();
            return emitter;
        }

        @GetMapping(value = "/test/quant-market-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        SseEmitter stream() throws Exception {
            SseEmitter emitter = new SseEmitter(0L);
            ExchangeGateway.MarketEvent event = new ExchangeGateway.MarketEvent(
                "MARK",
                "BTCUSDT",
                "15m",
                new BigDecimal("9007199254740993.123456789"),
                null,
                Instant.parse("2026-12-12T00:00:00Z"));
            emitter.send(SseEmitter.event().name("quant.market").data(event));
            emitter.complete();
            return emitter;
        }
    }
}
