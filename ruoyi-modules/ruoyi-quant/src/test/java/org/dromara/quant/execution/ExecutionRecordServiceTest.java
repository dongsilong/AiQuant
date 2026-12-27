package org.dromara.quant.execution;

import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class ExecutionRecordServiceTest {
    private final QuantExecutionRecordMapper mapper = mock(QuantExecutionRecordMapper.class);
    private final ExecutionRecordService service = new ExecutionRecordService(mapper);

    @Test
    void reservedHedgeClosePersistsExactTriggerFactsWithoutChangingReservationIdentity() {
        var fact = new org.dromara.quant.runtime.telemetry.CloseTriggerFacts(5L, "cycle-1", new java.math.BigDecimal("98"),
            1798040000000L, 10, new java.math.BigDecimal("-0.2040816327"), "PRECHECK_MARK");
        when(mapper.insert(any(QuantExecutionRecord.class))).thenReturn(1);
        var r = service.tryCreateReservedHedgeClose(2L, 4L, 3L, "JCTUSDT", java.math.BigDecimal.ONE, "key", "client", 5L, "cycle-1", fact);
        assertEquals("RESERVED", r.getExecutionStatus()); assertEquals(fact.returnRate(), r.getCloseTriggerReturnRate());
        assertEquals(fact.markPrice(), r.getCloseTriggerMarkPrice()); assertEquals(fact.markAtEpochMs(), r.getCloseTriggerAtEpochMs());
        assertEquals(fact.leverage(), r.getCloseTriggerLeverage()); assertEquals(fact.source(), r.getCloseTriggerSource());
        assertNull(r.getExchangeOrderId());
        var wrong = service.tryCreateReservedHedgeClose(2L, 4L, 3L, "JCTUSDT", java.math.BigDecimal.ONE, "key2", "client2", 5L, "cycle-2", fact);
        assertEquals("RESERVED", wrong.getExecutionStatus()); assertNull(wrong.getCloseTriggerReturnRate());
    }

    @Test
    void findsUnresolvedExecutionIntentsForTheRequestedStrategyInstance() {
        var expected = java.util.List.of(closeRecord());
        when(mapper.findUnresolvedByStrategyInstance(3L)).thenReturn(expected);

        assertSame(expected, service.findUnresolvedByStrategyInstance(3L));
        assertTrue(service.findUnresolvedByStrategyInstance(null).isEmpty());

        verify(mapper).findUnresolvedByStrategyInstance(3L);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void findsUnresolvedExecutionIntentsForStrategyIncludingLegacyRowsWithoutInstanceId() {
        var expected = java.util.List.of(closeRecord());
        when(mapper.findUnresolvedByStrategy(2L)).thenReturn(expected);

        assertSame(expected, service.findUnresolvedByStrategy(2L));
        assertTrue(service.findUnresolvedByStrategy(null).isEmpty());

        verify(mapper).findUnresolvedByStrategy(2L);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void locksExactExecutionRecordForSettlementWithinCallerTransaction() {
        QuantExecutionRecord expected = closeRecord();
        when(mapper.findForUpdate(2L, "key")).thenReturn(expected);

        assertSame(expected, service.findForUpdate(2L, "key"));
        assertNull(service.findForUpdate(null, "key"));
        assertNull(service.findForUpdate(2L, " "));

        verify(mapper).findForUpdate(2L, "key");
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void persistsExactPositionAndCycleIdentityOnStrategyCloseIntent() {
        when(mapper.insert(any(QuantExecutionRecord.class))).thenReturn(1);

        QuantExecutionRecord record = service.tryCreatePending(1L, 2L, 3L, "CLOSE", "BTCUSDT", "close-long",
            "close-client", 88L, "cycle-long");

        assertEquals(88L, record.getPositionId());
        assertEquals("cycle-long", record.getPositionCycleKey());
        var captor = org.mockito.ArgumentCaptor.forClass(QuantExecutionRecord.class);
        verify(mapper).insert(captor.capture());
        assertEquals(88L, captor.getValue().getPositionId());
        assertEquals("cycle-long", captor.getValue().getPositionCycleKey());
    }

    @Test
    void rejectsPositionCycleKeyLongerThanExecutionLedgerColumn() {
        assertThrows(IllegalArgumentException.class, () -> service.tryCreatePending(1L, 2L, 3L, "CLOSE", "BTCUSDT",
            "close-long", "close-client", 88L, "1234567890123456789012345678901234567"));
        verifyNoInteractions(mapper);
    }

    @Test
    void rejectsIncompletePositionIdentityBeforePersistingCloseIntent() {
        assertThrows(IllegalArgumentException.class, () -> service.tryCreatePending(1L, 2L, 3L, "CLOSE", "BTCUSDT",
            "close-long", "close-client", 88L, null));
        verifyNoInteractions(mapper);
    }

    @Test
    void atomicallyPersistsPaperClosePriceWithConfirmedFilledState() {
        QuantExecutionRecord record = closeRecord();
        record.setExecutionStatus("PENDING");
        LocalDateTime now = LocalDateTime.of(2026, 12, 6, 3, 0);
        record.setTargetQuantity(new java.math.BigDecimal("0.25"));
        when(mapper.markPaperCloseAccepted(eq(1L), eq(2L), eq("key"), isNull(),
            eq(new java.math.BigDecimal("0.25")), eq(new java.math.BigDecimal("123.45")), any())).thenReturn(1);

        service.acceptedPaperClose(record, new java.math.BigDecimal("123.45"));

        assertEquals("CONFIRMED", record.getExecutionStatus());
        assertEquals("FILLED", record.getExchangeOrderStatus());
        assertEquals(new java.math.BigDecimal("123.45"), record.getPaperClosePrice());
        assertNotNull(record.getUpdatedAt());
        verify(mapper).markPaperCloseAccepted(eq(1L), eq(2L), eq("key"), isNull(),
            eq(new java.math.BigDecimal("0.25")), eq(new java.math.BigDecimal("123.45")), any());
    }

    @Test
    void atomicallyPersistsAccountLevelPaperPositionIdentityAndQuantity() {
        QuantExecutionRecord record = closeRecord();
        record.setStrategyInstanceId(null);
        record.setExecutionStatus("PENDING");
        java.math.BigDecimal quantity = new java.math.BigDecimal("0.40");
        when(mapper.markPaperCloseAccepted(eq(1L), eq(2L), eq("key"), eq(88L),
            eq(quantity), eq(new java.math.BigDecimal("123.45")), any())).thenReturn(1);

        service.acceptedPaperClose(record, new java.math.BigDecimal("123.45"), 88L, quantity);

        assertEquals(88L, record.getPositionId());
        assertEquals(quantity, record.getTargetQuantity());
        assertEquals("CONFIRMED", record.getExecutionStatus());
        verify(mapper).markPaperCloseAccepted(eq(1L), eq(2L), eq("key"), eq(88L),
            eq(quantity), eq(new java.math.BigDecimal("123.45")), any());
    }

    @Test
    void rejectsAccountLevelPaperCloseWithoutPositionIdentity() {
        QuantExecutionRecord record = closeRecord();
        record.setStrategyInstanceId(null);
        record.setTargetQuantity(new java.math.BigDecimal("0.25"));

        assertThrows(IllegalArgumentException.class,
            () -> service.acceptedPaperClose(record, new java.math.BigDecimal("123.45")));
        verifyNoInteractions(mapper);
    }

    @Test
    void rejectsPaperCloseWithoutValidPriceBeforeDatabaseUpdate() {
        QuantExecutionRecord record = closeRecord();
        record.setExecutionStatus("PENDING");

        assertThrows(IllegalArgumentException.class, () -> service.acceptedPaperClose(record, null));
        assertThrows(IllegalArgumentException.class,
            () -> service.acceptedPaperClose(record, java.math.BigDecimal.ZERO));
        verifyNoInteractions(mapper);
    }

    @Test
    void claimsPaperCloseRecoveryOnlyForConfirmedUnsettledClose() {
        QuantExecutionRecord record = closeRecord();
        record.setExecutionStatus("CONFIRMED");
        record.setPaperSettled(false);
        record.setRecoveryAttempts(2);
        when(mapper.claimPaperCloseRecovery(eq(1L), any(), any())).thenReturn(1);

        assertTrue(service.claimPaperCloseRecovery(record));

        assertEquals(3, record.getRecoveryAttempts());
        assertNotNull(record.getLastRecoveryAt());
        verify(mapper).claimPaperCloseRecovery(eq(1L), any(), any());
    }

    @Test
    void doesNotClaimSettledOrUnconfirmedPaperClose() {
        QuantExecutionRecord record = closeRecord();
        record.setExecutionStatus("PENDING");
        assertFalse(service.claimPaperCloseRecovery(record));
        record.setExecutionStatus("CONFIRMED");
        record.setPaperSettled(true);
        assertFalse(service.claimPaperCloseRecovery(record));
        verifyNoInteractions(mapper);
    }

    @Test
    void returnsFalseWhenAnotherRecoveryNodeOwnsPaperCloseLease() {
        QuantExecutionRecord record = closeRecord();
        record.setExecutionStatus("CONFIRMED");
        record.setPaperSettled(false);
        when(mapper.claimPaperCloseRecovery(eq(1L), any(), any())).thenReturn(0);

        assertFalse(service.claimPaperCloseRecovery(record));

        assertEquals(0, record.getRecoveryAttempts() == null ? 0 : record.getRecoveryAttempts());
        assertNull(record.getLastRecoveryAt());
    }

    @Test
    void keepsPaperCloseUnconfirmedWhenAtomicPricePersistenceLosesRace() {
        QuantExecutionRecord record = closeRecord();
        record.setExecutionStatus("PENDING");
        record.setTargetQuantity(new java.math.BigDecimal("0.25"));
        when(mapper.markPaperCloseAccepted(any(), any(), any(), any(), any(), any(), any())).thenReturn(0);

        assertThrows(IllegalStateException.class,
            () -> service.acceptedPaperClose(record, new java.math.BigDecimal("123.45")));

        assertEquals("PENDING", record.getExecutionStatus());
        assertNull(record.getPaperClosePrice());
    }

    @Test
    void scansReservedManualClosesWithBoundedBatchSize() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 6, 3, 0);
        java.util.List<QuantExecutionRecord> expected = java.util.List.of(reservedCloseRecord());
        java.util.List<Long> instanceIds = java.util.List.of(3L, 4L);
        when(mapper.findReservedManualCloses(instanceIds, now, 100)).thenReturn(expected);

        assertSame(expected, service.findReservedManualCloses(instanceIds, now, 500));

        verify(mapper).findReservedManualCloses(instanceIds, now, 100);
    }

    @Test
    void scanDeduplicatesLocalInstancesAndClampsBatchSizeToAtLeastOne() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 6, 3, 0);
        java.util.List<Long> instanceIds = java.util.Arrays.asList(3L, null, 3L, 4L);
        when(mapper.findReservedManualCloses(java.util.List.of(3L, 4L), now, 1)).thenReturn(java.util.List.of());

        assertTrue(service.findReservedManualCloses(instanceIds, now, 0).isEmpty());

        verify(mapper).findReservedManualCloses(java.util.List.of(3L, 4L), now, 1);
    }

    @Test
    void rejectsMissingScanTime() {
        assertTrue(service.findReservedManualCloses(java.util.List.of(), LocalDateTime.now(), 20).isEmpty());
        assertTrue(service.findReservedManualCloses(java.util.List.of(1L), null, 20).isEmpty());
        verifyNoInteractions(mapper);
    }

    @Test
    void claimsReservedManualCloseWithoutChangingItsExecutionStatus() {
        QuantExecutionRecord record = reservedCloseRecord();
        LocalDateTime now = LocalDateTime.of(2026, 12, 6, 3, 0);
        LocalDateTime until = now.plusSeconds(30);
        when(mapper.claimReservedManualClose(any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any(), any(), any(), any())).thenReturn(1);

        assertTrue(service.claimReservedManualClose(record, "runtime-claim-1", now, until));

        assertEquals("RESERVED", record.getExecutionStatus());
        assertEquals("runtime-claim-1", record.getClaimToken());
        assertEquals(until, record.getClaimUntil());
        verify(mapper).claimReservedManualClose(eq(1L), eq(2L), eq(4L), eq(3L), eq("JCTUSDT"),
            eq(5L), eq("cycle-1"), eq(new java.math.BigDecimal("0.25")), eq("key"), eq("client"),
            eq("runtime-claim-1"), eq(now), eq(until));
    }

    @Test
    void doesNotClaimWhenAnotherRuntimeOwnsTheUnexpiredReservation() {
        QuantExecutionRecord record = reservedCloseRecord();
        LocalDateTime now = LocalDateTime.of(2026, 12, 6, 3, 0);
        when(mapper.claimReservedManualClose(any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any(), any(), any(), any())).thenReturn(0);

        assertFalse(service.claimReservedManualClose(record, "runtime-claim-2", now, now.plusSeconds(30)));

        assertNull(record.getClaimToken());
        verify(mapper).claimReservedManualClose(any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any(), eq("runtime-claim-2"), eq(now), eq(now.plusSeconds(30)));
    }

    @Test
    void refusesToClaimNonReservedOrIncompleteCloseRecords() {
        QuantExecutionRecord record = reservedCloseRecord();
        record.setExecutionStatus("UNKNOWN");

        assertFalse(service.claimReservedManualClose(record, "runtime-claim", LocalDateTime.now(),
            LocalDateTime.now().plusSeconds(30)));
        verifyNoInteractions(mapper);
    }

    private QuantExecutionRecord reservedCloseRecord() {
        QuantExecutionRecord record = closeRecord();
        record.setStrategyId(4L);
        record.setPositionId(5L);
        record.setPositionCycleKey("cycle-1");
        record.setTargetQuantity(new java.math.BigDecimal("0.25"));
        record.setExecutionStatus("RESERVED");
        return record;
    }

    @Test
    void releaseOnlyTheExactStillOwnedUnsentCloseClaim() {
        var r = reservedCloseRecord();
        r.setClaimToken("claim-a");
        r.setClaimUntil(LocalDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(2));
        when(mapper.releaseReservedManualCloseClaim(eq(1L), eq(2L), eq(4L), eq(3L), eq("JCTUSDT"),
            eq(5L), eq("cycle-1"), eq(new java.math.BigDecimal("0.25")), eq("key"), eq("client"), eq("claim-a"), any()))
            .thenReturn(0, 1);
        assertFalse(service.releaseReservedManualCloseClaim(r, "stale-token"));
        assertFalse(service.releaseReservedManualCloseClaim(r, "claim-a"));
        assertEquals("claim-a", r.getClaimToken());
        assertTrue(service.releaseReservedManualCloseClaim(r, "claim-a"));
        assertEquals("RESERVED", r.getExecutionStatus());
        assertNull(r.getClaimToken()); assertNull(r.getClaimUntil());
        assertFalse(service.releaseReservedManualCloseClaim(r, "claim-a"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"PENDING", "UNKNOWN", "CONFIRMED", "FAILED"})
    void cannotReleasePotentiallySentOrTerminalClose(String status) {
        var r = reservedCloseRecord(); r.setExecutionStatus(status);
        r.setClaimToken("claim-a"); r.setClaimUntil(LocalDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(2));
        assertFalse(service.releaseReservedManualCloseClaim(r, "claim-a"));
        verifyNoInteractions(mapper);
    }

    @Test
    void cannotReleaseWithExchangeEvidenceOrExpiredClaim() {
        var r = reservedCloseRecord(); r.setClaimToken("claim-a");
        r.setClaimUntil(LocalDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(2));
        r.setExchangeOrderId(99L);
        assertFalse(service.releaseReservedManualCloseClaim(r, "claim-a"));
        r.setExchangeOrderId(null); r.setExchangeOrderStatus("NEW");
        assertFalse(service.releaseReservedManualCloseClaim(r, "claim-a"));
        r.setExchangeOrderStatus(null); r.setClaimUntil(LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(1));
        assertFalse(service.releaseReservedManualCloseClaim(r, "claim-a"));
        verifyNoInteractions(mapper);
    }

    @Test
    void atomicallyFailsReservedManualCloseOnlyBeforeDispatch() {
        QuantExecutionRecord record = reservedCloseRecord();
        LocalDateTime now = LocalDateTime.now(java.time.ZoneOffset.UTC);
        record.setClaimToken("runtime-claim-1");
        record.setClaimUntil(now.plusMinutes(2));
        when(mapper.failReservedManualClose(eq(1L), eq(2L), eq(4L), eq(3L), eq("JCTUSDT"),
            eq(5L), eq("cycle-1"), eq(new java.math.BigDecimal("0.25")), eq("key"), eq("client"),
            eq("runtime-claim-1"), eq("持仓事实已变化，命令未发送"), any())).thenReturn(1);

        assertTrue(service.failReservedManualClose(record, "runtime-claim-1", "持仓事实已变化，命令未发送"));

        assertEquals("FAILED", record.getExecutionStatus());
        assertEquals("持仓事实已变化，命令未发送", record.getErrorMessage());
        assertNull(record.getClaimToken());
        assertNull(record.getClaimUntil());
        assertNotNull(record.getUpdatedAt());
        verify(mapper).failReservedManualClose(eq(1L), eq(2L), eq(4L), eq(3L), eq("JCTUSDT"),
            eq(5L), eq("cycle-1"), eq(new java.math.BigDecimal("0.25")), eq("key"), eq("client"),
            eq("runtime-claim-1"), eq("持仓事实已变化，命令未发送"), any());
    }

    @Test
    void refusesToFailReservedManualCloseWhenClaimDoesNotMatchOrHasExpired() {
        QuantExecutionRecord record = reservedCloseRecord();
        LocalDateTime now = LocalDateTime.now(java.time.ZoneOffset.UTC);
        record.setClaimToken("runtime-claim-1");
        record.setClaimUntil(now);

        assertFalse(service.failReservedManualClose(record, "wrong-token", "not sent"));
        assertFalse(service.failReservedManualClose(record, "runtime-claim-1", "not sent"));

        assertEquals("RESERVED", record.getExecutionStatus());
        verifyNoInteractions(mapper);
    }

    @Test
    void promotesClaimedReservedManualCloseToPendingOnlyOnce() {
        QuantExecutionRecord record = reservedCloseRecord();
        LocalDateTime now = LocalDateTime.of(2026, 12, 6, 3, 0);
        record.setClaimToken("runtime-claim-1");
        record.setClaimUntil(now.plusSeconds(30));
        when(mapper.promoteReservedManualClose(any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any(), any(), any())).thenReturn(1);

        assertTrue(service.promoteReservedManualClose(record, "runtime-claim-1", now));

        assertEquals("PENDING", record.getExecutionStatus());
        assertNull(record.getClaimToken());
        assertNull(record.getClaimUntil());
        assertEquals(now, record.getUpdatedAt());
        verify(mapper).promoteReservedManualClose(eq(1L), eq(2L), eq(4L), eq(3L), eq("JCTUSDT"),
            eq(5L), eq("cycle-1"), eq(new java.math.BigDecimal("0.25")), eq("key"), eq("client"),
            eq("runtime-claim-1"), eq(now));
    }

    @Test
    void rejectsWrongOrExpiredManualCloseClaimBeforeDatabasePromotion() {
        QuantExecutionRecord record = reservedCloseRecord();
        LocalDateTime now = LocalDateTime.of(2026, 12, 6, 3, 0);
        record.setClaimToken("runtime-claim-1");
        record.setClaimUntil(now);

        assertFalse(service.promoteReservedManualClose(record, "wrong-token", now));
        assertFalse(service.promoteReservedManualClose(record, "runtime-claim-1", now));
        assertEquals("RESERVED", record.getExecutionStatus());
        verifyNoInteractions(mapper);
    }

    @Test
    void leavesReservedManualCloseUnchangedWhenAtomicPromotionLosesRace() {
        QuantExecutionRecord record = reservedCloseRecord();
        LocalDateTime now = LocalDateTime.of(2026, 12, 6, 3, 0);
        record.setClaimToken("runtime-claim-1");
        record.setClaimUntil(now.plusSeconds(30));
        when(mapper.promoteReservedManualClose(any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any(), any(), any())).thenReturn(0);

        assertFalse(service.promoteReservedManualClose(record, "runtime-claim-1", now));

        assertEquals("RESERVED", record.getExecutionStatus());
        assertEquals("runtime-claim-1", record.getClaimToken());
        verify(mapper).promoteReservedManualClose(any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any(), eq("runtime-claim-1"), eq(now));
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
    void createsReservedOpenWithExactIdentityAndQuantity() {
        when(mapper.insert(any(QuantExecutionRecord.class))).thenAnswer(invocation -> {
            QuantExecutionRecord record = invocation.getArgument(0);
            record.setId(91L);
            return 1;
        });

        QuantExecutionRecord record = service.tryCreateReservedOpen(2L, 4L, 3L, "BTCUSDT",
            new java.math.BigDecimal("0.25"), "open-long-key", "open-long-client");

        assertEquals(91L, record.getId());
        assertEquals("OPEN", record.getOperationType());
        assertEquals("RESERVED", record.getExecutionStatus());
        assertEquals(new java.math.BigDecimal("0.25"), record.getTargetQuantity());
        assertEquals("open-long-key", record.getIdempotencyKey());
        assertEquals("open-long-client", record.getClientOrderId());
        assertNull(record.getPositionId());
        assertNull(record.getPositionCycleKey());
    }

    @Test
    void rejectsIncompleteReservedOpenBeforeInsert() {
        assertThrows(IllegalArgumentException.class, () -> service.tryCreateReservedOpen(
            2L, 4L, 3L, "BTCUSDT", java.math.BigDecimal.ZERO, "key", "client"));
        verifyNoInteractions(mapper);
    }

    @Test
    void claimsAndPromotesReservedOpenOnlyWithExactLiveClaim() {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setId(91L);
        record.setCredentialId(2L);
        record.setStrategyId(4L);
        record.setStrategyInstanceId(3L);
        record.setOperationType("OPEN");
        record.setSymbol("BTCUSDT");
        record.setTargetQuantity(new java.math.BigDecimal("0.25"));
        record.setIdempotencyKey("open-key");
        record.setClientOrderId("open-client");
        record.setExecutionStatus("RESERVED");
        LocalDateTime now = LocalDateTime.of(2026, 12, 12, 3, 0);
        LocalDateTime until = now.plusSeconds(30);
        when(mapper.claimReservedOpen(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
            .thenReturn(1);
        when(mapper.promoteReservedOpen(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
            .thenReturn(1);

        assertTrue(service.claimReservedOpen(record, "claim-open", now, until));
        assertEquals("claim-open", record.getClaimToken());
        assertTrue(service.promoteReservedOpen(record, "claim-open", now.plusSeconds(1)));

        assertEquals("PENDING", record.getExecutionStatus());
        assertNull(record.getClaimToken());
        assertNull(record.getClaimUntil());
        verify(mapper).claimReservedOpen(eq(91L), eq(2L), eq(4L), eq(3L), eq("BTCUSDT"),
            eq(new java.math.BigDecimal("0.25")), eq("open-key"), eq("open-client"),
            eq("claim-open"), eq(now), eq(until));
        verify(mapper).promoteReservedOpen(eq(91L), eq(2L), eq(4L), eq(3L), eq("BTCUSDT"),
            eq(new java.math.BigDecimal("0.25")), eq("open-key"), eq("open-client"),
            eq("claim-open"), eq(now.plusSeconds(1)));
    }

    @Test
    void rejectsMismatchedPromotionAndUsesMapperCasForExpiredReservation() {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setId(91L);
        record.setCredentialId(2L);
        record.setStrategyId(4L);
        record.setStrategyInstanceId(3L);
        record.setOperationType("OPEN");
        record.setSymbol("BTCUSDT");
        record.setTargetQuantity(new java.math.BigDecimal("0.25"));
        record.setIdempotencyKey("open-key");
        record.setClientOrderId("open-client");
        record.setExecutionStatus("RESERVED");
        LocalDateTime now = LocalDateTime.of(2026, 12, 12, 3, 0);
        record.setClaimToken("claim-open");
        record.setClaimUntil(now);

        assertFalse(service.promoteReservedOpen(record, "wrong", now));
        assertFalse(service.promoteReservedOpen(record, "claim-open", now));
        assertFalse(service.claimReservedOpen(record, "claim-open", now, now.plusSeconds(30)));
        verify(mapper).claimReservedOpen(eq(91L), eq(2L), eq(4L), eq(3L), eq("BTCUSDT"),
            eq(new java.math.BigDecimal("0.25")), eq("open-key"), eq("open-client"),
            eq("claim-open"), eq(now), eq(now.plusSeconds(30)));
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
