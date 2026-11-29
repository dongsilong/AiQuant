package org.dromara.quant.util;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LeveragedPriceReturnTest {
    @Test
    void calculatesLongAndShortLeveragedReturn() {
        assertEquals(new BigDecimal("0.100000000000"),
            LeveragedPriceReturn.leveragedReturn("LONG", new BigDecimal("101"), new BigDecimal("100"), 10));
        assertEquals(new BigDecimal("0.100000000000"),
            LeveragedPriceReturn.leveragedReturn("SHORT", new BigDecimal("99"), new BigDecimal("100"), 10));
    }
}
