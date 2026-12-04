package org.dromara.quant.execution;

import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.paper.PaperTradingService;
import org.dromara.quant.risk.mapper.OpenCapacityMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class PaperExecutionRecoveryServiceTest {
    private static PaperExecutionRecoveryService service(QuantExecutionRecordMapper executions,
                                                         OpenCapacityMapper capacity, QuantOrderMapper orders,
                                                         OrderLedgerService ledger, PaperTradingService paperTrading) {
        var manager = new DataSourceTransactionManager(new DriverManagerDataSource(
            "jdbc:h2:mem:paper-recovery-" + UUID.randomUUID(), "sa", ""));
        return new PaperExecutionRecoveryService(executions, capacity, orders, ledger, paperTrading, manager);
    }

    private static QuantExecutionRecord record() {
        var record = new QuantExecutionRecord();
        record.setId(10L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setOperationType("OPEN");
        record.setRunMode("PAPER");
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("paper-open-original-key");
        record.setClientOrderId("paper-client-id");
        record.setExecutionStatus("PENDING");
        record.setPaperSettled(false);
        return record;
    }

    private static QuantOrder filledOrder() {
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setStrategyId(2L);
        order.setStrategyInstanceId(3L);
        order.setSymbol("BTCUSDT");
        order.setClientOrderId("paper-client-id");
        order.setIdempotencyKey("paper-client-id");
        order.setStatus("FILLED");
        order.setPositionSide("LONG");
        order.setOriginalQuantity(BigDecimal.ONE);
        order.setExecutedQuantity(BigDecimal.ONE);
        order.setAveragePrice(new BigDecimal("100"));
        order.setLeverageSnapshot(10);
        return order;
    }

    private static org.dromara.quant.exchange.ExchangeGateway.OrderRequest request() {
        return new org.dromara.quant.exchange.ExchangeGateway.OrderRequest(
            new org.dromara.quant.exchange.ExchangeGateway.Credential("paper", "paper", "HMAC", "PAPER"),
            "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, null, false, "LONG", "paper-client-id", false, null);
    }

    private static org.dromara.quant.exchange.ExchangeGateway.OrderResult result() {
        return new org.dromara.quant.exchange.ExchangeGateway.OrderResult(null, "paper-client-id", "FILLED");
    }

    @Test
    void confirmsPaperOrderWithoutPrematurelyMarkingPositionSettlementComplete() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        var ledger = mock(OrderLedgerService.class);
        var paperTrading = mock(PaperTradingService.class);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperPendingForSettlement(10L)).thenReturn(record());
        when(executions.markPaperOrderConfirmed(eq(10L), any())).thenReturn(1);
        var candidate = record();

        service(executions, capacity, orders, ledger, paperTrading)
            .settle(candidate, request(), result(), 10, new BigDecimal("0.01"), new BigDecimal("100"));

        var order = inOrder(capacity, executions, ledger);
        order.verify(capacity).lockCredential(1L);
        order.verify(executions).selectPaperPendingForSettlement(10L);
        order.verify(ledger).upsert(eq(1L), eq(2L), eq(3L), eq(request()), eq(result()), eq(10),
            eq(new BigDecimal("0.01")), eq(new BigDecimal("100")));
        order.verify(executions).markPaperOrderConfirmed(eq(10L), any());
        assertEquals("CONFIRMED", candidate.getExecutionStatus());
        assertFalse(Boolean.TRUE.equals(candidate.getPaperSettled()));
    }

    @Test
    void rollsBackLocalLedgerTransactionWhenPaperOrderConfirmationCasFails() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        var ledger = mock(OrderLedgerService.class);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperPendingForSettlement(10L)).thenReturn(record());
        when(executions.markPaperOrderConfirmed(eq(10L), any())).thenReturn(0);
        var candidate = record();

        assertThrows(IllegalStateException.class, () -> service(executions, capacity, orders, ledger, mock(PaperTradingService.class))
            .settle(candidate, request(), result(), 10, null, new BigDecimal("100")));

        assertEquals("PENDING", candidate.getExecutionStatus());
        verify(ledger).upsert(eq(1L), eq(2L), eq(3L), eq(request()), eq(result()), eq(10), isNull(), eq(new BigDecimal("100")));
    }

    @Test
    void recoversPendingPaperOrderAndCreatesLocalPosition() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        var paperTrading = mock(PaperTradingService.class);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperOpenForRecovery(eq(10L), any())).thenReturn(record());
        when(executions.markPaperOrderConfirmed(eq(10L), any())).thenReturn(1);
        when(orders.selectList(any())).thenReturn(List.of(filledOrder()));

        service(executions, capacity, orders, mock(OrderLedgerService.class), paperTrading).recover(record());

        verify(executions).markPaperOrderConfirmed(eq(10L), any());
        verify(paperTrading).recordOpenFill(1L, "paper-open-original-key", "BTCUSDT", "LONG", BigDecimal.ONE,
            new BigDecimal("100"), 10);
        verify(executions, never()).markPaperFailed(anyLong(), any());
        verify(capacity, never()).releaseFailed(anyLong(), anyString());
    }

    @Test
    void recoversConfirmedPaperExecutionWhosePositionWasNotYetCreated() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        var paperTrading = mock(PaperTradingService.class);
        var candidate = record();
        candidate.setExecutionStatus("CONFIRMED");
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperOpenForRecovery(eq(10L), any())).thenReturn(candidate);
        when(orders.selectList(any())).thenReturn(List.of(filledOrder()));

        service(executions, capacity, orders, mock(OrderLedgerService.class), paperTrading).recover(candidate);

        verify(executions, never()).markPaperOrderConfirmed(anyLong(), any());
        verify(paperTrading).recordOpenFill(1L, "paper-open-original-key", "BTCUSDT", "LONG", BigDecimal.ONE,
            new BigDecimal("100"), 10);
    }

    @Test
    void keepsPendingAndCapacityWhenLocalPaperOrderIsMissing() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperOpenForRecovery(eq(10L), any())).thenReturn(record());
        when(orders.selectList(any())).thenReturn(List.of());

        assertThrows(IllegalStateException.class, () -> service(executions, capacity, orders,
            mock(OrderLedgerService.class), mock(PaperTradingService.class)).recover(record()));

        verify(executions, never()).markPaperFailed(anyLong(), any());
        verify(capacity, never()).releaseFailed(anyLong(), anyString());
    }

    @Test
    void keepsPendingWhenLocalPaperOrderConflictsWithExecutionIdentity() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperOpenForRecovery(eq(10L), any())).thenReturn(record());
        var conflicting = filledOrder();
        conflicting.setSymbol("ETHUSDT");
        when(orders.selectList(any())).thenReturn(List.of(conflicting));

        assertThrows(IllegalStateException.class, () -> service(executions, capacity, orders,
            mock(OrderLedgerService.class), mock(PaperTradingService.class)).recover(record()));

        verify(executions, never()).markPaperOrderConfirmed(anyLong(), any());
        verify(executions, never()).markPaperFailed(anyLong(), any());
        verify(capacity, never()).releaseFailed(anyLong(), anyString());
    }

    @Test
    void refusesLatePaperSettlementAfterRecoveryHasAlreadyFinalizedTheExecution() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        var ledger = mock(OrderLedgerService.class);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperPendingForSettlement(10L)).thenReturn(null);

        assertThrows(IllegalStateException.class, () -> service(executions, capacity, orders, ledger, mock(PaperTradingService.class))
            .settle(record(), request(), result(), 10, null, new BigDecimal("100")));

        verifyNoInteractions(ledger);
    }
}
