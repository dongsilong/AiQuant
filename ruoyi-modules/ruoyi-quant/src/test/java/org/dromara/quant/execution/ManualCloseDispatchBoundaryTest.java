package org.dromara.quant.execution;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.risk.LiveTradingGate;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ManualCloseDispatchBoundaryTest {
    private static final String CLAIM_TOKEN = "manual-close-claim";
    private static final String CLIENT_ORDER_ID = "manual-close-client-id";

    @Test
    void failedReservationPromotionNeverSendsTestnetOrder() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var reserved = reservedRecord();
        when(records.findById(99L)).thenReturn(reserved);
        when(records.promoteReservedManualClose(eq(reserved), eq(CLAIM_TOKEN), any())).thenReturn(false);
        when(gateway.queryTradingRuleForProtection(any(), eq("BTCUSDT"))).thenReturn(symbolRule());

        var dispatcher = testnetDispatcher();
        var service = service(gateway, records);
        service.setTestnetDispatcher(dispatcher);

        assertThrows(IllegalStateException.class, () -> service.close(command()));

        verify(dispatcher).beginStrategy(eq(1L), eq("BTCUSDT"), eq("manual-close-idempotency"), eq("CLOSE"),
            eq(CLIENT_ORDER_ID), eq(2L), eq(3L), eq(7L), isNull(), eq("BOTH"), eq("SELL"));
        verify(dispatcher).notSent(any(LiveOrderDispatcher.Ticket.class));
        verify(records).promoteReservedManualClose(eq(reserved), eq(CLAIM_TOKEN), any());
        verify(gateway, never()).placeOrder(any());
        verify(gateway, never()).cancelOrder(any());
    }

    @Test
    void successfulReservationPromotionUsesOriginalClientOrderId() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var reserved = reservedRecord();
        when(records.findById(99L)).thenReturn(reserved);
        when(records.promoteReservedManualClose(eq(reserved), eq(CLAIM_TOKEN), any())).thenReturn(true);
        when(gateway.queryTradingRuleForProtection(any(), eq("BTCUSDT"))).thenReturn(symbolRule());
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(123L, CLIENT_ORDER_ID, "FILLED"));

        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, ledger,
            mock(org.dromara.quant.risk.OpenCapacityService.class),
            mock(org.dromara.quant.market.AccountPositionCache.class),
            mock(org.dromara.quant.market.AccountBalanceCache.class),
            mock(TradingPreparationService.class));
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        when(lease.requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L)).thenReturn(7L);
        service.setRuntimeLease(lease);
        var testnetDispatcher = testnetDispatcher();
        var ticket = new LiveOrderDispatcher.Ticket(1L, "BTCUSDT", "manual-close-idempotency");
        when(testnetDispatcher.beginStrategy(eq(1L), eq("BTCUSDT"), eq("manual-close-idempotency"), eq("CLOSE"),
            eq(CLIENT_ORDER_ID), eq(2L), eq(3L), eq(7L), isNull(), eq("BOTH"), eq("SELL"))).thenReturn(ticket);
        service.setTestnetDispatcher(testnetDispatcher);
        var acceptanceJournal = mock(StrategyOrderAcceptanceJournal.class);
        service.setAcceptanceJournal(acceptanceJournal);

        var result = service.close(command());

        org.junit.jupiter.api.Assertions.assertTrue(result.accepted());
        verify(gateway).placeOrder(argThat(request -> request.reduceOnly()
            && CLIENT_ORDER_ID.equals(request.clientOrderId())
            && request.quantity().compareTo(BigDecimal.ONE) == 0));
        verify(records).accepted(reserved, 123L, "FILLED");
        verify(acceptanceJournal).persist(eq(1L), eq(2L), eq(3L), eq("TESTNET"), eq("CLOSE"),
            any(ExchangeGateway.OrderRequest.class), any(ExchangeGateway.OrderResult.class), isNull(), isNull());
        verify(testnetDispatcher).acknowledged(ticket, 123L);
    }


    @Test
    void liveReservationPromotionFailureReleasesTicketAsNotSentWithoutExchangeCall() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var dispatcher = mock(LiveOrderDispatcher.class);
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        var ownership = mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class);
        var credentialMapper = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var riskMapper = mock(org.dromara.quant.risk.mapper.QuantRiskConfigMapper.class);
        var quantProperties = mock(org.dromara.quant.config.QuantProperties.class);
        var reserved = reservedRecord();
        var credential = new org.dromara.quant.credential.domain.QuantCredential();
        credential.setStatus("0");
        credential.setRunMode("LIVE");
        credential.setConnectionStatus("NORMAL");
        credential.setTradePermission(true);
        credential.setWithdrawalDisabled(true);
        var ticket = new LiveOrderDispatcher.Ticket(1L, "BTCUSDT", "manual-close-idempotency");

        when(records.findById(99L)).thenReturn(reserved);
        when(records.promoteReservedManualClose(eq(reserved), eq(CLAIM_TOKEN), any())).thenReturn(false);
        when(gateway.queryTradingRuleForProtection(any(), eq("BTCUSDT"))).thenReturn(symbolRule());
        when(dispatcher.beginStrategy(eq(1L), eq("BTCUSDT"), eq("manual-close-idempotency"), eq("CLOSE"),
            eq(CLIENT_ORDER_ID), eq(2L), eq(3L), eq(7L), eq("BOTH"), eq("SELL"))).thenReturn(ticket);
        when(lease.requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L)).thenReturn(7L);
        when(credentialMapper.selectById(1L)).thenReturn(credential);

        var service = service(gateway, records);
        service.setLiveDispatcher(dispatcher);
        service.setRuntimeLease(lease);
        service.setCloseOwnershipGuard(ownership);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "credentialMapper", credentialMapper);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "riskConfigMapper", riskMapper);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "quantProperties", quantProperties);

        var liveCommand = new ClosePositionCommand(1L, 2L, 3L,
            new ExchangeGateway.Credential("key", "secret", "HMAC", "LIVE"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH", "manual-close-idempotency",
            "LIVE", symbolRule(),
            new ExecutionSafetyContext(true, true, true, true, true, true, true, true), 1L, 99L, CLAIM_TOKEN);

        assertThrows(IllegalStateException.class, () -> service.close(liveCommand));

        verify(dispatcher).beginStrategy(eq(1L), eq("BTCUSDT"), eq("manual-close-idempotency"), eq("CLOSE"),
            eq(CLIENT_ORDER_ID), eq(2L), eq(3L), eq(7L), eq("BOTH"), eq("SELL"));
        verify(dispatcher).notSent(ticket);
        verify(dispatcher, never()).unknown(any());
        verify(gateway, never()).placeOrder(any());
        verify(records).failed(reserved, "预留执行记录状态升级失败，禁止发送或结算订单");
    }

    @Test
    void liveReservationPromotionSuccessPersistsAcceptedOrderAndAcknowledgesTicket() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var dispatcher = mock(LiveOrderDispatcher.class);
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        var ownership = mock(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard.class);
        var credentialMapper = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var riskMapper = mock(org.dromara.quant.risk.mapper.QuantRiskConfigMapper.class);
        var quantProperties = mock(org.dromara.quant.config.QuantProperties.class);
        var acceptanceJournal = mock(StrategyOrderAcceptanceJournal.class);
        var reserved = reservedRecord();
        var credential = new org.dromara.quant.credential.domain.QuantCredential();
        credential.setStatus("0");
        credential.setRunMode("LIVE");
        credential.setConnectionStatus("NORMAL");
        credential.setTradePermission(true);
        credential.setWithdrawalDisabled(true);
        var ticket = new LiveOrderDispatcher.Ticket(1L, "BTCUSDT", "manual-close-idempotency");
        var exchangeResult = new ExchangeGateway.OrderResult(123L, CLIENT_ORDER_ID, "FILLED");

        when(records.findById(99L)).thenReturn(reserved);
        when(records.promoteReservedManualClose(eq(reserved), eq(CLAIM_TOKEN), any())).thenReturn(true);
        when(gateway.queryTradingRuleForProtection(any(), eq("BTCUSDT"))).thenReturn(symbolRule());
        when(gateway.placeOrder(any())).thenReturn(exchangeResult);
        when(dispatcher.beginStrategy(eq(1L), eq("BTCUSDT"), eq("manual-close-idempotency"), eq("CLOSE"),
            eq(CLIENT_ORDER_ID), eq(2L), eq(3L), eq(7L), eq("BOTH"), eq("SELL"))).thenReturn(ticket);
        when(lease.requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L)).thenReturn(7L);
        when(credentialMapper.selectById(1L)).thenReturn(credential);

        var service = service(gateway, records);
        service.setLiveDispatcher(dispatcher);
        service.setRuntimeLease(lease);
        service.setCloseOwnershipGuard(ownership);
        service.setAcceptanceJournal(acceptanceJournal);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "credentialMapper", credentialMapper);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "riskConfigMapper", riskMapper);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "quantProperties", quantProperties);

        var liveCommand = new ClosePositionCommand(1L, 2L, 3L,
            new ExchangeGateway.Credential("key", "secret", "HMAC", "LIVE"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH", "manual-close-idempotency",
            "LIVE", symbolRule(),
            new ExecutionSafetyContext(true, true, true, true, true, true, true, true), 1L, 99L, CLAIM_TOKEN);

        var result = service.close(liveCommand);

        org.junit.jupiter.api.Assertions.assertTrue(result.accepted());
        org.junit.jupiter.api.Assertions.assertEquals(123L, result.orderId());
        verify(dispatcher).beginStrategy(eq(1L), eq("BTCUSDT"), eq("manual-close-idempotency"), eq("CLOSE"),
            eq(CLIENT_ORDER_ID), eq(2L), eq(3L), eq(7L), eq("BOTH"), eq("SELL"));
        verify(records).promoteReservedManualClose(eq(reserved), eq(CLAIM_TOKEN), any());
        verify(gateway).placeOrder(argThat(request -> request.reduceOnly()
            && CLIENT_ORDER_ID.equals(request.clientOrderId())
            && "BOTH".equals(request.positionSide())
            && request.quantity().compareTo(BigDecimal.ONE) == 0));
        verify(records).accepted(reserved, 123L, "FILLED");
        verify(acceptanceJournal).persist(eq(1L), eq(2L), eq(3L), eq("LIVE"), eq("CLOSE"),
            any(ExchangeGateway.OrderRequest.class), eq(exchangeResult), isNull(), isNull());
        verify(dispatcher).acknowledged(ticket, 123L);
        verify(dispatcher, never()).notSent(ticket);
        verify(dispatcher, never()).unknown(ticket);
    }

    @Test
    void paperReservationPersistsConfirmedCloseFactWithoutExchangeOrder() {
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var reserved = reservedRecord();
        when(records.findById(99L)).thenReturn(reserved);
        when(records.promoteReservedManualClose(eq(reserved), eq(CLAIM_TOKEN), any())).thenReturn(true);

        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, ledger,
            mock(org.dromara.quant.risk.OpenCapacityService.class),
            mock(org.dromara.quant.market.AccountPositionCache.class),
            mock(org.dromara.quant.market.AccountBalanceCache.class),
            mock(TradingPreparationService.class));

        var paperCommand = new ClosePositionCommand(1L, 2L, 3L,
            new ExchangeGateway.Credential("paper", "paper", "HMAC", "PAPER"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "LONG", "manual-close-idempotency",
            "PAPER", symbolRule(), null, 1L, 99L, CLAIM_TOKEN, new BigDecimal("110"), 55L);

        var result = service.close(paperCommand);

        org.junit.jupiter.api.Assertions.assertTrue(result.accepted());
        org.junit.jupiter.api.Assertions.assertEquals("FILLED", result.status());
        verify(records).promoteReservedManualClose(eq(reserved), eq(CLAIM_TOKEN), any());
        verify(records).acceptedPaperClose(reserved, new BigDecimal("110"), 55L, BigDecimal.ONE);
        verify(records, never()).accepted(any(), any(), any());
        verify(gateway, never()).placeOrder(any());
        verify(ledger).upsert(eq(1L), eq(2L), eq(3L), any(), any(), isNull(), isNull());
    }

    private static UnifiedTradeExecutionService service(ExchangeGateway gateway, ExecutionRecordService records) {
        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class),
            mock(org.dromara.quant.market.AccountPositionCache.class),
            mock(org.dromara.quant.market.AccountBalanceCache.class),
            mock(TradingPreparationService.class));
        var lease = mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        when(lease.requireCurrentEpoch(3L, 1L, "BTCUSDT", 1L)).thenReturn(7L);
        service.setRuntimeLease(lease);
        return service;
    }

    private static TestnetOrderDispatcher testnetDispatcher() {
        var dispatcher = mock(TestnetOrderDispatcher.class);
        when(dispatcher.beginStrategy(anyLong(), anyString(), anyString(), anyString(), anyString(), anyLong(), anyLong(),
            anyLong(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class), anyString(), anyString()))
            .thenAnswer(invocation -> new LiveOrderDispatcher.Ticket(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2)));
        return dispatcher;
    }

    private static ClosePositionCommand command() {
        return new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH", "manual-close-idempotency",
            "TESTNET", symbolRule(), null, 1L, 99L, CLAIM_TOKEN);
    }

    private static QuantExecutionRecord reservedRecord() {
        var record = new QuantExecutionRecord();
        record.setId(99L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setOperationType("CLOSE");
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("manual-close-idempotency");
        record.setClientOrderId(CLIENT_ORDER_ID);
        record.setTargetQuantity(BigDecimal.ONE);
        record.setExecutionStatus("RESERVED");
        record.setClaimToken(CLAIM_TOKEN);
        return record;
    }

    private static ExchangeGateway.SymbolRule symbolRule() {
        return new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
    }
}
