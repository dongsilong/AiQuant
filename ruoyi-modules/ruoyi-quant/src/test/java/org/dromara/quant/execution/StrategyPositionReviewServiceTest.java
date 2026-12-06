package org.dromara.quant.execution;

import org.dromara.quant.execution.mapper.StrategyPositionReviewMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyPositionReviewServiceTest {
    private final StrategyPositionReviewMapper mapper = mock(StrategyPositionReviewMapper.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final TransactionStatus status = mock(TransactionStatus.class);
    private final StrategyPositionReviewService service;

    StrategyPositionReviewServiceTest() {
        when(manager.getTransaction(any())).thenReturn(status);
        service = new StrategyPositionReviewService(mapper, manager);
    }

    @Test
    void externalAdjustmentRequestMustPersistCaseAndAuditInOneTransaction() {
        String evidence = "a".repeat(64);
        String detail = "b".repeat(64);
        when(mapper.request(anyLong(), eq(20L), eq(30L), eq(40L), eq("cycle-1"), eq("BTCUSDT"),
            eq("EXTERNAL_ADJUSTMENT"), isNull(), isNull(), eq(2L), eq(evidence), eq(detail))).thenReturn(1);
        when(mapper.appendAudit(anyLong(), anyLong(), eq(2L), eq("REQUEST"), eq(evidence), eq(detail))).thenReturn(1);

        long caseId = service.request(20L, 30L, 40L, "cycle-1", "BTCUSDT",
            "EXTERNAL_ADJUSTMENT", null, null, 2L, evidence, detail);

        assertTrue(caseId > 0);
        verify(manager).commit(status);
    }

    @Test
    void strategyFillRequestRequiresRealTradeAndOrderIdentity() {
        assertThrows(IllegalArgumentException.class, () -> service.request(20L, 30L, 40L,
            "cycle-1", "BTCUSDT", "STRATEGY_FILL", null, 90L, 2L,
            "a".repeat(64), "b".repeat(64)));
        verifyNoInteractions(mapper);
    }

    @Test
    void approvalAndAuditMustCommitTogetherWithoutUnlockingPosition() {
        String evidence = "a".repeat(64);
        String detail = "b".repeat(64);
        when(mapper.approve(123L, 3L, evidence)).thenReturn(1);
        when(mapper.appendAudit(anyLong(), eq(123L), eq(3L), eq("APPROVE"), eq(evidence), eq(detail))).thenReturn(1);

        service.approve(123L, 3L, evidence, detail);

        verify(mapper).approve(123L, 3L, evidence);
        verify(mapper).appendAudit(anyLong(), eq(123L), eq(3L), eq("APPROVE"), eq(evidence), eq(detail));
        verify(manager).commit(status);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void auditFailureRollsBackApproval() {
        String evidence = "a".repeat(64);
        String detail = "b".repeat(64);
        when(mapper.approve(123L, 3L, evidence)).thenReturn(1);

        assertThrows(IllegalStateException.class, () -> service.approve(123L, 3L, evidence, detail));

        verify(manager).rollback(status);
        verify(manager, never()).commit(any());
    }

    @Test
    void requesterCannotApproveOwnCaseWhenMapperRejectsCas() {
        String evidence = "a".repeat(64);
        assertThrows(IllegalStateException.class,
            () -> service.approve(123L, 2L, evidence, "b".repeat(64)));
        verify(mapper).approve(123L, 2L, evidence);
        verify(mapper, never()).appendAudit(anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyString());
        verify(manager).rollback(status);
    }
}
