package org.dromara.quant.runtime.service;

import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("dev")
class StrategyPositionStateServiceTest {
    private final QuantStrategyPositionStateMapper mapper = mock(QuantStrategyPositionStateMapper.class);
    private final StrategyPositionStateService service = new StrategyPositionStateService(mapper);

    @Test
    void clearsCommonPendingOrderFactsWithoutChangingStrategySpecificTargetQuantity() {
        var state = state("EXIT_PENDING", "CLOSE", false, false);
        state.setPendingClientOrderId("client-1");
        state.setPendingOrderId(9L);
        state.setPendingOrderTime(123L);
        state.setPendingIdempotencyKey("idem-1");
        state.setPendingNotFoundConfirmations(3);
        state.setPendingTargetQuantity(new BigDecimal("0.5"));

        service.clearPendingOrderFacts(state);

        assertEquals(null, state.getPendingAction());
        assertEquals(null, state.getPendingClientOrderId());
        assertEquals(null, state.getPendingOrderId());
        assertEquals(null, state.getPendingOrderTime());
        assertEquals(null, state.getPendingIdempotencyKey());
        assertEquals(0, state.getPendingNotFoundConfirmations());
        assertEquals(new BigDecimal("0.5"), state.getPendingTargetQuantity());
    }

    @Test
    void markClosedResetsPendingNotFoundCounterAndClearsStrategyTarget() {
        var state = state("OPEN_PENDING", "OPEN", true, true);
        state.setPositionQty(BigDecimal.ONE);
        state.setPendingClientOrderId("client-1");
        state.setPendingOrderId(9L);
        state.setPendingOrderTime(123L);
        state.setPendingIdempotencyKey("idem-1");
        state.setPendingNotFoundConfirmations(4);
        state.setPendingTargetQuantity(new BigDecimal("0.5"));
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);

        service.markClosed(state);

