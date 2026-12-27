package org.dromara.quant.runtime;

import org.dromara.quant.runtime.internal.StrategyRuntimeCalculations;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class StrategyRuntimeCalculationsTest {

    @Test
    void calculatesLongAndShortReturnRatesAtTheExistingPrecision() {
        assertEquals(new BigDecimal("0.100000000000"),
            StrategyRuntimeCalculations.calculateReturnRate("LONG", new BigDecimal("110"), new BigDecimal("100")));
        assertEquals(new BigDecimal("0.100000000000"),
            StrategyRuntimeCalculations.calculateReturnRate("SHORT", new BigDecimal("90"), new BigDecimal("100")));
    }

    @Test
    void returnsZeroWhenEntryPriceIsMissingOrNotPositive() {
        assertEquals(BigDecimal.ZERO,
            StrategyRuntimeCalculations.calculateReturnRate("LONG", BigDecimal.TEN, null));
        assertEquals(BigDecimal.ZERO,
            StrategyRuntimeCalculations.calculateReturnRate("LONG", BigDecimal.TEN, BigDecimal.ZERO));
        assertEquals(BigDecimal.ZERO,
            StrategyRuntimeCalculations.calculateReturnRate("LONG", null, BigDecimal.TEN));
    }

    @Test
    void calculatesLongAndShortProfitAmounts() {
        assertEquals(new BigDecimal("20"),
            StrategyRuntimeCalculations.calculateProfitAmount("LONG",
                new BigDecimal("110"), new BigDecimal("100"), new BigDecimal("2")));
        assertEquals(new BigDecimal("20"),
            StrategyRuntimeCalculations.calculateProfitAmount("SHORT",
                new BigDecimal("90"), new BigDecimal("100"), new BigDecimal("2")));
    }

    @Test
    void returnsNullProfitAmountWhenAnyRequiredFactIsMissing() {
        assertNull(StrategyRuntimeCalculations.calculateProfitAmount("LONG",
            null, BigDecimal.ONE, BigDecimal.ONE));
        assertNull(StrategyRuntimeCalculations.calculateProfitAmount("LONG",
            BigDecimal.ONE, null, BigDecimal.ONE));
        assertNull(StrategyRuntimeCalculations.calculateProfitAmount("LONG",
            BigDecimal.ONE, BigDecimal.ONE, null));
    }
}
