package org.dromara.quant.reconcile;

import org.dromara.quant.account.mapper.QuantAccountSnapshotMapper;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.account.mapper.TradeHistoryMapper;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.AccountPositionSnapshotQuery;
import org.dromara.quant.execution.StrictBinanceTradeCollector;
import org.dromara.quant.execution.StrictBinanceIncomeCollector;
import org.dromara.quant.execution.StrategyFillJournalService;
import org.dromara.quant.finance.mapper.QuantFinancialEventMapper;
import org.dromara.quant.finance.domain.QuantFinancialEvent;
import org.dromara.quant.finance.domain.vo.QuantFinancialEventVo;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.dromara.quant.reconcile.mapper.QuantReconcileRecordMapper;
import org.dromara.quant.reconcile.mapper.StrategyFillSyncCursorMapper;
import org.dromara.quant.reconcile.mapper.TradeLedgerRecoveryMapper;
import org.dromara.quant.reconcile.mapper.FinancialEventSyncCursorMapper;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * No network call may run in the transaction that persists a complete exchange snapshot.
 * Missing local position data must NEVER trigger Binance cancelProtectionOrder.
 */
@Tag("dev")
class TradingReconciliationTransactionTest {
    private final ExchangeGateway gateway = mock(ExchangeGateway.class);
    private final QuantAccountSnapshotMapper accounts = mock(QuantAccountSnapshotMapper.class);
    private final QuantPositionMapper positions = mock(QuantPositionMapper.class);
    private final QuantOrderMapper orders = mock(QuantOrderMapper.class);
    private final QuantTradeMapper trades = mock(QuantTradeMapper.class);
    private final TradeHistoryMapper tradeHistory = mock(TradeHistoryMapper.class);
    private final QuantProtectionOrderMapper protection = mock(QuantProtectionOrderMapper.class);
    private final QuantFinancialEventMapper finance = mock(QuantFinancialEventMapper.class);
    private final QuantReconcileRecordMapper records = mock(QuantReconcileRecordMapper.class);
    private final ReconciliationFailureRecorder errors = mock(ReconciliationFailureRecorder.class);
    private final StrategyPositionStateService state = mock(StrategyPositionStateService.class);
    private final StrategyFillJournalService fillJournal = mock(StrategyFillJournalService.class);
    private final StrategyFillSyncCursorMapper fillCursors = mock(StrategyFillSyncCursorMapper.class);
    private final TradeLedgerRecoveryMapper tradeLedgerRecovery = mock(TradeLedgerRecoveryMapper.class);
    private final TradeHistoryCollectionLeaseService historyLeases = mock(TradeHistoryCollectionLeaseService.class);
    private final TradeHistoryCollectionLeaseService.Lease historyLease = mock(TradeHistoryCollectionLeaseService.Lease.class);
    private final StrategyFillSyncCursorService fillCursorService = mock(StrategyFillSyncCursorService.class);
    private final FinancialEventSyncCursorMapper incomeCursors = mock(FinancialEventSyncCursorMapper.class);
    private final FinancialEventSyncCursorService incomeCursorService = mock(FinancialEventSyncCursorService.class);
    private final org.dromara.quant.execution.TradeCycleProjectionService tradeCycleProjection =
        mock(org.dromara.quant.execution.TradeCycleProjectionService.class);

    @BeforeEach
    void stubFillJournalRetry() {
        when(fillJournal.retryPendingWithChanges(anyLong())).thenReturn(new StrategyFillJournalService.RetryResult(0, Set.of()));
    }

