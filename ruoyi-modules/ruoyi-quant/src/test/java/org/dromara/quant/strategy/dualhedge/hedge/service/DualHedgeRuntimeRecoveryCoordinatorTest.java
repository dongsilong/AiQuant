package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.strategy.dualhedge.DualHedgeRuntimeAdmissionFactsService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.Mockito.*;

class DualHedgeRuntimeRecoveryCoordinatorTest {

    private final ExecutionRecordService executions = mock(ExecutionRecordService.class);
    private final StrategyPositionStateService positions = mock(StrategyPositionStateService.class);
    private final QuantOrderMapper orders = mock(QuantOrderMapper.class);
    private final QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
    private final QuantStrategyHedgeRecoveryService recovery = mock(QuantStrategyHedgeRecoveryService.class);
    private final QuantStrategyHedgePositionLinkService positionLink = mock(QuantStrategyHedgePositionLinkService.class);
    private final QuantStrategyHedgeCloseSettlementCoordinator settlement =
        mock(QuantStrategyHedgeCloseSettlementCoordinator.class);
    private final DualHedgeProtectionCoordinator protection = mock(DualHedgeProtectionCoordinator.class);
    private final DualHedgeCloseReservationConsumer closeReservations =
        mock(DualHedgeCloseReservationConsumer.class);
    private final DualHedgeProtectionCloseRecoveryService protectionCloseRecovery =
        mock(DualHedgeProtectionCloseRecoveryService.class);
    private final QuantStrategyHedgeOpeningCoordinator opening = mock(QuantStrategyHedgeOpeningCoordinator.class);
    private final DualHedgeRuntimeAdmissionFactsService admission = mock(DualHedgeRuntimeAdmissionFactsService.class);
    private final StrategyRuntimeExecutionCapability executionCapability = mock(StrategyRuntimeExecutionCapability.class);
    private final DualHedgeRuntimeRecoveryCoordinator coordinator =
        new DualHedgeRuntimeRecoveryCoordinator(executions, positions, orders, rounds, recovery, positionLink, settlement, protection,
            closeReservations, protectionCloseRecovery, opening, admission);

    DualHedgeRuntimeRecoveryCoordinatorTest() {
        coordinator.setExecutionCapability(executionCapability);
    }

    @Test
    void verifiedOpenAbsenceWakesExactFlatRoundButNeverDispatches() {
        var r = new QuantStrategyHedgeRound();
        r.setId(81L); r.setInstanceId(7L); r.setCredentialId(9L); r.setStrategyId(4L); r.setSymbol("BRUSDT");
        r.setStatus("DEGRADED"); r.setLongLegStatus("FAILED"); r.setShortLegStatus("CLOSED");
        r.setLongIdempotencyKey("long-key"); r.setLongClientOrderId("long-client");
        when(rounds.findActiveByScope(7L, "BRUSDT")).thenReturn(r);
        coordinator.onVerifiedOpenNotExecuted(new org.dromara.quant.execution.ExecutionRecoveryService.VerifiedOpenNotExecuted(
            9L,4L,7L,"BRUSDT","long-key","wrong-client"));
        coordinator.onVerifiedOpenNotExecuted(new org.dromara.quant.execution.ExecutionRecoveryService.VerifiedOpenNotExecuted(
            8L,4L,7L,"BRUSDT","long-key","long-client"));
        verifyNoInteractions(opening);
        coordinator.onVerifiedOpenNotExecuted(new org.dromara.quant.execution.ExecutionRecoveryService.VerifiedOpenNotExecuted(
            9L,4L,7L,"BRUSDT","long-key","long-client"));
        verify(opening).reconcileTerminalOpenFacts(81L);
        verifyNoInteractions(protection, closeReservations, executionCapability);
    }

