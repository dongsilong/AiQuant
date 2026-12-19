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

    @BeforeEach
    void allowLadderStateUpdate() {
        when(positions.updateHedgeLadderState(any(), any(), any(), anyInt())).thenReturn(1);
    }

    @Test
    void submitsFirstTakeProfitUsingTheSameMarkSnapshotAndFrozenPositionIdentity() {
        QuantStrategyPositionState state = openLong();
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(positions.updateMaximumReturnRate(eq(7L), eq("LONG"), eq(31L), eq("cycle-long"), any()))
            .thenReturn(1);
        QuantStrategyHedgeRound round = openRound();
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("106"));

        verify(closes).beginLegClose(eq(41L), eq("LONG"), eq(31L), eq("cycle-long"),
            eq(new BigDecimal("0.5")), anyString(), anyString(), eq("FIRST_TAKE_PROFIT"));
    }

    @Test
    void firstTakeProfitUsesOnlyTheUnfilledRemainderOfItsFrozenTarget() {
        QuantStrategyPositionState state = openLong();
        state.setPositionQty(new BigDecimal("0.6"));
        state.setFirstTakeProfitExecutedQty(new BigDecimal("0.4"));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(positions.updateMaximumReturnRate(eq(7L), eq("LONG"), eq(31L), eq("cycle-long"), any()))
            .thenReturn(1);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("106"));

        verify(closes).beginLegClose(eq(41L), eq("LONG"), eq(31L), eq("cycle-long"),
            eq(new BigDecimal("0.1")), anyString(), anyString(), eq("FIRST_TAKE_PROFIT"));
    }

    @Test
    void repeatedFirstTakeProfitUsesRemainingTargetAndFreshExecutionIdentity() {
        QuantStrategyPositionState state = openLong();
        state.setMaximumReturnRate(new BigDecimal("60"));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("106"));
        state.setPositionQty(new BigDecimal("0.6"));
        state.setFirstTakeProfitExecutedQty(new BigDecimal("0.4"));
        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("106"));

        org.mockito.ArgumentCaptor<BigDecimal> quantities = org.mockito.ArgumentCaptor.forClass(BigDecimal.class);
        org.mockito.ArgumentCaptor<String> idempotencyKeys = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<String> clientOrderIds = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(closes, times(2)).beginLegClose(eq(41L), eq("LONG"), eq(31L), eq("cycle-long"),
            quantities.capture(), idempotencyKeys.capture(), clientOrderIds.capture(), eq("FIRST_TAKE_PROFIT"));
        org.junit.jupiter.api.Assertions.assertEquals(List.of(new BigDecimal("0.5"), new BigDecimal("0.1")),
            quantities.getAllValues());
        org.junit.jupiter.api.Assertions.assertNotEquals(idempotencyKeys.getAllValues().get(0),
            idempotencyKeys.getAllValues().get(1));
        org.junit.jupiter.api.Assertions.assertNotEquals(clientOrderIds.getAllValues().get(0),
            clientOrderIds.getAllValues().get(1));
    }

    @Test
    void zeroFirstTakeProfitTargetDoesNotBlockHardStop() {
        QuantStrategyPositionState state = openLong();
        state.setFirstTakeProfitTargetQty(BigDecimal.ZERO);
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("96"));

        verify(closes).beginLegClose(eq(41L), eq("LONG"), eq(31L), eq("cycle-long"),
            eq(BigDecimal.ONE), anyString(), anyString(), eq("CLOSE"));
    }

    @Test
    void zeroFirstTakeProfitTargetSkipsOnlyPartialTakeProfit() {
        QuantStrategyPositionState state = openLong();
        state.setFirstTakeProfitTargetQty(BigDecimal.ZERO);
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(positions.updateMaximumReturnRate(eq(7L), eq("LONG"), eq(31L), eq("cycle-long"), any()))
            .thenReturn(1);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("106"));

        verifyNoInteractions(closes);
    }

    @Test
    void hardStopClosesTheWholeLeg() {
        when(positions.findByInstance(7L, "LONG")).thenReturn(openLong());
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("96"));

        verify(closes).beginLegClose(eq(41L), eq("LONG"), eq(31L), eq("cycle-long"),
            eq(BigDecimal.ONE), anyString(), anyString(), eq("CLOSE"));
    }

    @Test
    void trailingExitClosesAfterTenPercentRetracementFromFifteenPercentPeak() {
        QuantStrategyPositionState state = openLong();
        state.setFirstTakeProfitTriggered(true);
        state.setMaximumReturnRate(new BigDecimal("15"));
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("101"));

        verify(closes).beginLegClose(eq(41L), eq("LONG"), eq(31L), eq("cycle-long"),
            eq(BigDecimal.ONE), anyString(), anyString(), eq("CLOSE"));
    }

    @Test
    void rejectsRoundWithDifferentCredentialIdentity() {
        when(positions.findByInstance(7L, "LONG")).thenReturn(openLong());
        QuantStrategyHedgeRound wrongCredential = openRound();
        wrongCredential.setCredentialId(10L);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(wrongCredential));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("96"));

        verifyNoInteractions(closes);
    }

    @Test
    void ignoresStaleAndReplaySnapshots() {
        QuantStrategyPositionState state = openLong();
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
        when(positions.findByInstance(7L, "SHORT")).thenReturn(state);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openRound()));

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("104"));

        verify(closes).beginLegClose(eq(41L), eq("SHORT"), eq(32L), eq("cycle-short"),
            eq(BigDecimal.ONE), anyString(), anyString(), eq("CLOSE"));
        verify(closes, never()).beginLegClose(eq(41L), eq("LONG"), anyLong(), anyString(),
            any(), anyString(), anyString(), anyString());
    }

    @Test
    void doesNotCreateAnotherExitIntentWhileThePositionAlreadyHasPendingAction() {
        QuantStrategyPositionState state = openLong();
        state.setPendingAction("CLOSE");
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);

        monitor.onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot("96"));

        verifyNoInteractions(rounds, closes);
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
