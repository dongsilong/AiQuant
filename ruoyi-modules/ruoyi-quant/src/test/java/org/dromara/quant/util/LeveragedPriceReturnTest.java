package org.dromara.quant.util;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LeveragedPriceReturnTest {
    @Test
    void convertsMarkPriceRoiToLongAndShortTriggerPrices() {
        assertEquals(new BigDecimal("100.5025125628140704"),
            LeveragedPriceReturn.priceForMarkReturn(new BigDecimal("100"), "LONG",
                new BigDecimal("0.05"), 10));
        assertEquals(new BigDecimal("99.5024875621890547"),
            LeveragedPriceReturn.priceForMarkReturn(new BigDecimal("100"), "SHORT",
                new BigDecimal("0.05"), 10));
    }

    @Test
    void rejectsInvalidMarkPriceReturnConversion() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () ->
            LeveragedPriceReturn.priceForMarkReturn(BigDecimal.ZERO, "LONG", BigDecimal.ZERO, 10));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () ->
            LeveragedPriceReturn.priceForMarkReturn(new BigDecimal("100"), "LONG", BigDecimal.ONE, 1));
    }

    @Test
    void convertsContractPriceReturnToLongAndShortTriggerPrices() {
        assertEquals(new BigDecimal("100.500000000000"),
            LeveragedPriceReturn.priceForReturn(new BigDecimal("100"), "LONG",
                new BigDecimal("0.05"), 10));
        assertEquals(new BigDecimal("99.500000000000"),
            LeveragedPriceReturn.priceForReturn(new BigDecimal("100"), "SHORT",
                new BigDecimal("0.05"), 10));
    }

    @Test
    void calculatesLongAndShortLeveragedReturn() {
        assertEquals(new BigDecimal("0.100000000000"),
            LeveragedPriceReturn.leveragedReturn("LONG", new BigDecimal("101"), new BigDecimal("100"), 10));
        assertEquals(new BigDecimal("0.100000000000"),
            LeveragedPriceReturn.leveragedReturn("SHORT", new BigDecimal("99"), new BigDecimal("100"), 10));
    }
}
