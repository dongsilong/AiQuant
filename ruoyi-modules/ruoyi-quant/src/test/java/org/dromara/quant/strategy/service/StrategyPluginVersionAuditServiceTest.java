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
    @Test
    void reportsStrategyDefinitionThatReferencesAnUndeployedPluginVersion() {
        var strategyMapper = org.mockito.Mockito.mock(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class);
        var instanceMapper = org.mockito.Mockito.mock(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class);
        var positionStateService = org.mockito.Mockito.mock(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
        var registry = new org.dromara.quant.strategy.StrategyPluginRegistry(java.util.List.of());
        var strategy = new org.dromara.quant.strategy.domain.QuantStrategy();
        strategy.setId(21L);
        strategy.setPluginCode("kline_slope_rate");
        strategy.setPluginVersion("1.0");
        org.mockito.Mockito.when(strategyMapper.selectList(org.mockito.ArgumentMatchers.any()))
            .thenReturn(java.util.List.of(strategy));
        org.mockito.Mockito.when(positionStateService.findUnclosedAllLegs()).thenReturn(java.util.List.of());
        org.mockito.Mockito.when(positionStateService.findClosedProtectionCleanupPendingAllLegs()).thenReturn(java.util.List.of());

        var service = new StrategyPluginVersionAuditService(
            strategyMapper, instanceMapper, positionStateService, registry);

        assertEquals(java.util.List.of(
            "策略定义引用的插件版本未部署: strategyId=21, pluginCode=kline_slope_rate, pluginVersion=1.0"),
            service.auditMissingPluginVersions());
    }

    @Test
    void reportsMissingPluginVersionForClosedPositionAwaitingProtectionCleanupWithOwningStrategy() {
        initializeInstanceMapperMetadata();
        var strategyMapper = org.mockito.Mockito.mock(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class);
        var instanceMapper = org.mockito.Mockito.mock(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class);
        var positionStateService = org.mockito.Mockito.mock(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
        var registry = new org.dromara.quant.strategy.StrategyPluginRegistry(java.util.List.of());
        var strategy = new org.dromara.quant.strategy.domain.QuantStrategy();
        strategy.setId(21L);
        strategy.setPluginCode("kline_slope_rate");
        strategy.setPluginVersion("2.0");
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(31L);
        instance.setStrategyId(21L);
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setInstanceId(31L);
        state.setPositionId(41L);
        state.setPositionCycleKey("cycle-1");
        state.setStrategyParamsSnapshot(
            "{\"_quantPluginCode\":\"kline_slope_rate\",\"_quantPluginVersion\":\"1.0\"}");
        org.mockito.Mockito.when(strategyMapper.selectList(org.mockito.ArgumentMatchers.any()))
            .thenReturn(java.util.List.of(strategy));
        org.mockito.Mockito.when(instanceMapper.selectBatchIds(org.mockito.ArgumentMatchers.anyCollection()))
            .thenReturn(java.util.List.of(instance));
        org.mockito.Mockito.when(positionStateService.findUnclosedAllLegs()).thenReturn(java.util.List.of());
        org.mockito.Mockito.when(positionStateService.findClosedProtectionCleanupPendingAllLegs())
            .thenReturn(java.util.List.of(state));

        var service = new StrategyPluginVersionAuditService(
            strategyMapper, instanceMapper, positionStateService, registry);

        var diagnostics = service.auditMissingPluginVersions();

        org.junit.jupiter.api.Assertions.assertTrue(diagnostics.stream().anyMatch(message ->
            message.contains("未完成持仓快照引用的插件版本未部署")
                && message.contains("strategyId=21")
                && message.contains("instanceId=31")
                && message.contains("positionId=41")
                && message.contains("pluginCode=kline_slope_rate")
                && message.contains("pluginVersion=1.0")));
    }


    @Test
    void doesNotBlockRetirementForLegacyPositionOwnedByAnotherPlugin() {
        initializeInstanceMapperMetadata();
        var strategyMapper = org.mockito.Mockito.mock(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class);
        var instanceMapper = org.mockito.Mockito.mock(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class);
        var positionStateService = org.mockito.Mockito.mock(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
        var registry = new org.dromara.quant.strategy.StrategyPluginRegistry(java.util.List.of());
        var strategy = new org.dromara.quant.strategy.domain.QuantStrategy();
        strategy.setId(21L);
        strategy.setPluginCode("dual_hedge_slope");
        strategy.setPluginVersion("1.0");
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(31L);
        instance.setStrategyId(21L);
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setInstanceId(31L);
        state.setPositionCycleKey("cycle-legacy");
        state.setStrategyParamsSnapshot("{\"legacyParam\":true}");
        org.mockito.Mockito.when(strategyMapper.selectList(org.mockito.ArgumentMatchers.any()))
            .thenReturn(java.util.List.of(strategy));
        org.mockito.Mockito.when(instanceMapper.selectBatchIds(org.mockito.ArgumentMatchers.anyCollection()))
            .thenReturn(java.util.List.of(instance));
        org.mockito.Mockito.when(positionStateService.findUnclosedAllLegs()).thenReturn(java.util.List.of(state));
        org.mockito.Mockito.when(positionStateService.findClosedProtectionCleanupPendingAllLegs())
            .thenReturn(java.util.List.of());

        var service = new StrategyPluginVersionAuditService(
            strategyMapper, instanceMapper, positionStateService, registry);

        assertEquals(java.util.List.of(), service.findRetirementBlockers("kline_slope_rate", "2.0"));
    }


    private static void initializeInstanceMapperMetadata() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(
                new org.apache.ibatis.session.Configuration(), "test"),
            org.dromara.quant.strategy.domain.QuantStrategyInstance.class);
    }

    @Test
    void retirementGateRejectsPluginVersionStillBoundByStrategyDefinition() {
        var strategyMapper = org.mockito.Mockito.mock(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class);
        var instanceMapper = org.mockito.Mockito.mock(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class);
        var positionStateService = org.mockito.Mockito.mock(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
        var registry = new org.dromara.quant.strategy.StrategyPluginRegistry(java.util.List.of());
        var strategy = new org.dromara.quant.strategy.domain.QuantStrategy();
        strategy.setId(21L);
        strategy.setPluginCode("kline_slope_rate");
        strategy.setPluginVersion("2.0");
        org.mockito.Mockito.when(strategyMapper.selectList(org.mockito.ArgumentMatchers.any()))
            .thenReturn(java.util.List.of(strategy));
        org.mockito.Mockito.when(positionStateService.findUnclosedAllLegs()).thenReturn(java.util.List.of());
        org.mockito.Mockito.when(positionStateService.findClosedProtectionCleanupPendingAllLegs())
            .thenReturn(java.util.List.of());

        var service = new StrategyPluginVersionAuditService(
            strategyMapper, instanceMapper, positionStateService, registry);

        org.junit.jupiter.api.Assertions.assertThrows(
            org.dromara.common.core.exception.ServiceException.class,
            () -> service.assertCanRetire("kline_slope_rate", "2.0"));
    }
}
