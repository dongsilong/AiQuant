package org.dromara.quant.strategy;

import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import org.dromara.quant.strategy.spi.StrategyRuntimeExtension;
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

        coordinator.recoverBeforeAdmission(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(strategy), params);

        verify(extension).recoverBeforeAdmission(StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(strategy), params);
        verifyNoMoreInteractions(extension);
    }

    @Test
    void closedProtectionCleanupRecoveryIsBroadcastAndIsolatesExtensionFailures() {
        StrategyRuntimeExtension failing = mock(StrategyRuntimeExtension.class);
        StrategyRuntimeExtension healthy = mock(StrategyRuntimeExtension.class);
        when(failing.descriptor()).thenReturn(new StrategyDescriptor("failing_cleanup", "1", "test"));
        when(healthy.descriptor()).thenReturn(new StrategyDescriptor("healthy_cleanup", "1", "test"));
        doThrow(new IllegalStateException("cleanup unavailable"))
            .when(failing).recoverClosedProtectionCleanup();
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(failing, healthy)));
        org.junit.jupiter.api.Assertions.assertFalse(coordinator.recoverClosedProtectionCleanup());
        verify(failing).recoverClosedProtectionCleanup();
        verify(healthy).recoverClosedProtectionCleanup();
    }

    @Test
    void unresolvedFactLookupIsScopedToTheOwningPlugin() {
        StrategyRuntimeExtension target = mock(StrategyRuntimeExtension.class);
        StrategyRuntimeExtension unrelated = mock(StrategyRuntimeExtension.class);
        when(target.descriptor()).thenReturn(new StrategyDescriptor("target_plugin", "1", "test"));
        when(unrelated.descriptor()).thenReturn(new StrategyDescriptor("unrelated_plugin", "1", "test"));
        when(target.unresolvedInstanceIds()).thenReturn(java.util.Set.of(10L));
        when(unrelated.unresolvedInstanceIds()).thenThrow(new IllegalStateException("unrelated recovery query failed"));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(target, unrelated)));

        org.junit.jupiter.api.Assertions.assertEquals(java.util.Set.of(10L),
            coordinator.unresolvedInstanceIds("target_plugin"));
        verify(target).unresolvedInstanceIds();
        verify(unrelated, never()).unresolvedInstanceIds();
    }

    @Test
    void strategyLevelRecoveryFactLookupDelegatesOnlyToOwningExtension() {
        StrategyRuntimeExtension target = mock(StrategyRuntimeExtension.class);
        when(target.descriptor()).thenReturn(new StrategyDescriptor("target_plugin", "1", "test"));
        when(target.hasUnresolvedFactsForStrategy(20L)).thenReturn(true);
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(target)));

        org.junit.jupiter.api.Assertions.assertTrue(
            coordinator.hasUnresolvedFactsForStrategy("target_plugin", 20L));

        verify(target).hasUnresolvedFactsForStrategy(20L);
        verify(target, never()).unresolvedInstanceIds();
    }

    @Test
    void unresolvedExtensionFactsFailClosedWhenStrategyScopedLookupIsNotImplemented() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class,
            withSettings().defaultAnswer(org.mockito.Answers.CALLS_REAL_METHODS));
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("legacy_extension", "1", "test"));
        when(extension.unresolvedInstanceIds()).thenReturn(java.util.Set.of(10L));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> coordinator.hasUnresolvedFactsForStrategy("legacy_extension", 20L));
    }

    @Test
    void nonExtensionPluginHasNoExtensionRecoveryFacts() {
        StrategyPlugin plugin = mock(StrategyPlugin.class);
        when(plugin.descriptor()).thenReturn(new StrategyDescriptor("ordinary_plugin", "1", "test"));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(plugin)));

        org.junit.jupiter.api.Assertions.assertEquals(java.util.Set.of(),
            coordinator.unresolvedInstanceIds("ordinary_plugin"));
    }

    @Test
    void missingPluginCannotSilentlyPassStrategyDeletionRecoveryCheck() {
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of()));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> coordinator.unresolvedInstanceIds("removed_plugin"));
    }

    @Test
    void startupFailureOfOneExtensionDoesNotBlockAnotherStrategy() {
        StrategyRuntimeExtension failing = mock(StrategyRuntimeExtension.class);
        StrategyRuntimeExtension healthy = mock(StrategyRuntimeExtension.class);
        when(failing.descriptor()).thenReturn(new StrategyDescriptor("failing_startup", "1", "test"));
        when(healthy.descriptor()).thenReturn(new StrategyDescriptor("healthy_startup", "1", "test"));
        when(failing.supportsPositionManagement()).thenReturn(true);
        when(healthy.supportsPositionManagement()).thenReturn(true);
        doThrow(new IllegalStateException("startup failed"))
            .when(failing).ensureRuntime(any(), any(), anyMap(), any(), any());
        when(healthy.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);

        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(failing, healthy)));
        QuantStrategy strategy = new QuantStrategy();
        StrategyRuntimeExtension.RuntimeAdmission managementOnly =
            new StrategyRuntimeExtension.RuntimeAdmission(false, true);
        QuantStrategyInstance failedInstance = new QuantStrategyInstance();
        failedInstance.setId(10L);
        QuantStrategyInstance healthyInstance = new QuantStrategyInstance();
        healthyInstance.setId(20L);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> coordinator.ensureRuntime(failing, StrategyRuntimeTestSnapshots.instance(failedInstance), StrategyRuntimeTestSnapshots.definition(strategy), Map.of(), managementOnly));
        org.junit.jupiter.api.Assertions.assertFalse(coordinator.hasRuntimeContext(failing, 10L));
        org.junit.jupiter.api.Assertions.assertTrue(
            coordinator.ensureRuntime(healthy, StrategyRuntimeTestSnapshots.instance(healthyInstance), StrategyRuntimeTestSnapshots.definition(strategy), Map.of(), managementOnly));
        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasRuntimeContext(healthy, 20L));
        verify(failing).stopInstance(10L);
    }

    @Test
    void failedStartupRetainsContextWhenCleanupLeavesPersistentPositionFacts() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any()))
            .thenThrow(new IllegalStateException("startup failed after creating persistent facts"));
        when(extension.unresolvedInstanceIds()).thenReturn(java.util.Set.of(10L));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
                new StrategyRuntimeExtension.RuntimeAdmission(false, true)));

        verify(extension).stopInstance(10L);
        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasRuntimeContext(extension, 10L));
    }

    @Test
    void failedStartupRetainsContextWhenCleanupCannotConfirmPersistentFacts() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any()))
            .thenThrow(new IllegalStateException("startup failed"));
        when(extension.unresolvedInstanceIds()).thenThrow(new IllegalStateException("fact query failed"));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
                new StrategyRuntimeExtension.RuntimeAdmission(false, true)));

        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasRuntimeContext(extension, 10L));
    }

    @Test
    void managedPositionReconciliationIsScopedToActiveInstancesAndIsolatesFailures() {
        StrategyRuntimeExtension failing = mock(StrategyRuntimeExtension.class);
        StrategyRuntimeExtension healthy = mock(StrategyRuntimeExtension.class);
        when(failing.descriptor()).thenReturn(new StrategyDescriptor("failing_extension", "1", "test"));
        when(healthy.descriptor()).thenReturn(new StrategyDescriptor("healthy_extension", "1", "test"));
        when(failing.supportsPositionManagement()).thenReturn(true);
        when(healthy.supportsPositionManagement()).thenReturn(true);
        when(failing.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(healthy.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        doThrow(new IllegalStateException("test failure")).when(failing).reconcileManagedPositions(10L);
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(failing, healthy)));
        QuantStrategyInstance failedInstance = new QuantStrategyInstance();
        failedInstance.setId(10L);
        QuantStrategyInstance secondFailedExtensionInstance = new QuantStrategyInstance();
        secondFailedExtensionInstance.setId(11L);
        QuantStrategyInstance healthyInstance = new QuantStrategyInstance();
        healthyInstance.setId(20L);
        QuantStrategy strategy = new QuantStrategy();
        StrategyRuntimeExtension.RuntimeAdmission managementOnly =
            new StrategyRuntimeExtension.RuntimeAdmission(false, true);

        coordinator.ensureRuntime(failing, StrategyRuntimeTestSnapshots.instance(failedInstance), StrategyRuntimeTestSnapshots.definition(strategy), Map.of(), managementOnly);
        coordinator.ensureRuntime(failing, StrategyRuntimeTestSnapshots.instance(secondFailedExtensionInstance), StrategyRuntimeTestSnapshots.definition(strategy), Map.of(), managementOnly);
        coordinator.ensureRuntime(healthy, StrategyRuntimeTestSnapshots.instance(healthyInstance), StrategyRuntimeTestSnapshots.definition(strategy), Map.of(), managementOnly);
        coordinator.reconcileManagedPositions();

        verify(failing).reconcileManagedPositions(10L);
        verify(failing).reconcileManagedPositions(11L);
        verify(healthy).reconcileManagedPositions(20L);
    }

    @Test
    void stoppingInstanceRetainsContextWhilePersistentPositionFactsRemain() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(extension.unresolvedInstanceIds()).thenReturn(java.util.Set.of(10L));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);

        coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true));
        coordinator.stopInstance(10L);

        verify(extension).stopInstance(10L);
        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasRuntimeContext(extension, 10L));
        coordinator.reconcileManagedPositions();
        verify(extension).reconcileManagedPositions(10L);
    }

    @Test
    void stoppingInstanceReleasesContextAfterPersistentPositionFactsAreResolved() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(extension.unresolvedInstanceIds()).thenReturn(java.util.Set.of());
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);

        coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true));
        coordinator.stopInstance(10L);

        verify(extension).stopInstance(10L);
        org.junit.jupiter.api.Assertions.assertFalse(coordinator.hasRuntimeContext(extension, 10L));
    }


    @Test
    void retainOnlyKeepsUndiscoveredContextsWhilePersistentFactsRemain() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(extension.unresolvedInstanceIds()).thenReturn(java.util.Set.of(10L));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true));

        coordinator.retainOnly(java.util.Set.of());

        verify(extension).retainOnly(java.util.Set.of());
        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasRuntimeContext(extension, 10L));
    }

    @Test
    void retainOnlyReleasesUndiscoveredContextsAfterPersistentFactsAreResolved() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(extension.unresolvedInstanceIds()).thenReturn(java.util.Set.of());
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true));

        coordinator.retainOnly(java.util.Set.of());

        org.junit.jupiter.api.Assertions.assertFalse(coordinator.hasRuntimeContext(extension, 10L));
    }

    @Test
    void retainOnlyKeepsUndiscoveredContextsWhenPersistentFactQueryFails() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(extension.unresolvedInstanceIds()).thenThrow(new IllegalStateException("fact query failed"));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true));

        coordinator.retainOnly(java.util.Set.of());

        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasRuntimeContext(extension, 10L));
    }

    @Test
    void credentialInvalidationRetainsContextsWithUnresolvedPositionFacts() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(extension.unresolvedInstanceIds()).thenReturn(java.util.Set.of(10L));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        instance.setCredentialId(100L);
        coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true));

        coordinator.invalidateCredential(100L);

        verify(extension).invalidateCredential(100L);
        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasRuntimeContext(extension, 10L));
    }

    @Test
    void credentialInvalidationReleasesContextsOnlyAfterPositionFactsAreResolved() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(extension.unresolvedInstanceIds()).thenReturn(java.util.Set.of());
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        instance.setCredentialId(100L);
        coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true));

        coordinator.invalidateCredential(100L);

        org.junit.jupiter.api.Assertions.assertFalse(coordinator.hasRuntimeContext(extension, 10L));
    }

    @Test
    void changedInstanceIdentityCannotReplaceContextWhileOldPositionFactsRemain() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(extension.unresolvedInstanceIds()).thenReturn(java.util.Set.of(10L));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        instance.setCredentialId(100L);
        instance.setStrategySymbolId(200L);
        StrategyRuntimeExtension.RuntimeAdmission managementOnly =
            new StrategyRuntimeExtension.RuntimeAdmission(false, true);
        coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(), managementOnly);
        instance.setCredentialId(101L);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(), managementOnly));

        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasRuntimeContext(extension, 10L));
        verify(extension).stopInstance(10L);
        verify(extension, times(1)).ensureRuntime(any(), any(), anyMap(), any(), any());
    }

    @Test
    void changedInstanceIdentityCanReplaceContextAfterOldPositionFactsAreResolved() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(extension.unresolvedInstanceIds()).thenReturn(java.util.Set.of());
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        instance.setCredentialId(100L);
        instance.setStrategySymbolId(200L);
        StrategyRuntimeExtension.RuntimeAdmission managementOnly =
            new StrategyRuntimeExtension.RuntimeAdmission(false, true);
        coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(), managementOnly);
        instance.setCredentialId(101L);

        org.junit.jupiter.api.Assertions.assertTrue(
            coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(), managementOnly));

        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasRuntimeContext(extension, 10L));
        verify(extension).stopInstance(10L);
        verify(extension, times(2)).ensureRuntime(any(), any(), anyMap(), any(), any());
    }

    @Test
    void firstEntryAdmissionStillRejectsAnExtensionThatDoesNotSupportDeferredLease() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("strict_startup", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        var coordinator = new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        var instance = new QuantStrategyInstance();
        instance.setId(10L);
        var admission = new StrategyRuntimeExtension.RuntimeAdmission(true, true);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance),
                StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(), admission));

        org.junit.jupiter.api.Assertions.assertFalse(coordinator.hasRuntimeContext(extension, 10L));
        verify(extension).stopInstance(10L);
    }

    @Test
    void computeLeaseLossNotificationIsDeliveredOnlyOnceAcrossRenewalAndAdmissionChecks() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        doAnswer(invocation -> {
            StrategyRuntimeInstanceContext context = invocation.getArgument(4);
            if (!context.hasEntryLease()) {
                context.registerEntryLease(new StrategyRuntimeInstanceContext.EntryLease() {
                    @Override
                    public boolean renew() {
                        return false;
                    }

                    @Override
                    public boolean isValid() {
                        return false;
                    }

                    @Override
                    public void requireCurrent() {
                        throw new IllegalStateException("compute lease lost");
                    }

                    @Override
                    public void close() {
                    }
                });
            }
            return true;
        }).when(extension).ensureRuntime(any(), any(), anyMap(), any(), any());

        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        StrategyRuntimeExtension.RuntimeAdmission managementOnly =
            new StrategyRuntimeExtension.RuntimeAdmission(false, true);
        StrategyRuntimeExtension.RuntimeAdmission entryEnabled =
            new StrategyRuntimeExtension.RuntimeAdmission(true, true);

        org.junit.jupiter.api.Assertions.assertTrue(
            coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(), managementOnly));
        org.junit.jupiter.api.Assertions.assertTrue(
            coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(), entryEnabled));
        coordinator.renewActiveRuntimeLeases();
        org.junit.jupiter.api.Assertions.assertTrue(
            coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(), entryEnabled));

        verify(extension, times(1)).onComputeLeaseLost(10L);
        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasRuntimeContext(extension, 10L));
        coordinator.reconcileManagedPositions();
        verify(extension).reconcileManagedPositions(10L);
    }

    @Test
    void stopAllRetainsContextWhilePersistentPositionFactsRemain() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(extension.unresolvedInstanceIds()).thenReturn(java.util.Set.of(10L));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true));

        coordinator.stopAll();

        verify(extension).stopAll();
        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasRuntimeContext(extension, 10L));
    }

    @Test
    void stopAllReleasesContextAfterPersistentPositionFactsAreResolved() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(extension.unresolvedInstanceIds()).thenReturn(java.util.Set.of());
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true));

        coordinator.stopAll();

        verify(extension).stopAll();
        org.junit.jupiter.api.Assertions.assertFalse(coordinator.hasRuntimeContext(extension, 10L));
    }

    @Test
    void stopAllRetainsContextWhenPersistentFactQueryFails() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(extension.unresolvedInstanceIds()).thenThrow(new IllegalStateException("fact query failed"));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true));

        coordinator.stopAll();

        verify(extension).stopAll();
        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasRuntimeContext(extension, 10L));
    }

    @Test
    void runtimeResourceIsOwnedByExtensionContextAndReleasedAfterRecoveryCompletes() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        when(extension.supportsPositionManagement()).thenReturn(true);
        when(extension.ensureRuntime(any(), any(), anyMap(), any(), any())).thenReturn(true);
        when(extension.unresolvedInstanceIds()).thenReturn(java.util.Set.of());
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        var released = new java.util.concurrent.atomic.AtomicBoolean();
        var admission = new StrategyRuntimeExtension.RuntimeAdmission(false, true);

        org.junit.jupiter.api.Assertions.assertTrue(coordinator.ensureRuntime(extension, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            admission, () -> () -> released.set(true)));
        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasRuntimeContext(extension, 10L));

        coordinator.stopAll();

        org.junit.jupiter.api.Assertions.assertTrue(released.get());
        org.junit.jupiter.api.Assertions.assertFalse(coordinator.hasRuntimeContext(extension, 10L));
    }

    @Test
    void recoveryHookRejectsInvalidInstanceBeforeCallingExtension() {
        StrategyRuntimeExtension extension = mock(StrategyRuntimeExtension.class);
        when(extension.descriptor()).thenReturn(new StrategyDescriptor("test_extension", "1", "test"));
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(extension)));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> coordinator.recoverBeforeAdmission(extension, StrategyRuntimeTestSnapshots.instance(new QuantStrategyInstance()),
                StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of()));

        verify(extension, never()).recoverBeforeAdmission(any(), any(), any());
    }
}
