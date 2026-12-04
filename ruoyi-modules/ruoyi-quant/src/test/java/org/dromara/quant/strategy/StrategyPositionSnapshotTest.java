package org.dromara.quant.strategy;

import org.dromara.quant.strategy.klineslope.KlineSlopeRateStrategy;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StrategyPositionSnapshotTest {
    private final StrategyPlugin plugin = new KlineSlopeRateStrategy();

    @Test
    void roundTripsPluginIdentityWithoutLeakingMetadataToStrategyParams() {
        Map<String, Object> params = Map.of("entryAngleDegrees", 60);
        Map<String, Object> snapshot = StrategyPositionSnapshot.withPluginVersion(plugin, params);

        Map<String, Object> restored = StrategyPositionSnapshot.resolve(plugin, snapshot);

        assertEquals(params, restored);
        assertEquals(plugin.descriptor().version(), snapshot.get("_quantPluginVersion"));
        assertEquals(plugin.descriptor().code(), snapshot.get("_quantPluginCode"));
    }

    @Test
    void rejectsSnapshotFromDifferentPluginVersion() {
        Map<String, Object> snapshot = new LinkedHashMap<>(
            StrategyPositionSnapshot.withPluginVersion(plugin, Map.of()));
        snapshot.put("_quantPluginVersion", "older-version");

        assertThrows(IllegalStateException.class, () -> StrategyPositionSnapshot.resolve(plugin, snapshot));
    }

    @Test
    void keepsLegacySnapshotsCompatible() {
        Map<String, Object> legacy = Map.of("entryAngleDegrees", 60);

        assertEquals(legacy, StrategyPositionSnapshot.resolve(plugin, legacy));
    }
}
