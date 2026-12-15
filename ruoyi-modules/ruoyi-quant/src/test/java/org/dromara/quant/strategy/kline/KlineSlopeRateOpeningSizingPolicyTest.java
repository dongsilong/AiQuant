package org.dromara.quant.strategy.kline;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.strategy.spi.StrategyOpeningSizingPolicy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class KlineSlopeRateOpeningSizingPolicyTest {
    private final KlineSlopeRateOpeningSizingPolicy policy = new KlineSlopeRateOpeningSizingPolicy();

    @Test
    void sizesFromAvailableBalanceAfterReservationsAndNormalizesMarketQuantity() {
        var result = policy.calculate(new StrategyOpeningSizingPolicy.SizingInput(
            new BigDecimal("100"), null, new BigDecimal("100"), rule(),
            10, new BigDecimal("0.1"), Map.of(), false));

        assertEquals(0, result.quantity().compareTo(new BigDecimal("1")));
        assertEquals(0, result.requiredMargin().compareTo(new BigDecimal("10")));
    }

    @Test
    void rejectsQuantityBelowExchangeMinimumNotional() {
        assertThrows(IllegalArgumentException.class, () -> policy.calculate(
            new StrategyOpeningSizingPolicy.SizingInput(new BigDecimal("1"), null,
                new BigDecimal("100"), rule(), 1, new BigDecimal("0.1"), Map.of(), false)));
    }

    private static ExchangeGateway.SymbolRule rule() {
        return new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3,
            new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("0.001"),
            new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("5"), "TRADING",
            BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("0.001"), new BigDecimal("0.001"));
    }
}
