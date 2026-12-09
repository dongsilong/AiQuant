package org.dromara.quant.strategy;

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
        assertTrue(!momentum.supportsSlopeTelemetry());
        assertTrue(!momentum.requiresFrozenProtectionFacts());
        assertTrue(!momentum.supportsStepProtection(Map.of()));
        assertTrue(!momentum.requiresEntryProtectionCleanup());
        assertTrue(!momentum.evaluateExitAfterOpen());
        assertTrue(!momentum.requiresEntryMarketData(Map.of()));
        assertTrue(!momentum.isFirstTakeProfitProtection(new ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET",
            java.math.BigDecimal.ONE, ProtectionSignal.QuantityBase.CURRENT, new java.math.BigDecimal("101"), "全仓止盈")));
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

}
