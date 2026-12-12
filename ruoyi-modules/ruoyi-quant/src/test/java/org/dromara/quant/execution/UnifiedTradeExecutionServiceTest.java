package org.dromara.quant.execution;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.risk.LiveTradingGate;
import org.mockito.InOrder;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class UnifiedTradeExecutionServiceTest {
    @Test
    void finalLiveEntryFenceRequiresTheCapturedAccountLeaseEpoch() {
        var service = new UnifiedTradeExecutionService(mock(ExchangeGateway.class), mock(LiveTradingGate.class), mock(ExecutionRecordService.class),
            mock(OrderLedgerService.class), mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class),
            balanceCache(), mock(TradingPreparationService.class));
        var lease = mock(org.dromara.quant.reconcile.LiveUserStreamLeaseService.class);
        service.setLiveUserStreamLease(lease);

        service.requireCurrentAccountLease(55L, 9L);

        verify(lease).requireCurrentEpoch(55L, 9L);
        doThrow(new IllegalStateException("lease epoch changed")).when(lease).requireCurrentEpoch(55L, 10L);
        assertThrows(IllegalStateException.class, () -> service.requireCurrentAccountLease(55L, 10L));
    }

    @Test
    void accountLeaseEpochChangeAfterDispatchReservationPreventsLiveEntrySend() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        when(records.failedAndConfirm(any(), anyString())).thenReturn(true);
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRule(any(), any())).thenReturn(rule);
        var capacity = mock(org.dromara.quant.risk.OpenCapacityService.class);
        when(capacity.captureLivePositionGeneration(1L)).thenReturn(8L);
        var positions = mock(org.dromara.quant.market.AccountPositionCache.class);
        var credentials = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var credential = new org.dromara.quant.credential.domain.QuantCredential();
        credential.setStatus("0");
        credential.setRunMode("LIVE");
        credential.setTradePermission(true);
        credential.setWithdrawalDisabled(true);
        credential.setConnectionStatus("NORMAL");
        when(credentials.selectById(1L)).thenReturn(credential);
        var riskConfigs = mock(org.dromara.quant.risk.mapper.QuantRiskConfigMapper.class);
        when(riskConfigs.selectOne(any())).thenReturn(new org.dromara.quant.risk.domain.QuantRiskConfig());
        var riskDecision = mock(org.dromara.quant.risk.RiskDecisionService.class);
        var quantProperties = new org.dromara.quant.config.QuantProperties();
        quantProperties.getLive().setEnabled(true);
        var lease = mock(org.dromara.quant.reconcile.LiveUserStreamLeaseService.class);
        when(lease.requireCurrentEpoch(1L)).thenReturn(17L);
        doThrow(new IllegalStateException("account lease epoch changed")).when(lease).requireCurrentEpoch(1L, 17L);
        var dispatcher = validDispatcher();
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class), capacity, positions, balanceCache(),
            preparation(gateway));
        service.setRuntimeLease(validLease());
        service.setLiveUserStreamLease(lease);
        service.setLiveDispatcher(dispatcher);
        ReflectionTestUtils.setField(service, "credentialMapper", credentials);
        ReflectionTestUtils.setField(service, "riskConfigMapper", riskConfigs);
        ReflectionTestUtils.setField(service, "riskDecisionService", riskDecision);
        ReflectionTestUtils.setField(service, "quantProperties", quantProperties);

        var safety = new ExecutionSafetyContext(true, true, true, true, true, true, true, true);
        assertThrows(IllegalStateException.class, () -> service.open(new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("key", "secret", "HMAC", "LIVE"),
            "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "account-epoch-change", "LIVE", rule, 1, "ISOLATED", safety)));

        verify(lease).requireCurrentEpoch(1L, 17L);
        verify(dispatcher).notSent(any(LiveOrderDispatcher.Ticket.class));
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void failedIdempotencyReservationIsUnknownAndNeverSendsOrder() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records,
            mock(OrderLedgerService.class), mock(org.dromara.quant.risk.OpenCapacityService.class),
            mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), mock(TradingPreparationService.class));
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);

        var failure = assertThrows(ExecutionOutcomeException.class, () -> service.openWithOutcomeClassification(new OpenPositionCommand(
            1L, 2L, 3L, credential, "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN,
            null, "reserve-gap", "TESTNET", null, 10, "ISOLATED", safety,
            BigDecimal.TEN, null, null, null, "cycle-reserve-gap")));

        assertEquals(ExecutionOutcomeException.Outcome.UNKNOWN, failure.outcome());
        assertEquals(ExecutionOutcomeException.Stage.IDEMPOTENCY_RESERVATION, failure.stage());
        verify(gateway, never()).placeOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"PENDING", "UNKNOWN"})
    void existingUnresolvedRecordRemainsUnknownAndNeverSendsOrder(String status) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var existing = new QuantExecutionRecord();
        existing.setExecutionStatus(status);
        when(records.find(1L, "existing-unresolved")).thenReturn(existing);
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records,
            mock(OrderLedgerService.class), mock(org.dromara.quant.risk.OpenCapacityService.class),
            mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), mock(TradingPreparationService.class));
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);

        var failure = assertThrows(ExecutionOutcomeException.class, () -> service.openWithOutcomeClassification(new OpenPositionCommand(
            1L, 2L, 3L, credential, "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN,
            null, "existing-unresolved", "TESTNET", null, 10, "ISOLATED", safety,
            BigDecimal.TEN, null, null, null, "existing-unresolved:LONG")));

        assertEquals(ExecutionOutcomeException.Outcome.UNKNOWN, failure.outcome());
        assertEquals(ExecutionOutcomeException.Stage.IDEMPOTENCY_RESERVATION, failure.stage());
        verify(records, never()).tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any());
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void hedgeRoundExistingFailedRecordIsDefinitelyNotSent() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var existing = new QuantExecutionRecord();
        existing.setExecutionStatus("FAILED");
        when(records.find(1L, "existing-failed")).thenReturn(existing);
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records,
            mock(OrderLedgerService.class), mock(org.dromara.quant.risk.OpenCapacityService.class),
            mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), mock(TradingPreparationService.class));
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);

        var failure = assertThrows(ExecutionOutcomeException.class, () -> service.openWithOutcomeClassification(new OpenPositionCommand(
            1L, 2L, 3L, credential, "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN,
            null, "existing-failed", "TESTNET", null, 10, "ISOLATED", safety,
            BigDecimal.TEN, null, null, null, "existing-failed:LONG")));

        assertEquals(ExecutionOutcomeException.Outcome.NOT_SENT, failure.outcome());
        assertEquals(ExecutionOutcomeException.Stage.IDEMPOTENCY_RESERVATION, failure.stage());
        verify(records, never()).tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any());
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void hedgeRoundTimeoutAfterExchangeAttemptRemainsUnknown() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var record = new QuantExecutionRecord();
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
        when(gateway.placeOrder(any())).thenThrow(new IllegalStateException("timeout", new java.net.SocketTimeoutException()));
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var preparation = mock(TradingPreparationService.class);
        var prepared = new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), rule, Long.MAX_VALUE);
        when(preparation.requireReady(1L, "BTCUSDT", 10, "ISOLATED")).thenReturn(prepared);
        var capacity = mock(org.dromara.quant.risk.OpenCapacityService.class);
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
            capacity, mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation);
        service.setTestnetPreDispatchIntentService(mock(StrategyPreDispatchIntentService.class));
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);

        var failure = assertThrows(ExecutionOutcomeException.class, () -> service.openWithOutcomeClassification(new OpenPositionCommand(
            1L, 2L, 3L, credential, "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN,
            null, "timeout-round-open", "TESTNET", rule, 10, "ISOLATED", safety,
            BigDecimal.TEN, null, null, null, "timeout-round:LONG")));

        assertEquals(ExecutionOutcomeException.Outcome.UNKNOWN, failure.outcome());
        assertEquals(ExecutionOutcomeException.Stage.EXCHANGE_REQUEST, failure.stage());
        verify(gateway).placeOrder(any());
        verify(records).markUnknown(eq(record), anyString());
        verify(records, never()).failedAndConfirm(any(), anyString());
        verify(capacity, never()).releaseFailed(any(), anyString());
        verify(capacity, never()).releaseNotDispatched(any(), anyString());
    }

    @Test
    void hedgeRoundPreDispatchFailureRemainsUnknownWhenFailedStateCannotBePersisted() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var record = new QuantExecutionRecord();
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
        var positions = mock(org.dromara.quant.market.AccountPositionCache.class);
        when(positions.requirePositions(1L)).thenReturn(java.util.List.of())
            .thenThrow(new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("账户持仓流断线"));
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records,
            mock(OrderLedgerService.class), mock(org.dromara.quant.risk.OpenCapacityService.class),
            positions, balanceCache(), preparation(gateway));
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");

        var failure = assertThrows(ExecutionOutcomeException.class, () -> service.openWithOutcomeClassification(new OpenPositionCommand(
            1L, 2L, 3L, credential, "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN,
            null, "failed-persist-round-open", "TESTNET", rule, 10, "ISOLATED", safety,
            BigDecimal.TEN, null, null, null, "failed-persist-round:LONG")));

        assertEquals(ExecutionOutcomeException.Outcome.UNKNOWN, failure.outcome());
        assertEquals(ExecutionOutcomeException.Stage.EXECUTION_PRE_DISPATCH, failure.stage());
        verify(records).failedAndConfirm(eq(record), anyString());
        verify(gateway, never()).placeOrder(any());
    }

    private static LiveOrderDispatcher validDispatcher() {
        var dispatcher = mock(LiveOrderDispatcher.class);
        when(dispatcher.begin(anyLong(), anyString(), anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class),
            org.mockito.ArgumentMatchers.<Long>nullable(Long.class))).thenAnswer(inv -> new LiveOrderDispatcher.Ticket(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2)));
        when(dispatcher.beginStrategy(anyLong(), anyString(), anyString(), anyString(), anyString(), anyLong(), anyLong(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class),
            anyString(), anyString())).thenAnswer(inv -> new LiveOrderDispatcher.Ticket(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2)));
        return dispatcher;
    }

    private static org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService validLease() {
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        when(lease.requireCurrentEpoch(anyLong(), anyLong(), anyString(), anyLong())).thenReturn(1L);
        return lease;
    }

    private static org.dromara.quant.market.AccountBalanceCache balanceCache() {
        var cache = mock(org.dromara.quant.market.AccountBalanceCache.class);
        var snapshot = new org.dromara.quant.market.AccountBalanceSnapshot(1L, new BigDecimal("10000"), java.util.Set.of(),
            System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
        when(cache.requireSnapshot(1L)).thenReturn(snapshot);
        return cache;
    }

    private static void configureLivePreDispatchState(UnifiedTradeExecutionService service) {
        service.setAcceptanceJournal(mock(StrategyOrderAcceptanceJournal.class));
        var credentials = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var credential = new org.dromara.quant.credential.domain.QuantCredential();
        credential.setStatus("0");
        credential.setRunMode("LIVE");
        credential.setTradePermission(true);
        credential.setWithdrawalDisabled(true);
        credential.setConnectionStatus("NORMAL");
        when(credentials.selectById(1L)).thenReturn(credential);
        ReflectionTestUtils.setField(service, "credentialMapper", credentials);
        ReflectionTestUtils.setField(service, "riskConfigMapper", mock(org.dromara.quant.risk.mapper.QuantRiskConfigMapper.class));
        ReflectionTestUtils.setField(service, "quantProperties", new org.dromara.quant.config.QuantProperties());
    }

    private static TradingPreparationService preparation(ExchangeGateway gateway) {
        var preparation = mock(TradingPreparationService.class);
        var tokens = new java.util.HashMap<String, TradingPreparationService.Prepared>();
        when(preparation.requireReady(any(), anyString(), anyInt(), any())).thenAnswer(call -> tokens.computeIfAbsent(call.getArgument(1),
            symbol -> new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(false), gateway.queryTradingRule(null, symbol),
                System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60))));
        return preparation;
    }

    @Test
    void testnetStrategyOpenAndClosePersistImmutableCycleIntentBeforeSending() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRule(any(), any())).thenReturn(rule);
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(77L, "open-cycle", "FILLED"),
            new ExchangeGateway.OrderResult(78L, "close-cycle", "FILLED"));
        var preDispatch = mock(StrategyPreDispatchIntentService.class);
        var acceptance = mock(StrategyOrderAcceptanceJournal.class);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records,
            mock(OrderLedgerService.class), mock(org.dromara.quant.risk.OpenCapacityService.class),
            mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        service.setTestnetPreDispatchIntentService(preDispatch);
        service.setAcceptanceJournal(acceptance);
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);

        service.open(new OpenPositionCommand(1L, 2L, 3L, credential, "BTCUSDT", "BUY", "MARKET",
            BigDecimal.ONE, null, null, "open-cycle", "TESTNET", rule, 10, "ISOLATED", safety,
            BigDecimal.TEN, null, null, null, "cycle-1"));
        service.close(new ClosePositionCommand(1L, 2L, 3L, credential, "BTCUSDT", "SELL", "MARKET",
            BigDecimal.ONE, null, "BOTH", "close-cycle", "TESTNET", rule, safety, null, "cycle-1"));

        var order = inOrder(gateway, preDispatch);
        order.verify(gateway).queryTradingRule(any(), any());
        order.verify(preDispatch).recordTestnetStrategyOrderIntent(1L, 2L, 3L, "BTCUSDT", "open-cycle",
            "open-cycle", "OPEN", "LONG", "BUY", false, "cycle-1", 1L);
        order.verify(gateway).placeOrder(argThat(request -> !request.reduceOnly() && "BOTH".equals(request.positionSide())));
        order.verify(gateway).queryTradingRule(any(), any());
        order.verify(preDispatch).recordTestnetStrategyOrderIntent(1L, 2L, 3L, "BTCUSDT", "close-cycle",
            "close-cycle", "CLOSE", "LONG", "SELL", true, "cycle-1", 1L);
        order.verify(gateway).placeOrder(argThat(ExchangeGateway.OrderRequest::reduceOnly));
        verify(acceptance).persist(eq(1L), eq(2L), eq(3L), eq("TESTNET"), eq("OPEN"),
            any(ExchangeGateway.OrderRequest.class), any(ExchangeGateway.OrderResult.class), eq(10),
            any(), eq("cycle-1"), eq("open-cycle"));
        verify(acceptance).persist(eq(1L), eq(2L), eq(3L), eq("TESTNET"), eq("CLOSE"),
            any(ExchangeGateway.OrderRequest.class), any(ExchangeGateway.OrderResult.class), isNull(),
            isNull(), eq("cycle-1"), eq("close-cycle"));
    }

    @Test
    void testnetLeaseTakenOverDuringPreDispatchPersistencePreventsOrderSend() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var record = new QuantExecutionRecord();
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
        when(records.failedAndConfirm(eq(record), anyString())).thenReturn(true);
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRule(any(), any())).thenReturn(rule);
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        when(lease.requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L)).thenReturn(11L, 11L, 11L, 12L);
        var preDispatch = mock(StrategyPreDispatchIntentService.class);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records,
            mock(OrderLedgerService.class), mock(org.dromara.quant.risk.OpenCapacityService.class),
            mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(lease);
        service.setTestnetPreDispatchIntentService(preDispatch);
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);

        assertThrows(IllegalStateException.class, () -> service.open(new OpenPositionCommand(
            1L, 2L, 3L, credential, "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN,
            null, "testnet-epoch-shift", "TESTNET", rule, 10, "ISOLATED", safety,
            BigDecimal.TEN, null, null, null, "cycle-epoch-shift")));

        verify(preDispatch).recordTestnetStrategyOrderIntent(1L, 2L, 3L, "BTCUSDT", "testnet-epoch-shift",
            "testnet-epoch-shift", "OPEN", "LONG", "BUY", false, "cycle-epoch-shift", 11L);
        verify(preDispatch).markTestnetNotSent(1L, "testnet-epoch-shift");
        verify(records).failedAndConfirm(eq(record), anyString());
        verify(gateway, never()).placeOrder(any());
        verify(lease, times(4)).requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L);
    }

    @Test
    void unpreparedEntryNeverChangesAccountSettingsOrPlacesOrder() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        when(records.failedAndConfirm(any(), anyString())).thenReturn(true);
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(1L, "test", "FILLED"));
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(),
            mock(TradingPreparationService.class));
        assertThrows(org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException.class, () -> service.open(new OpenPositionCommand(1L, 2L, 3L, null, "BTCUSDT", "BUY",
            "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "not-prepared", "TESTNET", rule, 1, "ISOLATED", null)));
        verify(gateway, never()).setMarginType(any(), any(), any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
        verify(gateway, never()).placeOrder(any());
    }


    @Test
    void marketQuantityMustRespectBothLotFilters() {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        when(gateway.queryPrice(any())).thenReturn(new ExchangeGateway.PriceSnapshot("ONDOUSDT", BigDecimal.TEN, BigDecimal.TEN, java.time.Instant.now()));
        ExecutionRecordService records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(1L, "test", "FILLED"));
        var rule = new ExchangeGateway.SymbolRule("ONDOUSDT", "USDT", 2, 1, new BigDecimal("0.01"), new BigDecimal("0.2"), new BigDecimal("0.3"), BigDecimal.ONE, "TRADING");
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.open(new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"), "ONDOUSDT", "BUY", "MARKET", new BigDecimal("3.5"),
            BigDecimal.TEN, null, "test", "TESTNET", rule, null, null, null));
        verify(gateway).placeOrder(argThat(request -> new BigDecimal("3.0").compareTo(request.quantity()) == 0));
    }

    @Test
    void explicitRejectionIsFailedButTimeoutRemainsUnknown() {
        for (boolean rejected : new boolean[]{true, false}) {
            ExchangeGateway gateway = mock(ExchangeGateway.class);
            when(gateway.queryPrice(any())).thenReturn(new ExchangeGateway.PriceSnapshot("ONDOUSDT", BigDecimal.TEN, BigDecimal.TEN, java.time.Instant.now()));
            ExecutionRecordService records = mock(ExecutionRecordService.class);
            QuantExecutionRecord record = new QuantExecutionRecord();
            when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
            when(records.failedAndConfirm(eq(record), anyString())).thenReturn(rejected);
            RuntimeException failure = rejected ? new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-4023, "step size") : new IllegalStateException(
                "timeout", new java.net.SocketTimeoutException());
            when(gateway.placeOrder(any())).thenThrow(failure);
            var rule = new ExchangeGateway.SymbolRule("ONDOUSDT", "USDT", 2, 1, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
            var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
                mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
            if (rejected) {
                assertThrows(org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException.class, () -> service.open(new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"),
                    "ONDOUSDT", "BUY", "MARKET", BigDecimal.TEN, BigDecimal.TEN, null, "test", "TESTNET", rule, null, null, null)));
            } else {
                assertThrows(IllegalStateException.class, () -> service.open(new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"),
                    "ONDOUSDT", "BUY", "MARKET", BigDecimal.TEN, BigDecimal.TEN, null, "test", "TESTNET", rule, null, null, null)));
            }
            if (rejected) {
                verify(records).failedAndConfirm(eq(record), any());
                verify(records, never()).markUnknown(any(), any());
            } else {
                verify(records).markUnknown(eq(record), any());
                verify(records, never()).failedAndConfirm(any(), any());
            }
        }
    }

    @Test
    void explicitlyUnsentOrderReleasesCapacityInsteadOfBecomingUnknown() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var capacity = mock(org.dromara.quant.risk.OpenCapacityService.class);
        var record = new QuantExecutionRecord();
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
        when(records.failedAndConfirm(eq(record), anyString())).thenReturn(true);
        when(gateway.placeOrder(any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException("expired before HTTP"));
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class), capacity,
            mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        assertThrows(org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException.class, () -> service.open(new OpenPositionCommand(1L, 2L, 3L, null, "BTCUSDT", "BUY",
            "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "unsent", "TESTNET", rule, 1, "ISOLATED", null)));
        verify(records).failedAndConfirm(eq(record), any());
        verify(records, never()).markUnknown(any(), any());
        verify(capacity).releaseFailed(1L, "unsent");
    }

    @Test
    void paperOpenReservesCapacityAndPersistsFilledFactWithoutExchangeDispatch() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var capacity = mock(org.dromara.quant.risk.OpenCapacityService.class);
        var ledger = mock(OrderLedgerService.class);
        var record = new QuantExecutionRecord();
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), anyString())).thenAnswer(invocation -> {
            record.setRunMode(invocation.getArgument(7));
            return record;
        });
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, ledger, capacity,
            mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        var paperRecovery = mock(PaperExecutionRecoveryService.class);
        service.setPaperExecutionRecovery(paperRecovery);
        var command = new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("paper", "paper", "HMAC", "PAPER"),
            "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "paper-open", "PAPER", rule,
            null, null, null, BigDecimal.TEN, null, null, null, "paper-cycle");

        var result = service.open(command);

        assertTrue(result.accepted());
        assertEquals("FILLED", result.status());
        verify(capacity).reserve(command, BigDecimal.TEN, null, null, false);
        verify(records).tryCreatePending(eq(1L), eq(2L), eq(3L), eq("OPEN"), eq("BTCUSDT"), eq("paper-open"), anyString(), eq("PAPER"));
        verify(records, never()).accepted(any(), any(), anyString());
        verify(ledger, never()).upsert(any(), any(), any(), any(), any(), any(), any());
        verify(records, never()).paperSettled(any());
        verify(paperRecovery).settle(eq(record), any(), any(), any(), any(), eq(BigDecimal.TEN));
        verify(gateway, never()).placeOrder(any());
        verify(gateway, never()).queryPositions(any(), any());
        verify(records, never()).markUnknown(any(), anyString());
    }

    @Test
    void actualEnvironmentRuleOverridesLocalRuleBeforeOrder() {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        when(gateway.queryPrice(any())).thenReturn(new ExchangeGateway.PriceSnapshot("ONDOUSDT", BigDecimal.TEN, BigDecimal.TEN, java.time.Instant.now()));
        ExecutionRecordService records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var local = new ExchangeGateway.SymbolRule("ONDOUSDT", "USDT", 2, 2, new BigDecimal("0.01"), new BigDecimal("0.01"), new BigDecimal("0.01"), BigDecimal.ONE, "TRADING");
        var actual = new ExchangeGateway.SymbolRule("ONDOUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRule(any(), eq("ONDOUSDT"))).thenReturn(actual);
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(1L, "test", "FILLED"));
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.open(new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"), "ONDOUSDT", "BUY", "MARKET", new BigDecimal("3.45"),
            BigDecimal.TEN, null, "test", "TESTNET", local, null, null, null));
        verify(gateway).placeOrder(argThat(request -> new BigDecimal("3").compareTo(request.quantity()) == 0));
    }

    @Test
    void capacityRejectionNeverReachesExchangeAndMarksExecutionFailed() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var capacity = mock(org.dromara.quant.risk.OpenCapacityService.class);
        var record = new QuantExecutionRecord();
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
        when(records.failedAndConfirm(eq(record), anyString())).thenReturn(true);
        doThrow(new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("策略最大持仓数已达到")).when(capacity).reserve(any(), any(), any(), any(), anyBoolean());
        var positions = mock(org.dromara.quant.market.AccountPositionCache.class);
        when(positions.requirePositions(1L)).thenReturn(java.util.List.of());
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class), capacity,
            positions, balanceCache(), preparation(gateway));
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var command = new OpenPositionCommand(1L, 2L, 3L, null, "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "blocked", "TESTNET", rule, 1, "ISOLATED", null);
        assertThrows(org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException.class, () -> service.open(command));
        verify(gateway, never()).placeOrder(any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
        verify(records).failedAndConfirm(eq(record), contains("策略最大持仓数"));
    }

    @Test
    void expiredSignalNeverReachesExchange() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        when(records.failedAndConfirm(any(), anyString())).thenReturn(true);
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        var command = new OpenPositionCommand(1L, 2L, 3L, null, "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, null, null, "expired", "TESTNET", null, 1, "ISOLATED", null,
            BigDecimal.TEN, java.time.Instant.now().minusSeconds(1));
        assertThrows(org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException.class, () -> service.open(command));
        verify(gateway, never()).queryPrice(any());
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void healthyAccountChecksUseStreamCacheAndNeverQueryRest() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var cache = mock(org.dromara.quant.market.AccountPositionCache.class);
        when(cache.requirePositions(1L)).thenReturn(java.util.List.of());
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), cache, balanceCache(), preparation(gateway));
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(1L, "test", "FILLED"));
        service.open(new OpenPositionCommand(1L, 2L, 3L, null, "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "stream", "TESTNET",
            new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING"), null, null, null));
        verify(cache, times(2)).requirePositions(1L);
        verify(gateway, never()).queryPositions(any(), any());
        verify(gateway).placeOrder(any());
    }

    @Test
    void disconnectedAccountNeverReservesCapacityOrPlacesOrder() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var capacity = mock(org.dromara.quant.risk.OpenCapacityService.class);
        var cache = mock(org.dromara.quant.market.AccountPositionCache.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        when(records.failedAndConfirm(any(), anyString())).thenReturn(true);
        when(cache.requirePositions(1L)).thenThrow(new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("账户持仓流未就绪"));
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class), capacity, cache, balanceCache(),
            preparation(gateway));
        assertThrows(org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException.class, () -> service.open(new OpenPositionCommand(1L, 2L, 3L, null, "BTCUSDT", "BUY",
            "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "offline", "TESTNET", null, null, null, null)));
        verify(capacity, never()).reserve(any(), any(), any(), any());
        verify(gateway, never()).placeOrder(any());
        verify(gateway, never()).queryPositions(any(), any());
    }

    @Test
    void connectionLostDuringRuleChecksPreventsOrderEvenAfterCapacityReservation() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var capacity = mock(org.dromara.quant.risk.OpenCapacityService.class);
        var cache = mock(org.dromara.quant.market.AccountPositionCache.class);
        var record = new QuantExecutionRecord();
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
        when(records.failedAndConfirm(eq(record), anyString())).thenReturn(true);
        when(cache.requirePositions(1L)).thenReturn(java.util.List.of()).thenThrow(new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("账户持仓流断线"));
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class), capacity, cache, balanceCache(),
            preparation(gateway));
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        assertThrows(org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException.class, () -> service.open(new OpenPositionCommand(1L, 2L, 3L, null, "BTCUSDT", "BUY",
            "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "lost", "TESTNET", rule, null, null, null)));
        verify(capacity).reserve(any(), any(), any(), any(), anyBoolean());
        verify(capacity).releaseFailed(1L, "lost");
        verify(records).failedAndConfirm(eq(record), contains("断线"));
        verify(gateway, never()).placeOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"TESTNET", "LIVE"})
    void entrySwitchMustNotBlockReduceOnlyClose(String mode) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRule(any(), any())).thenReturn(rule);
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(55L, "close", "FILLED"));
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        service.setLiveDispatcher(validDispatcher());
        service.setCloseOwnershipGuard(mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class));
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);
        configureLivePreDispatchState(service);
        service.close(new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", mode), "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH"
            , "close", mode, rule, safety));
        verify(gateway).placeOrder(argThat(r -> r.reduceOnly() && r.live() && r.quantity().compareTo(BigDecimal.ONE) == 0));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"accountDisabled", "unauthorized", "noPermission", "offline"})
    void liveCloseStillRequiresAccountPermissionAndAuthorization(String failure) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var safety = new ExecutionSafetyContext(false, !failure.equals("accountDisabled"), !failure.equals("noPermission"), true, !failure.equals("offline"), !failure.equals(
            "unauthorized"), false, false);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        assertThrows(LiveTradingGate.LiveTradingBlockedException.class, () -> service.close(new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test",
            "HMAC", "LIVE"), "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH", "close", "LIVE", rule, safety)));
        verify(gateway, never()).placeOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"TESTNET", "LIVE"})
    void enabledModesUseSameEntryQuantityAndPositionSide(String mode) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(55L, "open", "FILLED"));
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        service.setLiveDispatcher(validDispatcher());
        service.setAcceptanceJournal(mock(StrategyOrderAcceptanceJournal.class));
        service.setCloseOwnershipGuard(mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class));
        var accountLease = mock(org.dromara.quant.reconcile.LiveUserStreamLeaseService.class);
        when(accountLease.requireCurrentEpoch(1L)).thenReturn(1L);
        service.setLiveUserStreamLease(accountLease);
        var liveCredential = new org.dromara.quant.credential.domain.QuantCredential();
        liveCredential.setStatus("0");
        liveCredential.setRunMode("LIVE");
        liveCredential.setTradePermission(true);
        liveCredential.setWithdrawalDisabled(true);
        liveCredential.setConnectionStatus("NORMAL");
        var credentials = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        when(credentials.selectById(1L)).thenReturn(liveCredential);
        var riskConfigs = mock(org.dromara.quant.risk.mapper.QuantRiskConfigMapper.class);
        when(riskConfigs.selectOne(any())).thenReturn(new org.dromara.quant.risk.domain.QuantRiskConfig());
        ReflectionTestUtils.setField(service, "credentialMapper", credentials);
        ReflectionTestUtils.setField(service, "riskConfigMapper", riskConfigs);
        ReflectionTestUtils.setField(service, "riskDecisionService", mock(org.dromara.quant.risk.RiskDecisionService.class));
        var properties = new org.dromara.quant.config.QuantProperties();
        properties.getLive().setEnabled(true);
        ReflectionTestUtils.setField(service, "quantProperties", properties);
        var safety = new ExecutionSafetyContext(true, true, true, true, true, true, true, true);
        service.open(new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", mode), "BTCUSDT", "BUY", "MARKET", new BigDecimal("3.5"),
            BigDecimal.TEN, null, "open", mode, rule, 10, "ISOLATED", safety));
        verify(gateway).placeOrder(argThat(r -> r.live() && !r.reduceOnly() && "BOTH".equals(r.positionSide()) && r.quantity().compareTo(new BigDecimal("3")) == 0));
        verify(gateway, never()).setMarginType(any(), any(), any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"missing", "incomplete"})
    void liveCloseUsesExchangeRulesWhenImportedRuleIsUnavailable(String localRule) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var actual = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRule(any(), any())).thenReturn(actual);
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(55L, "close", "FILLED"));
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        service.setLiveDispatcher(validDispatcher());
        service.setCloseOwnershipGuard(mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class));
        var imported = "missing".equals(localRule) ? null : new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), new BigDecimal("0.1"),
            new BigDecimal("0.1"), null, "TRADING");
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);
        configureLivePreDispatchState(service);
        var result = service.close(new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"), "BTCUSDT", "SELL", "MARKET",
            new BigDecimal("1.5"), null, "BOTH", "close-actual-rule", "LIVE", imported, safety));
        assertTrue(result.accepted());
        verify(gateway).placeOrder(argThat(request -> request.reduceOnly() && request.quantity().compareTo(BigDecimal.ONE) == 0));
    }

    @Test
    void liveCannotBypassMissingDurableDispatchGate() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRule(any(), any())).thenReturn(rule);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        service.setCloseOwnershipGuard(mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class));
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);
        assertThrows(IllegalStateException.class, () -> service.close(new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH", "no-dispatcher", "LIVE", rule, safety)));
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void liveRuntimeCloseWithoutCurrentLeaseCannotReachBinance() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRule(any(), any())).thenReturn(rule);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        service.setRuntimeLease(lease);
        service.setCloseOwnershipGuard(mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class));
        doThrow(new IllegalStateException("lease moved")).when(lease).requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L);
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);
        assertThrows(IllegalStateException.class, () -> service.close(new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH", "stale-worker", "LIVE", rule, safety)));
        verify(gateway, never()).placeOrder(any());
        verify(lease).requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L);
    }

    @Test
    void epochChangeDuringOrderPreparationRejectsStaleLiveClose() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRule(any(), any())).thenReturn(rule);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        when(lease.requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L)).thenReturn(11L, 12L);
        service.setRuntimeLease(lease);
        service.setCloseOwnershipGuard(mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class));
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);
        assertThrows(IllegalStateException.class, () -> service.close(new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH", "epoch-changed", "LIVE", rule, safety)));
        verify(lease, times(2)).requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L);
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void leaseTakenOverWhileWaitingForDurableDispatchIsNeverSent() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRule(any(), any())).thenReturn(rule);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        when(lease.requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L)).thenReturn(11L, 11L, 12L);
        var dispatcher = validDispatcher();
        service.setRuntimeLease(lease);
        service.setLiveDispatcher(dispatcher);
        service.setCloseOwnershipGuard(mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class));
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);
        assertThrows(IllegalStateException.class, () -> service.close(new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH", "lease-shifted", "LIVE", rule, safety)));
        verify(lease, times(3)).requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L);
        verify(dispatcher).notSent(any(LiveOrderDispatcher.Ticket.class));
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void disabledLiveEntryStillNeverSendsAnOrder() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        when(records.failedAndConfirm(any(), anyString())).thenReturn(true);
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        assertThrows(LiveTradingGate.LiveTradingBlockedException.class, () -> service.open(new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test",
            "HMAC", "LIVE"), "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "blocked-live", "LIVE", rule, 10, "ISOLATED", new ExecutionSafetyContext(false,
            true, true, true, true, true, true, true))));
        verify(gateway, never()).placeOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LONG", "SHORT", ""})
    void closeRejectsAnAmbiguousOrOpeningDirection(String positionSide) {
        var gateway = mock(ExchangeGateway.class);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), mock(ExecutionRecordService.class), mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        assertThrows(IllegalArgumentException.class, () -> service.close(new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"),
            "BTCUSDT", "SHORT".equals(positionSide) ? "SELL" : "BUY", "MARKET", BigDecimal.ONE, null, positionSide, "invalid-close", "LIVE", null, null)));
        verify(gateway, never()).placeOrder(any());
    }

}