    private TradingReconciliationService service() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:reconciliation_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var reconciliation = new TradingReconciliationService(gateway, new AccountPositionSnapshotQuery(gateway), accounts, positions, orders, trades, protection, finance,
            records, errors, state, new DataSourceTransactionManager(source), new StrictBinanceTradeCollector(gateway),
            new StrictBinanceIncomeCollector(gateway), fillJournal,
            fillCursors, fillCursorService, incomeCursors, incomeCursorService, tradeLedgerRecovery, historyLeases);
        when(historyLeases.acquire(anyLong(), anyString())).thenReturn(historyLease);
        var liveLease = mock(LiveUserStreamLeaseService.class);
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive(), "LIVE lease row must be locked inside the position write transaction");
            return null;
        }).when(liveLease).lockCurrentEpoch(1L);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "liveUserStreamLeaseService", liveLease);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "tradeHistoryMapper", tradeHistory);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "tradeCycleProjectionService", tradeCycleProjection);
        return reconciliation;
    }

    private QuantCredential credential() {
        var value = new QuantCredential();
        value.setId(1L);
        value.setApiKey("test-key");
        value.setSecretKey("test-secret");
        value.setRunMode("LIVE");
        return value;
    }

    private void stubCommonFacts() {
        when(gateway.queryAccountForOpeningProtection(any())).thenCallRealMethod();
        when(gateway.queryPositionsForOpeningProtection(any())).thenCallRealMethod();
        when(gateway.queryAccountForPosition(any())).thenAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "Binance called inside DB transaction");
            return new ExchangeGateway.AccountSnapshot(BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO);
        });
        when(gateway.queryPositions(any(), isNull())).thenAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return List.of();
        });
        when(gateway.queryOrders(any(), isNull())).thenReturn(List.of());
        when(gateway.queryOrderHistory(any(), isNull(), any(), anyLong())).thenReturn(List.of());
        when(gateway.queryIncomeHistory(any(), isNull(), isNull(), any(), anyLong())).thenReturn(List.of());
        when(orders.insert(any(org.dromara.quant.order.domain.QuantOrder.class))).thenReturn(1);
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive(), "DB write not inside short transaction");
            return 1;
        }).when(accounts).insert(any(org.dromara.quant.account.domain.QuantAccountSnapshot.class));
    }


    @Test
    void testnetPositionSnapshotDoesNotRequireLiveStreamLease() {
        TradingReconciliationService reconciliation = service();
        try {
            var testnet = credential();
            testnet.setRunMode("TESTNET");
            assertDoesNotThrow(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                reconciliation, "lockLivePositionWriter", testnet));
            var lease = (LiveUserStreamLeaseService) org.springframework.test.util.ReflectionTestUtils.getField(
                reconciliation, "liveUserStreamLeaseService");
            verifyNoInteractions(lease);
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void olderFullSnapshotIsClassifiedAsSupersededWhenNewerSymbolSnapshotWonFence() {
        TradingReconciliationService reconciliation = service();
        try {
            var capacity = mock(org.dromara.quant.risk.mapper.OpenCapacityMapper.class);
            var fence = mock(org.dromara.quant.reconcile.mapper.LivePositionSnapshotFenceMapper.class);
            when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
            var fetchStartedAt = java.time.LocalDateTime.now().minusSeconds(1);
            when(fence.lockAndRead(1L)).thenReturn(fetchStartedAt.plusNanos(1));
            org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "openCapacityMapper", capacity);
            org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "snapshotFence", fence);

            assertThrows(TradingReconciliationService.SnapshotSupersededException.class, () ->
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(reconciliation, "commitPositionSnapshot",
                    credential(), new ExchangeGateway.AccountSnapshot(BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO),
                    List.of(), fetchStartedAt, 0L, 0L, "test"));

            verifyNoInteractions(accounts);
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void displaySnapshotIsLocalOnlyAndUnavailableAfterInvalidationOrCredentialChange() {
        stubCommonFacts();
        var reconciliation = service();
        var value = credential(); value.setStatus("0"); value.setRunMode("TESTNET"); value.setCredentialRuntimeVersion(1L);
        try {
            assertTrue(reconciliation.cachedAccountDisplay(value).isEmpty());
            reconciliation.refreshPositionsOnly(value);
            var cached = reconciliation.cachedAccountDisplay(value).orElseThrow();
            assertTrue(cached.positions().isEmpty());
            assertEquals(BigDecimal.TEN, cached.account().walletBalance());
            assertNotNull(cached.verifiedAt());
            var rotated = credential(); rotated.setStatus("0"); rotated.setRunMode("TESTNET"); rotated.setCredentialRuntimeVersion(2L);
            assertTrue(reconciliation.cachedAccountDisplay(rotated).isEmpty());
            reconciliation.invalidateRuntimePositionSnapshot(1L);
            assertTrue(reconciliation.cachedAccountDisplay(value).isEmpty());
            verify(gateway).queryPositions(any(), isNull());
            verify(gateway).queryAccountForPosition(any());
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @Test
    void routineSnapshotReadsBalanceAndPositionConcurrentlyButCommitsBothTogether() throws Exception {
        stubCommonFacts();
        var reconciliation = service();
        var both = new java.util.concurrent.CountDownLatch(2);
        when(gateway.queryAccountForPosition(any())).thenAnswer(inv -> {
            both.countDown(); assertTrue(both.await(3, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return new ExchangeGateway.AccountSnapshot(BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO);
        });
        when(gateway.queryPositions(any(), isNull())).thenAnswer(inv -> {
            both.countDown(); assertTrue(both.await(3, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive()); return List.of();
        });
        try {
            reconciliation.refreshPositionsOnly(credential());
            verify(accounts).insert(any(org.dromara.quant.account.domain.QuantAccountSnapshot.class));
            verify(gateway).queryAccountForPosition(any());
            verify(gateway).queryPositions(any(), isNull());
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @Test
    void rotatedCredentialVersionInvalidatesCachedSnapshotAndFencesOldCommit() {
        stubCommonFacts();
        var reconciliation = service();
        var capacity = mock(org.dromara.quant.risk.mapper.OpenCapacityMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "openCapacityMapper", capacity);
        var old = credential(); old.setCredentialRuntimeVersion(1L);
        var changed = credential(); changed.setCredentialRuntimeVersion(2L);
        when(capacity.lockCredentialRuntimeVersion(1L)).thenReturn(1L, 2L, 2L);
        try {
            reconciliation.refreshPositionsOnly(old);
            reconciliation.runtimePositionSnapshot(changed);
            verify(gateway, times(2)).queryPositions(any(), isNull());
            verify(accounts, times(2)).insert(any(org.dromara.quant.account.domain.QuantAccountSnapshot.class));
            var stale = assertThrows(TradingReconciliationService.SnapshotSupersededException.class,
                () -> reconciliation.refreshPositionsForOpenRecovery(old));
            assertTrue(stale.credentialObsolete());
            verify(gateway, times(3)).queryPositions(any(), isNull());
            assertTrue(((java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(reconciliation, "positionRetryTasks")).isEmpty());
            verify(accounts, times(2)).insert(any(org.dromara.quant.account.domain.QuantAccountSnapshot.class));
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @Test
    void routineSnapshotNeverCommitsIfSecondReadFails() {
        stubCommonFacts();
        var reconciliation = service();
        when(gateway.queryPositions(any(), isNull())).thenThrow(new IllegalStateException("position read failed"));
        try {
            assertThrows(IllegalStateException.class, () -> reconciliation.refreshPositionsOnly(credential()));
            verifyNoInteractions(accounts, positions);
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @Test
    void deferredPositionSnapshotSchedulesOneCoalescedReadOnlyRetry() {
        TradingReconciliationService reconciliation = service();
        try {
            when(gateway.queryAccountForPosition(any())).thenThrow(new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException(60_000L));

            assertThrows(org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException.class,
                () -> reconciliation.refreshPositionsOnly(credential()));

            @SuppressWarnings("unchecked")
            java.util.Map<Long, java.util.concurrent.ScheduledFuture<?>> retries =
                (java.util.Map<Long, java.util.concurrent.ScheduledFuture<?>>)
                    org.springframework.test.util.ReflectionTestUtils.getField(reconciliation, "positionRetryTasks");
            assertNotNull(retries);
            assertTrue(retries.containsKey(1L));
            assertEquals(1, retries.size());
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"FLAT", "OTHER_SYMBOL", "SAME_LONG", "SAME_SHORT", "STALE_WATERMARK", "STALE_GENERATION", "LIVE", "CANDIDATE_DRIFT", "MAPPER_FAIL", "PRIVATE_EVENT", "DISCONNECTED", "CACHED_SNAPSHOT"})
    void periodicTestnetAccountReconciliationReleasesFullyClosedHedgeCapacityWithoutEntryOrExtraRest(String scenario) {
        stubCommonFacts();
        var reconciliation = service();
        var credential = credential();
        credential.setStatus("0");
        credential.setRunMode("LIVE".equals(scenario) ? "LIVE" : "TESTNET");
        credential.setCredentialRuntimeVersion(1L);
        var capacity = mock(org.dromara.quant.risk.mapper.OpenCapacityMapper.class);
        var fence = mock(org.dromara.quant.reconcile.mapper.LivePositionSnapshotFenceMapper.class);
        var watermark = new java.util.concurrent.atomic.AtomicReference<java.time.LocalDateTime>();
        var privateFence = new TestnetOpeningReadFence();
        privateFence.connection(1L, !"DISCONNECTED".equals(scenario));
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "testnetOpeningReadFence", privateFence);
        when(capacity.lockCredentialRuntimeVersion(1L)).thenReturn(1L);
        when(fence.lockAndRead(1L)).thenAnswer(call -> "STALE_WATERMARK".equals(scenario) && watermark.get() != null ? watermark.get().plusSeconds(1) : watermark.get());
        when(fence.advance(eq(1L), any())).thenAnswer(call -> {
            java.time.LocalDateTime start = call.getArgument(1);
            watermark.set(start.truncatedTo(java.time.temporal.ChronoUnit.MICROS));
            return 1;
        });
        var longSlot = java.util.Map.<String,Object>of("idempotency_key", "closed-long", "symbol", "ENAUSDT");
        var shortSlot = java.util.Map.<String,Object>of("idempotency_key", "closed-short", "symbol", "ENAUSDT");
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        when(capacity.closedTestnetHedgeCapacitySlots(1L)).thenAnswer(call -> {
            if ("MAPPER_FAIL".equals(scenario)) throw new IllegalStateException("test failure");
            if ("STALE_GENERATION".equals(scenario)) reconciliation.invalidateRuntimePositionSnapshot(1L);
            if ("PRIVATE_EVENT".equals(scenario)) privateFence.changed(1L);
            if ("CANDIDATE_DRIFT".equals(scenario) && reads.incrementAndGet()>1) return List.of(longSlot,
                java.util.Map.<String,Object>of("idempotency_key", "unexpected", "symbol", "ENAUSDT"));
            return List.of(longSlot, shortSlot);
        });
        when(capacity.release(eq(1L), anyString())).thenReturn(1);
        if (scenario.startsWith("SAME_") || "OTHER_SYMBOL".equals(scenario)) {
            boolean shortLeg = "SAME_SHORT".equals(scenario);
            var position = new ExchangeGateway.PositionSnapshot("OTHER_SYMBOL".equals(scenario) ? "BTCUSDT" : "ENAUSDT",
                shortLeg ? "SHORT" : "LONG", shortLeg ? BigDecimal.ONE.negate() : BigDecimal.ONE, BigDecimal.TEN,
                BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null, java.time.Instant.now());
            when(gateway.queryPositions(any(),isNull())).thenReturn(List.of(position));
        }
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "openCapacityMapper", capacity);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "snapshotFence", fence);
        try {
            if ("CACHED_SNAPSHOT".equals(scenario)) reconciliation.refreshPositionsOnly(credential);
            reconciliation.reconcileCredential(credential, 24);
            if ("FLAT".equals(scenario) || "OTHER_SYMBOL".equals(scenario)) {
                verify(capacity).release(1L, "closed-long");
                verify(capacity).release(1L, "closed-short");
            } else if ("CANDIDATE_DRIFT".equals(scenario)) {
                verify(capacity).release(1L, "closed-long");
                verify(capacity, never()).release(1L, "closed-short");
                verify(capacity, never()).release(1L, "unexpected");
            } else verify(capacity, never()).release(eq(1L), anyString());
            if (List.of("LIVE", "DISCONNECTED", "CACHED_SNAPSHOT").contains(scenario)) verify(capacity, never()).closedTestnetHedgeCapacitySlots(anyLong());
            verify(gateway, times(1)).queryPositions(any(), isNull());
            verify(gateway, never()).placeOrder(any());
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void incomeHistoryBackfillAdvancesAtMostSixDaysPerReconciliation() {
        stubCommonFacts();
        TradingReconciliationService reconciliation = service();
        try {
            reconciliation.reconcileCredential(credential(), 24);

            var range = org.mockito.ArgumentCaptor.forClass(ExchangeGateway.TimeRange.class);
            verify(gateway).queryIncomeHistory(any(), isNull(), isNull(), range.capture(), anyLong());
            assertEquals(java.time.Duration.ofDays(6),
                java.time.Duration.between(range.getValue().from(), range.getValue().to()));

            var cursor = org.mockito.ArgumentCaptor.forClass(java.time.LocalDateTime.class);
            verify(incomeCursorService).advance(eq(1L), cursor.capture());
            assertEquals(range.getValue().to().toEpochMilli(), cursor.getValue().toInstant(java.time.ZoneOffset.UTC).toEpochMilli());
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void completeIncomeHistoryAdvancesItsCursorInsideThePersistenceTransaction() {
        stubCommonFacts();
        when(fillJournal.retryPendingWithChanges(1L)).thenReturn(
            new StrategyFillJournalService.RetryResult(1, Set.of("ETHUSDT")));
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive(), "income watermark must share the financial-event transaction");
            return null;
        }).when(incomeCursorService).advance(eq(1L), any(java.time.LocalDateTime.class));
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive(),
                "retry dirty marker must share the fill-attribution transaction");
            return null;
        }).when(tradeCycleProjection).markDirty(1L, "ETHUSDT");
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(),
                "projection must run after the retry transaction commits");
            return null;
        }).when(tradeCycleProjection).projectNow(1L, "ETHUSDT");

        service().reconcileCredential(credential(), 24);

        verify(incomeCursorService).advance(eq(1L), any(java.time.LocalDateTime.class));
        verify(tradeCycleProjection).markDirty(1L, "ETHUSDT");
        verify(tradeCycleProjection).projectNow(1L, "ETHUSDT");
    }

    @Test
    void financialEventInsertCommitsBeforeIncomeCursorAdvancesAndLeavesUnknownStrategyAttributionNull() {
        stubCommonFacts();
        Instant eventTime = Instant.now().minusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        when(incomeCursors.selectLastCompleteTo(1L)).thenReturn(
            java.time.LocalDateTime.ofInstant(eventTime.minusSeconds(7200), java.time.ZoneOffset.UTC));
        var income = new ExchangeGateway.IncomeSnapshot("BTCUSDT", "FUNDING_FEE",
            new BigDecimal("-0.125"), "USDT", 8801L, "funding", eventTime);
        when(gateway.queryIncomeHistory(any(), isNull(), isNull(), any(), anyLong())).thenReturn(List.of(income));
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1;
        }).when(finance).insert(any(QuantFinancialEvent.class));
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return null;
        }).when(incomeCursorService).advance(eq(1L), any(java.time.LocalDateTime.class));

        service().reconcileCredential(credential(), 24);

        var event = org.mockito.ArgumentCaptor.forClass(QuantFinancialEvent.class);
        var sequence = inOrder(finance, incomeCursorService);
        sequence.verify(finance).insert(event.capture());
        sequence.verify(finance).backfillStrategyAttributionFromExactTrades(1L);
        sequence.verify(incomeCursorService).advance(eq(1L), any(java.time.LocalDateTime.class));
        assertEquals(1L, event.getValue().getCredentialId());
        assertEquals("BTCUSDT", event.getValue().getSymbol());
        assertEquals("FUNDING_FEE", event.getValue().getEventType());
        assertEquals(0, new BigDecimal("-0.125").compareTo(event.getValue().getAmount()));
        assertEquals("USDT", event.getValue().getAsset());
        assertEquals(8801L, event.getValue().getExchangeTransactionId());
        assertNull(event.getValue().getExchangeTradeId());
        assertEquals(StrictBinanceIncomeCollector.identityKey(income), event.getValue().getEventIdentityKey());
        assertNull(event.getValue().getStrategyId());
        assertNull(event.getValue().getStrategyInstanceId());
    }

    @Test
    void financialEventUsesOnlyExactBinanceTradeIdForStrategyAttribution() {
        stubCommonFacts();
        Instant eventTime = Instant.now().minusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        when(incomeCursors.selectLastCompleteTo(1L)).thenReturn(
            java.time.LocalDateTime.ofInstant(eventTime.minusSeconds(7200), java.time.ZoneOffset.UTC));
        var income = new ExchangeGateway.IncomeSnapshot("BTCUSDT", "COMMISSION",
            new BigDecimal("-0.025"), "USDT", 8805L, "commission", eventTime, 12345L);
        when(gateway.queryIncomeHistory(any(), isNull(), isNull(), any(), anyLong())).thenReturn(List.of(income));
        var sourceTrade = new org.dromara.quant.account.domain.QuantTrade();
        sourceTrade.setCredentialId(1L);
        sourceTrade.setSymbol("BTCUSDT");
        sourceTrade.setExchangeTradeId(12345L);
        sourceTrade.setStrategyId(30L);
        sourceTrade.setStrategyInstanceId(40L);
        when(trades.selectOne(any())).thenReturn(sourceTrade);
        when(finance.selectVoOne(any())).thenReturn(null);
        when(finance.insert(any(QuantFinancialEvent.class))).thenReturn(1);

        service().reconcileCredential(credential(), 24);

        var event = org.mockito.ArgumentCaptor.forClass(QuantFinancialEvent.class);
        verify(finance).insert(event.capture());
        assertEquals(12345L, event.getValue().getExchangeTradeId());
        assertEquals(30L, event.getValue().getStrategyId());
        assertEquals(40L, event.getValue().getStrategyInstanceId());
        verify(trades).selectOne(any());
    }

    @Test
    void financialEventDoesNotOverwriteConflictingExactTradeAttribution() {
        stubCommonFacts();
        Instant eventTime = Instant.now().minusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        when(incomeCursors.selectLastCompleteTo(1L)).thenReturn(
            java.time.LocalDateTime.ofInstant(eventTime.minusSeconds(7200), java.time.ZoneOffset.UTC));
        var income = new ExchangeGateway.IncomeSnapshot("BTCUSDT", "COMMISSION",
            new BigDecimal("-0.025"), "USDT", 8806L, "commission", eventTime, 12346L);
        when(gateway.queryIncomeHistory(any(), isNull(), isNull(), any(), anyLong())).thenReturn(List.of(income));
        var sourceTrade = new org.dromara.quant.account.domain.QuantTrade();
        sourceTrade.setCredentialId(1L);
        sourceTrade.setSymbol("BTCUSDT");
        sourceTrade.setExchangeTradeId(12346L);
        sourceTrade.setStrategyId(30L);
        sourceTrade.setStrategyInstanceId(40L);
        when(trades.selectOne(any())).thenReturn(sourceTrade);
        var existing = new QuantFinancialEventVo();
        existing.setId(100L);
        existing.setCredentialId(1L);
        existing.setSymbol("BTCUSDT");
        existing.setEventType("COMMISSION");
        existing.setAmount(new BigDecimal("-0.025"));
        existing.setAsset("USDT");
        existing.setExchangeTransactionId(8806L);
        existing.setExchangeTradeId(12346L);
        existing.setInfo("commission");
        existing.setEventTime(java.time.LocalDateTime.ofInstant(eventTime, java.time.ZoneOffset.UTC));
        existing.setStrategyId(99L);
        existing.setStrategyInstanceId(40L);
        when(finance.selectVoOne(any())).thenReturn(existing);

        assertDoesNotThrow(() -> service().reconcileCredential(credential(), 24));

        var reconcile = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.reconcile.domain.QuantReconcileRecord.class);
        verify(records).insert(reconcile.capture());
        assertEquals("DEGRADED", reconcile.getValue().getResult());
        assertTrue(reconcile.getValue().getDetailJson().contains("\"financialLedgerConflict\":true"));
        verify(finance, never()).updateById(any(QuantFinancialEvent.class));
        verify(incomeCursorService, never()).advance(eq(1L), any(java.time.LocalDateTime.class));
    }

    @Test
    void incomeHistoryBootstrapUsesBinanceThreeMonthRetentionAndKeepsStoredCursor() {
        Instant now = Instant.parse("2026-12-08T00:00:00Z");
        assertEquals(now.atZone(java.time.ZoneOffset.UTC).minusMonths(3).toInstant(),
            TradingReconciliationService.initialRetainedHistoryStart(now, null));

        java.time.LocalDateTime cursor = java.time.LocalDateTime.parse("2026-11-01T12:34:56");
        assertEquals(cursor.toInstant(java.time.ZoneOffset.UTC),
            TradingReconciliationService.initialRetainedHistoryStart(now, cursor));

        Instant retentionStart = now.atZone(java.time.ZoneOffset.UTC).minusMonths(3).toInstant();
        assertFalse(TradingReconciliationService.incomeHistoryCursorOutOfRetention(now, null));
        assertFalse(TradingReconciliationService.incomeHistoryCursorOutOfRetention(now,
            java.time.LocalDateTime.ofInstant(retentionStart, java.time.ZoneOffset.UTC)));
        assertTrue(TradingReconciliationService.incomeHistoryCursorOutOfRetention(now,
            java.time.LocalDateTime.ofInstant(retentionStart.minusMillis(1), java.time.ZoneOffset.UTC)));
    }

    @Test
    void incomeCursorOlderThanExchangeRetentionIsNotQueriedOrAdvanced() {
        stubCommonFacts();
        var cursor = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMonths(4).withNano(0);
        when(incomeCursors.selectLastCompleteTo(1L)).thenReturn(cursor);

        TradingReconciliationService reconciliation = service();
        try {
            reconciliation.reconcileCredential(credential(), 24);

            verify(gateway, never()).queryIncomeHistory(any(), isNull(), isNull(), any(), anyLong());
            verify(incomeCursorService, never()).advance(eq(1L), any(java.time.LocalDateTime.class));
            verify(finance).backfillStrategyAttributionFromExactTrades(1L);

            var record = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.reconcile.domain.QuantReconcileRecord.class);
            verify(records).insert(record.capture());
            assertEquals("DEGRADED", record.getValue().getResult());
            assertTrue(record.getValue().getDetailJson().contains("\"incomeHistoryUnavailable\":true"));
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void sameTransactionIdAcrossIncomeTypesPersistsAsSeparateFinancialEvents() {
        stubCommonFacts();
        Instant eventTime = Instant.now().minusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        when(incomeCursors.selectLastCompleteTo(1L)).thenReturn(
            java.time.LocalDateTime.ofInstant(eventTime.minusSeconds(7200), java.time.ZoneOffset.UTC));
        var funding = new ExchangeGateway.IncomeSnapshot("BTCUSDT", "FUNDING_FEE",
            new BigDecimal("-0.125"), "USDT", 8803L, "funding", eventTime);
        var commission = new ExchangeGateway.IncomeSnapshot("BTCUSDT", "COMMISSION",
            new BigDecimal("-0.025"), "USDT", 8803L, "commission", eventTime);
        when(gateway.queryIncomeHistory(any(), isNull(), isNull(), any(), anyLong()))
            .thenReturn(List.of(funding, commission));
        when(finance.selectVoOne(any())).thenAnswer(invocation -> null);
        when(finance.insert(any(QuantFinancialEvent.class))).thenReturn(1);

        service().reconcileCredential(credential(), 24);

        var events = org.mockito.ArgumentCaptor.forClass(QuantFinancialEvent.class);
        var sequence = inOrder(finance, incomeCursorService);
        sequence.verify(finance, times(2)).insert(events.capture());
        sequence.verify(incomeCursorService).advance(eq(1L), any(java.time.LocalDateTime.class));

        assertEquals(java.util.Set.of("FUNDING_FEE", "COMMISSION"),
            events.getAllValues().stream().map(QuantFinancialEvent::getEventType).collect(java.util.stream.Collectors.toSet()));
        assertEquals(2, events.getAllValues().stream()
            .map(QuantFinancialEvent::getEventIdentityKey).distinct().count());
        assertTrue(events.getAllValues().stream()
            .allMatch(event -> event.getExchangeTransactionId().equals(8803L)));
        assertTrue(events.getAllValues().stream().allMatch(event ->
            event.getStrategyId() == null && event.getStrategyInstanceId() == null));
    }

    @Test
    void cursorPersistenceFailureRollsBackFinancialEventTransaction() {
        stubCommonFacts();
        Instant eventTime = Instant.now().minusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        when(incomeCursors.selectLastCompleteTo(1L)).thenReturn(
            java.time.LocalDateTime.ofInstant(eventTime.minusSeconds(7200), java.time.ZoneOffset.UTC));
        var income = new ExchangeGateway.IncomeSnapshot("BTCUSDT", "FUNDING_FEE",
            new BigDecimal("-0.125"), "USDT", 8804L, "funding", eventTime);
        when(gateway.queryIncomeHistory(any(), isNull(), isNull(), any(), anyLong())).thenReturn(List.of(income));
        var transactionCompletion = new java.util.concurrent.atomic.AtomicInteger(-1);
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    transactionCompletion.set(status);
                }
            });
            return 1;
        }).when(finance).insert(any(QuantFinancialEvent.class));
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            throw new IllegalStateException("test cursor persistence failure");
        }).when(incomeCursorService).advance(eq(1L), any(java.time.LocalDateTime.class));

        TradingReconciliationService reconciliation = service();
        try {
            assertThrows(IllegalStateException.class, () -> reconciliation.reconcileCredential(credential(), 24));
            assertEquals(TransactionSynchronization.STATUS_ROLLED_BACK, transactionCompletion.get());
            verify(finance).insert(any(QuantFinancialEvent.class));
            verify(incomeCursorService).advance(eq(1L), any(java.time.LocalDateTime.class));
            verify(records, never()).insert(any(org.dromara.quant.reconcile.domain.QuantReconcileRecord.class));
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void conflictingFinancialEventIsRecordedAsDegradedAndDoesNotAdvanceIncomeCursor() {
        stubCommonFacts();
        Instant eventTime = Instant.now().minusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        when(incomeCursors.selectLastCompleteTo(1L)).thenReturn(
            java.time.LocalDateTime.ofInstant(eventTime.minusSeconds(7200), java.time.ZoneOffset.UTC));
        var income = new ExchangeGateway.IncomeSnapshot("BTCUSDT", "COMMISSION",
            new BigDecimal("-0.125"), "USDT", 8802L, "commission", eventTime);
        var existing = new QuantFinancialEventVo();
        existing.setId(99L);
        existing.setCredentialId(1L);
        existing.setSymbol("BTCUSDT");
        existing.setEventType("COMMISSION");
        existing.setAmount(new BigDecimal("-0.100"));
        existing.setAsset("USDT");
        existing.setExchangeTransactionId(8802L);
        existing.setInfo("commission");
        existing.setEventTime(java.time.LocalDateTime.ofInstant(eventTime, java.time.ZoneOffset.UTC));
        when(gateway.queryIncomeHistory(any(), isNull(), isNull(), any(), anyLong())).thenReturn(List.of(income));
        when(finance.selectVoOne(any())).thenReturn(existing);

        assertDoesNotThrow(() -> service().reconcileCredential(credential(), 24));

        var reconcile = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.reconcile.domain.QuantReconcileRecord.class);
        verify(records).insert(reconcile.capture());
        assertEquals("DEGRADED", reconcile.getValue().getResult());
        assertTrue(reconcile.getValue().getDetailJson().contains("\"financialLedgerConflict\":true"));
        verify(finance, never()).insert(any(QuantFinancialEvent.class));
        verify(finance, never()).updateById(any(QuantFinancialEvent.class));
        verifyNoInteractions(incomeCursorService);
    }

    @Test
    void earlierFinancialFactsCommitWhenLaterFactConflictsButIncomeCursorStaysBehind() {
        stubCommonFacts();
        Instant eventTime = Instant.now().minusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        when(incomeCursors.selectLastCompleteTo(1L)).thenReturn(
            java.time.LocalDateTime.ofInstant(eventTime.minusSeconds(7200), java.time.ZoneOffset.UTC));
        var accepted = new ExchangeGateway.IncomeSnapshot("BTCUSDT", "FUNDING_FEE",
            new BigDecimal("-0.125"), "USDT", 8810L, "funding", eventTime);
        var conflicting = new ExchangeGateway.IncomeSnapshot("ETHUSDT", "COMMISSION",
            new BigDecimal("-0.025"), "USDT", 8811L, "commission", eventTime);
        var existing = new QuantFinancialEventVo();
        existing.setId(991L);
        existing.setCredentialId(1L);
        existing.setSymbol("ETHUSDT");
        existing.setEventType("COMMISSION");
        existing.setAmount(new BigDecimal("-0.010"));
        existing.setAsset("USDT");
        existing.setExchangeTransactionId(8811L);
        existing.setInfo("commission");
        existing.setEventTime(java.time.LocalDateTime.ofInstant(eventTime, java.time.ZoneOffset.UTC));
        when(gateway.queryIncomeHistory(any(), isNull(), isNull(), any(), anyLong()))
            .thenReturn(List.of(accepted, conflicting));
        when(finance.selectVoOne(any())).thenReturn(null, existing);
        var transactionCompletion = new java.util.concurrent.atomic.AtomicInteger(-1);
        doAnswer(invocation -> {
            TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    transactionCompletion.set(status);
                }
            });
            return 1;
        }).when(finance).insert(any(QuantFinancialEvent.class));

        TradingReconciliationService reconciliation = service();
        try {
            assertDoesNotThrow(() -> reconciliation.reconcileCredential(credential(), 24));
            assertEquals(TransactionSynchronization.STATUS_COMMITTED, transactionCompletion.get());
            verify(finance, times(1)).insert(any(QuantFinancialEvent.class));
            verify(finance, never()).backfillStrategyAttributionFromExactTrades(1L);
            verifyNoInteractions(incomeCursorService);
            var reconcile = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.reconcile.domain.QuantReconcileRecord.class);
            verify(records).insert(reconcile.capture());
            assertEquals("DEGRADED", reconcile.getValue().getResult());
            assertTrue(reconcile.getValue().getDetailJson().contains("\"financialLedgerConflict\":true"));
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void incompleteIncomeHistoryDoesNotAdvanceItsCursor() {
        stubCommonFacts();
        when(gateway.queryIncomeHistory(any(), isNull(), isNull(), any(), anyLong())).thenAnswer(call -> {
            ExchangeGateway.TimeRange range = call.getArgument(3);
            return List.of(new ExchangeGateway.IncomeSnapshot("BTCUSDT", "FUNDING_FEE", null, "USDT", 99L, "funding", range.from().plusSeconds(1)));
        });

        assertThrows(IllegalStateException.class, () -> service().reconcileCredential(credential(), 24));

        verifyNoInteractions(incomeCursorService);
    }

    @Test
    void historyWindowUsesRealUtcInstantInShanghaiTimezone() {
        java.util.TimeZone previous = java.util.TimeZone.getDefault();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"));
            stubCommonFacts();
            Instant before = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            service().reconcileCredential(credential(), 24);
            var range = org.mockito.ArgumentCaptor.forClass(ExchangeGateway.TimeRange.class);
            verify(gateway).queryOrderHistory(any(), isNull(), range.capture(), anyLong());
            assertFalse(range.getValue().to().isBefore(before));
            assertFalse(range.getValue().to().isAfter(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)));
            assertEquals(java.time.Duration.ofHours(24), java.time.Duration.between(range.getValue().from(), range.getValue().to()));
        } finally {
            java.util.TimeZone.setDefault(previous);
        }
    }

    @Test
    void protectionPriorityIsOnlyForRecentStrategyEntryNotHistoryOrReduction() {
        var now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);
        var order = new org.dromara.quant.order.domain.QuantOrder();
        order.setStrategyInstanceId(99L);
        order.setCreatedAt(now.minusSeconds(3));
        order.setPositionSide("SHORT");
        order.setSide("SELL");
        assertTrue(TradingReconciliationService.recentStrategyEntryNeedsProtection(order, now));
        order.setReduceOnly(true);
        assertFalse(TradingReconciliationService.recentStrategyEntryNeedsProtection(order, now));
        order.setReduceOnly(false);
        order.setSide("BUY");
        assertFalse(TradingReconciliationService.recentStrategyEntryNeedsProtection(order, now));
        order.setSide("SELL");
        order.setExchangeCreatedAt(now.minusHours(1));
        assertFalse(TradingReconciliationService.recentStrategyEntryNeedsProtection(order, now));
        order.setExchangeCreatedAt(null);
        order.setCreatedAt(now.minusSeconds(61));
        assertFalse(TradingReconciliationService.recentStrategyEntryNeedsProtection(order, now));
        order.setCreatedAt(now.minusSeconds(1));
        order.setStrategyInstanceId(null);
        assertFalse(TradingReconciliationService.recentStrategyEntryNeedsProtection(order, now));
    }

    @Test
    void recentEntryExactQueriesArePrioritizedWithoutRelaxingIdentityAndFillChecks() {
        TradingReconciliationService reconciliation = service();
        try {
            var order = new org.dromara.quant.order.domain.QuantOrder();
            order.setStrategyInstanceId(99L);
            order.setCreatedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
            order.setPositionSide("LONG");
            order.setSide("BUY");
            order.setClientOrderId("entry-id");
            order.setExecutedQuantity(BigDecimal.ONE);
            when(orders.selectOne(any())).thenReturn(order);
            Instant at = Instant.now().minusSeconds(2);
            var fact = new ExchangeGateway.OrderSnapshot("BTCUSDT", 1001L, "entry-id", "BUY", "MARKET", "FILLED",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, at.plusSeconds(1), BigDecimal.TEN, "LONG", false, at, false);
            when(gateway.queryOrderForProtection(any(), eq("BTCUSDT"), eq(1001L), eq("entry-id"))).thenReturn(fact);
            // Missing fills must stop recovery even though both queries have elevated priority.
            when(gateway.queryTradesByOrderForProtection(any(), eq("BTCUSDT"), eq(1001L), any(), anyLong())).thenReturn(List.of());
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> reconciliation.reconcileOrderFills(credential(), "BTCUSDT", 1001L));
            verify(gateway).queryOrderForProtection(any(), eq("BTCUSDT"), eq(1001L), eq("entry-id"));
            verify(gateway).queryTradesByOrderForProtection(any(), eq("BTCUSDT"), eq(1001L), any(), anyLong());
            verify(gateway, never()).queryOrder(any(), anyString(), anyLong(), anyString());
            verify(gateway, never()).queryTradesByOrder(any(), anyString(), anyLong(), any(), anyLong());
            verify(orders, never()).mergeExchangeFactIfMonotonic(any());
            verifyNoInteractions(trades);
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void nativeClosePriorityRejectsUnboundPartialAndFutureFacts() {
        var now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);
        var order = new org.dromara.quant.order.domain.QuantOrder();
        order.setStrategyInstanceId(99L); order.setExchangeOrderId(1001L);
        order.setIdempotencyKey("PROTECTION_CHILD:876:1001");
        order.setOrderType("MARKET"); order.setStatus("FILLED");
        order.setCreatedAt(now.minusSeconds(1)); order.setExchangeCreatedAt(now.minusSeconds(2));
        order.setPositionSide("LONG"); order.setSide("SELL"); order.setClientOrderId("child-id");
        order.setOriginalQuantity(BigDecimal.ONE); order.setExecutedQuantity(BigDecimal.ONE);
        assertTrue(TradingReconciliationService.recentNativeProtectionCloseNeedsVerification(order, now));
        order.setIdempotencyKey("PROTECTION_CHILD:876:9999");
        assertFalse(TradingReconciliationService.recentNativeProtectionCloseNeedsVerification(order, now));
        order.setIdempotencyKey("PROTECTION_CHILD:876:1001"); order.setExecutedQuantity(new BigDecimal("0.5"));
        assertFalse(TradingReconciliationService.recentNativeProtectionCloseNeedsVerification(order, now));
        order.setExecutedQuantity(BigDecimal.ONE); order.setExchangeCreatedAt(now.plusSeconds(6));
        assertFalse(TradingReconciliationService.recentNativeProtectionCloseNeedsVerification(order, now));
        order.setExchangeCreatedAt(now.minusSeconds(2)); order.setStrategyInstanceId(null);
        assertFalse(TradingReconciliationService.recentNativeProtectionCloseNeedsVerification(order, now));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"TESTNET,3,true", "TESTNET,61,false", "LIVE,3,false"})
    void recentNativeClosePriorityKeepsExistingExactProofAndLiveUnchanged(String mode, int ageSeconds, boolean priority) {
        TradingReconciliationService reconciliation = service();
        try {
            var account = credential(); account.setRunMode(mode);
            var at = Instant.ofEpochMilli(Instant.now().minusSeconds(ageSeconds).toEpochMilli());
            var order = new org.dromara.quant.order.domain.QuantOrder();
            order.setStrategyInstanceId(99L);
            order.setSymbol("BTCUSDT"); order.setExchangeOrderId(1001L);
            order.setIdempotencyKey("PROTECTION_CHILD:876:1001");
            order.setOrderType("MARKET"); order.setStatus("FILLED");
            order.setCreatedAt(java.time.LocalDateTime.ofInstant(at.plusSeconds(1), java.time.ZoneOffset.UTC));
            order.setExchangeCreatedAt(java.time.LocalDateTime.ofInstant(at, java.time.ZoneOffset.UTC));
            order.setPositionSide("SHORT"); order.setSide("BUY");
            order.setClientOrderId("child-id"); order.setOriginalQuantity(BigDecimal.ONE); order.setExecutedQuantity(BigDecimal.ONE);
            when(orders.selectOne(any())).thenReturn(order);
            var fact = new ExchangeGateway.OrderSnapshot("BTCUSDT", 1001L, "child-id", "BUY", "MARKET", "FILLED",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, at.plusSeconds(1), BigDecimal.TEN, "SHORT", false, at, false);
            if (priority) {
                when(gateway.queryOrderForProtection(any(), eq("BTCUSDT"), eq(1001L), eq("child-id"))).thenReturn(fact);
                when(gateway.queryTradesByOrderForProtection(any(), eq("BTCUSDT"), eq(1001L), any(), anyLong())).thenReturn(List.of());
            } else {
                when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(1001L), eq("child-id"))).thenReturn(fact);
                when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), eq(1001L), any(), anyLong())).thenReturn(List.of());
            }
            assertThrows(IllegalStateException.class, () -> reconciliation.reconcileOrderFills(account, "BTCUSDT", 1001L));
            verify(gateway, times(priority ? 1 : 0)).queryOrderForProtection(any(), eq("BTCUSDT"), eq(1001L), eq("child-id"));
            verify(gateway, times(priority ? 1 : 0)).queryTradesByOrderForProtection(any(), eq("BTCUSDT"), eq(1001L), any(), anyLong());
            verify(gateway, times(priority ? 0 : 1)).queryOrder(any(), eq("BTCUSDT"), eq(1001L), eq("child-id"));
            verify(gateway, times(priority ? 0 : 1)).queryTradesByOrder(any(), eq("BTCUSDT"), eq(1001L), any(), anyLong());
            verify(orders, never()).mergeExchangeFactIfMonotonic(any());
            verifyNoInteractions(trades);
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void samePassFilledOpeningFactSkipsOnlyRedundantOrderQuery(boolean matching) {
        TradingReconciliationService reconciliation = service();
        try {
            var testnet = credential(); testnet.setRunMode("TESTNET");
            var created = Instant.ofEpochMilli(Instant.now().minusSeconds(3).toEpochMilli());
            var updated = created.plusSeconds(1);
            var order = new org.dromara.quant.order.domain.QuantOrder();
            order.setId(101L); order.setCredentialId(1L); order.setStrategyId(3L); order.setStrategyInstanceId(7L);
            order.setSymbol("BTCUSDT"); order.setExchangeOrderId(1001L); order.setClientOrderId("QOPEN_test");
            order.setSide("BUY"); order.setOrderType("MARKET"); order.setStatus("FILLED"); order.setPositionSide("LONG");
            order.setOriginalQuantity(BigDecimal.ONE); order.setExecutedQuantity(BigDecimal.ONE); order.setAveragePrice(new BigDecimal("100"));
            order.setReduceOnly(false); order.setClosePosition(false);
            order.setCreatedAt(java.time.LocalDateTime.ofInstant(created, java.time.ZoneOffset.UTC));
            order.setExchangeCreatedAt(order.getCreatedAt()); order.setUpdatedAt(java.time.LocalDateTime.ofInstant(updated, java.time.ZoneOffset.UTC));
            when(orders.selectOne(any())).thenReturn(order);
            when(orders.mergeExchangeFactIfMonotonic(any())).thenReturn(1);
            var exact = new ExchangeGateway.OrderSnapshot("BTCUSDT",1001L,"QOPEN_test","BUY","MARKET","FILLED",
                BigDecimal.ZERO,BigDecimal.ONE,BigDecimal.ONE,updated,new BigDecimal("100"),"LONG",false,created,false);
            var mismatch = new ExchangeGateway.OrderSnapshot("BTCUSDT",1001L,"other-client","BUY","MARKET","FILLED",
                BigDecimal.ZERO,BigDecimal.ONE,BigDecimal.ONE,updated,new BigDecimal("100"),"LONG",false,created,false);
            when(gateway.queryOrderForProtection(any(), eq("BTCUSDT"), eq(1001L), eq("QOPEN_test"))).thenReturn(exact);
            var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT",2001L,1001L,"BUY",BigDecimal.ONE,new BigDecimal("100"),
                new BigDecimal("0.01"),BigDecimal.ZERO,updated,"USDT","LONG");
            when(gateway.queryTradesByOrderForProtection(any(),eq("BTCUSDT"),eq(1001L),any(),anyLong())).thenReturn(List.of(fill));
            when(trades.selectOne(any())).thenReturn(null);
            when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class))).thenReturn(1);
            assertEquals(1,reconciliation.reconcileOrderFills(testnet,"BTCUSDT",1001L,matching ? exact : mismatch));
            verify(gateway,times(matching?0:1)).queryOrderForProtection(any(),eq("BTCUSDT"),eq(1001L),eq("QOPEN_test"));
            verify(gateway).queryTradesByOrderForProtection(any(),eq("BTCUSDT"),eq(1001L),any(),anyLong());
            verify(trades).insert(any(org.dromara.quant.account.domain.QuantTrade.class));
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void preparedOpeningFillFactsDoNotWriteUntilCredentialFencedCommit(boolean sameVersion) {
        TradingReconciliationService reconciliation = service();
        try {
            var testnet = credential(); testnet.setRunMode("TESTNET"); testnet.setCredentialRuntimeVersion(1L);
            var capacity = mock(org.dromara.quant.risk.mapper.OpenCapacityMapper.class);
            org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "openCapacityMapper", capacity);
            when(capacity.lockCredentialRuntimeVersion(1L)).thenReturn(sameVersion ? 1L : 2L);
            var created = Instant.ofEpochMilli(Instant.now().minusSeconds(3).toEpochMilli());
            var updated = created.plusSeconds(1);
            var order = new org.dromara.quant.order.domain.QuantOrder();
            order.setId(101L); order.setCredentialId(1L); order.setStrategyId(3L); order.setStrategyInstanceId(7L);
            order.setSymbol("BTCUSDT"); order.setExchangeOrderId(1001L); order.setClientOrderId("QOPEN_test");
            order.setSide("BUY"); order.setOrderType("MARKET"); order.setStatus("FILLED"); order.setPositionSide("LONG");
            order.setOriginalQuantity(BigDecimal.ONE); order.setExecutedQuantity(BigDecimal.ONE); order.setAveragePrice(new BigDecimal("100"));
            order.setReduceOnly(false); order.setClosePosition(false);
            order.setCreatedAt(java.time.LocalDateTime.ofInstant(created, java.time.ZoneOffset.UTC));
            order.setExchangeCreatedAt(order.getCreatedAt()); order.setUpdatedAt(java.time.LocalDateTime.ofInstant(updated, java.time.ZoneOffset.UTC));
            when(orders.selectOne(any())).thenReturn(order);
            when(orders.mergeExchangeFactIfMonotonic(any())).thenReturn(1);
            var exact = new ExchangeGateway.OrderSnapshot("BTCUSDT",1001L,"QOPEN_test","BUY","MARKET","FILLED",
                BigDecimal.ZERO,BigDecimal.ONE,BigDecimal.ONE,updated,new BigDecimal("100"),"LONG",false,created,false);
            var mismatch = new ExchangeGateway.OrderSnapshot("BTCUSDT",1001L,"other-client","BUY","MARKET","FILLED",
                BigDecimal.ZERO,BigDecimal.ONE,BigDecimal.ONE,updated,new BigDecimal("100"),"LONG",false,created,false);
            when(gateway.queryOrderForProtection(any(), eq("BTCUSDT"), eq(1001L), eq("QOPEN_test"))).thenReturn(exact);
            var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT",2001L,1001L,"BUY",BigDecimal.ONE,new BigDecimal("100"),
                new BigDecimal("0.01"),BigDecimal.ZERO,updated,"USDT","LONG");
            when(gateway.queryTradesByOrderForProtection(any(),eq("BTCUSDT"),eq(1001L),any(),anyLong())).thenReturn(List.of(fill));
            when(trades.selectOne(any())).thenReturn(null);
            when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class))).thenReturn(1);
            assertTrue(reconciliation.canPrepareOpeningFills(testnet,"BTCUSDT",1001L));
            order.setAveragePrice(null);
            testnet.setRunMode("LIVE");
            assertFalse(reconciliation.canPrepareOpeningFills(testnet,"BTCUSDT",1001L));
            testnet.setRunMode("TESTNET");
            order.setAveragePrice(new BigDecimal("100"));
            assertNull(reconciliation.prepareOpeningFills(testnet,"BTCUSDT",1001L,mismatch));
            var proof = reconciliation.prepareOpeningFills(testnet,"BTCUSDT",1001L,exact);
            assertNotNull(proof);
            verify(gateway, never()).queryOrderForProtection(any(),eq("BTCUSDT"),eq(1001L),eq("QOPEN_test"));
            verify(gateway).queryTradesByOrderForProtection(any(),eq("BTCUSDT"),eq(1001L),any(),anyLong());
            verify(orders, never()).mergeExchangeFactIfMonotonic(any());
            verifyNoInteractions(trades, capacity);
            var restored = mock(Runnable.class);
            if (sameVersion) {
                assertEquals(1,reconciliation.commitOpeningFills(testnet,proof, restored));
                verify(restored).run();
                verify(trades).insert(any(org.dromara.quant.account.domain.QuantTrade.class));
            } else {
                assertThrows(TradingReconciliationService.SnapshotSupersededException.class,
                    () -> reconciliation.commitOpeningFills(testnet,proof, restored));
                verifyNoInteractions(restored);
                verify(orders, never()).mergeExchangeFactIfMonotonic(any());
                verifyNoInteractions(trades);
            }
            verify(capacity).lockCredentialRuntimeVersion(1L);
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void testnetFreshAcknowledgementCanPrepareExactFacts(boolean sameVersion) {
        TradingReconciliationService reconciliation = service();
        try {
            var testnet = credential(); testnet.setRunMode("TESTNET"); testnet.setCredentialRuntimeVersion(1L);
            var capacity = mock(org.dromara.quant.risk.mapper.OpenCapacityMapper.class);
            org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "openCapacityMapper", capacity);
            when(capacity.lockCredentialRuntimeVersion(1L)).thenReturn(sameVersion ? 1L : 2L);
            var created = Instant.ofEpochMilli(Instant.now().minusSeconds(3).toEpochMilli());
            var updated = created.plusSeconds(1);
            var order = new org.dromara.quant.order.domain.QuantOrder();
            order.setId(101L); order.setCredentialId(1L); order.setStrategyId(3L); order.setStrategyInstanceId(7L);
            order.setSymbol("BTCUSDT"); order.setExchangeOrderId(1001L); order.setClientOrderId("QOPEN_test");
            order.setSide("BUY"); order.setOrderType("MARKET"); order.setStatus("FILLED"); order.setPositionSide("LONG");
            order.setOriginalQuantity(BigDecimal.ONE); order.setExecutedQuantity(BigDecimal.ONE); order.setAveragePrice(null);
            order.setReduceOnly(false); order.setClosePosition(false);
            order.setCreatedAt(java.time.LocalDateTime.ofInstant(created, java.time.ZoneOffset.UTC));
            order.setExchangeCreatedAt(null); order.setUpdatedAt(java.time.LocalDateTime.ofInstant(updated, java.time.ZoneOffset.UTC));
            when(orders.selectOne(any())).thenReturn(order);
            when(orders.mergeExchangeFactIfMonotonic(any())).thenReturn(1);
            var exact = new ExchangeGateway.OrderSnapshot("BTCUSDT",1001L,"QOPEN_test","BUY","MARKET","FILLED",
                BigDecimal.ZERO,BigDecimal.ONE,BigDecimal.ONE,updated,new BigDecimal("100"),"LONG",false,created,false);
            var mismatch = new ExchangeGateway.OrderSnapshot("BTCUSDT",1001L,"other-client","BUY","MARKET","FILLED",
                BigDecimal.ZERO,BigDecimal.ONE,BigDecimal.ONE,updated,new BigDecimal("100"),"LONG",false,created,false);
            when(gateway.queryOrderForProtection(any(), eq("BTCUSDT"), eq(1001L), eq("QOPEN_test"))).thenReturn(exact);
            var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT",2001L,1001L,"BUY",BigDecimal.ONE,new BigDecimal("100"),
                new BigDecimal("0.01"),BigDecimal.ZERO,updated,"USDT","LONG");
            when(gateway.queryTradesByOrderForProtection(any(),eq("BTCUSDT"),eq(1001L),any(),anyLong())).thenReturn(List.of(fill));
            when(trades.selectOne(any())).thenReturn(null);
            when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class))).thenReturn(1);
            assertTrue(reconciliation.canPrepareOpeningFills(testnet,"BTCUSDT",1001L));
            order.setAveragePrice(null);
            assertTrue(reconciliation.canPrepareOpeningFills(testnet,"BTCUSDT",1001L));
            order.setAveragePrice(null);
            assertNull(reconciliation.prepareOpeningFills(testnet,"BTCUSDT",1001L,mismatch));
            order.setAveragePrice(new BigDecimal("101"));
            assertNull(reconciliation.prepareOpeningFills(testnet,"BTCUSDT",1001L,exact));
            order.setAveragePrice(null);
            order.setExchangeCreatedAt(java.time.LocalDateTime.ofInstant(created.minusSeconds(1),java.time.ZoneOffset.UTC));
            assertNull(reconciliation.prepareOpeningFills(testnet,"BTCUSDT",1001L,exact));
            order.setExchangeCreatedAt(null);
            var stale = new ExchangeGateway.OrderSnapshot("BTCUSDT",1001L,"QOPEN_test","BUY","MARKET","FILLED",
                BigDecimal.ZERO,BigDecimal.ONE,BigDecimal.ONE,updated,new BigDecimal("100"),"LONG",false,created.minusSeconds(70),false);
            var wrongSide = new ExchangeGateway.OrderSnapshot("BTCUSDT",1001L,"QOPEN_test","SELL","MARKET","FILLED",
                BigDecimal.ZERO,BigDecimal.ONE,BigDecimal.ONE,updated,new BigDecimal("100"),"SHORT",false,created,false);
            assertNull(reconciliation.prepareOpeningFills(testnet,"BTCUSDT",1001L,stale));
            assertNull(reconciliation.prepareOpeningFills(testnet,"BTCUSDT",1001L,wrongSide));
            var proof = reconciliation.prepareOpeningFills(testnet,"BTCUSDT",1001L,exact);
            assertNotNull(proof);
            verify(gateway, never()).queryOrderForProtection(any(),eq("BTCUSDT"),eq(1001L),eq("QOPEN_test"));
            verify(gateway).queryTradesByOrderForProtection(any(),eq("BTCUSDT"),eq(1001L),any(),anyLong());
            verify(orders, never()).mergeExchangeFactIfMonotonic(any());
            verifyNoInteractions(trades, capacity);
            var restored = mock(Runnable.class);
            assertNull(order.getAveragePrice()); assertNull(order.getExchangeCreatedAt());
            if (sameVersion) {
                order.setAveragePrice(new BigDecimal("101"));
                assertThrows(IllegalStateException.class, () -> reconciliation.commitOpeningFills(testnet,proof,restored));
                verifyNoInteractions(restored, trades);
                order.setAveragePrice(null);
                assertEquals(1,reconciliation.commitOpeningFills(testnet,proof, restored));
                verify(restored).run();
                assertEquals(0, new BigDecimal("100").compareTo(order.getAveragePrice()));
                assertEquals(created, order.getExchangeCreatedAt().toInstant(java.time.ZoneOffset.UTC));
                verify(trades).insert(any(org.dromara.quant.account.domain.QuantTrade.class));
            } else {
                assertThrows(TradingReconciliationService.SnapshotSupersededException.class,
                    () -> reconciliation.commitOpeningFills(testnet,proof, restored));
                verifyNoInteractions(restored);
                verify(orders, never()).mergeExchangeFactIfMonotonic(any());
                verifyNoInteractions(trades);
            }
            verify(capacity,times(sameVersion?2:1)).lockCredentialRuntimeVersion(1L);
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @Test
    void orderFillRecoveryUsesBinanceOrderTimeInsteadOfStaleLocalLifecycleTimestamp() {
        TradingReconciliationService reconciliation = service();
        try {
            var testnet = credential();
            testnet.setRunMode("TESTNET");
            var order = new org.dromara.quant.order.domain.QuantOrder();
            order.setId(101L);
            order.setCredentialId(1L);
            order.setSymbol("BTCUSDT");
            order.setExchangeOrderId(1001L);
            order.setClientOrderId("EXCHANGE:1001");
            order.setSide("BUY");
            order.setOrderType("MARKET");
            order.setStatus("FILLED");
            order.setPositionSide("LONG");
            order.setOriginalQuantity(BigDecimal.ONE);
            order.setExecutedQuantity(new BigDecimal("0.7"));
            order.setExchangeCreatedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(200));
            order.setCreatedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(201));
            order.setUpdatedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(200).minusSeconds(5));
            when(orders.selectOne(any())).thenReturn(order);
            when(orders.mergeExchangeFactIfMonotonic(any())).thenReturn(1);
            Instant exchangeCreatedAt = Instant.ofEpochMilli(
                Instant.now().minus(java.time.Duration.ofDays(2)).toEpochMilli());
            Instant exchangeUpdatedAt = exchangeCreatedAt.plusSeconds(2);
            var exchangeOrder = new ExchangeGateway.OrderSnapshot("BTCUSDT", 1001L, "QOPEN_test", "BUY", "MARKET",
                "FILLED", BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, exchangeUpdatedAt,
                new BigDecimal("100"), "LONG", false, exchangeCreatedAt, false);
            when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(1001L), isNull())).thenReturn(exchangeOrder);
            var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 2001L, 1001L, "BUY",
                BigDecimal.ONE, new BigDecimal("100"), new BigDecimal("0.01"), BigDecimal.ZERO,
                exchangeCreatedAt.plusSeconds(1), "USDT", "LONG");
            when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), eq(1001L), any(), anyLong()))
                .thenReturn(List.of(fill));
            when(trades.selectOne(any())).thenReturn(null);
            when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class))).thenReturn(1);

            assertEquals(1, reconciliation.reconcileOrderFills(testnet, "BTCUSDT", 1001L));
            assertEquals(BigDecimal.ONE, order.getExecutedQuantity());
            assertEquals("QOPEN_test", order.getClientOrderId());
            verify(orders).mergeExchangeFactIfMonotonic(any());

            verify(gateway).queryOrder(any(), eq("BTCUSDT"), eq(1001L), isNull());
            var range = org.mockito.ArgumentCaptor.forClass(ExchangeGateway.TimeRange.class);
            verify(gateway).queryTradesByOrder(any(), eq("BTCUSDT"), eq(1001L), range.capture(), anyLong());
            assertEquals(exchangeCreatedAt, range.getValue().from());
            assertTrue(range.getValue().to().isAfter(range.getValue().from()));
            assertEquals(exchangeUpdatedAt, range.getValue().to());
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void distinguishesTemporarilyMissingExactOrderFromWrongIdentityWithoutWritingFills(boolean missing) {
        TradingReconciliationService reconciliation = service();
        try {
            var order = new org.dromara.quant.order.domain.QuantOrder();
            order.setClientOrderId("close-id");
            order.setExecutedQuantity(new BigDecimal("18984"));
            when(orders.selectOne(any())).thenReturn(order);

            if (!missing) {
                Instant time = Instant.now().minusSeconds(2);
                when(gateway.queryOrder(any(), eq("FRAXUSDT"), eq(277600087L), eq("close-id")))
                    .thenReturn(new ExchangeGateway.OrderSnapshot("FRAXUSDT", 277600087L, "other-client", "SELL", "MARKET",
                        "FILLED", BigDecimal.ZERO, new BigDecimal("18984"), new BigDecimal("18984"), time,
                        BigDecimal.ONE, "LONG", false, time, false));
            }
            Class<? extends IllegalStateException> expected = missing
                ? TradingReconciliationService.OrderFillFactsPendingException.class : IllegalStateException.class;
            org.junit.jupiter.api.Assertions.assertThrowsExactly(expected,
                () -> reconciliation.reconcileOrderFills(credential(), "FRAXUSDT", 277600087L));
            verify(gateway).queryOrder(any(), eq("FRAXUSDT"), eq(277600087L), eq("close-id"));
            verify(gateway, never()).queryTradesByOrder(any(), anyString(), anyLong(), any(), anyLong());
            verify(orders, never()).mergeExchangeFactIfMonotonic(any());
            verifyNoInteractions(trades);
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void historyWatermarkUsesExistingBinanceClockOffset() {
        stubCommonFacts();
        when(gateway.exchangeTimeOffsetMillis("LIVE")).thenReturn(-5_000L);
        Instant before = Instant.ofEpochMilli(Instant.now().minusMillis(5_000).toEpochMilli());
        service().reconcileCredential(credential(), 24);
        var range = org.mockito.ArgumentCaptor.forClass(ExchangeGateway.TimeRange.class);
        verify(gateway).queryOrderHistory(any(), isNull(), range.capture(), anyLong());
        assertFalse(range.getValue().to().isBefore(before));
        assertFalse(range.getValue().to().isAfter(Instant.now().minusMillis(5_000)));
    }

    @Test
    void missingFromOpenListCannotManufactureProtectionTerminalState() {
        var local = new org.dromara.quant.protection.domain.QuantProtectionOrder();
        local.setId(71L);
        local.setCredentialId(1L);
        local.setSymbol("BTCUSDT");
        local.setStatus("WORKING");
        local.setProtectionType("HARD_STOP");
        when(protection.selectList(any())).thenReturn(List.of(local));

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncProtectionOrders", credential(), "BTCUSDT", List.of(), List.of());

        assertEquals("WORKING", local.getStatus());
        verify(protection, never()).updateById(any(org.dromara.quant.protection.domain.QuantProtectionOrder.class));
    }

    @Test
    void externalProtectionSnapshotPersistsWorkingTypeDuringAccountReconciliation() {
        TradingReconciliationService reconciliation = service();
        try {
            when(positions.selectList(any())).thenReturn(List.of());
            when(protection.selectOne(any())).thenReturn(null);
            when(protection.insert(any(org.dromara.quant.protection.domain.QuantProtectionOrder.class))).thenReturn(1);
            var snapshot = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 81L, "QHARD_external", "NEW",
                "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(),
                null, true, false, null, null, Instant.now(), null, "MARK_PRICE");

            int unmatched = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                reconciliation, "syncProtectionOrders", credential(), "BTCUSDT", List.of(), List.of(snapshot));

            var inserted = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.protection.domain.QuantProtectionOrder.class);
            verify(protection).insert(inserted.capture());
            assertEquals("MARK_PRICE", inserted.getValue().getWorkingType());
            assertEquals("EXCHANGE_CONDITIONAL", inserted.getValue().getProtectionType());
            assertEquals(1, unmatched);
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void missingWorkingTypeInAccountSnapshotDoesNotEraseKnownExternalProtectionPriceSource() {
        TradingReconciliationService reconciliation = service();
        try {
            when(positions.selectList(any())).thenReturn(List.of());
            var local = new org.dromara.quant.protection.domain.QuantProtectionOrder();
            local.setId(72L);
            local.setCredentialId(1L);
            local.setExchangeOrderId(82L);
            local.setClientOrderId("QHARD_external");
            local.setSymbol("BTCUSDT");
            local.setProtectionType("EXCHANGE_CONDITIONAL");
            local.setWorkingType("MARK_PRICE");
            when(protection.selectOne(any())).thenReturn(local);
            var snapshot = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 82L, "QHARD_external", "NEW",
                "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now());

            org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                reconciliation, "syncProtectionOrders", credential(), "BTCUSDT", List.of(), List.of(snapshot));

            assertEquals("MARK_PRICE", local.getWorkingType());
            verify(protection).updateById(local);
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void staleOpenProtectionSnapshotCannotOverwriteFrozenIntentOrTerminalState() {
        var local = new org.dromara.quant.protection.domain.QuantProtectionOrder();
        local.setId(71L);
        local.setCredentialId(1L);
        local.setPositionId(51L);
        local.setPositionCycleKey("old-cycle");
        local.setSymbol("BTCUSDT");
        local.setStatus("FINISHED");
        local.setQuantity(BigDecimal.ONE);
        local.setProtectionType("FIRST_TP");
        when(protection.selectOne(any())).thenReturn(local);
        var snapshot = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 81L, "QFTP_test", "NEW", "SELL", "LONG",
            "TAKE_PROFIT_MARKET", BigDecimal.TEN, BigDecimal.TEN, Instant.now());

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncProtectionOrders", credential(), "BTCUSDT", List.of(), List.of(snapshot));

        assertEquals("FINISHED", local.getStatus());
        assertEquals("old-cycle", local.getPositionCycleKey());
        assertEquals(BigDecimal.ONE, local.getQuantity());
        assertEquals(51L, local.getPositionId());
        verify(protection, never()).updateById(any(org.dromara.quant.protection.domain.QuantProtectionOrder.class));
    }

    @Test
    void futureCursorIsRepairedOnlyAfterCompleteHistoricalBackfill() {
        stubCommonFacts();
        var future = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(8);
        when(fillCursors.selectSymbols(1L)).thenReturn(List.of("BTCUSDT"));
        when(fillCursors.selectLastCompleteTo(1L, "BTCUSDT")).thenReturn(future);
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            ExchangeGateway.TimeRange range = call.getArgument(2);
            assertFalse(range.to().isAfter(Instant.now()));
            assertTrue(range.from().isBefore(Instant.now().minus(java.time.Duration.ofHours(30))));
            return List.of();
        });
        when(gateway.queryProtectionOrders(any(), isNull())).thenReturn(List.of());

        service().reconcileCredential(credential(), 24);

        var sequence = inOrder(gateway, fillCursorService);
        sequence.verify(gateway).queryTrades(any(), eq("BTCUSDT"), any());
        sequence.verify(fillCursorService).repairFutureAfterCollection(eq(1L), eq("BTCUSDT"), eq(future), any(), any());
        verify(fillCursorService, never()).advanceInterval(eq(1L), eq("BTCUSDT"), any(), any());
    }

    @Test
    void periodicFillHistoryBackfillsFromLastCompleteCursorInSixDayWindows() {
        stubCommonFacts();
        var cursor = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(9).withNano(0);
        when(fillCursors.selectSymbols(1L)).thenReturn(List.of("BTCUSDT"));
        when(fillCursors.selectLastCompleteTo(1L, "BTCUSDT")).thenReturn(cursor);
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenAnswer(call -> {
            ExchangeGateway.TimeRange window = call.getArgument(2);
            assertEquals(cursor.toInstant(java.time.ZoneOffset.UTC), window.from());
            assertEquals(window.from().plus(java.time.Duration.ofDays(6)), window.to());
            return List.of();
        });
        when(gateway.queryProtectionOrders(any(), isNull())).thenReturn(List.of());

        TradingReconciliationService reconciliation = service();
        try {
            reconciliation.reconcileCredential(credential(), 24);

            var advancedTo = org.mockito.ArgumentCaptor.forClass(java.time.LocalDateTime.class);
            verify(fillCursorService).advanceInterval(eq(1L), eq("BTCUSDT"), any(java.time.LocalDateTime.class), advancedTo.capture());
            assertEquals(cursor.plusDays(6), advancedTo.getValue());
            var record = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.reconcile.domain.QuantReconcileRecord.class);
            verify(records).insert(record.capture());
            assertTrue(record.getValue().getDetailJson().contains("\"fillHistoryBacklogSymbols\":1"));
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void fillCursorOlderThanExchangeRetentionIsNotAdvancedOrQueried() {
        stubCommonFacts();
        var cursor = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMonths(4).withNano(0);
        when(fillCursors.selectSymbols(1L)).thenReturn(List.of("BTCUSDT"));
        when(fillCursors.selectLastCompleteTo(1L, "BTCUSDT")).thenReturn(cursor);
        when(gateway.queryProtectionOrders(any(), isNull())).thenReturn(List.of());

        TradingReconciliationService reconciliation = service();
        try {
            reconciliation.reconcileCredential(credential(), 24);

            verify(gateway, never()).queryTrades(any(), eq("BTCUSDT"), any());
            verify(fillCursorService, never()).advanceInterval(eq(1L), eq("BTCUSDT"), any(), any());
            var record = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.reconcile.domain.QuantReconcileRecord.class);
            verify(records).insert(record.capture());
            assertTrue(record.getValue().getDetailJson().contains("\"fillHistoryBacklogSymbols\":1"));
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void failedBackfillCannotRepairFutureCursor() {
        stubCommonFacts();
        when(fillCursors.selectSymbols(1L)).thenReturn(List.of("BTCUSDT"));
        when(fillCursors.selectLastCompleteTo(1L, "BTCUSDT")).thenReturn(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(8));
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenThrow(new IllegalStateException("history unavailable"));
        assertThrows(IllegalStateException.class, () -> service().reconcileCredential(credential(), 24));
        verifyNoInteractions(fillCursorService);
    }

    @Test
    void collectsAllExchangeFactsBeforeOpeningDatabaseWriteTransaction() {
        stubCommonFacts();
        service().reconcileCredential(credential(), 48);
        verify(accounts).insert(any(org.dromara.quant.account.domain.QuantAccountSnapshot.class));
        verify(records).insert(any(org.dromara.quant.reconcile.domain.QuantReconcileRecord.class));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void historicalOrderSnapshotsPersistOrderFactsWithoutTradeHistory() {
        stubCommonFacts();
        var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 88L, "open-client", "BUY", "LIMIT", "NEW",
            new BigDecimal("101"), BigDecimal.ONE, BigDecimal.ZERO, Instant.now());
        when(gateway.queryOrderHistory(any(), isNull(), any(), anyLong())).thenReturn(List.of(order));
        initializeManualSyncMapperMetadata();

        service().reconcileCredential(credential(), 24);

        verify(orders).insert(argThat((org.dromara.quant.order.domain.QuantOrder row) -> Long.valueOf(88L).equals(row.getExchangeOrderId())
            && "open-client".equals(row.getClientOrderId()) && "NEW".equals(row.getStatus())));
        verify(trades, never()).insert(any(org.dromara.quant.account.domain.QuantTrade.class));
    }

    @Test
    void periodicHistoryUsesOneBoundedReadAndSkipsUnchangedTerminalOrdersWithoutSkippingCursor() {
        stubCommonFacts();
        initializeManualSyncMapperMetadata();
        var facts = java.util.stream.LongStream.rangeClosed(1, 100)
            .mapToObj(id -> terminalOrderFact("BTCUSDT", id)).toList();
        when(gateway.queryOrderHistory(any(), isNull(), any(), anyLong())).thenReturn(facts);
        when(orders.selectList(any())).thenReturn(facts.stream().map(this::terminalOrderRow).toList());

        service().reconcileCredential(credential(), 24);

        verify(orders).selectList(any());
        verify(orders, never()).selectOne(any());
        verify(orders, never()).insert(any(org.dromara.quant.order.domain.QuantOrder.class));
        verify(orders, never()).mergeExchangeFactIfMonotonic(any());
        verify(fillCursorService).advanceInterval(eq(1L), eq("BTCUSDT"), any(), any());
        verify(historyLease).assertOwnedForCommit();
    }

    @Test
    void periodicChangedOrCrossSymbolFactRetainsTheExactMonotonicMergePath() {
        initializeManualSyncMapperMetadata();
        var changed = terminalOrderFact("BTCUSDT", 61L);
        var changedRow = terminalOrderRow(changed);
        changedRow.setReduceOnlySource("LOCAL_INTENT");
        var crossSymbol = terminalOrderFact("BTCUSDT", 62L);
        var wrongSymbol = terminalOrderRow(terminalOrderFact("ETHUSDT", 62L));
        var correctRow = terminalOrderRow(crossSymbol);
        when(orders.selectList(any())).thenReturn(List.of(changedRow, wrongSymbol));
        when(orders.selectOne(any())).thenReturn(changedRow, correctRow);
        when(orders.mergeExchangeFactIfMonotonic(any())).thenReturn(1);

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncPeriodicOrders",
            credential(), "BTCUSDT", List.of(crossSymbol, changed));

        var fact = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.order.domain.QuantOrder.class);
        verify(orders, times(2)).mergeExchangeFactIfMonotonic(fact.capture());
        assertEquals(List.of(61L, 62L), fact.getAllValues().stream().map(org.dromara.quant.order.domain.QuantOrder::getExchangeOrderId).toList());
        assertEquals("BINANCE_REST", changedRow.getReduceOnlySource());
        verify(orders, never()).insert(any(org.dromara.quant.order.domain.QuantOrder.class));
    }

    @Test
    void periodicDuplicateIdentityIsNeverSkippedAndStableOrderKeepsHistoryBeforeActiveFact() {
        initializeManualSyncMapperMetadata();
        var early = terminalOrderFact("BTCUSDT", 10L);
        var later = terminalOrderFact("BTCUSDT", 30L);
        var historical = new ExchangeGateway.OrderSnapshot("BTCUSDT", 20L, "client-20", "BUY", "MARKET", "NEW",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, Instant.EPOCH, null, "LONG", false, Instant.EPOCH, false);
        var active = terminalOrderFact("BTCUSDT", 20L);
        // Duplicate exchange ID has an exactly matching prefetched terminal row, but neither fact may be skipped.
        var earlyRow = terminalOrderRow(early);
        earlyRow.setReduceOnlySource("LOCAL_INTENT");
        var laterRow = terminalOrderRow(later);
        laterRow.setReduceOnlySource("LOCAL_INTENT");
        var row20 = terminalOrderRow(active);
        when(orders.selectList(any())).thenReturn(List.of(earlyRow, row20, laterRow));
        when(orders.selectOne(any())).thenReturn(earlyRow, row20, row20, laterRow);
        List<String> writes = new java.util.ArrayList<>();
        when(orders.mergeExchangeFactIfMonotonic(any())).thenAnswer(call -> {
            org.dromara.quant.order.domain.QuantOrder row = call.getArgument(0);
            writes.add(row.getExchangeOrderId() + ":" + row.getStatus());
            return 1;
        });

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncPeriodicOrders",
            credential(), "BTCUSDT", List.of(later, historical, early, active));

        assertEquals(List.of("10:FILLED", "20:NEW", "20:FILLED", "30:FILLED"), writes);
    }

    @Test
    void periodicMergeDeadlockRetriesOnlyRolledBackSymbolTransactionWithoutRepeatingRestOrCursor() {
        stubCommonFacts();
        initializeManualSyncMapperMetadata();
        var fact = terminalOrderFact("BTCUSDT", 81L);
        when(gateway.queryOrderHistory(any(), isNull(), any(), anyLong())).thenReturn(List.of(fact));
        when(orders.selectOne(any())).thenAnswer(call -> terminalOrderRow(fact));
        when(orders.mergeExchangeFactIfMonotonic(any()))
            .thenThrow(new org.springframework.dao.DeadlockLoserDataAccessException("deadlock", null)).thenReturn(1);

        service().reconcileCredential(credential(), 24);

        verify(orders, times(2)).mergeExchangeFactIfMonotonic(any());
        verify(historyLease, times(2)).assertOwnedForCommit();
        verify(gateway).queryOrderHistory(any(), isNull(), any(), anyLong());
        verify(fillCursorService).advanceInterval(eq(1L), eq("BTCUSDT"), any(), any());
    }

    @Test
    void persistentPeriodicLockFailureStopsAfterThreeAttemptsWithoutAdvancingCursor() {
        stubCommonFacts();
        initializeManualSyncMapperMetadata();
        var fact = terminalOrderFact("BTCUSDT", 82L);
        when(gateway.queryOrderHistory(any(), isNull(), any(), anyLong())).thenReturn(List.of(fact));
        when(orders.selectOne(any())).thenAnswer(call -> terminalOrderRow(fact));
        when(orders.mergeExchangeFactIfMonotonic(any()))
            .thenThrow(new org.springframework.dao.CannotAcquireLockException("locked"));

        assertThrows(org.springframework.dao.CannotAcquireLockException.class,
            () -> service().reconcileCredential(credential(), 24));

        verify(orders, times(3)).mergeExchangeFactIfMonotonic(any());
        verify(historyLease, times(3)).assertOwnedForCommit();
        verify(fillCursorService, never()).advanceInterval(eq(1L), eq("BTCUSDT"), any(), any());
        verify(errors).record(eq(1L), anyString());
    }

    @Test
    void committedCallbackLockFailureDoesNotReplayCommittedLocalFacts() {
        TradingReconciliationService reconciliation = service();
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
        Runnable work = () -> {
            attempts.incrementAndGet();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    throw new org.springframework.dao.CannotAcquireLockException("after commit");
                }
            });
        };
        assertThrows(org.springframework.dao.CannotAcquireLockException.class,
            () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(reconciliation,
                "executeSymbolFactsWithLockRetry", 1L, "BTCUSDT", work));
        assertEquals(1, attempts.get());
    }

    private ExchangeGateway.OrderSnapshot terminalOrderFact(String symbol, long orderId) {
        Instant updated = Instant.parse("2026-12-22T08:30:07.750Z");
        return new ExchangeGateway.OrderSnapshot(symbol, orderId, "client-" + orderId, "BUY", "MARKET", "FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, updated, BigDecimal.TEN, "LONG", false, updated.minusSeconds(1), false);
    }

    private org.dromara.quant.order.domain.QuantOrder terminalOrderRow(ExchangeGateway.OrderSnapshot fact) {
        var row = new org.dromara.quant.order.domain.QuantOrder();
        row.setId(fact.orderId());
        row.setCredentialId(1L);
        row.setExchangeOrderId(fact.orderId());
        row.setSymbol(fact.symbol());
        row.setClientOrderId(fact.clientOrderId());
        row.setSide(fact.side());
        row.setPositionSide(fact.positionSide());
        row.setOrderType(fact.type());
        row.setStatus(fact.status());
        row.setPrice(fact.price());
        row.setAveragePrice(fact.averagePrice());
        row.setOriginalQuantity(fact.originalQuantity());
        row.setExecutedQuantity(fact.executedQuantity());
        row.setReduceOnly(fact.reduceOnly());
        row.setReduceOnlySource("BINANCE_REST");
        row.setClosePosition(fact.closePosition());
        row.setExchangeCreatedAt(java.time.LocalDateTime.ofInstant(fact.createTime(), java.time.ZoneOffset.UTC));
        row.setUpdatedAt(java.time.LocalDateTime.ofInstant(fact.updateTime(), java.time.ZoneOffset.UTC)
            .truncatedTo(java.time.temporal.ChronoUnit.SECONDS).plusSeconds(1));
        return row;
    }

    @Test
    void failedHistoryQueryCannotRollbackEarlierVerifiedAccountSnapshot() {
        stubCommonFacts();
        when(gateway.queryOrderHistory(any(), isNull(), any(), anyLong())).thenThrow(new IllegalStateException("Binance unavailable"));
        assertThrows(IllegalStateException.class, () -> service().reconcileCredential(credential(), 48));
        verify(accounts).insert(any(org.dromara.quant.account.domain.QuantAccountSnapshot.class));
        verify(errors).record(eq(1L), anyString());
    }

    @Test
    void orphanProtectionDoesNotGetCanceledJustBecauseLocalPositionIsMissing() {
        stubCommonFacts();
        var open = new ExchangeGateway.OrderSnapshot("BTCUSDT", 7L, "open7", "BUY", "MARKET", "NEW", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, Instant.EPOCH);
        var anotherOpen = new ExchangeGateway.OrderSnapshot("ETHUSDT", 8L, "open8", "BUY", "MARKET", "NEW", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, Instant.EPOCH);
        when(gateway.queryOrders(any(), isNull())).thenReturn(List.of(open, anotherOpen));
        when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), eq(404L), any(), anyLong())).thenReturn(List.of());
        when(gateway.queryTrades(any(), eq("ETHUSDT"), any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), isNull())).thenReturn(List.of(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 123L, "protect123", "NEW", "SELL",
            "LONG", "STOP_MARKET", BigDecimal.ONE, BigDecimal.ONE, Instant.EPOCH)));
        service().reconcileCredential(credential(), 48);
        verify(gateway, times(1)).queryProtectionOrders(any(), isNull());
        verify(gateway, never()).queryProtectionOrders(any(), anyString());
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(protection).insert(any(org.dromara.quant.protection.domain.QuantProtectionOrder.class));
        var record = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.reconcile.domain.QuantReconcileRecord.class);
        verify(records).insert(record.capture());
        assertEquals("DEGRADED", record.getValue().getResult());
        assertTrue(record.getValue().getDetailJson().contains("unmatchedLiveProtections"));
    }

    @Test
    void confirmedFlatAccountPositionIsNotRolledBackByLaterOrderFailure() {
        stubCommonFacts();
        var stale = new org.dromara.quant.position.domain.QuantPosition();
        stale.setId(501L);
        stale.setCredentialId(1L);
        stale.setSymbol("BTCUSDT");
        stale.setPositionSide("LONG");
        stale.setQuantity(new BigDecimal("0.25"));
        when(positions.selectList(any())).thenReturn(List.of(stale));
        doAnswer(call -> {
            var p = (org.dromara.quant.position.domain.QuantPosition) call.getArgument(0);
            assertEquals(0, p.getQuantity().compareTo(BigDecimal.ZERO));
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1;
        }).when(positions).updateById(any(org.dromara.quant.position.domain.QuantPosition.class));
        when(gateway.queryOrderHistory(any(), isNull(), any(), anyLong())).thenReturn(List.of(new ExchangeGateway.OrderSnapshot("BTCUSDT", 78L, "filled78", "SELL", "MARKET",
            "FILLED", BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ONE, Instant.EPOCH)));
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), isNull())).thenReturn(List.of());
        when(orders.selectOne(any())).thenThrow(new IllegalStateException("order database write failed"));
        assertThrows(IllegalStateException.class, () -> service().reconcileCredential(credential(), 48));
        verify(positions).updateById(stale);
        verify(state).markClosedByPositionId(501L);
        verify(errors).record(eq(1L), anyString());
    }

    @Test
    void fullSnapshotClosesStaleStrategyStateForAlreadyZeroLocalPosition() {
        stubCommonFacts();
        var flat = new org.dromara.quant.position.domain.QuantPosition();
        flat.setId(502L);
        flat.setCredentialId(1L);
        flat.setSymbol("PUMPUSDT");
        flat.setPositionSide("LONG");
        flat.setQuantity(BigDecimal.ZERO);
        when(positions.selectList(any())).thenReturn(List.of(flat));

        service().refreshPositionsOnly(credential());

        verify(positions).selectList(any());
        verify(state).markClosedByPositionId(502L);
        verify(positions, never()).updateById(flat);
    }

    @Test
    void simultaneousOpeningPositionReadersShareOneInFlightProofAndNeverUseACompletedCache() throws Exception {
        stubCommonFacts();
        var reconciliation = service();
        var testnet = credential(); testnet.setRunMode("TESTNET"); testnet.setCredentialRuntimeVersion(1L);
        var fence = new TestnetOpeningReadFence(); fence.connection(1L,true);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation,"testnetOpeningReadFence",fence);
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(gateway.queryPositions(any(),isNull())).thenAnswer(inv -> {
            started.countDown(); assertTrue(release.await(3,java.util.concurrent.TimeUnit.SECONDS)); return List.of();
        });
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
             var timing=new org.dromara.quant.execution.TimingFixtureSupport.Events()) {
            var leader = executor.submit(() -> reconciliation.prepareTestnetOpenPositions(testnet));
            assertTrue(started.await(2,java.util.concurrent.TimeUnit.SECONDS));
            for(String mode:new String[]{"LIVE","PAPER",null,"UNKNOWN"}) {
                var other=credential();other.setRunMode(mode);other.setCredentialRuntimeVersion(1L);
                assertNull(reconciliation.prepareTestnetOpenPositions(other),
                    "Different/unknown environment must not join existing TESTNET future");
            }
            verify(gateway).queryPositions(any(),isNull());
            var followerResult = new java.util.concurrent.CompletableFuture<TradingReconciliationService.PreparedTestnetOpenPositions>();
            Thread follower = Thread.startVirtualThread(() -> {
                try { followerResult.complete(reconciliation.prepareTestnetOpenPositions(testnet)); }
                catch (Throwable ex) { followerResult.completeExceptionally(ex); }
            });
            try {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
                while (follower.getState() != Thread.State.WAITING && !followerResult.isDone() && System.nanoTime() < deadline) Thread.sleep(1);
                assertEquals(Thread.State.WAITING, follower.getState());
            } finally { release.countDown(); }
            var first = leader.get(3,java.util.concurrent.TimeUnit.SECONDS);
            assertNotNull(first);
            assertSame(first, followerResult.get(3,java.util.concurrent.TimeUnit.SECONDS));
            verify(gateway).queryPositions(any(),isNull());
            assertNotSame(first,reconciliation.prepareTestnetOpenPositions(testnet));
            verify(gateway,times(2)).queryPositions(any(),isNull());
            verifyNoInteractions(accounts,positions);
            if(org.dromara.quant.execution.TradeTimingTelemetry.enabled("TESTNET")) {
                long until=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
                while(timing.lines().stream().filter(x->x.contains("stage=READ_SPAN")).count()<5 && System.nanoTime()<until) Thread.sleep(10);
                assertEquals(1,timing.lines().stream().filter(x->x.contains("phase=OPENING_POSITION_SHARED_WAIT ")).count());
                assertTrue(timing.lines().stream().allMatch(x->x.endsWith("runMode=TESTNET")));
            } else assertTrue(timing.isEmpty());
        } finally { release.countDown(); reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @Test
    void overlappedExactPositionReadCannotOverwriteAnotherNodesNewerWatermark() {
        stubCommonFacts();
        var reconciliation = service();
        var testnet = credential(); testnet.setRunMode("TESTNET"); testnet.setCredentialRuntimeVersion(1L);
        var fence = new TestnetOpeningReadFence(); fence.connection(1L,true);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation,"testnetOpeningReadFence",fence);
        var capacity = mock(org.dromara.quant.risk.mapper.OpenCapacityMapper.class);
        var watermark = mock(org.dromara.quant.reconcile.mapper.LivePositionSnapshotFenceMapper.class);
        when(capacity.lockCredentialRuntimeVersion(1L)).thenReturn(1L);
        when(watermark.lockAndRead(1L)).thenReturn(java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai")).plusMinutes(1));
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation,"openCapacityMapper",capacity);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation,"snapshotFence",watermark);
        var now = Instant.now();
        var exact = new ExchangeGateway.OrderSnapshot("BTCUSDT",101L,"open-key","BUY","MARKET","FILLED",BigDecimal.ZERO,
            BigDecimal.ONE,BigDecimal.ONE,now,BigDecimal.TEN,"LONG",false,now.minusSeconds(1),false);
        var position = new ExchangeGateway.PositionSnapshot("BTCUSDT","LONG",BigDecimal.ONE,BigDecimal.TEN,
            BigDecimal.TEN,BigDecimal.ZERO,null,null,10,null,null,now);
        when(gateway.queryPositions(any(),isNull())).thenReturn(List.of(position));
        try {
            var proof = reconciliation.prepareTestnetOpenPositions(testnet);
            assertNotNull(proof);
            assertNull(reconciliation.tryCommitTestnetOpenPositions(testnet,proof,exact,"LONG",10));
            verifyNoInteractions(accounts,positions);
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LONG","SHORT"})
    void overlappedExactPositionReadCommitsOnceOnlyAfterMatchingFullFill(String leg) {
        stubCommonFacts();
        var reconciliation = service();
        var testnet = credential();
        testnet.setRunMode("TESTNET"); testnet.setCredentialRuntimeVersion(1L);
        var fence = new TestnetOpeningReadFence(); fence.connection(testnet.getId(), true);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "testnetOpeningReadFence", fence);
        var now = Instant.now();
        var exact = new ExchangeGateway.OrderSnapshot("BTCUSDT", 101L, "open-key",
            "LONG".equals(leg) ? "BUY" : "SELL", "MARKET", "FILLED", BigDecimal.ZERO,
            BigDecimal.ONE, BigDecimal.ONE, now, BigDecimal.TEN, leg, false, now.minusSeconds(1), false);
        var position = new ExchangeGateway.PositionSnapshot("BTCUSDT", leg,
            "LONG".equals(leg) ? BigDecimal.ONE : BigDecimal.ONE.negate(), BigDecimal.TEN,
            BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null, now);
        when(gateway.queryPositions(any(), isNull())).thenReturn(List.of(position));
        try {
            var proof = reconciliation.prepareTestnetOpenPositions(testnet);
            assertNotNull(proof);
            verifyNoInteractions(accounts, positions);
            assertEquals(List.of(position), reconciliation.tryCommitTestnetOpenPositions(testnet, proof, exact, leg, 10));
            assertNull(reconciliation.tryCommitTestnetOpenPositions(testnet, proof, exact, leg, 10));
            verify(accounts).insert(any(org.dromara.quant.account.domain.QuantAccountSnapshot.class));
            verify(gateway).queryPositions(any(), isNull());
            verify(gateway).queryAccountForPosition(any());
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"FLAT","QUANTITY","PRICE","LEVERAGE","POSITION_TIME","GENERATION","CREDENTIAL","SIDE","PARTIAL","DUPLICATE","PRIVATE_EVENT","DISCONNECTED"})
    void overlappedProofNeverCommitsWhenAnExactOpeningFactIsMissing(String mismatch) {
        stubCommonFacts();
        var reconciliation = service();
        var testnet = credential(); testnet.setRunMode("TESTNET"); testnet.setCredentialRuntimeVersion(1L);
        var fence = new TestnetOpeningReadFence(); fence.connection(testnet.getId(), true);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "testnetOpeningReadFence", fence);
        var now = Instant.now();
        var exact = new ExchangeGateway.OrderSnapshot("BTCUSDT", 101L, "open-key",
            "BUY", "MARKET", "PARTIAL".equals(mismatch) ? "PARTIALLY_FILLED" : "FILLED", BigDecimal.ZERO,
            BigDecimal.ONE, BigDecimal.ONE, now, BigDecimal.TEN, "LONG", false, now.minusSeconds(1), false);
        var position = new ExchangeGateway.PositionSnapshot("BTCUSDT", "SIDE".equals(mismatch) ? "SHORT" : "LONG",
            "QUANTITY".equals(mismatch) ? BigDecimal.valueOf(2) : BigDecimal.ONE,
            "PRICE".equals(mismatch) ? BigDecimal.valueOf(11) : BigDecimal.TEN,
            BigDecimal.TEN, BigDecimal.ZERO, null, null, "LEVERAGE".equals(mismatch) ? 20 : 10,
            null, null, "POSITION_TIME".equals(mismatch) ? now.minusMillis(1) : now);
        when(gateway.queryPositions(any(), isNull())).thenReturn("FLAT".equals(mismatch) ? List.of()
            : "DUPLICATE".equals(mismatch) ? List.of(position,position) : List.of(position));
        try {
            var proof = reconciliation.prepareTestnetOpenPositions(testnet);
            assertNotNull(proof);
            if ("GENERATION".equals(mismatch)) reconciliation.invalidateRuntimePositionSnapshot(testnet.getId());
            if ("CREDENTIAL".equals(mismatch)) testnet.setCredentialRuntimeVersion(2L);
            if ("PRIVATE_EVENT".equals(mismatch)) fence.changed(testnet.getId());
            if ("DISCONNECTED".equals(mismatch)) fence.connection(testnet.getId(), false);
            assertNull(reconciliation.tryCommitTestnetOpenPositions(testnet, proof, exact, "LONG", 10));
            verifyNoInteractions(accounts, positions);
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @Test
    void testnetOpenRecoveryOverlapsIndependentReadsAndCommitsOnlyAfterBoth() throws Exception {
        stubCommonFacts();
        var reconciliation = service();
        var testnet = credential();
        testnet.setRunMode("TESTNET");
        var both = new java.util.concurrent.CountDownLatch(2);
        when(gateway.queryAccountForPosition(any())).thenAnswer(inv -> {
            both.countDown();
            assertTrue(both.await(3, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return new ExchangeGateway.AccountSnapshot(BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO);
        });
        when(gateway.queryPositions(any(), isNull())).thenAnswer(inv -> {
            both.countDown();
            assertTrue(both.await(3, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return List.of();
        });
        try {
            assertTrue(reconciliation.refreshPositionsForOpenRecovery(testnet).isEmpty());
            verify(gateway).queryAccountForOpeningProtection(any());
            verify(gateway).queryPositionsForOpeningProtection(any());
            verify(accounts).insert(any(org.dromara.quant.account.domain.QuantAccountSnapshot.class));
            verify(gateway).queryAccountForPosition(any());
            verify(gateway).queryPositions(any(), isNull());
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @Test
    void testnetOpenRecoveryDoesNotCommitEitherFactIfAccountReadFails() {
        stubCommonFacts();
        var reconciliation = service();
        var testnet = credential();
        testnet.setRunMode("TESTNET");
        when(gateway.queryAccountForPosition(any())).thenThrow(new IllegalStateException("account read failed"));
        try {
            assertThrows(IllegalStateException.class, () -> reconciliation.refreshPositionsForOpenRecovery(testnet));
            verifyNoInteractions(accounts, positions);
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @Test
    void liveOpenRecoveryPreservesSerialAccountThenPositionRead() {
        stubCommonFacts();
        var reconciliation = service();
        try {
            reconciliation.refreshPositionsForOpenRecovery(credential());
            var ordered = inOrder(gateway);
            ordered.verify(gateway).queryAccountForPosition(any());
            ordered.verify(gateway).queryPositions(any(), isNull());
            verify(gateway, never()).queryAccountForOpeningProtection(any());
            verify(gateway, never()).queryPositionsForOpeningProtection(any());
        } finally { reconciliation.shutdownPositionSnapshotRetries(); }
    }

    @Test
    void openRecoveryRefreshesAndCommitsBothDirectionsInsteadOfUsingCachedFlatSnapshot() {
        stubCommonFacts();
        var reconciliation = service();
        var testnet = credential();
        testnet.setRunMode("TESTNET");
        var longLeg = new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, BigDecimal.TEN,
            BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null);
        var shortLeg = new ExchangeGateway.PositionSnapshot("BTCUSDT", "SHORT", BigDecimal.ONE.negate(), BigDecimal.TEN,
            BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null);
        when(gateway.queryPositions(any(), isNull())).thenReturn(List.of(), List.of(longLeg, shortLeg));
        var writes = new java.util.ArrayList<String>();
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            org.dromara.quant.position.domain.QuantPosition position = invocation.getArgument(0);
            assertEquals(1L, position.getCredentialId());
            assertEquals("BTCUSDT", position.getSymbol());
            assertEquals(BigDecimal.ONE, position.getQuantity());
            writes.add(position.getPositionSide());
            return 1;
        }).when(positions).insert(any(org.dromara.quant.position.domain.QuantPosition.class));
        try {
            assertTrue(reconciliation.runtimePositionSnapshot(testnet).isEmpty());
            assertEquals(List.of(longLeg, shortLeg), reconciliation.refreshPositionsForOpenRecovery(testnet));
            assertEquals(List.of("LONG", "SHORT"), writes);
            verify(gateway, times(2)).queryPositions(any(), isNull());
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void runtimeReconciliationReusesRecentCompleteAccountSnapshot() {
        stubCommonFacts();
        var reconciliation = service();

        reconciliation.refreshPositionsOnly(credential());
        var snapshots = reconciliation.runtimePositionSnapshot(credential());

        assertNotNull(snapshots);
        assertTrue(snapshots.isEmpty(), "an empty list is a complete confirmed-flat account snapshot");
        verify(gateway, times(1)).queryAccountForPosition(any());
        verify(gateway, times(1)).queryPositions(any(), isNull());
    }

    @Test
    void concurrentRuntimeReconciliationSharesOneAccountSnapshotFetch() throws Exception {
        stubCommonFacts();
        var reconciliation = service();
        var fetchStarted = new java.util.concurrent.CountDownLatch(1);
        var releaseFetch = new java.util.concurrent.CountDownLatch(1);
        when(gateway.queryAccountForPosition(any())).thenAnswer(invocation -> {
            fetchStarted.countDown();
            assertTrue(releaseFetch.await(3, java.util.concurrent.TimeUnit.SECONDS));
            return new ExchangeGateway.AccountSnapshot(BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO);
        });
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> reconciliation.runtimePositionSnapshot(credential()));
            assertTrue(fetchStarted.await(2, java.util.concurrent.TimeUnit.SECONDS));
            var second = executor.submit(() -> reconciliation.runtimePositionSnapshot(credential()));
            releaseFetch.countDown();
            assertTrue(first.get(5, java.util.concurrent.TimeUnit.SECONDS).isEmpty());
            assertTrue(second.get(5, java.util.concurrent.TimeUnit.SECONDS).isEmpty());
            verify(gateway, times(1)).queryAccountForPosition(any());
            verify(gateway, times(1)).queryPositions(any(), isNull());
        } finally {
            releaseFetch.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void privateStreamEventInvalidatesSharedRuntimeSnapshot() {
        stubCommonFacts();
        var reconciliation = service();
        reconciliation.refreshPositionsOnly(credential());

        reconciliation.invalidateRuntimePositionSnapshot(1L);
        reconciliation.runtimePositionSnapshot(credential());

        verify(gateway, times(2)).queryAccountForPosition(any());
        verify(gateway, times(2)).queryPositions(any(), isNull());
    }

    @Test
    void newerAccountEventDuringRestCollectionMustNotOverwriteLocalPositions() {
        stubCommonFacts();
        var reconciliation = service();
        var freshness = new LivePositionFreshness();
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "positionFreshness", freshness);
        when(gateway.queryPositions(any(), isNull())).thenAnswer(invocation -> {
            freshness.invalidate(1L);
            return List.of();
        });
        assertThrows(IllegalStateException.class, () -> reconciliation.refreshPositionsOnly(credential()));
        verifyNoInteractions(positions);
        verifyNoInteractions(accounts);
        assertFalse(freshness.fresh(1L));
    }

    @Test
    void olderNodeSnapshotMustNotOverwriteNewerPersistedWatermark() {
        stubCommonFacts();
        var reconciliation = service();
        var fence = mock(org.dromara.quant.reconcile.mapper.LivePositionSnapshotFenceMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "snapshotFence", fence);
        when(fence.lockAndRead(1L)).thenReturn(java.time.LocalDateTime.now().plusMinutes(5));
        assertThrows(IllegalStateException.class, () -> reconciliation.refreshPositionsOnly(credential()));
        verify(fence).ensure(1L);
        verifyNoInteractions(positions);
        verify(accounts, never()).insert(any(org.dromara.quant.account.domain.QuantAccountSnapshot.class));
        verify(fence, never()).advance(any(), any());
    }

    @Test
    void verifiedSnapshotAdvancesWatermarkWithinDatabaseTransaction() {
        stubCommonFacts();
        var reconciliation = service();
        var fence = mock(org.dromara.quant.reconcile.mapper.LivePositionSnapshotFenceMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "snapshotFence", fence);
        when(fence.advance(eq(1L), any())).thenAnswer(inv -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1;
        });
        reconciliation.refreshPositionsOnly(credential());
        verify(fence).ensure(1L);
        verify(fence).lockAndRead(1L);
        verify(fence).advance(eq(1L), any());
    }

    @Test
    void openRecoveryRetriesOnceAndNeverCommitsTheSupersededAccountSnapshot() {
        stubCommonFacts();
        var reconciliation = service();
        var testnet = credential();
        testnet.setRunMode("TESTNET");
        var old = new ExchangeGateway.PositionSnapshot("FRAXUSDT", "SHORT", new BigDecimal("-17952"), BigDecimal.TEN,
            BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null);
        var current = new ExchangeGateway.PositionSnapshot("FRAXUSDT", "SHORT", new BigDecimal("-9061"), BigDecimal.TEN,
            BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null);
        when(gateway.queryPositions(any(), isNull()))
            .thenAnswer(invocation -> {
                reconciliation.invalidateRuntimePositionSnapshot(1L);
                return List.of(old);
            }).thenReturn(List.of(current));
        try {
            assertEquals(List.of(current), reconciliation.refreshPositionsForOpenRecovery(testnet));
            verify(gateway, times(2)).queryPositions(any(), isNull());
            var inserted = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.position.domain.QuantPosition.class);
            verify(positions).insert(inserted.capture());
            assertEquals(new BigDecimal("9061"), inserted.getValue().getQuantity());
            assertEquals("SHORT", inserted.getValue().getPositionSide());
            verifyNoInteractions(errors);
            assertTrue(((java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(
                reconciliation, "positionRetryTasks")).isEmpty(), "immediate success must not also schedule a third read");
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void repeatingStreamRacesKeepRecoveryBlockedAndScheduleOneBoundedRetry() {
        stubCommonFacts();
        var reconciliation = service();
        var testnet = credential();
        testnet.setRunMode("TESTNET");
        when(gateway.queryPositions(any(), isNull())).thenAnswer(invocation -> {
            reconciliation.invalidateRuntimePositionSnapshot(1L);
            return List.of();
        });
        try {
            assertThrows(TradingReconciliationService.SnapshotSupersededException.class,
                () -> reconciliation.refreshPositionsForOpenRecovery(testnet));
            verify(gateway, times(2)).queryPositions(any(), isNull());
            verifyNoInteractions(errors, positions, accounts);
            var pending = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(
                reconciliation, "positionRetryTasks");
            assertEquals(1, pending.size());
            assertTrue(pending.containsKey(1L));
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void retrySeesANewFetchEvenWhenTheSharedFailedFutureHasNotBeenRemovedYet() {
        stubCommonFacts();
        var reconciliation = service();
        @SuppressWarnings("unchecked")
        var inFlight = (java.util.Map<Long, java.util.concurrent.CompletableFuture<?>>)
            org.springframework.test.util.ReflectionTestUtils.getField(reconciliation, "positionRefreshes");
        inFlight.put(1L, java.util.concurrent.CompletableFuture.failedFuture(
            new TradingReconciliationService.SnapshotSupersededException()));
        try {
            assertTrue(reconciliation.refreshPositionsForOpenRecovery(credential()).isEmpty());
            verify(gateway).queryPositions(any(), isNull());
            assertTrue(inFlight.isEmpty());
            verifyNoInteractions(errors);
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void openRecoveryDoesNotRetryAnOrdinaryExchangeFailureImmediately() {
        stubCommonFacts();
        var reconciliation = service();
        when(gateway.queryPositions(any(), isNull())).thenThrow(new IllegalStateException("exchange failure"));
        try {
            assertThrows(IllegalStateException.class, () -> reconciliation.refreshPositionsForOpenRecovery(credential()));
            verify(gateway).queryPositions(any(), isNull());
            verify(errors).record(1L, "exchange failure");
            verifyNoInteractions(positions, accounts);
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void supersededRestSnapshotDoesNotRecordAnExchangeFailureOrWriteOldPositions() {
        stubCommonFacts();
        var reconciliation = service();
        when(gateway.queryPositions(any(), isNull())).thenAnswer(invocation -> {
            reconciliation.invalidateRuntimePositionSnapshot(1L);
            return List.of();
        });
        assertThrows(TradingReconciliationService.SnapshotSupersededException.class,
            () -> reconciliation.refreshPositionsOnly(credential()));
        verifyNoInteractions(errors, positions, accounts);
    }

    @Test
    void supersededPositionSnapshotIncrementsRetryBackoffAndKeepsOneScheduledRetry() {
        stubCommonFacts();
        var reconciliation = service();
        when(gateway.queryPositions(any(), isNull())).thenAnswer(invocation -> {
            reconciliation.invalidateRuntimePositionSnapshot(1L);
            return List.of();
        });
        try {
            assertThrows(TradingReconciliationService.SnapshotSupersededException.class,
                () -> reconciliation.refreshPositionsOnly(credential()));

            @SuppressWarnings("unchecked")
            var attempts = (java.util.Map<Long, Integer>)
                org.springframework.test.util.ReflectionTestUtils.getField(reconciliation, "positionRetryAttempts");
            @SuppressWarnings("unchecked")
            var retries = (java.util.Map<Long, java.util.concurrent.ScheduledFuture<?>>)
                org.springframework.test.util.ReflectionTestUtils.getField(reconciliation, "positionRetryTasks");
            assertEquals(1, attempts.get(1L));
            assertEquals(1, retries.size());
            assertTrue(retries.containsKey(1L));
        } finally {
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void concurrentAccountSnapshotReadsShareOneInFlightRequest() throws Exception {
        var reconciliation = service();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(gateway.queryAccountForPosition(any())).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS));
            return new ExchangeGateway.AccountSnapshot(BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO);
        });
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var secondThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
        var secondStarted = new java.util.concurrent.CountDownLatch(1);
        try {
            var first = executor.submit(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                reconciliation, "queryAccountSnapshotShared", credential()));
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var second = executor.submit(() -> {
                secondThread.set(Thread.currentThread());
                secondStarted.countDown();
                return org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                    reconciliation, "queryAccountSnapshotShared", credential());
            });
            assertTrue(secondStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (secondThread.get().getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.sleep(1L);
            }
            assertEquals(Thread.State.WAITING, secondThread.get().getState(), "second request did not join the in-flight account read");
            release.countDown();
            assertEquals(first.get(5, java.util.concurrent.TimeUnit.SECONDS), second.get(5, java.util.concurrent.TimeUnit.SECONDS));
            verify(gateway, times(1)).queryAccountForPosition(any());
        } finally {
            release.countDown();
            executor.shutdownNow();
            reconciliation.shutdownPositionSnapshotRetries();
        }
    }

    @Test
    void positionSnapshotAndCapacityReservationUseSameCredentialRowLock() {
        stubCommonFacts();
        var reconciliation = service();
        var capacity = mock(org.dromara.quant.risk.mapper.OpenCapacityMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "openCapacityMapper", capacity);
        when(capacity.lockCredential(1L)).thenAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return List.of(1L);
        });
        reconciliation.refreshPositionsOnly(credential());
        verify(capacity).lockCredential(1L);
        verify(accounts).insert(any(org.dromara.quant.account.domain.QuantAccountSnapshot.class));
    }

    @Test
    void missingCapacityCredentialLockAbortsPositionWrite() {
        stubCommonFacts();
        var reconciliation = service();
        var capacity = mock(org.dromara.quant.risk.mapper.OpenCapacityMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "openCapacityMapper", capacity);
        when(capacity.lockCredential(1L)).thenReturn(List.of());
        assertThrows(IllegalStateException.class, () -> reconciliation.refreshPositionsOnly(credential()));
        verifyNoInteractions(accounts, positions);
    }

    @Test
    void olderSymbolSnapshotCannotRestorePositionAfterNewerFlatSnapshot() {
        var reconciliation = service();
        var fence = mock(org.dromara.quant.reconcile.mapper.LivePositionSnapshotFenceMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "snapshotFence", fence);
        when(fence.lockAndRead(1L)).thenReturn(java.time.LocalDateTime.now());
        var staleOpen = new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("0.25"), new BigDecimal("100"), new BigDecimal("101"), BigDecimal.ZERO,
            BigDecimal.ZERO, BigDecimal.TEN, 10, null, null);

        assertThrows(TradingReconciliationService.SnapshotSupersededException.class, () -> reconciliation.syncSymbolPositionSnapshot(credential(), "BTCUSDT", List.of(staleOpen),
            java.time.LocalDateTime.now().minusMinutes(1), 0L));

        verify(fence).ensure(1L);
        verify(positions, never()).insert(any(org.dromara.quant.position.domain.QuantPosition.class));
        verify(positions, never()).updateById(any(org.dromara.quant.position.domain.QuantPosition.class));
    }

    @Test
    void symbolSnapshotOnlyZerosThatSymbolsLocalPositions() {
        var reconciliation = service();
        when(positions.selectList(any())).thenReturn(List.of());
        var fence = mock(org.dromara.quant.reconcile.mapper.LivePositionSnapshotFenceMapper.class);
        var capacity = mock(org.dromara.quant.risk.mapper.OpenCapacityMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "snapshotFence", fence);
        org.springframework.test.util.ReflectionTestUtils.setField(reconciliation, "openCapacityMapper", capacity);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(fence.advance(eq(1L), any())).thenReturn(1);

        reconciliation.syncSymbolPositionSnapshot(credential(), "BTCUSDT", List.of(), java.time.LocalDateTime.now(), 0L);

        verify(positions).selectList(any());
        verify(capacity).lockCredential(1L);
        verify(fence).advance(eq(1L), any());
    }


    @Test
    void orderSnapshotReconciliationUsesAtomicMonotonicMergeInsteadOfBlindEntityUpdate() {
        var local = new org.dromara.quant.order.domain.QuantOrder();
        local.setId(88L);
        local.setCredentialId(1L);
        local.setSymbol("BTCUSDT");
        local.setExchangeOrderId(88L);
        local.setClientOrderId("client-88");
        local.setStatus("FILLED");
        local.setExecutedQuantity(BigDecimal.ONE);
        when(orders.selectOne(any())).thenReturn(local);
        when(orders.mergeExchangeFactIfMonotonic(any())).thenReturn(0);
        var stale = new ExchangeGateway.OrderSnapshot("BTCUSDT", 88L, "client-88", "BUY", "MARKET", "NEW",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, Instant.now(), null);

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncOrders", credential(), List.of(stale));

        var fact = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.order.domain.QuantOrder.class);
        verify(orders).mergeExchangeFactIfMonotonic(fact.capture());
        verify(orders, never()).updateById(any(org.dromara.quant.order.domain.QuantOrder.class));
        assertEquals("NEW", fact.getValue().getStatus());
        assertEquals(BigDecimal.ZERO, fact.getValue().getExecutedQuantity());
    }

    @Test
    void sameClientOrderIdDoesNotRebindDifferentExchangeOrderId() {
        initializeManualSyncMapperMetadata();
        when(orders.selectOne(any())).thenReturn(null, null);
        when(orders.insert(any(org.dromara.quant.order.domain.QuantOrder.class))).thenReturn(1);

        var snapshot = new ExchangeGateway.OrderSnapshot("BRUSDT", 272662089L, "client-272",
            "BUY", "MARKET", "FILLED", BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE,
            Instant.now(), BigDecimal.ONE, "LONG", Boolean.FALSE, Instant.now(), Boolean.FALSE);

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service(), "syncOrders", credential(), List.of(snapshot));

        var inserted = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.order.domain.QuantOrder.class);
        verify(orders).insert(inserted.capture());
        verify(orders, never()).mergeExchangeFactIfMonotonic(any(org.dromara.quant.order.domain.QuantOrder.class));
        assertEquals(272662089L, inserted.getValue().getExchangeOrderId());
        assertEquals("EXCHANGE_ORDER:BRUSDT:272662089", inserted.getValue().getIdempotencyKey());

        var queries = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(orders, times(2)).selectOne(queries.capture());
        assertTrue(queries.getAllValues().get(1).getSqlSegment().contains("exchange_order_id IS NULL"));
    }

    private void initializeManualSyncMapperMetadata() {
        var assistant = new org.apache.ibatis.builder.MapperBuilderAssistant(
            new com.baomidou.mybatisplus.core.MybatisConfiguration(), "manual-trading-sync-test");
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant, org.dromara.quant.order.domain.QuantOrder.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant, org.dromara.quant.account.domain.QuantTrade.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant, org.dromara.quant.position.domain.QuantPosition.class);
    }

    private ExchangeGateway.TradeSnapshot manualSyncFill(String symbol, long orderId) {
        return new ExchangeGateway.TradeSnapshot(symbol, 901L, orderId, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.now().minusSeconds(60), "USDT");
    }

    @Test
    void completedSymbolCommitsItsFillCursorBeforeAnotherSymbolHistoryFails() {
        stubCommonFacts();
        initializeManualSyncMapperMetadata();
        var btcOrder = new ExchangeGateway.OrderSnapshot("BTCUSDT", 801L, "btc-801", "BUY", "MARKET", "FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), BigDecimal.TEN);
        var ethOrder = new ExchangeGateway.OrderSnapshot("ETHUSDT", 802L, "eth-802", "BUY", "MARKET", "FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), BigDecimal.TEN);
        when(gateway.queryOrderHistory(any(), isNull(), any(), anyLong())).thenReturn(List.of(btcOrder, ethOrder));
        when(fillCursors.selectSymbols(1L)).thenReturn(List.of("BTCUSDT", "ETHUSDT"));
        when(fillCursors.selectLastCompleteTo(1L, "BTCUSDT"))
            .thenReturn(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
        when(fillCursors.selectLastCompleteTo(1L, "ETHUSDT")).thenReturn(null);
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenReturn(List.of());
        when(gateway.queryTrades(any(), eq("ETHUSDT"), any())).thenAnswer(call -> {
            ExchangeGateway.TimeRange window = call.getArgument(2);
            assertTrue(java.time.Duration.between(window.from(), window.to()).compareTo(java.time.Duration.ofDays(6)) <= 0);
            throw new IllegalStateException("history unavailable");
        });
        when(orders.selectOne(any())).thenReturn(null);

        assertThrows(IllegalStateException.class, () -> service().reconcileCredential(credential(), 24));

        verify(fillCursorService).advanceInterval(eq(1L), eq("BTCUSDT"), any(java.time.LocalDateTime.class), any(java.time.LocalDateTime.class));
        verify(fillCursorService, never()).advanceInterval(eq(1L), eq("ETHUSDT"), any(java.time.LocalDateTime.class), any(java.time.LocalDateTime.class));
        var persistedOrder = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.order.domain.QuantOrder.class);
        verify(orders, times(1)).insert(persistedOrder.capture());
        assertEquals("BTCUSDT", persistedOrder.getValue().getSymbol());
    }

    @Test
    void deferredHistoryOrderReadStillCommitsKnownSymbolFillCursor() {
        stubCommonFacts();
        when(fillCursors.selectSymbols(1L)).thenReturn(List.of("BTCUSDT"));
        when(fillCursors.selectLastCompleteTo(1L, "BTCUSDT"))
            .thenReturn(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
        when(gateway.queryOrderHistory(any(), isNull(), any(), anyLong())).thenThrow(
            new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException(
                "QUEUE_FULL", "BACKGROUND", 16, new int[]{0, 0, 0, 16}, 0L, 2_000L));
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenReturn(List.of());

        assertThrows(org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException.class,
            () -> service().reconcileCredential(credential(), 24));

        verify(fillCursorService).advanceInterval(eq(1L), eq("BTCUSDT"), any(java.time.LocalDateTime.class), any(java.time.LocalDateTime.class));
        var record = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.reconcile.domain.QuantReconcileRecord.class);
        verify(records).insert(record.capture());
        assertTrue(record.getValue().getDetailJson().contains("\"historyOrdersSyncDeferred\":true"));
    }

    @Test
    void manualSyncPersistsHistoricalOrdersWithoutReadingCurrentOpenOrders() {
        initializeManualSyncMapperMetadata();
        Instant orderUpdatedAt = Instant.now();
        ExchangeGateway.OrderSnapshot historicalOrder = new ExchangeGateway.OrderSnapshot("BTCUSDT", 303L, "client-303",
            "BUY", "MARKET", "FILLED", BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE,
            orderUpdatedAt, BigDecimal.TEN, "BOTH", false, orderUpdatedAt.minusSeconds(120));
        when(gateway.queryOrderHistory(any(), eq("BTCUSDT"), any(), anyLong())).thenReturn(List.of(historicalOrder));
        when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), eq(303L), any(), anyLong())).thenAnswer(invocation -> {
            var fill = manualSyncFill("BTCUSDT", 303L);
            ExchangeGateway.TimeRange range = invocation.getArgument(3);
            return !fill.time().isBefore(range.from()) && !fill.time().isAfter(range.to()) ? List.of(fill) : List.of();
        });
        when(orders.selectOne(any())).thenReturn(null);
        when(orders.insert(any(org.dromara.quant.order.domain.QuantOrder.class))).thenReturn(1);
        when(trades.selectOne(any())).thenReturn(null);
        when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class))).thenReturn(1);

        TradingReconciliationService.TradingDataSyncResult result = service().syncTradingData(credential(), "BTCUSDT");

        assertEquals(1, result.symbolCount());
        assertEquals(1, result.orderCount());
        assertEquals(1, result.tradeCount());
        verify(gateway, atLeastOnce()).queryOrderHistory(any(), eq("BTCUSDT"), any(), anyLong());
        verify(gateway, atLeastOnce()).queryTradesByOrder(any(), eq("BTCUSDT"), eq(303L), any(), eq(1000L));
        verify(gateway, never()).queryTrades(any(), any(), any());
        verify(gateway, never()).queryOrders(any(), any());
        verify(orders).insert(any(org.dromara.quant.order.domain.QuantOrder.class));
    }

    @Test
    void manualSyncDiscoversAndGroupsAllSymbolsFromAccountOrderHistory() {
        initializeManualSyncMapperMetadata();
        Instant orderUpdatedAt = Instant.now();
        ExchangeGateway.OrderSnapshot btcOrder = new ExchangeGateway.OrderSnapshot("BTCUSDT", 501L, "client-501",
            "BUY", "MARKET", "FILLED", BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE,
            orderUpdatedAt, BigDecimal.TEN, "BOTH", false, orderUpdatedAt.minusSeconds(60));
        ExchangeGateway.OrderSnapshot ethOrder = new ExchangeGateway.OrderSnapshot("ETHUSDT", 601L, "client-601",
            "SELL", "MARKET", "FILLED", BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE,
            orderUpdatedAt, BigDecimal.TEN, "BOTH", false, orderUpdatedAt.minusSeconds(60));
        when(gateway.queryOrderHistory(any(), isNull(), any(), anyLong())).thenReturn(List.of(btcOrder, ethOrder));
        when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), eq(501L), any(), anyLong())).thenReturn(List.of(
            new ExchangeGateway.TradeSnapshot("BTCUSDT", 901L, 501L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.ZERO, orderUpdatedAt.minusSeconds(30), "USDT")));
        when(gateway.queryTradesByOrder(any(), eq("ETHUSDT"), eq(601L), any(), anyLong())).thenReturn(List.of(
            new ExchangeGateway.TradeSnapshot("ETHUSDT", 902L, 601L, "SELL", BigDecimal.ONE, BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.ZERO, orderUpdatedAt.minusSeconds(30), "USDT")));
        when(orders.selectOne(any())).thenReturn(null);
        when(orders.insert(any(org.dromara.quant.order.domain.QuantOrder.class))).thenReturn(1);
        when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class))).thenReturn(1);

        TradingReconciliationService.TradingDataSyncResult result = service().syncTradingData(credential(), null);

        assertEquals(2, result.symbolCount());
        assertEquals(2, result.orderCount());
        assertEquals(2, result.tradeCount());
        verify(gateway, atLeast(13)).queryOrderHistory(any(), isNull(), any(), eq(1000L));
        verify(gateway, never()).queryOrderHistory(any(), anyString(), any(), anyLong());
        verify(gateway).queryTradesByOrder(any(), eq("BTCUSDT"), eq(501L), any(), eq(1000L));
        verify(gateway).queryTradesByOrder(any(), eq("ETHUSDT"), eq(601L), any(), eq(1000L));
        verify(gateway, never()).queryTrades(any(), any(), any());
        verify(tradeCycleProjection).projectNow(1L, "BTCUSDT");
        verify(tradeCycleProjection).projectNow(1L, "ETHUSDT");
    }

    @Test
    void manualSyncQueriesNinetyDayOrdersBeforeQueryingTheirFills() {
        initializeManualSyncMapperMetadata();
        Instant beforeSync = Instant.now();
        ExchangeGateway.OrderSnapshot order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 404L, "client-404",
            "BUY", "MARKET", "FILLED", BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE,
            Instant.now(), BigDecimal.TEN, "BOTH", false, beforeSync.minusSeconds(120));
        when(gateway.queryOrderHistory(any(), eq("BTCUSDT"), any(), anyLong())).thenReturn(List.of(order));
        when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), eq(404L), any(), anyLong()))
            .thenReturn(List.of(manualSyncFill("BTCUSDT", 404L)));
        when(orders.selectOne(any())).thenReturn(null);
        when(orders.insert(any(org.dromara.quant.order.domain.QuantOrder.class))).thenReturn(1);
        when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class))).thenReturn(1);

        service().syncTradingData(credential(), "BTCUSDT");

        var orderRanges = org.mockito.ArgumentCaptor.forClass(ExchangeGateway.TimeRange.class);
        verify(gateway, atLeast(13)).queryOrderHistory(any(), eq("BTCUSDT"), orderRanges.capture(), anyLong());
        verify(gateway, atLeastOnce()).queryTradesByOrder(any(), eq("BTCUSDT"), eq(404L), any(), eq(1000L));
        verify(gateway, never()).queryTrades(any(), any(), any());
        List<ExchangeGateway.TimeRange> queriedRanges = orderRanges.getAllValues();
        assertTrue(queriedRanges.getFirst().from().isAfter(beforeSync.minus(java.time.Duration.ofDays(90)).plusSeconds(50)));
        assertTrue(queriedRanges.stream().allMatch(range ->
            java.time.Duration.between(range.from(), range.to()).compareTo(java.time.Duration.ofDays(7)) < 0));
        assertTrue(java.time.Duration.between(queriedRanges.getFirst().from(),
            queriedRanges.getLast().to()).compareTo(java.time.Duration.ofDays(89)) > 0);
    }
    @Test
    void manualSyncUsesAccountTradeWindowsWhenManyOrdersWouldDuplicateReads() {
        initializeManualSyncMapperMetadata();
        Instant now = Instant.now();
        List<ExchangeGateway.OrderSnapshot> ordersForSymbol = new java.util.ArrayList<>();
        for (long orderId = 1; orderId <= 20; orderId++) {
            ordersForSymbol.add(new ExchangeGateway.OrderSnapshot("BTCUSDT", 5000L + orderId, "client-" + orderId,
                "BUY", "MARKET", "FILLED", BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE,
                now, BigDecimal.TEN, "BOTH", false, now.minusSeconds(120)));
        }
        when(gateway.queryOrderHistory(any(), eq("BTCUSDT"), any(), anyLong())).thenReturn(ordersForSymbol);
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenReturn(List.of());
        when(fillCursors.selectLastCompleteTo(1L, "BTCUSDT")).thenReturn(null);
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive(),
                "manual fill cursor must advance in the same transaction as persisted fills");
            return null;
        }).when(fillCursorService).advanceInterval(eq(1L), eq("BTCUSDT"), any(java.time.LocalDateTime.class), any(java.time.LocalDateTime.class));
        when(orders.selectOne(any())).thenReturn(null);
        when(orders.insert(any(org.dromara.quant.order.domain.QuantOrder.class))).thenReturn(1);

        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive(),
                "lease fencing check must hold the lease row lock in the fact-write transaction");
            return null;
        }).when(historyLease).assertOwnedForCommit();

        TradingReconciliationService.TradingDataSyncResult result = service().syncTradingData(credential(), "BTCUSDT");

        assertEquals(20, result.orderCount());
        verify(historyLease).assertOwnedForCommit();
        verify(gateway, atLeast(13)).queryTrades(any(), eq("BTCUSDT"), any());
        verify(gateway, never()).queryTradesByOrder(any(), any(), any(), any(), any());
        verify(fillCursorService).advanceInterval(eq(1L), eq("BTCUSDT"), any(java.time.LocalDateTime.class), any(java.time.LocalDateTime.class));
    }

    @Test
    void manualSyncReportsWhenAnotherNodeOwnsTheTradeHistoryLease() {
        initializeManualSyncMapperMetadata();
        Instant now = Instant.now();
        when(gateway.queryOrderHistory(any(), eq("BTCUSDT"), any(), anyLong())).thenReturn(List.of(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 6101L, "client-6101", "BUY", "MARKET", "FILLED",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, now, BigDecimal.TEN, "BOTH", false, now.minusSeconds(60))));
        TradingReconciliationService reconciliation = service();
        when(historyLeases.acquire(1L, "BTCUSDT")).thenReturn(null);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> reconciliation.syncTradingData(credential(), "BTCUSDT"));

        assertTrue(failure.getMessage().contains("已有成交历史同步任务正在执行"));
        verify(gateway, never()).queryTrades(any(), eq("BTCUSDT"), any());
    }

    @Test
    void periodicSyncSkipsASymbolOwnedByAnotherCollector() {
        TradingReconciliationService reconciliation = service();
        when(fillCursors.selectSymbols(1L)).thenReturn(List.of("BTCUSDT"));
        when(orders.selectHistoricalSymbolsByCredential(1L)).thenReturn(List.of());
        when(historyLeases.acquire(1L, "BTCUSDT")).thenReturn(null);

        Integer backlog = org.springframework.test.util.ReflectionTestUtils.invokeMethod(reconciliation,
            "syncHistoricalSymbolFacts", credential(), null, List.of(), List.of(), List.of(),
            new ExchangeGateway.TimeRange(Instant.now().minusSeconds(3600), Instant.now()));

        assertEquals(1, backlog);
        verify(gateway, never()).queryTrades(any(), eq("BTCUSDT"), any());
    }

    @Test
    void manualSyncDoesNotAdvanceFillCursorWhenStoredCursorPredatesCollectedWindow() {
        initializeManualSyncMapperMetadata();
        Instant now = Instant.now();
        List<ExchangeGateway.OrderSnapshot> ordersForSymbol = new java.util.ArrayList<>();
        for (long orderId = 1; orderId <= 20; orderId++) {
            ordersForSymbol.add(new ExchangeGateway.OrderSnapshot("BTCUSDT", 6000L + orderId, "client-" + orderId,
                "BUY", "MARKET", "FILLED", BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE,
                now, BigDecimal.TEN, "BOTH", false, now.minusSeconds(120)));
        }
        when(gateway.queryOrderHistory(any(), eq("BTCUSDT"), any(), anyLong())).thenReturn(ordersForSymbol);
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenReturn(List.of());
        when(fillCursors.selectLastCompleteTo(1L, "BTCUSDT"))
            .thenReturn(java.time.LocalDateTime.ofInstant(now.minus(java.time.Duration.ofDays(120)), java.time.ZoneOffset.UTC));
        when(orders.selectOne(any())).thenReturn(null);
        when(orders.insert(any(org.dromara.quant.order.domain.QuantOrder.class))).thenReturn(1);

        service().syncTradingData(credential(), "BTCUSDT");

        verify(fillCursorService, never()).advanceInterval(eq(1L), eq("BTCUSDT"), any(java.time.LocalDateTime.class), any(java.time.LocalDateTime.class));
    }

    @Test
    void persistsBinanceFillPositionSideOnTheTradeLedger() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 701L, 702L, "SELL", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:00:00Z"), "USDT", "SHORT");
        when(orders.selectOne(any())).thenReturn(null);
        when(trades.selectOne(any())).thenReturn(null);
        when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class))).thenAnswer(invocation -> {
            var trade = invocation.getArgument(0, org.dromara.quant.account.domain.QuantTrade.class);
            assertEquals("SHORT", trade.getPositionSide());
            return 1;
        });

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncTrades", credential(), List.of(fill));

        verify(trades).insert(any(org.dromara.quant.account.domain.QuantTrade.class));
    }

    @Test
    void persistsTenDecimalFinancialFactsInMainTradeLedgerWithoutRounding() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 704L, 705L, "BUY",
            new BigDecimal("0.0000000123"), new BigDecimal("0.0000000123"),
            new BigDecimal("0.0000000123"), new BigDecimal("-0.0000000123"),
            Instant.parse("2026-10-17T00:00:00Z"), "USDT");
        when(orders.selectOne(any())).thenReturn(null);
        when(trades.selectOne(any())).thenReturn(null);
        when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class))).thenAnswer(invocation -> {
            var trade = invocation.getArgument(0, org.dromara.quant.account.domain.QuantTrade.class);
            assertEquals(0, new BigDecimal("0.0000000123").compareTo(trade.getQuantity()));
            assertEquals(0, new BigDecimal("0.0000000123").compareTo(trade.getPrice()));
            assertEquals(0, new BigDecimal("0.0000000123").compareTo(trade.getCommission()));
            assertEquals(0, new BigDecimal("-0.0000000123").compareTo(trade.getRealizedPnl()));
            return 1;
        });

        Integer accepted = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service(), "syncTrades", credential(), List.of(fill));

        assertEquals(1, accepted);
        verify(trades).insert(any(org.dromara.quant.account.domain.QuantTrade.class));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "BTCUSDT")
    void backfillsExactOrderFactsForExistingFillsWhenHistoryIsEmpty(String requestedSymbol) {
        initializeManualSyncMapperMetadata();
        when(gateway.queryOrderHistory(any(), eq(requestedSymbol), any(), anyLong())).thenReturn(List.of());
        when(tradeHistory.selectSymbolsWithMissingOrderFacts(eq(1L), any())).thenReturn(List.of("BTCUSDT"));
        when(tradeHistory.selectOrderIdsMissingOrderFacts(eq(1L), eq("BTCUSDT"), any(), eq(0L), eq(100)))
            .thenReturn(List.of(703L), List.of());
        Instant created = Instant.now().minusSeconds(120);
        var exactOrder = new ExchangeGateway.OrderSnapshot("BTCUSDT", 703L, "client-703", "SELL", "MARKET", "FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, created.plusSeconds(60), BigDecimal.TEN, "SHORT", false, created);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(703L), isNull())).thenAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return exactOrder;
        });
        when(orders.selectOne(any())).thenReturn(null);
        when(orders.insert(any(org.dromara.quant.order.domain.QuantOrder.class))).thenReturn(1);
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return null;
        }).when(historyLease).assertOwnedForCommit();

        TradingReconciliationService.TradingDataSyncResult result = service().syncTradingData(credential(), requestedSymbol);

        assertEquals(1, result.symbolCount());
        assertEquals(1, result.orderCount());
        assertEquals(0, result.tradeCount());
        verify(gateway).queryOrder(any(), eq("BTCUSDT"), eq(703L), isNull());
        verify(gateway, never()).queryTradesByOrder(any(), any(), any(), any(), anyLong());
        verifyNoInteractions(fillCursorService);
        verify(historyLease).assertOwnedForCommit();
        verify(tradeCycleProjection).projectNow(1L, "BTCUSDT");
        var inserted = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.order.domain.QuantOrder.class);
        verify(orders).insert(inserted.capture());
        assertEquals("SHORT", inserted.getValue().getPositionSide());
        assertEquals(Boolean.FALSE, inserted.getValue().getReduceOnly());
    }

    @Test
    void rejectsMismatchedExactOrderWhenBackfillingFromExistingFills() {
        when(gateway.queryOrderHistory(any(), eq("BTCUSDT"), any(), anyLong())).thenReturn(List.of());
        when(tradeHistory.selectOrderIdsMissingOrderFacts(eq(1L), eq("BTCUSDT"), any(), eq(0L), eq(100)))
            .thenReturn(List.of(703L));
        var differentOrder = new ExchangeGateway.OrderSnapshot("BTCUSDT", 704L, "client-704", "BUY", "LIMIT", "NEW",
            BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ZERO, Instant.now());
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(703L), isNull())).thenReturn(differentOrder);

        var failure = assertThrows(IllegalStateException.class, () -> service().syncTradingData(credential(), "BTCUSDT"));

        assertTrue(failure.getMessage().contains("不匹配的订单 ID"));
        verifyNoInteractions(orders, fillCursorService, tradeCycleProjection);
    }

    @Test
    void liveMainTradeKeepsStrategyAttributionNullWhenStrategyFillAllocationConflicts() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 801L, 802L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:00:00Z"), "USDT");
        var sourceOrder = new org.dromara.quant.order.domain.QuantOrder();
        sourceOrder.setId(803L);
        sourceOrder.setCredentialId(1L);
        sourceOrder.setSymbol("BTCUSDT");
        sourceOrder.setExchangeOrderId(802L);
        sourceOrder.setStrategyId(30L);
        sourceOrder.setStrategyInstanceId(40L);
        when(orders.selectOne(any())).thenReturn(sourceOrder);
        when(trades.selectOne(any())).thenReturn(null);
        when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class))).thenReturn(1);
        when(fillJournal.attribute(fill, null, 1L)).thenReturn("WAITING_ORDER");
        when(fillJournal.attribute(fill, sourceOrder, 1L)).thenReturn("CONFLICT");

        Integer accepted = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service(), "syncTrades", credential(), List.of(fill));

        assertEquals(1, accepted);
        var inserted = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.account.domain.QuantTrade.class);
        verify(trades).insert(inserted.capture());
        assertNull(inserted.getValue().getStrategyId());
        assertNull(inserted.getValue().getStrategyInstanceId());
        verify(trades, never()).updateById(any(org.dromara.quant.account.domain.QuantTrade.class));
        verify(fillJournal).attribute(fill, sourceOrder, 1L);
    }

    @Test
    void liveMainTradeRefreshesInMemoryAttributionAfterJournalConfirmsAtomicBackfill() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 804L, 805L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:00:00Z"), "USDT");
        var sourceOrder = new org.dromara.quant.order.domain.QuantOrder();
        sourceOrder.setId(806L);
        sourceOrder.setCredentialId(1L);
        sourceOrder.setSymbol("BTCUSDT");
        sourceOrder.setExchangeOrderId(805L);
        sourceOrder.setStrategyId(30L);
        sourceOrder.setStrategyInstanceId(40L);
        when(orders.selectOne(any())).thenReturn(sourceOrder);
        when(trades.selectOne(any())).thenReturn(null);
        when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class))).thenReturn(1);
        when(fillJournal.attribute(fill, null, 1L)).thenReturn("WAITING_ORDER");
        when(fillJournal.attribute(fill, sourceOrder, 1L)).thenReturn("ATTRIBUTED");

        Integer accepted = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service(), "syncTrades", credential(), List.of(fill));

        assertEquals(1, accepted);
        var inserted = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.account.domain.QuantTrade.class);
        verify(trades).insert(inserted.capture());
        assertEquals(30L, inserted.getValue().getStrategyId());
        assertEquals(40L, inserted.getValue().getStrategyInstanceId());
        verify(trades, never()).updateById(any(org.dromara.quant.account.domain.QuantTrade.class));
    }

    @Test
    void conflictingExistingMainTradeStrategyOwnershipIsQuarantinedWithoutClearingHistoricalOwner() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 807L, 808L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:00:00Z"), "USDT");
        var sourceOrder = new org.dromara.quant.order.domain.QuantOrder();
        sourceOrder.setId(809L);
        sourceOrder.setCredentialId(1L);
        sourceOrder.setSymbol("BTCUSDT");
        sourceOrder.setExchangeOrderId(808L);
        sourceOrder.setStrategyId(30L);
        sourceOrder.setStrategyInstanceId(40L);
        var existing = new org.dromara.quant.account.domain.QuantTrade();
        existing.setId(810L);
        existing.setCredentialId(1L);
        existing.setStrategyId(99L);
        existing.setStrategyInstanceId(98L);
        existing.setSymbol("BTCUSDT");
        existing.setExchangeTradeId(807L);
        existing.setExchangeOrderId(808L);
        existing.setSide("BUY");
        existing.setPositionSide("BOTH");
        existing.setQuantity(BigDecimal.ONE);
        existing.setPrice(BigDecimal.TEN);
        existing.setCommission(new BigDecimal("0.01"));
        existing.setCommissionAsset("USDT");
        existing.setRealizedPnl(BigDecimal.ZERO);
        existing.setTradeTime(java.time.LocalDateTime.ofInstant(fill.time(), java.time.ZoneOffset.UTC));
        when(orders.selectOne(any())).thenReturn(sourceOrder);
        when(trades.selectOne(any())).thenReturn(existing);
        when(fillJournal.attribute(fill, null, 1L)).thenReturn("CAPTURED");

        Integer accepted = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service(), "syncTrades", credential(), List.of(fill));

        assertEquals(0, accepted);
        assertEquals(99L, existing.getStrategyId());
        assertEquals(98L, existing.getStrategyInstanceId());
        verify(fillJournal).quarantineConflict(eq(1L), eq("BTCUSDT"), eq(807L),
            contains("策略归属与已持久化的所有权信息冲突"));
        verify(fillJournal, never()).attribute(fill, sourceOrder, 1L);
        verify(trades, never()).updateById(any(org.dromara.quant.account.domain.QuantTrade.class));
    }

    @Test
    void incompleteLiveFillIsJournaledAndNeverWrittenAsZeroValuedTrade() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 501L, 202L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            null, null, Instant.parse("2026-10-17T00:00:00Z"), null);
        when(orders.selectOne(any())).thenReturn(null);

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncTrades", credential(), List.of(fill));

        verify(fillJournal).attribute(fill, null, 1L);
        verify(trades, never()).insert(any(org.dromara.quant.account.domain.QuantTrade.class));
        verify(trades, never()).updateById(any(org.dromara.quant.account.domain.QuantTrade.class));
    }

    @Test
    void bulkPositionsKeepBothDirectionsAndStillConfirmStaleRowsFlat() {
        initializeManualSyncMapperMetadata();
        var old = new org.dromara.quant.position.domain.QuantPosition();
        old.setId(100L);
        old.setCredentialId(1L);
        old.setSymbol("BTCUSDT");
        old.setPositionSide("SHORT");
        var stale = new org.dromara.quant.position.domain.QuantPosition();
        stale.setId(101L);
        stale.setSymbol("ETHUSDT");
        stale.setPositionSide("LONG");
        stale.setQuantity(BigDecimal.ONE);
        when(positions.selectList(any())).thenReturn(List.of(old), List.of(old, stale));
        var snapshots = List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "BOTH", BigDecimal.TEN.negate(), null, null, null, null, null, 5, null, null),
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, null, null, null, null, null, 5, null, null));
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncPositions", credential(), snapshots);
        verify(positions, never()).selectOne(any());
        verify(positions, times(2)).selectList(any());
        verify(positions).updateById(old);
        assertEquals(BigDecimal.TEN, old.getQuantity());
        verify(positions).insert(any(org.dromara.quant.position.domain.QuantPosition.class));
        verify(state).markClosedByPositionId(101L);
        assertEquals(BigDecimal.ZERO, stale.getQuantity());
    }

    @Test
    void oneHundredNewFillsReadOrdersAndTradeIdentitiesOncePerPage() {
        initializeManualSyncMapperMetadata();
        var fills = java.util.stream.LongStream.rangeClosed(1, 100).mapToObj(id ->
            new ExchangeGateway.TradeSnapshot("BTCUSDT", id, id + 100L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
                new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:01:00Z"), "USDT")).toList();
        when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class))).thenReturn(1);
        Integer accepted = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncTrades", credential(), fills);
        assertEquals(100, accepted);
        verify(orders).selectList(any());
        verify(trades).selectList(any());
        verify(orders, never()).selectOne(any());
        verify(trades, never()).selectOne(any());
        verify(trades, times(100)).insert(any(org.dromara.quant.account.domain.QuantTrade.class));
    }

    @Test
    void incompleteTestnetFillIsJournaledAndDoesNotAbortCompleteFills() {
        initializeManualSyncMapperMetadata();
        var incomplete = new ExchangeGateway.TradeSnapshot("JCTUSDT", 502L, 203L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            null, null, Instant.parse("2026-10-17T00:00:00Z"), null);
        var complete = new ExchangeGateway.TradeSnapshot("JCTUSDT", 503L, 204L, "SELL", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:01:00Z"), "USDT");
        var testnetCredential = credential();
        testnetCredential.setRunMode("TESTNET");
        when(orders.selectOne(any())).thenReturn(null, null);
        when(trades.selectOne(any())).thenReturn(null);
        when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class))).thenReturn(1);

        Integer accepted = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service(), "syncTrades", testnetCredential, List.of(incomplete, complete));

        assertEquals(1, accepted);
        verify(fillJournal).attribute(incomplete, null, 1L);
        verify(fillJournal).attributeIfPresent(complete, null, 1L);
        verify(trades).insert(any(org.dromara.quant.account.domain.QuantTrade.class));
        verify(trades, never()).updateById(any(org.dromara.quant.account.domain.QuantTrade.class));
    }

    @Test
    void duplicateTradeRecoveryUsesSymbolScopedIdentityForLiveFill() {
        initializeManualSyncMapperMetadata();
        var fill = new ExchangeGateway.TradeSnapshot("ETHUSDT", 9001L, 902L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:00:00Z"), "USDT");
        var winner = new org.dromara.quant.account.domain.QuantTrade();
        winner.setId(77L);
        winner.setCredentialId(1L);
        winner.setSymbol("ETHUSDT");
        winner.setExchangeTradeId(9001L);
        winner.setExchangeOrderId(902L);
        winner.setSide("BUY");
        winner.setQuantity(BigDecimal.ONE);
        winner.setPrice(BigDecimal.TEN);
        winner.setCommission(new BigDecimal("0.01"));
        winner.setCommissionAsset("USDT");
        winner.setRealizedPnl(BigDecimal.ZERO);
        winner.setTradeTime(java.time.LocalDateTime.ofInstant(fill.time(), java.time.ZoneOffset.UTC));
        when(orders.selectOne(any())).thenReturn(null);
        when(trades.selectOne(any())).thenReturn(null, winner);
        when(trades.insert(any(org.dromara.quant.account.domain.QuantTrade.class)))
            .thenThrow(new DuplicateKeyException("uk_quant_trade"));
        when(fillJournal.attribute(fill, null, 1L)).thenReturn("CAPTURED");

        Integer accepted = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service(), "syncTrades", credential(), List.of(fill));

        assertEquals(1, accepted);
        verify(fillJournal).attribute(fill, null, 1L);
        verify(fillJournal, never()).quarantineConflict(any(), any(), any(), any());
        var tradeQueries = org.mockito.ArgumentCaptor.forClass(
            com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(trades, times(2)).selectOne(tradeQueries.capture());
        String duplicateKeyReadSql = tradeQueries.getAllValues().get(1).getSqlSegment().toUpperCase(java.util.Locale.ROOT);
        assertTrue(duplicateKeyReadSql.contains("EXCHANGE_TRADE_ID"), duplicateKeyReadSql);
        assertTrue(duplicateKeyReadSql.contains("CREDENTIAL_ID"), duplicateKeyReadSql);
        assertTrue(duplicateKeyReadSql.contains("SYMBOL"), duplicateKeyReadSql);
        assertTrue(duplicateKeyReadSql.trim().endsWith("FOR UPDATE"), duplicateKeyReadSql);
        verify(trades, never()).updateById(any(org.dromara.quant.account.domain.QuantTrade.class));
    }

    @Test
    void replayCannotOverwriteImmutableTradeFactsOrFundingFee() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:00:00Z"), "USDT");
        var local = new org.dromara.quant.account.domain.QuantTrade();
        local.setId(77L);
        local.setCredentialId(1L);
        local.setSymbol("BTCUSDT");
        local.setExchangeTradeId(101L);
        local.setExchangeOrderId(202L);
        local.setSide("BUY");
        local.setQuantity(BigDecimal.ONE);
        local.setPrice(BigDecimal.TEN);
        local.setCommission(new BigDecimal("0.01"));
        local.setCommissionAsset("USDT");
        local.setRealizedPnl(BigDecimal.ZERO);
        local.setTradeTime(java.time.LocalDateTime.ofInstant(fill.time(), java.time.ZoneOffset.UTC));
        local.setFundingFee(new BigDecimal("0.25"));
        when(trades.selectOne(any())).thenReturn(local);

        var reconciliation = service();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(reconciliation, "syncTrades", credential(), List.of(fill));

        assertEquals(new BigDecimal("0.25"), local.getFundingFee());
        verify(trades, never()).updateById(any(org.dromara.quant.account.domain.QuantTrade.class));
    }

    @Test
    void localTradeConflictIsQuarantinedAndDoesNotAbortRawFillEvidence() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 601L, 202L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:00:00Z"), "USDT");
        var local = new org.dromara.quant.account.domain.QuantTrade();
        local.setId(77L);
        local.setCredentialId(1L);
        local.setSymbol("BTCUSDT");
        local.setExchangeTradeId(601L);
        local.setExchangeOrderId(202L);
        local.setSide("BUY");
        local.setQuantity(BigDecimal.ONE);
        local.setPrice(new BigDecimal("11"));
        local.setCommission(new BigDecimal("0.01"));
        local.setRealizedPnl(BigDecimal.ZERO);
        local.setTradeTime(java.time.LocalDateTime.ofInstant(fill.time(), java.time.ZoneOffset.UTC));
        when(trades.selectOne(any())).thenReturn(local);
        when(orders.selectOne(any())).thenReturn(null);

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncTrades", credential(), List.of(fill));

        var sequence = inOrder(fillJournal);
        sequence.verify(fillJournal).attribute(fill, null, 1L);
        sequence.verify(fillJournal).quarantineConflict(eq(1L), eq("BTCUSDT"), eq(601L), contains("conflictingFields=price"));
        verify(trades, never()).updateById(any(org.dromara.quant.account.domain.QuantTrade.class));
    }

    @Test
    void commissionAssetAndRealizedPnlConflictsAreQuarantinedWithoutUpdatingMainTradeLedger() {
        var assetFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 701L, 202L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:00:00Z"), "BNB");
        var pnlFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 702L, 203L, "BUY", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("0.01"), BigDecimal.ZERO,
            Instant.parse("2026-10-17T00:01:00Z"), "USDT");

        var storedAsset = new org.dromara.quant.account.domain.QuantTrade();
        storedAsset.setId(77L);
        storedAsset.setCredentialId(1L);
        storedAsset.setSymbol("BTCUSDT");
        storedAsset.setExchangeTradeId(701L);
        storedAsset.setExchangeOrderId(202L);
        storedAsset.setSide("BUY");
        storedAsset.setQuantity(BigDecimal.ONE);
        storedAsset.setPrice(BigDecimal.TEN);
        storedAsset.setCommission(new BigDecimal("0.01"));
        storedAsset.setCommissionAsset("USDT");
        storedAsset.setRealizedPnl(BigDecimal.ZERO);
        storedAsset.setTradeTime(java.time.LocalDateTime.ofInstant(assetFill.time(), java.time.ZoneOffset.UTC));

        var storedPnl = new org.dromara.quant.account.domain.QuantTrade();
        storedPnl.setId(78L);
        storedPnl.setCredentialId(1L);
        storedPnl.setSymbol("BTCUSDT");
        storedPnl.setExchangeTradeId(702L);
        storedPnl.setExchangeOrderId(203L);
        storedPnl.setSide("BUY");
        storedPnl.setQuantity(BigDecimal.ONE);
        storedPnl.setPrice(BigDecimal.TEN);
        storedPnl.setCommission(new BigDecimal("0.01"));
        storedPnl.setCommissionAsset("USDT");
        storedPnl.setRealizedPnl(new BigDecimal("0.25"));
        storedPnl.setTradeTime(java.time.LocalDateTime.ofInstant(pnlFill.time(), java.time.ZoneOffset.UTC));

        when(trades.selectList(any())).thenReturn(List.of(storedPnl, storedAsset));

        var reconciliation = service();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(reconciliation, "syncTrades", credential(),
            List.of(assetFill, pnlFill));

        verify(fillJournal).quarantineConflict(eq(1L), eq("BTCUSDT"), eq(701L), contains("conflictingFields=commissionAsset"));
        verify(fillJournal).quarantineConflict(eq(1L), eq("BTCUSDT"), eq(702L), contains("conflictingFields=realizedPnl"));
        verify(trades, never()).updateById(any(org.dromara.quant.account.domain.QuantTrade.class));
        assertEquals("USDT", storedAsset.getCommissionAsset());
        assertEquals(BigDecimal.ZERO, storedAsset.getRealizedPnl());
        assertEquals("USDT", storedPnl.getCommissionAsset());
        assertEquals(new BigDecimal("0.25"), storedPnl.getRealizedPnl());
        verifyNoInteractions(fillCursors, fillCursorService);
    }

    @Test
    void tradeTimeWithFractionalSecondsMatchesMysqlDatetimeRounding() {
        Instant incomingTime = Instant.parse("2026-10-16T11:55:32.794Z");
        var fill = new ExchangeGateway.TradeSnapshot("BATUSDT", 72167948L, 366327650L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, incomingTime, "USDT");
        var local = new org.dromara.quant.account.domain.QuantTrade();
        local.setId(79L);
        local.setCredentialId(1L);
        local.setSymbol("BATUSDT");
        local.setExchangeTradeId(72167948L);
        local.setExchangeOrderId(366327650L);
        local.setSide("BUY");
        local.setQuantity(BigDecimal.ONE);
        local.setPrice(BigDecimal.TEN);
        local.setCommission(new BigDecimal("0.01"));
        local.setCommissionAsset("USDT");
        local.setRealizedPnl(BigDecimal.ZERO);
        local.setTradeTime(java.time.LocalDateTime.of(2026, 10, 16, 11, 55, 33));
        when(trades.selectOne(any())).thenReturn(local);
        when(orders.selectOne(any())).thenReturn(null);

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncTrades", credential(), List.of(fill));

        verify(fillJournal, never()).quarantineConflict(any(), any(), any(), any());
        verify(trades, never()).updateById(any(org.dromara.quant.account.domain.QuantTrade.class));
    }

    @Test
    void tradeTimeConflictReportsPersistedAndBinanceUtcTimes() {
        Instant incomingTime = Instant.parse("2026-10-17T00:00:00Z");
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 102L, 203L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, incomingTime, "USDT");
        var local = new org.dromara.quant.account.domain.QuantTrade();
        local.setId(78L);
        local.setCredentialId(1L);
        local.setSymbol("BTCUSDT");
        local.setExchangeTradeId(102L);
        local.setExchangeOrderId(203L);
        local.setSide("BUY");
        local.setQuantity(BigDecimal.ONE);
        local.setPrice(BigDecimal.TEN);
        local.setCommission(new BigDecimal("0.01"));
        local.setRealizedPnl(BigDecimal.ZERO);
        local.setTradeTime(java.time.LocalDateTime.of(2026, 10, 17, 8, 0, 0));
        when(trades.selectOne(any())).thenReturn(local);

        var testnetCredential = credential();
        testnetCredential.setRunMode("TESTNET");
        IllegalStateException conflict = assertThrows(IllegalStateException.class,
            () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncTrades", testnetCredential, List.of(fill)));

        assertTrue(conflict.getMessage().contains("conflictingFields=tradeTime"));
        assertTrue(conflict.getMessage().contains("persistedTradeTime=2026-10-17T08:00"));
        assertTrue(conflict.getMessage().contains("incomingTradeTimeUtc=2026-10-17T00:00"));
        assertTrue(conflict.getMessage().contains("timeDeltaSeconds=-28800"));
        verify(trades, never()).updateById(any(org.dromara.quant.account.domain.QuantTrade.class));
    }

    @Test
    void conflictingReplayCannotRewriteExistingTradePrice() {
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:00:00Z"), "USDT");
        var local = new org.dromara.quant.account.domain.QuantTrade();
        local.setId(77L);
        local.setCredentialId(1L);
        local.setSymbol("BTCUSDT");
        local.setExchangeTradeId(101L);
        local.setExchangeOrderId(202L);
        local.setSide("BUY");
        local.setQuantity(BigDecimal.ONE);
        local.setPrice(new BigDecimal("11"));
        local.setCommission(new BigDecimal("0.01"));
        local.setRealizedPnl(BigDecimal.ZERO);
        local.setTradeTime(java.time.LocalDateTime.ofInstant(fill.time(), java.time.ZoneOffset.UTC));
        when(trades.selectOne(any())).thenReturn(local);

        var testnetCredential = credential();
        testnetCredential.setRunMode("TESTNET");
        IllegalStateException conflict = assertThrows(IllegalStateException.class,
            () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncTrades", testnetCredential, List.of(fill)));

        assertTrue(conflict.getMessage().contains("conflictingFields=price"));
        verify(fillJournal).attributeIfPresent(fill, null, 1L);
        verify(trades, never()).updateById(any(org.dromara.quant.account.domain.QuantTrade.class));
        verifyNoInteractions(fillCursors, fillCursorService);
    }

    @Test
    void manualSyncPersistsRetryDirtyMarkerInsideTransactionAndProjectsAfterCommit() {
        stubManualSyncOpenOrder();
        when(fillJournal.retryPendingWithChanges(1L)).thenReturn(
            new StrategyFillJournalService.RetryResult(1, Set.of("BTCUSDT", "ETHUSDT")));
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive(),
                "retry dirty marker must commit atomically with attribution facts");
            return null;
        }).when(tradeCycleProjection).markDirty(eq(1L), anyString());
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(),
                "projection must run after retry source transaction commits");
            return null;
        }).when(tradeCycleProjection).projectNow(eq(1L), anyString());

        TradingReconciliationService.TradingDataSyncResult result = service().syncTradingData(credential(), "BTCUSDT");

        assertEquals(1, result.symbolCount());
        verify(tradeCycleProjection).markDirty(1L, "ETHUSDT");
        verify(tradeCycleProjection, atLeast(2)).markDirty(1L, "BTCUSDT");
        verify(tradeCycleProjection).projectNow(1L, "ETHUSDT");
        verify(tradeCycleProjection, atLeast(1)).projectNow(1L, "BTCUSDT");
    }

    @Test
    void manualSyncProjectsTradeRecordsAfterSourceTransactionCommits() {
        stubManualSyncOpenOrder();
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(),
                "trade-cycle projection must run after order/fill source transaction commits");
            return null;
        }).when(tradeCycleProjection).projectNow(1L, "BTCUSDT");

        TradingReconciliationService.TradingDataSyncResult result = service().syncTradingData(credential(), "BTCUSDT");

        assertEquals(1, result.symbolCount());
        verify(tradeCycleProjection, atLeastOnce()).markDirty(1L, "BTCUSDT");
        verify(tradeCycleProjection).projectNow(1L, "BTCUSDT");

        org.mockito.ArgumentCaptor<ExchangeGateway.TimeRange> ranges =
            org.mockito.ArgumentCaptor.forClass(ExchangeGateway.TimeRange.class);
        verify(gateway, atLeast(13)).queryOrderHistory(any(), eq("BTCUSDT"), ranges.capture(), anyLong());
        List<ExchangeGateway.TimeRange> queriedRanges = ranges.getAllValues();
        assertTrue(queriedRanges.getFirst().from().isBefore(Instant.now().minus(java.time.Duration.ofDays(89))));
        assertTrue(queriedRanges.stream().allMatch(range ->
            java.time.Duration.between(range.from(), range.to()).compareTo(java.time.Duration.ofDays(7)) < 0));
        assertTrue(java.time.Duration.between(queriedRanges.getFirst().from(),
            queriedRanges.getLast().to()).compareTo(java.time.Duration.ofDays(89)) > 0);
    }

    private void stubManualSyncOpenOrder() {
        initializeManualSyncMapperMetadata();
        var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 501L, "client-501", "BUY", "LIMIT", "NEW",
            BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ZERO, Instant.now());
        when(gateway.queryOrderHistory(any(), eq("BTCUSDT"), any(), anyLong())).thenReturn(List.of(order));
        when(orders.insert(any(org.dromara.quant.order.domain.QuantOrder.class))).thenReturn(1);
    }


    @Test
    void emptyTradeLedgerIsRecoveredThroughTheAccountOrderDrivenManualSyncPath() {
        when(tradeLedgerRecovery.selectStatus(1L)).thenReturn(null);
        when(trades.selectCount(any())).thenReturn(0L);
        when(orders.selectHistoricalSymbolsByCredential(1L)).thenReturn(List.of("BTCUSDT"));
        when(tradeLedgerRecovery.insertReady(1L)).thenReturn(1);
        when(tradeLedgerRecovery.claim(1L)).thenReturn(1);
        when(gateway.queryOrderHistory(any(), isNull(), any(), anyLong())).thenReturn(List.of());
        when(tradeLedgerRecovery.complete(1L)).thenReturn(1);

        service().recoverMissingTradeLedger(credential());

        verify(gateway, atLeast(13)).queryOrderHistory(any(), isNull(), any(), eq(1000L));
        verify(tradeLedgerRecovery).claim(1L);
        verify(tradeLedgerRecovery).complete(1L);
        verify(tradeLedgerRecovery, never()).releaseForRetry(1L);
    }

    @Test
    void interruptedLedgerRecoveryResumesEvenWhenSomeTradesWereAlreadyPersisted() {
        when(tradeLedgerRecovery.selectStatus(1L)).thenReturn("RUNNING");
        when(orders.selectHistoricalSymbolsByCredential(1L)).thenReturn(List.of("BTCUSDT"));
        when(tradeLedgerRecovery.claim(1L)).thenReturn(1);
        when(gateway.queryOrderHistory(any(), isNull(), any(), anyLong())).thenReturn(List.of());
        when(tradeLedgerRecovery.complete(1L)).thenReturn(1);

        service().recoverMissingTradeLedger(credential());

        verify(trades, never()).selectCount(any());
        verify(tradeLedgerRecovery).claim(1L);
        verify(tradeLedgerRecovery).complete(1L);
    }

    private org.dromara.quant.account.domain.QuantTrade persistedTradeForBalanceTest(ExchangeGateway.TradeSnapshot fill) {
        var trade = new org.dromara.quant.account.domain.QuantTrade();
        trade.setId(fill.tradeId());
        trade.setCredentialId(1L);
        trade.setSymbol(fill.symbol());
        trade.setExchangeTradeId(fill.tradeId());
        trade.setExchangeOrderId(fill.orderId());
        trade.setSide(fill.side());
        trade.setQuantity(fill.quantity());
        trade.setPrice(fill.price());
        trade.setCommission(fill.commission());
        trade.setCommissionAsset(fill.commissionAsset());
        trade.setRealizedPnl(fill.realizedPnl());
        trade.setTradeTime(java.time.LocalDateTime.ofInstant(fill.time(), java.time.ZoneOffset.UTC));
        return trade;
    }

    @Test
    void historicalFillReplayDoesNotQueryCurrentWalletBalance() {
        initializeManualSyncMapperMetadata();
        Instant historicalTime = Instant.now().minus(java.time.Duration.ofDays(30)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 910L, 801L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, historicalTime, "USDT");
        var order = new org.dromara.quant.order.domain.QuantOrder();
        order.setId(701L);
        order.setCredentialId(1L);
        when(orders.selectOne(any())).thenReturn(order);
        when(trades.selectOne(any())).thenReturn(persistedTradeForBalanceTest(fill));

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "syncTrades", credential(), List.of(fill));

        verify(orders, never()).claimPostFillBalanceSnapshot(anyLong(), any(), any());
        verify(gateway, never()).queryAccountFresh(any());
    }

    @Test
    void recentFillsInOneBatchCaptureOnlyTheLatestOrderWalletSnapshot() {
        initializeManualSyncMapperMetadata();
        Instant recentTime = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var firstFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 911L, 802L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, recentTime, "USDT");
        var secondFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 912L, 803L, "SELL", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, recentTime.plusSeconds(1), "USDT");
        var firstOrder = new org.dromara.quant.order.domain.QuantOrder();
        firstOrder.setId(702L);
        firstOrder.setCredentialId(1L);
        var secondOrder = new org.dromara.quant.order.domain.QuantOrder();
        secondOrder.setId(703L);
        secondOrder.setCredentialId(1L);
        firstOrder.setExchangeOrderId(firstFill.orderId());
        secondOrder.setExchangeOrderId(secondFill.orderId());
        when(orders.selectList(any())).thenReturn(List.of(secondOrder, firstOrder));
        when(trades.selectList(any())).thenReturn(List.of(
            persistedTradeForBalanceTest(secondFill), persistedTradeForBalanceTest(firstFill)));
        when(orders.claimPostFillBalanceSnapshot(anyLong(), any(), any())).thenReturn(1);
        when(orders.savePostFillBalanceSnapshot(anyLong(), eq(BigDecimal.TEN), any())).thenReturn(1);
        when(gateway.queryAccountFresh(any())).thenReturn(
            new ExchangeGateway.AccountSnapshot(BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO));

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service(), "syncTrades", credential(), List.of(firstFill, secondFill));

        verify(gateway, timeout(2000).times(1)).queryAccountFresh(any());
        verify(orders, timeout(2000)).savePostFillBalanceSnapshot(eq(703L), eq(BigDecimal.TEN), any());
        verify(orders, never()).savePostFillBalanceSnapshot(eq(702L), any(), any());
    }

}
