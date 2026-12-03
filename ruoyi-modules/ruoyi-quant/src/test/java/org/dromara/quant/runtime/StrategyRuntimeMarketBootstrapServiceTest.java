package org.dromara.quant.runtime;

import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyRuntimeMarketBootstrapServiceTest {
    @Test
    void loadsSortedTestnetHistoryAndBuildsRuntimeReferenceState() {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        StrategyRuntimeMarketBootstrapService service = new StrategyRuntimeMarketBootstrapService(gateway);
        Instant start = Instant.parse("2026-12-03T10:00:00Z");
        when(gateway.queryKlines("TESTNET", "BTCUSDT", "15m", 3)).thenReturn(List.of(
            kline(start.plusSeconds(1800), "102"),
            kline(start, "100"),
            kline(start.plusSeconds(900), "101")));

        StrategyRuntimeMarketState state = service.loadInitialMarket("TESTNET", "BTCUSDT", "15m", 3, 3, true);

        assertEquals(new BigDecimal("102"), state.referencePrice());
        assertEquals(new BigDecimal("101"), state.previousKlineOpenPrice());
        assertEquals(start.plusSeconds(1800), state.lastClosedKlineOpenTime);
        assertEquals(3, state.closedKlineCloses.size());
    }

    @Test
    void rejectsInsufficientOrDiscontinuousPrimaryHistory() {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        StrategyRuntimeMarketBootstrapService service = new StrategyRuntimeMarketBootstrapService(gateway);
        Instant start = Instant.parse("2026-12-03T10:00:00Z");
        when(gateway.queryKlines("LIVE", "BTCUSDT", "15m", 3)).thenReturn(List.of(kline(start, "100")));
        assertThrows(IllegalStateException.class,
            () -> service.loadInitialMarket("LIVE", "BTCUSDT", "15m", 3, 3, true));

        when(gateway.queryKlines("LIVE", "BTCUSDT", "15m", 3)).thenReturn(List.of(
            kline(start, "100"), kline(start.plusSeconds(901), "101"), kline(start.plusSeconds(1801), "102")));
        assertThrows(IllegalStateException.class,
            () -> service.loadInitialMarket("LIVE", "BTCUSDT", "15m", 3, 3, true));
    }

    private static ExchangeGateway.Kline kline(Instant openTime, String close) {
        BigDecimal price = new BigDecimal(close);
        return new ExchangeGateway.Kline(openTime, openTime.plusSeconds(900).minusMillis(1),
            price, price, price, price, BigDecimal.ONE, true);
    }
}
