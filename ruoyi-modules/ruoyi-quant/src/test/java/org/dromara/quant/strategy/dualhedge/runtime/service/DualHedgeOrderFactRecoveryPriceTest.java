package org.dromara.quant.strategy.dualhedge.runtime.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DualHedgeOrderFactRecoveryPriceTest {
    @Test
    void acceptsExchangePriceRoundedToLedgerPrecision() {
        assertTrue(DualHedgeOrderFactRecoveryService.matchesLedgerPrice(
            new BigDecimal("0.9692971540022"), new BigDecimal("0.96929715")));
    }

    @Test
    void rejectsPriceDifferenceAtLedgerPrecision() {
        assertFalse(DualHedgeOrderFactRecoveryService.matchesLedgerPrice(
            new BigDecimal("0.96929716"), new BigDecimal("0.96929715")));
    }
}
