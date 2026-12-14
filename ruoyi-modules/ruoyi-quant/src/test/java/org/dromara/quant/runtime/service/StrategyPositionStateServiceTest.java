package org.dromara.quant.runtime.service;

import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("dev")
class StrategyPositionStateServiceTest {
    private final QuantStrategyPositionStateMapper mapper = mock(QuantStrategyPositionStateMapper.class);
    private final StrategyPositionStateService service = new StrategyPositionStateService(mapper);

    @BeforeEach
    void initializePositionStateLambdaMetadata() {
        if (TableInfoHelper.getTableInfo(QuantStrategyPositionState.class) == null) {
            var configuration = new MybatisConfiguration();
            var assistant = new MapperBuilderAssistant(configuration, "strategy-position-state-test");
            assistant.setCurrentNamespace(QuantStrategyPositionStateMapper.class.getName());
            TableInfoHelper.initTableInfo(assistant, QuantStrategyPositionState.class);
        }
    }
    @Test
    void ordinarySaveCannotOverwriteRecoverySourcesOrAggregatedGates() throws Exception {
        for (String fieldName : List.of("recoveryRequired", "unsafeRecovery",
            "otherRecoveryRequired", "otherUnsafeRecovery",
            "protectionRecoveryRequired", "protectionUnsafeRecovery")) {
            var field = QuantStrategyPositionState.class.getDeclaredField(fieldName);
            var tableField = field.getAnnotation(com.baomidou.mybatisplus.annotation.TableField.class);
            assertEquals(com.baomidou.mybatisplus.annotation.FieldStrategy.NOT_NULL, tableField.insertStrategy(),
                fieldName + " must be persisted when explicitly populated on insert");
            assertEquals(com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER, tableField.updateStrategy(),
                fieldName + " must only be changed through source-specific atomic updates");
        }
    }

    @Test
    void findByInstanceScopesStateByExplicitLegKey() {
        when(mapper.selectOne(any())).thenReturn(null);
        service.findByInstance(2L, "SHORT");
        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectOne(query.capture());
        if (TableInfoHelper.getTableInfo(QuantStrategyPositionState.class) == null) {
            var configuration = new MybatisConfiguration();
            var assistant = new MapperBuilderAssistant(configuration, "strategy-position-state-leg-test");
            assistant.setCurrentNamespace(QuantStrategyPositionStateMapper.class.getName());
            TableInfoHelper.initTableInfo(assistant, QuantStrategyPositionState.class);
        }
        String sqlSegment = query.getValue().getSqlSegment();
        org.junit.jupiter.api.Assertions.assertTrue(sqlSegment.contains("instance_id"));
        org.junit.jupiter.api.Assertions.assertTrue(sqlSegment.contains("leg_key"));
    }

