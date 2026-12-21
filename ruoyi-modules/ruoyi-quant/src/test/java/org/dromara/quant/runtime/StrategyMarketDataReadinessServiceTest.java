package org.dromara.quant.runtime;

import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.EntryMaSnapshot;
import org.dromara.quant.runtime.internal.MarketRuntime;
import org.dromara.quant.runtime.market.StrategyMarketDataReadinessService;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.strategy.StrategyMarketDataRequirement;
import org.dromara.quant.strategy.StrategyPlugin;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.spi.StrategyMarketDataCapability;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.*;

class StrategyMarketDataReadinessServiceTest {

    @Test
    void historyMustBeReadyBeforeCheckingExchangeClock() {
        QuantProperties properties = new QuantProperties();
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        StrategyMarketDataReadinessService service = new StrategyMarketDataReadinessService(properties, gateway);
        StrategyPlugin plugin = mock(StrategyPlugin.class, withSettings().extraInterfaces(StrategyMarketDataCapability.class));
        StrategyMarketDataCapability capability = (StrategyMarketDataCapability) plugin;
        when(capability.marketDataRequirement(anyMap())).thenReturn(
            new StrategyMarketDataRequirement("1m", List.of(5, 7), 7, true));
        ActiveRuntime runtime = runtime(plugin);
        EntryMaSnapshot snapshot = new EntryMaSnapshot(false, false, false, null, null, null, null, 0, null);

        assertEquals("HISTORY_NOT_READY", service.entryMaMarketBlockReason(runtime, snapshot));
        verify(gateway, never()).exchangeTimeOffsetMillis(anyString());
    }

    @Test
    void unsupportedAdditionalMarketDataRequirementFailsClosed() {
        QuantProperties properties = new QuantProperties();
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        StrategyMarketDataReadinessService service = new StrategyMarketDataReadinessService(properties, gateway);
        StrategyPlugin plugin = mock(StrategyPlugin.class, withSettings().extraInterfaces(StrategyMarketDataCapability.class));
        StrategyMarketDataCapability capability = (StrategyMarketDataCapability) plugin;
        when(capability.marketDataRequirement(anyMap())).thenReturn(
            new StrategyMarketDataRequirement("5m", List.of(5), 7, true));
        ActiveRuntime runtime = runtime(plugin);
        EntryMaSnapshot snapshot = new EntryMaSnapshot(false, false, false, null, null, null, null, 0, null);

        assertEquals("UNSUPPORTED_MARKET_DATA_REQUIREMENT", service.entryMaMarketBlockReason(runtime, snapshot));
        verify(gateway, never()).exchangeTimeOffsetMillis(anyString());
    }

    private static ActiveRuntime runtime(StrategyPlugin plugin) {
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(11L);
        QuantStrategy strategy = new QuantStrategy();
        strategy.setId(22L);
        QuantStrategySymbol binding = new QuantStrategySymbol();
        binding.setIntervalCode("15m");
        QuantCredential credential = new QuantCredential();
        credential.setRunMode("TESTNET");
        QuantSymbol symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        return new ActiveRuntime(instance, strategy, binding, credential, symbol, plugin, Map.of(), new MarketRuntime());
    }
}
