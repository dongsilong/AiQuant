package org.dromara.quant.execution;

import org.dromara.quant.account.domain.QuantTrade;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.mapper.StrategyFillJournalMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyFillJournalServiceTest {
    @BeforeAll
    static void initializeLambdaMetadata() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, QuantOrder.class);
        TableInfoHelper.initTableInfo(assistant, QuantTrade.class);
    }

    private final StrategyFillJournalMapper journal = mock(StrategyFillJournalMapper.class);
    private final StrategyFillAllocationService allocations = mock(StrategyFillAllocationService.class);
    private final QuantOrderMapper orders = mock(QuantOrderMapper.class);
    private final QuantTradeMapper trades = mock(QuantTradeMapper.class);
    private final StrategyFillJournalService service = new StrategyFillJournalService(journal, allocations, orders, trades);

    private StrategyFillJournalRecord rawRecord(long id, ExchangeGateway.TradeSnapshot fill) {
        var record = new StrategyFillJournalRecord();
        record.setId(id);
        record.setCredentialId(1L);
        record.setSymbol(fill.symbol());
        record.setExchangeTradeId(fill.tradeId());
        record.setExchangeOrderId(fill.orderId());
        record.setSide(fill.side());
        record.setPositionSide(fill.positionSide());
        record.setQuantity(fill.quantity());
        record.setPrice(fill.price());
        record.setCommission(fill.commission());
        record.setCommissionAsset(fill.commissionAsset());
        record.setRealizedPnl(fill.realizedPnl());
        record.setTradeTime(java.time.LocalDateTime.ofInstant(fill.time(), java.time.ZoneOffset.UTC));
        record.setAttributionStatus("WAITING_ORDER");
        return record;
    }

    private ExchangeGateway.TradeSnapshot fill() {
        return new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE, BigDecimal.TEN, null, null, Instant.parse("2026-10-17T00:00:00.123Z"), null, "LONG");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void verifiedExternalManualFillCannotBecomeStrategyAllocationOnReplay(boolean claimed) {
        var fill=fill();
        var raw=rawRecord(77L,fill);raw.setAttributionStatus("EXTERNAL_CLOSE");
        when(journal.selectByKey(1L,"BTCUSDT",101L)).thenReturn(raw);
        when(journal.updateStatus(anyLong(),anyString(),any())).thenReturn(1);
        QuantOrder order=null;
        if(claimed){order=new QuantOrder();order.setStrategyId(9L);order.setStrategyInstanceId(11L);}
        assertEquals(claimed?"CONFLICT":"EXTERNAL_CLOSE",service.attribute(fill,order,1L));
        verifyNoInteractions(allocations);
        verify(journal,times(claimed?1:0)).updateStatus(eq(77L),eq("CONFLICT"),anyString());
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
        verifyNoInteractions(allocations);
    }

    @Test
    void attributeIfPresentCapturesUnseenCompleteTestnetFillsWithoutInventingStrategyOwnership() {
        var completeFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);
        when(journal.insertRaw(any())).thenReturn(1);
        when(journal.updateStatus(anyLong(), anyString(), any())).thenReturn(1);

        assertEquals("WAITING_ORDER", service.attributeIfPresent(completeFill, null, 1L));

        var raw = org.mockito.ArgumentCaptor.forClass(StrategyFillJournalRecord.class);
        verify(journal).insertRaw(raw.capture());
        assertEquals(101L, raw.getValue().getExchangeTradeId());
        assertEquals(202L, raw.getValue().getExchangeOrderId());
        assertEquals("WAITING_ORDER", raw.getValue().getAttributionStatus());
        verify(journal).updateStatus(anyLong(), eq("WAITING_ORDER"), anyString());
        verifyNoInteractions(allocations);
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
    void attributedStatusPersistenceFailureIsNotReclassifiedAsMissingFacts() {
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);
        when(journal.insertRaw(any())).thenReturn(1);
        when(journal.updateStatus(anyLong(), eq("ATTRIBUTED"), isNull())).thenReturn(0);
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);

        var failure = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.attribute(fill(), order, 1L));

        assertEquals("Binance 成交归属处理状态未能持久化", failure.getMessage());
        verify(allocations).allocate(fill(), order, 1L);
        verify(journal).updateStatus(anyLong(), eq("ATTRIBUTED"), isNull());
        verify(journal, never()).updateStatus(anyLong(), eq("PENDING_FACTS"), anyString());
        verify(journal, never()).updateStatus(anyLong(), eq("CONFLICT"), anyString());
    }

    @Test
    void quarantinesProvenStrategyIntentConflictInsteadOfRetryingAsMissingFacts() {
        var stored = rawRecord(77L, fill());
        stored.setAttributionStatus("WAITING_ORDER");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(stored);
        when(journal.updateStatus(77L, "CONFLICT", "strategy order intent mismatch")).thenReturn(1);
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        doThrow(new StrategyFillConflictException("strategy order intent mismatch"))
            .when(allocations).allocate(fill(), order, 1L);

        assertEquals("CONFLICT", service.attribute(fill(), order, 1L));

        verify(journal).updateStatus(77L, "CONFLICT", "strategy order intent mismatch");
        verify(journal, never()).updateStatus(eq(77L), eq("PENDING_FACTS"), anyString());
    }

    @Test
    void exactDuplicateReplayDoesNotRewriteRawFactsOrAcquireLock() {
        var complete = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        var stored = new StrategyFillJournalRecord();
        stored.setId(77L);
        stored.setCredentialId(1L);
        stored.setSymbol("BTCUSDT");
        stored.setExchangeTradeId(101L);
        stored.setExchangeOrderId(202L);
        stored.setSide("BUY");
        stored.setPositionSide("LONG");
        stored.setQuantity(BigDecimal.ONE);
        stored.setPrice(BigDecimal.TEN);
        stored.setCommission(new BigDecimal("0.01"));
        stored.setCommissionAsset("USDT");
        stored.setRealizedPnl(BigDecimal.ZERO);
        stored.setTradeTime(java.time.LocalDateTime.ofInstant(complete.time(), java.time.ZoneOffset.UTC));
        stored.setAttributionStatus("WAITING_ORDER");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(stored);
        when(journal.updateStatus(77L, "WAITING_ORDER", "未找到具有明确策略实例归属的本地订单")).thenReturn(1);

        assertEquals("WAITING_ORDER", service.attribute(complete, null, 1L));

        verify(journal, never()).enrichMissingFacts(any());
        verify(journal, never()).selectByKeyForUpdate(anyLong(), anyString(), anyLong());
        verify(journal, never()).insertRaw(any());
        verifyNoInteractions(allocations);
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
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(stored);
        when(journal.selectByKeyForUpdate(1L, "BTCUSDT", 101L)).thenReturn(stored);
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
    void duplicateInsertRaceEnrichesUnknownFactsFromTheWinningRawRow() {
        var incoming = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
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
        stored.setAttributionStatus("CAPTURED");
        var enriched = new StrategyFillJournalRecord();
        enriched.setId(77L);
        enriched.setCredentialId(1L);
        enriched.setSymbol("BTCUSDT");
        enriched.setExchangeTradeId(101L);
        enriched.setExchangeOrderId(202L);
        enriched.setSide("BUY");
        enriched.setPositionSide("LONG");
        enriched.setQuantity(BigDecimal.ONE);
        enriched.setPrice(BigDecimal.TEN);
        enriched.setCommission(new BigDecimal("0.01"));
        enriched.setCommissionAsset("USDT");
        enriched.setRealizedPnl(BigDecimal.ZERO);
        enriched.setTradeTime(java.time.LocalDateTime.ofInstant(incoming.time(), java.time.ZoneOffset.UTC));
        enriched.setAttributionStatus("CAPTURED");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);
        when(journal.selectByKeyForUpdate(1L, "BTCUSDT", 101L)).thenReturn(stored, enriched);
        when(journal.insertRaw(any())).thenThrow(new DuplicateKeyException("concurrent raw fill insert"));
        when(journal.enrichMissingFacts(any())).thenReturn(1);
        when(journal.updateStatus(77L, "WAITING_ORDER", "未找到具有明确策略实例归属的本地订单")).thenReturn(1);

        String status = service.attribute(incoming, null, 1L);

        assertEquals("WAITING_ORDER", status);
        var facts = org.mockito.ArgumentCaptor.forClass(StrategyFillJournalRecord.class);
        verify(journal).enrichMissingFacts(facts.capture());
        assertEquals(new BigDecimal("0.01"), facts.getValue().getCommission());
        assertEquals("USDT", facts.getValue().getCommissionAsset());
        assertEquals(BigDecimal.ZERO, facts.getValue().getRealizedPnl());
        verify(journal).selectByKey(1L, "BTCUSDT", 101L);
        verify(journal, times(2)).selectByKeyForUpdate(1L, "BTCUSDT", 101L);
        verify(journal, never()).updateStatus(eq(77L), eq("CONFLICT"), anyString());
        verifyNoInteractions(allocations);
    }

    @Test
    void quarantinesConflictWhenGuardedEnrichmentLosesConcurrentUpdateRace() {
        var observed = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, null, null, Instant.parse("2026-10-17T00:00:00.123Z"), null, "LONG");
        var incoming = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        var concurrent = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.02"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        var staleRecord = rawRecord(77L, observed);
        var committedRecord = rawRecord(77L, concurrent);
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(staleRecord);
        when(journal.enrichMissingFacts(any())).thenReturn(0);
        when(journal.selectByKeyForUpdate(1L, "BTCUSDT", 101L)).thenReturn(committedRecord);
        when(journal.updateStatus(eq(77L), eq("CONFLICT"), contains("commission"))).thenReturn(1);

        assertEquals("CONFLICT", service.attribute(incoming, null, 1L));

        verify(journal).enrichMissingFacts(any());
        verify(journal).selectByKeyForUpdate(1L, "BTCUSDT", 101L);
        verify(journal).updateStatus(eq(77L), eq("CONFLICT"), contains("commission"));
        verify(journal, never()).insertRaw(any());
        verifyNoInteractions(allocations);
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
        verify(journal, never()).insertRaw(any());
        verify(journal).updateStatus(eq(77L), eq("CONFLICT"), contains("quantity"));
        verifyNoInteractions(allocations);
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
    void financialFactChangesAreQuarantinedWithoutOverwritingRawCommissionAssetOrPnl() {
        var baseline = new ExchangeGateway.TradeSnapshot("BTCUSDT", 301L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        var storedAsset = rawRecord(77L, baseline);
        var storedPnl = rawRecord(78L, new ExchangeGateway.TradeSnapshot("BTCUSDT", 302L, 202L, "BUY",
            BigDecimal.ONE, BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            baseline.time(), "USDT", "LONG"));
        var storedFee = rawRecord(79L, new ExchangeGateway.TradeSnapshot("BTCUSDT", 303L, 202L, "BUY",
            BigDecimal.ONE, BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            baseline.time(), "USDT", "LONG"));
        when(journal.selectByKey(1L, "BTCUSDT", 301L)).thenReturn(storedAsset);
        when(journal.selectByKey(1L, "BTCUSDT", 302L)).thenReturn(storedPnl);
        when(journal.selectByKey(1L, "BTCUSDT", 303L)).thenReturn(storedFee);
        when(journal.updateStatus(anyLong(), eq("CONFLICT"), anyString())).thenReturn(1);

        var changedAsset = new ExchangeGateway.TradeSnapshot("BTCUSDT", 301L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO, baseline.time(), "BNB", "LONG");
        var changedPnl = new ExchangeGateway.TradeSnapshot("BTCUSDT", 302L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), new BigDecimal("0.25"), baseline.time(), "USDT", "LONG");
        var changedCommission = new ExchangeGateway.TradeSnapshot("BTCUSDT", 303L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.02"), BigDecimal.ZERO, baseline.time(), "USDT", "LONG");

        assertEquals("CONFLICT", service.attribute(changedAsset, null, 1L));
        assertEquals("CONFLICT", service.attribute(changedPnl, null, 1L));
        assertEquals("CONFLICT", service.attribute(changedCommission, null, 1L));

        verify(journal).updateStatus(eq(77L), eq("CONFLICT"), contains("commissionAsset"));
        verify(journal).updateStatus(eq(78L), eq("CONFLICT"), contains("realizedPnl"));
        verify(journal).updateStatus(eq(79L), eq("CONFLICT"), contains("commission"));
        assertEquals("USDT", storedAsset.getCommissionAsset());
        assertEquals(BigDecimal.ZERO, storedAsset.getRealizedPnl());
        assertEquals(new BigDecimal("0.01"), storedFee.getCommission());
        assertEquals("USDT", storedPnl.getCommissionAsset());
        assertEquals(BigDecimal.ZERO, storedPnl.getRealizedPnl());
        verifyNoInteractions(allocations);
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
        when(journal.selectByKeyForUpdate(1L, "BTCUSDT", fill.tradeId())).thenReturn(stored);
        when(journal.updateStatus(77L, "ATTRIBUTED", null)).thenReturn(1);
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        when(orders.selectOne(any())).thenReturn(order);
        var mainTrade = new QuantTrade();
        mainTrade.setId(88L);
        mainTrade.setCredentialId(1L);
        mainTrade.setSymbol("BTCUSDT");
        mainTrade.setExchangeTradeId(fill.tradeId());
        mainTrade.setExchangeOrderId(fill.orderId());
        mainTrade.setSide(fill.side());
        mainTrade.setQuantity(fill.quantity());
        mainTrade.setPrice(fill.price());
        mainTrade.setCommission(fill.commission());
        mainTrade.setCommissionAsset(fill.commissionAsset());
        mainTrade.setRealizedPnl(fill.realizedPnl());
        mainTrade.setTradeTime(java.time.LocalDateTime.ofInstant(fill.time(), java.time.ZoneOffset.UTC));
        when(trades.selectOne(any())).thenReturn(mainTrade);
        when(trades.update(isNull(), any())).thenReturn(1);

        StrategyFillJournalService.RetryResult retryResult = service.retryPendingWithChanges(1L);

        assertEquals(1, retryResult.attributedCount());
        assertEquals(java.util.Set.of("BTCUSDT"), retryResult.dirtySymbols());
        verify(allocations).allocate(fill, order, 1L);
        verify(journal).updateStatus(77L, "ATTRIBUTED", null);
        verify(trades).update(isNull(), any());
    }


    @Test
    void retryDoesNotDirtyProjectionWhenWaitingFillFactsRemainUnchanged() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT");
        var stored = rawRecord(77L, fill);
        stored.setAttributionStatus("WAITING_ORDER");
        when(journal.selectPending(1L, 100)).thenReturn(java.util.List.of(stored));
        when(orders.selectOne(any())).thenReturn(null);
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(stored);
        when(journal.updateStatus(77L, "WAITING_ORDER", "未找到具有明确策略实例归属的本地订单")).thenReturn(1);

        StrategyFillJournalService.RetryResult retryResult = service.retryPendingWithChanges(1L);

        assertEquals(0, retryResult.attributedCount());
        assertEquals(java.util.Set.of(), retryResult.dirtySymbols());
        verify(journal).updateStatus(77L, "WAITING_ORDER", "未找到具有明确策略实例归属的本地订单");
        verifyNoInteractions(allocations, trades);
    }

    @Test
    void retryDoesNotAttributeWhenExactMainLedgerFactConflicts() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:00:00.123Z"), "USDT");
        var stored = rawRecord(77L, fill);
        stored.setAttributionStatus("WAITING_ORDER");
        when(journal.selectPending(1L, 100)).thenReturn(java.util.List.of(stored));
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        when(orders.selectOne(any())).thenReturn(order);
        var mainTrade = new QuantTrade();
        mainTrade.setCredentialId(1L);
        mainTrade.setSymbol("BTCUSDT");
        mainTrade.setExchangeTradeId(101L);
        mainTrade.setExchangeOrderId(202L);
        mainTrade.setSide("BUY");
        mainTrade.setQuantity(BigDecimal.ONE);
        mainTrade.setPrice(new BigDecimal("11"));
        mainTrade.setCommission(new BigDecimal("0.01"));
        mainTrade.setCommissionAsset("USDT");
        mainTrade.setRealizedPnl(BigDecimal.ZERO);
        mainTrade.setTradeTime(stored.getTradeTime());
        when(trades.selectOne(any())).thenReturn(mainTrade);
        when(journal.updateStatus(77L, "CONFLICT", "主成交账本与待归属原始成交事实不一致，禁止补写策略归属")).thenReturn(1);

        assertEquals(0, service.retryPending(1L));

        verify(journal).updateStatus(77L, "CONFLICT", "主成交账本与待归属原始成交事实不一致，禁止补写策略归属");
        verifyNoInteractions(allocations);
        verify(trades, never()).update(any(), any());
    }

    @Test
    void retryAcceptsCasRaceOnlyWhenAnotherWorkerWroteTheSameStrategyOwner() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT");
        var stored = rawRecord(77L, fill);
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        var unownedTrade = mainTradeFor(fill);
        var concurrentlyAttributedTrade = mainTradeFor(fill);
        concurrentlyAttributedTrade.setStrategyId(3L);
        concurrentlyAttributedTrade.setStrategyInstanceId(4L);
        when(journal.selectPending(1L, 100)).thenReturn(java.util.List.of(stored));
        when(orders.selectOne(any())).thenReturn(order);
        when(trades.selectOne(any())).thenReturn(unownedTrade, concurrentlyAttributedTrade);
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(stored);
        when(journal.updateStatus(77L, "ATTRIBUTED", null)).thenReturn(1);
        when(trades.update(isNull(), any())).thenReturn(0);

        assertEquals(1, service.retryPending(1L));

        verify(trades, times(2)).selectOne(any());
        verify(trades, never()).update(any(), any());
        verify(journal).updateStatus(77L, "ATTRIBUTED", null);
    }

    @Test
    void retryFailsClosedWhenCasRaceWritesADifferentStrategyOwner() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT");
        var stored = rawRecord(77L, fill);
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        var unownedTrade = mainTradeFor(fill);
        var conflictingOwner = mainTradeFor(fill);
        conflictingOwner.setStrategyId(9L);
        conflictingOwner.setStrategyInstanceId(10L);
        when(journal.selectPending(1L, 100)).thenReturn(java.util.List.of(stored));
        when(orders.selectOne(any())).thenReturn(order);
        when(trades.selectOne(any())).thenReturn(unownedTrade, conflictingOwner);
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(stored);
        when(journal.updateStatus(77L, "CONFLICT", "主成交账本已有不同或不完整的策略归属，禁止覆盖")).thenReturn(1);

        assertEquals(0, service.retryPending(1L));

        verify(trades, times(2)).selectOne(any());
        verify(trades, never()).update(any(), any());
        verifyNoInteractions(allocations);
        verify(journal).updateStatus(77L, "CONFLICT", "主成交账本已有不同或不完整的策略归属，禁止覆盖");
    }

    @Test
    void attributeWritesMainTradeOwnershipBeforeMarkingRawFillAttributed() {
        var completeFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);
        when(journal.insertRaw(any())).thenReturn(1);
        when(journal.updateStatus(anyLong(), eq("ATTRIBUTED"), isNull())).thenReturn(1);
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        var mainTrade = mainTradeFor(completeFill);
        when(trades.selectOne(any())).thenReturn(mainTrade);
        when(trades.update(isNull(), any())).thenReturn(1);

        assertEquals("ATTRIBUTED", service.attribute(completeFill, order, 1L));

        var orderOfWrites = inOrder(allocations, trades, journal);
        orderOfWrites.verify(allocations).allocate(completeFill, order, 1L);
        orderOfWrites.verify(trades).update(isNull(), any());
        orderOfWrites.verify(journal).updateStatus(anyLong(), eq("ATTRIBUTED"), isNull());
    }

    @Test
    void attributeDoesNotAllocateWhenMainTradeFactsConflictWithRawFill() {
        var completeFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);
        when(journal.insertRaw(any())).thenReturn(1);
        when(journal.updateStatus(anyLong(), eq("CONFLICT"), anyString())).thenReturn(1);
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        var mainTrade = mainTradeFor(completeFill);
        mainTrade.setQuantity(new BigDecimal("2"));
        when(trades.selectOne(any())).thenReturn(mainTrade);

        assertEquals("CONFLICT", service.attribute(completeFill, order, 1L));

        verifyNoInteractions(allocations);
        verify(trades, never()).update(any(), any());
        verify(journal).updateStatus(anyLong(), eq("CONFLICT"), contains("主成交账本"));
    }

    @Test
    void attributeFailsClosedWhenMainTradeOwnershipCasFindsAnotherOwner() {
        var completeFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        when(journal.selectByKey(1L, "BTCUSDT", 101L)).thenReturn(null);
        when(journal.insertRaw(any())).thenReturn(1);
        when(journal.updateStatus(anyLong(), eq("ATTRIBUTED"), isNull())).thenReturn(1);
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        var unownedTrade = mainTradeFor(completeFill);
        var conflictingTrade = mainTradeFor(completeFill);
        conflictingTrade.setStrategyId(9L);
        conflictingTrade.setStrategyInstanceId(10L);
        when(trades.selectOne(any())).thenReturn(unownedTrade, conflictingTrade);
        when(trades.update(isNull(), any())).thenReturn(0);

        var failure = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.attribute(completeFill, order, 1L));

        assertEquals("策略成交分配已写入，但主成交账本归属 CAS 回填失败", failure.getMessage());
        verify(journal, never()).updateStatus(anyLong(), eq("ATTRIBUTED"), isNull());
    }

    private static QuantTrade mainTradeFor(ExchangeGateway.TradeSnapshot fill) {
        var trade = new QuantTrade();
        trade.setCredentialId(1L);
        trade.setSymbol(fill.symbol());
        trade.setExchangeTradeId(fill.tradeId());
        trade.setExchangeOrderId(fill.orderId());
        trade.setSide(fill.side());
        trade.setPositionSide(fill.positionSide());
        trade.setQuantity(fill.quantity());
        trade.setPrice(fill.price());
        trade.setCommission(fill.commission());
        trade.setCommissionAsset(fill.commissionAsset());
        trade.setRealizedPnl(fill.realizedPnl());
        trade.setTradeTime(java.time.LocalDateTime.ofInstant(fill.time(), java.time.ZoneOffset.UTC));
        return trade;
    }

    @Test
    void countsUnresolvedFillsWithinNormalizedAccountSymbolScope() {
        when(journal.countUnresolvedBySymbol(1L, "BTCUSDT")).thenReturn(2L);

        assertEquals(2L, service.countUnresolved(1L, " btcusdt "));

        verify(journal).countUnresolvedBySymbol(1L, "BTCUSDT");
    }

    @Test
    void rejectsUnresolvedFillCountWithoutAccountOrSymbol() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> service.countUnresolved(1L, " "));
        verifyNoInteractions(journal);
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
            org.junit.jupiter.api.Assertions.assertTrue(sql.contains("attribution_status <> 'EXTERNAL_CLOSE'"), sql);
            org.junit.jupiter.api.Assertions.assertTrue(sql.contains("#{status}='ATTRIBUTED' OR attribution_status <> 'ATTRIBUTED'"), sql);
            int pendingFrom = xml.indexOf("selectPending");
            int pendingTo = xml.indexOf("</select>", pendingFrom);
            org.junit.jupiter.api.Assertions.assertTrue(pendingFrom >= 0 && pendingTo > pendingFrom, "selectPending SQL must exist");
            org.junit.jupiter.api.Assertions.assertTrue(xml.substring(pendingFrom, pendingTo).contains("'PENDING_FACTS'"), "recoverable incomplete facts must be retried");

            int lockingReadFrom = xml.indexOf("<select id=\"selectByKeyForUpdate\"");
            int lockingReadTo = xml.indexOf("</select>", lockingReadFrom);
            org.junit.jupiter.api.Assertions.assertTrue(lockingReadFrom >= 0 && lockingReadTo > lockingReadFrom,
                "duplicate-key recovery current read must exist");
            String lockingReadSql = xml.substring(lockingReadFrom, lockingReadTo);
            org.junit.jupiter.api.Assertions.assertTrue(lockingReadSql.contains("credential_id=#{credentialId}"), lockingReadSql);
            org.junit.jupiter.api.Assertions.assertTrue(lockingReadSql.contains("symbol=#{symbol}"), lockingReadSql);
            org.junit.jupiter.api.Assertions.assertTrue(lockingReadSql.contains("exchange_trade_id=#{tradeId}"), lockingReadSql);
            org.junit.jupiter.api.Assertions.assertTrue(lockingReadSql.contains("FOR UPDATE"), lockingReadSql);
        }
    }
}