    @Test
    void findByInstanceForUpdateUsesExplicitLegAndCurrentRowLock() {
        when(mapper.selectOne(any())).thenReturn(null);

        service.findByInstanceForUpdate(2L, "SHORT");

        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectOne(query.capture());
        var wrapper = (com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query.getValue();
        assertEquals(true, wrapper.getSqlSegment().contains("instance_id"));
        assertEquals(true, wrapper.getSqlSegment().contains("leg_key"));
        assertEquals(true, wrapper.getSqlSegment().endsWith("FOR UPDATE"));
        assertEquals(true, wrapper.getParamNameValuePairs().containsValue("SHORT"));
    }

    @Test
    void legacyLookupDefaultsToSingleAndInvalidLegIsRejectedBeforeDatabaseAccess() {
        when(mapper.selectOne(any())).thenReturn(null);
        service.findByInstance(2L);
        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectOne(query.capture());
        query.getValue().getSqlSegment();
        assertEquals(true, ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query.getValue()).getParamNameValuePairs().containsValue("SINGLE"));

        reset(mapper);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> service.findByInstance(2L, "BOTH"));
        verifyNoInteractions(mapper);
    }

    @Test
    void saveDefaultsLegacyStatesToSingleAndKeepsLongAndShortDistinct() {
        var longState = state("OPEN", null, false, false);
        longState.setId(null);
        longState.setLegKey("LONG");
        var shortState = state("OPEN", null, false, false);
        shortState.setId(null);
        shortState.setLegKey("SHORT");
        when(mapper.selectOne(any())).thenReturn(null);
        when(mapper.insert(any(QuantStrategyPositionState.class))).thenReturn(1);

        service.save(longState);
        service.save(shortState);
        var legacyState = state("OPEN", null, false, false);
        legacyState.setId(null);
        legacyState.setLegKey(null);
        service.save(legacyState);

        assertEquals("LONG", longState.getLegKey());
        assertEquals("SHORT", shortState.getLegKey());
        assertEquals("SINGLE", legacyState.getLegKey());
        verify(mapper, times(3)).insert(any(QuantStrategyPositionState.class));
    }

    @Test
    void recoveryQueriesAreScopedToRequestedLeg() {
        when(mapper.selectList(any())).thenReturn(List.of());
        service.findUnclosed("LONG");
        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectList(query.capture());
        assertEquals(true, query.getValue().getSqlSegment().contains("leg_key"));
        assertEquals(true, ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query.getValue()).getParamNameValuePairs().containsValue("LONG"));

        reset(mapper);
        when(mapper.selectList(any())).thenReturn(List.of());
        service.findClosedProtectionCleanupPending("SHORT");
        verify(mapper).selectList(query.capture());
        assertEquals(true, query.getValue().getSqlSegment().contains("leg_key"));
        assertEquals(true, ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query.getValue()).getParamNameValuePairs().containsValue("SHORT"));
    }

    @Test
    void maximumReturnRateAndResetAreScopedToRequestedLeg() {
        when(mapper.updateMaximumReturnRateByLeg(2L, "SHORT", 7L, "cycle", BigDecimal.TEN)).thenReturn(1);
        service.updateMaximumReturnRate(2L, "SHORT", 7L, "cycle", BigDecimal.TEN);
        service.resetClosedMaximumReturnRate(2L, "LONG");
        verify(mapper).updateMaximumReturnRateByLeg(2L, "SHORT", 7L, "cycle", BigDecimal.TEN);
        verify(mapper).resetClosedMaximumReturnRateByLeg(2L, "LONG");
    }

    @Test
    void flatSnapshotClosureSelectsOnlyTheRequestedLeg() {
        var shortState = state("OPEN", null, false, false);
        shortState.setLegKey("SHORT");
        when(mapper.selectList(any())).thenReturn(List.of(shortState));
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);
        when(mapper.updateOtherRecoveryState(1L, true, true)).thenReturn(1);

        service.markClosedByPositionId(7L, "SHORT");

        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectList(query.capture());
        assertEquals(true, query.getValue().getSqlSegment().contains("leg_key"));
        assertEquals(true, ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query.getValue()).getParamNameValuePairs().containsValue("SHORT"));
        assertEquals("CLOSED", shortState.getStatus());
    }

    @Test
    void newStateInitializesAllRecoverySourcesAndAggregateGatesToFalse() {
        var state = new QuantStrategyPositionState();
        state.setInstanceId(2L);
        when(mapper.selectOne(any())).thenReturn(null);
        when(mapper.insert(state)).thenReturn(1);

        service.save(state);

        assertEquals(false, state.getRecoveryRequired());
        assertEquals(false, state.getUnsafeRecovery());
        assertEquals(false, state.getOtherRecoveryRequired());
        assertEquals(false, state.getOtherUnsafeRecovery());
        assertEquals(false, state.getProtectionRecoveryRequired());
        assertEquals(false, state.getProtectionUnsafeRecovery());
        verify(mapper).insert(state);
    }

    @Test
    void confirmsHedgeOpenFromPendingOnlyWithExactCycleAndOrderIdentity() {
        var state = state("OPEN_PENDING", "OPEN", false, false);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setPositionId(null);
        state.setPositionCycleKey("long-cycle");
        state.setPendingIdempotencyKey("open-long");
        state.setPendingClientOrderId("client-long");
        state.setVersion(4);
        when(mapper.updateById(state)).thenReturn(1);

        var confirmed = service.confirmHedgeLegOpen(state, "LONG", "open-long", "client-long",
            88L, 77L, new BigDecimal("1.25"), new BigDecimal("101.5"));

        assertSame(state, confirmed);
        assertEquals("OPEN", state.getStatus());
        assertEquals(77L, state.getPositionId());
        assertEquals(new BigDecimal("1.25"), state.getPositionQty());
        assertEquals(new BigDecimal("1.25"), state.getInitialPositionQty());
        assertEquals(new BigDecimal("101.5"), state.getEntryPrice());
        assertEquals(null, state.getPendingAction());
        assertEquals(null, state.getPendingIdempotencyKey());
        assertEquals(null, state.getPendingClientOrderId());
        assertEquals(null, state.getPendingOrderId());
        org.junit.jupiter.api.Assertions.assertNotNull(state.getOpenedAt());
        verify(mapper).updateById(state);

        assertSame(state, service.confirmHedgeLegOpen(state, "LONG", "open-long", "client-long",
            88L, 77L, new BigDecimal("1.25"), new BigDecimal("101.5")));
        verify(mapper, times(1)).updateById(state);
    }

    @Test
    void rejectsHedgeOpenConfirmationWhenCycleOrOrderIdentityDoesNotMatch() {
        var state = state("OPEN_PENDING", "OPEN", false, false);
        state.setLegKey("SHORT");
        state.setDirection("SHORT");
        state.setPositionCycleKey("short-cycle");
        state.setPendingIdempotencyKey("open-short");
        state.setPendingClientOrderId("client-short");
        state.setVersion(2);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.confirmHedgeLegOpen(state, "SHORT", "foreign-key", "client-short",
                89L, 78L, BigDecimal.ONE, BigDecimal.TEN));
        verify(mapper, never()).updateById(any(QuantStrategyPositionState.class));
    }

    @Test
    void reservesHedgeCloseForExactLegAndReusesSameIdempotencyIntent() {
        var state = state("OPEN", null, false, false);
        state.setLegKey("SHORT");
        state.setPositionId(77L);
        state.setPositionCycleKey("short-cycle");
        state.setVersion(4);
        when(mapper.selectOne(any())).thenReturn(state);
        when(mapper.reserveHedgeLegClose(eq(1L), eq(2L), eq("SHORT"), eq(77L), eq("short-cycle"), eq(4),
            eq("close-short"), eq("client-short"), eq(new BigDecimal("0.5")), eq("CLOSE"), any())).thenReturn(1);

        var reserved = service.reserveHedgeLegClose(2L, "SHORT", 77L, "short-cycle", new BigDecimal("0.5"),
            "close-short", "client-short");
        assertSame(state, reserved);
        assertEquals("EXIT_PENDING", state.getStatus());
        assertEquals("CLOSE", state.getPendingAction());
        assertEquals("close-short", state.getPendingIdempotencyKey());
        assertEquals(5, state.getVersion());

        assertSame(state, service.reserveHedgeLegClose(2L, "SHORT", 77L, "short-cycle", new BigDecimal("0.5"),
            "close-short", "client-short"));
        verify(mapper, times(2)).selectOne(any());
        verify(mapper, times(1)).reserveHedgeLegClose(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void rejectsDifferentCloseIdempotencyKeyForAlreadyPendingLeg() {
        var state = state("EXIT_PENDING", "CLOSE", false, false);
        state.setLegKey("LONG");
        state.setPositionId(77L);
        state.setPositionCycleKey("long-cycle");
        state.setPendingIdempotencyKey("original-close");
        state.setPendingClientOrderId("original-client");
        when(mapper.selectOne(any())).thenReturn(state);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.reserveHedgeLegClose(2L, "LONG", 77L, "long-cycle", BigDecimal.ONE, "different-close", "different-client"));
        verify(mapper, never()).reserveHedgeLegClose(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void recoverySourcesAreUpdatedIndependentlyThroughAtomicMapperMethods() {
        when(mapper.updateOtherRecoveryState(1L, false, false)).thenReturn(1);
        when(mapper.updateProtectionRecoveryState(1L, true, true)).thenReturn(1);

        service.updateOtherRecoveryState(1L, false, false);
        service.updateProtectionRecoveryState(1L, true, true);

        verify(mapper).updateOtherRecoveryState(1L, false, false);
        verify(mapper).updateProtectionRecoveryState(1L, true, true);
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
    void closedProtectionCleanupQueryReturnsMapperResults() {
        var pending = state("CLOSED", null, true, true);
        pending.setPositionQty(BigDecimal.ZERO);
        pending.setPositionId(7L);
        pending.setPositionCycleKey("cycle");
        when(mapper.selectList(any())).thenReturn(List.of(pending));

        assertEquals(List.of(pending), service.findClosedProtectionCleanupPending());
        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectList(query.capture());
        if (TableInfoHelper.getTableInfo(QuantStrategyPositionState.class) == null) {
            var configuration = new MybatisConfiguration();
            var assistant = new MapperBuilderAssistant(configuration, "strategy-position-state-test");
            assistant.setCurrentNamespace(QuantStrategyPositionStateMapper.class.getName());
            TableInfoHelper.initTableInfo(assistant, QuantStrategyPositionState.class);
        }
        String sqlSegment = query.getValue().getSqlSegment();
        org.junit.jupiter.api.Assertions.assertTrue(sqlSegment.contains("protection_recovery_required"));
        org.junit.jupiter.api.Assertions.assertTrue(sqlSegment.contains("protection_unsafe_recovery"));
        org.junit.jupiter.api.Assertions.assertFalse(sqlSegment.contains("(recovery_required"));

    }

    @Test
    void markClosedPreservingRecoveryKeepsBothRecoveryFlags() {
        var state = state("OPEN", "CLOSE", true, true);
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);

        service.markClosedPreservingRecovery(state);

        assertEquals("CLOSED", state.getStatus());
        assertEquals(BigDecimal.ZERO, state.getPositionQty());
        assertEquals(null, state.getPendingAction());
        assertEquals(true, state.getRecoveryRequired());
        assertEquals(true, state.getUnsafeRecovery());
        verify(mapper).updateById(state);
    }

    @Test
    void protectionRecoveryCanBeClearedWithoutTouchingOrdinaryRecoverySource() {
        var state = state("CLOSED", null, true, true);
        state.setPositionQty(BigDecimal.ZERO);
        state.setPositionId(7L);
        state.setPositionCycleKey("cycle");
        state.setUpdatedAt(java.time.LocalDateTime.of(2026, 12, 6, 12, 0));

        when(mapper.clearProtectionRecoveryStateIfUnchanged(1L, 7L, "cycle", state.getUpdatedAt())).thenReturn(1);

        org.junit.jupiter.api.Assertions.assertTrue(service.clearProtectionRecoveryStateIfUnchanged(state));

        verify(mapper).clearProtectionRecoveryStateIfUnchanged(1L, 7L, "cycle", state.getUpdatedAt());
        verify(mapper, never()).updateOtherRecoveryState(1L, false, false);
    }

    @Test
    void markClosedClearingOtherRecoveryPreservesProtectionRecovery() {
        var state = state("OPEN_PENDING", "OPEN", true, true);
        state.setOtherRecoveryRequired(true);
        state.setOtherUnsafeRecovery(true);
        state.setProtectionRecoveryRequired(true);
        state.setProtectionUnsafeRecovery(true);
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);
        when(mapper.updateOtherRecoveryState(1L, false, false)).thenReturn(1);

        service.markClosedClearingOtherRecovery(state);

        assertEquals("CLOSED", state.getStatus());
        assertEquals(BigDecimal.ZERO, state.getPositionQty());
        assertEquals(false, state.getOtherRecoveryRequired());
        assertEquals(false, state.getOtherUnsafeRecovery());
        assertEquals(true, state.getProtectionRecoveryRequired());
        assertEquals(true, state.getProtectionUnsafeRecovery());
        assertEquals(true, state.getRecoveryRequired());
        assertEquals(true, state.getUnsafeRecovery());
        verify(mapper).updateOtherRecoveryState(1L, false, false);
        verify(mapper, never()).updateProtectionRecoveryState(1L, false, false);
    }

    @Test
    void markClosedClearsRecoveryFlagsForConfirmedCleanup() {
        var state = state("OPEN", "CLOSE", true, true);
        state.setOtherRecoveryRequired(true);
        state.setOtherUnsafeRecovery(true);
        state.setProtectionRecoveryRequired(true);
        state.setProtectionUnsafeRecovery(true);
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);
        when(mapper.updateOtherRecoveryState(1L, false, false)).thenReturn(1);
        when(mapper.updateProtectionRecoveryState(1L, false, false)).thenReturn(1);

        service.markClosed(state);

        assertEquals(false, state.getRecoveryRequired());
        assertEquals(false, state.getUnsafeRecovery());
        assertEquals(false, state.getOtherRecoveryRequired());
        assertEquals(false, state.getOtherUnsafeRecovery());
        assertEquals(false, state.getProtectionRecoveryRequired());
        assertEquals(false, state.getProtectionUnsafeRecovery());
        verify(mapper).updateOtherRecoveryState(1L, false, false);
        verify(mapper).updateProtectionRecoveryState(1L, false, false);
    }

    @Test
    void flatSnapshotClosesCleanOpenStatesAcrossSingleAndHedgeLegs() {
        var cleanOpen = state("OPEN", null, false, false);
        var longOpen = state("OPEN", null, false, false);
        longOpen.setId(2L);
        longOpen.setLegKey("LONG");
        var shortOpen = state("OPEN", null, false, false);
        shortOpen.setId(3L);
        shortOpen.setLegKey("SHORT");
        var opening = state("OPEN_PENDING", "OPEN", false, false);
        var recovery = state("OPEN", null, true, false);
        var cleanup = state("PROTECTION_CLEANUP", null, false, false);
        for (var state : List.of(cleanOpen, longOpen, shortOpen, opening, recovery, cleanup)) {
            state.setPositionId(7L);
        }
        when(mapper.selectList(any())).thenReturn(List.of(cleanOpen, longOpen, shortOpen, opening, recovery, cleanup));
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);
        when(mapper.updateOtherRecoveryState(anyLong(), eq(true), eq(true))).thenReturn(1);

        service.markClosedByPositionId(7L);

        assertEquals("CLOSED", cleanOpen.getStatus());
        assertEquals("CLOSED", longOpen.getStatus());
        assertEquals("CLOSED", shortOpen.getStatus());
        for (var closed : List.of(cleanOpen, longOpen, shortOpen)) {
            assertEquals(BigDecimal.ZERO, closed.getPositionQty());
            assertEquals(true, closed.getRecoveryRequired(), "snapshot closure must wait for a durable close-candle fence");
            assertEquals(true, closed.getUnsafeRecovery(), "entries must remain blocked until the close candle is fenced and protections are checked");
            verify(mapper).updateById(closed);
        }
        assertEquals("OPEN_PENDING", opening.getStatus());
        assertEquals("OPEN", opening.getPendingAction());
        assertEquals("OPEN", recovery.getStatus());
        assertEquals("PROTECTION_CLEANUP", cleanup.getStatus());
        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectList(query.capture());
        assertFalse(query.getValue().getSqlSegment().contains("leg_key"),
            "position identity must close the linked SINGLE, LONG and SHORT states");
    }

    @Test
    void settlesConfirmedHedgeCloseToOpenWhenResidualQuantityRemains() {
        var state = state("EXIT_PENDING", "CLOSE", true, false);
        state.setLegKey("LONG");
        state.setPositionId(77L);
        state.setPositionCycleKey("long-cycle");
        state.setPositionQty(new BigDecimal("10"));
        state.setPendingIdempotencyKey("close-long");
        state.setPendingClientOrderId("client-long");
        state.setVersion(8);
        when(mapper.selectOne(any())).thenReturn(state);
        when(mapper.settleConfirmedHedgeLegClose(eq(1L), eq(2L), eq("LONG"), eq(77L), eq("long-cycle"),
            eq(8), eq("close-long"), eq("client-long"), eq(new BigDecimal("6")), eq("CLOSE"), eq(BigDecimal.ZERO), eq(false), any())).thenReturn(1);

        var settled = service.settleConfirmedHedgeLegClose(2L, "LONG", 77L, "long-cycle",
            "close-long", "client-long", new BigDecimal("6"), "CLOSE", new BigDecimal("4"));

        assertSame(state, settled);
        assertEquals("OPEN", state.getStatus());
        assertEquals(new BigDecimal("6"), state.getPositionQty());
        assertEquals(null, state.getPendingAction());
        assertEquals(null, state.getPendingIdempotencyKey());
        assertEquals(9, state.getVersion());
        assertEquals(true, state.getRecoveryRequired(), "settlement must preserve independent recovery gates");
    }

    @Test
    void settlesConfirmedHedgeCloseToClosedWhenNoQuantityRemains() {
        var state = state("EXIT_PENDING", "CLOSE", false, false);
        state.setLegKey("SHORT");
        state.setPositionId(78L);
        state.setPositionCycleKey("short-cycle");
        state.setPositionQty(new BigDecimal("3"));
        state.setPendingIdempotencyKey("close-short");
        state.setPendingClientOrderId("client-short");
        state.setVersion(2);
        when(mapper.selectOne(any())).thenReturn(state);
        when(mapper.settleConfirmedHedgeLegClose(eq(1L), eq(2L), eq("SHORT"), eq(78L), eq("short-cycle"),
            eq(2), eq("close-short"), eq("client-short"), eq(BigDecimal.ZERO), eq("CLOSE"), eq(BigDecimal.ZERO), eq(false), any())).thenReturn(1);

        service.settleConfirmedHedgeLegClose(2L, "SHORT", 78L, "short-cycle",
            "close-short", "client-short", BigDecimal.ZERO, "CLOSE", new BigDecimal("3"));

        assertEquals("CLOSED", state.getStatus());
        assertEquals(BigDecimal.ZERO, state.getPositionQty());
        assertEquals(true, state.getProtectionRecoveryRequired(),
            "a fully closed hedge leg must atomically enter protection cleanup recovery");
        assertEquals(true, state.getRecoveryRequired(),
            "the aggregate recovery gate must remain closed until protection cleanup is confirmed");
        assertEquals(false, state.getProtectionUnsafeRecovery(),
            "a confirmed close does not invent an unsafe-recovery condition");
        assertEquals(3, state.getVersion());
    }


    @Test
    void confirmedFirstTakeProfitCloseAccumulatesOnlyVerifiedExecutionQuantity() {
        var state = state("EXIT_PENDING", "FIRST_TAKE_PROFIT", false, false);
        state.setLegKey("LONG");
        state.setPositionId(77L);
        state.setPositionCycleKey("long-cycle");
        state.setPositionQty(new BigDecimal("10"));
        state.setFirstTakeProfitTargetQty(new BigDecimal("5"));
        state.setFirstTakeProfitExecutedQty(BigDecimal.ZERO);
        state.setFirstTakeProfitTriggered(false);
        state.setPendingIdempotencyKey("tp-long");
        state.setPendingClientOrderId("client-tp");
        state.setVersion(8);
        when(mapper.selectOne(any())).thenReturn(state);
        when(mapper.settleConfirmedHedgeLegClose(eq(1L), eq(2L), eq("LONG"), eq(77L), eq("long-cycle"),
            eq(8), eq("tp-long"), eq("client-tp"), eq(new BigDecimal("5")), eq("FIRST_TAKE_PROFIT"),
            eq(new BigDecimal("5")), eq(true), any())).thenReturn(1);

        service.settleConfirmedHedgeLegClose(2L, "LONG", 77L, "long-cycle", "tp-long", "client-tp",
            new BigDecimal("5"), "FIRST_TAKE_PROFIT", new BigDecimal("5"));

        assertEquals(new BigDecimal("5"), state.getFirstTakeProfitExecutedQty());
        assertEquals(Boolean.TRUE, state.getFirstTakeProfitTriggered());
        assertEquals("OPEN", state.getStatus());
        assertEquals(new BigDecimal("5"), state.getPositionQty());
    }


    @Test
    void partialFirstTakeProfitFillDoesNotMarkTheTargetComplete() {
        var state = state("EXIT_PENDING", "FIRST_TAKE_PROFIT", false, false);
        state.setLegKey("SHORT");
        state.setPositionId(78L);
        state.setPositionCycleKey("short-cycle");
        state.setPositionQty(new BigDecimal("10"));
        state.setFirstTakeProfitTargetQty(new BigDecimal("5"));
        state.setFirstTakeProfitExecutedQty(BigDecimal.ZERO);
        state.setFirstTakeProfitTriggered(false);
        state.setPendingIdempotencyKey("tp-short");
        state.setPendingClientOrderId("client-tp-short");
        state.setVersion(3);
        when(mapper.selectOne(any())).thenReturn(state);
        when(mapper.settleConfirmedHedgeLegClose(eq(1L), eq(2L), eq("SHORT"), eq(78L), eq("short-cycle"),
            eq(3), eq("tp-short"), eq("client-tp-short"), eq(new BigDecimal("8")), eq("FIRST_TAKE_PROFIT"),
            eq(new BigDecimal("2")), eq(false), any())).thenReturn(1);

        service.settleConfirmedHedgeLegClose(2L, "SHORT", 78L, "short-cycle", "tp-short", "client-tp-short",
            new BigDecimal("8"), "FIRST_TAKE_PROFIT", new BigDecimal("2"));

        assertEquals(new BigDecimal("2"), state.getFirstTakeProfitExecutedQty());
        assertFalse(state.getFirstTakeProfitTriggered());
        assertEquals("OPEN", state.getStatus());
        assertEquals(new BigDecimal("8"), state.getPositionQty());
    }

    @Test
    void rejectsCloseSettlementWhenExecutedQuantityDiffersFromPositionDelta() {
        var state = state("EXIT_PENDING", "CLOSE", false, false);
        state.setLegKey("LONG");
        state.setPositionId(77L);
        state.setPositionCycleKey("long-cycle");
        state.setPositionQty(new BigDecimal("10"));
        state.setPendingIdempotencyKey("close-long");
        state.setPendingClientOrderId("client-long");
        state.setVersion(8);
        when(mapper.selectOne(any())).thenReturn(state);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.settleConfirmedHedgeLegClose(2L, "LONG", 77L, "long-cycle",
                "close-long", "client-long", new BigDecimal("6"), "CLOSE", new BigDecimal("3")));

        verify(mapper, never()).settleConfirmedHedgeLegClose(anyLong(), anyLong(), anyString(), anyLong(),
            anyString(), anyInt(), anyString(), anyString(), any(BigDecimal.class), anyString(),
            any(BigDecimal.class), anyBoolean(), any(java.time.LocalDateTime.class));
    }

    @Test
    void rejectsResidualQuantityGreaterThanCurrentPositionBeforeCas() {
        var state = state("EXIT_PENDING", "CLOSE", false, false);
        state.setLegKey("LONG");
        state.setPositionId(77L);
        state.setPositionCycleKey("long-cycle");
        state.setPositionQty(BigDecimal.ONE);
        state.setPendingIdempotencyKey("close-long");
        state.setPendingClientOrderId("client-long");
        when(mapper.selectOne(any())).thenReturn(state);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.settleConfirmedHedgeLegClose(2L, "LONG", 77L, "long-cycle",
                "close-long", "client-long", new BigDecimal("2")));
        verify(mapper, never()).settleConfirmedHedgeLegClose(anyLong(), anyLong(), anyString(), anyLong(), anyString(), anyInt(), anyString(), anyString(), any(BigDecimal.class), anyString(), any(BigDecimal.class), anyBoolean(), any(java.time.LocalDateTime.class));
    }

    @Test
    void closesOnlyExactUnsentHedgeOpenPendingStateAfterLedgerFailure() {
        var state = state("OPEN_PENDING", "OPEN", false, false);
        state.setId(44L);
        state.setInstanceId(2L);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setPositionCycleKey("long-cycle");
        state.setPositionQty(new BigDecimal("1.25"));
        state.setPositionId(null);
        state.setPendingOrderId(null);
        state.setPendingIdempotencyKey("open-long");
        state.setPendingClientOrderId("client-long");
        state.setVersion(4);
        when(mapper.selectOne(any())).thenReturn(state);
        when(mapper.updateById(state)).thenReturn(1);
        when(mapper.updateOtherRecoveryState(44L, false, false)).thenReturn(1);

        service.failUnexecutedHedgeLegOpen(2L, "LONG", "open-long", "client-long");

        assertEquals("CLOSED", state.getStatus());
        assertEquals(BigDecimal.ZERO, state.getPositionQty());
        assertEquals(null, state.getPendingAction());
        assertEquals(null, state.getPendingIdempotencyKey());
        assertEquals(null, state.getPendingClientOrderId());
        assertEquals(null, state.getPendingOrderId());
        verify(mapper).updateById(state);
        verify(mapper).updateOtherRecoveryState(44L, false, false);
    }

    @Test
    void rejectsCleanupWhenPendingOpenIdentityHasAnOrderOrDoesNotMatch() {
        var state = state("OPEN_PENDING", "OPEN", false, false);
        state.setId(44L);
        state.setInstanceId(2L);
        state.setLegKey("SHORT");
        state.setDirection("SHORT");
        state.setPositionCycleKey("short-cycle");
        state.setPendingIdempotencyKey("open-short");
        state.setPendingClientOrderId("client-short");
        state.setPendingOrderId(991L);
        when(mapper.selectOne(any())).thenReturn(state);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.failUnexecutedHedgeLegOpen(2L, "SHORT", "open-short", "client-short"));

        verify(mapper, never()).updateById(any(QuantStrategyPositionState.class));
        verify(mapper, never()).updateOtherRecoveryState(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    void preparesIndependentLongAndShortOpenCyclesWithExactOrderIdentity() {
        when(mapper.selectOne(any())).thenReturn(null);
        when(mapper.insert(any(QuantStrategyPositionState.class))).thenReturn(1);

        var longState = service.prepareHedgeLegOpen(2L, "LONG", "open-long", "client-long",
            new BigDecimal("1.25"), new BigDecimal("100"), 10, new BigDecimal("10"), "{\"leverage\":10}");
        var shortState = service.prepareHedgeLegOpen(2L, "SHORT", "open-short", "client-short",
            new BigDecimal("1.25"), new BigDecimal("100"), 10, new BigDecimal("10"), "{\"leverage\":10}");

        assertEquals("LONG", longState.getLegKey());
        assertEquals("SHORT", shortState.getLegKey());
        org.junit.jupiter.api.Assertions.assertNotEquals(longState.getPositionCycleKey(), shortState.getPositionCycleKey());
        assertEquals("OPEN_PENDING", longState.getStatus());
        assertEquals("OPEN", longState.getPendingAction());
        assertEquals("open-long", longState.getPendingIdempotencyKey());
        assertEquals("client-long", longState.getPendingClientOrderId());
        assertEquals(null, longState.getPositionId());
        assertEquals(BigDecimal.ZERO, longState.getInitialPositionQty(), "zero marks that no confirmed initial fill has been recorded");
        assertEquals(new BigDecimal("1.25"), longState.getPositionQty());
        assertEquals(10, longState.getFrozenLeverage());
        assertEquals(new BigDecimal("10"), longState.getInitialMargin());
        verify(mapper, times(2)).insert(any(QuantStrategyPositionState.class));
    }

    @Test
    void reusesOnlyTheSamePendingOpenIntent() {
        var existing = state("OPEN_PENDING", "OPEN", false, false);
        existing.setLegKey("LONG");
        existing.setPositionCycleKey("existing-cycle");
        existing.setDirection("LONG");
        existing.setPositionQty(BigDecimal.ONE);
        existing.setEntryPrice(new BigDecimal("100"));
        existing.setFrozenLeverage(10);
        existing.setInitialMargin(BigDecimal.TEN);
        existing.setStrategyParamsSnapshot("{\"leverage\":10}");
        existing.setPendingIdempotencyKey("open-long");
        existing.setPendingClientOrderId("client-long");
        when(mapper.selectOne(any())).thenReturn(existing);

        var result = service.prepareHedgeLegOpen(2L, "LONG", "open-long", "client-long",
            BigDecimal.ONE, new BigDecimal("100"), 10, BigDecimal.TEN, "{\"leverage\":10}");

        assertSame(existing, result);
        assertEquals("existing-cycle", result.getPositionCycleKey());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.prepareHedgeLegOpen(2L, "LONG", "open-long", "client-long",
                new BigDecimal("2"), new BigDecimal("100"), 10, BigDecimal.TEN, "{\"leverage\":10}"));
        verify(mapper, never()).insert(any(QuantStrategyPositionState.class));
        verify(mapper, never()).updateById(any(QuantStrategyPositionState.class));
    }

    @Test
    void rejectsOverwritingAnotherPendingOpenOrUnresolvedRecovery() {
        var existing = state("OPEN_PENDING", "OPEN", false, false);
        existing.setLegKey("LONG");
        existing.setPositionCycleKey("existing-cycle");
        existing.setPendingIdempotencyKey("different-open");
        existing.setPendingClientOrderId("different-client");
        when(mapper.selectOne(any())).thenReturn(existing);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.prepareHedgeLegOpen(2L, "LONG", "open-long", "client-long",
                BigDecimal.ONE, new BigDecimal("100"), 10, BigDecimal.TEN, "{\"leverage\":10}"));
        verify(mapper, never()).insert(any(QuantStrategyPositionState.class));
        verify(mapper, never()).updateById(any(QuantStrategyPositionState.class));

        existing.setStatus("CLOSED");
        existing.setPendingAction(null);
        existing.setPositionQty(BigDecimal.ZERO);
        existing.setPendingIdempotencyKey(null);
        existing.setPendingClientOrderId(null);
        existing.setProtectionRecoveryRequired(true);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.prepareHedgeLegOpen(2L, "LONG", "open-long", "client-long",
                BigDecimal.ONE, new BigDecimal("100"), 10, BigDecimal.TEN, "{\"leverage\":10}"));
    }

    @Test
    void closedAndFullyReconciledCycleCanBeReplacedWithNewCycleIdentity() {
        var existing = state("CLOSED", null, false, false);
        existing.setLegKey("SHORT");
        existing.setPositionId(77L);
        existing.setPositionCycleKey("old-cycle");
        existing.setPositionQty(BigDecimal.ZERO);
        existing.setVersion(3);
        existing.setOtherRecoveryRequired(false);
        existing.setOtherUnsafeRecovery(false);
        existing.setProtectionRecoveryRequired(false);
        existing.setProtectionUnsafeRecovery(false);
        when(mapper.selectOne(any())).thenReturn(existing);
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);

        var result = service.prepareHedgeLegOpen(2L, "SHORT", "open-short", "client-short",
            new BigDecimal("2"), new BigDecimal("100"), 5, new BigDecimal("40"), "{\"leverage\":5}");

        assertSame(existing, result);
        org.junit.jupiter.api.Assertions.assertNotEquals("old-cycle", result.getPositionCycleKey());
        assertEquals(null, result.getPositionId());
        assertEquals("OPEN_PENDING", result.getStatus());
        assertEquals("open-short", result.getPendingIdempotencyKey());
        verify(mapper).updateById(existing);
        verify(mapper).resetClosedMaximumReturnRateByLeg(2L, "SHORT");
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
