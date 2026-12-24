package org.dromara.quant.runtime;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.MarketRuntime;
import org.dromara.quant.runtime.position.StrategyPositionPerformanceService;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.runtime.telemetry.StrategyPositionPerformanceHub;
import org.dromara.quant.runtime.telemetry.StrategyPositionReturnRate;
import org.dromara.quant.strategy.StrategyPlugin;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.spi.StrategyPositionPerformancePolicy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StrategyPositionPerformanceServiceTest {

    @Test
    void persistsNewMaximumReturnRateBeforePublishingPerformanceSnapshot() {
        StrategyPositionStateService stateService = mock(StrategyPositionStateService.class);
        StrategyPositionPerformanceHub hub = mock(StrategyPositionPerformanceHub.class);
        StrategyPositionPerformanceService service = new StrategyPositionPerformanceService(stateService, hub);
        ActiveRuntime runtime = runtime();
        BigDecimal expectedRate = StrategyPositionReturnRate.calculate(
            "LONG", new BigDecimal("2"), new BigDecimal("100"), new BigDecimal("110"), 10);
        when(stateService.updateMaximumReturnRate(11L, 31L, "cycle-1", expectedRate)).thenReturn(1);
        StrategyPositionPerformancePolicy policy = (StrategyPositionPerformancePolicy) runtime.plugin;
        when(policy.positionPerformanceReturnRate("LONG", new BigDecimal("110"), new BigDecimal("100"), 10, Map.of()))
            .thenReturn(new BigDecimal("0.10"));

        service.updateMaximumReturnRate(runtime, new BigDecimal("110"));

        assertEquals(0, runtime.state.getMaximumReturnRate().compareTo(expectedRate));
        assertFalse(runtime.maximumReturnRatePersistencePending);
        var order = inOrder(stateService, hub);
        order.verify(stateService).updateMaximumReturnRate(11L, 31L, "cycle-1", expectedRate);
        order.verify(hub).publish(argThat(event ->
            event.credentialId().equals(21L)
                && event.instanceId().equals(11L)
                && event.positionId().equals(31L)
                && event.positionCycleKey().equals("cycle-1")
                && event.maximumReturnRate().compareTo(expectedRate) == 0
                && event.ladderMaximumReturnRate().compareTo(new BigDecimal("10.00")) == 0));
    }

    @Test
    void keepsPersistencePendingAndDoesNotPublishWhenPositionCycleWasNotUpdated() {
        StrategyPositionStateService stateService = mock(StrategyPositionStateService.class);
        StrategyPositionPerformanceHub hub = mock(StrategyPositionPerformanceHub.class);
        StrategyPositionPerformanceService service = new StrategyPositionPerformanceService(stateService, hub);
        ActiveRuntime runtime = runtime();
        runtime.state.setMaximumReturnRate(new BigDecimal("200"));
        runtime.maximumReturnRatePersistencePending = true;
        when(stateService.updateMaximumReturnRate(eq(11L), eq(31L), eq("cycle-1"), any())).thenReturn(0);

        service.updateMaximumReturnRate(runtime, new BigDecimal("110"));

        assertTrue(runtime.maximumReturnRatePersistencePending);
        verify(hub, never()).publish(any());
    }

    @Test
    void stableSingleMarkPeakAndStepUseOneDurableWriteAndUnchangedUsesNone() {
        StrategyPositionStateService stateService = mock(StrategyPositionStateService.class);
        StrategyPositionPerformanceHub hub = mock(StrategyPositionPerformanceHub.class);
        var service = new StrategyPositionPerformanceService(stateService, hub);
        ActiveRuntime runtime = stableV4Runtime();
        when(stateService.updateSingleMarkPeak(eq(runtime.state), any(), any(), eq(1))).thenReturn(1);
        var mark = new BigDecimal("102");
        assertTrue(service.updateMaximumReturnRate(runtime, mark));
        assertEquals(1, runtime.state.getHighestStep());
        assertEquals(mark, runtime.state.getHighestPriceSinceEntry());
        assertFalse(runtime.maximumReturnRatePersistencePending);
        assertFalse(runtime.extremaPersistencePending);
        assertFalse(service.updateMaximumReturnRate(runtime, mark));
        verify(stateService, times(1)).updateSingleMarkPeak(eq(runtime.state), eq(mark), any(), eq(1));
        verify(stateService, never()).updateMaximumReturnRate(any(), any(), any(), any());
        verify(hub, times(1)).publish(any());
    }

    @Test
    void failedSingleMarkPeakCasFencesProtectionAndRetainsSameCycleFacts() {
        StrategyPositionStateService stateService = mock(StrategyPositionStateService.class);
        StrategyPositionPerformanceHub hub = mock(StrategyPositionPerformanceHub.class);
        var service = new StrategyPositionPerformanceService(stateService, hub);
        ActiveRuntime runtime = stableV4Runtime();
        when(stateService.updateSingleMarkPeak(eq(runtime.state), any(), any(), eq(1))).thenReturn(0);
        assertFalse(service.updateMaximumReturnRate(runtime, new BigDecimal("102")));
        assertTrue(runtime.isStateRefreshRequired());
        assertTrue(runtime.maximumReturnRatePersistencePending);
        assertTrue(runtime.extremaPersistencePending);
        assertEquals(1, runtime.state.getHighestStep());
        verify(hub, never()).publish(any());
        verify(stateService, never()).updateMaximumReturnRate(any(), any(), any(), any());
    }

    @Test
    void pendingExitPublishesReachedMarkRungWithoutChangingExecutionOrConfirmedRung() {
        var stateService = mock(StrategyPositionStateService.class);
        var hub = mock(StrategyPositionPerformanceHub.class);
        var service = new StrategyPositionPerformanceService(stateService, hub);
        ActiveRuntime runtime = stableV4Runtime();
        runtime.state.setStatus("EXIT_PENDING");
        runtime.state.setPendingAction("FIRST_TAKE_PROFIT");
        runtime.state.setHighestStep(1);
        runtime.state.setConfirmedProtectionStep(1);
        when(stateService.updateMaximumReturnRate(eq(11L), eq(31L), eq("cycle-1"), any())).thenReturn(1);

        assertFalse(service.updateMaximumReturnRate(runtime, new BigDecimal("104")));

        assertEquals(1, runtime.state.getHighestStep());
        assertEquals(1, runtime.state.getConfirmedProtectionStep());
        var order = inOrder(stateService, hub);
        order.verify(stateService).updateMaximumReturnRate(eq(11L), eq(31L), eq("cycle-1"), any());
        order.verify(hub).publish(argThat(event ->
            event.highestStep() == 3 && event.confirmedProtectionStep() == 1
                && event.ladderMaximumReturnRate().compareTo(new BigDecimal("30")) >= 0));
        verify(stateService, never()).updateSingleMarkPeak(any(), any(), any(), anyInt());
    }

    @Test
    void pendingUnpersistedPeakCannotAdvanceDisplayedRung() {
        var hub = mock(StrategyPositionPerformanceHub.class);
        var service = new StrategyPositionPerformanceService(mock(StrategyPositionStateService.class), hub);
        ActiveRuntime runtime = stableV4Runtime();
        runtime.state.setMaximumReturnRate(new BigDecimal("38"));
        runtime.state.setHighestStep(1);
        runtime.maximumReturnRatePersistencePending = true;

        service.publish(runtime);
        verify(hub).publish(argThat(event -> event.highestStep() == 1));
    }

    @Test
    void legacyContractPeakDoesNotAdvanceDisplayedMarkRung() {
        var hub = mock(StrategyPositionPerformanceHub.class);
        var service = new StrategyPositionPerformanceService(mock(StrategyPositionStateService.class), hub);
        ActiveRuntime runtime = stableV4Runtime();
        runtime.state.setStrategyParamsSnapshot("{\"_quantProtectionPolicyVersion\":3}");
        runtime.state.setMaximumReturnRate(new BigDecimal("38"));
        runtime.state.setHighestStep(1);
        runtime.state.setHighestPriceSinceEntry(new BigDecimal("110"));

        service.publish(runtime);
        verify(hub).publish(argThat(event -> event.highestStep() == 1
            && event.ladderMaximumReturnRate().compareTo(new BigDecimal("100")) == 0));
    }

    private static ActiveRuntime stableV4Runtime() {
        ActiveRuntime runtime = runtime();
        var plugin = new org.dromara.quant.strategy.klineslope.KlineSlopeRateStrategy();
        org.springframework.test.util.ReflectionTestUtils.setField(runtime, "plugin", plugin);
        var state = runtime.state;
        state.setId(9L);
        state.setVersion(5);
        state.setStatus("OPEN");
        state.setLegKey("SINGLE");
        state.setPositionQty(runtime.position.getQuantity());
        state.setStrategyParamsSnapshot(org.dromara.quant.runtime.market.StrategyRuntimeContextService.writeParams(plugin.snapshotPositionParams(Map.of())));
        state.setHighestPriceSinceEntry(new BigDecimal("100"));
        state.setHighestStep(0);
        state.setMaximumReturnRate(BigDecimal.ZERO);
        runtime.markPositionFactsVerified();
        return runtime;
    }

    private static ActiveRuntime runtime() {
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(11L);
        QuantStrategy strategy = new QuantStrategy();
        strategy.setPluginCode("TEST_PERFORMANCE");
        QuantStrategySymbol strategySymbol = new QuantStrategySymbol();
        QuantCredential credential = new QuantCredential();
        credential.setId(21L);
        QuantSymbol symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        StrategyPlugin plugin = mock(StrategyPlugin.class, withSettings().extraInterfaces(StrategyPositionPerformancePolicy.class));
        ActiveRuntime runtime = new ActiveRuntime(instance, strategy, strategySymbol, credential, symbol, plugin, Map.of(),
            new MarketRuntime());
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(11L);
        state.setPositionId(31L);
        state.setPositionCycleKey("cycle-1");
        state.setDirection("LONG");
        state.setEntryPrice(new BigDecimal("100"));
        state.setInitialPositionQty(new BigDecimal("2"));
        state.setInitialMargin(new BigDecimal("20"));
        state.setFrozenLeverage(10);
        state.setHighestPriceSinceEntry(new BigDecimal("110"));
        state.setHighestStep(2);
        state.setConfirmedProtectionStep(1);
        runtime.state = state;
        QuantPosition position = new QuantPosition();
        position.setId(31L);
        position.setProtectionCycleKey("cycle-1");
        position.setPositionSide("LONG");
        position.setQuantity(new BigDecimal("2"));
        position.setEntryPrice(new BigDecimal("100"));
        position.setLeverage(10);
        runtime.position = position;
        return runtime;
    }
}
