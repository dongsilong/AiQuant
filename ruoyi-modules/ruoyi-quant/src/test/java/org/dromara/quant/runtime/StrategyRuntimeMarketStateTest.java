package org.dromara.quant.runtime;

import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
class StrategyRuntimeMarketStateTest {
    @Test
    void keepsOnlyNewestSevenClosedKlinesAndIgnoresOlderEvents() {
        StrategyRuntimeMarketState market = new StrategyRuntimeMarketState();
        Instant start = Instant.parse("2026-12-03T10:00:00Z");

        for (int i = 0; i < 8; i++) {
            market.updateKline(kline(start.plusSeconds(i * 60L), BigDecimal.valueOf(100 + i), true));
        }
        market.updateKline(kline(start.minusSeconds(60), BigDecimal.ONE, true));

        assertEquals(7, market.closedKlineCloses.size());
        assertEquals(BigDecimal.valueOf(107), market.referencePrice());
        assertEquals(start.plusSeconds(7 * 60L), market.lastClosedKlineOpenTime);
    }

    @Test
    void entryMaReadinessRequiresHistoryAndFreshLiveStream() {
        StrategyEntryMaState state = new StrategyEntryMaState();
        state.setHistoryReady(true);
        Instant eventTime = Instant.parse("2026-12-03T10:01:00Z");
        Instant receivedAt = eventTime.plusMillis(40);
        state.update(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null,
            kline(eventTime.minusSeconds(60), new BigDecimal("101"), true), eventTime, 1L, receivedAt,
            false, new BigDecimal("101"), new BigDecimal("100"), "UP", true, false));

        EntryMaSnapshot ready = state.snapshot();
        assertTrue(ready.ready());
        assertEquals(new BigDecimal("101"), ready.ma5());
        assertEquals(new BigDecimal("100"), ready.ma7());
        assertEquals(eventTime.minusSeconds(60), ready.lastClosedKlineOpenTime());

        state.markUnready();

        EntryMaSnapshot disconnected = state.snapshot();
        assertFalse(disconnected.ready());
        assertTrue(disconnected.historyReady());
        assertFalse(disconnected.streamReady());
        assertNull(disconnected.eventTime());
    }

    private static ExchangeGateway.Kline kline(Instant openTime, BigDecimal close, boolean closed) {
        return new ExchangeGateway.Kline(openTime, openTime.plusSeconds(60), close, close, close, close,
            BigDecimal.ONE, closed);
    }
}
