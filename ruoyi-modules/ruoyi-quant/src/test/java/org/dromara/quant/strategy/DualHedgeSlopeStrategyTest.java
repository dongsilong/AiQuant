package org.dromara.quant.strategy;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
    void validatesAngleAndPerLegMarginRatio() {
        DualHedgeSlopeStrategy strategy = new DualHedgeSlopeStrategy(null);
        strategy.validateConfig(Map.of("entryAngleDegrees", 45, "marginRatio", 0.10));

        assertThrows(IllegalArgumentException.class,
            () -> strategy.validateConfig(Map.of("entryAngleDegrees", 90, "marginRatio", 0.10)));
        assertThrows(IllegalArgumentException.class,
            () -> strategy.validateConfig(Map.of("entryAngleDegrees", 45, "marginRatio", 1.0)));
    }
}
