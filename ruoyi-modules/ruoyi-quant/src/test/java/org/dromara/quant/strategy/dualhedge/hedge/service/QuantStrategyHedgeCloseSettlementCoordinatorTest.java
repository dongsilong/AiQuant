package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QuantStrategyHedgeCloseSettlementCoordinatorTest {

    private final QuantStrategyHedgeCloseFactVerifier verifier = mock(QuantStrategyHedgeCloseFactVerifier.class);
    private final ExecutionRecordService executions = mock(ExecutionRecordService.class);
    private final StrategyPositionStateService positions = mock(StrategyPositionStateService.class);
    private final DualHedgePositionStateService hedgePositions = mock(DualHedgePositionStateService.class);
    private final QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
    private final QuantStrategyMapper strategyMapper = mock(QuantStrategyMapper.class);
    private final QuantSymbolMapper symbolMapper = mock(QuantSymbolMapper.class);
    private final StrategyTradeNotificationCapability notificationService = mock(StrategyTradeNotificationCapability.class);
    private final QuantStrategyHedgeCloseSettlementCoordinator coordinator =
        new QuantStrategyHedgeCloseSettlementCoordinator(verifier, executions, positions, hedgePositions, rounds,
            strategyMapper, symbolMapper, notificationService);

    @Test
    void partialCloseReturnsLegToOpenAndUsesVerifiedCloseIdentity() {
        var facts = facts("LONG", new BigDecimal("3"));
        when(verifier.verify(7L, "LONG")).thenReturn(facts);

        assertSame(facts, coordinator.settle(7L, "LONG"));

        var order = inOrder(verifier, hedgePositions, rounds);
        order.verify(verifier).verify(7L, "LONG");
        order.verify(hedgePositions).settleConfirmedHedgeLegClose(
            30L, "LONG", 101L, "cycle-a", "close-key", "client-close", new BigDecimal("3"), "CLOSE", new BigDecimal("7"));
        order.verify(rounds).settleLegClose(7L, "LONG", 101L, "OPEN", 12);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void confirmedCloseEnqueuesOneLogicalCloseNotification(boolean hasTrigger) {
        var facts = facts("LONG", new BigDecimal("3"));
        var round = new QuantStrategyHedgeRound();
        round.setCredentialId(3L);
        round.setStrategyId(2L);
        round.setInstanceId(30L);
        round.setSymbol("BTCUSDT");
        var state = new QuantStrategyPositionState();
        state.setPositionId(101L);
        state.setPositionCycleKey("cycle-a");
        state.setEntryPrice(new BigDecimal("100"));
        state.setMaximumReturnRate(new BigDecimal("0.12"));
        state.setOpenedAt(LocalDateTime.of(2026, 12, 1, 10, 0));
        var execution = new QuantExecutionRecord();
        execution.setExchangeOrderId(500L);
        execution.setTargetQuantity(new BigDecimal("7"));
        execution.setPositionId(101L); execution.setPositionCycleKey("cycle-a");
        if (hasTrigger) {
            execution.setCloseTriggerMarkPrice(new BigDecimal("98"));
            execution.setCloseTriggerAtEpochMs(1798040000000L); execution.setCloseTriggerLeverage(10);
            execution.setCloseTriggerReturnRate(new BigDecimal("-0.2040816327")); execution.setCloseTriggerSource("REALTIME_MARK");
        }
        var symbol = new QuantSymbol();
        symbol.setQuoteAsset("USDT");
        when(verifier.verify(7L, "LONG")).thenReturn(facts);
        when(rounds.findById(7L)).thenReturn(round);
        when(positions.findByInstanceForUpdate(30L, "LONG")).thenReturn(state);
        when(executions.findForUpdate(3L, "close-key")).thenReturn(execution);
        when(strategyMapper.selectById(2L)).thenReturn(new QuantStrategy());
        when(symbolMapper.selectOne(any())).thenReturn(symbol);

        coordinator.settle(7L, "LONG");

        verify(notificationService).notifyCloseByOrderDeferred(any(QuantStrategy.class), eq(3L), eq("BTCUSDT"),
            eq("LONG"), eq(new BigDecimal("7")), eq(new BigDecimal("100")), eq(500L), eq("USDT"),
            eq(new BigDecimal("0.12")), eq(java.time.Instant.parse("2026-12-01T10:00:00Z")), eq(hasTrigger ? new BigDecimal("-0.2040816327") : null), eq("CLOSE"), eq("双向策略平仓"),
            eq("DUAL_HEDGE_CLOSE:close-key"));
    }

    @Test
    void fullyClosedLegUsesClosedState() {
        var facts = facts("SHORT", BigDecimal.ZERO);
        when(verifier.verify(7L, "SHORT")).thenReturn(facts);

        coordinator.settle(7L, "SHORT");

        verify(hedgePositions).settleConfirmedHedgeLegClose(
            30L, "SHORT", 101L, "cycle-a", "close-key", "client-close", BigDecimal.ZERO, "CLOSE", new BigDecimal("10"));
        verify(rounds).settleLegClose(7L, "SHORT", 101L, "CLOSED", 12);
    }


    @Test
    void firstTakeProfitActionIsPassedToPositionSettlement() {
        var facts = new QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts(
            7L, 30L, "LONG", 101L, "cycle-a", "tp-key", "client-tp", 12,
            501L, new BigDecimal("5"), new BigDecimal("5"), "FIRST_TAKE_PROFIT");
        when(verifier.verify(7L, "LONG")).thenReturn(facts);

        coordinator.settle(7L, "LONG");

        verify(hedgePositions).settleConfirmedHedgeLegClose(
            30L, "LONG", 101L, "cycle-a", "tp-key", "client-tp",
            new BigDecimal("5"), "FIRST_TAKE_PROFIT", new BigDecimal("5"));
        verify(rounds).settleLegClose(7L, "LONG", 101L, "OPEN", 12);
    }

    @Test
    void definitelyFailedCloseReleasesOnlyTheExactLegAndPreservesItsQuantity() {
        var round = recoveryRound("LONG");
        var execution = failedClose();
        var state = pendingState("LONG");
        when(rounds.findByIdForUpdate(7L)).thenReturn(round);
        when(executions.findForUpdate(3L, "close-key")).thenReturn(execution);
        when(positions.findByInstance(30L, "LONG")).thenReturn(state);
        when(positions.findByInstanceForUpdate(30L, "LONG")).thenReturn(state);

        assertTrue(coordinator.recoverDefinitelyFailed(7L, "LONG"));

        var order = inOrder(rounds, executions, positions, hedgePositions);
        order.verify(rounds).findByIdForUpdate(7L);
        order.verify(positions).findByInstance(30L, "LONG");
        order.verify(executions).findForUpdate(3L, "close-key");
        order.verify(positions).findByInstanceForUpdate(30L, "LONG");
        order.verify(hedgePositions).settleConfirmedHedgeLegClose(
            30L, "LONG", 101L, "cycle-a", "close-key", "client-close",
            new BigDecimal("10"), "CLOSE", BigDecimal.ZERO);
        order.verify(rounds).settleLegClose(7L, "LONG", 101L, "OPEN", 12);
        order.verifyNoMoreInteractions();
    }

    @Test
    void reduceOnlyConflictCannotReopenFromFailedLedgerWhenVenueLegIsFlat() {
        var round = recoveryRound("LONG");
        var execution = failedClose();
        var state = pendingState("LONG");
        execution.setErrorMessage(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX + "venue rejected");
        when(rounds.findByIdForUpdate(7L)).thenReturn(round);
        when(executions.findForUpdate(3L, "close-key")).thenReturn(execution);
        when(positions.findByInstance(30L, "LONG")).thenReturn(state);
        when(positions.findByInstanceForUpdate(30L, "LONG")).thenReturn(state);

        assertFalse(coordinator.recoverDefinitelyFailed(7L, "LONG"));
        assertFalse(coordinator.recoverDefinitelyFailed(7L, "LONG", execution.getId(), BigDecimal.ZERO));
        assertFalse(coordinator.recoverDefinitelyFailed(7L, "LONG", 9999L, state.getPositionQty()));
        assertTrue(coordinator.recoverDefinitelyFailed(7L, "LONG", execution.getId(), state.getPositionQty()));
        verify(rounds).settleLegClose(7L, "LONG", 101L, "OPEN", 12);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void failedIndependentPartialCanReopenOnlyAfterExactQuantityRecheck(boolean valid) {
        var round=recoveryRound("LONG");
        var state=pendingState("LONG");
        var execution=failedClose();
        String key=DualHedgeIndependentFirstProfitIntent.key(), client=DualHedgeIndependentFirstProfitIntent.client(key);
        state.setPendingAction("FIRST_TAKE_PROFIT");state.setPendingIdempotencyKey(key);state.setPendingClientOrderId(client);
        state.setInitialPositionQty(BigDecimal.TEN);state.setFirstTakeProfitTargetQty(new BigDecimal("5"));
        state.setEntryPrice(BigDecimal.TEN);state.setFrozenLeverage(10);
        state.setRecoveryRequired(true);state.setProtectionRecoveryRequired(true);
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}");
        var trigger=org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(state,new BigDecimal("10.1"),java.time.Instant.now(),"PRECHECK_MARK");
        execution.setIdempotencyKey(key);execution.setClientOrderId(client);
        execution.setCloseTriggerMarkPrice(trigger.markPrice());execution.setCloseTriggerAtEpochMs(trigger.markAtEpochMs());
        execution.setCloseTriggerLeverage(trigger.leverage());execution.setCloseTriggerSource(trigger.source());
        execution.setCloseTriggerReturnRate(valid?trigger.returnRate():BigDecimal.ZERO);
        execution.setErrorMessage(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX+"hard stop won before send");
        when(rounds.findByIdForUpdate(7L)).thenReturn(round);
        when(executions.findForUpdate(3L,key)).thenReturn(execution);
        when(positions.findByInstance(30L,"LONG")).thenReturn(state);
        when(positions.findByInstanceForUpdate(30L,"LONG")).thenReturn(state);
        assertFalse(coordinator.recoverDefinitelyFailed(7L,"LONG"));
        assertFalse(coordinator.recoverDefinitelyFailed(7L,"LONG",execution.getId(),new BigDecimal("5")));
        assertEquals(valid,coordinator.recoverDefinitelyFailed(7L,"LONG",execution.getId(),BigDecimal.TEN));
        verify(hedgePositions,times(valid?1:0)).settleConfirmedHedgeLegClose(
            30L,"LONG",101L,"cycle-a",key,client,BigDecimal.TEN,"FIRST_TAKE_PROFIT",BigDecimal.ZERO);
    }

    @Test
    void unknownCloseIsNeverReleased() {
        var round = recoveryRound("LONG");
        var execution = failedClose();
        execution.setExecutionStatus("UNKNOWN");
        when(rounds.findByIdForUpdate(7L)).thenReturn(round);
        when(positions.findByInstance(30L, "LONG")).thenReturn(pendingState("LONG"));
        when(executions.findForUpdate(3L, "close-key")).thenReturn(execution);

        assertFalse(coordinator.recoverDefinitelyFailed(7L, "LONG"));

        verify(executions).findForUpdate(3L, "close-key");
        verify(positions, never()).findByInstanceForUpdate(anyLong(), anyString());
        verify(rounds, never()).settleLegClose(anyLong(), anyString(), anyLong(), anyString(), anyInt());
    }

    @Test
    void failedCloseWithExchangeOrderIdentityIsNeverReleased() {
        var round = recoveryRound("LONG");
        var execution = failedClose();
        execution.setExchangeOrderId(9001L);
        when(rounds.findByIdForUpdate(7L)).thenReturn(round);
        when(positions.findByInstance(30L, "LONG")).thenReturn(pendingState("LONG"));
        when(executions.findForUpdate(3L, "close-key")).thenReturn(execution);

        assertFalse(coordinator.recoverDefinitelyFailed(7L, "LONG"));

        verify(executions).findForUpdate(3L, "close-key");
        verify(positions, never()).findByInstanceForUpdate(anyLong(), anyString());
        verify(rounds, never()).settleLegClose(anyLong(), anyString(), anyLong(), anyString(), anyInt());
    }

    @Test
    void failedCloseWithMismatchedCycleDoesNotClearPendingPosition() {
        var round = recoveryRound("LONG");
        var execution = failedClose();
        var state = pendingState("LONG");
        state.setPositionCycleKey("different-cycle");
        when(rounds.findByIdForUpdate(7L)).thenReturn(round);
        when(positions.findByInstance(30L, "LONG")).thenReturn(pendingState("LONG"));
        when(executions.findForUpdate(3L, "close-key")).thenReturn(execution);
        when(positions.findByInstanceForUpdate(30L, "LONG")).thenReturn(state);

        assertFalse(coordinator.recoverDefinitelyFailed(7L, "LONG"));

        verify(hedgePositions, never()).settleConfirmedHedgeLegClose(
            anyLong(), anyString(), anyLong(), anyString(), anyString(), anyString(),
            any(), anyString(), any());
        verify(rounds, never()).settleLegClose(anyLong(), anyString(), anyLong(), anyString(), anyInt());
    }

    @Test
    void failedCloseRecoveryMethodRunsInRollbackOnExceptionTransaction() throws Exception {
        var annotation = QuantStrategyHedgeCloseSettlementCoordinator.class
            .getMethod("recoverDefinitelyFailed", Long.class, String.class)
            .getAnnotation(Transactional.class);

        assertNotNull(annotation);
        assertArrayEquals(new Class<?>[]{Exception.class}, annotation.rollbackFor());
    }

    private QuantStrategyHedgeRound recoveryRound(String legKey) {
        var round = new QuantStrategyHedgeRound();
        round.setId(7L);
        round.setCredentialId(3L);
        round.setStrategyId(2L);
        round.setInstanceId(30L);
        round.setSymbol("BTCUSDT");
        round.setStatus("CLOSING");
        round.setVersion(12);
        round.setLongLegStatus("LONG".equals(legKey) ? "CLOSING" : "OPEN");
        round.setShortLegStatus("SHORT".equals(legKey) ? "CLOSING" : "OPEN");
        round.setLongPositionId("LONG".equals(legKey) ? 101L : 102L);
        round.setShortPositionId("SHORT".equals(legKey) ? 101L : 102L);
        round.setLongIdempotencyKey("long-open-key");
        round.setShortIdempotencyKey("short-open-key");
        round.setLongClientOrderId("long-open-client");
        round.setShortClientOrderId("short-open-client");
        return round;
    }

    private QuantExecutionRecord failedClose() {
        var execution = new QuantExecutionRecord();
        execution.setId(501L);
        execution.setCredentialId(3L);
        execution.setStrategyId(2L);
        execution.setStrategyInstanceId(30L);
        execution.setOperationType("CLOSE");
        execution.setSymbol("BTCUSDT");
        execution.setPositionId(101L);
        execution.setPositionCycleKey("cycle-a");
        execution.setTargetQuantity(new BigDecimal("5"));
        execution.setIdempotencyKey("close-key");
        execution.setClientOrderId("client-close");
        execution.setExecutionStatus("FAILED");
        execution.setPaperSettled(false);
        return execution;
    }

    private QuantStrategyPositionState pendingState(String legKey) {
        var state = new QuantStrategyPositionState();
        state.setId(601L);
        state.setInstanceId(30L);
        state.setLegKey(legKey);
        state.setDirection(legKey);
        state.setPositionId(101L);
        state.setPositionCycleKey("cycle-a");
        state.setStatus("EXIT_PENDING");
        state.setPositionQty(new BigDecimal("10"));
        state.setPendingAction("CLOSE");
        state.setPendingIdempotencyKey("close-key");
        state.setPendingClientOrderId("client-close");
        return state;
    }

    @Test
    void settlementMethodRunsInRollbackOnExceptionTransaction() throws Exception {
        var annotation = QuantStrategyHedgeCloseSettlementCoordinator.class
            .getMethod("settle", Long.class, String.class)
            .getAnnotation(Transactional.class);

        assertNotNull(annotation);
        assertArrayEquals(new Class<?>[]{Exception.class}, annotation.rollbackFor());
    }

    @Test
    void roundSettlementFailurePropagatesAfterPositionUpdateAttempt() {
        var facts = facts("LONG", BigDecimal.ZERO);
        when(verifier.verify(7L, "LONG")).thenReturn(facts);
        doThrow(new QuantStrategyHedgeRoundService.RoundConflictException(7L))
            .when(rounds).settleLegClose(7L, "LONG", 101L, "CLOSED", 12);

        assertThrows(QuantStrategyHedgeRoundService.RoundConflictException.class,
            () -> coordinator.settle(7L, "LONG"));

        verify(hedgePositions).settleConfirmedHedgeLegClose(
            30L, "LONG", 101L, "cycle-a", "close-key", "client-close", BigDecimal.ZERO, "CLOSE", new BigDecimal("10"));
    }

    private QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts facts(String legKey, BigDecimal remaining) {
        return new QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts(
            7L, 30L, legKey, 101L, "cycle-a", "close-key", "client-close", 12,
            500L, new BigDecimal("10").subtract(remaining), remaining, "CLOSE");
    }
}
