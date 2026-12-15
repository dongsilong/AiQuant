package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.strategy.spi.StrategyOpeningSizingPolicy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DualHedgeSlopeOpeningSizingPolicyTest {
    private final DualHedgeSlopeOpeningSizingPolicy policy = new DualHedgeSlopeOpeningSizingPolicy();

    @Test
    void sizesEachLegFromAccountEquityAndRequiresCombinedMargin() {
        var result = policy.calculate(new StrategyOpeningSizingPolicy.SizingInput(
            new BigDecimal("500"), new BigDecimal("1000"), new BigDecimal("100"),
            rule(), 10, null, Map.of("marginRatio", "0.10"), true));

        assertEquals(0, result.quantity().compareTo(new BigDecimal("10")));
        assertEquals(0, result.requiredMargin().compareTo(new BigDecimal("200")));
    }

    @Test
    void rejectsAccountWithoutHedgeMode() {
        assertThrows(IllegalArgumentException.class, () -> policy.calculate(
            new StrategyOpeningSizingPolicy.SizingInput(new BigDecimal("500"),
                new BigDecimal("1000"), new BigDecimal("100"), rule(), 10,
                null, Map.of("marginRatio", "0.10"), false)));
    }

    private static ExchangeGateway.SymbolRule rule() {
        return new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3,
            new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("0.001"),
            new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("5"), "TRADING",
            BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("0.001"), new BigDecimal("0.001"));
    }
}
