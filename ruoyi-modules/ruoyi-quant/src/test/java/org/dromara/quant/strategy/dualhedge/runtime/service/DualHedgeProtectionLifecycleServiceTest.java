package org.dromara.quant.strategy.dualhedge.runtime.service;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.AccountPositionSnapshotQuery;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.ProtectionOrderService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.coordination.StrategyEntryGuardService;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.ProtectionSignal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class DualHedgeProtectionLifecycleServiceTest {
    private final StrategyHedgeRoundService roundService = mock(StrategyHedgeRoundService.class);
    private final DualHedgeOrderFactRecoveryService recoveryService = mock(DualHedgeOrderFactRecoveryService.class);
    private final StrategyPositionStateService stateService = mock(StrategyPositionStateService.class);
    private final org.dromara.quant.position.mapper.QuantPositionMapper positionMapper =
        mock(org.dromara.quant.position.mapper.QuantPositionMapper.class);
    private final org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper instanceMapper =
        mock(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class);
    private final org.dromara.quant.credential.mapper.QuantCredentialMapper credentialMapper =
        mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
    private final org.dromara.quant.execution.TradeExecutionApplicationService executionService =
        mock(org.dromara.quant.execution.TradeExecutionApplicationService.class);
    private final AccountPositionSnapshotQuery positionSnapshotQuery = mock(AccountPositionSnapshotQuery.class);
    private final ProtectionOrderService protectionService = mock(ProtectionOrderService.class);
    private final org.dromara.quant.market.MarketStreamHub marketStreamHub = mock(org.dromara.quant.market.MarketStreamHub.class);
    private final org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService leaseService =
        mock(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
    private final StrategyEntryGuardService entryGuardService = mock(StrategyEntryGuardService.class);

    private final DualHedgeProtectionLifecycleService service = new DualHedgeProtectionLifecycleService(
        roundService, recoveryService, stateService, positionMapper, instanceMapper, credentialMapper,
        executionService, positionSnapshotQuery, protectionService, marketStreamHub, leaseService, entryGuardService);

    @BeforeEach
    void stubFreshExchangePosition() {
        when(executionService.toCredential(any(QuantCredential.class)))
            .thenReturn(new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET"));
        when(positionSnapshotQuery.query(eq(3L), any())).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("2"),
                new BigDecimal("100"), null, null, null, null, 10, null, null, null)));
    }

    @Test
    void reconcilesBothOpenLegsWithIndependentPositionCycleProtectionTargets() {
        QuantStrategyPositionState longState = state();
        QuantStrategyPositionState shortState = state();
        shortState.setId(102L);
        shortState.setLegKey("SHORT");
        shortState.setDirection("SHORT");
        shortState.setPositionId(202L);
        shortState.setPositionCycleKey(
            org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT"));

        var round = verifiedRound();
        round.setStatus(StrategyHedgeRoundService.STATUS_DEGRADED);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_OPEN);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_OPEN);
        when(roundService.findByRoundKey("round-1")).thenReturn(round);
        when(stateService.findUnclosedDualLegs()).thenReturn(List.of(longState, shortState));

        QuantPosition longPosition = position();
        QuantPosition shortPosition = position();
        shortPosition.setId(202L);
        shortPosition.setPositionSide("SHORT");
        when(positionMapper.selectById(201L)).thenReturn(longPosition);
        when(positionMapper.selectById(202L)).thenReturn(shortPosition);

        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(2L);
        instance.setStrategyId(1L);
        instance.setCredentialId(3L);
        when(instanceMapper.selectById(2L)).thenReturn(instance);
        QuantCredential credential = testnetCredential();
        credential.setStatus("0");
        credential.setCredentialRuntimeVersion(7L);
        when(credentialMapper.selectById(3L)).thenReturn(credential);
        when(executionService.requireCredential(3L)).thenReturn(credential);
        when(leaseService.acquireOrRenew(2L, 3L, "BTCUSDT", 7L)).thenReturn(true);
        when(protectionService.ensureMarginHardStop(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("0.03")), eq(true)))
            .thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());
        when(positionSnapshotQuery.query(eq(3L), any())).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("2"),
                new BigDecimal("100"), null, null, null, null, 10, null, null, null),
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "SHORT", new BigDecimal("-2"),
                new BigDecimal("100"), null, null, null, null, 10, null, null, null)));

        service.reconcile();

        var protectedPositions = org.mockito.ArgumentCaptor.forClass(QuantPosition.class);
        verify(protectionService, times(2)).ensureMarginHardStop(eq(3L), protectedPositions.capture(),
            eq(new BigDecimal("0.03")), eq(true));
        assertEquals(List.of(201L, 202L),
            protectedPositions.getAllValues().stream().map(QuantPosition::getId).toList());
        assertEquals(List.of("LONG", "SHORT"),
            protectedPositions.getAllValues().stream().map(QuantPosition::getPositionSide).toList());
        assertEquals(List.of(
            org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"),
            org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT")),
            protectedPositions.getAllValues().stream().map(QuantPosition::getProtectionCycleKey).toList());

        var syncPositions = org.mockito.ArgumentCaptor.forClass(QuantPosition.class);
        verify(protectionService, times(2)).syncStrategyProtections(eq(3L), syncPositions.capture(),
            eq(new BigDecimal("2")), anyList(), isNull(), eq(BigDecimal.ZERO), eq(true));
        assertEquals(List.of(201L, 202L),
            syncPositions.getAllValues().stream().map(QuantPosition::getId).toList());
        assertEquals(List.of(
            org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"),
            org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT")),
            syncPositions.getAllValues().stream().map(QuantPosition::getProtectionCycleKey).toList());
    }

    @Test
    void restoresProtectionForOpenShortLegWhileLongLegRemainsClosed() {
        QuantStrategyPositionState closedLong = state();
        closedLong.setStatus("CLOSED");
        closedLong.setPositionQty(BigDecimal.ZERO);
        closedLong.setRecoveryRequired(true);
        closedLong.setUnsafeRecovery(true);
        closedLong.setUpdatedAt(LocalDateTime.of(2026, 12, 3, 14, 5));

        QuantStrategyPositionState openShort = state();
        openShort.setId(102L);
        openShort.setLegKey("SHORT");
        openShort.setDirection("SHORT");
        openShort.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT"));
        openShort.setPositionId(202L);

        var round = verifiedRound();
        round.setStatus(StrategyHedgeRoundService.STATUS_CLOSING);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_CLOSED);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_OPEN);
        when(roundService.findByRoundKey("round-1")).thenReturn(round);
        when(stateService.findClosedProtectionCleanupPendingAllLegs()).thenReturn(List.of(closedLong));
        when(stateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(closedLong);
        when(stateService.findUnclosedDualLegs()).thenReturn(List.of(openShort));
        when(positionMapper.selectById(201L)).thenReturn(closedPosition("LONG", 201L));
        QuantPosition shortPosition = position();
        shortPosition.setId(202L);
        shortPosition.setCredentialId(3L);
        shortPosition.setPositionSide("SHORT");
        when(positionMapper.selectById(202L)).thenReturn(shortPosition);

        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(2L);
        instance.setStrategyId(1L);
        instance.setCredentialId(3L);
        when(instanceMapper.selectById(2L)).thenReturn(instance);
        QuantCredential credential = testnetCredential();
        credential.setStatus("0");
        credential.setCredentialRuntimeVersion(7L);
        when(credentialMapper.selectById(3L)).thenReturn(credential);
        when(executionService.requireCredential(3L)).thenReturn(credential);
        when(leaseService.acquireOrRenew(2L, 3L, "BTCUSDT", 7L)).thenReturn(true);
        when(positionSnapshotQuery.query(eq(3L), any())).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ZERO,
                null, null, null, null, null, null, null, null, null),
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "SHORT", new BigDecimal("-2"),
                new BigDecimal("100"), null, null, null, null, 10, null, null, null)));
        when(protectionService.cancelActiveProtectionOrders(3L, 201L, org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"), true)).thenReturn(true);
        when(protectionService.cancelOrphanProtectionOrders(3L, "BTCUSDT", "LONG", true)).thenReturn(true);
        when(protectionService.ensureMarginHardStop(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("0.03")), eq(true)))
            .thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());

        service.reconcile();

        verify(protectionService).cancelActiveProtectionOrders(3L, 201L, org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"), true);
        var protectedPosition = org.mockito.ArgumentCaptor.forClass(QuantPosition.class);
        verify(protectionService).ensureMarginHardStop(eq(3L), protectedPosition.capture(),
            eq(new BigDecimal("0.03")), eq(true));
        assertEquals(202L, protectedPosition.getValue().getId());
        assertEquals("SHORT", protectedPosition.getValue().getPositionSide());
        verify(protectionService, never()).ensureMarginHardStop(eq(3L),
            argThat(position -> position != null && Long.valueOf(201L).equals(position.getId())),
            any(), anyBoolean());
        verify(protectionService).syncStrategyProtections(eq(3L), eq(shortPosition),
            eq(new BigDecimal("2")), anyList(), isNull(), eq(BigDecimal.ZERO), eq(true));
    }

    @Test
    void closedLegProtectionCleanupFailureDoesNotBlockSurvivingLegAndRetries() {
        QuantStrategyPositionState closedLong = state();
        closedLong.setStatus("CLOSED");
        closedLong.setPositionQty(BigDecimal.ZERO);
        closedLong.setRecoveryRequired(true);
        closedLong.setUnsafeRecovery(true);
        closedLong.setUpdatedAt(LocalDateTime.of(2026, 12, 3, 14, 5));

        QuantStrategyPositionState openShort = state();
        openShort.setId(102L);
        openShort.setLegKey("SHORT");
        openShort.setDirection("SHORT");
        openShort.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT"));
        openShort.setPositionId(202L);

        var round = verifiedRound();
        round.setStatus(StrategyHedgeRoundService.STATUS_CLOSING);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_CLOSED);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_OPEN);
        when(roundService.findByRoundKey("round-1")).thenReturn(round);
        when(stateService.findClosedProtectionCleanupPendingAllLegs()).thenReturn(List.of(closedLong));
        when(stateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(closedLong);
        when(stateService.findUnclosedDualLegs()).thenReturn(List.of(openShort));
        when(positionMapper.selectById(201L)).thenReturn(closedPosition("LONG", 201L));
        QuantPosition shortPosition = position();
        shortPosition.setId(202L);
        shortPosition.setPositionSide("SHORT");
        when(positionMapper.selectById(202L)).thenReturn(shortPosition);

        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(2L);
        instance.setStrategyId(1L);
        instance.setCredentialId(3L);
        when(instanceMapper.selectById(2L)).thenReturn(instance);
        QuantCredential credential = testnetCredential();
        credential.setStatus("0");
        credential.setCredentialRuntimeVersion(7L);
        when(credentialMapper.selectById(3L)).thenReturn(credential);
        when(executionService.requireCredential(3L)).thenReturn(credential);
        when(leaseService.acquireOrRenew(2L, 3L, "BTCUSDT", 7L)).thenReturn(true);
        when(positionSnapshotQuery.query(eq(3L), any())).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ZERO,
                null, null, null, null, null, null, null, null, null),
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "SHORT", new BigDecimal("-2"),
                new BigDecimal("100"), null, null, null, null, 10, null, null, null)));
        when(protectionService.cancelOrphanProtectionOrders(3L, "BTCUSDT", "LONG", true)).thenReturn(true);
        when(protectionService.cancelActiveProtectionOrders(3L, 201L, org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"), true))
            .thenReturn(false);
        when(protectionService.ensureMarginHardStop(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("0.03")), eq(true)))
            .thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());

        service.reconcile();
        service.reconcile();

        verify(protectionService, times(2))
            .cancelActiveProtectionOrders(3L, 201L, org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"), true);
        verify(protectionService, times(2))
            .cancelOrphanProtectionOrders(3L, "BTCUSDT", "LONG", true);
        verify(stateService, never()).updateClosedProtectionCleanup(any(), eq(true));
        verify(leaseService, times(4)).acquireOrRenew(2L, 3L, "BTCUSDT", 7L);
        verify(leaseService, never()).release(2L, 3L, "BTCUSDT");
        var protectedPosition = org.mockito.ArgumentCaptor.forClass(QuantPosition.class);
        verify(protectionService).ensureMarginHardStop(eq(3L), protectedPosition.capture(),
            eq(new BigDecimal("0.03")), eq(true));
        assertEquals(202L, protectedPosition.getValue().getId());
        assertEquals("SHORT", protectedPosition.getValue().getPositionSide());
        verify(protectionService).syncStrategyProtections(eq(3L), eq(shortPosition),
            eq(new BigDecimal("2")), anyList(), isNull(), eq(BigDecimal.ZERO), eq(true));
    }

    @Test
    void cleansClosedLegOnlyAfterExchangeFlatAndBlocksItsCloseCandle() {
        QuantStrategyPositionState state = state();
        state.setStatus("CLOSED");
        state.setPositionQty(BigDecimal.ZERO);
        state.setRecoveryRequired(true);
        state.setUnsafeRecovery(true);
        state.setUpdatedAt(LocalDateTime.of(2026, 12, 3, 14, 5));
        var round = verifiedRound();
        round.setStatus(StrategyHedgeRoundService.STATUS_CLOSING);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_CLOSED);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_OPEN);
        when(roundService.findByRoundKey("round-1")).thenReturn(round);
        when(stateService.findClosedProtectionCleanupPendingAllLegs()).thenReturn(List.of(state));
        when(stateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(state);
        when(positionMapper.selectById(201L)).thenReturn(closedPosition("LONG", 201L));
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(2L);
        instance.setStrategyId(1L);
        instance.setCredentialId(3L);
        when(instanceMapper.selectById(2L)).thenReturn(instance);
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setStatus("0");
        credential.setRunMode("TESTNET");
        credential.setCredentialRuntimeVersion(7L);
        when(credentialMapper.selectById(3L)).thenReturn(credential);
        when(executionService.requireCredential(3L)).thenReturn(credential);
        when(leaseService.acquireOrRenew(2L, 3L, "BTCUSDT", 7L)).thenReturn(true);
        when(positionSnapshotQuery.query(eq(3L), any())).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ZERO,
                null, null, null, null, null, null, null, null, null),
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "SHORT", BigDecimal.ONE,
                null, null, null, null, null, null, null, null, null)));
        when(protectionService.cancelActiveProtectionOrders(3L, 201L, org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"), true)).thenReturn(true);
        when(protectionService.cancelOrphanProtectionOrders(3L, "BTCUSDT", "LONG", true)).thenReturn(true);
        doAnswer(invocation -> {
            QuantStrategyPositionState latest = invocation.getArgument(0);
            boolean cleaned = invocation.getArgument(1);
            latest.setRecoveryRequired(!cleaned);
            latest.setUnsafeRecovery(!cleaned);
            return null;
        }).when(stateService).updateClosedProtectionCleanup(state, true);

        service.reconcile();

        InOrder cleanupOrder = inOrder(protectionService, entryGuardService, stateService);
        cleanupOrder.verify(protectionService).cancelOrphanProtectionOrders(3L, "BTCUSDT", "LONG", true);
        cleanupOrder.verify(protectionService).cancelActiveProtectionOrders(3L, 201L, org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"), true);
        cleanupOrder.verify(entryGuardService).blockClosedCandle(2L, 3L, "BTCUSDT",
            java.time.Instant.parse("2026-12-03T06:00:00Z"));
        cleanupOrder.verify(stateService).updateClosedProtectionCleanup(state, true);
        assertEquals(false, state.getRecoveryRequired());
        assertEquals(false, state.getUnsafeRecovery());
    }

    @Test
    void keepsClosedLegRecoveryBlockedWhenCandleFencePersistenceFails() {
        QuantStrategyPositionState closedLong = state();
        closedLong.setStatus("CLOSED");
        closedLong.setPositionQty(BigDecimal.ZERO);
        closedLong.setRecoveryRequired(true);
        closedLong.setUnsafeRecovery(true);
        closedLong.setUpdatedAt(LocalDateTime.of(2026, 12, 3, 14, 5));
        var round = verifiedRound();
        round.setStatus(StrategyHedgeRoundService.STATUS_CLOSING);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_CLOSED);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_OPEN);
        when(roundService.findByRoundKey("round-1")).thenReturn(round);
        when(stateService.findClosedProtectionCleanupPendingAllLegs()).thenReturn(List.of(closedLong));
        when(stateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(closedLong);
        when(positionMapper.selectById(201L)).thenReturn(closedPosition("LONG", 201L));
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(2L);
        instance.setStrategyId(1L);
        instance.setCredentialId(3L);
        when(instanceMapper.selectById(2L)).thenReturn(instance);
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setStatus("0");
        credential.setRunMode("TESTNET");
        credential.setCredentialRuntimeVersion(7L);
        when(credentialMapper.selectById(3L)).thenReturn(credential);
        when(executionService.requireCredential(3L)).thenReturn(credential);
        when(leaseService.acquireOrRenew(2L, 3L, "BTCUSDT", 7L)).thenReturn(true);
        when(positionSnapshotQuery.query(eq(3L), any())).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ZERO,
                null, null, null, null, null, null, null, null, null)));
        when(protectionService.cancelActiveProtectionOrders(3L, 201L, org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"), true)).thenReturn(true);
        when(protectionService.cancelOrphanProtectionOrders(3L, "BTCUSDT", "LONG", true)).thenReturn(true);
        doThrow(new IllegalStateException("entry guard persistence failed"))
            .when(entryGuardService).blockClosedCandle(eq(2L), eq(3L), eq("BTCUSDT"), any());

        service.reconcile();

        verify(protectionService).cancelActiveProtectionOrders(3L, 201L, org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"), true);
        verify(protectionService).cancelOrphanProtectionOrders(3L, "BTCUSDT", "LONG", true);
        verify(entryGuardService).blockClosedCandle(eq(2L), eq(3L), eq("BTCUSDT"), any());
        verify(stateService, never()).updateClosedProtectionCleanup(any(), eq(true));
        assertEquals(true, closedLong.getRecoveryRequired());
        assertEquals(true, closedLong.getUnsafeRecovery());
    }

    @Test
    void clearsBothClosedLegsOnlyAfterBothExchangePositionsAreFlat() {
        QuantStrategyPositionState longState = closedState("LONG", 201L);
        QuantStrategyPositionState shortState = closedState("SHORT", 202L);
        var round = verifiedRound();
        round.setStatus(StrategyHedgeRoundService.STATUS_CLOSED);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_CLOSED);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_CLOSED);
        when(roundService.findByRoundKey("round-1")).thenReturn(round);
        when(stateService.findClosedProtectionCleanupPendingAllLegs()).thenReturn(List.of(longState, shortState));
        when(stateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(longState);
        when(stateService.findByInstanceAndLeg(2L, "SHORT")).thenReturn(shortState);
        when(positionMapper.selectById(201L)).thenReturn(closedPosition("LONG", 201L));
        when(positionMapper.selectById(202L)).thenReturn(closedPosition("SHORT", 202L));
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(2L);
        instance.setStrategyId(1L);
        instance.setCredentialId(3L);
        when(instanceMapper.selectById(2L)).thenReturn(instance);
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setStatus("0");
        credential.setRunMode("TESTNET");
        credential.setCredentialRuntimeVersion(7L);
        when(credentialMapper.selectById(3L)).thenReturn(credential);
        when(leaseService.acquireOrRenew(2L, 3L, "BTCUSDT", 7L)).thenReturn(true);
        when(positionSnapshotQuery.query(eq(3L), any())).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ZERO,
                null, null, null, null, null, null, null, null, null),
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "SHORT", BigDecimal.ZERO,
                null, null, null, null, null, null, null, null, null)));
        when(protectionService.cancelActiveProtectionOrders(eq(3L), anyLong(), anyString(), eq(true)))
            .thenReturn(true);
        when(protectionService.cancelOrphanProtectionOrders(eq(3L), eq("BTCUSDT"), anyString(), eq(true)))
            .thenReturn(true);
        doAnswer(invocation -> {
            QuantStrategyPositionState latest = invocation.getArgument(0);
            boolean cleaned = invocation.getArgument(1);
            latest.setRecoveryRequired(!cleaned);
            latest.setUnsafeRecovery(!cleaned);
            return null;
        }).when(stateService).updateClosedProtectionCleanup(any(), eq(true));

        service.reconcile();

        InOrder cleanupOrder = inOrder(protectionService, entryGuardService, stateService);
        cleanupOrder.verify(protectionService).cancelOrphanProtectionOrders(3L, "BTCUSDT", "LONG", true);
        cleanupOrder.verify(protectionService).cancelActiveProtectionOrders(3L, 201L, org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"), true);
        cleanupOrder.verify(entryGuardService).blockClosedCandle(2L, 3L, "BTCUSDT",
            java.time.Instant.parse("2026-12-03T06:00:00Z"));
        cleanupOrder.verify(stateService).updateClosedProtectionCleanup(longState, true);
        cleanupOrder.verify(protectionService).cancelOrphanProtectionOrders(3L, "BTCUSDT", "SHORT", true);
        cleanupOrder.verify(protectionService).cancelActiveProtectionOrders(3L, 202L, org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT"), true);
        cleanupOrder.verify(entryGuardService).blockClosedCandle(2L, 3L, "BTCUSDT",
            java.time.Instant.parse("2026-12-03T06:00:00Z"));
        cleanupOrder.verify(stateService).updateClosedProtectionCleanup(shortState, true);
        assertEquals(false, longState.getRecoveryRequired());
        assertEquals(false, longState.getUnsafeRecovery());
        assertEquals(false, shortState.getRecoveryRequired());
        assertEquals(false, shortState.getUnsafeRecovery());
    }

    private static QuantStrategyPositionState closedState(String leg, Long positionId) {
        QuantStrategyPositionState state = state();
        state.setId("LONG".equals(leg) ? 101L : 102L);
        state.setVersion(0);
        state.setLegKey(leg);
        state.setDirection(leg);
        state.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", leg));
        state.setPositionId(positionId);
        state.setStatus("CLOSED");
        state.setPositionQty(BigDecimal.ZERO);
        state.setRecoveryRequired(true);
        state.setUnsafeRecovery(true);
        state.setUpdatedAt(LocalDateTime.of(2026, 12, 3, 14, 5));
        return state;
    }

    @Test
    void keepsClosedLegBlockedWhenItsExchangePositionIsNotFlat() {
        QuantStrategyPositionState state = state();
        state.setStatus("CLOSED");
        state.setPositionQty(BigDecimal.ZERO);
        state.setRecoveryRequired(true);
        state.setUnsafeRecovery(true);
        state.setUpdatedAt(LocalDateTime.of(2026, 12, 3, 14, 5));
        var round = verifiedRound();
        round.setStatus(StrategyHedgeRoundService.STATUS_CLOSED);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_CLOSED);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_CLOSED);
        when(roundService.findByRoundKey("round-1")).thenReturn(round);
        when(stateService.findClosedProtectionCleanupPendingAllLegs()).thenReturn(List.of(state));
        when(positionMapper.selectById(201L)).thenReturn(closedPosition("LONG", 201L));
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(2L);
        instance.setStrategyId(1L);
        instance.setCredentialId(3L);
        when(instanceMapper.selectById(2L)).thenReturn(instance);
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setStatus("0");
        credential.setRunMode("TESTNET");
        credential.setCredentialRuntimeVersion(7L);
        when(credentialMapper.selectById(3L)).thenReturn(credential);
        when(leaseService.acquireOrRenew(2L, 3L, "BTCUSDT", 7L)).thenReturn(true);
        when(positionSnapshotQuery.query(eq(3L), any())).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE,
                null, null, null, null, null, null, null, null, null)));

        service.reconcile();

        verify(protectionService, never()).cancelActiveProtectionOrders(any(), any(), any(), anyBoolean());
        verify(entryGuardService, never()).blockClosedCandle(any(), any(), any(), any());
        assertEquals(true, state.getRecoveryRequired());
        assertEquals(true, state.getUnsafeRecovery());
        verify(stateService, never()).save(any());
    }

    @Test
    void doesNotRecoverPendingRoundWithoutTradeLease() {
        var round = verifiedRound();
        round.setId(11L);
        round.setInstanceId(2L);
        round.setStrategyId(1L);
        round.setCredentialId(3L);
        round.setSymbol("BTCUSDT");
        round.setStatus(StrategyHedgeRoundService.STATUS_DEGRADED);
        when(roundService.findPendingRecoveryRounds()).thenReturn(List.of(round));
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(2L);
        instance.setStrategyId(1L);
        instance.setCredentialId(3L);
        when(instanceMapper.selectById(2L)).thenReturn(instance);
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setStatus("0");
        credential.setRunMode("TESTNET");
        credential.setCredentialRuntimeVersion(7L);
        when(credentialMapper.selectById(3L)).thenReturn(credential);
        when(leaseService.acquireOrRenew(2L, 3L, "BTCUSDT", 7L)).thenReturn(false);

        service.reconcile();

        verify(recoveryService, never()).inspect(any(), any());
        verify(leaseService, never()).requireCurrentOwner(any(), any(), any(), any());
    }

    @Test
    void doesNotInstallExchangeProtectionWithoutTradeLease() {
        QuantStrategyPositionState state = state();
        when(roundService.findByRoundKey("round-1"))
            .thenReturn(verifiedRound());
        when(stateService.findUnclosedDualLegs()).thenReturn(List.of(state));
        QuantPosition position = position();
        when(positionMapper.selectById(201L)).thenReturn(position);
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(2L);
        instance.setCredentialId(3L);
        when(instanceMapper.selectById(2L)).thenReturn(instance);
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setStatus("0");
        credential.setRunMode("TESTNET");
        credential.setCredentialRuntimeVersion(7L);
        when(credentialMapper.selectById(3L)).thenReturn(credential);
        when(leaseService.acquireOrRenew(2L, 3L, "BTCUSDT", 7L)).thenReturn(false);

        service.reconcile();

        verify(protectionService, never()).ensureMarginHardStop(any(), any(), any(), anyBoolean());
        verify(stateService, never()).save(any());
    }

    @Test
    void installsHardStopFivePercentPartialTakeProfitAndBreakEvenStopPerLeg() {
        QuantStrategyPositionState state = state();
        when(roundService.findByRoundKey("round-1")).thenReturn(verifiedRound());
        QuantPosition position = position();
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("TESTNET");
        when(executionService.requireCredential(3L)).thenReturn(credential);
        when(marketStreamHub.protectionPriceAt(eq("TESTNET"), eq("BTCUSDT"), any()))
            .thenReturn(new org.dromara.quant.market.MarketStreamHub.ProtectionPriceSnapshot(
                new BigDecimal("100.1"), java.time.Instant.now(), null, null));
        when(protectionService.ensureMarginHardStop(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("0.03")), eq(true))).thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());

        service.ensureExchangeProtections(state, position);

        var positionCaptor = org.mockito.ArgumentCaptor.forClass(QuantPosition.class);
        verify(protectionService).ensureMarginHardStop(eq(3L), positionCaptor.capture(),
            eq(new BigDecimal("0.03")), eq(true));
        assertEquals(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"),
            positionCaptor.getValue().getProtectionCycleKey());
        assertEquals(3, positionCaptor.getValue().getProtectionPolicyVersion());
        var signalCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(protectionService).syncStrategyProtections(eq(3L), eq(positionCaptor.getValue()),
            eq(new BigDecimal("2")), signalCaptor.capture(), isNull(), eq(BigDecimal.ZERO), eq(true));
        List<ProtectionSignal> signals = signalCaptor.getValue();
        assertEquals(List.of("FIRST_TP", "STEP_TP"), signals.stream().map(ProtectionSignal::type).toList());
        assertEquals(new BigDecimal("0.50"), signals.getFirst().quantityRate());
        assertEquals(ProtectionSignal.QuantityBase.INITIAL, signals.getFirst().quantityBase());
        assertEquals("TAKE_PROFIT_MARKET", signals.getFirst().orderType());
        assertEquals(0, signals.get(1).stepIndex());
    }

    @Test
    void postFirstProfitPeakBetweenFiveAndTenPercentInstallsFivePercentTrailingStop() {
        QuantStrategyPositionState state = state();
        when(roundService.findByRoundKey("round-1")).thenReturn(verifiedRound());
        state.setFirstTakeProfitTriggered(true);
        state.setMaximumReturnRate(new BigDecimal("0.075"));
        state.setTrailingArmed(true);
        QuantPosition position = position();
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("TESTNET");
        when(executionService.requireCredential(3L)).thenReturn(credential);
        when(protectionService.ensureMarginHardStop(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("0.03")), eq(true))).thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());

        service.ensureExchangeProtections(state, position);

        var signalCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(protectionService).syncStrategyProtections(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("2")), signalCaptor.capture(), isNull(), eq(BigDecimal.ZERO), eq(true));
        List<ProtectionSignal> signals = signalCaptor.getValue();
        assertEquals(List.of("STEP_TP"), signals.stream().map(ProtectionSignal::type).toList());
        assertEquals(1, signals.getFirst().stepIndex());
        assertEquals(new BigDecimal("0.05"), state.getTrailingStopRoi());
        assertEquals(1, state.getHighestStep());
    }

    @Test
    void hardStopFailureStillAttemptsIndependentTakeProfitButDoesNotReportReady() {
        QuantStrategyPositionState state = state();
        when(roundService.findByRoundKey("round-1")).thenReturn(verifiedRound());
        QuantPosition position = position();
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("TESTNET");
        when(executionService.requireCredential(3L)).thenReturn(credential);
        when(protectionService.ensureMarginHardStop(any(), any(), any(), anyBoolean()))
            .thenThrow(new IllegalStateException("unconfirmed"));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.ensureExchangeProtections(state, position));

        verify(protectionService).syncStrategyProtections(eq(3L), eq(position), eq(new BigDecimal("2")),
            argThat(signals -> signals.size() == 1 && "FIRST_TP".equals(signals.getFirst().type())),
            isNull(), eq(BigDecimal.ZERO), eq(true));
    }

    @Test
    void installsProtectionForVerifiedOpenLongWhenShortWasNotDispatched() {
        QuantStrategyPositionState state = state();
        var round = verifiedRound();
        round.setStatus(StrategyHedgeRoundService.STATUS_DEGRADED);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_OPEN);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_NOT_STARTED);
        when(roundService.findByRoundKey("round-1")).thenReturn(round);
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("TESTNET");
        when(executionService.requireCredential(3L)).thenReturn(credential);
        when(protectionService.ensureMarginHardStop(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("0.03")), eq(true)))
            .thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());

        service.ensureExchangeProtections(state, position());

        verify(protectionService).ensureMarginHardStop(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("0.03")), eq(true));
    }

    @Test
    void continuesProtectingOpenLegWhenOtherLegIsClosedAndRoundIsClosing() {
        QuantStrategyPositionState state = state();
        var round = verifiedRound();
        round.setStatus(StrategyHedgeRoundService.STATUS_CLOSING);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_CLOSED);
        when(roundService.findByRoundKey("round-1")).thenReturn(round);
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("TESTNET");
        when(executionService.requireCredential(3L)).thenReturn(credential);
        when(protectionService.ensureMarginHardStop(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("0.03")), eq(true)))
            .thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());

        service.ensureExchangeProtections(state, position());

        verify(protectionService).ensureMarginHardStop(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("0.03")), eq(true));
        verify(protectionService).syncStrategyProtections(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("2")), anyList(), isNull(), eq(BigDecimal.ZERO), eq(true));
    }

    @Test
    void continuesProtectingVerifiedPartialEntryLegInDegradedRound() {
        QuantStrategyPositionState state = state();
        var round = verifiedRound();
        round.setStatus(StrategyHedgeRoundService.STATUS_DEGRADED);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_PARTIALLY_FILLED);
        when(roundService.findByRoundKey("round-1")).thenReturn(round);
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("TESTNET");
        when(executionService.requireCredential(3L)).thenReturn(credential);
        when(protectionService.ensureMarginHardStop(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("0.03")), eq(true)))
            .thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());

        service.ensureExchangeProtections(state, position());

        verify(protectionService).ensureMarginHardStop(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("0.03")), eq(true));
        verify(protectionService).syncStrategyProtections(eq(3L), any(QuantPosition.class),
            eq(new BigDecimal("2")), anyList(), isNull(), eq(BigDecimal.ZERO), eq(true));
    }

    @Test
    void refusesProtectionWhenRoundLegHasNotBeenVerifiedOpen() {
        QuantStrategyPositionState state = state();
        var round = verifiedRound();
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_ACCEPTED);
        when(roundService.findByRoundKey("round-1")).thenReturn(round);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.ensureExchangeProtections(state, position()));

        verify(protectionService, never()).ensureMarginHardStop(any(), any(), any(), anyBoolean());
        verify(protectionService, never()).syncStrategyProtections(any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void refusesProtectionWhenPositionCycleDoesNotBelongToRoundLeg() {
        QuantStrategyPositionState state = state();
        state.setPositionCycleKey("old-round:LONG");
        when(roundService.findByRoundKey("round-1")).thenReturn(verifiedRound());

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.ensureExchangeProtections(state, position()));

        verify(protectionService, never()).ensureMarginHardStop(any(), any(), any(), anyBoolean());
        verify(protectionService, never()).syncStrategyProtections(any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void refusesProtectionWhenLocalPositionBelongsToAnotherCredentialOrSymbol() {
        QuantStrategyPositionState state = state();
        when(roundService.findByRoundKey("round-1")).thenReturn(verifiedRound());
        QuantPosition position = position();
        position.setCredentialId(4L);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.ensureExchangeProtections(state, position));

        position.setCredentialId(3L);
        position.setSymbol("ETHUSDT");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.ensureExchangeProtections(state, position));

        verify(protectionService, never()).ensureMarginHardStop(any(), any(), any(), anyBoolean());
    }

    @Test
    void refusesProtectionRebuildWhenExchangePositionQuantityIsNewerThanLocalSnapshot() {
        QuantStrategyPositionState state = state();
        when(roundService.findByRoundKey("round-1")).thenReturn(verifiedRound());
        QuantPosition position = position();
        when(executionService.requireCredential(3L)).thenReturn(testnetCredential());
        when(positionSnapshotQuery.query(eq(3L), any())).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("0.6"),
                new BigDecimal("100"), null, null, null, null, 10, null, null, null)));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.ensureExchangeProtections(state, position));

        verify(protectionService, never()).ensureMarginHardStop(any(), any(), any(), anyBoolean());
        verify(protectionService, never()).syncStrategyProtections(any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    private static QuantCredential testnetCredential() {
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("TESTNET");
        return credential;
    }

    private static QuantPosition closedPosition(String leg, Long positionId) {
        QuantPosition position = new QuantPosition();
        position.setId(positionId);
        position.setCredentialId(3L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide(leg);
        position.setQuantity(BigDecimal.ZERO);
        return position;
    }

    private static org.dromara.quant.strategy.dualhedge.runtime.domain.QuantStrategyHedgeRound verifiedRound() {
        var round = new org.dromara.quant.strategy.dualhedge.runtime.domain.QuantStrategyHedgeRound();
        round.setHedgeRoundKey("round-1");
        round.setStrategyId(1L);
        round.setInstanceId(2L);
        round.setCredentialId(3L);
        round.setSymbol("BTCUSDT");
        round.setStatus(StrategyHedgeRoundService.STATUS_OPEN);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_OPEN);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_OPEN);
        return round;
    }

    private static QuantStrategyPositionState state() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setId(101L);
        state.setVersion(0);
        state.setInstanceId(2L);
        state.setLegKey("LONG");
        state.setStrategyCycleKey("round-1");
        state.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"));
        state.setPositionId(201L);
        state.setStatus("OPEN");
        state.setDirection("LONG");
        state.setEntryPrice(new BigDecimal("100"));
        state.setPositionQty(new BigDecimal("2"));
        state.setInitialPositionQty(new BigDecimal("2"));
        state.setInitialMargin(new BigDecimal("20"));
        state.setFrozenLeverage(10);
        state.setFirstTakeProfitLocalExecutedQty(BigDecimal.ZERO);
        return state;
    }

    private static QuantPosition position() {
        QuantPosition position = new QuantPosition();
        position.setId(201L);
        position.setCredentialId(3L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        position.setEntryPrice(new BigDecimal("100"));
        position.setQuantity(new BigDecimal("2"));
        position.setLeverage(10);
        position.setMargin(new BigDecimal("20"));
        return position;
    }
}
