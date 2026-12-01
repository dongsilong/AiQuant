package org.dromara.quant.strategy;

import org.junit.jupiter.api.Test;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.dualhedge.DualHedgeRuntimePort;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DualHedgeSlopeStrategyTest {
    @Test
    void declaresIndependentPluginIdentityAndParameterSchema() {
        DualHedgeSlopeStrategy strategy = new DualHedgeSlopeStrategy(null);

        assertEquals("dual_hedge_slope", strategy.descriptor().code());
        assertEquals("1.0", strategy.descriptor().version());
        assertEquals(2, strategy.parameterDescriptors().size());
        assertEquals(new BigDecimal("45"), strategy.parameterDescriptors().getFirst().defaultValue());
        assertEquals(new BigDecimal("0.10"), strategy.parameterDescriptors().get(1).defaultValue());
    }

    @Test
    void registersAsAnIndependentPluginAndRuntimeExtension() {
        DualHedgeSlopeStrategy strategy = new DualHedgeSlopeStrategy(null);
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(strategy));

        assertSame(strategy, registry.require(DualHedgeSlopeStrategy.CODE, DualHedgeSlopeStrategy.VERSION));
        assertEquals(List.of(strategy), registry.runtimeExtensions());
    }


    @Test
    void delegatesLifecycleToStrategyOwnedRuntimePort() {
        DualHedgeRuntimePort runtimePort = mock(DualHedgeRuntimePort.class);
        QuantStrategyInstance instance = new QuantStrategyInstance();
        QuantStrategy strategyDefinition = new QuantStrategy();
        when(runtimePort.ensureRuntime(instance, strategyDefinition, Map.of())).thenReturn(true);
        DualHedgeSlopeStrategy strategy = new DualHedgeSlopeStrategy(runtimePort);

        assertTrue(strategy.ensureRuntime(instance, strategyDefinition, Map.of()));
        strategy.hasUnresolvedRuntimeState(1L);
        strategy.stopInstance(2L);
        strategy.stopAll();

        verify(runtimePort).ensureRuntime(instance, strategyDefinition, Map.of());
        verify(runtimePort).hasUnresolvedRuntimeState(1L);
        verify(runtimePort).stopInstance(2L);
        verify(runtimePort).stopAll();
    }

    @Test
    void validatesAngleAndPerLegMarginRatio() {
        DualHedgeSlopeStrategy strategy = new DualHedgeSlopeStrategy(null);
        strategy.validateConfig(Map.of("entryAngleDegrees", 45, "marginRatio", 0.10));

        assertThrows(IllegalArgumentException.class,
            () -> strategy.validateConfig(Map.of("entryAngleDegrees", 90, "marginRatio", 0.10)));
        assertThrows(IllegalArgumentException.class,
            () -> strategy.validateConfig(Map.of("entryAngleDegrees", 45, "marginRatio", 1.0)));
    }
}
