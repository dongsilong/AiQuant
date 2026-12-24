package org.dromara.quant.exchange.binance;

import com.binance.connector.client.derivatives_trading_usds_futures.rest.model.SymbolConfigurationResponseInner;
import org.dromara.quant.exchange.ExchangeAccountPort;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class BinanceSymbolSettingsContractTest {
    @Test
    void readsExactLeverageAndMarginEvenForZeroQuantityRiskRows() {
        var actual = BinanceGatewayAdapter.parseSymbolTradingSettings("BTCUSDT", List.of(new PositionRiskDto("BTCUSDT", true, "10")));
        assertEquals("BTCUSDT", actual.symbol());
        assertEquals("ISOLATED", actual.marginMode());
        assertEquals(10, actual.leverage());
    }

    @Test
    void officialSdkSymbolConfigurationDtoProvidesMarginTypeAndLeverage() {
        var row = new SymbolConfigurationResponseInner()
            .symbol("BTCUSDT")
            .marginType("ISOLATED")
            .leverage(10L);

        var actual = BinanceGatewayAdapter.parseSymbolTradingSettings("BTCUSDT", List.of(row));

        assertEquals("BTCUSDT", actual.symbol());
        assertEquals("ISOLATED", actual.marginMode());
        assertEquals(10, actual.leverage());
    }

    @Test
    void hedgePositionRowsMustAgree() {
        var ok = BinanceGatewayAdapter.parseSymbolTradingSettings("BTCUSDT", List.of(new PositionRiskDto("BTCUSDT", false, "20"), new PositionRiskDto("BTCUSDT", false, "20")));
        assertEquals("CROSSED", ok.marginMode());
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.parseSymbolTradingSettings("BTCUSDT", List.of(new PositionRiskDto("BTCUSDT", false, "20"),
            new PositionRiskDto("BTCUSDT", true, "20"))));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.parseSymbolTradingSettings("BTCUSDT", List.of(new PositionRiskDto("BTCUSDT", false, "20"),
            new PositionRiskDto("BTCUSDT", false, "21"))));
    }

    @Test
    void emptyWrongSymbolOrUnreadableFactsAlwaysFailClosed() {
        var empty = assertThrows(ExchangeAccountPort.SymbolTradingSettingsException.class,
            () -> BinanceGatewayAdapter.parseSymbolTradingSettings("BTCUSDT", List.of()));
        assertTrue(empty.getMessage().contains("Binance 未返回有效交易对配置"));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.parseSymbolTradingSettings("BTCUSDT", List.of(new PositionRiskDto("ETHUSDT", true, "10"))));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.parseSymbolTradingSettings("BTCUSDT", List.of(new PositionRiskDto("BTCUSDT", null, "10"))));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.parseSymbolTradingSettings("BTCUSDT", List.of(new PositionRiskDto("BTCUSDT", true, "invalid"))));
    }

    @Test
    void supportsGeneratedSdkMarginTypeAlternativeWithoutRelaxingChecks() {
        var readback = BinanceGatewayAdapter.parseSymbolTradingSettings("BTCUSDT", List.of(new MarginTypeDto()));
        assertEquals("CROSSED", readback.marginMode());
        assertEquals(12, readback.leverage());
    }

    public static class PositionRiskDto {
        private final String symbol;
        private final Boolean isolated;
        private final String leverage;

        PositionRiskDto(String symbol, Boolean isolated, String leverage) {
            this.symbol = symbol;
            this.isolated = isolated;
            this.leverage = leverage;
        }

        public String getSymbol() {
            return symbol;
        }

        public Boolean getIsolated() {
            return isolated;
        }

        public String getLeverage() {
            return leverage;
        }
    }

    public static class MarginTypeDto {
        public String getSymbol() {
            return "BTCUSDT";
        }

        public String getMarginType() {
            return "CROSSED";
        }

        public Integer getLeverage() {
            return 12;
        }
    }
}
