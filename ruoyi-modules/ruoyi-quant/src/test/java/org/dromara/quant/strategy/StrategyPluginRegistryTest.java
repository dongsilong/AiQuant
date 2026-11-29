package org.dromara.quant.strategy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

class StrategyPluginRegistryTest {
    @Test
    void resolvesExactHistoricalVersionAndLatestVersion() {
        StrategyPlugin oldVersion = new TestPlugin("sample", "1.0");
        StrategyPlugin currentVersion = new TestPlugin("sample", "2.0");
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(oldVersion, currentVersion));

        assertSame(oldVersion, registry.require("sample", "1.0"));
        assertSame(currentVersion, registry.require("sample", "2.0"));
        assertSame(currentVersion, registry.require("sample"));
        assertEquals("2.0", registry.descriptors().getFirst().version());
    }

    @Test
    void checksExactPluginVersionRegistrationWithoutFallback() {
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(
            new TestPlugin("sample", "2.0")));
        assertTrue(registry.isRegistered("sample", "2.0"));
        assertFalse(registry.isRegistered("sample", "1.0"));
        assertFalse(registry.isRegistered("unknown", "2.0"));
        assertFalse(registry.isRegistered("sample", null));
    }

    @Test
    void comparesNumericVersionSegmentsAndRejectsEquivalentVersions() {
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(
            new TestPlugin("sample", "1.9"),
            new TestPlugin("sample", "1.10")));
        assertEquals("1.10", registry.require("sample").descriptor().version());

        assertThrows(IllegalStateException.class, () -> new StrategyPluginRegistry(List.of(
            new TestPlugin("sample", "1.0"),
            new TestPlugin("sample", "1.0.0"))));
    }

    @Test
    void rejectsDuplicateCodeAndVersion() {
        assertThrows(IllegalStateException.class, () -> new StrategyPluginRegistry(List.of(
            new TestPlugin("sample", "1.0"),
            new TestPlugin("sample", "1.0"))));
    }

    @Test
    void doesNotFallBackWhenRequestedHistoricalVersionIsMissing() {
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(new TestPlugin("sample", "2.0")));

        assertThrows(IllegalArgumentException.class, () -> registry.require("sample", "1.0"));
    }


    @Test
    void exposesOnlyPluginsThatOwnAnIndependentRuntimeExtension() {
        RuntimeTestPlugin runtimePlugin = new RuntimeTestPlugin();
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(
            new TestPlugin("sample", "1.0"), runtimePlugin));

        assertEquals(List.of(runtimePlugin), registry.runtimeExtensions());
    }

    private static final class RuntimeTestPlugin extends TestPlugin implements StrategyRuntimeExtension {
        private RuntimeTestPlugin() {
            super("runtime", "1.0");
        }

        @Override
        public boolean ensureRuntime(org.dromara.quant.strategy.domain.QuantStrategyInstance instance,
                                     org.dromara.quant.strategy.domain.QuantStrategy strategy,
                                     Map<String, Object> params) {
            return true;
        }
    }

    private static class TestPlugin implements StrategyPlugin {
        private final StrategyDescriptor descriptor;

        private TestPlugin(String code, String version) {
            this.descriptor = new StrategyDescriptor(code, version, code + "-" + version, Map.of());
        }

        @Override
        public StrategyDescriptor descriptor() {
            return descriptor;
        }

        @Override
        public void validateConfig(Map<String, Object> params) {
        }

        @Override
        public Optional<EntrySignal> evaluateEntry(StrategyContext context) {
            return Optional.empty();
        }

        @Override
        public List<ExitSignal> evaluateExit(StrategyContext context) {
            return List.of();
        }
    }
}
