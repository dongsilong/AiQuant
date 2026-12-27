package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.util.QuantJsonMapper;
import java.util.Map;

/** Freeze the explicit TESTNET experiment at new-round creation; no historical default upgrade. */
final class DualHedgeWholeLegHardStopPolicy {
    private static final String MODE = "nativeWholeLegHardStopVersion";
    private DualHedgeWholeLegHardStopPolicy() { }

    static void freeze(Map<String,Object> executionSnapshot, String runMode, boolean enabled) {
        executionSnapshot.remove(MODE);
        if (enabled && "TESTNET".equalsIgnoreCase(runMode)) executionSnapshot.put(MODE, 1);
    }

    static boolean frozen(String strategyParamsSnapshot, String runMode) {
        if (!"TESTNET".equalsIgnoreCase(runMode)) return false;
        Object snapshot = QuantJsonMapper.readMapOrThrow(strategyParamsSnapshot).get("_executionSnapshot");
        return snapshot instanceof Map<?,?> map && Integer.valueOf(1).equals(map.get(MODE));
    }
}
