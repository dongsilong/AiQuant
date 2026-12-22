package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.springframework.dao.DuplicateKeyException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("dev")
class QuantStrategyHedgeRoundServiceTest {

    private final QuantStrategyHedgeRoundMapper mapper = mock(QuantStrategyHedgeRoundMapper.class);
    private final QuantStrategyHedgeRoundService service = new QuantStrategyHedgeRoundService(mapper);

    @Test
    void locksAndValidatesUniqueRoundByExecutionIdentity() {
        var round = validRound();
        round.setLongIdempotencyKey("DHL-key");
        round.setLongClientOrderId("DHL-client");
        round.setShortIdempotencyKey("DHS-key");
        round.setShortClientOrderId("DHS-client");
        when(mapper.findByExecutionIdentityForUpdate(3L, "DHL-key")).thenReturn(java.util.List.of(round));

        assertSame(round, service.requireByExecutionIdentityForUpdate(
            3L, 1L, 2L, "BTCUSDT", "DHL-key", "DHL-client"));

        verify(mapper).findByExecutionIdentityForUpdate(3L, "DHL-key");
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void rejectsMissingDuplicateOrMismatchedExecutionIdentity() {
        when(mapper.findByExecutionIdentityForUpdate(3L, "missing")).thenReturn(java.util.List.of());
        assertThrows(IllegalStateException.class, () -> service.requireByExecutionIdentityForUpdate(
            3L, 1L, 2L, "BTCUSDT", "missing", "client"));

        var round = validRound();
        round.setLongIdempotencyKey("key");
        round.setLongClientOrderId("client");
        when(mapper.findByExecutionIdentityForUpdate(3L, "key")).thenReturn(java.util.List.of(round, round));
        assertThrows(IllegalStateException.class, () -> service.requireByExecutionIdentityForUpdate(
            3L, 1L, 2L, "BTCUSDT", "key", "client"));

        when(mapper.findByExecutionIdentityForUpdate(3L, "key")).thenReturn(java.util.List.of(round));
        assertThrows(IllegalStateException.class, () -> service.requireByExecutionIdentityForUpdate(
            3L, 1L, 99L, "BTCUSDT", "key", "client"));
    }

    @Test
    void findsActiveRoundByExactInstanceAndSymbolScope() {
        var expected = validRound();
        expected.setStatus("OPEN");
        when(mapper.findActiveByScope(2L, "BTCUSDT")).thenReturn(expected);

        assertSame(expected, service.findActiveByScope(2L, "BTCUSDT"));
        assertNull(service.findActiveByScope(null, "BTCUSDT"));
        assertNull(service.findActiveByScope(2L, " "));

        verify(mapper).findActiveByScope(2L, "BTCUSDT");
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void activeRoundScopeQueryUsesTheGeneratedUniqueScopeKey() throws Exception {
        var sql = MapperXmlTestSupport.statement("findActiveByScope");

        assertTrue(sql.contains("active_scope_key = CONCAT"));
        assertTrue(sql.contains("UPPER(#{symbol})"));
        assertTrue(sql.contains("LIMIT 1"));
    }

    @Test
    void findsOnlyUnfinishedRoundsForTheRequestedInstance() {
        var expected = java.util.List.of(validRound());
        when(mapper.findUnfinishedByInstance(2L)).thenReturn(expected);

        assertSame(expected, service.findUnfinishedByInstance(2L));
        assertTrue(service.findUnfinishedByInstance(null).isEmpty());

        verify(mapper).findUnfinishedByInstance(2L);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void discoversUnresolvedInstanceIdsFromPersistedRoundsAfterRuntimeRestart() {
        when(mapper.findUnresolvedInstanceIds()).thenReturn(java.util.Set.of(11L, 22L));

        assertEquals(java.util.Set.of(11L, 22L), service.findUnresolvedInstanceIds());

        verify(mapper).findUnresolvedInstanceIds();
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void detectsUnresolvedRoundsByStrategyIdWithoutInstanceLookup() {
        when(mapper.countUnresolvedByStrategy(20L)).thenReturn(1L);

        assertTrue(service.hasUnresolvedRoundsForStrategy(20L));
        assertFalse(service.hasUnresolvedRoundsForStrategy(null));

        verify(mapper).countUnresolvedByStrategy(20L);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void strategyLevelUnresolvedRoundQueryUsesOnlyNonterminalStatuses() throws Exception {
        var sql = MapperXmlTestSupport.statement("countUnresolvedByStrategy");

        assertTrue(sql.contains("WHERE strategy_id = #{strategyId}"));
        assertTrue(sql.contains("'SIGNAL_READY'"));
        assertTrue(sql.contains("'OPENING'"));
        assertTrue(sql.contains("'DEGRADED'"));
        assertTrue(sql.contains("'OPEN'"));
        assertTrue(sql.contains("'CLOSING'"));
        assertFalse(sql.contains("'CLOSED'"));
        assertFalse(sql.contains("'ABORTED'"));
    }

    @Test
    void unresolvedInstanceDiscoveryUsesOnlyNonterminalRoundStatuses() throws Exception {
        var sql = MapperXmlTestSupport.statement("findUnresolvedInstanceIds");

        assertTrue(sql.contains("SELECT DISTINCT instance_id"));
        assertTrue(sql.contains("instance_id IS NOT NULL"));
        assertTrue(sql.contains("'SIGNAL_READY'"));
        assertTrue(sql.contains("'OPENING'"));
        assertTrue(sql.contains("'DEGRADED'"));
        assertTrue(sql.contains("'OPEN'"));
        assertTrue(sql.contains("'CLOSING'"));
        assertFalse(sql.contains("'CLOSED'"));
        assertFalse(sql.contains("'ABORTED'"));
    }

    @Test
    void readsLatestRoundStateByExactIdWithoutTakingSettlementLock() {
        var expected = validRound();
        expected.setId(9L);
        when(mapper.selectById(9L)).thenReturn(expected);

        assertSame(expected, service.findById(9L));
        assertNull(service.findById(null));

        verify(mapper).selectById(9L);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void locksExactRoundForSettlementWithinCallerTransaction() {
        var expected = validRound();
        expected.setId(9L);
        when(mapper.findByIdForUpdate(9L)).thenReturn(expected);

        assertSame(expected, service.findByIdForUpdate(9L));
        assertNull(service.findByIdForUpdate(null));

        verify(mapper).findByIdForUpdate(9L);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void createInitializesRoundAndBothLegsWithoutInventingExecutionFacts() {
        var round = new QuantStrategyHedgeRound();
        round.setHedgeRoundKey("round-key");
        round.setStrategyId(1L);
        round.setInstanceId(2L);
        round.setCredentialId(3L);
        round.setSymbol("BTCUSDT");
        round.setEntryKlineOpenTime(java.time.LocalDateTime.of(2026, 12, 9, 8, 0));
        round.setEntryEquitySnapshot(new BigDecimal("10000"));

        when(mapper.insert(round)).thenReturn(1);
        assertSame(round, service.create(round));

        assertEquals("SIGNAL_READY", round.getStatus());
        assertEquals("NOT_STARTED", round.getLongLegStatus());
        assertEquals("NOT_STARTED", round.getShortLegStatus());
        assertEquals(0, round.getVersion());
        assertNotNull(round.getCreatedAt());
        assertEquals(round.getCreatedAt(), round.getUpdatedAt());
        verify(mapper).insert(round);
    }

    @Test
    void createRejectsIncompleteIdentityBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.create(new QuantStrategyHedgeRound()));
        verifyNoInteractions(mapper);
    }

    @Test
    void fullOpenCannotBeSetByGenericRoundTransition() {
        assertThrows(IllegalArgumentException.class,
            () -> service.transition(1L, "OPENING", "OPEN", 2));
        verifyNoInteractions(mapper);
    }

    @Test
    void uncertainOpeningRoundCannotBeAbortedByGenericTransition() {
        assertThrows(IllegalArgumentException.class,
            () -> service.transition(1L, "OPENING", "ABORTED", 2));
        assertThrows(IllegalArgumentException.class,
            () -> service.transition(1L, "DEGRADED", "ABORTED", 2));
        verifyNoInteractions(mapper);
    }

    @Test
    void abortsOnlyUnsentSignalReadyRoundWhenSignalExpires() {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(9L);
        round.setVersion(7);
        round.setStatus("SIGNAL_READY");
        round.setLongLegStatus("NOT_STARTED");
        round.setShortLegStatus("NOT_STARTED");
        when(mapper.findByIdForUpdate(9L)).thenReturn(round);
        when(mapper.abortSignalReady(eq(9L), eq(7), any())).thenReturn(1);

        assertTrue(service.abortSignalReady(9L));

        verify(mapper).abortSignalReady(eq(9L), eq(7), any());
    }

    @Test
    void refusesToAbortSignalReadyRoundWhenAnyLegMayHaveBeenDispatched() {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(9L);
        round.setVersion(7);
        round.setStatus("SIGNAL_READY");
        round.setLongLegStatus("NOT_STARTED");
        round.setShortLegStatus("DISPATCHING");
        when(mapper.findByIdForUpdate(9L)).thenReturn(round);

        assertFalse(service.abortSignalReady(9L));

        verify(mapper, never()).abortSignalReady(anyLong(), anyInt(), any());
    }

    @Test
    void abortSignalReadySqlRequiresBothLegsUnsentAndNoExchangeIdentity() throws IOException {
        var sql = MapperXmlTestSupport.statement("abortSignalReady");

        assertTrue(sql.contains("status='SIGNAL_READY'"));
        assertTrue(sql.contains("long_leg_status='NOT_STARTED' AND short_leg_status='NOT_STARTED'"));
        assertTrue(sql.contains("long_order_id IS NULL AND short_order_id IS NULL"));
        assertTrue(sql.contains("long_position_id IS NULL AND short_position_id IS NULL"));
    }

    @Test
    void abortsOnlyDegradedRoundWhenBothLegsAreDefinitelyFailedWithoutOrdersOrPositions() {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(9L);
        round.setVersion(7);
        round.setStatus("DEGRADED");
        round.setLongLegStatus("FAILED");
        round.setShortLegStatus("FAILED");
        when(mapper.findByIdForUpdate(9L)).thenReturn(round);
        when(mapper.abortFailedOpening(eq(9L), eq(7), any())).thenReturn(1);

        assertTrue(service.abortFailedOpening(9L));

        verify(mapper).abortFailedOpening(eq(9L), eq(7), any());
    }

    @Test
    void refusesToAbortWhenAnyLegMayStillHaveAnExchangeOrderOrPosition() {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(9L);
        round.setVersion(7);
        round.setStatus("DEGRADED");
        round.setLongLegStatus("FAILED");
        round.setShortLegStatus("UNKNOWN");
        round.setShortOrderId(88L);
        when(mapper.findByIdForUpdate(9L)).thenReturn(round);

        assertFalse(service.abortFailedOpening(9L));

        verify(mapper, never()).abortFailedOpening(anyLong(), anyInt(), any());
    }

    @Test
    void beginOpeningDispatchAtomicallyPreparesBothLegsUsingExpectedVersion() {
        when(mapper.beginOpeningDispatch(eq(9L), eq(4), any())).thenReturn(1);

        assertDoesNotThrow(() -> service.beginOpeningDispatch(9L, 4));

        verify(mapper).beginOpeningDispatch(eq(9L), eq(4), any());
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void beginOpeningDispatchRejectsInvalidIdentityBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.beginOpeningDispatch(null, 1));
        assertThrows(IllegalArgumentException.class, () -> service.beginOpeningDispatch(9L, null));
        assertThrows(IllegalArgumentException.class, () -> service.beginOpeningDispatch(9L, -1));
        verifyNoInteractions(mapper);
    }

    @Test
    void beginOpeningDispatchUsesOneCasAndRequiresDistinctCompleteLegIdentities() throws Exception {
        var sql = MapperXmlTestSupport.statement("beginOpeningDispatch");

        assertTrue(sql.contains("status = 'OPENING'"));
        assertTrue(sql.contains("long_leg_status = 'DISPATCHING'"));
        assertTrue(sql.contains("short_leg_status = 'DISPATCHING'"));
        assertTrue(sql.contains("version = version + 1"));
        assertTrue(sql.contains("status = 'SIGNAL_READY'"));
        assertTrue(sql.contains("long_leg_status = 'NOT_STARTED'"));
        assertTrue(sql.contains("short_leg_status = 'NOT_STARTED'"));
        assertTrue(sql.contains("long_idempotency_key <> short_idempotency_key"));
        assertTrue(sql.contains("long_client_order_id <> short_client_order_id"));
        assertTrue(sql.contains("long_order_id IS NULL AND short_order_id IS NULL"));
        assertTrue(sql.contains("long_position_id IS NULL AND short_position_id IS NULL"));
    }

    @Test
    void statusTransitionUsesExpectedStateAndVersion() {
        when(mapper.transitionStatus(eq(1L), eq("SIGNAL_READY"), eq("OPENING"), eq(4), any()))
            .thenReturn(1);
        assertDoesNotThrow(() -> service.transition(1L, "SIGNAL_READY", "OPENING", 4));
        verify(mapper).transitionStatus(eq(1L), eq("SIGNAL_READY"), eq("OPENING"), eq(4), any());
    }

    @Test
    void degradedRoundCanBecomeOpenOnlyThroughVersionedProtectionConfirmationTransition() {
        when(mapper.transitionStatus(eq(1L), eq("DEGRADED"), eq("OPEN"), eq(4), any())).thenReturn(1);

        assertDoesNotThrow(() -> service.transition(1L, "DEGRADED", "OPEN", 4));

        verify(mapper).transitionStatus(eq(1L), eq("DEGRADED"), eq("OPEN"), eq(4), any());
    }

    @Test
    void rejectedConcurrentTransitionFailsClosed() {
        when(mapper.transitionStatus(eq(1L), eq("OPENING"), eq("DEGRADED"), eq(4), any()))
            .thenReturn(0);
        assertThrows(QuantStrategyHedgeRoundService.RoundConflictException.class,
            () -> service.transition(1L, "OPENING", "DEGRADED", 4));
    }

    @Test
    void attachesExchangeOrderToExactLongOrShortLegUsingLatestLockedVersion() {
        var round = validRound();
        round.setId(9L);
        round.setVersion(7);
        round.setLongIdempotencyKey("DHL-key");
        round.setLongClientOrderId("DHL-client");
        round.setLongLegStatus("DISPATCHING");
        when(mapper.findByIdForUpdate(9L)).thenReturn(round);
        when(mapper.attachLongExecutionOrder(eq(9L), eq(101L), eq("DHL-key"), eq("DHL-client"), eq(7), any()))
            .thenReturn(1);

        service.attachExecutionOrder(9L, "LONG", 101L, "DHL-key", "DHL-client");

        verify(mapper).findByIdForUpdate(9L);
        verify(mapper).attachLongExecutionOrder(eq(9L), eq(101L), eq("DHL-key"), eq("DHL-client"), eq(7), any());
        verify(mapper, never()).attachShortExecutionOrder(anyLong(), anyLong(), anyString(), anyString(), anyInt(), any());

        reset(mapper);
        round.setVersion(8);
        round.setShortIdempotencyKey("DHS-key");
        round.setShortClientOrderId("DHS-client");
        round.setShortLegStatus("ACCEPTED");
        when(mapper.findByIdForUpdate(9L)).thenReturn(round);
        when(mapper.attachShortExecutionOrder(eq(9L), eq(102L), eq("DHS-key"), eq("DHS-client"), eq(8), any()))
            .thenReturn(1);

        service.attachExecutionOrder(9L, "SHORT", 102L, "DHS-key", "DHS-client");

        verify(mapper).findByIdForUpdate(9L);
        verify(mapper).attachShortExecutionOrder(eq(9L), eq(102L), eq("DHS-key"), eq("DHS-client"), eq(8), any());
        verify(mapper, never()).attachLongExecutionOrder(anyLong(), anyLong(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void invalidOrMismatchedOrderIdentityAndConcurrentAssociationFailClosed() {
        assertThrows(IllegalArgumentException.class,
            () -> service.attachExecutionOrder(9L, "BOTH", 101L, "key", "client"));
        assertThrows(IllegalArgumentException.class,
            () -> service.attachExecutionOrder(9L, "LONG", 0L, "key", "client"));
        verifyNoInteractions(mapper);

        var round = validRound();
        round.setId(9L);
        round.setVersion(4);
        round.setLongIdempotencyKey("other-key");
        round.setLongClientOrderId("other-client");
        round.setLongLegStatus("DISPATCHING");
        when(mapper.findByIdForUpdate(9L)).thenReturn(round);
        assertThrows(QuantStrategyHedgeRoundService.RoundConflictException.class,
            () -> service.attachExecutionOrder(9L, "LONG", 101L, "key", "client"));
        verify(mapper, never()).attachLongExecutionOrder(anyLong(), anyLong(), anyString(), anyString(), anyInt(), any());

        round.setLongIdempotencyKey("key");
        round.setLongClientOrderId("client");
        round.setLongLegStatus(null);
        assertThrows(QuantStrategyHedgeRoundService.RoundConflictException.class,
            () -> service.attachExecutionOrder(9L, "LONG", 101L, "key", "client"));
        verify(mapper, never()).attachLongExecutionOrder(anyLong(), anyLong(), anyString(), anyString(), anyInt(), any());

        round.setLongLegStatus("DISPATCHING");
        when(mapper.attachLongExecutionOrder(eq(9L), eq(101L), eq("key"), eq("client"), eq(4), any()))
            .thenReturn(0);
        assertThrows(QuantStrategyHedgeRoundService.RoundConflictException.class,
            () -> service.attachExecutionOrder(9L, "LONG", 101L, "key", "client"));
    }

    @Test
    void legStatusUpdateIsScopedToExplicitLegAndVersion() {
        when(mapper.updateLongLegStatus(eq(1L), eq("OPEN"), eq(5), any())).thenReturn(1);
        service.updateLegStatus(1L, "LONG", "OPEN", 5);
        verify(mapper).updateLongLegStatus(eq(1L), eq("OPEN"), eq(5), any());
        verify(mapper, never()).updateShortLegStatus(anyLong(), anyString(), anyInt(), any());
    }

    @Test
    void invalidLegAndUnknownStatusesAreRejectedBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.updateLegStatus(1L, "BOTH", "OPEN", 1));
        assertThrows(IllegalArgumentException.class, () -> service.updateLegStatus(1L, "LONG", "RETRY", 1));
        assertThrows(IllegalArgumentException.class, () -> service.updateLegStatus(1L, "LONG", "CLOSED", 1));
        verifyNoInteractions(mapper);
    }
    @Test
    void mapperEnforcesMonotonicLegTransitionsAndKeepsDegradedRoundsDegraded() throws Exception {
        var longSql = MapperXmlTestSupport.statement("updateLongLegStatus");
        var shortSql = MapperXmlTestSupport.statement("updateShortLegStatus");

        assertTrue(longSql.contains("long_leg_status = 'NOT_STARTED'"));
        assertTrue(longSql.contains("long_leg_status = 'DISPATCHING'"));
        assertTrue(longSql.contains("long_leg_status = 'ACCEPTED'"));
        assertTrue(longSql.contains("long_leg_status = 'PARTIALLY_FILLED'"));
        assertFalse(longSql.contains("long_leg_status = 'UNKNOWN'"));
        assertTrue(longSql.contains("WHEN status = 'DEGRADED'"));
        assertTrue(longSql.contains("WHEN #{legStatus} = 'OPEN' AND short_leg_status = 'OPEN' THEN 'DEGRADED'"));
        assertTrue(shortSql.contains("short_leg_status = 'NOT_STARTED'"));
        assertTrue(shortSql.contains("short_leg_status = 'DISPATCHING'"));
        assertTrue(shortSql.contains("short_leg_status = 'ACCEPTED'"));
        assertTrue(shortSql.contains("short_leg_status = 'PARTIALLY_FILLED'"));
        assertFalse(shortSql.contains("short_leg_status = 'UNKNOWN'"));
        assertTrue(shortSql.contains("WHEN status = 'DEGRADED'"));
        assertTrue(shortSql.contains("WHEN #{legStatus} = 'OPEN' AND long_leg_status = 'OPEN' THEN 'DEGRADED'"));
    }
    @Test
    void recoveredUnknownLegsRemainDegradedUntilBothHardStopsAreConfirmed() throws Exception {
        var recoverLongSql = MapperXmlTestSupport.statement("recoverLongLegOpen");
        var recoverShortSql = MapperXmlTestSupport.statement("recoverShortLegOpen");

        assertTrue(recoverLongSql.contains("ELSE 'DEGRADED' END"));
        assertFalse(recoverLongSql.contains("THEN 'OPEN'"));
        assertTrue(recoverShortSql.contains("ELSE 'DEGRADED' END"));
        assertFalse(recoverShortSql.contains("THEN 'OPEN'"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"CLOSED", "ABORTED", "SIGNAL_READY"})
    void alreadyRecordedKlineDoesNotAttemptAnInsert(String phase) {
        var previous = validRound();
        previous.setId(99L);
        previous.setStatus(phase);
        when(mapper.selectByHedgeRoundKey("round-key")).thenReturn(previous);

        var replay = assertThrows(QuantStrategyHedgeRoundService.ExistingSignalException.class,
            () -> service.createNewSignal(validRound()));

        assertEquals(99L, replay.getRoundId());
        assertEquals(phase, replay.getStatus());
        verify(mapper, never()).insert(any(QuantStrategyHedgeRound.class));
        verify(mapper, never()).selectByHedgeRoundKeyForUpdate(anyString());
    }

    @Test
    void concurrentWinnerDoesNotReturnAsANewSignal() {
        var requested = validRound();
        var existing = validRound();
        existing.setId(99L);
        existing.setStatus("SIGNAL_READY");
        when(mapper.selectByHedgeRoundKeyForUpdate("round-key")).thenReturn(existing);
        doThrow(new DuplicateKeyException("concurrent insert")).when(mapper).insert(requested);

        var replay = assertThrows(QuantStrategyHedgeRoundService.ExistingSignalException.class,
            () -> service.createNewSignal(requested));

        assertEquals(99L, replay.getRoundId());
        verify(mapper).selectByHedgeRoundKey("round-key");
        verify(mapper).selectByHedgeRoundKeyForUpdate("round-key");
    }

    @Test
    void duplicateRoundKeyWithIdenticalRequestReturnsExistingRound() {
        var requested = validRound();
        var existing = validRound();
        existing.setId(99L);
        existing.setStatus("OPENING");
        existing.setLongLegStatus("DISPATCHING");
        existing.setVersion(1);

        doThrow(new DuplicateKeyException("duplicate" )).when(mapper).insert(requested);
        when(mapper.selectByHedgeRoundKeyForUpdate("round-key")).thenReturn(existing);

        assertSame(existing, service.create(requested));
        verify(mapper).selectByHedgeRoundKey("round-key");
        verify(mapper).selectByHedgeRoundKeyForUpdate("round-key");
    }

    @Test
    void duplicateRoundKeyWithChangedSignalSnapshotReturnsStoredRoundWithoutMutation() {
        var requested = validRound();
        requested.setEntryEquitySnapshot(new BigDecimal("12000"));
        requested.setReferencePrice(new BigDecimal("110"));
        requested.setSignalEventTime(java.time.LocalDateTime.of(2026, 12, 9, 8, 5));
        requested.setStrategyParamsSnapshot("new-signal-snapshot");
        var existing = validRound();
        existing.setId(99L);
        existing.setStatus("OPENING");
        existing.setLongLegStatus("DISPATCHING");
        existing.setVersion(1);
        existing.setEntryEquitySnapshot(new BigDecimal("9000"));
        existing.setReferencePrice(new BigDecimal("100"));
        existing.setSignalEventTime(java.time.LocalDateTime.of(2026, 12, 9, 8, 1));
        existing.setStrategyParamsSnapshot("stored-signal-snapshot");

        doThrow(new DuplicateKeyException("duplicate" )).when(mapper).insert(requested);
        when(mapper.selectByHedgeRoundKeyForUpdate("round-key")).thenReturn(existing);

        assertSame(existing, service.create(requested));
        assertEquals("OPENING", existing.getStatus());
        assertEquals("DISPATCHING", existing.getLongLegStatus());
        assertEquals(new BigDecimal("9000"), existing.getEntryEquitySnapshot());
        assertEquals(new BigDecimal("100"), existing.getReferencePrice());
        assertEquals(java.time.LocalDateTime.of(2026, 12, 9, 8, 1), existing.getSignalEventTime());
        assertEquals("stored-signal-snapshot", existing.getStrategyParamsSnapshot());
    }

    @Test
    void duplicateRoundKeyWithDifferentStableIdentityFailsClosed() {
        var requested = validRound();
        var existing = validRound();
        existing.setStrategyId(88L);

        doThrow(new DuplicateKeyException("duplicate" )).when(mapper).insert(requested);
        when(mapper.selectByHedgeRoundKeyForUpdate("round-key")).thenReturn(existing);

        assertThrows(QuantStrategyHedgeRoundService.RoundCreationConflictException.class,
            () -> service.create(requested));
    }

    @Test
    void activeScopeConflictWithoutMatchingRoundKeyIsClassifiedAsExistingRound() {
        var requested = validRound();
        var active = validRound();
        active.setId(99L);
        active.setHedgeRoundKey("existing-round");
        active.setStatus("OPEN");
        doThrow(new DuplicateKeyException("duplicate")).when(mapper).insert(requested);
        when(mapper.selectByHedgeRoundKey("round-key")).thenReturn(null);
        when(mapper.findActiveByScopeForUpdate(2L, "BTCUSDT")).thenReturn(active);

        var exception = assertThrows(QuantStrategyHedgeRoundService.ActiveRoundExistsException.class,
            () -> service.create(requested));

        assertEquals(99L, exception.getRoundId());
        assertEquals("OPEN", exception.getStatus());
        verify(mapper).findActiveByScopeForUpdate(2L, "BTCUSDT");
    }

    @Test
    void unrelatedDuplicateConstraintWithoutActiveRoundStillFailsClosed() {
        var requested = validRound();
        doThrow(new DuplicateKeyException("duplicate")).when(mapper).insert(requested);
        when(mapper.selectByHedgeRoundKey("round-key")).thenReturn(null);
        when(mapper.findActiveByScope(2L, "BTCUSDT")).thenReturn(null);

        assertThrows(QuantStrategyHedgeRoundService.RoundCreationConflictException.class,
            () -> service.create(requested));
    }

    @Test
    void degradedRoundCanCloseRemainingOpenLegAndSingleLegSettlementStaysDegraded() throws Exception {
        var beginLongSql = MapperXmlTestSupport.statement("beginLongLegClose");
        var beginShortSql = MapperXmlTestSupport.statement("beginShortLegClose");
        var settleLongSql = MapperXmlTestSupport.statement("settleLongLegClose");
        var settleShortSql = MapperXmlTestSupport.statement("settleShortLegClose");

        assertTrue(beginLongSql.contains("status IN ('OPEN', 'CLOSING', 'DEGRADED')"));
        assertTrue(beginShortSql.contains("status IN ('OPEN', 'CLOSING', 'DEGRADED')"));
        assertTrue(settleLongSql.contains("WHEN #{legStatus} = 'CLOSED' AND short_leg_status = 'CLOSED' THEN 'CLOSED'"));
        assertTrue(settleLongSql.contains("WHEN short_leg_status = 'CLOSING' THEN 'CLOSING'"));
        assertTrue(settleLongSql.contains("ELSE 'DEGRADED'"));
        assertTrue(settleLongSql.contains("WHEN #{legStatus} = 'OPEN' AND short_leg_status = 'OPEN' THEN 'OPEN'"));
        assertTrue(settleShortSql.contains("WHEN #{legStatus} = 'CLOSED' AND long_leg_status = 'CLOSED' THEN 'CLOSED'"));
        assertTrue(settleShortSql.contains("WHEN long_leg_status = 'CLOSING' THEN 'CLOSING'"));
        assertTrue(settleShortSql.contains("ELSE 'DEGRADED'"));
        assertTrue(settleShortSql.contains("WHEN #{legStatus} = 'OPEN' AND long_leg_status = 'OPEN' THEN 'OPEN'"));
    }

    @Test
    void protectionTriggeredLegSettlementPreservesRemainingSiblingStateAndUsesExactPositionIdentity() throws IOException {
        var sql = MapperXmlTestSupport.statement("reconcileProtectionTriggeredLeg");
        assertTrue(sql.contains("long_position_id = #{positionId}"));
        assertTrue(sql.contains("short_position_id = #{positionId}"));
        assertTrue(sql.contains("status IN ('OPENING', 'OPEN', 'DEGRADED', 'CLOSING')"));
        assertTrue(sql.contains("version = version + 1"));

        when(mapper.reconcileProtectionTriggeredLeg(eq(9L), eq("LONG"), eq(77L), eq("CLOSED"), eq(4), any()))
            .thenReturn(1);
        assertDoesNotThrow(() -> service.reconcileProtectionTriggeredLeg(9L, "LONG", 77L, "CLOSED", 4));
        verify(mapper).reconcileProtectionTriggeredLeg(eq(9L), eq("LONG"), eq(77L), eq("CLOSED"), eq(4), any());

        assertThrows(IllegalArgumentException.class,
            () -> service.reconcileProtectionTriggeredLeg(9L, "LONG", 77L, "UNKNOWN", 4));
    }

    @Test
    void flatSnapshotLegReconciliationRequiresExactOrderCycleAndVersion() throws IOException {
        var sql = MapperXmlTestSupport.statement("reconcileFlatPositionLeg");
        assertTrue(sql.contains("long_idempotency_key = #{idempotencyKey}"));
        assertTrue(sql.contains("short_idempotency_key = #{idempotencyKey}"));
        assertTrue(sql.contains("long_client_order_id = #{clientOrderId}"));
        assertTrue(sql.contains("short_client_order_id = #{clientOrderId}"));
        assertTrue(sql.contains("long_order_id = #{orderId}"));
        assertTrue(sql.contains("short_order_id = #{orderId}"));
        assertTrue(sql.contains("version = #{expectedVersion}"));

        when(mapper.reconcileFlatPositionLeg(eq(9L), eq("LONG"), eq(77L), eq(101L),
            eq("long-key"), eq("long-client"), eq(4), any())).thenReturn(1);
        assertDoesNotThrow(() -> service.reconcileFlatPositionLeg(
            9L, "LONG", 77L, 101L, "long-key", "long-client", 4));
        verify(mapper).reconcileFlatPositionLeg(eq(9L), eq("LONG"), eq(77L), eq(101L),
            eq("long-key"), eq("long-client"), eq(4), any());
        assertThrows(IllegalArgumentException.class, () -> service.reconcileFlatPositionLeg(
            9L, "BOTH", 77L, 101L, "long-key", "long-client", 4));
    }

    @Test
    void settlesLongCloseToOpenAndUsesExpectedVersionAndPositionIdentity() {
        when(mapper.settleLongLegClose(eq(9L), eq(77L), eq("OPEN"), eq(4), any())).thenReturn(1);
        assertDoesNotThrow(() -> service.settleLegClose(9L, "LONG", 77L, "OPEN", 4));
        verify(mapper).settleLongLegClose(eq(9L), eq(77L), eq("OPEN"), eq(4), any());
        verify(mapper, never()).settleShortLegClose(anyLong(), anyLong(), anyString(), anyInt(), any());
    }

    @Test
    void settlesShortCloseToClosedAndRejectsInvalidTransitionArguments() {
        when(mapper.settleShortLegClose(eq(9L), eq(78L), eq("CLOSED"), eq(5), any())).thenReturn(1);
        assertDoesNotThrow(() -> service.settleLegClose(9L, "SHORT", 78L, "CLOSED", 5));
        assertThrows(IllegalArgumentException.class,
            () -> service.settleLegClose(9L, "SHORT", 78L, "UNKNOWN", 5));
        verify(mapper).settleShortLegClose(eq(9L), eq(78L), eq("CLOSED"), eq(5), any());
    }

    @Test
    void concurrentCloseSettlementFailsClosed() {
        when(mapper.settleLongLegClose(eq(9L), eq(77L), eq("CLOSED"), eq(4), any())).thenReturn(0);
        assertThrows(QuantStrategyHedgeRoundService.RoundConflictException.class,
            () -> service.settleLegClose(9L, "LONG", 77L, "CLOSED", 4));
    }

    private QuantStrategyHedgeRound aborted() {
        var r=validRound(); r.setId(201L); r.setSignalAttempt(0); r.setStatus("ABORTED");
        r.setSignalEventTime(r.getEntryKlineOpenTime().plusSeconds(1));
        r.setExpiryRecheckAfterUtc(r.getEntryKlineOpenTime().plusSeconds(6)); return r;
    }

    private java.time.Instant newReceipt() {
        return fresh().getSignalEventTime().toInstant(java.time.ZoneOffset.UTC);
    }
    private QuantStrategyHedgeRound fresh() {
        var r=validRound(); r.setSignalEventTime(r.getEntryKlineOpenTime().plusSeconds(8));
        r.setReferencePrice(new BigDecimal("64")); r.setStrategyParamsSnapshot("fresh-snapshot"); return r;
    }

    @Test void onlyNewSnapshotCreatesADistinctImmutableUnsentExpiryAttempt() {
        var old=aborted(); when(mapper.findByIdForUpdate(201L)).thenReturn(old);
        when(mapper.verifiesUnsentExpiry(eq(old), anyString())).thenReturn(true);
        var next=service.createAfterUnsentExpiry(201L,fresh(),newReceipt(),()->true);
        assertEquals(1,next.getSignalAttempt()); assertEquals("SIGNAL_READY",next.getStatus());
        assertEquals(new BigDecimal("64"),next.getReferencePrice()); assertEquals("fresh-snapshot",next.getStrategyParamsSnapshot());
        assertEquals(old.getEntryKlineOpenTime(),next.getEntryKlineOpenTime());
        assertNotEquals(old.getHedgeRoundKey(),next.getHedgeRoundKey()); assertNotEquals(old.getLongClientOrderId(),next.getLongClientOrderId());
        assertNotEquals(next.getLongClientOrderId(),next.getShortClientOrderId());
        assertEquals("ABORTED",old.getStatus()); assertEquals(0,old.getSignalAttempt()); assertEquals("round-key",old.getHedgeRoundKey());
        verify(mapper).insert(next);
        when(mapper.selectByHedgeRoundKeyForUpdate(next.getHedgeRoundKey())).thenReturn(next);
        assertThrows(QuantStrategyHedgeRoundService.ExistingSignalException.class,()->new QuantStrategyHedgeRoundService(mapper)
            .createAfterUnsentExpiry(201L,fresh(),newReceipt(),()->true));
        verify(mapper,times(1)).insert(any(QuantStrategyHedgeRound.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"DEGRADED","OPENING","CLOSED","OPEN","CLOSING","SIGNAL_READY","NO_MARK","SECOND","OLD_ORDER","OLD_POSITION","WRONG_SCOPE","NO_PROOF","PRE_RECEIPT","SAME_EVENT","PRE_TERMINAL","NEXT_CANDLE","STALE_LOCK"})
    void refusesIncompleteUnsentProofAndReplays(String variant) {
        var old=aborted(); var next=fresh(); boolean current=true;
        switch(variant) {
          case "NO_MARK" -> old.setExpiryRecheckAfterUtc(null); case "SECOND" -> old.setSignalAttempt(1);
          case "OLD_ORDER" -> old.setShortOrderId(123L); case "OLD_POSITION" -> old.setLongPositionId(44L);
          case "WRONG_SCOPE" -> next.setCredentialId(44L); case "SAME_EVENT" -> next.setSignalEventTime(old.getSignalEventTime());
          case "PRE_TERMINAL" -> next.setSignalEventTime(old.getExpiryRecheckAfterUtc()); case "NEXT_CANDLE" -> next.setSignalEventTime(old.getEntryKlineOpenTime().plusMinutes(15));
          case "STALE_LOCK" -> current=false; case "NO_PROOF","PRE_RECEIPT" -> {} default ->old.setStatus(variant);
        }
        when(mapper.findByIdForUpdate(201L)).thenReturn(old); when(mapper.verifiesUnsentExpiry(eq(old),anyString())).thenReturn(!"NO_PROOF".equals(variant));
        boolean freshNow=current; assertThrows(IllegalStateException.class,()->service.createAfterUnsentExpiry(201L,next, "PRE_RECEIPT".equals(variant) ? old.getExpiryRecheckAfterUtc().toInstant(java.time.ZoneOffset.UTC) : newReceipt(),()->freshNow));
        verify(mapper,never()).insert(any(QuantStrategyHedgeRound.class));
    }

    @Test void snapshotAgingDuringReceiptVerificationNeverInserts() {
        var old=aborted();when(mapper.findByIdForUpdate(201L)).thenReturn(old);
        when(mapper.verifiesUnsentExpiry(eq(old),anyString())).thenReturn(true);
        var checks=new java.util.concurrent.atomic.AtomicInteger();
        assertThrows(QuantStrategyHedgeRoundService.RecheckExpired.class,()->service.createAfterUnsentExpiry(201L,fresh(),newReceipt(),()->checks.incrementAndGet()==1));
        verify(mapper,never()).insert(any(QuantStrategyHedgeRound.class));
    }

    @Test void legacyPersistCannotMintAnUnverifiedRetry() {
        var next=fresh();next.setSignalAttempt(1);
        assertThrows(IllegalArgumentException.class,()->service.createNewSignal(next));
        assertThrows(IllegalArgumentException.class,()->service.create(next));
        verifyNoInteractions(mapper);
    }

    private QuantStrategyHedgeRound validRound() {
        var round = new QuantStrategyHedgeRound();
        round.setHedgeRoundKey("round-key");
        round.setStrategyId(1L);
        round.setInstanceId(2L);
        round.setCredentialId(3L);
        round.setSymbol("BTCUSDT");
        round.setEntryKlineOpenTime(java.time.LocalDateTime.of(2026, 12, 9, 8, 0));
        round.setEntryEquitySnapshot(new BigDecimal("10000"));
        round.setLongIdempotencyKey("DHL-round-key");
        round.setShortIdempotencyKey("DHS-round-key");
        round.setLongClientOrderId("DHL-round-client");
        round.setShortClientOrderId("DHS-round-client");
        return round;
    }
}
