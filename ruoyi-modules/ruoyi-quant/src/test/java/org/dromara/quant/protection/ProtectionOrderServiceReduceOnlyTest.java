package org.dromara.quant.protection;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ProtectionOrderServiceReduceOnlyTest {

    @Test
    void hedgeModeUsesPositionSideAndOrderSideRatherThanReduceOnlyResponseFlag() {
        assertTrue(ProtectionOrderService.matchesReduceOnly("LONG", true));
        assertTrue(ProtectionOrderService.matchesReduceOnly("LONG", false));
        assertTrue(ProtectionOrderService.matchesReduceOnly("LONG", null));
        assertTrue(ProtectionOrderService.matchesReduceOnly("SHORT", true));
        assertTrue(ProtectionOrderService.matchesReduceOnly("SHORT", false));
        assertTrue(ProtectionOrderService.matchesReduceOnly("SHORT", null));
    }

    @Test
    void oneWayModeStillRequiresReduceOnly() {
        assertTrue(ProtectionOrderService.matchesReduceOnly("BOTH", true));
        assertFalse(ProtectionOrderService.matchesReduceOnly("BOTH", false));
        assertFalse(ProtectionOrderService.matchesReduceOnly("BOTH", null));
    }

    @Test
    void unknownPositionSideIsRejected() {
        assertFalse(ProtectionOrderService.matchesReduceOnly("UNKNOWN", true));
        assertFalse(ProtectionOrderService.matchesReduceOnly(null, true));
    }
}