        assertEquals("CLOSED", state.getStatus());
        assertEquals(BigDecimal.ZERO, state.getPositionQty());
        assertEquals(null, state.getPendingAction());
        assertEquals(null, state.getPendingClientOrderId());
        assertEquals(null, state.getPendingOrderId());
        assertEquals(null, state.getPendingOrderTime());
        assertEquals(null, state.getPendingIdempotencyKey());
        assertEquals(0, state.getPendingNotFoundConfirmations());
        assertEquals(null, state.getPendingTargetQuantity());
        assertEquals(false, state.getRecoveryRequired());
        assertEquals(false, state.getUnsafeRecovery());
    }

    @Test
    void closedAwaitingCandleFenceClearsCommonPendingFactsButLeavesStrategyTargetForCaller() {
        var state = state("EXIT_PENDING", "CLOSE", false, false);
        state.setPendingClientOrderId("client-1");
        state.setPendingOrderId(9L);
        state.setPendingOrderTime(123L);
        state.setPendingIdempotencyKey("idem-1");
        state.setPendingNotFoundConfirmations(2);
        state.setPendingTargetQuantity(new BigDecimal("0.5"));
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);

        service.markClosedAwaitingCandleFence(state);

        assertEquals("CLOSED", state.getStatus());
        assertEquals(BigDecimal.ZERO, state.getPositionQty());
        assertEquals(null, state.getPendingAction());
        assertEquals(null, state.getPendingClientOrderId());
        assertEquals(null, state.getPendingOrderId());
        assertEquals(null, state.getPendingOrderTime());
        assertEquals(null, state.getPendingIdempotencyKey());
        assertEquals(0, state.getPendingNotFoundConfirmations());
        assertEquals(new BigDecimal("0.5"), state.getPendingTargetQuantity());
        assertEquals(true, state.getRecoveryRequired());
        assertEquals(true, state.getUnsafeRecovery());
    }

    @Test
    void closedProtectionCleanupKeepsRecoveryBlockedWhenCancellationIsUnconfirmed() {
        var state = state("CLOSED", "CLOSE", true, true);
        state.setPositionQty(BigDecimal.ZERO);
        state.setPendingClientOrderId("client-1");
        state.setPendingOrderId(9L);
        state.setPendingOrderTime(123L);
        state.setPendingIdempotencyKey("idem-1");
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);

        service.updateClosedProtectionCleanup(state, false);

        assertEquals(null, state.getPendingAction());
        assertEquals(null, state.getPendingClientOrderId());
        assertEquals(null, state.getPendingOrderId());
        assertEquals(null, state.getPendingOrderTime());
        assertEquals(null, state.getPendingIdempotencyKey());
        assertEquals(true, state.getRecoveryRequired());
        assertEquals(true, state.getUnsafeRecovery());
    }

    @Test
    void closedProtectionCleanupReleasesRecoveryBlockOnlyAfterConfirmedCancellation() {
        var state = state("CLOSED", null, true, true);
        state.setPositionQty(BigDecimal.ZERO);
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);

        service.updateClosedProtectionCleanup(state, true);

        assertEquals(false, state.getRecoveryRequired());
        assertEquals(false, state.getUnsafeRecovery());
    }

    @Test
    void closedProtectionCleanupRejectsNonClosedOrNonZeroPosition() {
        var state = state("OPEN", null, true, true);
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.updateClosedProtectionCleanup(state, true));

        verify(mapper, never()).updateById(any(QuantStrategyPositionState.class));
    }

    @Test
    void rejectedUpdateRestoresVersionMutatedByOptimisticLockInterceptor() {
        var state = state("OPEN", null, false, false);
        state.setVersion(7);
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenAnswer(call -> {
            state.setVersion(8);
            return 0;
        });
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> service.save(state));
        assertEquals(7, state.getVersion(), "failed SQL must not leave an uncommitted version on the runtime object");
    }

    @Test
    void saveDoesNotAdoptLatestVersionForStateWithoutPersistentIdentity() {
        var state = state("OPEN", null, false, false);
        state.setId(null);
        state.setVersion(null);
        var existing = state("OPEN", null, false, false);
        existing.setVersion(9);
        when(mapper.selectOne(any())).thenReturn(existing);

        org.junit.jupiter.api.Assertions.assertThrows(StrategyPositionStateService.StateConflictException.class,
            () -> service.save(state));

        assertEquals(null, state.getId());
        assertEquals(null, state.getVersion());
        verify(mapper).selectOne(any());
        verify(mapper, never()).updateById(any(QuantStrategyPositionState.class));
        verify(mapper, never()).insert(any(QuantStrategyPositionState.class));
    }

    @Test
    void insertNewNeverFallsBackToUpdatingAConcurrentExistingState() {
        var state = state("OPEN", null, true, true);
        state.setId(null);
        state.setLegKey("LONG");
        when(mapper.insert(state)).thenThrow(new org.springframework.dao.DuplicateKeyException("duplicate"));

        org.junit.jupiter.api.Assertions.assertThrows(StrategyPositionStateService.StateConflictException.class,
            () -> service.insertNew(state));

        verify(mapper).insert(state);
        verify(mapper, never()).selectOne(any());
        verify(mapper, never()).updateById(any(QuantStrategyPositionState.class));
    }

    @Test
    void closedProtectionCleanupQueryReturnsMapperResults() {
        var pending = state("CLOSED", null, true, true);
        pending.setPositionQty(BigDecimal.ZERO);
        pending.setPositionId(7L);
        pending.setPositionCycleKey("cycle");
        when(mapper.selectList(any())).thenReturn(List.of(pending));

        assertEquals(List.of(pending), service.findClosedProtectionCleanupPending());
        ArgumentCaptor<Wrapper<QuantStrategyPositionState>> query = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectList(query.capture());
        @SuppressWarnings("unchecked")
        LambdaQueryWrapper<QuantStrategyPositionState> lambdaQuery =
            (LambdaQueryWrapper<QuantStrategyPositionState>) query.getValue();
        assertTrue(queryContainsValue(lambdaQuery, "SINGLE"));
    }

    @Test
    void replacesOnlyClosedAndFullyCleanedLegStateForNextCycle() {
        var previous = state("CLOSED", null, false, false);
        previous.setVersion(3);
        previous.setPositionQty(BigDecimal.ZERO);
        previous.setLegKey("LONG");
        var replacement = state("OPEN", null, false, false);
        replacement.setId(null);
        replacement.setVersion(null);
        replacement.setLegKey("LONG");
        when(mapper.deleteClosedForNewCycle(1L, 3)).thenReturn(1);
        when(mapper.selectOne(any())).thenReturn(null);
        when(mapper.insert(any(QuantStrategyPositionState.class))).thenReturn(1);

        service.replaceClosedForNewCycle(previous, replacement);

        verify(mapper).deleteClosedForNewCycle(1L, 3);
        verify(mapper).insert(replacement);
        assertEquals("LONG", replacement.getLegKey());
        assertEquals(0, replacement.getVersion());
    }

    @Test
    void doesNotReplaceClosedStateWhenCleanupOrConcurrentUpdateIsPending() {
        var previous = state("CLOSED", null, true, false);
        previous.setVersion(3);
        previous.setPositionQty(BigDecimal.ZERO);
        previous.setLegKey("LONG");
        var replacement = state("OPEN", null, false, false);
        replacement.setId(null);
        replacement.setVersion(null);
        replacement.setLegKey("LONG");

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.replaceClosedForNewCycle(previous, replacement));
        verify(mapper, never()).deleteClosedForNewCycle(any(), any());
        verify(mapper, never()).insert(any(QuantStrategyPositionState.class));
    }

    @Test
    void flatSnapshotClosesOnlyCleanOpenState() {
        var cleanOpen = state("OPEN", null, false, false);
        var opening = state("OPEN_PENDING", "OPEN", false, false);
        var recovery = state("OPEN", null, true, false);
        var cleanup = state("PROTECTION_CLEANUP", null, false, false);
        when(mapper.selectList(any())).thenReturn(List.of(cleanOpen, opening, recovery, cleanup));
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);

        service.markClosedByPositionId(7L);

        assertEquals("CLOSED", cleanOpen.getStatus());
        assertEquals(BigDecimal.ZERO, cleanOpen.getPositionQty());
        assertEquals(true, cleanOpen.getRecoveryRequired(), "snapshot closure must wait for a durable close-candle fence");
        assertEquals(true, cleanOpen.getUnsafeRecovery(), "entries must remain blocked until the close candle is fenced and protections are checked");
        assertEquals("OPEN_PENDING", opening.getStatus());
        assertEquals("OPEN", opening.getPendingAction());
        assertEquals("OPEN", recovery.getStatus());
        assertEquals("PROTECTION_CLEANUP", cleanup.getStatus());
        verify(mapper, times(1)).updateById(cleanOpen);
    }

    @Test
    void flatSnapshotDoesNotOverwriteConcurrentStrategyStateTransition() {
        var open = state("OPEN", null, false, false);
        open.setId(17L);
        open.setPositionId(7L);
        open.setVersion(4);
        when(mapper.selectList(any())).thenReturn(List.of(open));
        when(mapper.updateById(open)).thenReturn(0);

        org.junit.jupiter.api.Assertions.assertThrows(StrategyPositionStateService.StateConflictException.class,
            () -> service.markClosedByPositionId(7L));

        assertEquals(4, open.getVersion(), "failed optimistic update must restore the original version");
        verify(mapper).updateById(open);
    }

    @Test
    void repeatedFlatSnapshotDoesNotRewriteAlreadyClosedStrategyState() {
        when(mapper.selectList(any())).thenReturn(List.of());

        service.markClosedByPositionId(7L);

        verify(mapper, never()).updateById(any(QuantStrategyPositionState.class));
    }

    @Test
    void savesLongAndShortLegsAsSeparateRowsForOneInstance() {
        when(mapper.selectOne(any())).thenReturn(null, null);
        var longLeg = state("OPEN_PENDING", "OPEN", false, false);
        longLeg.setId(null);
        longLeg.setLegKey("LONG");
        var shortLeg = state("OPEN_PENDING", "OPEN", false, false);
        shortLeg.setId(null);
        shortLeg.setLegKey("SHORT");

        service.save(longLeg);
        service.save(shortLeg);

        verify(mapper, times(2)).insert(any(QuantStrategyPositionState.class));
        assertEquals("LONG", longLeg.getLegKey());
        assertEquals("SHORT", shortLeg.getLegKey());
    }

    @Test
    void singleLegRecoveryQueryExcludesDualHedgeLegs() {
        when(mapper.selectList(any())).thenReturn(List.of());

        service.findUnclosedSingle();

        ArgumentCaptor<Wrapper<QuantStrategyPositionState>> query = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectList(query.capture());
        @SuppressWarnings("unchecked")
        LambdaQueryWrapper<QuantStrategyPositionState> lambdaQuery =
            (LambdaQueryWrapper<QuantStrategyPositionState>) query.getValue();
        assertTrue(queryContainsValue(lambdaQuery, "SINGLE"));
        assertTrue(!queryContainsValue(lambdaQuery, "LONG"));
        assertTrue(!queryContainsValue(lambdaQuery, "SHORT"));
    }

    @Test
    void dualHedgeRecoveryQueryIncludesOnlyLongAndShortLegs() {
        when(mapper.selectList(any())).thenReturn(List.of());

        service.findUnclosedDualLegs();

        ArgumentCaptor<Wrapper<QuantStrategyPositionState>> query = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectList(query.capture());
        @SuppressWarnings("unchecked")
        LambdaQueryWrapper<QuantStrategyPositionState> lambdaQuery =
            (LambdaQueryWrapper<QuantStrategyPositionState>) query.getValue();
        assertTrue(queryContainsValue(lambdaQuery, "LONG"));
        assertTrue(queryContainsValue(lambdaQuery, "SHORT"));
        assertTrue(!queryContainsValue(lambdaQuery, "SINGLE"));
    }

    @Test
    void allLegRecoveryQueryIncludesSingleLongAndShort() {
        when(mapper.selectList(any())).thenReturn(List.of());

        service.findUnclosedAllLegs();

        ArgumentCaptor<Wrapper<QuantStrategyPositionState>> query = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectList(query.capture());
        @SuppressWarnings("unchecked")
        LambdaQueryWrapper<QuantStrategyPositionState> lambdaQuery =
            (LambdaQueryWrapper<QuantStrategyPositionState>) query.getValue();
        assertTrue(queryContainsValue(lambdaQuery, "SINGLE"));
        assertTrue(queryContainsValue(lambdaQuery, "LONG"));
        assertTrue(queryContainsValue(lambdaQuery, "SHORT"));
    }

    @Test
    void allLegCleanupQueryIncludesSingleLongAndShort() {
        when(mapper.selectList(any())).thenReturn(List.of());

        service.findClosedProtectionCleanupPendingAllLegs();

        ArgumentCaptor<Wrapper<QuantStrategyPositionState>> query = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectList(query.capture());
        @SuppressWarnings("unchecked")
        LambdaQueryWrapper<QuantStrategyPositionState> lambdaQuery =
            (LambdaQueryWrapper<QuantStrategyPositionState>) query.getValue();
        assertTrue(queryContainsValue(lambdaQuery, "SINGLE"));
        assertTrue(queryContainsValue(lambdaQuery, "LONG"));
        assertTrue(queryContainsValue(lambdaQuery, "SHORT"));
    }

    @Test
    void legacyInstanceLookupUsesSingleLegKey() {
        when(mapper.selectOne(any())).thenReturn(null);

        assertEquals(null, service.findByInstance(2L));
        verify(mapper).selectOne(any());
    }

    @Test
    void legacyStateWithoutLegKeyDefaultsToSingle() {
        when(mapper.selectOne(any())).thenReturn(null);
        var legacy = state("OPEN", null, false, false);
        legacy.setId(null);
        legacy.setLegKey(null);

        service.save(legacy);

        assertEquals("SINGLE", legacy.getLegKey());
        verify(mapper).insert(legacy);
    }

    private boolean queryContainsValue(LambdaQueryWrapper<?> query, String expected) {
        query.getSqlSegment();
        return query.getParamNameValuePairs().values().stream().anyMatch(value ->
            value instanceof java.util.Collection<?> values ? values.contains(expected) : expected.equals(value));
    }

    private QuantStrategyPositionState state(String status, String pendingAction, boolean recoveryRequired, boolean unsafeRecovery) {
        var state = new QuantStrategyPositionState();
        state.setId(1L);
        state.setInstanceId(2L);
        state.setStatus(status);
        state.setPositionQty(BigDecimal.ONE);
        state.setPendingAction(pendingAction);
        state.setRecoveryRequired(recoveryRequired);
        state.setUnsafeRecovery(unsafeRecovery);
        return state;
    }
}
