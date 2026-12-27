package org.dromara.quant.strategy.dualhedge;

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
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DualHedgeSlopeMonitorServiceTest {
    @Test
    void stoppedInstanceGetsReadOnlySlopeAndRuntimeStillHasPriority() throws Exception {
        MarketStreamHub market = mock(MarketStreamHub.class);
        QuantStrategySymbolMapper bindings = mock(QuantStrategySymbolMapper.class);
        QuantSymbolMapper symbols = mock(QuantSymbolMapper.class);
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        StrategySlopeTelemetryHub telemetry = new StrategySlopeTelemetryHub();
        DualHedgeSlopeMonitorService service = new DualHedgeSlopeMonitorService(
            new DualHedgeMarketDataSubscription(market), telemetry, bindings, symbols, new QuantProperties(), gateway);
        QuantStrategy strategy = new QuantStrategy();
        strategy.setId(1L);
        strategy.setPluginCode("dual_hedge_slope");
        QuantStrategySymbol binding = new QuantStrategySymbol();
        binding.setSymbolId(3L);
        binding.setStatus("0");
        QuantSymbol symbol = new QuantSymbol();
        symbol.setSymbol("ONDOUSDT");
        symbol.setStatus("0");
        when(bindings.selectList(any())).thenReturn(List.of(binding));
        when(symbols.selectById(3L)).thenReturn(symbol);

        @SuppressWarnings("unchecked")
        Consumer<ExchangeGateway.MarketEvent>[] events = new Consumer[1];
        @SuppressWarnings("unchecked")
        Consumer<Boolean>[] health = new Consumer[1];
        AutoCloseable subscription = mock(AutoCloseable.class);
        when(market.subscribe(eq("TESTNET"), eq("ONDOUSDT"), eq("15m"), any(), any())).thenAnswer(call -> {
            events[0] = call.getArgument(3);
            health[0] = call.getArgument(4);
            return subscription;
        });
        List<StrategySlopeTelemetry> received = new ArrayList<>();
        try (AutoCloseable listener = telemetry.subscribe(1L, 2L, received::add)) {
            AutoCloseable first = service.subscribe(strategy, new RuntimeCredentialSnapshot(2L, "TESTNET", "0", 1L), "1m");
            AutoCloseable second = service.subscribe(strategy, new RuntimeCredentialSnapshot(2L, "TESTNET", "0", 1L), "15m");
            verify(market, times(1)).subscribe(eq("TESTNET"), eq("ONDOUSDT"), eq("15m"), any(), any());
            assertEquals("MONITOR", received.getLast().dataSource());
            assertFalse(received.getLast().slopeReady());
            health[0].accept(true);
            Instant now = Instant.now();
            Instant bar = Instant.ofEpochSecond(now.getEpochSecond() / 900 * 900);
            ExchangeGateway.Kline kline = new ExchangeGateway.Kline(bar, bar.plusSeconds(900), new BigDecimal("100"),
                new BigDecimal("103"), new BigDecimal("99"), new BigDecimal("102"), BigDecimal.ONE, false);
            events[0].accept(new ExchangeGateway.MarketEvent("KLINE", "ONDOUSDT", "15m", null, kline, now, null, now, false));
            events[0].accept(new ExchangeGateway.MarketEvent("MARK", "ONDOUSDT", "15m", new BigDecimal("102"), null, now, null, now, false));
            StrategySlopeTelemetry value = received.getLast();
            assertTrue(value.slopeReady());
            assertEquals("MONITOR", value.dataSource());
            assertNull(value.instanceId());
            assertFalse(value.entryApproved());
            assertEquals(new BigDecimal("102"), value.currentPrice());
            assertEquals(new BigDecimal("63.43"), value.degrees());
            assertEquals("MARK", value.displaySource());

            telemetry.registerRuntime(1L, 2L, "ONDOUSDT", "15m", 4L);
            int count = received.size();
            events[0].accept(new ExchangeGateway.MarketEvent("MARK", "ONDOUSDT", "15m", new BigDecimal("103"), null, now.plusMillis(1), null, now, false));
            assertEquals(count, received.size());
            assertEquals("RUNTIME", received.getLast().dataSource());
            telemetry.unregisterRuntime(1L, 2L, "ONDOUSDT", "15m", 4L);
            events[0].accept(new ExchangeGateway.MarketEvent("MARK", "ONDOUSDT", "15m", new BigDecimal("104"), null, now.plusMillis(2), null, now, false));
            assertEquals("MONITOR", received.getLast().dataSource());
            assertTrue(received.getLast().slopeReady());
            health[0].accept(false);
            assertFalse(received.getLast().slopeReady());
            assertNull(received.getLast().currentPrice());
            first.close();
            verify(subscription, never()).close();
            second.close();
            verify(subscription, times(1)).close();
            int afterClose = received.size();
            health[0].accept(true);
            events[0].accept(new ExchangeGateway.MarketEvent("MARK", "ONDOUSDT", "15m", new BigDecimal("105"), null, now.plusMillis(3), null, now, false));
            assertEquals(afterClose, received.size());
        } finally {
            service.close();
        }
    }
}