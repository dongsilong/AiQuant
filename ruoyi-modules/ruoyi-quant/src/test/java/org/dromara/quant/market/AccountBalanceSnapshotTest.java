package org.dromara.quant.market;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AccountBalanceSnapshotTest {
    @Test
    void supportsTotalEquityWithoutChangingLegacySnapshotConstruction() {
        AccountBalanceSnapshot legacy = new AccountBalanceSnapshot(
            1L, new BigDecimal("100"), Set.of(), Long.MAX_VALUE);
        AccountBalanceSnapshot withEquity = new AccountBalanceSnapshot(
            1L, new BigDecimal("80"), new BigDecimal("120"), Set.of(), Long.MAX_VALUE);
        AccountBalanceSnapshot withoutEquity = new AccountBalanceSnapshot(
            1L, new BigDecimal("80"), null, Set.of(), Long.MAX_VALUE);

        assertFalse(legacy.hasTotalEquity());
        assertTrue(withEquity.hasTotalEquity());
        assertFalse(withoutEquity.hasTotalEquity());
    }
}
