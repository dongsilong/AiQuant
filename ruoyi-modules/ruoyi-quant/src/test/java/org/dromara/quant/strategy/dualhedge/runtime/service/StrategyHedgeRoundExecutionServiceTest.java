package org.dromara.quant.strategy.dualhedge.runtime.service;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.ExecutionResult;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.execution.TradingPreparationService;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.runtime.service.StrategyOpenLifecycleService;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.coordination.StrategyEntryGuardService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.runtime.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyHedgeRoundExecutionServiceTest {
    private final StrategyHedgeRoundService roundService = mock(StrategyHedgeRoundService.class);
    private final StrategyPositionStateService positionStateService = mock(StrategyPositionStateService.class);
    private final TradeExecutionApplicationService executionService = mock(TradeExecutionApplicationService.class);
    private final TradingPreparationService preparationService = mock(TradingPreparationService.class);
    private final StrategyRuntimeLeaseService leaseService = mock(StrategyRuntimeLeaseService.class);
    private final StrategyEntryGuardService entryGuardService = mock(StrategyEntryGuardService.class);
    private final QuantStrategyMapper strategyMapper = mock(QuantStrategyMapper.class);
    private final StrategyOpenLifecycleService openLifecycleService = mock(StrategyOpenLifecycleService.class);
    private final StrategyHedgeRoundExecutionService service =
        new StrategyHedgeRoundExecutionService(roundService, positionStateService, executionService, preparationService, leaseService,
            entryGuardService, strategyMapper, openLifecycleService);

    @BeforeEach
    void prepareCredentialAndLease() {
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("TESTNET");
        when(executionService.requireCredential(3L)).thenReturn(credential);
        doNothing().when(leaseService).requireCurrentOwner(2L, 3L, "BTCUSDT", 1L);
        when(roundService.authorizeLegDispatch(any(QuantStrategyHedgeRound.class), anyString(), any()))
            .thenAnswer(invocation -> {
                QuantStrategyHedgeRound round = invocation.getArgument(0);
                String leg = invocation.getArgument(1);
                if ("LONG".equals(leg)) {
                    round.setLongLegStatus(StrategyHedgeRoundService.LEG_DISPATCHING);
                } else {
                    round.setShortLegStatus(StrategyHedgeRoundService.LEG_DISPATCHING);
                }
                return true;
            });
        when(entryGuardService.isEntryClaimOwnedBy(eq(2L), eq(3L), eq("BTCUSDT"), any(Instant.class))).thenReturn(true);
    }

    @Test
    void blocksOrderDispatchWhenClosedPositionStillRequiresRecovery() {
        QuantStrategyHedgeRound round = round();
        QuantStrategyPositionState closedState = new QuantStrategyPositionState();
        closedState.setStatus("CLOSED");
        closedState.setPositionQty(BigDecimal.ZERO);
        closedState.setRecoveryRequired(true);
        closedState.setUnsafeRecovery(true);
        when(positionStateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(closedState);
        QuantStrategyPositionState closedShortState = new QuantStrategyPositionState();
        closedShortState.setStatus("CLOSED");
        closedShortState.setPositionQty(BigDecimal.ZERO);
        closedShortState.setRecoveryRequired(true);
        closedShortState.setUnsafeRecovery(true);
        when(positionStateService.findByInstanceAndLeg(2L, "SHORT")).thenReturn(closedShortState);
        when(preparationService.requireReady(3L, "BTCUSDT", 10, "ISOLATED"))
            .thenReturn(new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), null, Long.MAX_VALUE));

        var result = service.dispatchOpening(round, new BigDecimal("100"), Instant.parse("2026-11-25T07:00:00Z"), 1L);

        assertEquals(StrategyHedgeRoundService.STATUS_SIGNAL_READY, result.status());
        assertEquals(StrategyHedgeRoundService.LEG_NOT_STARTED, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_NOT_STARTED, round.getShortLegStatus());
        verify(executionService, never()).openByRuntimeWithOutcomeClassification(any(), any(), any(), any(), any(), any(),
            any(), any(), anyInt(), any(), any(), any(), any(), any());
        verify(executionService).requireCredential(3L);
        verify(preparationService).requireReady(3L, "BTCUSDT", 10, "ISOLATED");
        verify(roundService).save(round);
        verify(leaseService).release(2L, 3L, "BTCUSDT");
    }

    @Test
    void closeCandleOverridePreventsPreviouslyQueuedRoundFromDispatching() {
        QuantStrategyHedgeRound round = round();
        when(preparationService.requireReady(3L, "BTCUSDT", 10, "ISOLATED"))
            .thenReturn(new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), null, Long.MAX_VALUE));
        when(entryGuardService.isEntryClaimOwnedBy(2L, 3L, "BTCUSDT",
            round.getEntryKlineOpenTime().atZone(ZoneId.of("Asia/Shanghai")).toInstant())).thenReturn(false);

        var result = service.dispatchOpening(round, new BigDecimal("100"), Instant.parse("2026-11-25T07:00:00Z"), 1L);

        assertEquals(StrategyHedgeRoundService.STATUS_ABORTED, result.status());
        assertEquals(StrategyHedgeRoundService.LEG_FAILED, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_FAILED, round.getShortLegStatus());
        verify(executionService, never()).openByRuntimeWithOutcomeClassification(any(), any(), any(), any(), any(), any(),
            any(), any(), anyInt(), any(), any(), any(), any(), any());
        verify(entryGuardService).isEntryClaimOwnedBy(2L, 3L, "BTCUSDT",
            round.getEntryKlineOpenTime().atZone(ZoneId.of("Asia/Shanghai")).toInstant());
        verify(roundService).save(round);
        verify(leaseService).release(2L, 3L, "BTCUSDT");
    }

    @Test
    void computeLeaseLostDuringCapacityReservationPreventsBothLegsFromDispatching() {
        QuantStrategyHedgeRound round = round();
        when(preparationService.requireReady(3L, "BTCUSDT", 10, "ISOLATED"))
            .thenReturn(new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), null, Long.MAX_VALUE));
        doThrow(new IllegalStateException("compute lease released"))
            .when(leaseService).requireCurrentComputeOwner(2L, 1L, 3L, "BTCUSDT", 1L);

        var result = service.dispatchOpening(round, new BigDecimal("100"),
            Instant.parse("2026-11-25T07:00:00Z"), 1L);

        assertEquals(StrategyHedgeRoundService.STATUS_ABORTED, result.status());
        assertEquals(StrategyHedgeRoundService.LEG_FAILED, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_FAILED, round.getShortLegStatus());
        verify(executionService).reserveRuntimeOpenCapacityBatch(anyList(), eq(true), eq(true));
        verify(executionService, never()).openByRuntimeWithOutcomeClassification(any(), any(), any(), any(),
            any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any());
        verify(executionService).releaseUnsubmittedOpenReservations(3L,
            java.util.List.of("round-1:LONG:OPEN", "round-1:SHORT:OPEN"));
        verify(leaseService).release(2L, 3L, "BTCUSDT");
    }

    @Test
    void dispatchesLongThenShortWithIndependentKeys() {
        QuantStrategyHedgeRound round = round();
        when(preparationService.requireReady(3L, "BTCUSDT", 10, "ISOLATED"))
            .thenReturn(new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), null, Long.MAX_VALUE));
        when(executionService.openByRuntimeWithOutcomeClassification(eq(3L), eq(1L), eq(2L), eq("BTCUSDT"), eq("BUY"), eq("LONG"),
            any(), eq(new BigDecimal("100")), eq(10), eq("ISOLATED"), eq("round-1:LONG:OPEN"), any(), eq(1L), eq(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"))))
            .thenReturn(new ExecutionResult(true, "NEW", 101L, "client-long"));
        when(executionService.openByRuntimeWithOutcomeClassification(eq(3L), eq(1L), eq(2L), eq("BTCUSDT"), eq("SELL"), eq("SHORT"),
            any(), eq(new BigDecimal("100")), eq(10), eq("ISOLATED"), eq("round-1:SHORT:OPEN"), any(), eq(1L), eq(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT"))))
            .thenReturn(new ExecutionResult(true, "NEW", 102L, "client-short"));

        var result = service.dispatchOpening(round, new BigDecimal("100"), Instant.parse("2026-11-25T07:00:00Z"), 1L);

        assertEquals("BOTH_ACCEPTED_PENDING_FILL", result.status());
        assertEquals(StrategyHedgeRoundService.LEG_ACCEPTED, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_ACCEPTED, round.getShortLegStatus());
        assertEquals(101L, round.getLongOrderId());
        assertEquals(102L, round.getShortOrderId());
        verify(openLifecycleService, times(2)).notifyOpen(any(), any(), eq("BTCUSDT"), anyString(),
            any(), any(), eq(10), isNull(), any(), anyLong(), anyString());
        verify(roundService, times(4)).save(round);
        var inOrder = inOrder(executionService);
        inOrder.verify(executionService).reserveRuntimeOpenCapacityBatch(anyList(), eq(true), eq(true));
        inOrder.verify(executionService).openByRuntimeWithOutcomeClassification(eq(3L), eq(1L), eq(2L), eq("BTCUSDT"), eq("BUY"), eq("LONG"),
            any(), eq(new BigDecimal("100")), eq(10), eq("ISOLATED"), eq("round-1:LONG:OPEN"), any(), eq(1L), eq(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG")));
        inOrder.verify(executionService).openByRuntimeWithOutcomeClassification(eq(3L), eq(1L), eq(2L), eq("BTCUSDT"), eq("SELL"), eq("SHORT"),
            any(), eq(new BigDecimal("100")), eq(10), eq("ISOLATED"), eq("round-1:SHORT:OPEN"), any(), eq(1L), eq(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT")));
    }

    @Test
    void capacityBatchFailureAbortsBeforeEitherLegIsDispatched() {
        QuantStrategyHedgeRound round = round();
        when(preparationService.requireReady(3L, "BTCUSDT", 10, "ISOLATED"))
            .thenReturn(new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), null, Long.MAX_VALUE));
        doThrow(new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("容量不足"))
            .when(executionService).reserveRuntimeOpenCapacityBatch(anyList(), eq(true), eq(true));

        var result = service.dispatchOpening(round, new BigDecimal("100"), Instant.parse("2026-11-25T07:00:00Z"), 1L);

        assertEquals(StrategyHedgeRoundService.STATUS_ABORTED, result.status());
        verify(executionService, never()).openByRuntimeWithOutcomeClassification(any(), any(), any(), any(),
            any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any());
        verify(executionService).releaseUnsubmittedOpenReservations(3L,
            java.util.List.of("round-1:LONG:OPEN", "round-1:SHORT:OPEN"));
        verify(leaseService).release(2L, 3L, "BTCUSDT");
    }

    @Test
    void unknownLongStopsShortDispatch() {
        QuantStrategyHedgeRound round = round();
        when(preparationService.requireReady(3L, "BTCUSDT", 10, "ISOLATED"))
            .thenReturn(new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), null, Long.MAX_VALUE));
        when(executionService.openByRuntimeWithOutcomeClassification(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), eq(1L), eq(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"))))
            .thenThrow(new IllegalStateException("timeout"));

        var result = service.dispatchOpening(round, new BigDecimal("100"), Instant.parse("2026-11-25T07:00:00Z"), 1L);

        assertEquals(StrategyHedgeRoundService.STATUS_DEGRADED, result.status());
        assertEquals(StrategyHedgeRoundService.LEG_UNKNOWN, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_NOT_STARTED, round.getShortLegStatus());
        verify(executionService, times(1)).openByRuntimeWithOutcomeClassification(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), eq(1L), eq(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG")));
        verify(executionService).releaseUnsubmittedOpenReservations(3L, java.util.List.of("round-1:SHORT:OPEN"));
    }

    @Test
    void unknownShortPreservesAcceptedLongAndDegradesRound() {
        QuantStrategyHedgeRound round = round();
        when(preparationService.requireReady(3L, "BTCUSDT", 10, "ISOLATED"))
            .thenReturn(new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), null, Long.MAX_VALUE));
        when(executionService.openByRuntimeWithOutcomeClassification(eq(3L), eq(1L), eq(2L), eq("BTCUSDT"), eq("BUY"), eq("LONG"),
            any(), eq(new BigDecimal("100")), eq(10), eq("ISOLATED"), eq("round-1:LONG:OPEN"), any(), eq(1L), eq(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"))))
            .thenReturn(new ExecutionResult(true, "NEW", 101L, "client-long"));
        when(executionService.openByRuntimeWithOutcomeClassification(eq(3L), eq(1L), eq(2L), eq("BTCUSDT"), eq("SELL"), eq("SHORT"),
            any(), eq(new BigDecimal("100")), eq(10), eq("ISOLATED"), eq("round-1:SHORT:OPEN"), any(), eq(1L), eq(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT"))))
            .thenThrow(new IllegalStateException("timeout"));

        var result = service.dispatchOpening(round, new BigDecimal("100"), Instant.parse("2026-11-25T07:00:00Z"), 1L);

        assertEquals(StrategyHedgeRoundService.STATUS_DEGRADED, result.status());
        assertEquals(StrategyHedgeRoundService.LEG_ACCEPTED, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_UNKNOWN, round.getShortLegStatus());
        assertEquals(101L, round.getLongOrderId());
        verify(executionService, never()).releaseUnsubmittedOpenReservations(anyLong(), anyList());
    }

    @Test
    void oneWayAccountAbortsBeforeSendingAnyOrder() {
        QuantStrategyHedgeRound round = round();
        when(preparationService.requireReady(3L, "BTCUSDT", 10, "ISOLATED"))
            .thenReturn(new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(false), null, Long.MAX_VALUE));

        var result = service.dispatchOpening(round, new BigDecimal("100"), Instant.parse("2026-11-25T07:00:00Z"), 1L);

        assertEquals(StrategyHedgeRoundService.STATUS_ABORTED, result.status());
        assertEquals(StrategyHedgeRoundService.LEG_FAILED, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_FAILED, round.getShortLegStatus());
        verify(executionService).requireCredential(3L);
        verify(executionService, never()).openByRuntimeWithOutcomeClassification(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any());
    }

    @Test
    void definitelyNotSentLongAbortsRoundAndDoesNotDispatchShort() {
        QuantStrategyHedgeRound round = round();
        when(preparationService.requireReady(3L, "BTCUSDT", 10, "ISOLATED"))
            .thenReturn(new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), null, Long.MAX_VALUE));
        when(executionService.openByRuntimeWithOutcomeClassification(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), eq(1L), eq(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"))))
            .thenThrow(org.dromara.quant.execution.ExecutionOutcomeException.notSent(
                org.dromara.quant.execution.ExecutionOutcomeException.Stage.APPLICATION_PREFLIGHT,
                new IllegalStateException("symbol unavailable")));

        var result = service.dispatchOpening(round, new BigDecimal("100"), Instant.parse("2026-11-25T07:00:00Z"), 1L);

        assertEquals(StrategyHedgeRoundService.STATUS_ABORTED, result.status());
        assertEquals(StrategyHedgeRoundService.LEG_FAILED, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_FAILED, round.getShortLegStatus());
        verify(executionService, times(1)).openByRuntimeWithOutcomeClassification(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), eq(1L), eq(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG")));
        verify(executionService).releaseUnsubmittedOpenReservations(3L,
            java.util.List.of("round-1:LONG:OPEN", "round-1:SHORT:OPEN"));
    }

    @Test
    void definitelyNotSentShortPreservesAcceptedLongAndDegradesRound() {
        QuantStrategyHedgeRound round = round();
        when(preparationService.requireReady(3L, "BTCUSDT", 10, "ISOLATED"))
            .thenReturn(new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), null, Long.MAX_VALUE));
        when(executionService.openByRuntimeWithOutcomeClassification(eq(3L), eq(1L), eq(2L), eq("BTCUSDT"), eq("BUY"), eq("LONG"),
            any(), eq(new BigDecimal("100")), eq(10), eq("ISOLATED"), eq("round-1:LONG:OPEN"), any(), eq(1L), eq(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"))))
            .thenReturn(new ExecutionResult(true, "NEW", 101L, "client-long"));
        when(executionService.openByRuntimeWithOutcomeClassification(eq(3L), eq(1L), eq(2L), eq("BTCUSDT"), eq("SELL"), eq("SHORT"),
            any(), eq(new BigDecimal("100")), eq(10), eq("ISOLATED"), eq("round-1:SHORT:OPEN"), any(), eq(1L), eq(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT"))))
            .thenThrow(org.dromara.quant.execution.ExecutionOutcomeException.notSent(
                org.dromara.quant.execution.ExecutionOutcomeException.Stage.EXECUTION_PRE_DISPATCH,
                new IllegalStateException("capacity blocked")));

        var result = service.dispatchOpening(round, new BigDecimal("100"), Instant.parse("2026-11-25T07:00:00Z"), 1L);

        assertEquals(StrategyHedgeRoundService.STATUS_DEGRADED, result.status());
        assertEquals(StrategyHedgeRoundService.LEG_ACCEPTED, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_FAILED, round.getShortLegStatus());
        assertEquals(101L, round.getLongOrderId());
        verify(executionService).releaseUnsubmittedOpenReservations(3L,
            java.util.List.of("round-1:SHORT:OPEN"));
    }

    @Test
    void unresolvedReservationRemainsUnknownAndDoesNotDispatchShort() {
        QuantStrategyHedgeRound round = round();
        when(preparationService.requireReady(3L, "BTCUSDT", 10, "ISOLATED"))
            .thenReturn(new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), null, Long.MAX_VALUE));
        when(executionService.openByRuntimeWithOutcomeClassification(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), eq(1L), eq(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"))))
            .thenThrow(org.dromara.quant.execution.ExecutionOutcomeException.unknown(
                org.dromara.quant.execution.ExecutionOutcomeException.Stage.IDEMPOTENCY_RESERVATION,
                new IllegalStateException("cannot confirm idempotency reservation")));

        var result = service.dispatchOpening(round, new BigDecimal("100"), Instant.parse("2026-11-25T07:00:00Z"), 1L);

        assertEquals(StrategyHedgeRoundService.STATUS_DEGRADED, result.status());
        assertEquals(StrategyHedgeRoundService.LEG_UNKNOWN, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_NOT_STARTED, round.getShortLegStatus());
    }

    private static QuantStrategyHedgeRound round() {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(11L);
        round.setVersion(0);
        round.setHedgeRoundKey("round-1");
        round.setStrategyId(1L);
        round.setInstanceId(2L);
        round.setCredentialId(3L);
        round.setSymbol("BTCUSDT");
        round.setEntryKlineOpenTime(LocalDateTime.of(2026, 11, 25, 15, 0));
        round.setStatus(StrategyHedgeRoundService.STATUS_OPENING);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_NOT_STARTED);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_NOT_STARTED);
        round.setTargetNotionalPerLeg(new BigDecimal("1000"));
        round.setLeverage(10);
        return round;
    }
}
