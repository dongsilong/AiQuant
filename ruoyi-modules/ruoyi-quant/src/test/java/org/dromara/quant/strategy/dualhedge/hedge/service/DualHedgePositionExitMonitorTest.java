package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.strategy.dualhedge.DualHedgeSlopeSignalEvaluator;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DualHedgePositionExitMonitorTest {

    private final StrategyPositionStateService positions = mock(StrategyPositionStateService.class);
    private final QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
    private final QuantStrategyHedgeCloseService closes = mock(QuantStrategyHedgeCloseService.class);
    private final DualHedgePositionExitMonitor monitor =
        new DualHedgePositionExitMonitor(positions, rounds, closes);

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"LONG","SHORT"})
    void committedHigherStepQueuesExactProtectionWithoutSendingOrdersOnMarketThread(String leg) {
        var state = "LONG".equals(leg) ? openLong() : openShort();
        state.setFirstTakeProfitTriggered(true);
        state.setMaximumReturnRate(new BigDecimal("11"));
        state.setHighestStep(1);
        state.setConfirmedProtectionStep(1);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, leg)).thenReturn(state);
        doAnswer(call -> {
            applyLadderUpdate(state, call.getArgument(1), call.getArgument(2), call.getArgument(3));
            return 1;
        }).when(positions).updateHedgeLadderState(any(), any(), any(), eq(2));
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(monitor, "protectionEvents", publisher);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("LONG".equals(leg) ? "101.1" : "98.9"));
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("LONG".equals(leg) ? "101.1" : "98.9"));
        verify(publisher, times(1)).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, 41L, leg));
        verifyNoInteractions(closes);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"LONG","SHORT"})
    void protectionFailureStillWakesExactFirstProfitAtThresholdWithoutMarketThreadDispatch(String leg) {
        var state="LONG".equals(leg)?openLong():openShort();
        state.setInitialPositionQty(state.getPositionQty());
        state.setFirstTakeProfitTargetQty(new BigDecimal("0.5"));
        state.setProtectionRecoveryRequired(true);state.setRecoveryRequired(true);
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}");
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L,leg)).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));
        var publisher=mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(monitor,"protectionEvents",publisher);
        monitor.onMarketSnapshot(7L,8L,9L,"BTCUSDT",snapshot("LONG".equals(leg)?"100.9":"99.1"));
        monitor.onMarketSnapshot(7L,8L,9L,"BTCUSDT",snapshot("LONG".equals(leg)?"100.9":"99.1"));
        verify(publisher,times(1)).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L,41L,leg));
        verifyNoInteractions(closes);
        state.setOtherUnsafeRecovery(true);
        monitor.onMarketSnapshot(7L,8L,9L,"BTCUSDT",snapshot("LONG".equals(leg)?"101.1":"98.9"));
        verifyNoMoreInteractions(publisher);
    }

    @Test
    void safeProtectionOnlyRecoveryStillWakesHigherCommittedStepWithoutCreatingOrders() {
        var state = openLong();
        state.setFirstTakeProfitTriggered(true);
        state.setMaximumReturnRate(new BigDecimal("11"));
        state.setHighestStep(1);
        state.setConfirmedProtectionStep(1);
        state.setRecoveryRequired(true);
        state.setProtectionRecoveryRequired(true);
        state.setOtherRecoveryRequired(false);
        state.setOtherUnsafeRecovery(false);
        state.setUnsafeRecovery(false);
        state.setProtectionUnsafeRecovery(false);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(monitor, "protectionEvents", publisher);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("101.1"));
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("101.1"));
        verify(publisher, times(1)).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, 41L, "LONG"));
        org.junit.jupiter.api.Assertions.assertEquals(1, state.getConfirmedProtectionStep());
        state.setOtherRecoveryRequired(true);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("103"));
        verifyNoMoreInteractions(publisher);
        verifyNoInteractions(closes);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"LONG","SHORT"})
    void pendingProtectionPreservesUnconfirmedStepRetracementWithoutDispatch(String leg) {
        var state = "LONG".equals(leg) ? openLong() : openShort();
        state.setFirstTakeProfitTriggered(true);
        state.setMaximumReturnRate(new BigDecimal("17.71"));
        state.setHighestStep(2);
        state.setConfirmedProtectionStep(0);
        state.setHighestPriceSinceEntry(new BigDecimal("102"));
        state.setLowestPriceSinceEntry(new BigDecimal("98"));
        state.setRecoveryRequired(true);
        state.setProtectionRecoveryRequired(true);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, leg)).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));
        var hedgeStates = mock(DualHedgePositionStateService.class);
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(monitor, "hedgePositionStateService", hedgeStates);
        org.springframework.test.util.ReflectionTestUtils.setField(monitor, "protectionEvents", publisher);
        when(hedgeStates.recordDeferredFullExit(eq(7L), eq(leg), eq(state.getPositionId()), eq(state.getPositionCycleKey()),
            any(), eq(false), eq(new BigDecimal("17.71")), any())).thenReturn(true, false);
        var tick = snapshot("LONG".equals(leg) ? "100.9" : "99.1");
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", tick);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", tick);
        verify(hedgeStates, atLeastOnce()).recordDeferredFullExit(eq(7L), eq(leg), eq(state.getPositionId()), eq(state.getPositionCycleKey()),
            any(), eq(false), eq(new BigDecimal("17.71")), any(org.dromara.quant.runtime.telemetry.CloseTriggerFacts.class));
        verify(publisher, times(1)).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, 41L, leg));
        verifyNoInteractions(closes);
        state.setConfirmedProtectionStep(2);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", tick);
        verify(hedgeStates, times(2)).recordDeferredFullExit(any(), any(), any(), any(), any(), anyBoolean(), any(), any());
        state.setOtherRecoveryRequired(true);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", tick);
        verifyNoMoreInteractions(hedgeStates);
        verifyNoInteractions(closes);
    }

    @BeforeEach
    void allowLadderStateUpdate() {
        when(positions.updateHedgeLadderState(any(), any(), any(), anyInt())).thenAnswer(call -> {
            applyLadderUpdate(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3));
            return 1;
        });
    }

    @Test
    void protectionOnlyRecoveryRecordsPeakWithoutPublishingOrdersOrChangingTheConfirmedLadder() {
        var state = openLong();
        state.setRecoveryRequired(true);
        state.setProtectionRecoveryRequired(true);
        state.setOtherRecoveryRequired(false);
        state.setOtherUnsafeRecovery(false);
        state.setUnsafeRecovery(false);
        state.setProtectionUnsafeRecovery(false);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("106"));
        verify(positions).updateHedgeLadderState(eq(state), any(), any(), anyInt());
        verifyNoInteractions(closes, rounds);
        state.setOtherRecoveryRequired(true);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("106"));
        verify(positions, times(1)).updateHedgeLadderState(eq(state), any(), any(), anyInt());
        verifyNoInteractions(closes, rounds);
    }

    @Test
    void monitorsTheSameMarkWithoutSendingASecondMarketFirstProfit() {
        QuantStrategyPositionState state = openLong();
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        QuantStrategyHedgeRound round = openRound();
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("106"));

        verifyNoInteractions(closes);
    }

    @Test
    void partialFirstProfitDoesNotEnableADuplicateLocalMarketClose() {
        QuantStrategyPositionState state = openLong();
        state.setPositionQty(new BigDecimal("0.6"));
        state.setFirstTakeProfitExecutedQty(new BigDecimal("0.4"));
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("106"));

        verifyNoInteractions(closes);
    }

    @Test
    void repeatedCrossesDoNotCreateLocalMarketReservationsAlongsideExchangeFirstProfit() {
        QuantStrategyPositionState state = openLong();
        state.setMaximumReturnRate(new BigDecimal("60"));
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("106"));
        state.setPositionQty(new BigDecimal("0.6"));
        state.setFirstTakeProfitExecutedQty(new BigDecimal("0.4"));
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("106"));

        verifyNoInteractions(closes);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"LONG","SHORT"})
    void repeatedFirstProfitThresholdRequestsOneNativeVerificationButNeverAnotherClose(String leg) {
        var state = "LONG".equals(leg) ? openLong() : openShort();
        state.setMaximumReturnRate(new BigDecimal("60"));
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, leg)).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(monitor, "protectionEvents", publisher);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("LONG".equals(leg) ? "106" : "94"));
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("LONG".equals(leg) ? "106" : "94"));
        verify(publisher, times(1)).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, 41L, leg));
        verifyNoInteractions(closes);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"LONG,false", "SHORT,false", "LONG,true", "SHORT,true"})
    void missingExactRoundDoesNotConsumeFirstProfitWake(String leg, boolean recovery) {
        var state = "LONG".equals(leg) ? openLong() : openShort();
        state.setInitialPositionQty(state.getPositionQty());
        state.setMaximumReturnRate(new BigDecimal("60"));
        state.setProtectionRecoveryRequired(recovery);
        state.setRecoveryRequired(recovery);
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}");
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, leg)).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(), List.of(openRound()));
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(monitor, "protectionEvents", publisher);
        var tick = snapshot("LONG".equals(leg) ? "106" : "94");
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", tick);
        verifyNoInteractions(publisher);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", tick);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", tick);
        verify(publisher, times(1)).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, 41L, leg));
        verifyNoInteractions(closes);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void failedExactTrailingLookupDoesNotConsumeWake(boolean queryError) {
        var state = openLong();
        state.setFirstTakeProfitTriggered(true);
        state.setMaximumReturnRate(new BigDecimal("20"));
        state.setHighestStep(3);
        state.setConfirmedProtectionStep(3);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        var wrong = openRound();
        wrong.setCredentialId(99L);
        if (queryError) {
            when(rounds.findUnfinishedByInstance(7L)).thenThrow(new IllegalStateException("temporary query failure"))
                .thenReturn(List.of(openRound()));
        } else {
            when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(wrong), List.of(openRound()));
        }
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(monitor, "protectionEvents", publisher);
        var tick = snapshot("101");
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", tick);
        verifyNoInteractions(publisher);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", tick);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", tick);
        verify(publisher, times(1)).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, 41L, "LONG"));
        verifyNoInteractions(closes);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"LONG,false", "SHORT,false", "LONG,true", "SHORT,true"})
    void committedStepRetriesMissingRoundOnNextMark(String leg, boolean recovery) {
        var state = "LONG".equals(leg) ? openLong() : openShort();
        state.setFirstTakeProfitTriggered(true);
        state.setMaximumReturnRate(new BigDecimal("9"));
        state.setHighestStep(1);
        state.setConfirmedProtectionStep(1);
        state.setProtectionRecoveryRequired(recovery);
        state.setRecoveryRequired(recovery);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, leg)).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(), List.of(openRound()));
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(monitor, "protectionEvents", publisher);
        var tick = snapshot("LONG".equals(leg) ? "101.2" : "98.8");
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", tick);
        org.junit.jupiter.api.Assertions.assertEquals(2, state.getHighestStep());
        verifyNoInteractions(publisher);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", tick);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", tick);
        verify(publisher, times(1)).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, 41L, leg));
        var nextStepTick = snapshot("LONG".equals(leg) ? "102.4" : "97.6");
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", nextStepTick);
        org.junit.jupiter.api.Assertions.assertEquals(3, state.getHighestStep());
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", nextStepTick);
        verify(publisher, times(2)).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, 41L, leg));
        state.setConfirmedProtectionStep(3);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", nextStepTick);
        verifyNoMoreInteractions(publisher);
        verifyNoInteractions(closes);
    }

    @Test
    @SuppressWarnings("unchecked")
    void freshCommittedStepIsNotDroppedWhenWakeDedupIsAtCapacity() throws Exception {
        var map = (java.util.concurrent.ConcurrentMap<Object, Long>)
            org.springframework.test.util.ReflectionTestUtils.getField(monitor, "firstProfitChecks");
        var keyType = Class.forName(DualHedgePositionExitMonitor.class.getName() + "$FirstProfitObservation");
        var constructor = keyType.getDeclaredConstructor(Long.class, String.class, Long.class, String.class, boolean.class, int.class);
        constructor.setAccessible(true);
        long now = System.nanoTime();
        for (long n = 1; n <= 256; n++) {
            map.put(constructor.newInstance(1000L+n, "LONG", 1000L+n, "other-cycle-"+n, false, 0), now);
        }
        var state = openLong();
        state.setFirstTakeProfitTriggered(true);
        state.setMaximumReturnRate(new BigDecimal("9"));
        state.setHighestStep(1);
        state.setConfirmedProtectionStep(1);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(monitor, "protectionEvents", publisher);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("101.2"));
        org.junit.jupiter.api.Assertions.assertEquals(2, state.getHighestStep());
        verify(publisher).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, 41L, "LONG"));
        verifyNoInteractions(closes);
    }

    @Test
    void zeroFirstTakeProfitTargetDoesNotBlockHardStop() {
        QuantStrategyPositionState state = openLong();
        state.setFirstTakeProfitTargetQty(BigDecimal.ZERO);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("96"));

        verify(closes).beginLegClose(eq(41L), eq("LONG"), eq(31L), eq("cycle-long"),
            eq(BigDecimal.ONE), anyString(), anyString(), eq("CLOSE"), argThat(f -> f != null
                && f.markPrice().compareTo(new BigDecimal("96")) == 0 && f.returnRate().signum() < 0
                && f.positionId().equals(31L) && "cycle-long".equals(f.cycleKey()) && "REALTIME_MARK".equals(f.source())));
    }

    @Test
    void zeroFirstTakeProfitTargetSkipsOnlyPartialTakeProfit() {
        QuantStrategyPositionState state = openLong();
        state.setFirstTakeProfitTargetQty(BigDecimal.ZERO);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("106"));

        verifyNoInteractions(closes);
    }

    @Test
    void hardStopDoesNotWaitForLadderCasAndIsNotSuppressedByConfirmedStep() {
        QuantStrategyPositionState state = openLong();
        state.setFirstTakeProfitTriggered(true);
        state.setMaximumReturnRate(new BigDecimal("20"));
        state.setConfirmedProtectionStep(3);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        doReturn(0).when(positions).updateHedgeLadderState(any(), any(), any(), anyInt());
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("96"));
        verify(closes).beginLegClose(eq(41L), eq("LONG"), eq(31L), eq("cycle-long"),
            eq(BigDecimal.ONE), anyString(), anyString(), eq("CLOSE"), any(org.dromara.quant.runtime.telemetry.CloseTriggerFacts.class));
        verify(positions, never()).updateHedgeLadderState(any(), any(), any(), anyInt());
    }

    @Test
    void safeProtectionConfirmationPendingAllowsHardStopButUnknownOwnershipDoesNot() {
        QuantStrategyPositionState state = openLong();
        state.setRecoveryRequired(true);
        state.setProtectionRecoveryRequired(true);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("96"));
        verify(closes).beginLegClose(eq(41L), eq("LONG"), eq(31L), eq("cycle-long"),
            eq(BigDecimal.ONE), anyString(), anyString(), eq("CLOSE"), any(org.dromara.quant.runtime.telemetry.CloseTriggerFacts.class));
        state.setOtherRecoveryRequired(true);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("96"));
        verifyNoMoreInteractions(closes);
    }

    @Test
    void shortHardStopIsReservedBeforeLongLadderWrites() {
        var longState = openLong();
        var shortState = openShort();
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(longState, shortState));
        when(positions.findByInstance(7L, "LONG")).thenReturn(longState);
        when(positions.findByInstance(7L, "SHORT")).thenReturn(shortState);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("104"));
        var order = inOrder(closes, positions);
        order.verify(closes).beginLegClose(eq(41L), eq("SHORT"), eq(32L), eq("cycle-short"),
            eq(BigDecimal.ONE), anyString(), anyString(), eq("CLOSE"), any(org.dromara.quant.runtime.telemetry.CloseTriggerFacts.class));
        order.verify(positions).updateHedgeLadderState(eq(longState), any(), any(), anyInt());
    }

    @Test
    void hardStopClosesTheWholeLeg() {
        var state = openLong();
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("96"));

        verify(closes).beginLegClose(eq(41L), eq("LONG"), eq(31L), eq("cycle-long"),
            eq(BigDecimal.ONE), anyString(), anyString(), eq("CLOSE"), any(org.dromara.quant.runtime.telemetry.CloseTriggerFacts.class));
    }

    @Test
    void trailingExitClosesAfterTenPercentRetracementFromFifteenPercentPeak() {
        QuantStrategyPositionState state = openLong();
        state.setFirstTakeProfitTriggered(true);
        state.setMaximumReturnRate(new BigDecimal("15"));
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("101"));

        verify(closes).beginLegClose(eq(41L), eq("LONG"), eq(31L), eq("cycle-long"),
            eq(BigDecimal.ONE), anyString(), anyString(), eq("CLOSE"), any(org.dromara.quant.runtime.telemetry.CloseTriggerFacts.class));
    }

    @Test
    void rejectsRoundWithDifferentCredentialIdentity() {
        var state = openLong();
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        QuantStrategyHedgeRound wrongCredential = openRound();
        wrongCredential.setCredentialId(10L);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(wrongCredential));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("96"));

        verifyNoInteractions(closes);
    }

    @Test
    void ignoresStaleAndReplaySnapshots() {
        QuantStrategyPositionState state = openLong();
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", new DualHedgeSlopeSignalEvaluator.MarketSnapshot(
            "BTCUSDT", "15m", Instant.parse("2026-12-13T00:00:00Z"),
            new BigDecimal("100"), new BigDecimal("106"),
            Instant.parse("2026-12-13T00:01:00Z"), Instant.parse("2026-12-13T00:01:01Z"), true, false));

        verifyNoInteractions(closes, rounds);
        verify(positions, never()).updateMaximumReturnRate(anyLong(), anyString(), anyLong(), anyString(), any());
    }


    @Test
    void hardStopClosesTheShortLegUsingItsOwnPositionIdentity() {
        QuantStrategyPositionState state = openShort();
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "SHORT")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("104"));

        verify(closes).beginLegClose(eq(41L), eq("SHORT"), eq(32L), eq("cycle-short"),
            eq(BigDecimal.ONE), anyString(), anyString(), eq("CLOSE"), any(org.dromara.quant.runtime.telemetry.CloseTriggerFacts.class));
        verify(closes, never()).beginLegClose(eq(41L), eq("LONG"), anyLong(), anyString(),
            any(), anyString(), anyString(), anyString(), any(org.dromara.quant.runtime.telemetry.CloseTriggerFacts.class));
    }

    @Test
    void doesNotCreateAnotherExitIntentWhileThePositionAlreadyHasPendingAction() {
        QuantStrategyPositionState state = openLong();
        state.setPendingAction("CLOSE");
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("96"));

        verifyNoInteractions(rounds, closes);
    }

    @Test
    void delayedMarkBeforeActualFillCannotTriggerHardStopEvenIfReceivedAfterFill() {
        var state = openLong();
        state.setOpenedAt(java.time.LocalDateTime.parse("2026-12-13T00:01:00.500"));
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("96"));
        verifyNoInteractions(closes, rounds);
        verify(positions, never()).updateHedgeLadderState(any(), any(), any(), anyInt());
    }

    @Test
    void pendingFirstProfitKeepsMonitoringAndPersistsHardStopWithoutCompetingClose() {
        var state = openLong();
        state.setStatus("EXIT_PENDING"); state.setPendingAction("FIRST_TAKE_PROFIT");
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        var hedgeStates = mock(DualHedgePositionStateService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(monitor, "hedgePositionStateService", hedgeStates);
        org.junit.jupiter.api.Assertions.assertTrue(monitor.hasOpenPositions(7L));
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("96"));
        verify(hedgeStates).recordDeferredFullExit(eq(7L), eq("LONG"), eq(31L), eq("cycle-long"), any(), eq(true), any(), any(org.dromara.quant.runtime.telemetry.CloseTriggerFacts.class));
        verifyNoInteractions(closes);
    }

    @Test
    void crossedConfirmedNativeTrailingWakesExactLegAtMostOnceAndNeverDirectlyCloses() {
        var state = openLong(); state.setFirstTakeProfitTriggered(true);
        state.setMaximumReturnRate(new BigDecimal("20")); state.setHighestStep(3); state.setConfirmedProtectionStep(3);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(monitor, "protectionEvents", publisher);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("101"));
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("101"));
        verify(publisher).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, 41L, "LONG"));
        verifyNoInteractions(closes);
    }

    @Test
    void newTinyPositionKeepsWholePositionLadderWithoutInventingFirstProfitFill() {
        var state = openLong();
        state.setFirstTakeProfitTargetQty(BigDecimal.ZERO);
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"firstProfitQuantityPolicyVersion\":1}}");
        DualHedgeFirstProfitPolicy.freezeWholePositionDecision(state);
        state.setMaximumReturnRate(new BigDecimal("20"));
        state.setHighestStep(3);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("101"));
        verify(closes).beginLegClose(eq(41L), eq("LONG"), eq(31L), eq("cycle-long"), eq(BigDecimal.ONE),
            anyString(), anyString(), eq("CLOSE"), any(org.dromara.quant.runtime.telemetry.CloseTriggerFacts.class));
        org.junit.jupiter.api.Assertions.assertFalse(state.getFirstTakeProfitTriggered());
    }

    @Test
    void newTinyPositionDoesNotStartTrailingBeforeFirstProfitThreshold() {
        var state = openLong();
        state.setFirstTakeProfitTargetQty(BigDecimal.ZERO);
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"firstProfitQuantityPolicyVersion\":1}}");
        DualHedgeFirstProfitPolicy.freezeWholePositionDecision(state);
        state.setMaximumReturnRate(new BigDecimal("4.9"));
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("100.3"));
        verifyNoInteractions(closes);
    }

    private static void applyLadderUpdate(QuantStrategyPositionState state, BigDecimal mark, BigDecimal peak, int step) {
        state.setMaximumReturnRate((state.getMaximumReturnRate() == null ? BigDecimal.ZERO : state.getMaximumReturnRate()).max(peak));
        state.setHighestStep(Math.max(step, state.getHighestStep() == null ? 0 : state.getHighestStep()));
        if ("LONG".equals(state.getDirection())) state.setHighestPriceSinceEntry(state.getHighestPriceSinceEntry() == null
            ? mark : state.getHighestPriceSinceEntry().max(mark));
        else state.setLowestPriceSinceEntry(state.getLowestPriceSinceEntry() == null
            ? mark : state.getLowestPriceSinceEntry().min(mark));
    }

    @Test
    void unchangedPeakAndExtremaUseOneBatchReadYetStillTriggerTrailingExit() {
        var state = openLong();
        state.setMaximumReturnRate(new BigDecimal("20")); state.setHighestStep(3); state.setHighestPriceSinceEntry(new BigDecimal("103"));
        state.setFirstTakeProfitTriggered(true); state.setConfirmedProtectionStep(2);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));
        monitor.onMarketSnapshot(7L,8L,9L,"BTCUSDT",snapshot("101"));
        verify(positions).findHedgeLegs(7L);
        verify(positions, never()).findByInstance(anyLong(), anyString());
        verify(positions, never()).updateHedgeLadderState(any(),any(),any(),anyInt());
        verify(positions, never()).updateMaximumReturnRate(anyLong(),anyString(),anyLong(),anyString(),any());
        verify(closes).beginLegClose(eq(41L),eq("LONG"),eq(31L),eq("cycle-long"),eq(BigDecimal.ONE),anyString(),anyString(),eq("CLOSE"), any(org.dromara.quant.runtime.telemetry.CloseTriggerFacts.class));
    }

    @Test
    void unchangedFactsCannotBypassUnknownOwnershipFlags() {
        var state = openLong(); state.setOtherRecoveryRequired(null);
        state.setMaximumReturnRate(new BigDecimal("20")); state.setHighestStep(3); state.setHighestPriceSinceEntry(new BigDecimal("103"));
        state.setFirstTakeProfitTriggered(true); state.setConfirmedProtectionStep(2);
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(state));
        monitor.onMarketSnapshot(7L,8L,9L,"BTCUSDT",snapshot("101"));
        verifyNoInteractions(closes);
        verify(positions,never()).updateHedgeLadderState(any(),any(),any(),anyInt());
    }

    @Test
    void newPeakUsesOnlyOneCombinedWriteAndRefreshesOnlyChangedLeg() {
        var longState = openLong(); var shortState = openShort();
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(longState,shortState));
        when(positions.findByInstance(7L,"LONG")).thenReturn(longState);
        monitor.onMarketSnapshot(7L,8L,9L,"BTCUSDT",snapshot("100.1"));
        verify(positions).findHedgeLegs(7L);
        verify(positions).updateHedgeLadderState(eq(longState),any(),any(),eq(0));
        verify(positions).findByInstance(7L,"LONG");
        verify(positions,never()).findByInstance(7L,"SHORT");
        verify(positions,never()).updateMaximumReturnRate(anyLong(),anyString(),anyLong(),anyString(),any());
        org.junit.jupiter.api.Assertions.assertTrue(longState.getMaximumReturnRate().signum()>0);
        verifyNoInteractions(closes);
    }

    @Test
    void changedLegRefreshCannotActOnReplacementCycle() {
        var previous = openLong(); previous.setMaximumReturnRate(new BigDecimal("20")); previous.setHighestStep(3);
        previous.setFirstTakeProfitTriggered(true);
        var replacement = openLong(); replacement.setPositionCycleKey("new-cycle");
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(previous));
        when(positions.findByInstance(7L,"LONG")).thenReturn(replacement);
        monitor.onMarketSnapshot(7L,8L,9L,"BTCUSDT",snapshot("101"));
        verify(positions).updateHedgeLadderState(eq(previous),any(),any(),anyInt());
        verifyNoInteractions(closes,rounds);
    }

    @Test
    void concurrentFirstProfitReservationRetainsRetracementInsteadOfCompetingClose() {
        var previous = openLong(); previous.setMaximumReturnRate(new BigDecimal("20")); previous.setHighestStep(3);
        previous.setFirstTakeProfitTriggered(true);
        var pending = openLong(); pending.setMaximumReturnRate(new BigDecimal("20")); pending.setStatus("EXIT_PENDING");
        pending.setPendingAction("FIRST_TAKE_PROFIT");
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(previous));
        when(positions.findByInstance(7L,"LONG")).thenReturn(pending);
        doReturn(0).when(positions).updateHedgeLadderState(eq(previous),any(),any(),anyInt());
        var hedgeState = mock(DualHedgePositionStateService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(monitor,"hedgePositionStateService",hedgeState);
        monitor.onMarketSnapshot(7L,8L,9L,"BTCUSDT",snapshot("101"));
        verify(hedgeState).recordDeferredFullExit(eq(7L),eq("LONG"),eq(31L),eq("cycle-long"),any(),eq(false),eq(new BigDecimal("20")), any(org.dromara.quant.runtime.telemetry.CloseTriggerFacts.class));
        verifyNoInteractions(closes);
    }

    @org.junit.jupiter.api.Test
    void onlyTwoUnambiguousClosedLegsCanPauseMarkReads() {
        var longLeg = openLong();
        var shortLeg = openShort();
        for (var leg : List.of(longLeg, shortLeg)) {
            leg.setStatus("CLOSED");
            leg.setPositionQty(BigDecimal.ZERO);
        }
        when(positions.findHedgeLegs(7L)).thenReturn(List.of(longLeg, shortLeg), List.of(longLeg),
            List.of(longLeg, longLeg, shortLeg), List.of(longLeg, shortLeg));
        org.junit.jupiter.api.Assertions.assertTrue(monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("100")));
        org.junit.jupiter.api.Assertions.assertFalse(monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("100")));
        org.junit.jupiter.api.Assertions.assertFalse(monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("100")));
        shortLeg.setPendingAction("CLOSE");
        org.junit.jupiter.api.Assertions.assertFalse(monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("100")));
        shortLeg.setPendingAction(null);
        shortLeg.setRecoveryRequired(true);
        org.junit.jupiter.api.Assertions.assertFalse(monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("100")));
        shortLeg.setRecoveryRequired(false);
        when(positions.findHedgeLegs(7L)).thenThrow(new IllegalStateException("unavailable"));
        when(positions.findByInstance(7L, "LONG")).thenReturn(longLeg);
        when(positions.findByInstance(7L, "SHORT")).thenReturn(shortLeg);
        org.junit.jupiter.api.Assertions.assertFalse(monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("100")));
    }

    private static QuantStrategyPositionState openLong() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(7L);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setStatus("OPEN");
        state.setPositionId(31L);
        state.setPositionCycleKey("cycle-long");
        state.setEntryPrice(new BigDecimal("100"));
        state.setPositionQty(BigDecimal.ONE);
        state.setFrozenLeverage(10);
        state.setFirstTakeProfitTargetQty(new BigDecimal("0.5"));
        state.setFirstTakeProfitTriggered(false);
        state.setMaximumReturnRate(BigDecimal.ZERO);
        state.setHighestStep(0);
        state.setRecoveryRequired(false); state.setProtectionRecoveryRequired(false);
        state.setOtherRecoveryRequired(false); state.setOtherUnsafeRecovery(false);
        state.setUnsafeRecovery(false); state.setProtectionUnsafeRecovery(false);
        state.setHighestPriceSinceEntry(new BigDecimal("100"));
        state.setLowestPriceSinceEntry(new BigDecimal("100"));
        return state;
    }


    private static QuantStrategyPositionState openShort() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(7L);
        state.setLegKey("SHORT");
        state.setDirection("SHORT");
        state.setStatus("OPEN");
        state.setPositionId(32L);
        state.setPositionCycleKey("cycle-short");
        state.setEntryPrice(new BigDecimal("100"));
        state.setPositionQty(BigDecimal.ONE);
        state.setFrozenLeverage(10);
        state.setFirstTakeProfitTargetQty(new BigDecimal("0.5"));
        state.setFirstTakeProfitTriggered(false);
        state.setMaximumReturnRate(BigDecimal.ZERO);
        state.setHighestStep(0);
        state.setRecoveryRequired(false); state.setProtectionRecoveryRequired(false);
        state.setOtherRecoveryRequired(false); state.setOtherUnsafeRecovery(false);
        state.setUnsafeRecovery(false); state.setProtectionUnsafeRecovery(false);
        state.setHighestPriceSinceEntry(new BigDecimal("100"));
        state.setLowestPriceSinceEntry(new BigDecimal("100"));
        return state;
    }

    private static QuantStrategyHedgeRound openRound() {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(41L);
        round.setInstanceId(7L);
        round.setStrategyId(8L);
        round.setCredentialId(9L);
        round.setSymbol("BTCUSDT");
        round.setStatus("OPEN");
        round.setLongLegStatus("OPEN");
        round.setLongPositionId(31L);
        round.setShortLegStatus("OPEN");
        round.setShortPositionId(32L);
        return round;
    }

    private static DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot(String mark) {
        return new DualHedgeSlopeSignalEvaluator.MarketSnapshot(
            "BTCUSDT", "15m", Instant.parse("2026-12-13T00:00:00Z"),
            new BigDecimal("100"), new BigDecimal(mark),
            Instant.parse("2026-12-13T00:01:00Z"), Instant.parse("2026-12-13T00:01:01Z"), false, false);
    }
}
