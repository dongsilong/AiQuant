package org.dromara.quant.execution;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.risk.LiveTradingGate;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class UnifiedTradeExecutionServiceTest {
    @Test
    void exchangeClientOrderIdRetainsExactLegacySha256PrefixAndValidShortIds() {
        assertEquals("short:OPEN-1/ABC._", UnifiedTradeExecutionService.exchangeClientOrderId("short:OPEN-1/ABC._"));
        assertEquals("a".repeat(35), UnifiedTradeExecutionService.exchangeClientOrderId("a".repeat(35)));
        assertEquals("Q011fc2994e39d251141540f87a69092b3f",
            UnifiedTradeExecutionService.exchangeClientOrderId("abcdefghijklmnopqrstuvwxyz0123456789"));
        assertEquals("Qdb5932a4d82457c88e7007f9d69c42fcab",
            UnifiedTradeExecutionService.exchangeClientOrderId("\u8ba2\u5355@20261222/\u591a"));
        assertEquals("Q9e4fd270cb2ec86e96e4a0e2333c5ada15",
            UnifiedTradeExecutionService.exchangeClientOrderId("contains spaces"));
        assertEquals("Qae0dbac0ef8ae22bace8d0ae57aa8253d4",
            UnifiedTradeExecutionService.exchangeClientOrderId("0123456789abcdefghijklmnopqrstuvwxyzLONG:OPEN:1234567"));
    }

    @Test
    void frozenDualHedgeExecutionRulesRejectMarketRuleDrift() {
        var snapshot = new OpenPositionCommand.ExecutionRuleSnapshot(
            new BigDecimal("0.001"), new BigDecimal("0.01"), new BigDecimal("100"), new BigDecimal("5"));
        var matching = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3,
            new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("0.001"),
            BigDecimal.ZERO, new BigDecimal("100"), new BigDecimal("5"), "TRADING",
            BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("0.01"), new BigDecimal("0.01"));
        var changedStep = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3,
            new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("0.01"),
            BigDecimal.ZERO, new BigDecimal("100"), new BigDecimal("5"), "TRADING",
            BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("0.01"), new BigDecimal("0.01"));

        assertTrue(snapshot.matches(matching));
        assertTrue(!snapshot.matches(changedStep));
    }
    @Test
    void openReservedRejectsClaimTokenMismatchBeforeExecution() {
        var gateway = mock(ExchangeGateway.class);
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), mock(ExecutionRecordService.class),
            mock(OrderLedgerService.class), mock(org.dromara.quant.risk.OpenCapacityService.class),
            mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), mock(TradingPreparationService.class));
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE,
            BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var command = new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET"),
            "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, null, "LONG", "open-reserved", "TESTNET", rule,
            10, "ISOLATED", null, BigDecimal.TEN, null, null, 7L, 5L,
            new OpenPositionCommand.ExecutionRuleSnapshot(BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE));
        var reservation = new QuantExecutionRecord();
        reservation.setId(91L);
        reservation.setCredentialId(1L);
        reservation.setStrategyId(2L);
        reservation.setStrategyInstanceId(3L);
        reservation.setOperationType("OPEN");
        reservation.setSymbol("BTCUSDT");
        reservation.setTargetQuantity(BigDecimal.ONE);
        reservation.setIdempotencyKey("open-reserved");
        reservation.setClientOrderId("stored-client-id");
        reservation.setExecutionStatus("RESERVED");
        reservation.setClaimToken("expected-token");

        assertThrows(IllegalArgumentException.class, () -> service.openReserved(command, reservation, "wrong-token"));
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void openReservedRejectsPersistedReservationIdentityChangeBeforeExecution() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records,
            mock(OrderLedgerService.class), mock(org.dromara.quant.risk.OpenCapacityService.class),
            mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), mock(TradingPreparationService.class));
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE,
            BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var command = new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET"),
            "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, null, "LONG", "open-reserved-db-change", "TESTNET", rule,
            10, "ISOLATED", null, BigDecimal.TEN, null, null, 7L, 5L,
            new OpenPositionCommand.ExecutionRuleSnapshot(BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE));
        var reservation = new QuantExecutionRecord();
        reservation.setId(92L);
        reservation.setCredentialId(1L);
        reservation.setStrategyId(2L);
        reservation.setStrategyInstanceId(3L);
        reservation.setOperationType("OPEN");
        reservation.setSymbol("BTCUSDT");
        reservation.setTargetQuantity(BigDecimal.ONE);
        reservation.setIdempotencyKey("open-reserved-db-change");
        reservation.setClientOrderId("stored-client-id");
        reservation.setExecutionStatus("RESERVED");
        reservation.setClaimToken("claim-token");
        var persisted = new QuantExecutionRecord();
        persisted.setId(92L);
        persisted.setCredentialId(1L);
        persisted.setStrategyId(2L);
        persisted.setStrategyInstanceId(3L);
        persisted.setOperationType("OPEN");
        persisted.setSymbol("BTCUSDT");
        persisted.setTargetQuantity(BigDecimal.ONE);
        persisted.setIdempotencyKey("open-reserved-db-change");
        persisted.setClientOrderId("different-client-id");
        persisted.setExecutionStatus("RESERVED");
        persisted.setClaimToken("claim-token");
        when(records.findById(92L)).thenReturn(persisted);

        assertThrows(IllegalArgumentException.class, () -> service.openReserved(command, reservation, "claim-token"));

        verify(records).findById(92L);
        verify(records, never()).promoteReservedOpen(any(), any(), any());
        verify(gateway, never()).placeOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void preapprovedHedgeLegUsesPairReservationAndRechecksComputeLeaseAfterPromotion(boolean computeLeaseMoved) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var capacity = mock(org.dromara.quant.risk.OpenCapacityService.class);
        var positions = mock(org.dromara.quant.market.AccountPositionCache.class);
        var balances = mock(org.dromara.quant.market.AccountBalanceCache.class);
        var preparation = mock(TradingPreparationService.class);
        var lease = validLease();
        when(lease.requireCurrentComputeEpoch(3L, 2L, 1L, "BTCUSDT", 7L)).thenReturn(5L);
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"),
            new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ZERO,
            new BigDecimal("100"), new BigDecimal("5"), "TRADING",
            BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("0.01"), new BigDecimal("0.01"));
        var prepared = new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), rule,
            System.nanoTime() + TimeUnit.SECONDS.toNanos(60));
        when(preparation.requireReady(1L, "BTCUSDT", 10, "ISOLATED")).thenReturn(prepared);
        when(positions.requirePositions(1L)).thenReturn(java.util.List.of());
        when(records.promoteReservedOpen(any(), eq("short-claim"), any())).thenAnswer(invocation -> {
            QuantExecutionRecord record = invocation.getArgument(0);
            record.setExecutionStatus("PENDING");
            if (computeLeaseMoved) {
                when(lease.requireCurrentComputeEpoch(3L, 2L, 1L, "BTCUSDT", 7L)).thenReturn(6L);
            }
            return true;
        });
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(91L, "short-client", "NEW"));

        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records,
            mock(OrderLedgerService.class), capacity, positions, balances, preparation);
        service.setRuntimeLease(lease);
        var dispatcher = configureTestnetDispatch(service);
        var frozenRule = new OpenPositionCommand.ExecutionRuleSnapshot(new BigDecimal("0.001"),
            new BigDecimal("0.01"), new BigDecimal("100"), new BigDecimal("5"));
        var command = new OpenPositionCommand(1L, 2L, 3L,
            new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "SHORT", "short-open", "TESTNET",
            rule, 10, "ISOLATED", null, new BigDecimal("100"), null, java.time.Instant.now(), 7L, 5L, frozenRule);
        var reservation = new QuantExecutionRecord();
        reservation.setId(92L);
        reservation.setCredentialId(1L);
        reservation.setStrategyId(2L);
        reservation.setStrategyInstanceId(3L);
        reservation.setOperationType("OPEN");
        reservation.setSymbol("BTCUSDT");
        reservation.setTargetQuantity(BigDecimal.ONE);
        reservation.setIdempotencyKey("short-open");
        reservation.setClientOrderId("short-client");
        reservation.setExecutionStatus("RESERVED");
        reservation.setClaimToken("short-claim");
        var persisted = new QuantExecutionRecord();
        org.springframework.beans.BeanUtils.copyProperties(reservation, persisted);
        when(records.findById(92L)).thenReturn(persisted);

        if (computeLeaseMoved) {
            assertThrows(IllegalStateException.class,
                () -> service.openPreapprovedHedgeLeg(command, reservation, "short-claim", "long-open"));
            verify(dispatcher).notSent(new LiveOrderDispatcher.Ticket(1L, "BTCUSDT", "short-open"));
            verify(gateway, never()).placeOrder(any());
            verify(records).failed(same(persisted), contains("租约代次已变化"));
            verify(records, never()).markUnknown(any(), any());
            return;
        }

        ExecutionResult result = service.openPreapprovedHedgeLeg(command, reservation, "short-claim", "long-open");

        assertTrue(result.accepted());
        verify(capacity).requireReservedHedgePairLeg(command, "long-open");
        verify(capacity, never()).reserve(any(), any(), any(), any(), anyBoolean());
        verifyNoInteractions(balances);
        verify(gateway).placeOrder(argThat(request -> "SHORT".equals(request.positionSide())
            && "SELL".equals(request.side()) && request.quantity().compareTo(BigDecimal.ONE) == 0));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void livePreapprovedHedgeLegUsesScopedParallelReservationAndRechecksComputeLease(boolean computeLeaseMoved) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var capacity = mock(org.dromara.quant.risk.OpenCapacityService.class);
        var positions = mock(org.dromara.quant.market.AccountPositionCache.class);
        var balances = balanceCache();
        var preparation = mock(TradingPreparationService.class);
        var lease = validLease();
        when(lease.requireCurrentComputeEpoch(3L, 2L, 1L, "BTCUSDT", 7L)).thenReturn(5L);
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"),
            new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ZERO,
            new BigDecimal("100"), new BigDecimal("5"), "TRADING",
            BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("0.01"), new BigDecimal("0.01"));
        var prepared = new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), rule,
            System.nanoTime() + TimeUnit.SECONDS.toNanos(60));
        when(preparation.requireReady(1L, "BTCUSDT", 10, "ISOLATED")).thenReturn(prepared);
        when(positions.requirePositions(1L)).thenReturn(java.util.List.of());
        when(records.promoteReservedOpen(any(), eq("short-claim"), any())).thenAnswer(invocation -> {
            QuantExecutionRecord record = invocation.getArgument(0);
            record.setExecutionStatus("PENDING");
            if (computeLeaseMoved) {
                when(lease.requireCurrentComputeEpoch(3L, 2L, 1L, "BTCUSDT", 7L)).thenReturn(6L);
            }
            return true;
        });
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(91L, "short-client", "NEW"));

        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records,
            mock(OrderLedgerService.class), capacity, positions, balances, preparation);
        service.setRuntimeLease(lease);
        var dispatcher = mock(LiveOrderDispatcher.class);
        when(dispatcher.beginParallelHedgeOpen(1L, "BTCUSDT", "short-open", "long-open", "short-client",
            2L, 3L, 1L, 5L, "SHORT", "SELL")).thenReturn(new LiveOrderDispatcher.Ticket(1L, "BTCUSDT", "short-open"));
        service.setLiveDispatcher(dispatcher);
        configureLivePreDispatchState(service);
        var riskConfigs = mock(org.dromara.quant.risk.mapper.QuantRiskConfigMapper.class);
        when(riskConfigs.selectOne(any())).thenReturn(new org.dromara.quant.risk.domain.QuantRiskConfig());
        ReflectionTestUtils.setField(service, "riskConfigMapper", riskConfigs);
        ReflectionTestUtils.setField(service, "riskDecisionService", mock(org.dromara.quant.risk.RiskDecisionService.class));
        var properties = new org.dromara.quant.config.QuantProperties();
        properties.getLive().setEnabled(true);
        ReflectionTestUtils.setField(service, "quantProperties", properties);
        var accountLease = mock(org.dromara.quant.reconcile.LiveUserStreamLeaseService.class);
        when(accountLease.requireCurrentEpoch(1L)).thenReturn(17L);
        service.setLiveUserStreamLease(accountLease);
        when(capacity.captureLivePositionGeneration(1L)).thenReturn(8L);
        var frozenRule = new OpenPositionCommand.ExecutionRuleSnapshot(new BigDecimal("0.001"),
            new BigDecimal("0.01"), new BigDecimal("100"), new BigDecimal("5"));
        var command = new OpenPositionCommand(1L, 2L, 3L,
            new ExchangeGateway.Credential("key", "secret", "HMAC", "LIVE"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "SHORT", "short-open", "LIVE",
            rule, 10, "ISOLATED", new ExecutionSafetyContext(true, true, true, true, true, true, true, true), new BigDecimal("100"), null, java.time.Instant.now(), 7L, 5L, frozenRule);
        var reservation = new QuantExecutionRecord();
        reservation.setId(92L);
        reservation.setCredentialId(1L);
        reservation.setStrategyId(2L);
        reservation.setStrategyInstanceId(3L);
        reservation.setOperationType("OPEN");
        reservation.setSymbol("BTCUSDT");
        reservation.setTargetQuantity(BigDecimal.ONE);
        reservation.setIdempotencyKey("short-open");
        reservation.setClientOrderId("short-client");
        reservation.setExecutionStatus("RESERVED");
        reservation.setClaimToken("short-claim");
        var persisted = new QuantExecutionRecord();
        org.springframework.beans.BeanUtils.copyProperties(reservation, persisted);
        when(records.findById(92L)).thenReturn(persisted);

        if (computeLeaseMoved) {
            assertThrows(IllegalStateException.class,
                () -> service.openPreapprovedHedgeLeg(command, reservation, "short-claim", "long-open"));
            verify(dispatcher).notSent(new LiveOrderDispatcher.Ticket(1L, "BTCUSDT", "short-open"));
            verify(gateway, never()).placeOrder(any());
            verify(records).failed(same(persisted), contains("租约代次已变化"));
            verify(records, never()).markUnknown(any(), any());
            return;
        }

        ExecutionResult result = service.openPreapprovedHedgeLeg(command, reservation, "short-claim", "long-open");

        assertTrue(result.accepted());
        verify(dispatcher).beginParallelHedgeOpen(1L, "BTCUSDT", "short-open", "long-open", "short-client",
            2L, 3L, 1L, 5L, "SHORT", "SELL");
        verify(accountLease, times(2)).requireCurrentEpoch(1L, 17L);
        verify(capacity).requireReservedHedgePairLeg(command, "long-open");
        verify(capacity, never()).reserve(any(), any(), any(), any(), anyBoolean());
        verify(balances, times(2)).requireSnapshot(1L);
        verify(gateway).placeOrder(argThat(request -> "SHORT".equals(request.positionSide())
            && "SELL".equals(request.side()) && request.quantity().compareTo(BigDecimal.ONE) == 0));
    }

    @Test
    void requestedDecisionLogUsesTheActualReservedClientOrderId() {
        var service = new UnifiedTradeExecutionService(mock(ExchangeGateway.class), mock(LiveTradingGate.class),
            mock(ExecutionRecordService.class), mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class),
            mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), mock(TradingPreparationService.class));
        var decisionLogs = mock(org.dromara.quant.decision.TradeDecisionLogService.class);
        ReflectionTestUtils.setField(service, "decisionLogs", decisionLogs);
        var request = new ExchangeGateway.OrderRequest(
            new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET"),
            "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN, false,
            "LONG", "reserved-client-id", true);

        ReflectionTestUtils.invokeMethod(service, "recordDecision", "OPEN", 1L, 2L, 3L, "BTCUSDT",
            "reserved-idempotency-key", "TESTNET", "REQUESTED", "执行参数已准备", request, null, null, null);

        var captor = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.decision.DecisionLogEvent.class);
        verify(decisionLogs).record(captor.capture());
        assertEquals("reserved-client-id", captor.getValue().clientOrderId());
    }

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
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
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
        var runtimeLease = validLease();
        when(runtimeLease.requireCurrentComputeEpoch(eq(3L), eq(2L), eq(1L), eq("BTCUSDT"), isNull())).thenReturn(5L);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class), capacity, positions, balanceCache(),
            preparation(gateway));
        service.setRuntimeLease(runtimeLease);
        service.setLiveUserStreamLease(lease);
        service.setLiveDispatcher(dispatcher);
        ReflectionTestUtils.setField(service, "credentialMapper", credentials);
        ReflectionTestUtils.setField(service, "riskConfigMapper", riskConfigs);
        ReflectionTestUtils.setField(service, "riskDecisionService", riskDecision);
        ReflectionTestUtils.setField(service, "quantProperties", quantProperties);

        var safety = new ExecutionSafetyContext(true, true, true, true, true, true, true, true);
        assertThrows(IllegalStateException.class, () -> service.open(new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("key", "secret", "HMAC", "LIVE"),
            "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "account-epoch-change", "LIVE", rule, 1, "ISOLATED", safety,
            BigDecimal.TEN, null, null, null, 5L)));

        verify(lease).requireCurrentEpoch(1L, 17L);
        verify(dispatcher).beginStrategyWithLeases(eq(1L), eq("BTCUSDT"), eq("account-epoch-change"), eq("OPEN"), anyString(),
            eq(2L), eq(3L), eq(1L), eq(5L), anyString(), anyString());
        verify(dispatcher, never()).beginStrategy(anyLong(), anyString(), anyString(), anyString(), anyString(), anyLong(), anyLong(),
            any(), anyString(), anyString());
        verify(dispatcher).notSent(any(LiveOrderDispatcher.Ticket.class));
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void guardedLiveOpenRejectsCandidateAfterTicketAndReleasesCapacity() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var record = new QuantExecutionRecord();
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
        when(gateway.placeGuardedOrder(any(), any())).thenAnswer(call -> {
            org.dromara.quant.exchange.ExchangeTradingPort.requireDispatchApproval(call.getArgument(1));
            return new ExchangeGateway.OrderResult(1L, "bad", "FILLED");
        });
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
        var dispatcher = validDispatcher();
        var runtimeLease = validLease();
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class), capacity, positions, balanceCache(),
            preparation(gateway));
        service.setRuntimeLease(runtimeLease);
        service.setLiveUserStreamLease(lease);
        service.setLiveDispatcher(dispatcher);
        ReflectionTestUtils.setField(service, "credentialMapper", credentials);
        ReflectionTestUtils.setField(service, "riskConfigMapper", riskConfigs);
        ReflectionTestUtils.setField(service, "riskDecisionService", riskDecision);
        ReflectionTestUtils.setField(service, "quantProperties", quantProperties);

        var safety = new ExecutionSafetyContext(true, true, true, true, true, true, true, true);
        assertThrows(org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException.class, () -> service.open(new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("key", "secret", "HMAC", "LIVE"),
            "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "guarded-live", "LIVE", rule, 1, "ISOLATED", safety,
            BigDecimal.TEN, null, null, null, null, null, () -> false)));

        verify(dispatcher).notSent(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).unknown(any());
        verify(records).failed(eq(record), any());
        verify(records, never()).markUnknown(any(), any());
        verify(capacity).releaseFailed(1L, "guarded-live");
        verify(gateway).placeGuardedOrder(any(), any());
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void staleComputeEpochAfterPreparationPreventsExchangeOrder() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE,
            BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRule(any(), any())).thenReturn(rule);
        var runtimeLease = validLease();
        when(runtimeLease.requireCurrentComputeEpoch(3L, 2L, 1L, "BTCUSDT", 7L)).thenReturn(5L, 4L);
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class),
            balanceCache(), preparation(gateway));
        service.setRuntimeLease(runtimeLease);

        var command = new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET"),
            "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN, "LONG", "stale-compute-epoch", "TESTNET", rule,
            1, "ISOLATED", new ExecutionSafetyContext(true, true, true, true, true, true, true, true),
            BigDecimal.TEN, null, null, 7L, 5L);

        assertThrows(IllegalStateException.class, () -> service.open(command));

        verify(runtimeLease, times(2)).requireCurrentComputeEpoch(3L, 2L, 1L, "BTCUSDT", 7L);
        verify(gateway, never()).placeOrder(any());
        verify(records).failed(any(), contains("COMPUTE"));
    }

    @Test
    void closeIdempotencyRejectsDifferentPositionCycleIdentity() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var existing = new QuantExecutionRecord();
        existing.setCredentialId(1L);
        existing.setPositionId(21L);
        existing.setPositionCycleKey("cycle-old");
        existing.setOperationType("CLOSE");
        existing.setExecutionStatus("CONFIRMED");
        when(records.find(1L, "same-close-key")).thenReturn(existing);
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class),
            balanceCache(), mock(TradingPreparationService.class));
        var command = new ClosePositionCommand(1L, 2L, 3L,
            new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"), "BTCUSDT", "SELL", "MARKET",
            BigDecimal.ONE, null, "LONG", "same-close-key", "TESTNET", null,
            new ExecutionSafetyContext(true, true, true, true, true, true, true, true),
            null, null, null, null, null, 22L, "cycle-new");

        assertThrows(IllegalStateException.class, () -> service.close(command));

        verify(records).find(1L, "same-close-key");
        verify(records, never()).tryCreatePending(any(), any(), any(), any(), any(), any(), any());
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void decisionLogDatabaseFailureDoesNotChangeConfirmedExecutionResult() throws Exception {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var record = new QuantExecutionRecord();
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(901L, "decision-log-failure", "FILLED"));
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRule(any(), any())).thenReturn(rule);

        var repository = mock(org.dromara.quant.decision.TradeDecisionLogRepository.class);
        var writeAttempted = new CountDownLatch(1);
        doAnswer(invocation -> {
            writeAttempted.countDown();
            throw new IllegalStateException("database unavailable");
        }).when(repository).writeBatch(anyList());
        var decisionLogs = new org.dromara.quant.decision.TradeDecisionLogService(repository,
            mock(org.dromara.quant.notification.QuantTradeNotificationService.class));
        decisionLogs.start();

        var orderLedger = mock(OrderLedgerService.class);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, orderLedger,
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class),
            balanceCache(), preparation(gateway));
        ReflectionTestUtils.setField(service, "decisionLogs", decisionLogs);

        try {
            ExecutionResult result = service.open(new OpenPositionCommand(1L, null, null,
                new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"),
                "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "decision-log-failure",
                "TESTNET", rule, 1, "ISOLATED", new ExecutionSafetyContext(true, true, true, true, true, true, true, true)));

            assertTrue(result.accepted());
            assertEquals("FILLED", result.status());
            assertEquals(901L, result.orderId());
            assertTrue(writeAttempted.await(2, TimeUnit.SECONDS),
                "decision log persistence must run on its background writer");
            verify(records).accepted(record, 901L, "FILLED");
            verify(orderLedger).upsert(eq(1L), isNull(), isNull(), any(), any(), any(), any());
        } finally {
            decisionLogs.close();
        }

        var writer = (org.dromara.quant.decision.TradeDecisionWriter) ReflectionTestUtils.getField(decisionLogs, "writer");
        assertTrue(writer.dropped() > 0, "failed decision-log batch must be counted as lost");
        verify(gateway).placeOrder(any());
    }

    @Test
    void actualUnifiedOpeningEmitsAutomaticDecisionAndFilledAroundLoopbackWire() throws Exception {
        try(var venue=new TimingFixtureSupport.Venue();var events=new TimingFixtureSupport.Events()) {
            var gateway=mock(ExchangeGateway.class);
            var records=mock(ExecutionRecordService.class);
            when(records.tryCreatePending(any(),any(),any(),any(),any(),any(),any())).thenAnswer(call->{
                var record=new QuantExecutionRecord();record.setClientOrderId(call.getArgument(6));return record;
            });
            when(gateway.placeOrder(any())).thenAnswer(call->{
                ExchangeGateway.OrderRequest request=call.getArgument(0);
                venue.openClient.set(request.clientOrderId());
                return venue.gateway.placeOrder(request);
            });
            var rule=new ExchangeGateway.SymbolRule("BTCUSDT","USDT",2,0,new BigDecimal("0.01"),
                BigDecimal.ONE,BigDecimal.ONE,BigDecimal.ONE,"TRADING");
            when(gateway.queryTradingRule(any(),any())).thenReturn(rule);
            var service=new UnifiedTradeExecutionService(gateway,new LiveTradingGate(),records,mock(OrderLedgerService.class),
                mock(org.dromara.quant.risk.OpenCapacityService.class),mock(org.dromara.quant.market.AccountPositionCache.class),
                balanceCache(),preparation(gateway));
            service.setRuntimeLease(validLease());service.setLiveDispatcher(validDispatcher());
            configureTestnetDispatch(service);
            var result=service.open(new OpenPositionCommand(1L,2L,3L,
                new ExchangeGateway.Credential("synthetic","synthetic","HMAC","TESTNET"),"BTCUSDT","BUY","MARKET",
                BigDecimal.ONE,BigDecimal.TEN,null,"timing-auto-open","TESTNET",rule,1,"ISOLATED",
                new ExecutionSafetyContext(true,true,true,true,true,true,true,true)));
            assertTrue(result.accepted());assertEquals("FILLED",result.status());assertEquals(901L,result.orderId());
            assertEquals(1,venue.orderWrites.get());
            if(TradeTimingTelemetry.enabled("TESTNET")) {
                String client=venue.openClient.get();
                String decision=events.await("OPEN_DECISION_RECORD_RETURN",client);
                String wire=events.await("ORDER_HTTP",client);
                String filled=events.await("OPEN_FILLED_GATEWAY_RESULT",client);
                assertTrue(TimingFixtureSupport.value(decision,"tickNs")<TimingFixtureSupport.value(wire,"headerTickNs"));
                assertTrue(TimingFixtureSupport.value(wire,"headerTickNs")<TimingFixtureSupport.value(filled,"tickNs"));
                assertTrue(wire.contains("headerStarts=1 "));assertTrue(filled.contains("orderId=901 "));
                assertTrue(decision.contains("instanceId=3 "));assertTrue(filled.contains("instanceId=3 "));
            } else assertTrue(events.isEmpty());
        }
    }

    private static LiveOrderDispatcher validDispatcher() {
        var dispatcher = mock(LiveOrderDispatcher.class);
        when(dispatcher.begin(anyLong(), anyString(), anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class),
            org.mockito.ArgumentMatchers.<Long>nullable(Long.class))).thenAnswer(inv -> new LiveOrderDispatcher.Ticket(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2)));
        when(dispatcher.beginStrategy(anyLong(), anyString(), anyString(), anyString(), anyString(), anyLong(), anyLong(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class),
            anyString(), anyString())).thenAnswer(inv -> new LiveOrderDispatcher.Ticket(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2)));
        when(dispatcher.beginStrategyWithLeases(anyLong(), anyString(), anyString(), anyString(), anyString(), anyLong(), anyLong(),
            anyLong(), anyLong(), anyString(), anyString())).thenAnswer(inv ->
                new LiveOrderDispatcher.Ticket(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2)));
        return dispatcher;
    }

    private static org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService validLease() {
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        when(lease.requireCurrentEpoch(anyLong(), anyLong(), anyString(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class))).thenReturn(1L);
        return lease;
    }

    private static TestnetOrderDispatcher configureTestnetDispatch(UnifiedTradeExecutionService service) {
        var dispatcher = mock(TestnetOrderDispatcher.class);
        when(dispatcher.beginStrategy(anyLong(), anyString(), anyString(), anyString(), anyString(),
            anyLong(), anyLong(), anyLong(), nullable(Long.class), anyString(), anyString()))
            .thenAnswer(invocation -> new LiveOrderDispatcher.Ticket(invocation.getArgument(0),
                invocation.getArgument(1), invocation.getArgument(2)));
        service.setTestnetDispatcher(dispatcher);
        service.setAcceptanceJournal(mock(StrategyOrderAcceptanceJournal.class));
        return dispatcher;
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
    void unpreparedEntryNeverChangesAccountSettingsOrPlacesOrder() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(1L, "test", "FILLED"));
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(),
            mock(TradingPreparationService.class));
        service.setRuntimeLease(validLease());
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
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(1L, "test", "FILLED"));
        var rule = new ExchangeGateway.SymbolRule("ONDOUSDT", "USDT", 2, 1, new BigDecimal("0.01"), new BigDecimal("0.2"), new BigDecimal("0.3"), BigDecimal.ONE, "TRADING");
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        configureTestnetDispatch(service);
        service.open(new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"), "ONDOUSDT", "BUY", "MARKET", new BigDecimal("3.5"),
            BigDecimal.TEN, null, "test", "TESTNET", rule, null, null, null));
        verify(gateway).placeOrder(argThat(request -> new BigDecimal("3.0").compareTo(request.quantity()) == 0));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {-4023, -2019, 0})
    void explicitRejectionIsFailedButTimeoutRemainsUnknown(int errorCode) {
        {
            boolean rejected = errorCode != 0;
            ExchangeGateway gateway = mock(ExchangeGateway.class);
            when(gateway.queryPrice(any())).thenReturn(new ExchangeGateway.PriceSnapshot("ONDOUSDT", BigDecimal.TEN, BigDecimal.TEN, java.time.Instant.now()));
            ExecutionRecordService records = mock(ExecutionRecordService.class);
            QuantExecutionRecord record = new QuantExecutionRecord();
            when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
            RuntimeException failure = rejected ? new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(errorCode, "explicit rejection") : new IllegalStateException(
                "timeout", new java.net.SocketTimeoutException());
            when(gateway.placeOrder(any())).thenThrow(failure);
            var rule = new ExchangeGateway.SymbolRule("ONDOUSDT", "USDT", 2, 1, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
            var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
                mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
            service.setRuntimeLease(validLease());
            var dispatcher = configureTestnetDispatch(service);
            assertThrows(RuntimeException.class, () -> service.open(new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"),
                "ONDOUSDT", "BUY", "MARKET", BigDecimal.TEN, BigDecimal.TEN, null, "test", "TESTNET", rule, null, null, null)));
            if (rejected) {
                verify(records).failed(eq(record), any());
                verify(records, never()).markUnknown(any(), any());
                verify(dispatcher).notSent(any());
                verify(dispatcher, never()).unknown(any());
            } else {
                verify(records).markUnknown(eq(record), any());
                verify(records, never()).failed(any(), any());
                verify(dispatcher).unknown(any());
                verify(dispatcher, never()).notSent(any());
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"TESTNET", "PAPER"})
    void guardedOpenRejectionReleasesOnlyUnsentReservationAndNeverAcceptsFill(String mode) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var capacity = mock(org.dromara.quant.risk.OpenCapacityService.class);
        var record = new QuantExecutionRecord();
        var ledger = mock(OrderLedgerService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
        if ("TESTNET".equals(mode)) {
            when(gateway.placeGuardedOrder(any(), any())).thenAnswer(call -> {
                org.dromara.quant.exchange.ExchangeTradingPort.requireDispatchApproval(call.getArgument(1));
                return new ExchangeGateway.OrderResult(1L, "bad", "FILLED");
            });
        }
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, ledger, capacity,
            mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        var dispatcher = configureTestnetDispatch(service);
        var command = new OpenPositionCommand(1L, 2L, 3L, null, "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE,
            BigDecimal.TEN, null, "guarded", mode, rule, 1, "ISOLATED", null,
            BigDecimal.TEN, null, null, null, null, null, () -> false);

        assertThrows(org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException.class, () -> service.open(command));
        verify(records).failed(eq(record), any());
        verify(records, never()).markUnknown(any(), any());
        verify(records, never()).accepted(any(), any(), any());
        verify(capacity).releaseFailed(1L, "guarded");
        verify(gateway, never()).placeOrder(any());
        if ("TESTNET".equals(mode)) {
            verify(dispatcher).notSent(any());
            verify(dispatcher, never()).unknown(any());
        } else verify(gateway, never()).placeGuardedOrder(any(), any());
    }

    @Test
    void explicitlyUnsentOrderReleasesCapacityInsteadOfBecomingUnknown() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var capacity = mock(org.dromara.quant.risk.OpenCapacityService.class);
        var record = new QuantExecutionRecord();
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
        when(gateway.placeOrder(any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException("expired before HTTP"));
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class), capacity,
            mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        configureTestnetDispatch(service);
        assertThrows(org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException.class, () -> service.open(new OpenPositionCommand(1L, 2L, 3L, null, "BTCUSDT", "BUY",
            "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "unsent", "TESTNET", rule, 1, "ISOLATED", null)));
        verify(records).failed(eq(record), any());
        verify(records, never()).markUnknown(any(), any());
        verify(capacity).releaseFailed(1L, "unsent");
    }

    @Test
    void actualEnvironmentRuleOverridesLocalRuleBeforeOrder() {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        when(gateway.queryPrice(any())).thenReturn(new ExchangeGateway.PriceSnapshot("ONDOUSDT", BigDecimal.TEN, BigDecimal.TEN, java.time.Instant.now()));
        ExecutionRecordService records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var local = new ExchangeGateway.SymbolRule("ONDOUSDT", "USDT", 2, 2, new BigDecimal("0.01"), new BigDecimal("0.01"), new BigDecimal("0.01"), BigDecimal.ONE, "TRADING");
        var actual = new ExchangeGateway.SymbolRule("ONDOUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRule(any(), eq("ONDOUSDT"))).thenReturn(actual);
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(1L, "test", "FILLED"));
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        configureTestnetDispatch(service);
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
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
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
        verify(records).failed(eq(record), contains("策略最大持仓数"));
    }

    @Test
    void expiredSignalNeverReachesExchange() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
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
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var cache = mock(org.dromara.quant.market.AccountPositionCache.class);
        when(cache.requirePositions(1L)).thenReturn(java.util.List.of());
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), cache, balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        configureTestnetDispatch(service);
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
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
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
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
        when(cache.requirePositions(1L)).thenReturn(java.util.List.of()).thenThrow(new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("账户持仓流断线"));
        var service = new UnifiedTradeExecutionService(gateway, mock(LiveTradingGate.class), records, mock(OrderLedgerService.class), capacity, cache, balanceCache(),
            preparation(gateway));
        service.setRuntimeLease(validLease());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        assertThrows(org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException.class, () -> service.open(new OpenPositionCommand(1L, 2L, 3L, null, "BTCUSDT", "BUY",
            "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, "lost", "TESTNET", rule, null, null, null)));
        verify(capacity).reserve(any(), any(), any(), any(), anyBoolean());
        verify(capacity).releaseFailed(1L, "lost");
        verify(records).failed(eq(record), contains("断线"));
        verify(gateway, never()).placeOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"TESTNET", "LIVE"})
    void entrySwitchMustNotBlockReduceOnlyClose(String mode) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(rule);
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(55L, "close", "FILLED"));
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        service.setLiveDispatcher(validDispatcher());
        var testnetDispatcher = mock(TestnetOrderDispatcher.class);
        when(testnetDispatcher.beginStrategy(anyLong(), anyString(), anyString(), anyString(), anyString(), anyLong(), anyLong(),
            anyLong(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class), anyString(), anyString()))
            .thenAnswer(invocation -> new LiveOrderDispatcher.Ticket(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2)));
        service.setTestnetDispatcher(testnetDispatcher);
        service.setAcceptanceJournal(mock(StrategyOrderAcceptanceJournal.class));
        service.setCloseOwnershipGuard(mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class));
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);
        configureLivePreDispatchState(service);
        var riskConfig = mock(org.dromara.quant.risk.mapper.QuantRiskConfigMapper.class);
        when(riskConfig.selectOne(any())).thenThrow(new org.springframework.dao.DataRetrievalFailureException("risk table unavailable"));
        ReflectionTestUtils.setField(service, "riskConfigMapper", riskConfig);
        service.close(new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", mode), "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH"
            , "close", mode, rule, safety));
        verify(gateway).placeOrder(argThat(r -> r.reduceOnly() && r.live() && r.quantity().compareTo(BigDecimal.ONE) == 0));
        verifyNoInteractions(riskConfig);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"accountDisabled", "unauthorized", "noPermission", "offline"})
    void liveCloseStillRequiresAccountPermissionAndAuthorization(String failure) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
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
    @org.junit.jupiter.params.provider.CsvSource({"TESTNET,false", "LIVE,false", "LIVE,true"})
    void enabledModesUseSameEntryQuantityAndPositionSide(String mode, boolean riskTableUnavailable) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(55L, "open", "FILLED"));
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        service.setLiveDispatcher(validDispatcher());
        configureTestnetDispatch(service);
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
        if (riskTableUnavailable) {
            when(riskConfigs.selectOne(any())).thenThrow(new org.springframework.dao.DataRetrievalFailureException("risk table unavailable"));
        } else {
            when(riskConfigs.selectOne(any())).thenReturn(new org.dromara.quant.risk.domain.QuantRiskConfig());
        }
        ReflectionTestUtils.setField(service, "credentialMapper", credentials);
        ReflectionTestUtils.setField(service, "riskConfigMapper", riskConfigs);
        ReflectionTestUtils.setField(service, "riskDecisionService", mock(org.dromara.quant.risk.RiskDecisionService.class));
        var properties = new org.dromara.quant.config.QuantProperties();
        properties.getLive().setEnabled(true);
        ReflectionTestUtils.setField(service, "quantProperties", properties);
        var safety = new ExecutionSafetyContext(true, true, true, true, true, true, true, true);
        var command = new OpenPositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", mode), "BTCUSDT", "BUY", "MARKET", new BigDecimal("3.5"),
            BigDecimal.TEN, null, "open", mode, rule, 10, "ISOLATED", safety);
        if (riskTableUnavailable) {
            assertThrows(org.springframework.dao.DataRetrievalFailureException.class, () -> service.open(command));
            verify(gateway, never()).placeOrder(any());
            return;
        }
        service.open(command);
        verify(gateway).placeOrder(argThat(r -> r.live() && !r.reduceOnly() && "BOTH".equals(r.positionSide()) && r.quantity().compareTo(new BigDecimal("3")) == 0));
        verify(gateway, never()).setMarginType(any(), any(), any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"missing", "incomplete"})
    void liveCloseUsesExchangeRulesWhenImportedRuleIsUnavailable(String localRule) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var actual = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(actual);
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
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(rule);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        service.setCloseOwnershipGuard(mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class));
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);
        assertThrows(IllegalStateException.class, () -> service.close(new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH", "no-dispatcher", "LIVE", rule, safety)));
        verify(gateway, never()).placeOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void reservedCloseUsesProtectionRecheckOnlyForDefinitiveReduceOnlyRejection(boolean rejected) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var reserved = new QuantExecutionRecord();
        reserved.setId(91L);
        reserved.setCredentialId(1L);
        reserved.setStrategyId(2L);
        reserved.setStrategyInstanceId(3L);
        reserved.setOperationType("CLOSE");
        reserved.setSymbol("BTCUSDT");
        reserved.setIdempotencyKey("testnet-manual-close");
        reserved.setClientOrderId("venue-close");
        reserved.setTargetQuantity(BigDecimal.ONE);
        reserved.setExecutionStatus("RESERVED");
        reserved.setClaimToken("claim-token");
        when(records.findById(91L)).thenReturn(reserved);
        when(records.promoteReservedManualClose(eq(reserved), eq("claim-token"), any())).thenAnswer(call -> {
            reserved.setExecutionStatus("PENDING");
            return true;
        });
        RuntimeException failure = rejected
            ? new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-2022, "reduce-only rejected")
            : new IllegalStateException("timeout", new java.net.SocketTimeoutException());
        when(gateway.placeOrder(any())).thenThrow(failure);
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(rule);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class),
            balanceCache(), preparation(gateway));
        service.setRuntimeLease(validLease());
        var dispatcher = configureTestnetDispatch(service);
        var command = new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "LONG", "testnet-manual-close", "TESTNET", rule, null, 1L, 91L, "claim-token");

        org.junit.jupiter.api.Assertions.assertSame(failure, assertThrows(RuntimeException.class, () -> service.close(command)));

        if (rejected) {
            verify(records).failed(eq(reserved), startsWith(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX));
            verify(records, never()).markUnknown(any(), any());
            verify(dispatcher).notSent(any());
        } else {
            verify(records).markUnknown(eq(reserved), any());
            verify(records, never()).failed(any(), any());
            verify(dispatcher).unknown(any());
        }
    }

    @Test
    void testnetReservedCloseRechecksRuntimeLeaseAtFinalDispatchBoundary() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var reserved = new QuantExecutionRecord();
        reserved.setId(91L);
        reserved.setCredentialId(1L);
        reserved.setStrategyId(2L);
        reserved.setStrategyInstanceId(3L);
        reserved.setOperationType("CLOSE");
        reserved.setSymbol("BTCUSDT");
        reserved.setIdempotencyKey("testnet-manual-close");
        reserved.setTargetQuantity(BigDecimal.ONE);
        reserved.setExecutionStatus("RESERVED");
        reserved.setClaimToken("claim-token");
        when(records.findById(91L)).thenReturn(reserved);
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(rule);
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        when(lease.requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L)).thenReturn(11L, 11L, 12L);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        service.setRuntimeLease(lease);

        var command = new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "LONG", "testnet-manual-close", "TESTNET", rule, null, 1L, 91L, "claim-token");
        assertThrows(IllegalStateException.class, () -> service.close(command));

        verify(lease, times(3)).requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L);
        verify(records, never()).promoteReservedManualClose(any(), any(), any());
        verify(gateway, never()).placeOrder(any());
        assertTrue("RESERVED".equals(reserved.getExecutionStatus()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void testnetOpenStopsWhenTheLeaseMovesOrInstanceStopsDuringTicketWrite(boolean leaseMoved) {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var record = new QuantExecutionRecord();
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(record);
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var capacity = mock(org.dromara.quant.risk.OpenCapacityService.class);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            capacity, mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        var lease = validLease();
        service.setRuntimeLease(lease);
        var dispatcher = configureTestnetDispatch(service);
        var ticket = new LiveOrderDispatcher.Ticket(1L, "BTCUSDT", "ticket-race");
        when(dispatcher.beginStrategy(eq(1L), eq("BTCUSDT"), eq("ticket-race"), eq("OPEN"), anyString(), eq(2L), eq(3L),
            eq(1L), isNull(), eq("BOTH"), eq("BUY"))).thenAnswer(invocation -> {
                if (leaseMoved) {
                    when(lease.requireCurrentEpoch(3L, 1L, "BTCUSDT", null)).thenReturn(2L);
                } else {
                    doThrow(new IllegalStateException("策略已停止")).when(lease).requireEntryEnabled(3L, 2L, 1L);
                }
                return ticket;
            });
        var command = new OpenPositionCommand(1L, 2L, 3L, null, "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE,
            BigDecimal.TEN, null, "ticket-race", "TESTNET", rule, null, null, null);

        assertThrows(IllegalStateException.class, () -> service.open(command));

        verify(dispatcher).notSent(ticket);
        verify(dispatcher, never()).unknown(any());
        verify(records).failed(same(record), any());
        verify(records, never()).markUnknown(any(), any());
        verify(capacity).releaseFailed(1L, "ticket-race");
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void liveRuntimeCloseWithoutCurrentLeaseCannotReachBinance() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(rule);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        service.setRuntimeLease(lease);
        service.setCloseOwnershipGuard(mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class));
        doThrow(new IllegalStateException("lease moved")).when(lease).requireCurrentEpoch(3L, 1L, "BTCUSDT", null);
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);
        assertThrows(IllegalStateException.class, () -> service.close(new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH", "stale-worker", "LIVE", rule, safety)));
        verify(gateway, never()).placeOrder(any());
        verify(lease).requireCurrentEpoch(3L, 1L, "BTCUSDT", null);
    }

    @Test
    void epochChangeDuringOrderPreparationRejectsStaleLiveClose() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(rule);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        when(lease.requireCurrentEpoch(3L, 1L, "BTCUSDT", null)).thenReturn(11L, 12L);
        service.setRuntimeLease(lease);
        service.setCloseOwnershipGuard(mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class));
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);
        assertThrows(IllegalStateException.class, () -> service.close(new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH", "epoch-changed", "LIVE", rule, safety)));
        verify(lease, times(2)).requireCurrentEpoch(3L, 1L, "BTCUSDT", null);
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void leaseTakenOverWhileWaitingForDurableDispatchIsNeverSent() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(rule);
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class), mock(org.dromara.quant.market.AccountPositionCache.class), balanceCache(), preparation(gateway));
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        when(lease.requireCurrentEpoch(3L, 1L, "BTCUSDT", null)).thenReturn(11L, 11L, 12L);
        var dispatcher = validDispatcher();
        service.setRuntimeLease(lease);
        service.setLiveDispatcher(dispatcher);
        service.setCloseOwnershipGuard(mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class));
        var safety = new ExecutionSafetyContext(false, true, true, true, true, true, false, false);
        assertThrows(IllegalStateException.class, () -> service.close(new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH", "lease-shifted", "LIVE", rule, safety)));
        verify(lease, times(3)).requireCurrentEpoch(3L, 1L, "BTCUSDT", null);
        verify(dispatcher).notSent(any(LiveOrderDispatcher.Ticket.class));
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void disabledLiveEntryStillNeverSendsAnOrder() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        when(records.tryCreatePending(any(), any(), any(), any(), any(), any(), any())).thenReturn(new QuantExecutionRecord());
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
