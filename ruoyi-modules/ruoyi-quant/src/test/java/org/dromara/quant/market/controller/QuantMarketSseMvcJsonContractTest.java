package org.dromara.quant.market.controller;

import org.dromara.common.json.config.JacksonConfig;
import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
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

@WebMvcTest(controllers = QuantMarketSseMvcJsonContractTest.SseContractController.class)
@Import(JacksonConfig.class)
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

    @RestController
    static class SseContractController {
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