    @Test
    void admissionOwnsRecoveryIncludingStaleRoundWorkAndReleasesCommittedCloseWake() {
        var clear = new DualHedgeRuntimeAdmissionFactsService.Inspection(7L,
            DualHedgeRuntimeAdmissionFactsService.Classification.CLEAR, null, null, List.of(), List.of());
        when(admission.inspect(7L)).thenReturn(clear);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of());
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        var target = new org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper.ProtectionWakeTarget(7L, 11L, 31L, "cycle");
        doAnswer(call -> {
            org.junit.jupiter.api.Assertions.assertTrue(coordinator.isRecoveryInProgress(7L));
            coordinator.reconcileManagedPositions(7L); // cannot recursively enter a periodic recovery
            org.junit.jupiter.api.Assertions.assertFalse(coordinator.tryVerifyPrivateChild(null, target));
            boolean acquired = coordinator.recoverBeforeAdmission(7L, () -> org.junit.jupiter.api.Assertions.fail("overlapping stale-round work"));
            org.junit.jupiter.api.Assertions.assertFalse(acquired);
            return null;
        }).when(protectionCloseRecovery).reconcile(7L);
        coordinator.recoverBeforeAdmission(7L, () -> {
            org.junit.jupiter.api.Assertions.assertTrue(coordinator.isRecoveryInProgress(7L));
            coordinator.onHedgeCloseReserved(new QuantStrategyHedgeCloseService.HedgeCloseReserved(7L, 11L));
            verify(rounds, never()).findById(11L);
            verify(admission, times(1)).inspect(7L);
        });
        org.junit.jupiter.api.Assertions.assertFalse(coordinator.isRecoveryInProgress(7L));
        verify(protectionCloseRecovery, times(1)).reconcile(7L);
        verify(protectionCloseRecovery, never()).reconcilePrivateChild(any(), any());
        // No periodic retry was invoked: the retained close wake was submitted at ownership release.
        verify(rounds).findById(11L);
    }

    @Test
    void admissionOwnershipIsReleasedOnStaleRoundFailure() {
        var clear = new DualHedgeRuntimeAdmissionFactsService.Inspection(7L,
            DualHedgeRuntimeAdmissionFactsService.Classification.CLEAR, null, null, List.of(), List.of());
        when(admission.inspect(7L)).thenReturn(clear);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> coordinator.recoverBeforeAdmission(7L, () -> { throw new IllegalStateException("test"); }));
        org.junit.jupiter.api.Assertions.assertFalse(coordinator.isRecoveryInProgress(7L));
        org.junit.jupiter.api.Assertions.assertTrue(coordinator.recoverBeforeAdmission(7L).mayStartSignalCalculation());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void independentNativeAllocationNeverClearsOrResendsTheUnknownLocalClose(boolean needsExactExchangeFill) {
        var round = round("CLOSING","CLOSING","CLOSED"); round.setSymbol("FRAXUSDT"); round.setCredentialId(9L);
        round.setStrategyId(4L); round.setLongPositionId(301L);
        var position=new QuantStrategyPositionState(); position.setPositionId(301L);position.setInstanceId(7L);position.setLegKey("LONG");
        position.setStatus("EXIT_PENDING");position.setPendingAction("CLOSE");position.setPositionCycleKey("cycle");
        position.setPositionQty(new java.math.BigDecimal("18260"));position.setInitialPositionQty(position.getPositionQty());
        position.setOpenedAt(java.time.LocalDateTime.parse("2026-12-21T11:32:00"));position.setPendingIdempotencyKey("local-key");
        position.setPendingClientOrderId("independent-close");
        var old=new org.dromara.quant.execution.domain.QuantExecutionRecord(); old.setId(2134975815924883457L);
        old.setExecutionStatus("UNKNOWN");old.setOperationType("CLOSE");old.setCredentialId(9L);old.setStrategyId(4L);
        old.setStrategyInstanceId(7L);old.setSymbol("FRAXUSDT");old.setPositionId(301L);old.setPositionCycleKey("cycle");
        old.setClientOrderId("independent-close");old.setIdempotencyKey("local-key");
        when(positions.findByInstance(7L,"LONG")).thenReturn(position);when(executions.find(9L,"local-key")).thenReturn(old);
        var nativeChild=mock(org.dromara.quant.execution.spi.VerifiedNativeCloseAllocations.class);
        var scope=new org.dromara.quant.execution.spi.VerifiedNativeCloseAllocations.Scope(9L,4L,7L,"FRAXUSDT","LONG",301L,"cycle",
            position.getPositionQty(),position.getOpenedAt(),"independent-close");
        when(nativeChild.replay(scope)).thenReturn(new org.dromara.quant.execution.spi.VerifiedNativeCloseAllocations.Result(
            needsExactExchangeFill?0:1,needsExactExchangeFill?277646799L:null));
        org.springframework.test.util.ReflectionTestUtils.setField(coordinator,"nativeCloseAllocations",nativeChild);
        for(int i=0;i<2;i++)org.springframework.test.util.ReflectionTestUtils.invokeMethod(coordinator,"settleCloseIfConfirmed",round,"LONG");
        verify(nativeChild).replay(scope);
        if(needsExactExchangeFill)verify(executionCapability).reconcileOrderFillsForRuntime(9L,"FRAXUSDT",277646799L);
        verifyNoMoreInteractions(executionCapability);verify(settlement,never()).settle(anyLong(),anyString());
        verifyNoInteractions(closeReservations);org.junit.jupiter.api.Assertions.assertEquals("UNKNOWN",old.getExecutionStatus());
        org.junit.jupiter.api.Assertions.assertEquals("EXIT_PENDING",position.getStatus());
    }

    @Test
    void exactWakeChecksNativeCloseBeforeRetryingProtectionWhenFirstProfitPending() {
        var exact = round("OPEN", "OPEN", "CLOSED");
        exact.setLongPositionId(31L);
        when(rounds.findById(exact.getId())).thenReturn(exact);
        when(protection.ensureHardStop(exact.getId(), "LONG"))
            .thenThrow(new org.dromara.quant.protection.ProtectionExecutionPendingException()).thenReturn(true);
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        coordinator.onProtectionRefreshRequested(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, exact.getId(), "LONG"));
        coordinator.retryPendingFillWakes();
        verify(protectionCloseRecovery).reconcile(7L, exact.getId(), "LONG");
        verify(protection, times(2)).ensureHardStop(exact.getId(), "LONG");
        verifyNoInteractions(closeReservations);
    }

    @Test
    void exactWakeOnUnsettledReductionReconcilesOnlySameLegAndRateLimitsAttempts() {
        var exact = round("OPEN", "OPEN", "CLOSED");
        exact.setCredentialId(9L); exact.setSymbol("BTCUSDT"); exact.setLongPositionId(31L);
        when(rounds.findById(exact.getId())).thenReturn(exact);
        var pending = new DualHedgeProtectionPositionResolver.UnsettledReductionException(11L, "LONG", 9L, 31L, "BTCUSDT", "cycle-1");
        when(protection.ensureHardStop(exact.getId(), "LONG")).thenThrow(pending, pending).thenReturn(true);
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        coordinator.onProtectionRefreshRequested(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, exact.getId(), "LONG"));
        coordinator.retryPendingFillWakes();
        coordinator.retryPendingFillWakes();
        verify(protectionCloseRecovery, times(1)).reconcile(7L, exact.getId(), "LONG");
        verify(protectionCloseRecovery, never()).reconcile(anyLong());
        verify(protectionCloseRecovery, never()).reconcile(anyLong(), anyLong(), eq("SHORT"));
        verify(protection, times(3)).ensureHardStop(exact.getId(), "LONG");
        verifyNoInteractions(closeReservations);
    }

    @Test
    void ladderWakeQueuesExactRoundAndUsesNormalProtectionRetryUntilConfirmed() {
        var exact = round("OPEN", "OPEN", "CLOSED");
        exact.setLongPositionId(31L);
        when(rounds.findById(exact.getId())).thenReturn(exact);
        when(protection.ensureHardStop(exact.getId(), "LONG")).thenReturn(false, true);
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        coordinator.onProtectionRefreshRequested(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, exact.getId()));
        verifyNoInteractions(protection);
        coordinator.retryPendingFillWakes();
        coordinator.retryPendingFillWakes();
        coordinator.retryPendingFillWakes();
        verify(protection, times(2)).ensureHardStop(exact.getId(), "LONG");
        verify(rounds, never()).findUnfinishedByInstance(anyLong());
        verifyNoInteractions(closeReservations);
    }

    @Test
    void onlyCommittedReleaseOfAnOccupiedProtectionScopeRequeuesItsExactRound() {
        var exact = round("OPEN", "OPEN", "CLOSED");
        exact.setLongPositionId(91L);
        exact.setCredentialId(8L);
        when(rounds.findById(exact.getId())).thenReturn(exact);
        when(protection.ensureHardStop(exact.getId(), "LONG")).thenThrow(new org.dromara.quant.execution.LiveOrderDispatcher.DispatchBlockedException(
            org.dromara.quant.execution.LiveOrderDispatcher.DispatchFailureReason.DISPATCH_SLOT_OCCUPIED, "occupied")).thenReturn(true);
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        coordinator.onProtectionRefreshRequested(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L,exact.getId()));
        coordinator.retryPendingFillWakes();
        // Simulate expiry of the fast wake independently of wall-clock sleeping.
        ((java.util.Map<?,?>) org.springframework.test.util.ReflectionTestUtils.getField(coordinator,"pendingFillWakes")).clear();
        coordinator.onProtectionSlotReleased(new org.dromara.quant.execution.LiveOrderDispatcher.SlotReleased(-1L,exact.getSymbol()));
        coordinator.retryPendingFillWakes();
        verify(protection,times(1)).ensureHardStop(exact.getId(),"LONG");
        coordinator.onProtectionSlotReleased(new org.dromara.quant.execution.LiveOrderDispatcher.SlotReleased(exact.getCredentialId(),exact.getSymbol()));
        coordinator.retryPendingFillWakes();
        verify(protection,times(2)).ensureHardStop(exact.getId(),"LONG");
    }

    @Test
    void committedCloseReservationDispatchesAndSettlesOnlyItsRoundWithoutPeriodicScan() {
        var exact = round("CLOSING", "CLOSING", "CLOSED");
        when(rounds.findById(exact.getId())).thenReturn(exact);
        when(closeReservations.claimReservedCloses(7L, exact.getId())).thenReturn(List.of());
        when(closeReservations.dispatch(anyList())).thenReturn(true);
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());

        coordinator.onHedgeCloseReserved(new QuantStrategyHedgeCloseService.HedgeCloseReserved(7L, exact.getId()));

        var ordered = inOrder(closeReservations, protectionCloseRecovery, settlement);
        ordered.verify(closeReservations).claimReservedCloses(7L, exact.getId());
        ordered.verify(closeReservations).dispatch(List.of());
        ordered.verify(protectionCloseRecovery).reconcile(7L, exact.getId());
        ordered.verify(settlement).settle(exact.getId(), "LONG");
        verify(settlement, never()).settle(exact.getId(), "SHORT");
        verify(rounds, never()).findUnfinishedByInstance(anyLong());
        verify(closeReservations, never()).claimReservedCloses(anyLong());

        coordinator.retryPendingFillWakes();
        verify(closeReservations, times(2)).claimReservedCloses(7L, exact.getId());
    }

    @Test
    void releasedUnsentCloseKeepsAnExactLegWakeWithBackoff() {
        var exact = round("CLOSING", "CLOSING", "CLOSED");
        var record = new org.dromara.quant.execution.domain.QuantExecutionRecord();
        record.setExecutionStatus("RESERVED"); record.setClaimToken("owner");
        var claim = new DualHedgeCloseReservationConsumer.ClaimedClose(record, "LONG", "owner", java.math.BigDecimal.ONE, true, exact.getId());
        when(rounds.findById(exact.getId())).thenReturn(exact);
        when(closeReservations.claimReservedCloses(7L, exact.getId())).thenReturn(List.of(claim));
        when(closeReservations.dispatch(List.of(claim))).thenAnswer(call -> { record.setClaimToken(null); return false; });
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        coordinator.onHedgeCloseReserved(new QuantStrategyHedgeCloseService.HedgeCloseReserved(7L, exact.getId()));
        var wakes = (java.util.Map<?,?>) org.springframework.test.util.ReflectionTestUtils.getField(coordinator, "pendingFillWakes");
        var wake = wakes.get(7L);
        org.junit.jupiter.api.Assertions.assertNotNull(wake);
        org.junit.jupiter.api.Assertions.assertEquals("LONG", org.springframework.test.util.ReflectionTestUtils.invokeMethod(wake, "preferredLeg"));
        org.junit.jupiter.api.Assertions.assertTrue((Long) org.springframework.test.util.ReflectionTestUtils.invokeMethod(wake, "retryAfterNanos") > 0L);
        coordinator.retryPendingFillWakes();
        verify(closeReservations, times(1)).claimReservedCloses(7L, exact.getId());
    }

    @Test
    void closeWakeImmediatelyReconcilesTheAcceptedFilledOrderBeforeSettlement() {
        var exact = round("CLOSING", "CLOSING", "CLOSED");
        exact.setCredentialId(9L);
        var state = new QuantStrategyPositionState();
        state.setPendingIdempotencyKey("close");
        state.setPendingAction("CLOSE");
        var execution = new org.dromara.quant.execution.domain.QuantExecutionRecord();
        execution.setOperationType("CLOSE");
        execution.setExecutionStatus("CONFIRMED");
        execution.setExchangeOrderStatus("FILLED");
        execution.setExchangeOrderId(987L);
        var order = new QuantOrder();
        order.setExecutedQuantity(java.math.BigDecimal.ONE);
        when(positions.findByInstance(7L, "LONG")).thenReturn(state);
        when(executions.find(9L, "close")).thenReturn(execution);
        when(orders.selectOne(any())).thenReturn(order);
        when(rounds.findById(exact.getId())).thenReturn(exact);
        when(closeReservations.claimReservedCloses(7L, exact.getId())).thenReturn(List.of());
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());

        coordinator.onHedgeCloseReserved(new QuantStrategyHedgeCloseService.HedgeCloseReserved(7L, exact.getId()));

        var ordered = inOrder(closeReservations, executionCapability, settlement);
        ordered.verify(closeReservations).dispatch(List.of());
        ordered.verify(executionCapability).reconcileOrderFillsForRuntime(9L, exact.getSymbol(), 987L);
        ordered.verify(settlement).settleAfterExactOrderFillReconciliation(exact.getId(), "LONG");
        verify(rounds, never()).findUnfinishedByInstance(anyLong());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void blockedAttributionOnlyRefetchesProvenPriorChildAndDoesNotRefetchTheSettledOrder(boolean proven) {
        var exact = round("CLOSING", "CLOSED", "CLOSING");
        exact.setCredentialId(9L);
        exact.setSymbol("VVVUSDT");
        var state = new QuantStrategyPositionState();
        state.setPositionCycleKey("vvv-current-cycle");
        state.setPendingIdempotencyKey("close");
        state.setPendingAction("CLOSE");
        var execution = new org.dromara.quant.execution.domain.QuantExecutionRecord();
        execution.setOperationType("CLOSE");
        execution.setExecutionStatus("CONFIRMED");
        execution.setExchangeOrderStatus("FILLED");
        execution.setExchangeOrderId(804574542L);
        var order = new QuantOrder();
        order.setStatus("FILLED");
        order.setExecutedQuantity(new java.math.BigDecimal("123.66"));
        when(positions.findByInstance(7L, "SHORT")).thenReturn(state);
        when(executions.find(9L, "close")).thenReturn(execution);
        when(orders.selectOne(any())).thenReturn(order);
        when(rounds.findById(exact.getId())).thenReturn(exact);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(exact));
        var missing = new QuantStrategyHedgeCloseFactVerifier.PendingHedgeAttributionException(
            "vvv-current-cycle", 804574542L, proven ? 804574319L : null, 1, 804574319L, 123L, "WAITING_ORDER");
        var check = when(settlement.settleAfterExactOrderFillReconciliation(exact.getId(), "SHORT"));
        if (proven) {
            check.thenThrow(missing).thenReturn(null);
        } else {
            check.thenThrow(missing);
        }

        coordinator.reconcileManagedPositions(7L);
        coordinator.reconcileManagedPositions(7L);

        verify(executionCapability, times(1)).reconcileOrderFillsForRuntime(9L, "VVVUSDT", 804574542L);
        verify(executionCapability, times(proven ? 1 : 0)).reconcileOrderFillsForRuntime(9L, "VVVUSDT", 804574319L);
        verify(settlement, times(2)).settleAfterExactOrderFillReconciliation(exact.getId(), "SHORT");
    }

    @Test
    void closeWakeIgnoresAnotherInstancesRound() {
        var exact = round("CLOSING", "CLOSING", "CLOSED");
        when(rounds.findById(exact.getId())).thenReturn(exact);
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());

        coordinator.onHedgeCloseReserved(new QuantStrategyHedgeCloseService.HedgeCloseReserved(999L, exact.getId()));

        verifyNoInteractions(closeReservations, protectionCloseRecovery, settlement);
    }

    @Test
    void closeWakeListenerIsAfterCommitOnly() throws Exception {
        var listener = DualHedgeRuntimeRecoveryCoordinator.class
            .getMethod("onHedgeCloseReserved", QuantStrategyHedgeCloseService.HedgeCloseReserved.class)
            .getAnnotation(org.springframework.transaction.event.TransactionalEventListener.class);
        org.junit.jupiter.api.Assertions.assertEquals(
            org.springframework.transaction.event.TransactionPhase.AFTER_COMMIT, listener.phase());
        org.junit.jupiter.api.Assertions.assertFalse(listener.fallbackExecution());
    }

    @Test
    void filledOpenWakeRechecksOnlyTheExactOpeningRound() {
        var target = round("OPENING", "ACCEPTED", "ACCEPTED");
        target.setCredentialId(9L);
        target.setLongIdempotencyKey("long-entry");
        target.setShortIdempotencyKey("short-entry");
        target.setLongOrderId(91L);
        target.setShortOrderId(92L);
        when(rounds.findById(target.getId())).thenReturn(target);
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());

        coordinator.onFilledHedgeOpen(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(target.getInstanceId(), target.getId()));

        verify(executionCapability).recheckFilledHedgeOpenForRuntime(target.getCredentialId(), target.getInstanceId(),
            target.getSymbol(), "LONG", "long-entry", 91L);
        verify(executionCapability).recheckFilledHedgeOpenForRuntime(target.getCredentialId(), target.getInstanceId(),
            target.getSymbol(), "SHORT", "short-entry", 92L);
        verify(rounds, never()).findUnfinishedByInstance(anyLong());
        verifyNoInteractions(closeReservations);
    }

    @Test
    void exactFillWakeReusesVerifiedOrderForTradesButStillVerifiesPositionAndOwnership() {
        var target = round("OPENING", "ACCEPTED", "CLOSED");
        target.setCredentialId(9L); target.setLongIdempotencyKey("long-entry"); target.setLongOrderId(91L);
        when(rounds.findById(11L)).thenReturn(target);
        when(executions.find(9L,"long-entry")).thenReturn(recoveredExecution(91L));
        var exact = new org.dromara.quant.exchange.ExchangeGateway.OrderSnapshot("BTCUSDT",91L,"long-entry","BUY","MARKET","FILLED",
            java.math.BigDecimal.ZERO,java.math.BigDecimal.ONE,java.math.BigDecimal.ONE,java.time.Instant.now(),java.math.BigDecimal.TEN,
            "LONG",false,java.time.Instant.now().minusSeconds(1),false);
        when(executionCapability.recheckFilledHedgeOpenForRuntime(9L,7L,"BTCUSDT","LONG","long-entry",91L)).thenReturn(exact);
        when(executionCapability.reconcilePositionsForOpenRecovery(9L)).thenReturn(List.of());
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        coordinator.onFilledHedgeOpen(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L,11L,true,"LONG"));
        var seq = inOrder(executionCapability,recovery);
        seq.verify(executionCapability).recheckFilledHedgeOpenForRuntime(9L,7L,"BTCUSDT","LONG","long-entry",91L);
        seq.verify(executionCapability).reconcileOrderFillsForRuntime(9L,"BTCUSDT",91L,exact);
        seq.verify(executionCapability).reconcilePositionsForOpenRecovery(9L);
        seq.verify(recovery).recoverConfirmedOpenLegAfterFlatSnapshot(11L,"LONG",List.of());
        seq.verify(recovery).recoverConfirmedOpenLeg(11L,"LONG");
        verify(executionCapability,never()).reconcileOrderFillsForRuntime(9L,"BTCUSDT",91L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"LONG,CLOSED", "SHORT,FAILED"})
    void isolatedFilledLegUsesExactPreparedTradeAndPositionReadWithoutWaitingForTerminalSibling(String leg, String siblingStatus) {
        boolean isLong = "LONG".equals(leg);
        var target = round("DEGRADED", isLong ? "ACCEPTED" : siblingStatus, isLong ? siblingStatus : "ACCEPTED");
        target.setCredentialId(9L);
        String key = isLong ? "long-entry" : "short-entry";
        Long orderId = isLong ? 91L : 92L;
        if (isLong) { target.setLongIdempotencyKey(key); target.setLongOrderId(orderId); }
        else { target.setShortIdempotencyKey(key); target.setShortOrderId(orderId); }
        when(rounds.findById(11L)).thenReturn(target);
        when(executions.find(9L,key)).thenReturn(recoveredExecution(orderId));
        var proof = mock(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.PreparedHedgeOpen.class);
        when(executionCapability.prepareHedgeOpenForRuntime(9L,7L,"BTCUSDT",leg,key,orderId)).thenReturn(proof);
        when(executionCapability.commitHedgeOpenForRuntime(proof,9L,7L,"BTCUSDT",leg,key,orderId)).thenReturn(1);
        var snapshot = new org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot("BTCUSDT",leg,
            isLong ? java.math.BigDecimal.ONE : java.math.BigDecimal.ONE.negate(),java.math.BigDecimal.TEN,java.math.BigDecimal.TEN,
            java.math.BigDecimal.ZERO,null,null,10,null,null);
        when(executionCapability.tryCommitPreparedHedgeOpenPositions(eq(proof),eq(9L),eq(7L),eq("BTCUSDT"),eq(leg),eq(key),eq(orderId),any()))
            .thenReturn(List.of(snapshot));
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        coordinator.onFilledHedgeOpen(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L,11L,true,leg));
        verify(executionCapability).prepareHedgeOpenForRuntime(9L,7L,"BTCUSDT",leg,key,orderId);
        verify(executionCapability,never()).prepareHedgeOpenForRuntime(anyLong(),anyLong(),anyString(),eq(isLong ? "SHORT" : "LONG"),anyString(),anyLong());
        verify(executionCapability).commitHedgeOpenForRuntime(proof,9L,7L,"BTCUSDT",leg,key,orderId);
        verify(executionCapability,never()).recheckFilledHedgeOpenForRuntime(anyLong(),anyLong(),anyString(),eq(leg),anyString(),anyLong());
        verify(executionCapability,never()).reconcilePositionsForOpenRecovery(9L);
        verify(recovery).recoverConfirmedOpenLegAfterFlatSnapshot(11L,leg,List.of(snapshot));
        verify(recovery).recoverConfirmedOpenLeg(11L,leg);
    }

    @Test
    void shortFillWakeRechecksShortBeforeLong() {
        var target = round("OPENING", "ACCEPTED", "ACCEPTED");
        target.setCredentialId(9L);
        target.setLongIdempotencyKey("long-entry");
        target.setShortIdempotencyKey("short-entry");
        target.setLongOrderId(91L);
        target.setShortOrderId(92L);
        when(rounds.findById(target.getId())).thenReturn(target);
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        coordinator.onFilledHedgeOpen(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(target.getInstanceId(), target.getId(), true, "SHORT"));
        var order = inOrder(executionCapability);
        order.verify(executionCapability).recheckFilledHedgeOpenForRuntime(9L, target.getInstanceId(), target.getSymbol(), "SHORT", "short-entry", 92L);
        order.verify(executionCapability).recheckFilledHedgeOpenForRuntime(9L, target.getInstanceId(), target.getSymbol(), "LONG", "long-entry", 91L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,true","true,false","false,true","false,false"})
    void fasterShortProofGetsHardStopWhilePreferredLongReadStillBlocked(boolean staggered, boolean overlappedPosition) throws InterruptedException {
        var initial = round("OPENING", "ACCEPTED", "ACCEPTED");
        var bothAccepted = round("OPENING", "ACCEPTED", "ACCEPTED");
        var shortLinked = round("DEGRADED", "ACCEPTED", "OPEN");
        var bothLinked = round("OPEN", "OPEN", "OPEN");
        for (var candidate : List.of(initial, bothAccepted, shortLinked, bothLinked)) {
            candidate.setCredentialId(9L); candidate.setLongIdempotencyKey("long-entry"); candidate.setShortIdempotencyKey("short-entry");
            candidate.setLongOrderId(91L); candidate.setShortOrderId(92L);
        }
        if (staggered) initial.setShortOrderId(null);
        var current = new java.util.concurrent.atomic.AtomicReference<>(initial);
        when(rounds.findById(11L)).thenAnswer(ignored -> current.get());
        var longProof = mock(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.PreparedHedgeOpen.class);
        var shortProof = mock(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.PreparedHedgeOpen.class);
        var longStarted = new java.util.concurrent.CountDownLatch(1);
        var shortProtected = new java.util.concurrent.CountDownLatch(1);
        var caller = Thread.currentThread();
        when(executionCapability.prepareHedgeOpenForRuntime(9L,7L,"BTCUSDT","LONG","long-entry",91L)).thenAnswer(ignored -> {
            org.junit.jupiter.api.Assertions.assertNotEquals(caller, Thread.currentThread());
            longStarted.countDown();
            org.junit.jupiter.api.Assertions.assertTrue(shortProtected.await(3, java.util.concurrent.TimeUnit.SECONDS), "short protection must not await long evidence");
            return longProof;
        });
        when(executionCapability.prepareHedgeOpenForRuntime(9L,7L,"BTCUSDT","SHORT","short-entry",92L)).thenAnswer(ignored -> {
            org.junit.jupiter.api.Assertions.assertTrue(longStarted.await(3, java.util.concurrent.TimeUnit.SECONDS));
            return shortProof;
        });
        when(executionCapability.commitHedgeOpenForRuntime(eq(shortProof),eq(9L),eq(7L),eq("BTCUSDT"),eq("SHORT"),eq("short-entry"),eq(92L))).thenAnswer(ignored -> {
            org.junit.jupiter.api.Assertions.assertEquals(caller,Thread.currentThread());
            return 1;
        });
        when(executionCapability.commitHedgeOpenForRuntime(eq(longProof),eq(9L),eq(7L),eq("BTCUSDT"),eq("LONG"),eq("long-entry"),eq(91L))).thenAnswer(ignored -> {
            org.junit.jupiter.api.Assertions.assertEquals(caller,Thread.currentThread());
            org.junit.jupiter.api.Assertions.assertEquals(0,shortProtected.getCount());
            return 1;
        });
        when(executions.find(9L,"long-entry")).thenReturn(recoveredExecution(91L));
        when(executions.find(9L,"short-entry")).thenReturn(recoveredExecution(92L));
        when(executionCapability.reconcilePositionsForOpenRecovery(9L)).thenReturn(List.of());
        if (overlappedPosition) {
            var shortSnapshot = new org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot("BTCUSDT","SHORT",
                java.math.BigDecimal.ONE.negate(),java.math.BigDecimal.TEN,java.math.BigDecimal.TEN,
                java.math.BigDecimal.ZERO,null,null,10,null,null);
            when(executionCapability.tryCommitPreparedHedgeOpenPositions(eq(shortProof),eq(9L),eq(7L),eq("BTCUSDT"),eq("SHORT"),
                eq("short-entry"),eq(92L),any())).thenReturn(List.of(shortSnapshot));
        }
        doAnswer(ignored -> { current.set(shortLinked); return null; }).when(recovery).recoverConfirmedOpenLeg(11L,"SHORT");
        doAnswer(ignored -> { current.set(bothLinked); return null; }).when(recovery).recoverConfirmedOpenLeg(11L,"LONG");
        when(protection.ensureEntryHardStopOnly(11L,"SHORT")).thenAnswer(ignored -> { shortProtected.countDown(); return true; });
        when(protection.ensureHardStop(11L,"SHORT")).thenReturn(true);
        when(protection.ensureHardStop(11L,"LONG")).thenReturn(true);
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        Thread secondReceipt = staggered ? Thread.startVirtualThread(() -> {
            try {
                if (!longStarted.await(3, java.util.concurrent.TimeUnit.SECONDS)) return;
                current.set(bothAccepted);
                coordinator.onFilledHedgeOpen(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L,11L,true,"SHORT"));
            } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
        }) : null;
        coordinator.onFilledHedgeOpen(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L,11L,true,"LONG"));
        if (secondReceipt != null) secondReceipt.join(3000);
        var ordered = inOrder(executionCapability,recovery,protection);
        ordered.verify(executionCapability).commitHedgeOpenForRuntime(shortProof,9L,7L,"BTCUSDT","SHORT","short-entry",92L);
        ordered.verify(recovery).recoverConfirmedOpenLeg(11L,"SHORT");
        ordered.verify(protection).ensureEntryHardStopOnly(11L,"SHORT");
        ordered.verify(executionCapability).commitHedgeOpenForRuntime(longProof,9L,7L,"BTCUSDT","LONG","long-entry",91L);
        ordered.verify(recovery).recoverConfirmedOpenLeg(11L,"LONG");
        verify(executionCapability,never()).reconcileOrderFillsForRuntime(anyLong(),anyString(),anyLong());
        verify(executionCapability,never()).reconcileOrderFillsForRuntime(anyLong(),anyString(),anyLong(),any());
        verify(executionCapability,times(overlappedPosition ? 1 : 2)).reconcilePositionsForOpenRecovery(9L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"TESTNET,true,false", "TESTNET,false,false", "LIVE,false,false", "TESTNET,true,true", "TESTNET,false,true"})
    void lateSiblingReadStartsDuringFirstNativeStopWithoutMovingCommits(String mode, boolean usableProof, boolean wakeAfterLink) throws InterruptedException {
        var initial = round("OPENING", "ACCEPTED", "DISPATCHING");
        var linked = round("DEGRADED", "OPEN", "ACCEPTED");
        var both = round("OPEN", "OPEN", "OPEN");
        for (var r : List.of(initial, linked, both)) {
            r.setCredentialId(9L); r.setLongIdempotencyKey("long-entry"); r.setShortIdempotencyKey("short-entry");
            r.setLongOrderId(91L); r.setShortOrderId(92L);
        }
        initial.setShortOrderId(null);
        var current = new java.util.concurrent.atomic.AtomicReference<>(initial);
        if (wakeAfterLink) {
            linked.setShortOrderId(null);
            var ready = round("DEGRADED", "OPEN", "ACCEPTED");
            ready.setCredentialId(9L); ready.setLongIdempotencyKey("long-entry"); ready.setShortIdempotencyKey("short-entry");
            ready.setLongOrderId(91L); ready.setShortOrderId(92L);
            org.springframework.context.ApplicationEventPublisher publisher = event -> {
                if (event instanceof DualHedgeRuntimeRecoveryCoordinator.PositionLinked e && "LONG".equals(e.legKey())) {
                    current.set(ready);
                    coordinator.onFilledHedgeOpen(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L,11L,true,"SHORT"));
                }
            };
            org.springframework.test.util.ReflectionTestUtils.setField(coordinator,"positionEvents",publisher);
        }
        when(rounds.findById(11L)).thenAnswer(ignored -> current.get());
        when(executionCapability.requireRuntimeCredential(9L)).thenReturn(
            new org.dromara.quant.execution.spi.RuntimeCredentialSnapshot(9L,mode,"0",1L));
        var longProof = mock(StrategyRuntimeExecutionCapability.PreparedHedgeOpen.class);
        var shortProof = mock(StrategyRuntimeExecutionCapability.PreparedHedgeOpen.class);
        var shortReadStarted = new java.util.concurrent.CountDownLatch(1);
        var firstProtected = new java.util.concurrent.CountDownLatch(1);
        Thread caller = Thread.currentThread();
        when(executionCapability.prepareHedgeOpenForRuntime(9L,7L,"BTCUSDT","LONG","long-entry",91L)).thenReturn(longProof);
        when(executionCapability.prepareHedgeOpenForRuntime(9L,7L,"BTCUSDT","SHORT","short-entry",92L)).thenAnswer(ignored -> {
            org.junit.jupiter.api.Assertions.assertNotEquals(caller,Thread.currentThread());
            shortReadStarted.countDown();
            org.junit.jupiter.api.Assertions.assertTrue(firstProtected.await(3,java.util.concurrent.TimeUnit.SECONDS));
            return usableProof ? shortProof : null;
        });
        when(executionCapability.commitHedgeOpenForRuntime(longProof,9L,7L,"BTCUSDT","LONG","long-entry",91L)).thenReturn(1);
        when(executionCapability.commitHedgeOpenForRuntime(shortProof,9L,7L,"BTCUSDT","SHORT","short-entry",92L)).thenAnswer(ignored -> {
            org.junit.jupiter.api.Assertions.assertEquals(caller,Thread.currentThread());
            org.junit.jupiter.api.Assertions.assertEquals(0,firstProtected.getCount());
            return 1;
        });
        when(executions.find(9L,"long-entry")).thenReturn(recoveredExecution(91L));
        when(executions.find(9L,"short-entry")).thenReturn(recoveredExecution(92L));
        when(executionCapability.reconcilePositionsForOpenRecovery(9L)).thenReturn(List.of());
        doAnswer(ignored -> {current.set(linked);return null;}).when(recovery).recoverConfirmedOpenLeg(11L,"LONG");
        doAnswer(ignored -> {current.set(both);return null;}).when(recovery).recoverConfirmedOpenLeg(11L,"SHORT");
        when(protection.ensureEntryHardStopOnly(11L,"LONG")).thenAnswer(ignored -> {
            try {
                if ("TESTNET".equals(mode)) {
                    org.junit.jupiter.api.Assertions.assertTrue(shortReadStarted.await(3,java.util.concurrent.TimeUnit.SECONDS),
                        "late sibling proof must overlap first hard stop");
                } else {
                    org.junit.jupiter.api.Assertions.assertEquals(1,shortReadStarted.getCount());
                }
                return true;
            } finally { firstProtected.countDown(); }
        });
        when(protection.ensureHardStop(11L,"LONG")).thenReturn(true);
        when(protection.ensureHardStop(11L,"SHORT")).thenReturn(true);
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        coordinator.onFilledHedgeOpen(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L,11L,true,"LONG"));
        var ordered=inOrder(executionCapability,recovery,protection);
        ordered.verify(executionCapability).commitHedgeOpenForRuntime(longProof,9L,7L,"BTCUSDT","LONG","long-entry",91L);
        ordered.verify(recovery).recoverConfirmedOpenLeg(11L,"LONG");
        ordered.verify(protection).ensureEntryHardStopOnly(11L,"LONG");
        if (usableProof) {
            ordered.verify(executionCapability).commitHedgeOpenForRuntime(shortProof,9L,7L,"BTCUSDT","SHORT","short-entry",92L);
            verify(executionCapability,never()).recheckFilledHedgeOpenForRuntime(9L,7L,"BTCUSDT","SHORT","short-entry",92L);
        } else {
            ordered.verify(executionCapability).recheckFilledHedgeOpenForRuntime(9L,7L,"BTCUSDT","SHORT","short-entry",92L);
        }
        ordered.verify(recovery).recoverConfirmedOpenLeg(11L,"SHORT");
        verify(executionCapability,times("TESTNET".equals(mode)?1:0)).prepareHedgeOpenForRuntime(9L,7L,"BTCUSDT","SHORT","short-entry",92L);
    }

    @Test
    void newerOppositeLegProtectionWakeSurvivesInFlightRecoveryAndChecksBothLegs() {
        var target = round("OPEN", "OPEN", "OPEN");
        target.setCredentialId(9L);
        when(rounds.findById(target.getId())).thenReturn(target);
        when(protection.ensureHardStop(target.getId(), "LONG")).thenReturn(true);
        when(protection.ensureHardStop(target.getId(), "SHORT")).thenReturn(true);
        List<Runnable> queued = new java.util.ArrayList<>();
        coordinator.setFillReconciliationExecutor(queued::add);
        coordinator.onProtectionRefreshRequested(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, 11L, "LONG"));
        coordinator.onProtectionRefreshRequested(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(7L, 11L, "SHORT"));
        org.junit.jupiter.api.Assertions.assertEquals(1, queued.size());
        verifyNoInteractions(protection); // caller only enqueues
        var order = inOrder(protection);
        queued.removeFirst().run();
        order.verify(protection).ensureHardStop(11L, "LONG");
        order.verify(protection).ensureHardStop(11L, "SHORT");
        // The newer exact wake is queued by the worker releasing ownership, before any timer tick.
        org.junit.jupiter.api.Assertions.assertEquals(1, queued.size());
        queued.removeFirst().run();
        order.verify(protection).ensureHardStop(11L, "SHORT");
        order.verify(protection).ensureHardStop(11L, "LONG");
        coordinator.retryPendingFillWakes();
        org.junit.jupiter.api.Assertions.assertTrue(queued.isEmpty());
        verifyNoInteractions(closeReservations);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void exactLegWakeSurvivesTheFifteenSecondWindowInsteadOfWaitingForPeriodicRecovery() throws Exception {
        var target = round("OPEN", "OPEN", "CLOSED");
        target.setCredentialId(9L);
        when(rounds.findById(11L)).thenReturn(target);
        when(protection.ensureHardStop(11L, "LONG")).thenReturn(false, true);
        List<Runnable> queued = new java.util.ArrayList<>();
        coordinator.setFillReconciliationExecutor(queued::add);
        coordinator.onFilledHedgeOpen(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L, 11L, true, "LONG"));
        queued.removeFirst().run();
        var wakes = (java.util.Map) org.springframework.test.util.ReflectionTestUtils.getField(coordinator, "pendingFillWakes");
        var wake = wakes.get(7L);
        var ctor = wake.getClass().getDeclaredConstructor(Long.class, long.class, boolean.class, String.class, long.class);
        ctor.setAccessible(true);
        wakes.put(7L, ctor.newInstance(11L, System.nanoTime() - java.util.concurrent.TimeUnit.SECONDS.toNanos(16), false, "LONG", 0L));
        coordinator.retryPendingFillWakes();
        org.junit.jupiter.api.Assertions.assertEquals(1, queued.size());
        queued.removeFirst().run();
        coordinator.retryPendingFillWakes();
        org.junit.jupiter.api.Assertions.assertTrue(queued.isEmpty());
        verify(protection, times(2)).ensureHardStop(11L, "LONG");
        verify(rounds, never()).findUnfinishedByInstance(anyLong());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    @SuppressWarnings({"unchecked", "rawtypes"})
    void agedCommittedCloseWakeKeepsBoundedExactRetryButGenericWakeExpires(boolean dispatchClose) throws Exception {
        var target = round("CLOSING", "CLOSING", "CLOSED");
        when(rounds.findById(11L)).thenReturn(target);
        when(closeReservations.claimReservedCloses(7L, 11L)).thenReturn(List.of());
        when(closeReservations.dispatch(anyList())).thenReturn(true);
        List<Runnable> queued = new java.util.ArrayList<>();
        coordinator.setFillReconciliationExecutor(queued::add);
        coordinator.onHedgeCloseReserved(new QuantStrategyHedgeCloseService.HedgeCloseReserved(7L, 11L));
        queued.removeFirst().run();
        var wakes = (java.util.Map) org.springframework.test.util.ReflectionTestUtils.getField(coordinator, "pendingFillWakes");
        var wake = wakes.get(7L);
        org.junit.jupiter.api.Assertions.assertNotNull(wake);
        var ctor = wake.getClass().getDeclaredConstructor(Long.class, long.class, boolean.class, String.class, long.class);
        ctor.setAccessible(true);
        long aged = System.nanoTime() - java.util.concurrent.TimeUnit.SECONDS.toNanos(16);
        wakes.put(7L, ctor.newInstance(11L, aged, dispatchClose, null, 0L));
        coordinator.retryPendingFillWakes();
        if (dispatchClose) {
            org.junit.jupiter.api.Assertions.assertEquals(1, queued.size());
            queued.removeFirst().run();
            var retained = wakes.get(7L);
            org.junit.jupiter.api.Assertions.assertNotNull(retained);
            org.junit.jupiter.api.Assertions.assertTrue((Long) org.springframework.test.util.ReflectionTestUtils.invokeMethod(retained, "retryAfterNanos") > System.nanoTime());
            coordinator.retryPendingFillWakes();
            org.junit.jupiter.api.Assertions.assertTrue(queued.isEmpty());
            when(rounds.findById(11L)).thenReturn(round("CLOSED", "CLOSED", "CLOSED"));
            wakes.put(7L, ctor.newInstance(11L, aged, true, null, 0L));
            coordinator.retryPendingFillWakes();
            queued.removeFirst().run();
            org.junit.jupiter.api.Assertions.assertFalse(wakes.containsKey(7L));
        } else {
            org.junit.jupiter.api.Assertions.assertTrue(queued.isEmpty());
            org.junit.jupiter.api.Assertions.assertFalse(wakes.containsKey(7L));
        }
        verify(closeReservations, times(dispatchClose ? 2 : 1)).claimReservedCloses(7L, 11L);
        verify(closeReservations, never()).claimReservedCloses(anyLong());
        verify(rounds, never()).findUnfinishedByInstance(anyLong());
    }

    @Test
    void unlinkedFilledSiblingIsRecheckedBeforeAlreadyLinkedPreferredLegProtection() {
        var target = round("DEGRADED", "ACCEPTED", "OPEN");
        target.setCredentialId(9L);
        target.setLongIdempotencyKey("long-entry"); target.setLongOrderId(91L);
        when(rounds.findById(11L)).thenReturn(target);
        when(protection.ensureHardStop(11L, "SHORT")).thenReturn(true);
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        coordinator.onFilledHedgeOpen(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L, 11L, true, "SHORT"));
        var seq = inOrder(executionCapability, protection);
        seq.verify(executionCapability).recheckFilledHedgeOpenForRuntime(9L, 7L, "BTCUSDT", "LONG", "long-entry", 91L);
        seq.verify(protection).ensureHardStop(11L, "SHORT");
    }

    @Test
    void busyProtectionExecutorKeepsExactFillWakeForNextTick() {
        var target = round("OPENING", "ACCEPTED", "ACCEPTED");
        target.setCredentialId(9L);
        target.setLongIdempotencyKey("long-entry");
        target.setLongOrderId(91L);
        when(rounds.findById(target.getId())).thenReturn(target);
        var executor = mock(org.springframework.core.task.TaskExecutor.class);
        doThrow(new org.springframework.core.task.TaskRejectedException("occupied"))
            .doAnswer(call -> { call.<Runnable>getArgument(0).run(); return null; })
            .when(executor).execute(any(Runnable.class));
        coordinator.setFillReconciliationExecutor(executor);

        coordinator.onFilledHedgeOpen(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(target.getInstanceId(), target.getId()));
        verifyNoInteractions(executionCapability);

        coordinator.retryPendingFillWakes();

        verify(executionCapability).recheckFilledHedgeOpenForRuntime(target.getCredentialId(), target.getInstanceId(),
            target.getSymbol(), "LONG", "long-entry", 91L);
        verify(rounds, never()).findUnfinishedByInstance(anyLong());
    }

    @Test
    void ladderWakeArrivingDuringPeriodicReconciliationIsSubmittedWithoutTimer() {
        var target = round("OPEN", "OPEN", "OPEN");
        target.setCredentialId(9L);
        when(rounds.findById(target.getId())).thenReturn(target);
        when(protection.ensureHardStop(target.getId(), "LONG")).thenReturn(true);
        when(protection.ensureHardStop(target.getId(), "SHORT")).thenReturn(true);
        List<Runnable> queued = new java.util.ArrayList<>();
        coordinator.setFillReconciliationExecutor(queued::add);
        when(rounds.findUnfinishedByInstance(target.getInstanceId())).thenAnswer(call -> {
            coordinator.onProtectionRefreshRequested(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(
                target.getInstanceId(), target.getId(), "SHORT"));
            return List.of();
        });
        coordinator.reconcileManagedPositions(target.getInstanceId());
        org.junit.jupiter.api.Assertions.assertEquals(1, queued.size());
        queued.removeFirst().run();
        var order = inOrder(protection);
        order.verify(protection).ensureHardStop(target.getId(), "SHORT");
        order.verify(protection).ensureHardStop(target.getId(), "LONG");
        org.junit.jupiter.api.Assertions.assertTrue(queued.isEmpty());
    }

    @Test
    void fillWakeArrivingDuringPeriodicReconciliationIsNotDropped() {
        var target = round("OPENING", "ACCEPTED", "ACCEPTED");
        target.setCredentialId(9L);
        target.setLongIdempotencyKey("long-entry");
        target.setLongOrderId(91L);
        when(rounds.findById(target.getId())).thenReturn(target);
        coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        when(rounds.findUnfinishedByInstance(target.getInstanceId())).thenAnswer(call -> {
            coordinator.onFilledHedgeOpen(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(target.getInstanceId(), target.getId()));
            return List.of();
        });

        coordinator.reconcileManagedPositions(target.getInstanceId());
        verifyNoInteractions(executionCapability);

        coordinator.retryPendingFillWakes();

        verify(executionCapability).recheckFilledHedgeOpenForRuntime(target.getCredentialId(), target.getInstanceId(),
            target.getSymbol(), "LONG", "long-entry", 91L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 1, 2})
    void backfillsOnlyTheUniqueExactSameCycleFraxCloseAndRateLimitsRetry(int candidateCount) {
        boolean unique = candidateCount == 1;
        var closeIntents = mock(org.dromara.quant.execution.StrategyOrderIntentMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(coordinator, "closeIntents", closeIntents);
        var frax = round("DEGRADED", "CLOSED", "OPEN");
        frax.setStrategyId(3L);
        frax.setCredentialId(9L);
        frax.setSymbol("FRAXUSDT");
        frax.setShortIdempotencyKey("frax-open");
        var qty = new java.math.BigDecimal("8891");
        var gap = new QuantStrategyHedgePositionLinkService.MissingCloseFill("cycle-frax", qty);
        when(closeIntents.findCloseOrderIdsByCycle(9L, "FRAXUSDT", 7L, "cycle-frax", "SHORT", "BUY", qty))
            .thenReturn(candidateCount == 0 ? List.of() : unique ? List.of(300L) : List.of(300L, 301L));

        if (unique) {
            var order = new QuantOrder();
            order.setExchangeOrderId(300L);
            order.setCredentialId(9L);
            order.setSymbol("FRAXUSDT");
            order.setStrategyId(3L);
            order.setStrategyInstanceId(7L);
            order.setSide("BUY");
            order.setPositionSide("SHORT");
            order.setExecutedQuantity(qty);
            when(orders.selectOne(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class))).thenReturn(order);
            when(executionCapability.reconcileOrderFillsForRuntime(9L, "FRAXUSDT", 300L)).thenReturn(2);
            when(executionCapability.reconcilePositionsForOpenRecovery(9L)).thenReturn(List.of());
        }

        org.junit.jupiter.api.Assertions.assertEquals(Boolean.valueOf(unique), org.springframework.test.util.ReflectionTestUtils.<Boolean>invokeMethod(coordinator,
            "reconcileMissingCloseEvidence", frax, "SHORT", gap));
        org.junit.jupiter.api.Assertions.assertFalse(org.springframework.test.util.ReflectionTestUtils.<Boolean>invokeMethod(coordinator,
            "reconcileMissingCloseEvidence", frax, "SHORT", gap));
        verify(closeIntents).findCloseOrderIdsByCycle(9L, "FRAXUSDT", 7L, "cycle-frax", "SHORT", "BUY", qty);
        if (!unique) {
            verifyNoInteractions(orders, executionCapability);
        }
        verify(executionCapability, times(unique ? 1 : 0)).reconcileOrderFillsForRuntime(9L, "FRAXUSDT", 300L);
        verify(executionCapability, times(unique ? 1 : 0)).reconcilePositionsForOpenRecovery(9L);
    }

    @Test
    void startupClearsAnOrphanedOpenPendingOnlyWhenItsExactExecutionIsFailedUnsent() {
        String key = "DHLd5249cee1eb9353fa3565178fa0ccb11";
        var pending = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        pending.setLegKey("LONG");
        pending.setDirection("LONG");
        pending.setStatus("OPEN_PENDING");
        pending.setPendingAction("OPEN");
        pending.setPendingIdempotencyKey(key);
        pending.setPendingClientOrderId(key);
        var closed = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        closed.setLegKey("LONG");
        closed.setDirection("LONG");
        closed.setStatus("CLOSED");
        closed.setPositionQty(java.math.BigDecimal.ZERO);
        var before = new DualHedgeRuntimeAdmissionFactsService.Inspection(
            7L, DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED,
            pending, null, List.of(), List.of());
        var after = new DualHedgeRuntimeAdmissionFactsService.Inspection(
            7L, DualHedgeRuntimeAdmissionFactsService.Classification.CLEAR,
            closed, null, List.of(), List.of());
        var failed = new org.dromara.quant.execution.domain.QuantExecutionRecord();
        failed.setId(21L);
        failed.setCredentialId(8L);
        failed.setStrategyId(9L);
        failed.setStrategyInstanceId(7L);
        failed.setSymbol("ENAUSDT");
        failed.setOperationType("OPEN");
        failed.setExecutionStatus("FAILED");
        failed.setIdempotencyKey(key);
        failed.setClientOrderId(key);
        failed.setTargetQuantity(new java.math.BigDecimal("60981"));

        when(admission.inspect(7L)).thenReturn(before, after);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of());
        when(executions.findByStrategyInstanceAndIdempotencyKey(7L, key)).thenReturn(failed);
        when(opening.clearFailedUnsentOpenPending(7L, "LONG", failed)).thenReturn(true);

        var result = coordinator.recoverBeforeAdmission(7L);

        org.junit.jupiter.api.Assertions.assertEquals(
            DualHedgeRuntimeAdmissionFactsService.Classification.CLEAR, result.classification());
        verify(opening).clearFailedUnsentOpenPending(7L, "LONG", failed);
        verifyNoInteractions(protection, settlement, recovery, closeReservations);
    }

    @Test
    void startupDoesNotClearAnOrphanedOpenPendingWhenExecutionIsUnknown() {
        String key = "unknown-open-key";
        var pending = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        pending.setLegKey("LONG");
        pending.setDirection("LONG");
        pending.setStatus("OPEN_PENDING");
        pending.setPendingAction("OPEN");
        pending.setPendingIdempotencyKey(key);
        pending.setPendingClientOrderId(key);
        var inspection = new DualHedgeRuntimeAdmissionFactsService.Inspection(
            7L, DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED,
            pending, null, List.of(), List.of());
        var unknown = new org.dromara.quant.execution.domain.QuantExecutionRecord();
        unknown.setStrategyInstanceId(7L);
        unknown.setOperationType("OPEN");
        unknown.setExecutionStatus("UNKNOWN");
        unknown.setIdempotencyKey(key);
        unknown.setClientOrderId(key);

        when(admission.inspect(7L)).thenReturn(inspection, inspection);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of());
        when(executions.findByStrategyInstanceAndIdempotencyKey(7L, key)).thenReturn(unknown);

        var result = coordinator.recoverBeforeAdmission(7L);

        org.junit.jupiter.api.Assertions.assertEquals(
            DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED, result.classification());
        verifyNoInteractions(opening);
    }

    @Test
    void exposesPersistedUnresolvedInstancesForRuntimeRestartDiscovery() {
        when(rounds.findUnresolvedInstanceIds()).thenReturn(java.util.Set.of(7L, 8L));

        org.junit.jupiter.api.Assertions.assertEquals(java.util.Set.of(7L, 8L),
            coordinator.unresolvedInstanceIds());

        verify(rounds).findUnresolvedInstanceIds();
        verifyNoMoreInteractions(rounds);
    }

    @Test
    void exposesUnresolvedRoundOwnershipByStrategyIdAfterInstanceDeletion() {
        when(rounds.hasUnresolvedRoundsForStrategy(20L)).thenReturn(true);

        org.junit.jupiter.api.Assertions.assertTrue(coordinator.hasUnresolvedRoundsForStrategy(20L));

        verify(rounds).hasUnresolvedRoundsForStrategy(20L);
        verifyNoMoreInteractions(rounds);
    }

    @Test
    void dispatchesStopTriggeredCloseReservationInTheSameReconciliationCycle() {
        QuantStrategyHedgeRound open = round("OPEN", "OPEN", "OPEN");
        QuantStrategyHedgeRound closing = round("CLOSING", "CLOSING", "OPEN");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(open));
        when(rounds.findById(11L)).thenReturn(open, closing);
        when(closeReservations.claimReservedCloses(7L)).thenReturn(List.of(), List.of());
        when(protection.ensureHardStop(11L, "LONG")).thenReturn(false);
        when(protection.ensureHardStop(11L, "SHORT")).thenReturn(true);

        coordinator.reconcileManagedPositions(7L);

        verify(closeReservations, times(2)).claimReservedCloses(7L);
        verify(closeReservations, times(2)).dispatch(anyList());
        verify(protection).ensureHardStop(11L, "LONG");
        verify(protection).ensureHardStop(11L, "SHORT");
    }

    @Test
    void degradedRoundProtectsOnlyTheRemainingOpenLeg() {
        QuantStrategyHedgeRound round = round("DEGRADED", "CLOSED", "OPEN");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(closeReservations.claimReservedCloses(7L)).thenReturn(List.of());

        coordinator.reconcileManagedPositions(7L);

        verify(closeReservations).claimReservedCloses(7L);
        verify(closeReservations).dispatch(anyList());
        verify(protection).ensureHardStop(11L, "SHORT");
        verify(protection, never()).ensureHardStop(11L, "LONG");
        verifyNoInteractions(settlement, executions, recovery, admission);
    }

    @Test
    void oneLegProtectionFailureDoesNotPreventTheOtherOpenLegFromBeingManaged() {
        QuantStrategyHedgeRound round = round("OPEN", "OPEN", "OPEN");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(protection.ensureHardStop(11L, "LONG"))
            .thenThrow(new IllegalStateException("LONG protection unavailable"));

        coordinator.reconcileManagedPositions(7L);

        verify(protection).ensureHardStop(11L, "LONG");
        verify(protection).ensureHardStop(11L, "SHORT");
    }

    @Test
    void roundBecomesOpenOnlyAfterBothOpenLegHardStopsAreConfirmed() {
        QuantStrategyHedgeRound round = round("DEGRADED", "OPEN", "OPEN");
        round.setVersion(4);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(protection.ensureHardStop(11L, "LONG")).thenReturn(true);
        when(protection.ensureHardStop(11L, "SHORT")).thenReturn(true);

        coordinator.reconcileManagedPositions(7L);

        verify(rounds).transition(11L, "DEGRADED", "OPEN", 4);
    }

    @Test
    void openRoundIsDegradedWhenEitherLegHardStopIsNotConfirmed() {
        QuantStrategyHedgeRound round = round("OPEN", "OPEN", "OPEN");
        round.setVersion(5);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(protection.ensureHardStop(11L, "LONG")).thenReturn(true);
        when(protection.ensureHardStop(11L, "SHORT")).thenReturn(false);

        coordinator.reconcileManagedPositions(7L);

        verify(rounds).transition(11L, "OPEN", "DEGRADED", 5);
    }

    @Test
    void settlesClosingLegThenProtectsRemainingOpenLegFromFreshRoundState() {
        QuantStrategyHedgeRound closing = round("CLOSING", "CLOSING", "OPEN");
        QuantStrategyHedgeRound settled = round("DEGRADED", "CLOSED", "OPEN");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(closing));
        when(rounds.findById(11L)).thenReturn(settled);

        coordinator.reconcileManagedPositions(7L);

        verify(settlement).settle(11L, "LONG");
        verify(protection).ensureHardStop(11L, "SHORT");
        verify(protection, never()).ensureHardStop(11L, "LONG");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"RESERVED", "PENDING", "UNKNOWN", "MISMATCH"})
    void defersOnlyExactPendingCloseWithoutInvokingSettlement(String status) {
        var closing = round("CLOSING", "CLOSING", "CLOSED");
        closing.setLongPositionId(301L);
        closing.setCredentialId(9L);
        closing.setStrategyId(4L);
        var position = new QuantStrategyPositionState();
        position.setPositionId(301L);
        position.setPositionCycleKey("cycle-a");
        position.setPendingIdempotencyKey("close-key");
        position.setPendingClientOrderId("close-client");
        var execution = new org.dromara.quant.execution.domain.QuantExecutionRecord();
        execution.setOperationType("CLOSE");
        execution.setExecutionStatus("MISMATCH".equals(status) ? "RESERVED" : status);
        execution.setCredentialId(9L);
        execution.setStrategyId(4L);
        execution.setStrategyInstanceId(7L);
        execution.setSymbol("BTCUSDT");
        execution.setPositionId(301L);
        execution.setPositionCycleKey("MISMATCH".equals(status) ? "cycle-other" : "cycle-a");
        execution.setClientOrderId("close-client");
        when(positions.findByInstance(7L, "LONG")).thenReturn(position);
        when(executions.find(9L, "close-key")).thenReturn(execution);

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(coordinator, "settleCloseIfConfirmed", closing, "LONG");

        verify(settlement).recoverDefinitelyFailed(11L, "LONG");
        verify(settlement, times("MISMATCH".equals(status) ? 1 : 0)).settle(11L, "LONG");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "TESTNET,FLAT,true", "TESTNET,NONFLAT,false", "TESTNET,UNKNOWN,false",
        "TESTNET,WRONG_CYCLE,false", "LIVE,FLAT,false", "TESTNET,OWNED_ORDER,false",
        "TESTNET,ALREADY_RECOVERED,false"
    })
    void zeroExchangeLegAfterFailedUnsentStopWakesOnlyExactNativeRecovery(String mode, String scenario, boolean wake) {
        var closing = round("CLOSING","CLOSING","CLOSED");
        closing.setCredentialId(9L); closing.setStrategyId(4L); closing.setLongPositionId(301L);
        var position = new QuantStrategyPositionState();
        position.setInstanceId(7L); position.setPositionId(301L); position.setLegKey("LONG"); position.setDirection("LONG");
        position.setStatus("EXIT_PENDING"); position.setPendingAction("CLOSE"); position.setPositionCycleKey("cycle-a");
        position.setPositionQty(java.math.BigDecimal.ONE); position.setPendingIdempotencyKey("close-key");
        position.setPendingClientOrderId("close-client");
        var execution = new org.dromara.quant.execution.domain.QuantExecutionRecord();
        execution.setId(81L); execution.setOperationType("CLOSE"); execution.setExecutionStatus("FAILED");
        execution.setCredentialId(9L); execution.setStrategyId(4L); execution.setStrategyInstanceId(7L); execution.setSymbol("BTCUSDT");
        execution.setPositionId(301L); execution.setPositionCycleKey("WRONG_CYCLE".equals(scenario) ? "old-cycle" : "cycle-a");
        execution.setIdempotencyKey("close-key"); execution.setClientOrderId("close-client"); execution.setTargetQuantity(java.math.BigDecimal.ONE);
        execution.setErrorMessage(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX + "Exchange quantity changed before send");
        if ("OWNED_ORDER".equals(scenario)) execution.setExchangeOrderId(99L);
        when(positions.findByInstance(7L,"LONG")).thenReturn(position);
        when(executions.find(9L,"close-key")).thenReturn(execution);
        when(executionCapability.requireRuntimeCredential(9L)).thenReturn(new org.dromara.quant.execution.spi.RuntimeCredentialSnapshot(9L,mode,"0",1L));
        if ("UNKNOWN".equals(scenario)) when(executionCapability.queryClosePositionsForRuntime(9L,"BTCUSDT")).thenReturn(null);
        else if ("NONFLAT".equals(scenario)) when(executionCapability.queryClosePositionsForRuntime(9L,"BTCUSDT")).thenReturn(List.of(
            new org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot("BTCUSDT","LONG",java.math.BigDecimal.ONE,
                java.math.BigDecimal.TEN,java.math.BigDecimal.TEN,java.math.BigDecimal.ZERO,null,null,10,null,null)));
        else when(executionCapability.queryClosePositionsForRuntime(9L,"BTCUSDT")).thenReturn(List.of());
        if ("ALREADY_RECOVERED".equals(scenario)) when(settlement.recoverDefinitelyFailed(11L,"LONG",81L,java.math.BigDecimal.ZERO)).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(coordinator,"settleCloseIfConfirmed",closing,"LONG");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(coordinator,"settleCloseIfConfirmed",closing,"LONG");
        verify(protectionCloseRecovery,times(wake ? 1 : 0)).reconcile(7L,11L,"LONG");
        verify(settlement,never()).settle(11L,"LONG");
        verifyNoInteractions(closeReservations, protection);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,false", "false,false", "false,true"})
    void reconcilesExactCloseOrderFillsBeforeSettlement(boolean needsQuantityRule, boolean firstLookupPending) {
        QuantStrategyHedgeRound closing = round("CLOSING", "CLOSING", "OPEN");
        closing.setCredentialId(9L);
        closing.setSymbol("BTCUSDT");
        QuantStrategyHedgeRound settled = round("DEGRADED", "CLOSED", "OPEN");
        var position = new QuantStrategyPositionState();
        position.setPendingIdempotencyKey("close-key");
        var execution = new org.dromara.quant.execution.domain.QuantExecutionRecord();
        execution.setOperationType("CLOSE");
        execution.setExecutionStatus("CONFIRMED");
        execution.setExchangeOrderStatus("FILLED");
        execution.setExchangeOrderId(501L);
        var order = new QuantOrder();
        order.setExecutedQuantity(new java.math.BigDecimal("2"));
        var rule = mock(org.dromara.quant.exchange.ExchangeGateway.SymbolRule.class);
        if (needsQuantityRule) {
            position.setPendingAction("FIRST_TAKE_PROFIT");
            execution.setTargetQuantity(new java.math.BigDecimal("2.5"));
            order.setOrderType("MARKET");
            order.setStatus("FILLED");
            order.setOriginalQuantity(new java.math.BigDecimal("2"));
            when(executionCapability.queryCloseQuantityRuleForRuntime(9L, "BTCUSDT")).thenReturn(rule);
        }

        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(closing));
        when(rounds.findById(11L)).thenReturn(settled);
        when(positions.findByInstance(7L, "LONG")).thenReturn(position);
        when(executions.find(9L, "close-key")).thenReturn(execution);
        when(orders.selectOne(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class))).thenReturn(order);
        var fillLookup = when(executionCapability.reconcileOrderFillsForRuntime(9L, "BTCUSDT", 501L));
        if (firstLookupPending) {
            fillLookup.thenThrow(new org.dromara.quant.reconcile.TradingReconciliationService
                .OrderFillFactsPendingException(501L, "temporarily absent")).thenReturn(1);
            var completed = new java.util.concurrent.atomic.AtomicBoolean();
            when(rounds.findById(11L)).thenAnswer(call -> completed.get() ? settled : closing);
            doAnswer(call -> { completed.set(true); return null; })
                .when(settlement).settleAfterExactOrderFillReconciliation(11L, "LONG");
            when(protection.ensureHardStop(11L, "SHORT")).thenReturn(true);
            coordinator.setFillReconciliationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        } else {
            fillLookup.thenReturn(1);
        }

        coordinator.reconcileManagedPositions(7L);

        var sequence = inOrder(executionCapability, settlement);
        if (firstLookupPending) {
            sequence.verify(executionCapability).reconcileOrderFillsForRuntime(9L, "BTCUSDT", 501L);
            verify(settlement, never()).settleAfterExactOrderFillReconciliation(11L, "LONG");
            coordinator.retryPendingFillWakes();
            coordinator.retryPendingFillWakes();
            verify(executionCapability, times(2)).reconcileOrderFillsForRuntime(9L, "BTCUSDT", 501L);
            verify(closeReservations, times(1)).claimReservedCloses(7L);
        }
        sequence.verify(executionCapability).reconcileOrderFillsForRuntime(9L, "BTCUSDT", 501L);
        if (needsQuantityRule) {
            sequence.verify(executionCapability).queryCloseQuantityRuleForRuntime(9L, "BTCUSDT");
            sequence.verify(settlement).settleAfterExactOrderFillReconciliation(11L, "LONG",
                new QuantStrategyHedgeCloseFactVerifier.ExactCloseRule(9L, 501L, rule));
        } else {
            sequence.verify(settlement).settleAfterExactOrderFillReconciliation(11L, "LONG");
            verify(executionCapability, never()).queryCloseQuantityRuleForRuntime(anyLong(), anyString());
        }
    }

    @Test
    void newlyLinkedLongGetsHardStopBeforeTheShortFillIsQueried() {
        var initial = round("OPENING", "ACCEPTED", "ACCEPTED");
        var linked = round("DEGRADED", "OPEN", "ACCEPTED");
        for (var candidate : List.of(initial, linked)) {
            candidate.setCredentialId(9L);
            candidate.setLongIdempotencyKey("long-open-key");
            candidate.setShortIdempotencyKey("short-open-key");
        }
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(initial));
        when(rounds.findById(11L)).thenReturn(linked);
        when(executions.find(9L, "long-open-key")).thenReturn(recoveredExecution(101L));
        when(executions.find(9L, "short-open-key")).thenReturn(recoveredExecution(102L));
        when(executionCapability.reconcilePositionsForOpenRecovery(9L)).thenReturn(List.of());
        when(protection.ensureHardStop(11L, "LONG")).thenReturn(true);

        var events = mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(coordinator, "positionEvents", events);
        coordinator.reconcileManagedPositions(7L);

        var ordered = inOrder(protection, executionCapability, events);
        ordered.verify(executionCapability).reconcileOrderFillsForRuntime(9L, "BTCUSDT", 101L);
        ordered.verify(events).publishEvent(new DualHedgeRuntimeRecoveryCoordinator.PositionLinked(7L, 9L, "BTCUSDT", 11L, "LONG", 301L));
        ordered.verify(protection).ensureEntryHardStopOnly(11L, "LONG");
        ordered.verify(executionCapability).reconcileOrderFillsForRuntime(9L, "BTCUSDT", 102L);
        ordered.verify(protection).ensureHardStop(11L, "LONG");
        verify(protection, times(1)).ensureHardStop(11L, "LONG");
        verify(protection, never()).ensureHardStop(11L, "SHORT");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"TESTNET", "LIVE"})
    void dispatchesCommittedLongStopThroughExactClaimBeforeLookingUpSiblingFillInBothModes(String mode) {
        var initial = round("OPENING", "ACCEPTED", "ACCEPTED");
        var linked = round("DEGRADED", "OPEN", "ACCEPTED");
        var closing = round("CLOSING", "CLOSING", "ACCEPTED");
        closing.setLongPositionId(linked.getLongPositionId());
        for (var candidate : List.of(initial, linked, closing)) {
            candidate.setCredentialId(9L);
            candidate.setLongIdempotencyKey("long-open-key");
            candidate.setShortIdempotencyKey("short-open-key");
        }
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(initial));
        var stopReserved = new java.util.concurrent.atomic.AtomicBoolean();
        when(rounds.findById(11L)).thenAnswer(ignored -> stopReserved.get() ? closing : linked);
        when(executions.find(9L, "long-open-key")).thenReturn(recoveredExecution(101L));
        when(executions.find(9L, "short-open-key")).thenReturn(recoveredExecution(102L));
        when(executionCapability.reconcilePositionsForOpenRecovery(9L)).thenReturn(List.of());
        when(executionCapability.requireRuntimeCredential(9L)).thenReturn(
            new org.dromara.quant.execution.spi.RuntimeCredentialSnapshot(9L, mode, "0", 1L));
        when(protection.ensureEntryHardStopOnly(11L, "LONG")).thenAnswer(ignored -> {
            stopReserved.set(true);
            return false;
        });
        when(closeReservations.claimReservedCloses(7L, 11L)).thenReturn(List.of());

        coordinator.reconcileManagedPositions(7L);

        var ordered = inOrder(protection, closeReservations, executionCapability);
        ordered.verify(protection).ensureEntryHardStopOnly(11L, "LONG");
        ordered.verify(executionCapability).requireRuntimeCredential(9L);
        ordered.verify(closeReservations).claimReservedCloses(7L, 11L);
        // An exact claim with no admissible reservation cannot invent an order in either mode.
        ordered.verify(closeReservations).dispatch(List.of());
        ordered.verify(executionCapability).reconcileOrderFillsForRuntime(9L, "BTCUSDT", 102L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"TESTNET,true,true","TESTNET,false,false","LIVE,true,false"})
    void newlyLinkedSecondLegReservedStopIsClaimedBeforeSiblingFirstProfit(String mode, boolean firstProtected, boolean expedited) {
        var initial = round("OPENING", "ACCEPTED", "ACCEPTED");
        var linked = round("DEGRADED", "OPEN", "ACCEPTED");
        var both = round("OPEN", "OPEN", "OPEN");
        var closing = round("CLOSING", "OPEN", "CLOSING");
        closing.setShortPositionId(302L);
        for (var r : List.of(initial, linked, both, closing)) {
            r.setCredentialId(9L); r.setLongIdempotencyKey("long-open-key"); r.setShortIdempotencyKey("short-open-key");
        }
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(initial));
        var secondLinked = new java.util.concurrent.atomic.AtomicBoolean();
        var secondClosing = new java.util.concurrent.atomic.AtomicBoolean();
        when(rounds.findById(11L)).thenAnswer(ignored -> secondClosing.get() ? closing : secondLinked.get() ? both : linked);
        when(executions.find(9L, "long-open-key")).thenReturn(recoveredExecution(101L));
        when(executions.find(9L, "short-open-key")).thenReturn(recoveredExecution(102L));
        when(executionCapability.reconcilePositionsForOpenRecovery(9L)).thenReturn(List.of());
        when(executionCapability.reconcileOrderFillsForRuntime(9L,"BTCUSDT",102L)).thenAnswer(ignored -> { secondLinked.set(true); return 1; });
        when(executionCapability.requireRuntimeCredential(9L)).thenReturn(new org.dromara.quant.execution.spi.RuntimeCredentialSnapshot(9L,mode,"0",1L));
        when(protection.ensureEntryHardStopOnly(11L,"LONG")).thenReturn(firstProtected);
        when(protection.ensureHardStop(11L,"SHORT")).thenAnswer(ignored -> { secondClosing.set(true); return false; });
        when(protection.ensureHardStop(11L,"LONG")).thenReturn(true);
        when(closeReservations.claimReservedCloses(7L,11L)).thenReturn(List.of());
        coordinator.reconcileManagedPositions(7L);
        var ordered = inOrder(protection, closeReservations);
        ordered.verify(protection).ensureEntryHardStopOnly(11L,"LONG");
        ordered.verify(protection).ensureHardStop(11L,"SHORT");
        if (expedited) {
            ordered.verify(closeReservations).claimReservedCloses(7L,11L);
            ordered.verify(closeReservations).dispatch(List.of());
        } else {
            verify(closeReservations, never()).claimReservedCloses(7L,11L);
        }
        ordered.verify(protection).ensureHardStop(11L,"LONG");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void resumesProtectionAfterFirstTakeProfitOnlyWithMatchingCommittedRemainder(boolean matching) {
        var current = round("DEGRADED", "OPEN", "CLOSED");
        current.setCredentialId(9L);
        var qty = new java.math.BigDecimal("3474.2");
        var pending = new DualHedgeProtectionPositionResolver.RemainingQuantityNotConfirmedException(
            11L, "LONG", 9L, 301L, "BTCUSDT", "cycle-1", qty);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(current));
        when(rounds.findById(11L)).thenReturn(current);
        when(protection.ensureHardStop(11L, "LONG")).thenThrow(pending);
        when(protection.ensureHardStop(11L, "LONG", pending)).thenReturn(true);
        var snapshot = new org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG",
            matching ? qty : qty.multiply(java.math.BigDecimal.valueOf(2)), java.math.BigDecimal.ONE, null, null, null,
            null, 10, null, null);
        when(executionCapability.reconcilePositionsForOpenRecovery(9L)).thenReturn(List.of(snapshot));

        coordinator.reconcileManagedPositions(7L);

        var ordered = inOrder(protection, executionCapability);
        ordered.verify(protection).ensureHardStop(11L, "LONG");
        ordered.verify(executionCapability).reconcilePositionsForOpenRecovery(9L);
        if (matching) {
            ordered.verify(protection).ensureHardStop(11L, "LONG", pending);
        }
        verify(protection, times(matching ? 1 : 0)).ensureHardStop(11L, "LONG", pending);
        verify(protection, never()).ensureHardStop(11L, "SHORT");
    }

    @Test
    void periodicManagedReconciliationRecoversBothTerminalConfirmedOpenLegs() {
        QuantStrategyHedgeRound round = round("OPENING", "ACCEPTED", "ACCEPTED");
        round.setCredentialId(9L);
        round.setLongIdempotencyKey("long-open-key");
        round.setShortIdempotencyKey("short-open-key");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(executions.find(9L, "long-open-key")).thenReturn(recoveredExecution(101L));
        when(executions.find(9L, "short-open-key")).thenReturn(recoveredExecution(102L));

        coordinator.reconcileManagedPositions(7L);

        var ordered = inOrder(executionCapability, recovery);
        ordered.verify(executionCapability).reconcileOrderFillsForRuntime(9L, "BTCUSDT", 101L);
        ordered.verify(executionCapability).reconcilePositionsForOpenRecovery(9L);
        ordered.verify(recovery).recoverConfirmedOpenLegAfterFlatSnapshot(11L, "LONG", List.of());
        ordered.verify(recovery).recoverConfirmedOpenLeg(11L, "LONG");
        ordered.verify(executionCapability).reconcileOrderFillsForRuntime(9L, "BTCUSDT", 102L);
        ordered.verify(executionCapability).reconcilePositionsForOpenRecovery(9L);
        ordered.verify(recovery).recoverConfirmedOpenLegAfterFlatSnapshot(11L, "SHORT", List.of());
        ordered.verify(recovery).recoverConfirmedOpenLeg(11L, "SHORT");
        verify(executionCapability, never()).queryPositionsForRuntime(anyLong());
        verify(protection, never()).ensureHardStop(anyLong(), anyString());
    }

    @Test
    void startupPositionLinkConflictKeepsAdmissionBlockedButStillChecksConfirmedSiblingProtection() {
        var round = round("DEGRADED", "OPEN", "ACCEPTED");
        round.setCredentialId(9L);
        round.setVersion(4);
        round.setShortIdempotencyKey("short-open-key");
        var inspection = new DualHedgeRuntimeAdmissionFactsService.Inspection(7L,
            DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED,
            null, null, List.of(round), List.of());
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(executions.find(9L, "short-open-key")).thenReturn(recoveredExecution(102L));
        when(admission.inspect(7L)).thenReturn(inspection);
        doThrow(new QuantStrategyHedgePositionLinkService.PositionLinkConflictException(
            11L, "SHORT", "snapshotQty=1.0; allocatedOpenQty=1.25"))
            .when(recovery).recoverConfirmedOpenLeg(11L, "SHORT");

        var facts = coordinator.recoverBeforeAdmission(7L);

        org.junit.jupiter.api.Assertions.assertTrue(facts.runtimeAdmission(true).isEmpty());
        verify(recovery).recoverConfirmedOpenLeg(11L, "SHORT");
        verify(protection).reconcileExistingHardStop(11L, "LONG");
        verify(protection, never()).reconcileExistingHardStop(11L, "SHORT");
        verify(protection, never()).ensureHardStop(anyLong(), anyString());
    }

    @Test
    void oneLegRecoveryFailureDoesNotPreventTheOtherTerminalLegFromRecovering() {
        QuantStrategyHedgeRound round = round("OPENING", "ACCEPTED", "ACCEPTED");
        round.setCredentialId(9L);
        round.setLongIdempotencyKey("long-open-key");
        round.setShortIdempotencyKey("short-open-key");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(executions.find(9L, "long-open-key")).thenReturn(recoveredExecution(101L));
        when(executions.find(9L, "short-open-key")).thenReturn(recoveredExecution(102L));
        doThrow(new IllegalStateException("LONG fill attribution pending"))
            .when(recovery).recoverConfirmedOpenLeg(11L, "LONG");

        coordinator.reconcileManagedPositions(7L);

        verify(recovery).recoverConfirmedOpenLeg(11L, "LONG");
        verify(recovery).recoverConfirmedOpenLeg(11L, "SHORT");
    }

    @Test
    void failedSnapshotCommitDoesNotBindOrProtectAnUnlinkedLegButDoesNotBlockItsSibling() {
        var round = round("DEGRADED", "OPEN", "OPEN");
        round.setCredentialId(9L);
        round.setVersion(3);
        round.setLongPositionId(null);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(executionCapability.requireRuntimeCredential(9L)).thenReturn(
            new org.dromara.quant.execution.spi.RuntimeCredentialSnapshot(9L, "TESTNET", "0", 1L));
        when(executionCapability.reconcilePositionsForOpenRecovery(9L))
            .thenThrow(new IllegalStateException("持仓快照写入失败"));

        coordinator.reconcileManagedPositions(7L);

        verifyNoInteractions(recovery, positionLink);
        verify(protection, never()).ensureHardStop(11L, "LONG");
        verify(protection).ensureHardStop(11L, "SHORT");
    }

    @Test
    void confirmedOpenDoesNotUseStaleLocalPositionAfterSnapshotCommitFails() {
        var round = round("DEGRADED", "ACCEPTED", "OPEN");
        round.setCredentialId(9L);
        round.setVersion(4);
        round.setLongIdempotencyKey("long-open-key");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findById(11L)).thenReturn(round);
        when(executions.find(9L, "long-open-key")).thenReturn(recoveredExecution(101L));
        when(executionCapability.reconcilePositionsForOpenRecovery(9L))
            .thenThrow(new IllegalStateException("持仓快照旧于本地水位"));

        coordinator.reconcileManagedPositions(7L);

        verify(executionCapability).reconcilePositionsForOpenRecovery(9L);
        verifyNoInteractions(recovery);
        verify(protection, never()).ensureHardStop(11L, "LONG");
        verify(protection).ensureHardStop(11L, "SHORT");
    }

    @Test
    void startupReconcilesAnUnlinkedOpenLegOnlyAfterTheCompleteExchangeSnapshotProvesFlat() {
        QuantStrategyHedgeRound openingRound = round("DEGRADED", "OPEN", "CLOSED");
        openingRound.setLongPositionId(null);
        openingRound.setCredentialId(9L);
        openingRound.setStrategyId(4L);
        openingRound.setSymbol("BTCUSDT");
        openingRound.setVersion(3);
        openingRound.setLongOrderId(201L);
        QuantStrategyHedgeRound closedRound = round("DEGRADED", "CLOSED", "CLOSED");
        closedRound.setCredentialId(9L);
        closedRound.setStrategyId(4L);
        closedRound.setSymbol("BTCUSDT");
        closedRound.setVersion(4);
        closedRound.setLongOrderId(201L);
        var inspection = new DualHedgeRuntimeAdmissionFactsService.Inspection(
            7L, DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED,
            null, null, List.of(openingRound), List.of());
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openingRound));
        when(rounds.findById(11L)).thenReturn(closedRound, closedRound);
        when(executionCapability.requireRuntimeCredential(9L)).thenReturn(
            new org.dromara.quant.execution.spi.RuntimeCredentialSnapshot(9L, "LIVE", "0", 1L));
        when(executionCapability.reconcilePositionsForOpenRecovery(9L)).thenReturn(List.of());
        when(positionLink.reconcileConfirmedFlatOpenPosition(11L, "LONG", 3, List.of())).thenReturn(true);
        when(admission.inspect(7L)).thenReturn(inspection);

        coordinator.recoverBeforeAdmission(7L);

        verify(executionCapability).reconcilePositionsForOpenRecovery(9L);
        verify(positionLink).reconcileConfirmedFlatOpenPosition(11L, "LONG", 3, List.of());
        verify(recovery, never()).recoverConfirmedOpenLeg(11L, "LONG");
    }

    @Test
    void startupContinuesNormalOpenLegRecoveryWhenTheExchangeSnapshotShowsItIsStillOpen() {
        QuantStrategyHedgeRound openingRound = round("DEGRADED", "OPEN", "CLOSED");
        openingRound.setLongPositionId(null);
        openingRound.setCredentialId(9L);
        openingRound.setStrategyId(4L);
        openingRound.setSymbol("BTCUSDT");
        openingRound.setVersion(3);
        openingRound.setLongOrderId(201L);
        openingRound.setLongIdempotencyKey("long-open-key");
        var inspection = new DualHedgeRuntimeAdmissionFactsService.Inspection(
            7L, DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED,
            null, null, List.of(openingRound), List.of());
        var openPosition = new org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot(
            "BTCUSDT", "LONG", java.math.BigDecimal.ONE, new java.math.BigDecimal("100"),
            new java.math.BigDecimal("100"), java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO,
            java.math.BigDecimal.TEN, 10, null, null);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openingRound));
        when(rounds.findById(11L)).thenReturn(openingRound);
        when(executionCapability.requireRuntimeCredential(9L)).thenReturn(
            new org.dromara.quant.execution.spi.RuntimeCredentialSnapshot(9L, "LIVE", "0", 1L));
        when(executionCapability.reconcilePositionsForOpenRecovery(9L)).thenReturn(List.of(openPosition));
        when(positionLink.reconcileConfirmedFlatOpenPosition(11L, "LONG", 3, List.of(openPosition))).thenReturn(false);
        when(executions.find(9L, "long-open-key")).thenReturn(recoveredExecution(201L));
        when(executionCapability.reconcileOrderFillsForRuntime(9L, "BTCUSDT", 201L)).thenReturn(2);
        when(admission.inspect(7L)).thenReturn(inspection);

        coordinator.recoverBeforeAdmission(7L);

        verify(positionLink).reconcileConfirmedFlatOpenPosition(11L, "LONG", 3, List.of(openPosition));
        verify(recovery).recoverConfirmedOpenLeg(11L, "LONG");
    }

    @Test
    void startupKeepsAnUnlinkedOpenLegBlockedWhenTheFullExchangeSnapshotIsUnavailable() {
        QuantStrategyHedgeRound openingRound = round("DEGRADED", "OPEN", "CLOSED");
        openingRound.setLongPositionId(null);
        openingRound.setCredentialId(9L);
        openingRound.setStrategyId(4L);
        openingRound.setSymbol("BTCUSDT");
        openingRound.setVersion(3);
        openingRound.setLongOrderId(201L);
        var inspection = new DualHedgeRuntimeAdmissionFactsService.Inspection(
            7L, DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED,
            null, null, List.of(openingRound), List.of());
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openingRound));
        when(rounds.findById(11L)).thenReturn(openingRound);
        when(executionCapability.requireRuntimeCredential(9L)).thenReturn(
            new org.dromara.quant.execution.spi.RuntimeCredentialSnapshot(9L, "TESTNET", "0", 1L));
        when(executionCapability.reconcilePositionsForOpenRecovery(9L))
            .thenThrow(new IllegalStateException("position snapshot unavailable"));
        when(admission.inspect(7L)).thenReturn(inspection);

        coordinator.recoverBeforeAdmission(7L);

        verify(executionCapability).reconcilePositionsForOpenRecovery(9L);
        verify(positionLink, never()).reconcileConfirmedFlatOpenPosition(anyLong(), anyString(), anyInt(), anyList());
        verify(recovery, never()).recoverConfirmedOpenLeg(11L, "LONG");
    }

    @Test
    void periodicPositionRecoveryAlsoReconcilesAnUnlinkedOpenLegAfterAFullFlatSnapshot() {
        QuantStrategyHedgeRound openingRound = round("DEGRADED", "OPEN", "CLOSED");
        openingRound.setLongPositionId(null);
        openingRound.setCredentialId(9L);
        openingRound.setStrategyId(4L);
        openingRound.setSymbol("BTCUSDT");
        openingRound.setVersion(6);
        openingRound.setLongOrderId(201L);
        QuantStrategyHedgeRound closedRound = round("CLOSED", "CLOSED", "CLOSED");
        closedRound.setCredentialId(9L);
        closedRound.setStrategyId(4L);
        closedRound.setSymbol("BTCUSDT");
        closedRound.setVersion(7);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(openingRound));
        when(rounds.findById(11L)).thenReturn(closedRound, closedRound);
        when(closeReservations.claimReservedCloses(7L)).thenReturn(List.of());
        when(executionCapability.requireRuntimeCredential(9L)).thenReturn(
            new org.dromara.quant.execution.spi.RuntimeCredentialSnapshot(9L, "TESTNET", "0", 1L));
        when(executionCapability.reconcilePositionsForOpenRecovery(9L)).thenReturn(List.of());
        when(positionLink.reconcileConfirmedFlatOpenPosition(11L, "LONG", 6, List.of())).thenReturn(true);

        coordinator.reconcileManagedPositions(7L);

        verify(positionLink).reconcileConfirmedFlatOpenPosition(11L, "LONG", 6, List.of());
        verify(protection, never()).ensureHardStop(11L, "LONG");
    }

    private org.dromara.quant.execution.domain.QuantExecutionRecord recoveredExecution(Long orderId) {
        org.dromara.quant.execution.domain.QuantExecutionRecord execution =
            new org.dromara.quant.execution.domain.QuantExecutionRecord();
        execution.setExecutionStatus("RECOVERED");
        execution.setExchangeOrderId(orderId);
        execution.setExchangeOrderStatus("FILLED");
        return execution;
    }

    @Test
    void ignoresRoundReturnedForAnotherInstanceBeforeSettlingOrProtectingIt() {
        QuantStrategyHedgeRound foreign = round("CLOSING", "CLOSING", "OPEN");
        foreign.setInstanceId(99L);
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(foreign));

        coordinator.reconcileManagedPositions(7L);

        verify(rounds, never()).findById(anyLong());
        verifyNoInteractions(protection, settlement, executions, recovery, admission);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void periodicRecoveryInvokesExactTerminalProofOnlyForBothClosedLegs(boolean bothClosed) {
        var r = round("CLOSING", bothClosed ? "CLOSED" : "OPEN", "CLOSED");
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(r));
        when(rounds.findById(11L)).thenReturn(r);
        when(opening.reconcileTerminalOpenFacts(11L)).thenReturn(false); // unresolved evidence still blocks
        coordinator.reconcileManagedPositions(7L);
        verify(opening, times(bothClosed ? 1 : 0)).reconcileTerminalOpenFacts(11L);
        org.junit.jupiter.api.Assertions.assertEquals("CLOSING", r.getStatus());
    }

    @Test
    void rejectsMissingInstanceIdBeforeReadingRounds() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> coordinator.reconcileManagedPositions(null));
        verifyNoInteractions(rounds, protection, settlement);
    }

    @Test
    void telemetryRetainsEarliestPendingRoundWakeWithoutChangingCurrentWakeAge() throws Exception {
        var c = Class.forName(DualHedgeRuntimeRecoveryCoordinator.class.getName() + "$FillWake");
        var ctor = c.getDeclaredConstructor(Long.class, long.class, boolean.class, String.class, long.class);
        ctor.setAccessible(true);
        var mode=c.getDeclaredMethod("withTimingMode",String.class);mode.setAccessible(true);
        var first = mode.invoke(ctor.newInstance(11L, 100L, false, "LONG", 0L),"TESTNET");
        var latest = mode.invoke(ctor.newInstance(11L, 200L, false, "SHORT", 0L),"TESTNET");
        var method = c.getDeclaredMethod("retainFirstPendingRoundWake",c);
        method.setAccessible(true);
        var firstTime = c.getDeclaredMethod("firstPendingRoundWakeNanos");
        firstTime.setAccessible(true);
        var accepted = c.getDeclaredMethod("acceptedAtNanos");
        accepted.setAccessible(true);
        var retained = method.invoke(latest,first);
        org.junit.jupiter.api.Assertions.assertEquals(org.dromara.quant.execution.TradeTimingTelemetry.enabled("TESTNET") ? 100L : 200L, firstTime.invoke(retained));
        org.junit.jupiter.api.Assertions.assertEquals(latest, retained);
        org.junit.jupiter.api.Assertions.assertEquals(latest.hashCode(), retained.hashCode());
        org.junit.jupiter.api.Assertions.assertEquals(200L, accepted.invoke(retained));
        var different = ctor.newInstance(12L,300L,false,"LONG",0L);
        org.junit.jupiter.api.Assertions.assertEquals(300L, firstTime.invoke(method.invoke(different,retained)));
    }

    private QuantStrategyHedgeRound round(String status, String longStatus, String shortStatus) {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(11L);
        round.setInstanceId(7L);
        round.setSymbol("BTCUSDT");
        round.setStatus(status);
        round.setLongLegStatus(longStatus);
        round.setShortLegStatus(shortStatus);
        if ("OPEN".equals(longStatus)) {
            round.setLongPositionId(301L);
        }
        if ("OPEN".equals(shortStatus)) {
            round.setShortPositionId(302L);
        }
        return round;
    }
}
