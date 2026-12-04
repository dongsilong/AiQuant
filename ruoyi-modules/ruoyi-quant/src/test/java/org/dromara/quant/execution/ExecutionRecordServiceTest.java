package org.dromara.quant.execution;

import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import org.mockito.InOrder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class ExecutionRecordServiceTest {
    private final QuantExecutionRecordMapper mapper = mock(QuantExecutionRecordMapper.class);
    private final ExecutionRecordService service = new ExecutionRecordService(mapper);

    @Test
    void openPendingCreationLocksCredentialBeforeInserting() {
        when(mapper.lockCredential(2L)).thenReturn(2L);
        var transactionalService = new ExecutionRecordService(mapper,
            new DataSourceTransactionManager(new DriverManagerDataSource(
                "jdbc:h2:mem:execution-record-lock-" + java.util.UUID.randomUUID(), "sa", "")));

        QuantExecutionRecord created = transactionalService.tryCreatePending(
            2L, 77L, 88L, "OPEN", "BTCUSDT", "open-key", "client-key");

        assertNotNull(created);
        InOrder order = inOrder(mapper);
        order.verify(mapper).lockCredential(2L);
        order.verify(mapper).insert(any(QuantExecutionRecord.class));
    }

    @Test
    void confirmsOpenWasNotReservedUnderSameCredentialLockUsedByCreation() {
        when(mapper.lockCredential(2L)).thenReturn(2L);
        when(mapper.selectOne(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class))).thenReturn(null);
        var transactionalService = new ExecutionRecordService(mapper,
            new DataSourceTransactionManager(new DriverManagerDataSource(
                "jdbc:h2:mem:execution-record-absence-" + java.util.UUID.randomUUID(), "sa", "")));

        assertTrue(transactionalService.confirmOpenNotReserved(2L, "open-key"));

        InOrder order = inOrder(mapper);
        order.verify(mapper).lockCredential(2L);
        order.verify(mapper).selectOne(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class));
    }

    @Test
    void doesNotConfirmOpenAbsenceWhenExecutionRecordExists() {
        when(mapper.lockCredential(2L)).thenReturn(2L);
        QuantExecutionRecord existing = new QuantExecutionRecord();
        existing.setCredentialId(2L);
        existing.setIdempotencyKey("open-key");
        when(mapper.selectOne(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class))).thenReturn(existing);
        var transactionalService = new ExecutionRecordService(mapper,
            new DataSourceTransactionManager(new DriverManagerDataSource(
                "jdbc:h2:mem:execution-record-present-" + java.util.UUID.randomUUID(), "sa", "")));

        assertFalse(transactionalService.confirmOpenNotReserved(2L, "open-key"));

        verify(mapper).lockCredential(2L);
    }

    @Test
    void refusesOpenAbsenceCheckWithoutTransactionalAccountLock() {
        assertThrows(IllegalStateException.class, () -> service.confirmOpenNotReserved(2L, "open-key"));
        verifyNoInteractions(mapper);
    }

    @Test
    void doesNotConfirmOpenAbsenceWhenCredentialRowCannotBeLocked() {
        when(mapper.lockCredential(2L)).thenReturn(null);
        var transactionalService = new ExecutionRecordService(mapper,
            new DataSourceTransactionManager(new DriverManagerDataSource(
                "jdbc:h2:mem:execution-record-missing-credential-" + java.util.UUID.randomUUID(), "sa", "")));

        assertFalse(transactionalService.confirmOpenNotReserved(2L, "open-key"));

        verify(mapper).lockCredential(2L);
        verify(mapper, never()).selectOne(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class));
    }

    @Test
    void closePendingCreationDoesNotAcquireOpenCapacityAccountLock() {
        var transactionalService = new ExecutionRecordService(mapper,
            new DataSourceTransactionManager(new DriverManagerDataSource(
                "jdbc:h2:mem:execution-record-close-" + java.util.UUID.randomUUID(), "sa", "")));

        assertNotNull(transactionalService.tryCreatePending(
            2L, 77L, 88L, "CLOSE", "BTCUSDT", "close-key", "client-key"));

        verify(mapper, never()).lockCredential(any());
        verify(mapper).insert(any(QuantExecutionRecord.class));
    }

    @Test
    void persistsRunModeWhenCreatingExecutionClaim() {
        when(mapper.lockCredential(2L)).thenReturn(2L);
        var transactionalService = new ExecutionRecordService(mapper,
            new DataSourceTransactionManager(new DriverManagerDataSource(
                "jdbc:h2:mem:execution-record-run-mode-" + java.util.UUID.randomUUID(), "sa", "")));

        QuantExecutionRecord created = transactionalService.tryCreatePending(
            2L, 77L, 88L, "OPEN", "BTCUSDT", "paper-key", "paper-client", "PAPER");

        assertNotNull(created);
        assertEquals("PAPER", created.getRunMode());
        var inserted = org.mockito.ArgumentCaptor.forClass(QuantExecutionRecord.class);
        verify(mapper).insert(inserted.capture());
        assertEquals("PAPER", inserted.getValue().getRunMode());
    }

    @Test
    void paperSettlementUsesDedicatedTransitionWithoutExchangeOrderId() {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setId(11L);
        record.setOperationType("OPEN");
        record.setRunMode("PAPER");
        record.setExecutionStatus("PENDING");
        when(mapper.markPaperSettled(eq(11L), any(LocalDateTime.class))).thenReturn(1);

        service.paperSettled(record);

        assertEquals("CONFIRMED", record.getExecutionStatus());
        assertEquals("FILLED", record.getExchangeOrderStatus());
        assertTrue(record.getPaperSettled());
        verify(mapper).markPaperSettled(eq(11L), any(LocalDateTime.class));
    }

    @Test
    void paperSettlementRejectsNonPaperOrNonOpenRecord() {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setId(12L);
        record.setOperationType("OPEN");
        record.setRunMode("TESTNET");

        assertThrows(IllegalArgumentException.class, () -> service.paperSettled(record));
        verifyNoInteractions(mapper);
    }

    @Test
    void recordsFirstVerifiedCloseAbsenceWithoutPrematurelyFailingUnknownExecution() {
        QuantExecutionRecord record = closeRecord();
        record.setExchangeOrderStatus("");
        LocalDateTime now = LocalDateTime.of(2026, 11, 20, 1, 30);

        when(mapper.recordVerifiedCloseAbsence(any(), any(), any(), any(), any(), any(), any(), any()))
            .thenReturn(1);

        assertFalse(service.recordVerifiedCloseAbsence(record, "无成交", now));
        assertEquals("UNKNOWN", record.getExecutionStatus());
        assertTrue(service.hasVerifiedAbsencePending(record));
        assertEquals(now, record.getUpdatedAt());
        verify(mapper).recordVerifiedCloseAbsence(eq(1L), eq(2L), eq(3L), eq("JCTUSDT"),
            eq("key"), eq("client"), startsWith("VERIFIED_ABSENCE_PENDING:"), eq(now));
    }

    @Test
    void marksCloseFailedOnlyAfterSecondCompleteCheckOneMinuteLater() {
        QuantExecutionRecord record = closeRecord();
        LocalDateTime now = LocalDateTime.of(2026, 11, 20, 1, 32);
        record.setErrorMessage("VERIFIED_ABSENCE_PENDING:无成交");
        record.setUpdatedAt(now.minusMinutes(1));

        when(mapper.markCloseNotExecutedAfterVerifiedAbsence(any(), any(), any(), any(), any(), any(), any(), any()))
            .thenReturn(1);

        assertTrue(service.recordVerifiedCloseAbsence(record, "无成交", now));
        assertEquals("FAILED", record.getExecutionStatus());
        assertTrue(service.hasVerifiedCloseAbsence(record));
        assertTrue(record.getErrorMessage().startsWith("VERIFIED_CLOSE_ABSENCE:"));
        verify(mapper).markCloseNotExecutedAfterVerifiedAbsence(eq(1L), eq(2L), eq(3L), eq("JCTUSDT"),
            eq("key"), eq("client"), startsWith("VERIFIED_CLOSE_ABSENCE:"), eq(now));
    }

    @Test
    void doesNotTreatAnUnrelatedFailedCloseAsVerifiedAbsence() {
        QuantExecutionRecord record = closeRecord();
        record.setExecutionStatus("FAILED");
        record.setErrorMessage("stage=QUERY_TRADING_RULES timeout");

        assertFalse(service.hasVerifiedCloseAbsence(record));
        assertFalse(service.recordVerifiedCloseAbsence(record, "无成交", LocalDateTime.now()));
        verifyNoInteractions(mapper);
    }

    @Test
    void reportsUnresolvedExecutionRecordsForStrategyRemovalGuard() {
        when(mapper.selectCount(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class)))
            .thenReturn(1L);

        assertTrue(service.hasUnresolvedForStrategy(77L));

        verify(mapper).selectCount(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class));
    }

    @Test
    void skipsExecutionLookupWhenStrategyIdentityIsMissing() {
        assertFalse(service.hasUnresolvedForStrategy(null));
        verifyNoInteractions(mapper);
    }

    private QuantExecutionRecord closeRecord() {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setId(1L);
        record.setCredentialId(2L);
        record.setStrategyInstanceId(3L);
        record.setOperationType("CLOSE");
        record.setSymbol("JCTUSDT");
        record.setIdempotencyKey("key");
        record.setClientOrderId("client");
        record.setExecutionStatus("UNKNOWN");
        return record;
    }
}
