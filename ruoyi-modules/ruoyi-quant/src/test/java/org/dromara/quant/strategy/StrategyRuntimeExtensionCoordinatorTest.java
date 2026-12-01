package org.dromara.quant.strategy;

import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StrategyRuntimeExtensionCoordinatorTest {

    @Test
    void reportsFailureWhenAnyExtensionCannotStopAndStillVisitsRemainingExtensions() {
        AtomicInteger laterExtensionCalls = new AtomicInteger();
        StrategyRuntimeExtensionCoordinator coordinator = coordinator(
            new TestExtension("broken", true, new AtomicInteger()),
            new TestExtension("later", false, laterExtensionCalls));

        assertFalse(coordinator.stopInstance(1L));
        assertTrue(laterExtensionCalls.get() == 1);
    }

    @Test
    void reportsSuccessWhenAllExtensionsStop() {
        StrategyRuntimeExtensionCoordinator coordinator = coordinator(
            new TestExtension("first", false, new AtomicInteger()),
            new TestExtension("second", false, new AtomicInteger()));

        assertTrue(coordinator.stopInstance(1L));
    }

    private static StrategyRuntimeExtensionCoordinator coordinator(StrategyRuntimeExtension... extensions) {
        return new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extensions)));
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
