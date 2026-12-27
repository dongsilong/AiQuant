package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.StrategyOrderIntentMapper;
import org.dromara.quant.execution.StrategyFillJournalService;
import org.dromara.quant.reconcile.StrategyFillSyncCursorService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QuantStrategyHedgeCloseFactVerifierTest {
    private static final LocalDateTime ENTRY_KLINE_OPEN = LocalDateTime.of(2026, 12, 10, 11, 30);

    private final QuantStrategyHedgeRoundMapper rounds = mock(QuantStrategyHedgeRoundMapper.class);
    private final StrategyPositionStateService positions = mock(StrategyPositionStateService.class);
    private final ExecutionRecordService executions = mock(ExecutionRecordService.class);
    private final QuantOrderMapper orders = mock(QuantOrderMapper.class);
    private final StrategyOrderIntentMapper intents = mock(StrategyOrderIntentMapper.class);
    private final StrategyFillAllocationMapper allocations = mock(StrategyFillAllocationMapper.class);
    private final StrategyFillJournalService fillJournal = mock(StrategyFillJournalService.class);
    private final StrategyFillSyncCursorService fillSyncCursor = mock(StrategyFillSyncCursorService.class);
    private final QuantStrategyHedgeCloseFactVerifier verifier =
        new QuantStrategyHedgeCloseFactVerifier(rounds, positions, executions, orders, intents, allocations, fillJournal, fillSyncCursor);

    @Test
    void verifiesTerminalPartialCloseFromExactFillFacts() {
        stubBase("CONFIRMED", new BigDecimal("2"));

        var result = verifier.verify(1L, "LONG");

        assertEquals(new BigDecimal("2"), result.executedQuantity());
        assertEquals(new BigDecimal("8"), result.remainingQuantity());
        assertEquals(500L, result.exchangeOrderId());
        assertEquals(30L, result.instanceId());
        assertEquals("close-key", result.pendingIdempotencyKey());
        assertEquals("client-close", result.pendingClientOrderId());
        assertEquals(12, result.roundVersion());
        verify(rounds).findByIdForUpdate(1L);
        verify(positions).findByInstanceForUpdate(30L, "LONG");
        verify(executions).findForUpdate(10L, "close-key");
        verify(orders).findByExchangeOrderForUpdate(10L, "BTCUSDT", 500L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void settlesOnlyStepProvenFilledFirstTakeProfit(boolean stepProof) {
        BigDecimal requested = new BigDecimal("19235.5");
        BigDecimal filled = new BigDecimal("19235");
        stubBase("RECOVERED", filled);
        var position = positions.findByInstanceForUpdate(30L, "LONG");
        position.setPendingAction("FIRST_TAKE_PROFIT");
        position.setPositionQty(new BigDecimal("38471"));
        position.setFirstTakeProfitTargetQty(requested);
        var execution = executions.findForUpdate(10L, "close-key");
        execution.setId(600L);
        execution.setTargetQuantity(requested);
        execution.setExchangeOrderStatus("FILLED");
        var order = orders.findByExchangeOrderForUpdate(10L, "BTCUSDT", 500L);
        order.setId(700L);
        order.setOrderType("MARKET");
        order.setStatus("FILLED");
        order.setOriginalQuantity(filled);
        order.setExecutedQuantity(filled);
        var step = stepProof ? BigDecimal.ONE : new BigDecimal("0.1");
        var rule = new org.dromara.quant.exchange.ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 4, 1,
            new BigDecimal("0.0001"), new BigDecimal("0.1"), step, new BigDecimal("100000"), new BigDecimal("100000"),
            new BigDecimal("5"), "TRADING", BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("0.1"), step);
        var exactRule = new QuantStrategyHedgeCloseFactVerifier.ExactCloseRule(10L, 500L, rule);
        var differentOrder = new QuantStrategyHedgeCloseFactVerifier.ExactCloseRule(10L, 501L, rule);
        var noProof = assertThrows(IllegalStateException.class, () -> verifier.verify(1L, "LONG", true, differentOrder));
        assertTrue(noProof.getMessage().contains("EXACT_ORDER_ENVIRONMENT_RULE_REQUIRED"));
        when(allocations.summarizeHedgePositionCycleFills(10L, 20L, 30L, "BTCUSDT", "LONG", "cycle-a"))
            .thenReturn(Map.of("invalid_role_count", 0, "open_qty", new BigDecimal("38471"), "close_qty", filled));

        if (stepProof) {
            var verified = verifier.verify(1L, "LONG", true, exactRule);
            assertEquals(filled, verified.executedQuantity());
            assertEquals(new BigDecimal("19236"), verified.remainingQuantity());
            assertTrue(verified.roundedFirstTakeProfit());
        } else {
            var failure = assertThrows(IllegalStateException.class, () -> verifier.verify(1L, "LONG", true, exactRule));
            org.junit.jupiter.api.Assertions.assertTrue(failure.getMessage().contains("FILLED_MARKET_STEP_PROOF_NOT_FOUND"));
        }
        position.setFirstTakeProfitExecutedQty(BigDecimal.ONE);
        var remainderFailure = assertThrows(IllegalStateException.class, () -> verifier.verify(1L, "LONG", true, exactRule));
        org.junit.jupiter.api.Assertions.assertTrue(remainderFailure.getMessage()
            .contains("FROZEN_FIRST_TAKE_PROFIT_REMAINDER_MISMATCH"));
        position.setPendingAction("CLOSE");
        var actionFailure = assertThrows(IllegalStateException.class, () -> verifier.verify(1L, "LONG", true, exactRule));
        org.junit.jupiter.api.Assertions.assertTrue(actionFailure.getMessage().contains("NOT_LOCAL_FIRST_TAKE_PROFIT"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"19236,0,true", "19235,0,false", "19236,1,false", "0,0,false"})
    void settlesOrderedFullProtectionOnlyWithCompleteEarlierTakeProfit(String childQty, long unresolved, boolean expected) {
        var tp = new BigDecimal("19235");
        stubBase("RECOVERED", tp);
        var position = positions.findByInstanceForUpdate(30L, "LONG");
        position.setPositionQty(new BigDecimal("38471"));
        position.setPendingAction("FIRST_TAKE_PROFIT");
        position.setFirstTakeProfitTargetQty(new BigDecimal("19235.5"));
        var execution = executions.findForUpdate(10L, "close-key");
        execution.setTargetQuantity(new BigDecimal("19235.5"));
        execution.setExchangeOrderStatus("FILLED");
        var order = orders.findByExchangeOrderForUpdate(10L, "BTCUSDT", 500L);
        order.setOrderType("MARKET");
        order.setStatus("FILLED");
        order.setOriginalQuantity(tp);
        order.setExecutedQuantity(tp);
        var rule = new org.dromara.quant.exchange.ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 4, 1,
            new BigDecimal("0.0001"), new BigDecimal("0.1"), BigDecimal.ONE, new BigDecimal("100000"),
            new BigDecimal("100000"), new BigDecimal("5"), "TRADING", BigDecimal.ZERO, BigDecimal.ZERO,
            new BigDecimal("0.1"), BigDecimal.ONE);
        var exact = new QuantStrategyHedgeCloseFactVerifier.ExactCloseRule(10L, 500L, rule);
        when(fillJournal.countUnresolvedForHedgeClose(10L, "BTCUSDT", "LONG", ENTRY_KLINE_OPEN, 500L)).thenReturn(unresolved);
        when(allocations.summarizeHedgePositionCycleFills(10L, 20L, 30L, "BTCUSDT", "LONG", "cycle-a"))
            .thenReturn(Map.of("invalid_role_count", 0, "open_qty", new BigDecimal("38471"), "close_qty", new BigDecimal("38471")));
        when(allocations.findOrderedFullProtectionQuantity(10L, 20L, 30L, "BTCUSDT", "LONG", "cycle-a", 101L,
            "SELL", 500L, tp)).thenReturn(new BigDecimal(childQty));
        if (expected) {
            var verified = verifier.verify(1L, "LONG", true, exact);
            assertEquals(tp, verified.executedQuantity());
            assertEquals(new BigDecimal("19236"), verified.orderedProtectionQuantity());
            assertEquals(0, verified.remainingQuantity().signum());
        } else {
            assertThrows(IllegalStateException.class, () -> verifier.verify(1L, "LONG", true, exact));
        }
    }

    @Test
    void blocksUnknownExecutionBeforeReadingOrderOrFills() {
        stubBase("UNKNOWN", new BigDecimal("2"));

        assertThrows(IllegalStateException.class, () -> verifier.verify(1L, "LONG"));

        verifyNoInteractions(orders, intents, allocations);
    }

    @Test
    void blocksOrderWithoutExactHedgePositionSide() {
        stubBase("CONFIRMED", new BigDecimal("2"));
        when(orders.findByExchangeOrderForUpdate(10L, "BTCUSDT", 500L)).thenAnswer(invocation -> {
            QuantOrder order = new QuantOrder();
            order.setCredentialId(10L);
            order.setSymbol("BTCUSDT");
            order.setExchangeOrderId(500L);
            order.setStrategyId(20L);
            order.setStrategyInstanceId(30L);
            order.setClientOrderId("client-close");
            order.setSide("SELL");
            order.setPositionSide("BOTH");
            order.setReduceOnly(true);
            order.setStatus("CANCELED");
            order.setOriginalQuantity(new BigDecimal("4"));
            order.setExecutedQuantity(new BigDecimal("2"));
        order.setUpdatedAt(java.time.LocalDateTime.of(2026, 12, 10, 12, 0));
        order.setUpdatedAt(java.time.LocalDateTime.of(2026, 12, 10, 12, 0));
            return order;
        });

        var ex = assertThrows(IllegalStateException.class, () -> verifier.verify(1L, "LONG"));
        assertTrue(ex.getMessage().contains("orderId=500"));
        assertTrue(ex.getMessage().contains("expectedSide=SELL/LONG"));
        assertTrue(ex.getMessage().contains("localSide=SELL/BOTH"));

        verifyNoInteractions(intents, allocations);
    }

    @Test
    void blocksSettlementWhenCompleteHistoryCursorDoesNotCoverCloseOrderUpdateTime() {
        stubBase("CONFIRMED", new BigDecimal("2"));
        when(fillSyncCursor.isCompleteThrough(eq(10L), eq("BTCUSDT"), any())).thenReturn(false);

        assertThrows(IllegalStateException.class, () -> verifier.verify(1L, "LONG"));

        verify(fillSyncCursor).isCompleteThrough(eq(10L), eq("BTCUSDT"), any());
        verifyNoInteractions(fillJournal, allocations);
    }

    @Test
    void acceptsExactOrderFillFactsAfterExplicitOrderReconciliation() {
        stubBase("CONFIRMED", new BigDecimal("2"));
        when(fillSyncCursor.isCompleteThrough(eq(10L), eq("BTCUSDT"), any())).thenReturn(false);

        var result = verifier.verify(1L, "LONG", true);

        assertEquals(new BigDecimal("2"), result.executedQuantity());
        assertEquals(new BigDecimal("8"), result.remainingQuantity());
        verify(fillSyncCursor, never()).isCompleteThrough(eq(10L), eq("BTCUSDT"), any());
        verify(fillJournal).countUnresolvedForHedgeClose(10L, "BTCUSDT", "LONG", ENTRY_KLINE_OPEN, 500L);
        verify(allocations).findAllocationsByOrder(10L, "BTCUSDT", 500L);
    }

    @Test
    void blocksSettlementWhenUnresolvedRawFillsCanAffectTheLegEvenAfterExactOrderSync() {
        stubBase("CONFIRMED", new BigDecimal("2"));
        when(fillJournal.countUnresolvedForHedgeClose(10L, "BTCUSDT", "LONG", ENTRY_KLINE_OPEN, 500L)).thenReturn(1L);

        assertThrows(IllegalStateException.class, () -> verifier.verify(1L, "LONG", true));

        verifyNoInteractions(allocations);
    }

    @Test
    void blocksWhenOrderOriginalQuantityDiffersFromReservedTarget() {
        stubBase("CONFIRMED", new BigDecimal("2"));
        when(executions.findForUpdate(10L, "close-key")).thenAnswer(invocation -> {
            QuantExecutionRecord execution = new QuantExecutionRecord();
            execution.setCredentialId(10L);
            execution.setStrategyId(20L);
            execution.setStrategyInstanceId(30L);
            execution.setSymbol("BTCUSDT");
            execution.setOperationType("CLOSE");
            execution.setPositionId(101L);
            execution.setPositionCycleKey("cycle-a");
            execution.setIdempotencyKey("close-key");
            execution.setClientOrderId("client-close");
            execution.setExecutionStatus("CONFIRMED");
            execution.setExchangeOrderStatus("CANCELED");
            execution.setExchangeOrderId(500L);
            execution.setTargetQuantity(new BigDecimal("3"));
            return execution;
        });

        assertThrows(IllegalStateException.class, () -> verifier.verify(1L, "LONG"));

        verifyNoInteractions(intents, allocations);
    }

    @Test
    void blocksWhenCloseOrderTargetExceedsCurrentPositionQuantity() {
        stubBase("CONFIRMED", new BigDecimal("2"));
        when(positions.findByInstanceForUpdate(30L, "LONG")).thenAnswer(invocation -> {
            QuantStrategyPositionState position = new QuantStrategyPositionState();
            position.setPositionId(101L);
            position.setPositionCycleKey("cycle-a");
            position.setStatus("EXIT_PENDING");
            position.setPendingAction("CLOSE");
            position.setPendingIdempotencyKey("close-key");
            position.setPendingClientOrderId("client-close");
            position.setPositionQty(new BigDecimal("3"));
            position.setRecoveryRequired(false);
            position.setUnsafeRecovery(false);
            return position;
        });

        assertThrows(IllegalStateException.class, () -> verifier.verify(1L, "LONG"));

        verifyNoInteractions(intents, allocations);
    }

    @Test
    void blocksWhenOrderExecutedQuantityDiffersFromAllocatedFills() {
        stubBase("CONFIRMED", new BigDecimal("1"));

        assertThrows(IllegalStateException.class, () -> verifier.verify(1L, "LONG"));

        verify(allocations, never()).summarizeHedgePositionCycleFills(
            anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyString());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void independentFirstProfitMaySettleInProtectionOnlyRecoveryButRequiresTriggerProof(boolean valid) {
        stubBase("RECOVERED",new BigDecimal("2"));
        var state=positions.findByInstanceForUpdate(30L,"LONG");
        state.setInstanceId(30L);state.setLegKey("LONG");state.setDirection("LONG");
        state.setPendingAction("FIRST_TAKE_PROFIT");state.setInitialPositionQty(BigDecimal.TEN);
        state.setEntryPrice(BigDecimal.TEN);state.setFrozenLeverage(10);
        state.setFirstTakeProfitTargetQty(new BigDecimal("5"));state.setRecoveryRequired(true);state.setProtectionRecoveryRequired(true);
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}");
        var record=executions.findForUpdate(10L,"close-key");
        String key=DualHedgeIndependentFirstProfitIntent.key(),client=DualHedgeIndependentFirstProfitIntent.client(key);
        record.setId(600L); record.setIdempotencyKey(key);record.setClientOrderId(client);
        state.setPendingIdempotencyKey(key);state.setPendingClientOrderId(client);
        var trigger=org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(state,new BigDecimal("10.1"),java.time.Instant.now(),"PRECHECK_MARK");
        record.setCloseTriggerMarkPrice(trigger.markPrice());record.setCloseTriggerAtEpochMs(trigger.markAtEpochMs());
        record.setCloseTriggerLeverage(trigger.leverage());record.setCloseTriggerSource(trigger.source());
        record.setCloseTriggerReturnRate(valid?trigger.returnRate():BigDecimal.ZERO);
        when(executions.findForUpdate(10L,key)).thenReturn(record);
        var order=orders.findByExchangeOrderForUpdate(10L,"BTCUSDT",500L);
        order.setClientOrderId(client);
        when(intents.find(10L,"BTCUSDT",500L)).thenReturn(Map.of("strategy_id",20L,"strategy_instance_id",30L,
            "position_side","LONG","fill_role","CLOSE","position_cycle_key","cycle-a","exchange_side","SELL","client_order_id",client));
        if (valid) assertEquals(new BigDecimal("8"),verifier.verify(1L,"LONG").remainingQuantity());
        else assertThrows(IllegalStateException.class,()->verifier.verify(1L,"LONG"));
    }

    @Test
    void settlesVerifiedStopCloseEvenWhileProtectionRecoveryIsPending() {
        stubBase("RECOVERED", new BigDecimal("2"), true);

        var result = verifier.verify(1L, "LONG");

        assertEquals(new BigDecimal("2"), result.executedQuantity());
        assertEquals(new BigDecimal("8"), result.remainingQuantity());
        assertEquals("dualhedge-stop-trigger:101:cycle-a", result.pendingIdempotencyKey());
    }

    @Test
    void protectionRecoveryDoesNotPermitAShortfallInStopCloseAttribution() {
        stubBase("RECOVERED", BigDecimal.ONE, true);

        assertThrows(IllegalStateException.class, () -> verifier.verify(1L, "LONG"));
        verify(allocations, never()).summarizeHedgePositionCycleFills(
            anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyString());
    }

    private void stubBase(String executionStatus, BigDecimal allocatedQuantity) {
        stubBase(executionStatus, allocatedQuantity, false);
    }

    private void stubBase(String executionStatus, BigDecimal allocatedQuantity, boolean stopClose) {
        String key = stopClose ? "dualhedge-stop-trigger:101:cycle-a" : "close-key";
        String client = stopClose ? "QHST101" : "client-close";
        BigDecimal targetQuantity = stopClose ? BigDecimal.TEN : new BigDecimal("4");
        var round = new QuantStrategyHedgeRound();
        round.setId(1L);
        round.setCredentialId(10L);
        round.setStrategyId(20L);
        round.setInstanceId(30L);
        round.setSymbol("BTCUSDT");
        round.setEntryKlineOpenTime(ENTRY_KLINE_OPEN);
        round.setStatus("CLOSING");
        round.setVersion(12);
        round.setLongLegStatus("CLOSING");
        round.setLongPositionId(101L);
        round.setLongIdempotencyKey("open-key");
        round.setLongClientOrderId("open-client");
        // The round's longOrderId is the opening order, not this close order.
        round.setLongOrderId(400L);
        when(rounds.findByIdForUpdate(1L)).thenReturn(round);

        var position = new QuantStrategyPositionState();
        position.setPositionId(101L);
        position.setPositionCycleKey("cycle-a");
        position.setStatus("EXIT_PENDING");
        position.setPendingAction("CLOSE");
        position.setPendingIdempotencyKey(key);
        position.setPendingClientOrderId(client);
        position.setPositionQty(new BigDecimal("10"));
        position.setRecoveryRequired(stopClose);
        position.setProtectionRecoveryRequired(stopClose);
        position.setUnsafeRecovery(false);
        when(positions.findByInstanceForUpdate(30L, "LONG")).thenReturn(position);

        var execution = new QuantExecutionRecord();
        execution.setCredentialId(10L);
        execution.setStrategyId(20L);
        execution.setStrategyInstanceId(30L);
        execution.setSymbol("BTCUSDT");
        execution.setOperationType("CLOSE");
        execution.setPositionId(101L);
        execution.setPositionCycleKey("cycle-a");
        execution.setIdempotencyKey(key);
        execution.setClientOrderId(client);
        execution.setExecutionStatus(executionStatus);
        execution.setExchangeOrderStatus("CANCELED");
        execution.setExchangeOrderId(500L);
        execution.setTargetQuantity(targetQuantity);
        when(executions.findForUpdate(10L, key)).thenReturn(execution);
        when(fillSyncCursor.isCompleteThrough(eq(10L), eq("BTCUSDT"), any())).thenReturn(true);

        var order = new QuantOrder();
        order.setCredentialId(10L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(500L);
        order.setStrategyId(20L);
        order.setStrategyInstanceId(30L);
        order.setClientOrderId(client);
        order.setSide("SELL");
        order.setPositionSide("LONG");
        order.setReduceOnly(false);
        order.setClosePosition(false);
        order.setStatus("CANCELED");
        order.setOriginalQuantity(targetQuantity);
        order.setExecutedQuantity(new BigDecimal("2"));
        order.setUpdatedAt(java.time.LocalDateTime.of(2026, 12, 10, 12, 0));
        when(orders.findByExchangeOrderForUpdate(10L, "BTCUSDT", 500L)).thenReturn(order);

        when(intents.find(10L, "BTCUSDT", 500L)).thenReturn(Map.of(
            "strategy_id", 20L, "strategy_instance_id", 30L,
            "position_side", "LONG", "fill_role", "CLOSE",
            "position_cycle_key", "cycle-a", "exchange_side", "SELL",
            "client_order_id", client));

        when(allocations.findAllocationsByOrder(10L, "BTCUSDT", 500L)).thenReturn(List.of(Map.of(
            "strategy_id", 20L, "strategy_instance_id", 30L,
            "exchange_order_id", 500L, "position_side", "LONG",
            "fill_role", "CLOSE", "position_cycle_key", "cycle-a",
            "allocated_qty", allocatedQuantity)));

        when(allocations.summarizeHedgePositionCycleFills(
            10L, 20L, 30L, "BTCUSDT", "LONG", "cycle-a")).thenReturn(Map.of(
                "invalid_role_count", 0L,
                "open_qty", new BigDecimal("10"),
                "close_qty", new BigDecimal("2")));
    }
}
