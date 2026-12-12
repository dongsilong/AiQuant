package org.dromara.quant.strategy;

import org.dromara.quant.strategy.klineslope.KlineSlopeRateStrategy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

@org.junit.jupiter.api.Tag("dev")
class StrategyParameterValidatorTest {
    private final KlineSlopeRateStrategy plugin = new KlineSlopeRateStrategy();

    @Test
    void acceptsPluginDefaultsAndCompatibleJsonScalarTypes() {
        assertDoesNotThrow(() -> StrategyParameterValidator.validate(plugin, Map.of()));
        assertDoesNotThrow(() -> StrategyParameterValidator.validate(plugin, Map.of(
            "entryAngleDegrees", "60",
            "firstProfitTakingRate", new BigDecimal("0.10"),
            "entryMaDirectionFilterEnabled", "false"
        )));
    }

    @Test
    void rejectsSchemaBoundariesBeforePluginValidation() {
        assertThrows(IllegalArgumentException.class, () -> StrategyParameterValidator.validate(plugin,
            Map.of("entryAngleDegrees", 0)));
        assertThrows(IllegalArgumentException.class, () -> StrategyParameterValidator.validate(plugin,
            Map.of("entryAngleDegrees", 90)));
        assertThrows(IllegalArgumentException.class, () -> StrategyParameterValidator.validate(plugin,
            Map.of("stepRatio", 1)));
        assertThrows(IllegalArgumentException.class, () -> StrategyParameterValidator.validate(plugin,
            Map.of("entryMaDirectionFilterEnabled", "yes")));
    }

    @Test
    void validatesHighPrecisionDecimalStringsWithoutFloatingPointConversion() {
        StrategyPlugin customPlugin = new SchemaOnlyPlugin(List.of(
            new StrategyParameterDescriptor("ratio", "比例", "number", null,
                true, new BigDecimal("0.10000000000000000000"),
                new BigDecimal("0.20000000000000000000"), true, true, List.of(), null)
        ));

        assertDoesNotThrow(() -> StrategyParameterValidator.validate(customPlugin,
            Map.of("ratio", "0.10000000000000000001")));
        assertThrows(IllegalArgumentException.class, () -> StrategyParameterValidator.validate(customPlugin,
            Map.of("ratio", "0.10000000000000000000")));
    }

    @Test
    void validatesGenericSchemaTypesRangesAndRequiredValues() {
        List<StrategyParameterDescriptor> descriptors = List.of(
            new StrategyParameterDescriptor("count", "数量", "number", BigDecimal.ONE,
                true, BigDecimal.ZERO, BigDecimal.TEN, true, false, List.of(), null),
            new StrategyParameterDescriptor("mode", "模式", "select", "A",
                false, null, null, false, false, List.of("A", "B"), null)
        );
        StrategyPlugin customPlugin = new SchemaOnlyPlugin(descriptors);

        assertThrows(IllegalArgumentException.class, () -> StrategyParameterValidator.validate(customPlugin, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> StrategyParameterValidator.validate(customPlugin,
            Map.of("count", 0, "mode", "A")));
        assertThrows(IllegalArgumentException.class, () -> StrategyParameterValidator.validate(customPlugin,
            Map.of("count", 1, "mode", "C")));
        assertDoesNotThrow(() -> StrategyParameterValidator.validate(customPlugin,
            Map.of("count", 10, "mode", "B")));
    }

    private static final class SchemaOnlyPlugin implements StrategyPlugin {
        private final List<StrategyParameterDescriptor> descriptors;

        private SchemaOnlyPlugin(List<StrategyParameterDescriptor> descriptors) {
            this.descriptors = descriptors;
        }

        @Override
        public StrategyDescriptor descriptor() {
            return new StrategyDescriptor("test", "1", "test");
        }

        @Override
        public List<StrategyParameterDescriptor> parameterDescriptors() {
            return descriptors;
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
    }
}
