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
        when(gateway.queryTradingRule(any(), eq("BTCUSDT"))).thenReturn(symbolRule());

        var service = service(gateway, records);

        assertThrows(IllegalStateException.class, () -> service.close(command()));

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
        when(gateway.queryTradingRule(any(), eq("BTCUSDT"))).thenReturn(symbolRule());
        when(gateway.placeOrder(any())).thenReturn(new ExchangeGateway.OrderResult(123L, CLIENT_ORDER_ID, "FILLED"));

        var service = new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, ledger,
            mock(org.dromara.quant.risk.OpenCapacityService.class),
            mock(org.dromara.quant.market.AccountPositionCache.class),
            mock(org.dromara.quant.market.AccountBalanceCache.class),
            mock(TradingPreparationService.class));

        var result = service.close(command());

        org.junit.jupiter.api.Assertions.assertTrue(result.accepted());
        verify(gateway).placeOrder(argThat(request -> request.reduceOnly()
            && CLIENT_ORDER_ID.equals(request.clientOrderId())
            && request.quantity().compareTo(BigDecimal.ONE) == 0));
        verify(records).accepted(reserved, 123L, "FILLED");
        verify(ledger).upsert(eq(1L), eq(2L), eq(3L), any(), any(), isNull(), isNull());
    }

    private static UnifiedTradeExecutionService service(ExchangeGateway gateway, ExecutionRecordService records) {
        return new UnifiedTradeExecutionService(gateway, new LiveTradingGate(), records, mock(OrderLedgerService.class),
            mock(org.dromara.quant.risk.OpenCapacityService.class),
            mock(org.dromara.quant.market.AccountPositionCache.class),
            mock(org.dromara.quant.market.AccountBalanceCache.class),
            mock(TradingPreparationService.class));
    }

    private static ClosePositionCommand command() {
        return new ClosePositionCommand(1L, 2L, 3L, new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET"),
            "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, null, "BOTH", "manual-close-idempotency",
            "TESTNET", symbolRule(), null, null, 99L, CLAIM_TOKEN);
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
