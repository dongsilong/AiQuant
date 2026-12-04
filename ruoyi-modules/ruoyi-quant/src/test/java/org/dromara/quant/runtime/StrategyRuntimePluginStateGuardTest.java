package org.dromara.quant.runtime;

import org.dromara.common.core.exception.ServiceException;
import org.dromara.quant.strategy.EntrySignal;
import org.dromara.quant.strategy.ExitSignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyDescriptor;
import org.dromara.quant.strategy.StrategyPlugin;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.StrategyRuntimeExtension;
import org.dromara.quant.strategy.StrategyRuntimeExtensionCoordinator;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StrategyRuntimePluginStateGuardTest {

    @Test
    void blocksDeletionWhenTheBoundExtensionOwnsUnresolvedState() {
        TestRuntimeExtension extension = new TestRuntimeExtension("dual", "1.0", true);
        StrategyRuntimeService service = serviceFor(strategy("dual", "1.0"), extension);

        assertThrows(ServiceException.class, () -> service.assertNoUnresolvedPluginState(10L));
    }

    @Test
    void allowsDeletionWhenTheBoundExtensionHasNoUnresolvedState() {
        TestRuntimeExtension extension = new TestRuntimeExtension("dual", "1.0", false);
        StrategyRuntimeService service = serviceFor(strategy("dual", "1.0"), extension);

        assertDoesNotThrow(() -> service.assertNoUnresolvedPluginState(10L));
    }

    @Test
    void failsClosedWhenTheExactHistoricalPluginVersionIsNotDeployed() {
        TestRuntimeExtension newer = new TestRuntimeExtension("dual", "2.0", false);
        StrategyRuntimeService service = serviceFor(strategy("dual", "1.0"), newer);

        assertThrows(ServiceException.class, () -> service.assertNoUnresolvedPluginState(10L));
    }

    @Test
    void doesNotAskAnUnrelatedPluginToInspectAnotherStrategiesState() {
        TestPlugin normal = new TestPlugin("normal", "1.0");
        TestRuntimeExtension unrelated = new TestRuntimeExtension("dual", "1.0", true);
        StrategyRuntimeService service = serviceFor(strategy("normal", "1.0"), normal, unrelated);

        assertDoesNotThrow(() -> service.assertNoUnresolvedPluginState(10L));
    }

    private static StrategyRuntimeService serviceFor(QuantStrategy strategy, StrategyPlugin... plugins) {
        QuantStrategyMapper mapper = mock(QuantStrategyMapper.class);
        when(mapper.selectById(strategy.getId())).thenReturn(strategy);

        StrategyRuntimeService service = mock(StrategyRuntimeService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "strategyMapper", mapper);
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(plugins));
        ReflectionTestUtils.setField(service, "pluginRegistry", registry);
        ReflectionTestUtils.setField(service, "runtimeExtensionCoordinator", new StrategyRuntimeExtensionCoordinator(registry));
        return service;
    }

    private static QuantStrategy strategy(String code, String version) {
        QuantStrategy strategy = new QuantStrategy();
        strategy.setId(10L);
        strategy.setPluginCode(code);
        strategy.setPluginVersion(version);
        return strategy;
    }

    private static class TestPlugin implements StrategyPlugin {
        private final StrategyDescriptor descriptor;

        private TestPlugin(String code, String version) {
            descriptor = new StrategyDescriptor(code, version, code, Map.of());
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

    private static final class TestRuntimeExtension extends TestPlugin implements StrategyRuntimeExtension {
        private final boolean unresolved;

        private TestRuntimeExtension(String code, String version, boolean unresolved) {
            super(code, version);
            this.unresolved = unresolved;
        }

        @Override
        public boolean ensureRuntime(org.dromara.quant.strategy.domain.QuantStrategyInstance instance,
                                     QuantStrategy strategy, Map<String, Object> params) {
            return true;
        }

        @Override
        public boolean hasUnresolvedRuntimeState(Long strategyId) {
            return unresolved;
        }
    }
}
