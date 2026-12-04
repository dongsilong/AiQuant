package org.dromara.quant.execution;

import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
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
                                                         OpenCapacityMapper capacity, QuantOrderMapper orders) {
        var manager = new DataSourceTransactionManager(new DriverManagerDataSource(
            "jdbc:h2:mem:paper-recovery-" + UUID.randomUUID(), "sa", ""));
        return new PaperExecutionRecoveryService(executions, capacity, orders, mock(OrderLedgerService.class), manager);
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
        order.setOriginalQuantity(BigDecimal.ONE);
        order.setExecutedQuantity(BigDecimal.ONE);
        return order;
    }

    @Test
    void settlesLocalPaperOrderAndExecutionConfirmationInOneTransaction() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        var ledger = mock(OrderLedgerService.class);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperPendingForSettlement(10L)).thenReturn(record());
        when(executions.markPaperSettled(eq(10L), any())).thenReturn(1);
        var candidate = record();
        var request = new org.dromara.quant.exchange.ExchangeGateway.OrderRequest(
            new org.dromara.quant.exchange.ExchangeGateway.Credential("paper", "paper", "HMAC", "PAPER"),
            "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, null, false, "BOTH", "paper-client-id", false, null);
        var result = new org.dromara.quant.exchange.ExchangeGateway.OrderResult(null, "paper-client-id", "FILLED");
        var service = new PaperExecutionRecoveryService(executions, capacity, orders, ledger,
            new DataSourceTransactionManager(new DriverManagerDataSource(
                "jdbc:h2:mem:paper-settle-" + UUID.randomUUID(), "sa", "")));

        service.settle(candidate, request, result, 10, new BigDecimal("0.01"));

        var order = inOrder(capacity, executions, ledger);
        order.verify(capacity).lockCredential(1L);
        order.verify(executions).selectPaperPendingForSettlement(10L);
        order.verify(ledger).upsert(eq(1L), eq(2L), eq(3L), eq(request), eq(result), eq(10), eq(new BigDecimal("0.01")));
        order.verify(executions).markPaperSettled(eq(10L), any());
        assertEquals("CONFIRMED", candidate.getExecutionStatus());
        assertTrue(candidate.getPaperSettled());
    }

    @Test
    void rollsBackLocalLedgerTransactionWhenExecutionConfirmationCasFails() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        var ledger = mock(OrderLedgerService.class);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperPendingForSettlement(10L)).thenReturn(record());
        when(executions.markPaperSettled(eq(10L), any())).thenReturn(0);
        var candidate = record();
        var request = new org.dromara.quant.exchange.ExchangeGateway.OrderRequest(
            new org.dromara.quant.exchange.ExchangeGateway.Credential("paper", "paper", "HMAC", "PAPER"),
            "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, null, false, "BOTH", "paper-client-id", false, null);
        var result = new org.dromara.quant.exchange.ExchangeGateway.OrderResult(null, "paper-client-id", "FILLED");
        var service = new PaperExecutionRecoveryService(executions, capacity, orders, ledger,
            new DataSourceTransactionManager(new DriverManagerDataSource(
                "jdbc:h2:mem:paper-settle-cas-" + UUID.randomUUID(), "sa", "")));

        assertThrows(IllegalStateException.class, () -> service.settle(candidate, request, result, 10, null));

        assertEquals("PENDING", candidate.getExecutionStatus());
        verify(ledger).upsert(eq(1L), eq(2L), eq(3L), eq(request), eq(result), eq(10), isNull());
    }

    @Test
    void refusesLatePaperSettlementAfterRecoveryHasAlreadyFinalizedTheExecution() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        var ledger = mock(OrderLedgerService.class);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperPendingForSettlement(10L)).thenReturn(null);
        var candidate = record();
        var request = new org.dromara.quant.exchange.ExchangeGateway.OrderRequest(
            new org.dromara.quant.exchange.ExchangeGateway.Credential("paper", "paper", "HMAC", "PAPER"),
            "BTCUSDT", "BUY", "MARKET", BigDecimal.ONE, null, false, "BOTH", "paper-client-id", false, null);
        var result = new org.dromara.quant.exchange.ExchangeGateway.OrderResult(null, "paper-client-id", "FILLED");
        var service = new PaperExecutionRecoveryService(executions, capacity, orders, ledger,
            new DataSourceTransactionManager(new DriverManagerDataSource(
                "jdbc:h2:mem:paper-settle-fenced-" + UUID.randomUUID(), "sa", "")));

        assertThrows(IllegalStateException.class, () -> service.settle(candidate, request, result, 10, null));

        verifyNoInteractions(ledger);
    }

    @Test
    void restoresConfirmedStateWhenCompleteLocalPaperOrderExists() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperPendingForUpdate(eq(10L), any())).thenReturn(record());
        when(orders.selectList(any())).thenReturn(List.of(filledOrder()));
        when(executions.markPaperSettled(eq(10L), any())).thenReturn(1);

        service(executions, capacity, orders).recover(record());

        verify(executions).markPaperSettled(eq(10L), any());
        verify(executions, never()).markPaperFailed(anyLong(), any());
        verify(capacity, never()).releaseFailed(anyLong(), anyString());
    }

    @Test
    void failsAndReleasesCapacityWhenNoLocalPaperOrderExists() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperPendingForUpdate(eq(10L), any())).thenReturn(record());
        when(orders.selectList(any())).thenReturn(List.of());
        when(executions.markPaperFailed(eq(10L), any())).thenReturn(1);
        when(capacity.countReserved(1L, "paper-open-original-key")).thenReturn(0);

        service(executions, capacity, orders).recover(record());

        var order = inOrder(executions, capacity);
        order.verify(executions).markPaperFailed(eq(10L), any());
        order.verify(capacity).releaseFailed(1L, "paper-open-original-key");
        order.verify(capacity).countReserved(1L, "paper-open-original-key");
    }

    @Test
    void keepsPendingWhenLocalPaperOrderConflictsWithExecutionIdentity() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperPendingForUpdate(eq(10L), any())).thenReturn(record());
        var conflicting = filledOrder();
        conflicting.setSymbol("ETHUSDT");
        when(orders.selectList(any())).thenReturn(List.of(conflicting));

        assertThrows(IllegalStateException.class, () -> service(executions, capacity, orders).recover(record()));

        verify(executions, never()).markPaperSettled(anyLong(), any());
        verify(executions, never()).markPaperFailed(anyLong(), any());
        verify(capacity, never()).releaseFailed(anyLong(), anyString());
    }

    @Test
    void refusesToFinishWhenFailedReservationRemainsAfterRelease() {
        var executions = mock(QuantExecutionRecordMapper.class);
        var capacity = mock(OpenCapacityMapper.class);
        var orders = mock(QuantOrderMapper.class);
        when(capacity.lockCredential(1L)).thenReturn(List.of(1L));
        when(executions.selectPaperPendingForUpdate(eq(10L), any())).thenReturn(record());
        when(orders.selectList(any())).thenReturn(List.of());
        when(executions.markPaperFailed(eq(10L), any())).thenReturn(1);
        when(capacity.countReserved(1L, "paper-open-original-key")).thenReturn(1);

        assertThrows(IllegalStateException.class, () -> service(executions, capacity, orders).recover(record()));

        verify(capacity).releaseFailed(1L, "paper-open-original-key");
    }
}
