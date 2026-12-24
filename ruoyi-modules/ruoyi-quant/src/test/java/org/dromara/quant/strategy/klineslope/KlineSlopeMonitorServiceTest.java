package org.dromara.quant.strategy.klineslope;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetry;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetryHub;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KlineSlopeMonitorServiceTest {
    @Test
    void maCrossReceivesMarketOnlyAngleAtBindingIntervalAndNeverApprovesEntry() throws Exception {
        MarketStreamHub market = mock(MarketStreamHub.class);
        QuantStrategySymbolMapper bindings = mock(QuantStrategySymbolMapper.class);
        QuantSymbolMapper symbols = mock(QuantSymbolMapper.class);
        StrategySlopeTelemetryHub telemetry = new StrategySlopeTelemetryHub();
        KlineSlopeMonitorService service = new KlineSlopeMonitorService(
            telemetry, market, bindings, symbols, new QuantProperties(), mock(ExchangeGateway.class));
        QuantStrategy strategy = new QuantStrategy();
        strategy.setId(1L);
        strategy.setPluginCode("ma_cross_step");
        strategy.setDefaultInterval("15m");
        QuantStrategySymbol binding = new QuantStrategySymbol();
        binding.setSymbolId(3L);
        binding.setStatus("0");
        binding.setIntervalCode("1h");
        QuantSymbol symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        symbol.setStatus("0");
        when(bindings.selectList(any())).thenReturn(List.of(binding));
        when(symbols.selectById(3L)).thenReturn(symbol);
        AtomicReference<Consumer<ExchangeGateway.MarketEvent>> events = new AtomicReference<>();
        AutoCloseable subscription = mock(AutoCloseable.class);
        when(market.subscribe(eq("TESTNET"), eq("BTCUSDT"), eq("1h"), any(), any())).thenAnswer(call -> {
            events.set(call.getArgument(3));
            return subscription;
        });
        List<StrategySlopeTelemetry> received = new ArrayList<>();
        assertTrue(service.supports("ma_cross_step"));
        assertTrue(service.supports("kline_slope_rate"));
        assertFalse(service.supports("dual_hedge_slope"));
        var credential = new RuntimeCredentialSnapshot(2L, "TESTNET", "0", 1L);
        try (var listener = telemetry.subscribe(1L, 2L, received::add)) {
            var first = service.subscribe(strategy, credential, "15m");
            var second = service.subscribe(strategy, credential, "15m");
            verify(market, times(1)).subscribe(eq("TESTNET"), eq("BTCUSDT"), eq("1h"), any(), any());
            verifyNoMoreInteractions(market);
            assertFalse(received.getLast().slopeReady());
            Instant now = Instant.now();
            Instant bar = Instant.ofEpochSecond(now.getEpochSecond() / 3600 * 3600);
            Consumer<ExchangeGateway.MarketEvent> stream = events.get();
            stream.accept(kline(bar.minusSeconds(3600), now, true));
            stream.accept(kline(bar, now, false));
            stream.accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1h",
                new BigDecimal("105"), null, now, null, now, false));
            StrategySlopeTelemetry value = received.getLast();
            assertEquals("MONITOR", value.dataSource());
            assertEquals("MARK", value.displaySource());
            assertEquals("1h", value.interval());
            assertNull(value.instanceId());
            assertTrue(value.slopeReady());
            assertEquals(new BigDecimal("105"), value.currentPrice());
            assertEquals(new BigDecimal("78.69"), value.degrees());
            assertNull(value.entryThreshold());
            assertFalse(value.entryApproved());
            assertFalse(value.maReady());
            stream.accept(new ExchangeGateway.MarketEvent("DISCONNECTED", "BTCUSDT", "1h",
                null, null, now, null, now, false));
            assertFalse(received.getLast().slopeReady());
            assertNull(received.getLast().currentPrice());
            first.close();
            verify(subscription, never()).close();
            second.close();
            verify(subscription).close();
            int size = received.size();
            stream.accept(kline(bar, now, false));
            assertEquals(size, received.size());
        } finally {
            service.close();
        }
    }

    private ExchangeGateway.MarketEvent kline(Instant bar, Instant now, boolean closed) {
        var kline = new ExchangeGateway.Kline(bar, bar.plusSeconds(3600), new BigDecimal("100"),
            new BigDecimal("105"), new BigDecimal("99"), new BigDecimal("102"), BigDecimal.ONE, closed);
        return new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1h", null, kline, now, null, now, false);
    }
}
