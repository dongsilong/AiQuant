package org.dromara.quant.strategy;

import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.klineslope.KlineSlopeRateStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.*;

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
    void failedOtherExtensionStopIsReportedAndDoesNotStopOwnerOrSkipRemainingExtensions() {
        AtomicInteger ownerCalls = new AtomicInteger();
        AtomicInteger laterCalls = new AtomicInteger();
        TestExtension owner = new TestExtension("owner", false, ownerCalls);
        StrategyRuntimeExtensionCoordinator coordinator = coordinator(
            owner,
            new TestExtension("broken", true, new AtomicInteger()),
            new TestExtension("later", false, laterCalls));

        assertFalse(coordinator.stopOtherExtensions(1L, owner));
        assertEquals(0, ownerCalls.get());
        assertEquals(1, laterCalls.get());
    }

    @Test
    void reportsSuccessWhenAllExtensionsStop() {
        StrategyRuntimeExtensionCoordinator coordinator = coordinator(
            new TestExtension("first", false, new AtomicInteger()),
            new TestExtension("second", false, new AtomicInteger()));

        assertTrue(coordinator.stopInstance(1L));
    }

    @Test
    void delegatesExtensionStartAndStopsOnlyOtherExtension() {
        StrategyRuntimeExtension owner = mock(StrategyRuntimeExtension.class);
        StrategyRuntimeExtension other = mock(StrategyRuntimeExtension.class);
        when(owner.descriptor()).thenReturn(new StrategyDescriptor("owner", "1.0", "owner", Map.of()));
        when(other.descriptor()).thenReturn(new StrategyDescriptor("other", "1.0", "other", Map.of()));
        when(owner.ensureRuntime(any(), any(), anyMap())).thenReturn(true);
        StrategyRuntimeExtensionCoordinator coordinator = coordinator(owner, other);

        assertTrue(coordinator.ensureRuntime(owner, new QuantStrategyInstance(), new QuantStrategy(), Map.of()));
        assertTrue(coordinator.stopOtherExtensions(1L, owner));

        verify(owner).ensureRuntime(any(), any(), anyMap());
        verify(owner, never()).stopInstance(any());
        verify(other).stopInstance(1L);
    }

    @Test
    void unresolvedExtensionStateBlocksRemovalAndOrdinaryPluginsHaveNoExtensionState() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("pending", "1.0", "pending", Map.of()));
        when(extension.hasUnresolvedRuntimeState(10L)).thenReturn(true);
        StrategyRuntimeExtensionCoordinator coordinator = coordinator(extension);
        StrategyPlugin ordinary = new KlineSlopeRateStrategy();

        assertTrue(coordinator.hasUnresolvedRuntimeState(extension, 10L));
        assertFalse(coordinator.hasUnresolvedRuntimeState(ordinary, 10L));
        assertThrows(IllegalArgumentException.class,
            () -> coordinator.ensureRuntime(ordinary, new QuantStrategyInstance(), new QuantStrategy(), Map.of()));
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
