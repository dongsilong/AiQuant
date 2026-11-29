package org.dromara.quant.strategy;

import org.dromara.quant.runtime.DualHedgeRuntimeService;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DualHedgeSlopeStrategyTest {
    @Test
    void declaresIndependentPluginVersionAndParameterSchema() {
        DualHedgeSlopeStrategy plugin = new DualHedgeSlopeStrategy(mock(DualHedgeRuntimeService.class));

        StrategyDescriptor descriptor = plugin.descriptor();

        assertEquals("dual_hedge_slope", descriptor.code());
        assertEquals("1.0", descriptor.version());
        assertEquals(new BigDecimal("45"), descriptor.paramsExample().get("entryAngleDegrees"));
        assertEquals(new BigDecimal("0.10"), descriptor.paramsExample().get("marginRatio"));
        assertEquals(2, plugin.parameterDescriptors().size());
        assertEquals("entryAngleDegrees", plugin.parameterDescriptors().get(0).key());
        assertEquals("marginRatio", plugin.parameterDescriptors().get(1).key());
    }

    @Test
    void validatesOnlyItsOwnEntryAndMarginParameters() {
        DualHedgeSlopeStrategy plugin = new DualHedgeSlopeStrategy(mock(DualHedgeRuntimeService.class));

        assertDoesNotThrow(() -> plugin.validateConfig(Map.of(
            "entryAngleDegrees", new BigDecimal("45"),
            "marginRatio", new BigDecimal("0.10"))));
        assertThrows(IllegalArgumentException.class, () -> plugin.validateConfig(Map.of(
            "entryAngleDegrees", BigDecimal.ZERO,
            "marginRatio", new BigDecimal("0.10"))));
        assertThrows(IllegalArgumentException.class, () -> plugin.validateConfig(Map.of(
            "entryAngleDegrees", new BigDecimal("45"),
            "marginRatio", BigDecimal.ONE)));
    }

    @Test
    void delegatesLifecycleToItsOwnRuntimeService() {
        DualHedgeRuntimeService runtime = mock(DualHedgeRuntimeService.class);
        DualHedgeSlopeStrategy plugin = new DualHedgeSlopeStrategy(runtime);
        QuantStrategyInstance instance = new QuantStrategyInstance();
        QuantStrategy strategy = new QuantStrategy();
        when(runtime.ensureRuntime(instance, strategy)).thenReturn(true);

        assertTrue(plugin.ensureRuntime(instance, strategy));

        plugin.stopInstance(11L);
        plugin.invalidateCredential(12L);
        plugin.disableCredential(13L);
        plugin.setStrategySymbolRuntimeEnabled(14L, false);
        plugin.retainOnly(java.util.Set.of(11L));
        plugin.refreshCredentialVersions();
        plugin.renewActiveRuntimeLeases();
        plugin.stopAll();

        verify(runtime).ensureRuntime(instance, strategy);
        verify(runtime).stopInstance(11L);
        verify(runtime).invalidateCredential(12L);
        verify(runtime).disableCredential(13L);
        verify(runtime).setStrategySymbolRuntimeEnabled(14L, false);
        verify(runtime).retainOnly(java.util.Set.of(11L));
        verify(runtime).refreshCredentialVersions();
        verify(runtime).renewActiveRuntimeLeases();
        verify(runtime).stopAll();
    }
}
