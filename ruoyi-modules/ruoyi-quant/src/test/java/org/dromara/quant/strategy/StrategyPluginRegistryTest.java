package org.dromara.quant.strategy;

import org.dromara.quant.strategy.klineslope.KlineSlopeRateStrategy;
import org.dromara.quant.strategy.realtimekline.RealtimeKlineMomentumStrategy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StrategyPluginRegistryTest {
    @Test
    void registersIndependentPluginsByDescriptorCode() {
        StrategyPlugin kline = new KlineSlopeRateStrategy();
        StrategyPlugin momentum = new RealtimeKlineMomentumStrategy();
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(kline, momentum));

        assertEquals(kline, registry.require(KlineSlopeRateStrategy.CODE));
        assertEquals(momentum, registry.require(RealtimeKlineMomentumStrategy.CODE));
        assertEquals(List.of(KlineSlopeRateStrategy.CODE, RealtimeKlineMomentumStrategy.CODE),
            registry.descriptors().stream().map(StrategyDescriptor::code).toList());
    }

    @Test
    void findReturnsEmptyForUnknownPluginCode() {
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(new KlineSlopeRateStrategy()));

        assertTrue(registry.find("missing_strategy").isEmpty());
        assertEquals(KlineSlopeRateStrategy.CODE, registry.find(KlineSlopeRateStrategy.CODE)
            .orElseThrow().descriptor().code());
    }

    @Test
    void rejectsUnknownPluginCodeWithoutFallback() {
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(new KlineSlopeRateStrategy()));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
            () -> registry.require("missing_strategy"));
        assertTrue(error.getMessage().contains("missing_strategy"));
    }

    @Test
    void rejectsDuplicatePluginCodesAtRegistration() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
            () -> new StrategyPluginRegistry(List.of(new KlineSlopeRateStrategy(), new KlineSlopeRateStrategy())));
    }

    @Test
    void remainsIndependentWhenAnotherStrategyIsRemoved() {
        StrategyPlugin momentum = new RealtimeKlineMomentumStrategy();
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(momentum));

        assertEquals(momentum, registry.require(RealtimeKlineMomentumStrategy.CODE));
        assertEquals(List.of(RealtimeKlineMomentumStrategy.CODE),
            registry.descriptors().stream().map(StrategyDescriptor::code).toList());
        assertThrows(IllegalArgumentException.class,
            () -> registry.require(KlineSlopeRateStrategy.CODE));
        assertTrue(!(momentum instanceof StrategySlopeTelemetryCapability));
        assertTrue(!StrategyPositionLifecyclePolicy.resolve(momentum).requiresFrozenProtectionFacts());
        assertTrue(!StrategyProtectionPolicy.resolve(momentum).supportsStepProtection(Map.of()));
        assertTrue(!StrategyPositionLifecyclePolicy.resolve(momentum).requiresEntryProtectionCleanup());
        assertTrue(!StrategyPositionLifecyclePolicy.resolve(momentum).evaluateExitAfterOpen());
        assertTrue(!StrategyMarketDataCapability.resolve(momentum).requiresEntryMarketData(Map.of()));
        assertTrue(!StrategyProtectionPolicy.resolve(momentum).isFirstTakeProfitProtection(
            new ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", java.math.BigDecimal.ONE,
                ProtectionSignal.QuantityBase.CURRENT, new java.math.BigDecimal("101"), "全仓止盈")));
    }

    @Test
    void exposesOnlyPluginsThatDeclareAnIndependentRuntime() {
        StrategyRuntimeExtension extension = new StrategyRuntimeExtension() {
            @Override
            public StrategyDescriptor descriptor() {
                return new StrategyDescriptor("independent_runtime_test", "1", "独立运行时测试");
            }

            @Override
            public void validateConfig(Map<String, Object> params) {
            }

            @Override
            public java.util.Optional<EntrySignal> evaluateEntry(StrategyContext context) {
                return java.util.Optional.empty();
            }

            @Override
            public List<ExitSignal> evaluateExit(StrategyContext context) {
                return List.of();
            }

            @Override
            public boolean ensureRuntime(org.dromara.quant.strategy.domain.QuantStrategyInstance instance,
                                         org.dromara.quant.strategy.domain.QuantStrategy strategy,
                                         Map<String, Object> params) {
                return true;
            }
        };
        StrategyPlugin ordinary = new RealtimeKlineMomentumStrategy();
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(extension, ordinary));

        assertEquals(List.of(extension), registry.runtimeExtensions());
        assertEquals(2, registry.descriptors().size());
    }

    @Test
    void ordinaryPluginsDoNotDeclareIndependentRuntimeByDefault() {
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(new RealtimeKlineMomentumStrategy()));

        assertTrue(registry.runtimeExtensions().isEmpty());
    }

    @Test
    void runtimeExtensionCoordinatorDelegatesIndependentLifecycle() {
        java.util.concurrent.atomic.AtomicInteger stopped = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger renewed = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<java.util.Set<Long>> retained = new java.util.concurrent.atomic.AtomicReference<>();
        StrategyRuntimeExtension extension = new StrategyRuntimeExtension() {
            @Override
            public StrategyDescriptor descriptor() {
                return new StrategyDescriptor("independent_runtime_lifecycle_test", "1", "独立运行时生命周期测试");
            }

            @Override
            public boolean supportsPositionManagement() {
                return true;
            }

            @Override
            public void validateConfig(Map<String, Object> params) {
            }

            @Override
            public java.util.Optional<EntrySignal> evaluateEntry(StrategyContext context) {
                return java.util.Optional.empty();
            }

            @Override
            public List<ExitSignal> evaluateExit(StrategyContext context) {
                return List.of();
            }

            @Override
            public boolean ensureRuntime(org.dromara.quant.strategy.domain.QuantStrategyInstance instance,
                                         org.dromara.quant.strategy.domain.QuantStrategy strategy,
                                         Map<String, Object> params) {
                return params.containsKey("enabled");
            }

            @Override
            public boolean ensureRuntime(org.dromara.quant.strategy.domain.QuantStrategyInstance instance,
                                         org.dromara.quant.strategy.domain.QuantStrategy strategy,
                                         Map<String, Object> params,
                                         RuntimeAdmission admission) {
                assertTrue(!admission.allowNewEntries());
                assertTrue(admission.allowPositionManagement());
                return ensureRuntime(instance, strategy, params);
            }

            @Override
            public void stopInstance(Long instanceId) {
                stopped.incrementAndGet();
            }

            @Override
            public void renewActiveRuntimeLeases() {
                renewed.incrementAndGet();
            }

            @Override
            public void retainOnly(java.util.Set<Long> discoveredInstanceIds) {
                retained.set(discoveredInstanceIds);
            }

            @Override
            public java.util.Set<Long> unresolvedInstanceIds() {
                return java.util.Set.of(30L);
            }
        };
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));

        coordinator.validateRuntimeExtension(extension, Map.of("enabled", true));
        org.dromara.quant.strategy.domain.QuantStrategyInstance instance =
            new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(1L);
        assertTrue(coordinator.ensureRuntime(extension, instance,
            new org.dromara.quant.strategy.domain.QuantStrategy(), Map.of("enabled", true),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true)));
        assertTrue(coordinator.stopInstance(1L));
        coordinator.renewActiveRuntimeLeases();
        java.util.Set<Long> discovered = java.util.Set.of(10L, 20L);
        coordinator.retainOnly(discovered);

        assertEquals(1, stopped.get());
        assertEquals(1, renewed.get());
        assertEquals(discovered, retained.get());
        assertEquals(java.util.Set.of(30L), coordinator.unresolvedInstanceIds());
    }

    @Test
    void unresolvedInstanceDiscoveryFailurePropagatesAndPreventsUnsafeCleanup() {
        StrategyRuntimeExtension extension = new StrategyRuntimeExtension() {
            @Override
            public StrategyDescriptor descriptor() {
                return new StrategyDescriptor("failing_runtime_discovery_test", "1", "失败恢复发现测试");
            }

            @Override
            public void validateConfig(Map<String, Object> params) {
            }

            @Override
            public java.util.Optional<EntrySignal> evaluateEntry(StrategyContext context) {
                return java.util.Optional.empty();
            }

            @Override
            public List<ExitSignal> evaluateExit(StrategyContext context) {
                return List.of();
            }

            @Override
            public boolean ensureRuntime(org.dromara.quant.strategy.domain.QuantStrategyInstance instance,
                                         org.dromara.quant.strategy.domain.QuantStrategy strategy,
                                         Map<String, Object> params) {
                return true;
            }

            @Override
            public java.util.Set<Long> unresolvedInstanceIds() {
                throw new IllegalStateException("恢复事实暂时不可读取");
            }
        };
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));

        assertThrows(IllegalStateException.class, coordinator::unresolvedInstanceIds);
    }

}
