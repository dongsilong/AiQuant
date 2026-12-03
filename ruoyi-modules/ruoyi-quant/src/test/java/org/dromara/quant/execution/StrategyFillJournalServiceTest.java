package org.dromara.quant.execution;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.mapper.StrategyFillJournalMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyFillJournalServiceTest {
    private final StrategyFillJournalMapper journal = mock(StrategyFillJournalMapper.class);
    private final StrategyFillAllocationService allocations = mock(StrategyFillAllocationService.class);
    private final QuantOrderMapper orders = mock(QuantOrderMapper.class);
    private final StrategyFillJournalService service = new StrategyFillJournalService(journal, allocations, orders);

    private ExchangeGateway.TradeSnapshot fill() {
        return new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE, BigDecimal.TEN, null, null, Instant.parse("2026-10-17T00:00:00.123Z"), null, "LONG");
    }

    @Test
    void unresolvedQueryAcceptsUnicodeTradingSymbolsAndRejectsInvalidCharacters() {
        when(journal.selectUnresolved(1L, "牛来USDT", 200)).thenReturn(java.util.List.of());

        assertEquals(0, service.unresolved(1L, "牛来USDT", 500).size());
        verify(journal).selectUnresolved(1L, "牛来USDT", 200);
        assertThrows(IllegalArgumentException.class, () -> service.unresolved(1L, "BTC/USDT", 20));
    }

    @Test
    void attributeIfPresentNormalizesUnicodeTradingSymbol() {
        var completeFill = new ExchangeGateway.TradeSnapshot("牛来USDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        when(journal.selectByKey(1L, "牛来USDT", 101L)).thenReturn(null);

        assertNull(service.attributeIfPresent(completeFill, null, 1L));

        verify(journal).selectByKey(1L, "牛来USDT", 101L);
        verify(journal, never()).insertRaw(any());
    }

    @Test
    void liveCaptureOnlyDoesNotTreatTheExpectedAttributionPassAsAnExternalFill() {
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);
        when(journal.insertRaw(any())).thenReturn(1);

        assertEquals("CAPTURED", service.captureOnly(fill(), 1L));

        verify(journal).insertRaw(any());
        verifyNoInteractions(allocations);
    }

    @Test
    void persistsUnattributedRawFillWithoutReplacingUnknownMoneyFieldsWithZero() {
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);
        when(journal.insertRaw(any())).thenReturn(1);
        when(journal.updateStatus(anyLong(), anyString(), any())).thenReturn(1);

        String status = service.attribute(fill(), null, 1L);

        var raw = org.mockito.ArgumentCaptor.forClass(StrategyFillJournalRecord.class);
        verify(journal).insertRaw(raw.capture());
        assertNull(raw.getValue().getCommission());
        assertNull(raw.getValue().getRealizedPnl());
        assertNull(raw.getValue().getCommissionAsset());
        assertEquals("LONG", raw.getValue().getPositionSide());
        assertEquals("WAITING_ORDER", status);
        verify(journal).updateStatus(anyLong(), eq("WAITING_ORDER"), anyString());
        verify(allocations).blockForUnattributedFill(1L, "BTCUSDT", fill().time());
        verify(allocations, never()).allocate(any(), any(), any());
    }

    @Test
    void completeTestnetFillWithoutStrategyOrderWaitsForProtectionChildBinding() {
        var completeFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "SELL", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "BOTH");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);
        when(journal.insertRaw(any())).thenReturn(1);

        assertEquals("CAPTURED", service.attributeCompleteFill(completeFill, null, 1L));

        verify(journal).insertRaw(any());
        verify(allocations, never()).blockForUnattributedFill(anyLong(), anyString(), any());
        verify(allocations, never()).allocate(any(), any(), any());
    }

    @Test
    void existingCapturedTestnetFillAlsoWaitsForProtectionChildBinding() {
        var completeFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "SELL", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "BOTH");
        var existing = new StrategyFillJournalRecord();
        existing.setId(77L);
        existing.setCredentialId(1L);
        existing.setSymbol("BTCUSDT");
        existing.setExchangeTradeId(101L);
        existing.setExchangeOrderId(202L);
        existing.setAttributionStatus("CAPTURED");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(existing);
        when(journal.enrichMissingFacts(any())).thenReturn(1);

        assertEquals("CAPTURED", service.attributeCompleteFill(completeFill, null, 1L));

        verify(journal).enrichMissingFacts(any());
        verify(allocations, never()).blockForUnattributedFill(anyLong(), anyString(), any());
    }

    @Test
    void pendingRetryDefersMissingProtectionChildUntilFinalAttributionPass() {
        var pending = new StrategyFillJournalRecord();
        pending.setId(77L);
        pending.setCredentialId(1L);
        pending.setSymbol("BTCUSDT");
        pending.setExchangeTradeId(101L);
        pending.setExchangeOrderId(202L);
        pending.setSide("SELL");
        pending.setPositionSide("BOTH");
        pending.setQuantity(BigDecimal.ONE);
        pending.setPrice(BigDecimal.TEN);
        pending.setCommission(new BigDecimal("0.01"));
        pending.setCommissionAsset("USDT");
        pending.setRealizedPnl(BigDecimal.ZERO);
        pending.setTradeTime(java.time.LocalDateTime.ofInstant(
            Instant.parse("2026-10-17T00:00:00.123Z"), java.time.ZoneOffset.UTC));
        pending.setAttributionStatus("CAPTURED");
        when(journal.selectPending(1L, 100)).thenReturn(java.util.List.of(pending));
        when(orders.selectList(any())).thenReturn(java.util.List.of());
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(pending);

        assertEquals(0, service.retryPending(1L));

        verify(allocations, never()).blockForUnattributedFill(anyLong(), anyString(), any());
        verify(journal, never()).updateStatus(anyLong(), eq("WAITING_ORDER"), anyString());
    }

    @Test
    void finalPendingRetryBlocksFillStillMissingAnExactOrder() {
        var pending = new StrategyFillJournalRecord();
        pending.setId(77L);
        pending.setCredentialId(1L);
        pending.setSymbol("BTCUSDT");
        pending.setExchangeTradeId(101L);
        pending.setExchangeOrderId(202L);
        pending.setSide("SELL");
        pending.setPositionSide("BOTH");
        pending.setQuantity(BigDecimal.ONE);
        pending.setPrice(BigDecimal.TEN);
        pending.setCommission(new BigDecimal("0.01"));
        pending.setCommissionAsset("USDT");
        pending.setRealizedPnl(BigDecimal.ZERO);
        pending.setTradeTime(java.time.LocalDateTime.ofInstant(
            Instant.parse("2026-10-17T00:00:00.123Z"), java.time.ZoneOffset.UTC));
        pending.setAttributionStatus("CAPTURED");
        when(journal.selectPending(1L, 100)).thenReturn(java.util.List.of(pending));
        when(orders.selectList(any())).thenReturn(java.util.List.of());
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(pending);
        when(journal.updateStatus(77L, "WAITING_ORDER", "未找到具有明确策略实例归属的本地订单")).thenReturn(1);

        assertEquals(0, service.retryPending(1L, true));

        verify(allocations).blockForUnattributedFill(1L, "BTCUSDT", pending.getTradeTime().toInstant(java.time.ZoneOffset.UTC));
        verify(journal).updateStatus(77L, "WAITING_ORDER", "未找到具有明确策略实例归属的本地订单");
    }

    @Test
    void completeTestnetFillProjectsWithoutCreatingRawJournalRow() {
        var completeFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        order.setClientOrderId("client-202");
        order.setSide("BUY");
        order.setPositionSide("LONG");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);

        assertEquals("ATTRIBUTED", service.attributeCompleteFill(completeFill, order, 1L));

        verify(allocations).allocate(completeFill, order, 1L);
        verify(journal, never()).insertRaw(any());
        verify(journal, never()).updateStatus(anyLong(), anyString(), any());
    }

    @Test
    void deferredCompleteTestnetFillIsPersistedForProjectionRetry() {
        var completeFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        var order = strategyOrder("BTCUSDT", 202L);
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null, null);
        when(journal.insertRaw(any())).thenReturn(1);
        when(journal.updateStatus(anyLong(), eq("PENDING_FACTS"), anyString())).thenReturn(1);
        doThrow(new StrategyFillAllocationService.ProjectionPendingException("策略实例历史投影尚未就绪"))
            .when(allocations).allocate(completeFill, order, 1L);

        assertEquals("PENDING_FACTS", service.attributeCompleteFill(completeFill, order, 1L));

        verify(journal).insertRaw(any());
        verify(journal).updateStatus(anyLong(), eq("PENDING_FACTS"), contains("历史投影尚未就绪"));
    }

    @Test
    void completeTestnetFillWithMissingOrderIntentIsPersistedForRetry() {
        var completeFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        var order = strategyOrder("BTCUSDT", 202L);
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null, null);
        when(journal.insertRaw(any())).thenReturn(1);
        when(journal.updateStatus(anyLong(), eq("PENDING_FACTS"), anyString())).thenReturn(1);
        doThrow(new IllegalStateException("成交尚无可用的不可变策略订单意图"))
            .when(allocations).allocate(completeFill, order, 1L);

        assertEquals("PENDING_FACTS", service.attributeCompleteFill(completeFill, order, 1L));

        verify(journal).insertRaw(any());
        verify(journal).updateStatus(anyLong(), eq("PENDING_FACTS"), contains("不可变策略订单意图"));
    }

    @Test
    void attributeIfPresentDoesNotCreateJournalRowsForUnseenCompleteTestnetFills() {
        var completeFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);

        assertNull(service.attributeIfPresent(completeFill, null, 1L));

        verify(journal).selectByKey(1L, "BTCUSDT", 101L);
        verify(journal, never()).insertRaw(any());
        verifyNoInteractions(allocations);
    }

    @Test
    void immutableOrderIdentityConflictIsQuarantinedInsteadOfRetriedForever() {
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);
        when(journal.insertRaw(any())).thenReturn(1);
        when(journal.updateStatus(anyLong(), anyString(), any())).thenReturn(1);
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        doThrow(new StrategyFillAllocationService.ConflictException("成交与不可变策略订单意图冲突"))
            .when(allocations).allocate(any(), eq(order), eq(1L));

        String status = service.attribute(fill(), order, 1L);

        assertEquals("CONFLICT", status);
        verify(journal).updateStatus(anyLong(), eq("CONFLICT"), contains("不可变策略订单意图"));
        verify(journal, never()).updateStatus(anyLong(), eq("PENDING_FACTS"), any());
    }

    @Test
    void keepsRawFactAndMarksMissingAllocationFieldsForRetry() {
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);
        when(journal.insertRaw(any())).thenReturn(1);
        when(journal.updateStatus(anyLong(), anyString(), any())).thenReturn(1);
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        doThrow(new IllegalStateException("Binance 成交手续费、盈亏或买卖方向缺失")).when(allocations).allocate(any(), eq(order), eq(1L));

        String status = service.attribute(fill(), order, 1L);

        assertEquals("PENDING_FACTS", status);
        verify(journal).updateStatus(anyLong(), eq("PENDING_FACTS"), contains("手续费"));
    }

    @Test
    void allocationPersistenceFailurePropagatesInsteadOfBecomingPendingFacts() {
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);
        when(journal.insertRaw(any())).thenReturn(1);
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        doThrow(new StrategyFillAllocationService.PersistenceException("策略成交分账未能持久化"))
            .when(allocations).allocate(any(), eq(order), eq(1L));

        var failure = assertThrows(StrategyFillAllocationService.PersistenceException.class,
            () -> service.attribute(fill(), order, 1L));

        assertEquals("策略成交分账未能持久化", failure.getMessage());
        verify(journal).insertRaw(any());
        verify(journal, never()).updateStatus(anyLong(), eq("PENDING_FACTS"), any());
        verify(journal, never()).updateStatus(anyLong(), eq("ATTRIBUTED"), any());
    }

    @Test
    void laterCompleteReplayEnrichesPreviouslyUnknownMoneyFactsWithoutConflict() {
        var incoming = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "SHORT");
        var stored = new StrategyFillJournalRecord();
        stored.setId(77L);
        stored.setCredentialId(1L);
        stored.setSymbol("BTCUSDT");
        stored.setExchangeTradeId(101L);
        stored.setExchangeOrderId(202L);
        stored.setSide("BUY");
        stored.setQuantity(BigDecimal.ONE);
        stored.setPrice(BigDecimal.TEN);
        stored.setTradeTime(java.time.LocalDateTime.ofInstant(incoming.time(), java.time.ZoneOffset.UTC));
        stored.setAttributionStatus("WAITING_ORDER");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(stored, stored);
        when(journal.enrichMissingFacts(any())).thenReturn(1);
        when(journal.updateStatus(77L, "WAITING_ORDER", "未找到具有明确策略实例归属的本地订单")).thenReturn(1);

        String status = service.attribute(incoming, null, 1L);

        assertEquals("WAITING_ORDER", status);
        var enriched = org.mockito.ArgumentCaptor.forClass(StrategyFillJournalRecord.class);
        verify(journal).enrichMissingFacts(enriched.capture());
        assertEquals(77L, enriched.getValue().getId());
        assertEquals(new BigDecimal("0.01"), enriched.getValue().getCommission());
        assertEquals(BigDecimal.ZERO, enriched.getValue().getRealizedPnl());
        assertEquals("USDT", enriched.getValue().getCommissionAsset());
        assertEquals("SHORT", enriched.getValue().getPositionSide());
        verify(journal, never()).insertRaw(any());
        verify(journal, never()).updateStatus(eq(77L), eq("CONFLICT"), anyString());
    }

    @Test
    void conflictingDuplicateIsQuarantinedWithoutOverwritingFirstRawFact() {
        var stored = new StrategyFillJournalRecord();
        stored.setId(77L);
        stored.setCredentialId(1L);
        stored.setSymbol("BTCUSDT");
        stored.setExchangeTradeId(101L);
        stored.setExchangeOrderId(202L);
        stored.setSide("BUY");
        stored.setQuantity(BigDecimal.ONE);
        stored.setPrice(BigDecimal.TEN);
        stored.setTradeTime(java.time.LocalDateTime.ofInstant(fill().time(), java.time.ZoneOffset.UTC));
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(stored);
        when(journal.updateStatus(anyLong(), anyString(), any())).thenReturn(1);
        var conflict = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", new BigDecimal("2"), BigDecimal.TEN, null, null, fill().time(), null);

        String status = service.attribute(conflict, null, 1L);

        assertEquals("CONFLICT", status);
        assertEquals(BigDecimal.ONE, stored.getQuantity());
        verify(journal, never()).insertRaw(any());
        verify(journal).updateStatus(eq(77L), eq("CONFLICT"), contains("quantity"));
        verifyNoInteractions(allocations);
    }

    @Test
    void retriesOnlyKnownSecondPrecisionTradeTimeConflictAfterRoundingFix() {
        var stored = new StrategyFillJournalRecord();
        stored.setId(77L);
        stored.setCredentialId(1L);
        stored.setSymbol("BTCUSDT");
        stored.setExchangeTradeId(101L);
        stored.setExchangeOrderId(202L);
        stored.setSide("BUY");
        stored.setQuantity(BigDecimal.ONE);
        stored.setPrice(BigDecimal.TEN);
        stored.setTradeTime(java.time.LocalDateTime.ofInstant(fill().time(), java.time.ZoneOffset.UTC));
        stored.setAttributionStatus("CONFLICT");
        stored.setStatusReason("已分配的 Binance 成交归属与新事实冲突 [exchangeTradeId=101, conflictingFields=trade_time]");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(stored);
        when(journal.updateStatus(77L, "ATTRIBUTED", null)).thenReturn(1);
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);

        assertEquals("ATTRIBUTED", service.attribute(fill(), order, 1L));

        verify(allocations).allocate(any(), eq(order), eq(1L));
        verify(journal).updateStatus(77L, "ATTRIBUTED", null);
    }

    @Test
    void unrelatedPersistedConflictRemainsQuarantined() {
        var stored = new StrategyFillJournalRecord();
        stored.setId(77L);
        stored.setAttributionStatus("CONFLICT");
        stored.setStatusReason("同一成交 ID 对应的 Binance 原始成交字段发生冲突; conflictingFields=quantity");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(stored);

        assertEquals("CONFLICT", service.attribute(fill(), order(3L), 1L));

        verifyNoInteractions(allocations);
    }

    private QuantOrder order(Long instanceId) {
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(instanceId);
        return order;
    }

    @Test
    void crossLedgerConflictIsPersistedWithoutRewritingRawExchangeFact() {
        var stored = new StrategyFillJournalRecord();
        stored.setId(77L);
        stored.setCredentialId(1L);
        stored.setSymbol("BTCUSDT");
        stored.setExchangeTradeId(101L);
        stored.setAttributionStatus("ATTRIBUTED");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(stored);
        when(journal.updateStatus(77L, "CONFLICT", "local ledger mismatch")).thenReturn(1);

        service.quarantineConflict(1L, "btcusdt", 101L, "local ledger mismatch");

        assertEquals("CONFLICT", stored.getAttributionStatus());
        verify(journal).updateStatus(77L, "CONFLICT", "local ledger mismatch");
        verify(journal, never()).insertRaw(any());
    }

    @Test
    void retriesPersistedFillAfterExactStrategyOrderBecomesAvailable() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE, BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT");
        var stored = new StrategyFillJournalRecord();
        stored.setId(77L);
        stored.setCredentialId(1L);
        stored.setSymbol("BTCUSDT");
        stored.setExchangeTradeId(fill.tradeId());
        stored.setExchangeOrderId(fill.orderId());
        stored.setSide(fill.side());
        stored.setQuantity(fill.quantity());
        stored.setPrice(fill.price());
        stored.setCommission(fill.commission());
        stored.setCommissionAsset(fill.commissionAsset());
        stored.setRealizedPnl(fill.realizedPnl());
        stored.setTradeTime(java.time.LocalDateTime.ofInstant(fill.time(), java.time.ZoneOffset.UTC));
        stored.setAttributionStatus("WAITING_ORDER");
        when(journal.selectPending(1L, 100)).thenReturn(java.util.List.of(stored));
        when(journal.selectByKey(1L, "BTCUSDT", fill.tradeId())).thenReturn(stored);
        when(journal.updateStatus(77L, "ATTRIBUTED", null)).thenReturn(1);
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        when(orders.selectList(any())).thenReturn(java.util.List.of(order));

        assertEquals(1, service.retryPending(1L));

        verify(allocations).allocate(fill, order, 1L);
        verify(orders).selectList(any());
        verify(orders, never()).selectOne(any());
        verify(journal).updateStatus(77L, "ATTRIBUTED", null);
    }

    @Test
    void retriesMultipleFillsWithOneExactBatchOrderLookup() {
        var firstFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:00:00.123Z"), "USDT");
        var secondFill = new ExchangeGateway.TradeSnapshot("ETHUSDT", 102L, 203L, "SELL", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:01:00.123Z"), "USDT");
        var firstRecord = pendingRecord(firstFill, 77L);
        var secondRecord = pendingRecord(secondFill, 78L);
        when(journal.selectPending(1L, 100)).thenReturn(java.util.List.of(firstRecord, secondRecord));
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(firstRecord);
        when(journal.selectByKey(1L, "ETHUSDT", 102L)).thenReturn(secondRecord);
        when(journal.updateStatus(anyLong(), eq("ATTRIBUTED"), isNull())).thenReturn(1);

        var firstOrder = strategyOrder("BTCUSDT", 202L);
        var secondOrder = strategyOrder("ETHUSDT", 203L);
        when(orders.selectList(any())).thenReturn(java.util.List.of(firstOrder, secondOrder));

        assertEquals(2, service.retryPending(1L));

        verify(orders, times(1)).selectList(any());
        verify(orders, never()).selectOne(any());
        verify(allocations).allocate(firstFill, firstOrder, 1L);
        verify(allocations).allocate(secondFill, secondOrder, 1L);
    }

    private static StrategyFillJournalRecord pendingRecord(ExchangeGateway.TradeSnapshot fill, Long id) {
        var record = new StrategyFillJournalRecord();
        record.setId(id);
        record.setCredentialId(1L);
        record.setSymbol(fill.symbol());
        record.setExchangeTradeId(fill.tradeId());
        record.setExchangeOrderId(fill.orderId());
        record.setSide(fill.side());
        record.setQuantity(fill.quantity());
        record.setPrice(fill.price());
        record.setCommission(fill.commission());
        record.setCommissionAsset(fill.commissionAsset());
        record.setRealizedPnl(fill.realizedPnl());
        record.setTradeTime(java.time.LocalDateTime.ofInstant(fill.time(), java.time.ZoneOffset.UTC));
        record.setAttributionStatus("WAITING_ORDER");
        return record;
    }

    private static QuantOrder strategyOrder(String symbol, Long exchangeOrderId) {
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol(symbol);
        order.setExchangeOrderId(exchangeOrderId);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        return order;
    }

    @Test
    void fillJournalSqlPreventsStaleWorkersFromRegressingAttributedOrConflictStates() throws Exception {
        try (var stream = getClass().getClassLoader().getResourceAsStream("mapper/quant/StrategyFillJournalMapper.xml")) {
            org.junit.jupiter.api.Assertions.assertNotNull(stream, "fill journal mapper XML must be available");
            String xml = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String start = "<update id=" + "\"updateStatus\"";
            int from = xml.indexOf(start);
            int to = xml.indexOf("</update>", from);
            org.junit.jupiter.api.Assertions.assertTrue(from >= 0 && to > from, "updateStatus SQL must exist");
            String sql = xml.substring(from, to);
            org.junit.jupiter.api.Assertions.assertTrue(sql.contains("#{status}='CONFLICT'"), sql);
            org.junit.jupiter.api.Assertions.assertTrue(sql.contains("attribution_status <> 'CONFLICT'"), sql);
            org.junit.jupiter.api.Assertions.assertTrue(sql.contains("#{status}='ATTRIBUTED' OR attribution_status <> 'ATTRIBUTED'"), sql);
            int pendingFrom = xml.indexOf("selectPending");
            int pendingTo = xml.indexOf("</select>", pendingFrom);
            org.junit.jupiter.api.Assertions.assertTrue(pendingFrom >= 0 && pendingTo > pendingFrom, "selectPending SQL must exist");
            org.junit.jupiter.api.Assertions.assertTrue(xml.substring(pendingFrom, pendingTo).contains("'PENDING_FACTS'"), "recoverable incomplete facts must be retried");
            org.junit.jupiter.api.Assertions.assertTrue(xml.substring(pendingFrom, pendingTo).contains("COALESCE(last_attempt_at, created_at)"),
                "never-attempted fills must be ordered by capture time to avoid starving older retries");
        }
    }
}
