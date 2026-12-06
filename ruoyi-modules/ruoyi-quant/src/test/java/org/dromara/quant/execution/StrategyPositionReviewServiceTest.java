package org.dromara.quant.execution;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.execution.mapper.StrategyPositionReviewMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyPositionReviewServiceTest {
    private final StrategyPositionReviewMapper mapper = mock(StrategyPositionReviewMapper.class);
    private final QuantCredentialMapper credentials = mock(QuantCredentialMapper.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final TransactionStatus status = mock(TransactionStatus.class);
    private final StrategyPositionReviewService service;

    StrategyPositionReviewServiceTest() {
        when(manager.getTransaction(any())).thenReturn(status);
        service = new StrategyPositionReviewService(mapper, credentials, manager);
    }

    private void owner(long userId) {
        QuantCredential credential = new QuantCredential();
        credential.setId(20L);
        credential.setUserId(userId);
        when(credentials.selectById(20L)).thenReturn(credential);
    }

    private void caseOwner(long userId) {
        when(mapper.findCase(123L)).thenReturn(Map.of("credential_id", 20L));
        owner(userId);
    }

    @Test
    void externalAdjustmentRequestMustPersistCaseAndAuditInOneTransaction() {
        owner(2L);
        String evidence = "a".repeat(64);
        String detail = "b".repeat(64);
        when(mapper.request(anyLong(), eq(20L), eq(30L), eq(40L), eq("cycle-1"), eq("BTCUSDT"),
            eq("EXTERNAL_ADJUSTMENT"), isNull(), isNull(), eq(2L), eq(evidence), eq(detail), eq(false))).thenReturn(1);
        when(mapper.appendAudit(anyLong(), anyLong(), eq(2L), eq("REQUEST"), eq(evidence), eq(detail))).thenReturn(1);

        long caseId = service.request(20L, 30L, 40L, "cycle-1", "BTCUSDT",
            "EXTERNAL_ADJUSTMENT", null, null, 2L, evidence, detail);

        assertTrue(caseId > 0);
        verify(manager).commit(status);
    }

    @Test
    void strategyFillRequestRequiresRealTradeAndOrderIdentity() {
        owner(2L);
        assertThrows(IllegalArgumentException.class, () -> service.request(20L, 30L, 40L,
            "cycle-1", "BTCUSDT", "STRATEGY_FILL", null, 90L, 2L,
            "a".repeat(64), "b".repeat(64)));
        verifyNoInteractions(mapper);
    }

    @Test
    void approvalAndAuditMustCommitTogetherWithoutUnlockingPosition() {
        caseOwner(3L);
        String evidence = "a".repeat(64);
        String detail = "b".repeat(64);
        when(mapper.approve(123L, 3L, evidence, 3L, false)).thenReturn(1);
        when(mapper.appendAudit(anyLong(), eq(123L), eq(3L), eq("APPROVE"), eq(evidence), eq(detail))).thenReturn(1);

        service.approve(123L, 3L, evidence, detail);

        verify(mapper).findCase(123L);
        verify(mapper).approve(123L, 3L, evidence, 3L, false);
        verify(mapper).appendAudit(anyLong(), eq(123L), eq(3L), eq("APPROVE"), eq(evidence), eq(detail));
        verify(manager).commit(status);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void auditFailureRollsBackApproval() {
        caseOwner(3L);
        String evidence = "a".repeat(64);
        String detail = "b".repeat(64);
        when(mapper.approve(123L, 3L, evidence, 3L, false)).thenReturn(1);

        assertThrows(IllegalStateException.class, () -> service.approve(123L, 3L, evidence, detail));

        verify(mapper).findCase(123L);
        verify(manager).rollback(status);
        verify(manager, never()).commit(any());
    }

    @Test
    void requesterCannotApproveOwnCaseWhenMapperRejectsCas() {
        caseOwner(2L);
        String evidence = "a".repeat(64);
        assertThrows(IllegalStateException.class,
            () -> service.approve(123L, 2L, evidence, "b".repeat(64)));
        verify(mapper).approve(123L, 2L, evidence, 2L, false);
        verify(mapper, never()).appendAudit(anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyString());
        verify(manager).rollback(status);
    }

    @Test
    void executionClaimAndAuditMustCommitTogether() {
        caseOwner(3L);
        when(mapper.findCase(123L)).thenReturn(Map.of("credential_id", 20L, "state", "APPROVED"));
        when(mapper.claimExecution(eq(123L), eq(3L), anyString(), eq(120), eq(3L), eq(false))).thenReturn(1);
        when(mapper.appendAudit(anyLong(), eq(123L), eq(3L), eq("EXECUTION_START"), anyString(), anyString())).thenReturn(1);

        StrategyPositionReviewService.ExecutionClaim claim = service.claimExecution(123L, 3L, 120, "a".repeat(64), "b".repeat(64));

        assertEquals("123", claim.caseId());
        assertNotNull(claim.claimToken());
        verify(mapper).claimExecution(eq(123L), eq(3L), eq(claim.claimToken()), eq(120), eq(3L), eq(false));
        verify(manager).commit(status);
    }

    @Test
    void executionClaimAuditFailureRollsBackClaim() {
        caseOwner(3L);
        when(mapper.findCase(123L)).thenReturn(Map.of("credential_id", 20L, "state", "APPROVED"));
        when(mapper.claimExecution(eq(123L), eq(3L), anyString(), eq(120), eq(3L), eq(false))).thenReturn(1);

        assertThrows(IllegalStateException.class, () -> service.claimExecution(123L, 3L, 120, "a".repeat(64), "b".repeat(64)));

        verify(mapper).claimExecution(eq(123L), eq(3L), anyString(), eq(120), eq(3L), eq(false));
        verify(mapper).appendAudit(anyLong(), eq(123L), eq(3L), eq("EXECUTION_START"), anyString(), anyString());
        verify(manager).rollback(status);
        verify(manager, never()).commit(any());
    }

    @Test
    void requesterCannotClaimExecutionEvenWhenCaseWasApproved() {
        caseOwner(2L);
        when(mapper.findCase(123L)).thenReturn(Map.of("credential_id", 20L, "state", "APPROVED"));
        when(mapper.claimExecution(eq(123L), eq(2L), anyString(), eq(120), eq(2L), eq(false))).thenReturn(0);
        assertThrows(IllegalStateException.class, () -> service.claimExecution(123L, 2L, 120, "a".repeat(64), "b".repeat(64)));
        verify(mapper).claimExecution(eq(123L), eq(2L), anyString(), eq(120), eq(2L), eq(false));
        verify(mapper, never()).appendAudit(anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyString());
        verify(manager).rollback(status);
    }

    @Test
    void executionClaimRejectsUnapprovedCase() {
        caseOwner(3L);
        when(mapper.findCase(123L)).thenReturn(Map.of("credential_id", 20L, "state", "PENDING"));
        assertThrows(IllegalStateException.class, () -> service.claimExecution(123L, 3L, 120, "a".repeat(64), "b".repeat(64)));
        verify(mapper, never()).claimExecution(anyLong(), anyLong(), anyString(), anyInt(), anyLong(), anyBoolean());
        verify(manager).rollback(status);
    }

    @Test
    void staleExecutionClaimCannotRecordFailure() {
        caseOwner(3L);
        when(mapper.failExecution(123L, "stale-token", 3L, "failed", "a".repeat(64), 3L, false)).thenReturn(0);
        assertThrows(IllegalStateException.class, () -> service.failExecution(123L, 3L, "stale-token", "failed", "a".repeat(64), "b".repeat(64)));
        verify(mapper, never()).appendAudit(anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyString());
        verify(manager).rollback(status);
    }

    @Test
    void executionSuccessRequiresDatabaseVerifiedAttributionAndAudit() {
        caseOwner(3L);
        when(mapper.completeExecution(123L, "owned-token", 3L, "c".repeat(64), 3L, false)).thenReturn(1);
        when(mapper.appendAudit(anyLong(), eq(123L), eq(3L), eq("EXECUTION_SUCCEEDED"), eq("a".repeat(64)), eq("b".repeat(64)))).thenReturn(1);

        service.completeExecution(123L, 3L, "owned-token", "c".repeat(64), "a".repeat(64), "b".repeat(64));

        verify(mapper).completeExecution(123L, "owned-token", 3L, "c".repeat(64), 3L, false);
        verify(manager).commit(status);
    }

    @Test
    void staleExecutionCannotFinalizeSuccessfully() {
        caseOwner(3L);
        when(mapper.completeExecution(123L, "stale-token", 3L, "c".repeat(64), 3L, false)).thenReturn(0);
        assertThrows(IllegalStateException.class, () -> service.completeExecution(123L, 3L, "stale-token", "c".repeat(64), "a".repeat(64), "b".repeat(64)));
        verify(mapper, never()).appendAudit(anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyString());
        verify(manager).rollback(status);
    }

    @Test
    void executionSuccessAuditFailureRollsBackFinalization() {
        caseOwner(3L);
        when(mapper.completeExecution(123L, "owned-token", 3L, "c".repeat(64), 3L, false)).thenReturn(1);
        assertThrows(IllegalStateException.class, () -> service.completeExecution(123L, 3L, "owned-token", "c".repeat(64), "a".repeat(64), "b".repeat(64)));
        verify(mapper).completeExecution(123L, "owned-token", 3L, "c".repeat(64), 3L, false);
        verify(manager).rollback(status);
        verify(manager, never()).commit(any());
    }

    @Test
    void executionFailureAndAuditMustCommitTogether() {
        caseOwner(3L);
        when(mapper.failExecution(123L, "owned-token", 3L, "exchange history incomplete", "a".repeat(64), 3L, false)).thenReturn(1);
        when(mapper.appendAudit(anyLong(), eq(123L), eq(3L), eq("EXECUTION_FAILED"), eq("a".repeat(64)), eq("b".repeat(64)))).thenReturn(1);

        service.failExecution(123L, 3L, "owned-token", "exchange history incomplete", "a".repeat(64), "b".repeat(64));

        verify(mapper).failExecution(123L, "owned-token", 3L, "exchange history incomplete", "a".repeat(64), 3L, false);
        verify(manager).commit(status);
    }

    @Test
    void anotherCredentialOwnerCannotRequestReview() {
        owner(99L);
        assertThrows(IllegalStateException.class, () -> service.request(20L, 30L, 40L,
            "cycle-1", "BTCUSDT", "EXTERNAL_ADJUSTMENT", null, null, 2L,
            "a".repeat(64), "b".repeat(64)));
        verifyNoInteractions(mapper);
    }

    @Test
    void anotherCredentialOwnerCannotReadCaseOrAudit() {
        caseOwner(99L);
        assertThrows(IllegalStateException.class, () -> service.findCase(123L, 2L));
        assertThrows(IllegalStateException.class, () -> service.audit(123L, 2L));
        verify(mapper, never()).listAudit(123L);
    }
}
