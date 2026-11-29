package org.dromara.quant.runtime;

import org.dromara.quant.strategy.EntrySignal;
import org.dromara.quant.strategy.ExitSignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyDescriptor;
import org.dromara.quant.strategy.StrategyParameterDescriptor;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.StrategyRuntimeExtension;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

class StrategyRuntimeExtensionLifecycleTest {

    @Test
    void reportsFailureWhenAnyExtensionCannotStopAndStillVisitsRemainingExtensions() {
        AtomicInteger laterExtensionCalls = new AtomicInteger();
        StrategyRuntimeService service = serviceWithExtensions(
            new TestExtension("broken", true, new AtomicInteger()),
            new TestExtension("later", false, laterExtensionCalls));

        Boolean successful = ReflectionTestUtils.invokeMethod(service, "forEachRuntimeExtension",
            (Consumer<StrategyRuntimeExtension>) extension -> extension.stopInstance(1L));

        assertFalse(successful);
        assertTrue(laterExtensionCalls.get() == 1);
    }

    @Test
    void reportsSuccessWhenAllExtensionsStop() {
        StrategyRuntimeService service = serviceWithExtensions(
            new TestExtension("first", false, new AtomicInteger()),
            new TestExtension("second", false, new AtomicInteger()));

        Boolean successful = ReflectionTestUtils.invokeMethod(service, "forEachRuntimeExtension",
            (Consumer<StrategyRuntimeExtension>) extension -> extension.stopInstance(1L));

        assertTrue(successful);
    }

    private static StrategyRuntimeService serviceWithExtensions(StrategyRuntimeExtension... extensions) {
        StrategyRuntimeService service = mock(StrategyRuntimeService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "pluginRegistry",
            new StrategyPluginRegistry(List.of(extensions)));
        return service;
    }

    private record TestExtension(String code, boolean failOnStop, AtomicInteger stopCalls)
        implements StrategyRuntimeExtension {

        @Override
        public StrategyDescriptor descriptor() {
            return new StrategyDescriptor(code, "1.0", code, Map.of());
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

        @Override
        public List<StrategyParameterDescriptor> parameterDescriptors() {
            return List.of();
        }

        @Override
        public boolean ensureRuntime(QuantStrategyInstance instance, QuantStrategy strategy,
                                     Map<String, Object> params) {
            return true;
        }

        @Override
        public void stopInstance(Long instanceId) {
            stopCalls.incrementAndGet();
            if (failOnStop) {
                throw new IllegalStateException("simulated extension stop failure");
            }
        }
    }
}
