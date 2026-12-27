package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.protection.ProtectionOrderJournalService;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DualHedgeProtectionCloseRecoveryServiceTest {

    private final QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
    private final StrategyPositionStateService states = mock(StrategyPositionStateService.class);
    private final DualHedgePositionStateService hedgeStates = mock(DualHedgePositionStateService.class);
    private final ExecutionRecordService executions = mock(ExecutionRecordService.class);
    private final StrategyFillAllocationMapper fillAllocations = mock(StrategyFillAllocationMapper.class);
    private final StrategyRuntimeExecutionCapability execution = mock(StrategyRuntimeExecutionCapability.class);
    private final StrategyProtectionCapability protections = mock(StrategyProtectionCapability.class);
    private final QuantPositionMapper positions = mock(QuantPositionMapper.class);
    private final org.dromara.quant.notification.spi.StrategyTradeNotificationCapability notifications =
        mock(org.dromara.quant.notification.spi.StrategyTradeNotificationCapability.class);
    private final org.dromara.quant.strategy.mapper.QuantStrategyMapper strategies =
        mock(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class);
    private final org.dromara.quant.market.mapper.QuantSymbolMapper symbols =
        mock(org.dromara.quant.market.mapper.QuantSymbolMapper.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final DualHedgeProtectionCloseRecoveryService service =
        new DualHedgeProtectionCloseRecoveryService(rounds, states, hedgeStates, executions, fillAllocations,
            execution, protections, positions, notifications, strategies, symbols, transactions);

    DualHedgeProtectionCloseRecoveryServiceTest() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(
                new org.apache.ibatis.session.Configuration(), "hedge-protection-position"), QuantPosition.class);
        when(transactions.getTransaction(any(TransactionDefinition.class))).thenReturn(new SimpleTransactionStatus());
    }

    @Test
    void delayedProtectionCallbackCanUpdateOnlyItsOwnOpenNonUnsafeCycle() throws java.io.IOException {
        String sql=MapperXmlTestSupport.statement("mapper/quant/QuantStrategyPositionStateMapper.xml",
            "org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper", "updateHedgeProtectionRecoveryByCycle");
        assertTrue(sql.contains("id=#{id} AND position_id=#{positionId} AND position_cycle_key=#{cycleKey}"));
        assertTrue(sql.contains("status='OPEN' AND pending_action IS NULL"));
        assertTrue(sql.contains("protection_unsafe_recovery='0' AND unsafe_recovery='0'"));
        assertTrue(sql.contains("other_recovery_required"));
        String hint=MapperXmlTestSupport.statement("mapper/quant/strategy/dualhedge/QuantStrategyHedgeRoundMapper.xml",
            "org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper", "findProtectionWakeCandidates");
        assertTrue(hint.contains("r.credential_id=#{credentialId} AND r.symbol=#{symbol}"));
        assertTrue(hint.contains("p.position_cycle_key=s.position_cycle_key"));
        assertTrue(hint.contains("s.opened_at<=#{filledAt}"));
    }

    @Test
    void cycleFillSummarySeparatesLocalCloseFillsFromProtectionChildren() throws java.io.IOException {
        var sql = MapperXmlTestSupport.statement(
            "mapper/quant/StrategyFillAllocationMapper.xml",
            "org.dromara.quant.execution.mapper.StrategyFillAllocationMapper",
            "summarizeHedgePositionCycleFills");
        assertTrue(sql.contains("AS local_close_qty"));
        assertTrue(sql.contains("LEFT(q.idempotency_key,17) = 'PROTECTION_CHILD:'"));
        assertTrue(sql.contains("q.exchange_order_id=a.exchange_order_id"));
    }

    @Test
    void reconcilesAConfirmedFullProtectionCloseIntoThePositionLegAndRound() {
        QuantStrategyHedgeRound round = round("OPEN", "OPEN", "OPEN", "LONG", 11L);
        QuantStrategyPositionState state = state("CLOSED", BigDecimal.ZERO, null, null);
        prepare(round, state, List.of(), new BigDecimal("1"));

        service.reconcile(7L);

        verify(positions).update(isNull(), any(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class));
        verify(hedgeStates).reconcileProtectionTriggeredClose(
            7L, "LONG", 11L, "long-cycle", "CLOSED", BigDecimal.ZERO, 3,
            null, null, null, BigDecimal.ZERO);
        verify(rounds).reconcileProtectionTriggeredLeg(51L, "LONG", 11L, "CLOSED", 8);
        verify(executions).findUnresolvedByStrategyInstance(7L);
    }

    @Test
    void durablyEnqueuesEachProvenExchangeChildWithItsOwnQuantity() {
        var round = round("OPEN", "OPEN", "CLOSED", "LONG", 11L);
        var state = state("OPEN", new BigDecimal("2"), null, null);
        prepare(round, state, List.of(), new BigDecimal("2"));
        var strategy = new org.dromara.quant.strategy.domain.QuantStrategy();
        strategy.setStrategyName("双向对冲");
        when(strategies.selectById(4L)).thenReturn(strategy);
        var symbol = new org.dromara.quant.market.domain.QuantSymbol();
        symbol.setQuoteAsset("USDT");
        when(symbols.selectOne(any())).thenReturn(symbol);
        state.setFrozenLeverage(10);
        var first = new BigDecimal("0.8");
        var second = new BigDecimal("1.2");
        when(protections.recoverConfirmedFillSince(eq(3L), any(QuantPosition.class), eq(state.getOpenedAt()), any()))
            .thenReturn(new ProtectionOrderJournalService.ConfirmedProtectionFill(new BigDecimal("2"), BigDecimal.TEN,
                Instant.now(), List.of(91L, 92L), first, java.util.Map.of(91L, first, 92L, second),
                 java.util.Map.of(91L, new BigDecimal("125"))));

        service.reconcile(7L);

        var order = inOrder(rounds, notifications, transactions);
        order.verify(rounds).reconcileProtectionTriggeredLeg(51L, "LONG", 11L, "CLOSED", 8);
        order.verify(notifications).notifyCloseByOrderDeferred(strategy, 3L, "BTCUSDT", "LONG", first,
            new BigDecimal("100"), 91L, "USDT", null, state.getOpenedAt().toInstant(ZoneOffset.UTC), new BigDecimal("2.000000000000"),
            "交易所保护单触发", "交易所保护子订单成交已核实", null);
        order.verify(notifications).notifyCloseByOrderDeferred(strategy, 3L, "BTCUSDT", "LONG", second,
            new BigDecimal("100"), 92L, "USDT", null, state.getOpenedAt().toInstant(ZoneOffset.UTC), null,
            "交易所保护单触发", "交易所保护子订单成交已核实", null);
        order.verify(transactions).commit(any());
        verifyNoMoreInteractions(notifications);
    }

    @Test
    void creditsOnlyTheFirstProfitPartOfVerifiedExchangeReduction() {
        var round = round("OPEN", "OPEN", "CLOSED", "LONG", 11L);
        var state = state("OPEN", new BigDecimal("2"), null, null);
        var remaining = new BigDecimal("1");
        prepare(round, state, List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", remaining,
            BigDecimal.TEN, BigDecimal.TEN, null, null, null, 10, null, null)), BigDecimal.ONE);
        when(protections.recoverConfirmedFillSince(eq(3L), any(QuantPosition.class), eq(state.getOpenedAt()), any()))
            .thenReturn(new org.dromara.quant.protection.ProtectionOrderJournalService.ConfirmedProtectionFill(
                BigDecimal.ONE, BigDecimal.TEN, java.time.Instant.now(), List.of(91L, 92L), new BigDecimal("0.5")));

        service.reconcile(7L);

        verify(hedgeStates).reconcileProtectionTriggeredClose(7L, "LONG", 11L, "long-cycle", "OPEN", new BigDecimal("2"), 3,
            null, null, null, remaining, new BigDecimal("0.5"));
        verify(rounds).reconcileProtectionTriggeredLeg(51L, "LONG", 11L, "OPEN", 8);
    }

    @Test
    void settlesConfirmedLocalOrderBeforeBindingTriggeredProtectionChild() {
        var round = round("CLOSING", "CLOSING", "CLOSED", "LONG", 11L);
        var state = state("EXIT_PENDING", new BigDecimal("2"), "FIRST_TAKE_PROFIT", "long-local");
        prepare(round, state, List.of(), BigDecimal.ONE);
        var record = new QuantExecutionRecord();
        record.setExecutionStatus("RECOVERED");
        record.setExchangeOrderId(402518213L);
        when(executions.find(3L, "long-local")).thenReturn(record);

        service.reconcile(7L);

        verify(executions).find(3L, "long-local");
        verifyNoInteractions(protections, hedgeStates);
    }

    @Test
    void stagesExactlyOneLaterProtectionChildWithoutSettlingTheEarlierTakeProfit() {
        var round = round("CLOSING", "CLOSING", "CLOSED", "LONG", 11L);
        var state = state("EXIT_PENDING", new BigDecimal("2"), "FIRST_TAKE_PROFIT", "long-local");
        prepare(round, state, List.of(), BigDecimal.ONE);
        var record = new QuantExecutionRecord();
        record.setCredentialId(3L);
        record.setStrategyId(4L);
        record.setStrategyInstanceId(7L);
        record.setSymbol("BTCUSDT");
        record.setPositionId(11L);
        record.setPositionCycleKey("long-cycle");
        record.setIdempotencyKey("long-local");
        record.setClientOrderId(state.getPendingClientOrderId());
        record.setOperationType("CLOSE");
        record.setExecutionStatus("RECOVERED");
        record.setExchangeOrderStatus("FILLED");
        record.setExchangeOrderId(402518213L);
        when(executions.find(3L, "long-local")).thenReturn(record);
        when(fillAllocations.summarizeHedgePositionCycleFills(3L, 4L, 7L, "BTCUSDT", "LONG", "long-cycle"))
            .thenReturn(java.util.Map.of("invalid_role_count", 0L, "open_qty", new BigDecimal("2"),
                "local_close_qty", BigDecimal.ONE));
        when(fillAllocations.findAllocationsByOrder(3L, "BTCUSDT", 402518213L)).thenReturn(List.of(java.util.Map.of(
            "strategy_id", 4L, "strategy_instance_id", 7L, "exchange_order_id", 402518213L,
            "position_side", "LONG", "position_cycle_key", "long-cycle", "fill_role", "CLOSE",
            "allocated_qty", BigDecimal.ONE)));
        when(protections.recoverConfirmedFillSince(eq(3L), any(QuantPosition.class), eq(state.getOpenedAt()),
            eq(BigDecimal.ONE))).thenReturn(new ProtectionOrderJournalService.ConfirmedProtectionFill(
                BigDecimal.ONE, new BigDecimal("99"), Instant.now(), List.of(902L)));

        service.reconcile(7L);

        verify(execution).reconcileOrderFillsForRuntime(3L, "BTCUSDT", 902L);
        verifyNoInteractions(hedgeStates);
        verify(rounds, never()).findByIdForUpdate(anyLong());
    }

    @Test
    void alreadyRejectedLocalCloseCanSettleOnlyFromExactProtectionFill() {
        var round = round("CLOSING", "CLOSING", "OPEN", "LONG", 11L);
        var state = state("EXIT_PENDING", new BigDecimal("2"), "CLOSE", "long-close");
        prepare(round, state, List.of(), new BigDecimal("2"));
        var record = new QuantExecutionRecord();
        record.setId(133L);
        record.setCredentialId(3L);
        record.setStrategyId(4L);
        record.setStrategyInstanceId(7L);
        record.setSymbol("BTCUSDT");
        record.setPositionId(11L);
        record.setPositionCycleKey("long-cycle");
        record.setIdempotencyKey("long-close");
        record.setClientOrderId(state.getPendingClientOrderId());
        record.setOperationType("CLOSE");
        record.setTargetQuantity(new BigDecimal("2"));
        record.setErrorMessage(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX + "venue rejected");
        record.setExecutionStatus("UNKNOWN");
        when(executions.findForUpdate(3L, "long-close")).thenReturn(record);

        service.reconcile(7L);
        verifyNoInteractions(hedgeStates);

        record.setExecutionStatus("FAILED");
        service.reconcile(7L);

        verify(hedgeStates).reconcileProtectionTriggeredClose(7L, "LONG", 11L, "long-cycle",
            "EXIT_PENDING", new BigDecimal("2"), 3, "CLOSE", "long-close", "local-client", BigDecimal.ZERO);
        verify(rounds).reconcileProtectionTriggeredLeg(51L, "LONG", 11L, "CLOSED", 8);
        verify(executions, never()).failReservedManualCloseAfterProtectionFill(any(), anyString());
    }

    @Test
    void privateHintRequiresMatchingChildCycleAndRemainingQuantityBeforeApplying() {
        var round = round("OPEN", "OPEN", "OPEN", "LONG", 11L);
        var state = state("OPEN", new BigDecimal("2"), null, null);
        var snapshots = List.of(positionSnapshot("LONG", new BigDecimal("1.4")));
        prepare(round, state, snapshots, new BigDecimal("0.6"));
        when(rounds.findById(51L)).thenReturn(round);
        when(execution.queryClosePositionsForRuntime(3L, "BTCUSDT")).thenReturn(snapshots);
        var target = new org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper.ProtectionWakeTarget(7L,51L,11L,"long-cycle");
        var foreign = new org.dromara.quant.execution.PrivateReductionFillHint(3L, "LIVE","BTCUSDT","LONG",903L, Instant.now());
        org.junit.jupiter.api.Assertions.assertFalse(service.reconcilePrivateChild(foreign,target));
        verify(positions, never()).update(isNull(), any(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class));
        var ours = new org.dromara.quant.execution.PrivateReductionFillHint(3L, "LIVE","BTCUSDT","LONG",901L, Instant.now());
        assertTrue(service.reconcilePrivateChild(ours,target));
        verify(positions, times(1)).update(isNull(), any(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class));
        state.setPositionCycleKey("new-cycle");
        assertTrue(service.reconcilePrivateChild(ours,target));
        verify(positions, times(1)).update(isNull(), any(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void nativeWholeLegPartialFirstProfitRefetchesExactChildBeforeProtectionWake(boolean refetchSucceeds) {
        var round = round("CLOSING", "CLOSED", "CLOSING", "SHORT", 22L);
        var state = state("OPEN", new BigDecimal("2"), null, null);
        state.setLegKey("SHORT"); state.setDirection("SHORT"); state.setPositionId(22L);
        state.setPositionCycleKey("short-cycle");
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}");
        prepare(round, state, List.of(positionSnapshot("SHORT", new BigDecimal("1"))), BigDecimal.ONE);
        when(execution.requireRuntimeCredential(3L)).thenReturn(new RuntimeCredentialSnapshot(3L, "TESTNET", "0", 1L));
        when(protections.recoverConfirmedFillSince(eq(3L), any(QuantPosition.class), eq(state.getOpenedAt()), eq(BigDecimal.ONE)))
            .thenReturn(new ProtectionOrderJournalService.ConfirmedProtectionFill(BigDecimal.ONE, new BigDecimal("99"),
                Instant.now(), List.of(901L), BigDecimal.ONE));
        if (!refetchSucceeds) when(execution.reconcileOrderFillsForRuntime(3L,"BTCUSDT",901L)).thenThrow(new IllegalStateException("temporary fetch failure"));
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "protectionEvents", publisher);
        service.reconcile(7L);
        var ordered = inOrder(rounds, execution, publisher);
        ordered.verify(rounds).reconcileProtectionTriggeredLeg(51L, "SHORT", 22L, "OPEN", 8);
        ordered.verify(execution).reconcileOrderFillsForRuntime(3L,"BTCUSDT",901L);
        ordered.verify(publisher).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L,51L,"SHORT"));
        verify(execution, times(1)).reconcileOrderFillsForRuntime(3L,"BTCUSDT",901L);
    }

    @Test
    void reconcilesPartialProtectionFillUsingCurrentExchangeRemainder() {
        QuantStrategyHedgeRound round = round("CLOSING", "OPEN", "CLOSING", "SHORT", 22L);
        QuantStrategyPositionState state = state("OPEN", new BigDecimal("2"), null, null);
        state.setLegKey("SHORT");
        state.setDirection("SHORT");
        state.setPositionId(22L);
        state.setPositionCycleKey("short-cycle");
        prepare(round, state, List.of(positionSnapshot("SHORT", new BigDecimal("1.4"))),
            new BigDecimal("0.6"));
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "protectionEvents", publisher);

        service.reconcile(7L);
        verify(publisher).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, 51L, "SHORT"));
        verify(execution, never()).reconcileOrderFillsForRuntime(anyLong(), anyString(), anyLong());

        verify(positions).update(isNull(), any(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class));
        verify(hedgeStates).reconcileProtectionTriggeredClose(
            7L, "SHORT", 22L, "short-cycle", "OPEN", new BigDecimal("2"), 3,
            null, null, null, new BigDecimal("1.4"));
        verify(rounds).reconcileProtectionTriggeredLeg(51L, "SHORT", 22L, "OPEN", 8);
    }

    @Test
    void matchesCumulativeProtectionFillsAfterEarlierFirstTakeProfitAndPreviousProtectionSync() {
        QuantStrategyHedgeRound round = round("OPEN", "OPEN", "OPEN", "LONG", 11L);
        QuantStrategyPositionState state = state("OPEN", new BigDecimal("2.5"), null, null);
        state.setInitialPositionQty(new BigDecimal("3"));
        state.setFirstTakeProfitExecutedQty(new BigDecimal("0.5"));
        state.setFirstTakeProfitTriggered(true);
        prepare(round, state, List.of(positionSnapshot("LONG", new BigDecimal("1.7"))),
            new BigDecimal("0.8"));
        when(fillAllocations.summarizeHedgePositionCycleFills(3L, 4L, 7L, "BTCUSDT", "LONG", "long-cycle"))
            .thenReturn(java.util.Map.of("invalid_role_count", 0L,
                "open_qty", new BigDecimal("3"), "local_close_qty", new BigDecimal("0.5")));

        service.reconcile(7L);

        verify(protections).recoverConfirmedFillSince(
            eq(3L), any(QuantPosition.class), eq(state.getOpenedAt()), eq(new BigDecimal("0.8")));
        verify(hedgeStates).reconcileProtectionTriggeredClose(
            7L, "LONG", 11L, "long-cycle", "OPEN", new BigDecimal("2.5"), 3,
            null, null, null, new BigDecimal("1.7"));
    }

    @Test
    void excludesPreviouslyConfirmedNonTakeProfitCloseFillsFromProtectionQuantity() {
        QuantStrategyHedgeRound round = round("OPEN", "OPEN", "OPEN", "LONG", 11L);
        QuantStrategyPositionState state = state("OPEN", new BigDecimal("2.3"), null, null);
        state.setInitialPositionQty(new BigDecimal("3"));
        state.setFirstTakeProfitExecutedQty(new BigDecimal("0.5"));
        state.setFirstTakeProfitTriggered(true);
        prepare(round, state, List.of(positionSnapshot("LONG", new BigDecimal("1.3"))),
            BigDecimal.ONE);
        when(fillAllocations.summarizeHedgePositionCycleFills(3L, 4L, 7L, "BTCUSDT", "LONG", "long-cycle"))
            .thenReturn(java.util.Map.of("invalid_role_count", 0L,
                "open_qty", new BigDecimal("3"), "local_close_qty", new BigDecimal("0.7")));

        service.reconcile(7L);

        verify(protections).recoverConfirmedFillSince(
            eq(3L), any(QuantPosition.class), eq(state.getOpenedAt()),
            argThat((BigDecimal quantity) -> quantity != null && quantity.compareTo(BigDecimal.ONE) == 0));
        verify(hedgeStates).reconcileProtectionTriggeredClose(
            7L, "LONG", 11L, "long-cycle", "OPEN", new BigDecimal("2.3"), 3,
            null, null, null, new BigDecimal("1.3"));
    }

    @Test
    void doesNotOverrideAReservedCloseThatStillHasAnActiveClaim() {
        QuantStrategyHedgeRound round = round("CLOSING", "OPEN", "CLOSING", "SHORT", 22L);
        QuantStrategyPositionState state = state("EXIT_PENDING", BigDecimal.ONE, "CLOSE", "local-close");
        state.setPendingClientOrderId("local-client");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(states.findByInstance(7L, "SHORT")).thenReturn(state);
        when(execution.requireRuntimeCredential(3L)).thenReturn(
            new RuntimeCredentialSnapshot(3L, "LIVE", "0", 1L));
        when(positions.selectById(22L)).thenReturn(position(22L, "SHORT"));
        when(execution.queryClosePositionsForRuntime(3L, "BTCUSDT")).thenReturn(List.of());
        when(protections.recoverConfirmedFillSince(eq(3L), any(QuantPosition.class), eq(state.getOpenedAt()),
            eq(BigDecimal.ONE))).thenReturn(protectionFill(BigDecimal.ONE));
        when(fillAllocations.summarizeHedgePositionCycleFills(3L, 4L, 7L, "BTCUSDT", "SHORT", "short-cycle"))
            .thenReturn(java.util.Map.of("invalid_role_count", 0L,
                "open_qty", BigDecimal.ONE, "local_close_qty", BigDecimal.ZERO));
        QuantExecutionRecord reserved = new QuantExecutionRecord();
        reserved.setId(99L);
        reserved.setCredentialId(3L);
        reserved.setStrategyId(4L);
        reserved.setStrategyInstanceId(7L);
        reserved.setSymbol("BTCUSDT");
        reserved.setPositionId(22L);
        reserved.setPositionCycleKey("short-cycle");
        reserved.setTargetQuantity(BigDecimal.ONE);
        reserved.setIdempotencyKey("local-close");
        reserved.setClientOrderId("local-client");
        reserved.setOperationType("CLOSE");
        reserved.setExecutionStatus("RESERVED");
        reserved.setClaimUntil(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(1));
        when(rounds.findByIdForUpdate(51L)).thenReturn(round);
        when(executions.findForUpdate(3L, "local-close")).thenReturn(reserved);

        service.reconcile(7L);

        verify(executions).findForUpdate(3L, "local-close");
        verify(executions, never()).failReservedManualCloseAfterProtectionFill(any(), anyString());
        verify(hedgeStates, never()).reconcileProtectionTriggeredClose(
            anyLong(), anyString(), anyLong(), anyString(), anyString(), any(), anyInt(),
            any(), any(), any(), any());
        verify(rounds, never()).reconcileProtectionTriggeredLeg(anyLong(), anyString(), anyLong(), anyString(), anyInt());
    }

    @Test
    void terminatesAnExpiredUnsentCloseReservationAfterExactProtectionFillIsProven() {
        QuantStrategyHedgeRound round = round("CLOSING", "OPEN", "CLOSING", "SHORT", 22L);
        QuantStrategyPositionState state = state("EXIT_PENDING", BigDecimal.ONE, "CLOSE", "local-close");
        state.setPendingClientOrderId("local-client");
        prepare(round, state, List.of(), BigDecimal.ONE);

        QuantExecutionRecord reserved = new QuantExecutionRecord();
        reserved.setId(99L);
        reserved.setCredentialId(3L);
        reserved.setStrategyId(4L);
        reserved.setStrategyInstanceId(7L);
        reserved.setSymbol("BTCUSDT");
        reserved.setPositionId(22L);
        reserved.setPositionCycleKey("short-cycle");
        reserved.setTargetQuantity(BigDecimal.ONE);
        reserved.setIdempotencyKey("local-close");
        reserved.setClientOrderId("local-client");
        reserved.setOperationType("CLOSE");
        reserved.setExecutionStatus("RESERVED");
        reserved.setClaimToken("expired-claim");
        reserved.setClaimUntil(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        when(executions.findForUpdate(3L, "local-close")).thenReturn(reserved);
        when(executions.findUnresolvedByStrategyInstance(7L)).thenReturn(List.of(reserved));
        when(executions.failReservedManualCloseAfterProtectionFill(eq(reserved), anyString())).thenReturn(true);

        service.reconcile(7L);

        verify(executions).failReservedManualCloseAfterProtectionFill(eq(reserved), anyString());
        verify(hedgeStates).reconcileProtectionTriggeredClose(
            7L, "SHORT", 22L, "short-cycle", "EXIT_PENDING", BigDecimal.ONE, 3,
            "CLOSE", "local-close", "local-client", BigDecimal.ZERO);
        verify(rounds).reconcileProtectionTriggeredLeg(51L, "SHORT", 22L, "CLOSED", 8);
    }

    @Test
    void doesNotTerminateReservationWhenClaimTokenHasNoLeaseDeadline() {
        QuantStrategyHedgeRound round = round("CLOSING", "OPEN", "CLOSING", "SHORT", 22L);
        QuantStrategyPositionState state = state("EXIT_PENDING", BigDecimal.ONE, "CLOSE", "local-close");
        state.setPendingClientOrderId("local-client");
        prepare(round, state, List.of(), BigDecimal.ONE);

        QuantExecutionRecord reserved = new QuantExecutionRecord();
        reserved.setId(99L);
        reserved.setCredentialId(3L);
        reserved.setStrategyId(4L);
        reserved.setStrategyInstanceId(7L);
        reserved.setSymbol("BTCUSDT");
        reserved.setPositionId(22L);
        reserved.setPositionCycleKey("short-cycle");
        reserved.setTargetQuantity(BigDecimal.ONE);
        reserved.setIdempotencyKey("local-close");
        reserved.setClientOrderId("local-client");
        reserved.setOperationType("CLOSE");
        reserved.setExecutionStatus("RESERVED");
        reserved.setClaimToken("claim-without-deadline");
        reserved.setClaimUntil(null);
        when(executions.findForUpdate(3L, "local-close")).thenReturn(reserved);

        service.reconcile(7L);

        verify(executions).findForUpdate(3L, "local-close");
        verify(executions, never()).failReservedManualCloseAfterProtectionFill(any(), anyString());
        verify(hedgeStates, never()).reconcileProtectionTriggeredClose(
            anyLong(), anyString(), anyLong(), anyString(), anyString(), any(), anyInt(),
            any(), any(), any(), any());
    }

    @Test
    void doesNotClearAnotherRecoverySourceWhenProtectionFillIsOtherwiseProvable() {
        QuantStrategyHedgeRound round = round("OPEN", "OPEN", "OPEN", "LONG", 11L);
        QuantStrategyPositionState state = state("OPEN", BigDecimal.ONE, null, null);
        state.setOtherRecoveryRequired(true);
        state.setRecoveryRequired(true);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(states.findByInstance(7L, "LONG")).thenReturn(state);
        when(execution.requireRuntimeCredential(3L)).thenReturn(
            new RuntimeCredentialSnapshot(3L, "LIVE", "0", 1L));

        service.reconcile(7L);

        verifyNoInteractions(protections);
        verify(positions, never()).update(isNull(), any(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class));
        verify(hedgeStates, never()).reconcileProtectionTriggeredClose(
            anyLong(), anyString(), anyLong(), anyString(), anyString(), any(), anyInt(),
            any(), any(), any(), any());
        verify(rounds, never()).reconcileProtectionTriggeredLeg(anyLong(), anyString(), anyLong(), anyString(), anyInt());
    }

    @Test
    void keepsTheRoundUnchangedWhenProtectionChildFillCannotBeProven() {
        QuantStrategyHedgeRound round = round("OPEN", "OPEN", "OPEN", "LONG", 11L);
        QuantStrategyPositionState state = state("CLOSED", BigDecimal.ZERO, null, null);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(states.findByInstance(7L, "LONG")).thenReturn(state);
        when(execution.requireRuntimeCredential(3L)).thenReturn(
            new RuntimeCredentialSnapshot(3L, "TESTNET", "0", 1L));
        when(positions.selectById(11L)).thenReturn(position(11L, "LONG"));
        when(execution.queryClosePositionsForRuntime(3L, "BTCUSDT")).thenReturn(List.of());
        when(protections.recoverConfirmedFillSince(eq(3L), any(QuantPosition.class), eq(state.getOpenedAt()),
            eq(BigDecimal.ONE))).thenReturn(null);

        service.reconcile(7L);

        verify(positions, never()).update(isNull(), any(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class));
        verify(hedgeStates, never()).reconcileProtectionTriggeredClose(
            anyLong(), anyString(), anyLong(), anyString(), anyString(), any(), anyInt(),
            any(), any(), any(), any());
        verify(rounds, never()).findByIdForUpdate(anyLong());
    }

    @Test
    void skipsExchangeReadForUnlinkedOrTerminalLegs() {
        var round = round("OPENING", "OPEN", "FAILED", "LONG", null);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        service.reconcile(7L);
        verifyNoInteractions(execution, protections);
    }

    @Test
    void queriesOnlyOneExactSymbolForLinkedCandidates() {
        var round = round("OPEN", "OPEN", "CLOSED", "LONG", 11L);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(execution.requireRuntimeCredential(3L)).thenReturn(new RuntimeCredentialSnapshot(3L, "LIVE", "0", 1L));
        when(execution.queryClosePositionsForRuntime(3L, "BTCUSDT")).thenReturn(List.of());
        service.reconcile(7L);
        verify(execution).queryClosePositionsForRuntime(3L, "BTCUSDT");
        verify(execution, never()).queryPositionsForRuntime(any());
    }

    @Test
    void usesFullAccountWhenCandidateSymbolsDiffer() {
        var btc = round("OPEN", "OPEN", "CLOSED", "LONG", 11L);
        var eth = round("CLOSING", "CLOSING", "CLOSED", "LONG", 21L);
        eth.setId(52L);
        eth.setSymbol("ETHUSDT");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(btc, eth));
        when(execution.requireRuntimeCredential(3L)).thenReturn(new RuntimeCredentialSnapshot(3L, "LIVE", "0", 1L));
        when(execution.queryPositionsForRuntime(3L)).thenReturn(List.of());
        service.reconcile(7L);
        verify(execution).queryPositionsForRuntime(3L);
        verify(execution, never()).queryClosePositionsForRuntime(any(), any());
    }

    @Test
    void rejectsMixedCredentialRoundsBeforeAnyExchangeRead() {
        var valid = round("OPEN", "OPEN", "CLOSED", "LONG", 11L);
        var other = round("OPENING", "NOT_STARTED", "NOT_STARTED", "LONG", null);
        other.setId(52L);
        other.setCredentialId(4L);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(valid, other));
        service.reconcile(7L);
        verifyNoInteractions(execution, protections);
    }

    private void prepare(QuantStrategyHedgeRound round, QuantStrategyPositionState state,
                         List<ExchangeGateway.PositionSnapshot> exchangePositions,
                         BigDecimal confirmedProtectionQuantity) {
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        String legKey = "LONG".equals(round.getLongLegStatus()) && state.getLegKey().equals("LONG")
            ? "LONG" : state.getLegKey();
        when(states.findByInstance(7L, legKey)).thenReturn(state);
        when(states.findByInstanceForUpdate(7L, legKey)).thenReturn(state);
        when(execution.requireRuntimeCredential(3L)).thenReturn(
            new RuntimeCredentialSnapshot(3L, "LIVE", "0", 1L));
        QuantPosition localPosition = position(state.getPositionId(), legKey);
        localPosition.setQuantity(state.getPositionQty());
        when(positions.selectById(state.getPositionId())).thenReturn(localPosition);
        when(positions.update(isNull(), any(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class)))
            .thenReturn(1);
        when(execution.queryClosePositionsForRuntime(3L, "BTCUSDT")).thenReturn(exchangePositions);
        when(protections.recoverConfirmedFillSince(eq(3L), any(QuantPosition.class), eq(state.getOpenedAt()),
            argThat((BigDecimal quantity) -> quantity != null
                && quantity.compareTo(confirmedProtectionQuantity) == 0)))
            .thenReturn(protectionFill(confirmedProtectionQuantity));
        when(executions.findUnresolvedByStrategyInstance(7L)).thenReturn(List.of());
        when(fillAllocations.summarizeHedgePositionCycleFills(3L, 4L, 7L, "BTCUSDT", legKey,
            state.getPositionCycleKey())).thenReturn(java.util.Map.of(
                "invalid_role_count", 0L, "open_qty", state.getInitialPositionQty(),
                "local_close_qty", BigDecimal.ZERO));
        when(rounds.findByIdForUpdate(51L)).thenReturn(round);
    }

    private static QuantStrategyHedgeRound round(String status, String longStatus, String shortStatus,
                                                  String legKey, Long positionId) {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(51L);
        round.setInstanceId(7L);
        round.setCredentialId(3L);
        round.setStrategyId(4L);
        round.setSymbol("BTCUSDT");
        round.setStatus(status);
        round.setLongLegStatus(longStatus);
        round.setShortLegStatus(shortStatus);
        round.setLongPositionId("LONG".equals(legKey) ? positionId : Long.valueOf(12L));
        round.setShortPositionId("SHORT".equals(legKey) ? positionId : Long.valueOf(13L));
        round.setVersion(8);
        return round;
    }

    private static QuantStrategyPositionState state(String status, BigDecimal quantity,
                                                     String pendingAction, String pendingKey) {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        boolean isLong = pendingKey == null || pendingKey.startsWith("long");
        String legKey = isLong ? "LONG" : "SHORT";
        Long positionId = isLong ? 11L : 22L;
        state.setId(61L);
        state.setInstanceId(7L);
        state.setLegKey(legKey);
        state.setDirection(legKey);
        state.setPositionId(positionId);
        state.setPositionCycleKey(isLong ? "long-cycle" : "short-cycle");
        state.setInitialPositionQty(BigDecimal.ONE.max(quantity));
        state.setPositionQty(quantity);
        state.setStatus(status);
        state.setOpenedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(10));
        state.setVersion(3);
        state.setPendingAction(pendingAction);
        state.setPendingIdempotencyKey(pendingKey);
        state.setPendingClientOrderId(pendingKey == null ? null : "local-client");
        return state;
    }

    private static QuantPosition position(Long id, String side) {
        QuantPosition position = new QuantPosition();
        position.setId(id);
        position.setCredentialId(3L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide(side);
        position.setQuantity(BigDecimal.ZERO);
        position.setEntryPrice(new BigDecimal("100"));
        return position;
    }

    private static ExchangeGateway.PositionSnapshot positionSnapshot(String side, BigDecimal quantity) {
        return new ExchangeGateway.PositionSnapshot("BTCUSDT", side, quantity,
            new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO,
            BigDecimal.ZERO, BigDecimal.ZERO, 10, null, null);
    }

    private static ProtectionOrderJournalService.ConfirmedProtectionFill protectionFill(BigDecimal quantity) {
        return new ProtectionOrderJournalService.ConfirmedProtectionFill(
            quantity, new BigDecimal("99"), Instant.now(),
            List.of(901L, 902L));
    }
}
