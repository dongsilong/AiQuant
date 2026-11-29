package org.dromara.quant.strategy.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StrategyPluginVersionAuditServiceTest {
    @Test
    void identifiesExactSnapshotReference() {
        assertEquals(StrategyPluginVersionAuditService.SnapshotReference.EXACT_REFERENCE,
            StrategyPluginVersionAuditService.snapshotReference(
                "{\"_quantPluginCode\":\"kline_slope_rate\",\"_quantPluginVersion\":\"2.0\"}",
                "kline_slope_rate", "kline_slope_rate", "2.0"));
    }

    @Test
    void ignoresDifferentExplicitPluginVersion() {
        assertEquals(StrategyPluginVersionAuditService.SnapshotReference.NO_REFERENCE,
            StrategyPluginVersionAuditService.snapshotReference(
                "{\"_quantPluginCode\":\"kline_slope_rate\",\"_quantPluginVersion\":\"1.0\"}",
                "kline_slope_rate", "kline_slope_rate", "2.0"));
    }

    @Test
    void treatsLegacySnapshotAsUnknownForItsStrategyPlugin() {
        assertEquals(StrategyPluginVersionAuditService.SnapshotReference.LEGACY_UNKNOWN,
            StrategyPluginVersionAuditService.snapshotReference(
                "{\"entryAngleDegrees\":60}", "kline_slope_rate", "kline_slope_rate", "2.0"));
    }

    @Test
    void treatsIncompleteSnapshotIdentityAsUnknown() {
        assertEquals(StrategyPluginVersionAuditService.SnapshotReference.UNKNOWN_VERSION,
            StrategyPluginVersionAuditService.snapshotReference(
                "{\"_quantPluginCode\":\"kline_slope_rate\"}",
                "kline_slope_rate", "kline_slope_rate", "2.0"));
        assertEquals(StrategyPluginVersionAuditService.SnapshotReference.UNKNOWN_VERSION,
            StrategyPluginVersionAuditService.snapshotReference(
                "{\"_quantPluginVersion\":\"2.0\"}",
                "kline_slope_rate", "kline_slope_rate", "2.0"));
    }

    @Test
    void treatsMalformedSnapshotAsUnknown() {
        assertEquals(StrategyPluginVersionAuditService.SnapshotReference.LEGACY_UNKNOWN,
            StrategyPluginVersionAuditService.snapshotReference(
                "{not-json", "dual_hedge_slope", "kline_slope_rate", "2.0"));
    }

    @Test
    void treatsOrphanedLegacySnapshotAsUnknownForRetirement() {
        assertEquals(StrategyPluginVersionAuditService.SnapshotReference.LEGACY_UNKNOWN,
            StrategyPluginVersionAuditService.snapshotReference(
                "{\"someParam\":true}", null, "kline_slope_rate", "2.0"));
        assertEquals(StrategyPluginVersionAuditService.SnapshotReference.LEGACY_UNKNOWN,
            StrategyPluginVersionAuditService.snapshotReference(
                null, null, "kline_slope_rate", "2.0"));
    }

    @Test
    void ignoresLegacySnapshotWhenOwningStrategyUsesAnotherPlugin() {
        assertEquals(StrategyPluginVersionAuditService.SnapshotReference.NO_REFERENCE,
            StrategyPluginVersionAuditService.snapshotReference(
                "{\"someParam\":true}", "dual_hedge_slope", "kline_slope_rate", "2.0"));
    }

    @Test
    void detectsExplicitSnapshotReferenceEvenWhenStrategyDefinitionDiffers() {
        assertEquals(StrategyPluginVersionAuditService.SnapshotReference.EXACT_REFERENCE,
            StrategyPluginVersionAuditService.snapshotReference(
                "{\"_quantPluginCode\":\"kline_slope_rate\",\"_quantPluginVersion\":\"2.0\"}",
                "dual_hedge_slope", "kline_slope_rate", "2.0"));
    }
}
