package org.dromara.quant.strategy;

import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("dev")
class StrategyRuntimeExtensionCoordinatorTest {

    @Test
    void recoveryHookDelegatesToOwningExtensionBeforeAdmission() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        clearInvocations(extension);
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        QuantStrategy strategy = new QuantStrategy();
        Map<String, Object> params = Map.of("threshold", 45);

        coordinator.recoverBeforeAdmission(extension, instance, strategy, params);

        verify(extension).recoverBeforeAdmission(instance, strategy, params);
        verifyNoMoreInteractions(extension);
    }

    @Test
    void managedPositionReconciliationDelegatesAndIsolatesExtensionFailures() {
        StrategyRuntimeExtension failing = mock(StrategyRuntimeExtension.class);
        StrategyRuntimeExtension healthy = mock(StrategyRuntimeExtension.class);
        when(failing.descriptor()).thenReturn(new StrategyDescriptor("failing_extension", "1", "test"));
        when(healthy.descriptor()).thenReturn(new StrategyDescriptor("healthy_extension", "1", "test"));
        doThrow(new IllegalStateException("test failure")).when(failing).reconcileManagedPositions();
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(failing, healthy)));

        coordinator.reconcileManagedPositions();

        verify(failing).reconcileManagedPositions();
        verify(healthy).reconcileManagedPositions();
    }

    @Test
    void recoveryHookRejectsInvalidInstanceBeforeCallingExtension() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> coordinator.recoverBeforeAdmission(extension, new QuantStrategyInstance(),
                new QuantStrategy(), Map.of()));

        verify(extension, never()).recoverBeforeAdmission(any(), any(), any());
    }
}
