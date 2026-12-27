package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeTradingAccess;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DualHedgeProtectionCoordinatorTest {
    @Test
    void stopClientIdIsStableWithinOneCycleButDoesNotReuseAPositionRowAcrossCycles() {
        var first = org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent.clientOrderId(12L, "cycle-a");
        var second = org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent.clientOrderId(12L, "cycle-b");
        var key = org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent.idempotencyKey(12L, "cycle-b");
        org.junit.jupiter.api.Assertions.assertEquals(36, first.length());
        org.junit.jupiter.api.Assertions.assertNotEquals(first, second);
        org.junit.jupiter.api.Assertions.assertEquals(second,
            org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent.clientOrderId(12L, "cycle-b"));
        org.junit.jupiter.api.Assertions.assertTrue(
            org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent.hasIdentity(12L, "cycle-b", key, second));
        org.junit.jupiter.api.Assertions.assertTrue(
            org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent.hasIdentity(12L, "cycle-b", key, "QHST12"));
        org.junit.jupiter.api.Assertions.assertFalse(
            org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent.hasIdentity(12L, "cycle-b", key, first));
    }


    private final DualHedgeProtectionPositionResolver resolver = mock(DualHedgeProtectionPositionResolver.class);
    private final StrategyProtectionCapability protectionService = mock(StrategyProtectionCapability.class);
    private final StrategyPositionStateService stateService = mock(StrategyPositionStateService.class);
    private final StrategyRuntimeTradingAccess executionService = mock(StrategyRuntimeTradingAccess.class);
    private final StrategyTradeNotificationCapability tradeNotifications = mock(StrategyTradeNotificationCapability.class);
    private final QuantStrategyHedgeCloseService hedgeCloseService = mock(QuantStrategyHedgeCloseService.class);
    private final DualHedgeProtectionCoordinator coordinator =
        new DualHedgeProtectionCoordinator(resolver, protectionService, stateService, executionService, tradeNotifications, hedgeCloseService);

    @org.junit.jupiter.api.BeforeEach
    void currentProtectionCycle() {
        when(stateService.updateHedgeProtectionRecoveryByCycle(anyLong(), anyLong(), anyString(), anyBoolean())).thenReturn(true);
    }

    @Test
    void reportsReadyOnlyAfterBothLegsAreConfirmedUsingTheirFrozenRatios() {
        var longPosition = position(11L, "LONG");
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPosition(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03")));
        when(resolver.requireProtectionPosition(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04")));
        when(protectionService.isHardStopWorking(3L, longPosition)).thenReturn(true);
        when(protectionService.isHardStopWorking(3L, shortPosition)).thenReturn(true);

        var result = coordinator.ensureBothHardStops(1L, true);

        assertTrue(result.ready());
        assertTrue(result.longProtected());
        assertTrue(result.shortProtected());
        verify(protectionService).ensureMarginHardStop(3L, longPosition, new BigDecimal("0.03"), true);
        verify(protectionService).ensureMarginHardStop(3L, shortPosition, new BigDecimal("0.04"), true);
        verifyNoInteractions(stateService);
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"TESTNET,true,true","TESTNET,false,false","LIVE,true,false"})
    void selectsOnlyFrozenTestnetModeAtRealCoordinatorEntry(String mode, boolean frozen, boolean expected) {
        var pos=position(11L,"LONG");pos.setProtectionPolicyVersion(3);pos.setQuantity(BigDecimal.ONE);
        var state=new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setStrategyParamsSnapshot(frozen ? "{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}" : "{}");
        state.setPositionCycleKey(pos.getProtectionCycleKey());
        when(resolver.requireProtectionPositionForRecovery(1L,"LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L,pos,new BigDecimal("0.03"),state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential(mode));
        when(protectionService.ensureMarginHardStop(eq(3L),same(pos),any(),eq(true))).thenAnswer(call -> {
            assertEquals(expected,pos.isNativeWholeLegHardStop());
            var stop=new org.dromara.quant.protection.domain.QuantProtectionOrder();
            stop.setStatus("WORKING");stop.setProtectionType("HARD_STOP");stop.setOrderType("STOP_MARKET");stop.setWorkingType("MARK_PRICE");
            stop.setExchangeOrderId(123L);stop.setClientOrderId("QHARD_frozen");stop.setPositionCycleKey(pos.getProtectionCycleKey());
            stop.setCredentialId(pos.getCredentialId());stop.setPositionId(pos.getId());stop.setSymbol(pos.getSymbol());stop.setPositionSide(pos.getPositionSide());
            stop.setQuantity(expected ? new BigDecimal("2") : BigDecimal.ONE);stop.setStopPrice(BigDecimal.ONE);
            stop.setClosePosition(expected);return stop;
        });
        assertTrue(coordinator.ensureEntryHardStopOnly(1L,"LONG"));
        verify(protectionService,never()).isHardStopWorking(any(),any());
        if (expected) verify(hedgeCloseService).hasExistingReservedFullClose(1L,"LONG",11L,"long-cycle");
        else verifyNoInteractions(hedgeCloseService);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,true,false","false,true,true","false,false,true"})
    void nativeHardStopRaceOnlyYieldsToAnExactReservedFullClose(boolean alreadyReserved, boolean verified, boolean attemptsNative) {
        var pos = position(12L, "SHORT");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setPositionCycleKey(pos.getProtectionCycleKey());
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}");
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L,pos,new BigDecimal("0.03"),state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        if (alreadyReserved) {
            when(hedgeCloseService.hasExistingReservedFullClose(1L,"SHORT",12L,"short-cycle")).thenReturn(true);
        } else {
            when(hedgeCloseService.hasExistingReservedFullClose(1L,"SHORT",12L,"short-cycle")).thenReturn(false, verified);
            when(protectionService.ensureMarginHardStop(eq(3L),same(pos),any(),eq(true))).thenThrow(
                new org.dromara.quant.protection.ProtectionOrderService.WholeLegHardStopOwnerNotVerifiedException());
        }
        if (verified) {
            assertFalse(coordinator.ensureEntryHardStopOnly(1L,"SHORT"));
            verifyNoInteractions(tradeNotifications);
        } else {
            assertThrows(org.dromara.quant.protection.ProtectionOrderService.WholeLegHardStopOwnerNotVerifiedException.class,
                () -> coordinator.ensureEntryHardStopOnly(1L,"SHORT"));
            verify(tradeNotifications).notifyProtectionFailure(eq(3L),eq(12L),eq(1L),eq("SHORT"),eq("BTCUSDT"),anyString());
        }
        verify(protectionService,times(attemptsNative ? 1 : 0)).ensureMarginHardStop(eq(3L),same(pos),any(),eq(true));
        verify(stateService,times(attemptsNative ? 1 : 0)).updateHedgeProtectionRecoveryByCycle(22L,12L,"short-cycle",true);
        verify(hedgeCloseService,never()).beginLegClose(anyLong(),anyString(),anyLong(),anyString(),any(),anyString(),anyString(),anyString());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"native","quantity","suppressed","live"})
    void explicitNativeNoPositionRejectionRequestsExactCloseRecoveryRatherThanAnotherOrder(String scenario) {
        var pos = position(12L,"SHORT");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setPositionCycleKey(pos.getProtectionCycleKey());
        state.setStrategyParamsSnapshot("quantity".equals(scenario) ? "{}" :
            "{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}");
        when(resolver.requireProtectionPositionForRecovery(1L,"SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L,pos,new BigDecimal("0.03"),state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("live".equals(scenario) ? "LIVE" : "TESTNET"));
        var failure = new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-4509,"no open position");
        if ("suppressed".equals(scenario)) failure.addSuppressed(new IllegalStateException("ticket finalization failed"));
        when(protectionService.ensureMarginHardStop(eq(3L),same(pos),any(),eq(true))).thenThrow(failure);
        var actual = assertThrows(RuntimeException.class,()->coordinator.ensureHardStop(1L,"SHORT"));
        if ("native".equals(scenario)) {
            assertInstanceOf(org.dromara.quant.protection.ProtectionExecutionPendingException.class,actual);
            assertSame(failure,actual.getCause());
        } else {
            assertSame(failure,actual);
        }
        verify(stateService).updateHedgeProtectionRecoveryByCycle(22L,12L,"short-cycle",true);
        verify(hedgeCloseService,never()).beginLegClose(anyLong(),anyString(),anyLong(),anyString(),any(),anyString(),anyString(),anyString());
        verify(tradeNotifications).notifyProtectionFailure(eq(3L),eq(12L),eq(1L),eq("SHORT"),eq("BTCUSDT"),anyString());
    }

    @Test
    void nativeHardStopRaceWithUnresolvedDispatchCleanupRemainsAnError() {
        var pos = position(12L, "SHORT");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setPositionCycleKey(pos.getProtectionCycleKey());
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}");
        when(resolver.requireProtectionPositionForRecovery(1L,"SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L,pos,new BigDecimal("0.03"),state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(hedgeCloseService.hasExistingReservedFullClose(1L,"SHORT",12L,"short-cycle")).thenReturn(false);
        var failure = new org.dromara.quant.protection.ProtectionOrderService.WholeLegHardStopOwnerNotVerifiedException();
        failure.addSuppressed(new IllegalStateException("dispatch ticket finalization failed"));
        when(protectionService.ensureMarginHardStop(eq(3L),same(pos),any(),eq(true))).thenThrow(failure);
        assertSame(failure,assertThrows(RuntimeException.class,()->coordinator.ensureEntryHardStopOnly(1L,"SHORT")));
        verify(hedgeCloseService,times(1)).hasExistingReservedFullClose(1L,"SHORT",12L,"short-cycle");
        verify(tradeNotifications).notifyProtectionFailure(eq(3L),eq(12L),eq(1L),eq("SHORT"),eq("BTCUSDT"),anyString());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"safe","no-proof","below","no-mark","too-large","live","unsafe"})
    void independentLocalFirstProfitCanReserveWithoutConfirmedNativeHardStop(String scenario) {
        var pos = position(11L,"LONG");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setInstanceId(7L);state.setLegKey("LONG");state.setDirection("LONG");state.setPositionId(11L);
        state.setPositionCycleKey(pos.getProtectionCycleKey());state.setStatus("OPEN");
        state.setPositionQty(BigDecimal.ONE);state.setInitialPositionQty(BigDecimal.ONE);
        state.setEntryPrice(pos.getEntryPrice());state.setFrozenLeverage(10);
        state.setFirstTakeProfitTargetQty(new BigDecimal("0.5"));
        state.setProtectionRecoveryRequired(true);state.setRecoveryRequired(true);
        state.setOtherUnsafeRecovery("unsafe".equals(scenario));
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}");
        when(resolver.requireProtectionPositionForRecovery(1L,"LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L,pos,new BigDecimal("0.03"),state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("live".equals(scenario)?"LIVE":"TESTNET"));
        var failure = new org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException("native stop not sent");
        when(protectionService.ensureMarginHardStop(eq(3L),same(pos),any(),eq(true))).thenThrow(failure);
        if (!"no-mark".equals(scenario)) when(protectionService.freshHedgeRecoveryMark("TESTNET","BTCUSDT")).thenReturn(
            new StrategyProtectionCapability.CloseDecisionMark(new BigDecimal("below".equals(scenario)?"60001":"60500"),java.time.Instant.now()));
        when(protectionService.provesIndependentFirstProfitSafe(3L,7L,11L,"long-cycle","BTCUSDT","LONG",BigDecimal.ONE))
            .thenReturn(!"no-proof".equals(scenario));
        when(protectionService.executableFirstProfitFallbackQuantity(eq(3L),same(pos),eq(BigDecimal.ONE),eq(BigDecimal.ZERO),eq(new BigDecimal("0.5"))))
            .thenReturn(new BigDecimal("too-large".equals(scenario)?"0.6":"0.5"));
        if ("safe".equals(scenario)) assertFalse(coordinator.ensureHardStop(1L,"LONG"));
        else assertSame(failure,assertThrows(RuntimeException.class,()->coordinator.ensureHardStop(1L,"LONG")));
        verify(hedgeCloseService,times("safe".equals(scenario)?1:0)).beginLegClose(eq(1L),eq("LONG"),eq(11L),eq("long-cycle"),
            eq(new BigDecimal("0.5")),startsWith("dh-first-tp-local:"),startsWith("QHFP"),eq("FIRST_TAKE_PROFIT"),any());
        verify(protectionService,never()).syncStrategyProtections(any(),any(),any(),anyList(),any(),any(),anyBoolean(),anyBoolean());
    }

    @Test
    void managesOnlyTheRemainingOpenLegOfADegradedRound() {
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04")));
        when(protectionService.isHardStopWorking(3L, shortPosition)).thenReturn(true);
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));

        assertTrue(coordinator.ensureHardStop(1L, "SHORT"));

        verify(protectionService).ensureMarginHardStop(3L, shortPosition, new BigDecimal("0.04"), true);
        verify(stateService).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", false);
        verify(resolver, never()).requireProtectionPosition(1L, "LONG");
    }

    @Test
    void refusesToProtectAfterRefreshWhenThePositionRowBelongsToADifferentCycle() {
        var shortPosition = position(12L, "SHORT");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setPositionCycleKey("replacement-cycle");
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.03"), state));
        var original = new DualHedgeProtectionPositionResolver.RemainingQuantityNotConfirmedException(
            1L, "SHORT", 3L, 12L, shortPosition.getSymbol(), "original-cycle", shortPosition.getQuantity());

        assertThrows(DualHedgeProtectionPositionResolver.PositionConflictException.class,
            () -> coordinator.ensureHardStop(1L, "SHORT", original));

        verifyNoInteractions(protectionService, executionService, hedgeCloseService);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void reusesOnlyThisPassHardStopWithExactPositionCycle(boolean currentCycle) {
        var position = position(11L, "LONG");
        position.setProtectionPolicyVersion(3);
        position.setProtectionCycleKey("cycle-a");
        var order = new org.dromara.quant.protection.domain.QuantProtectionOrder();
        order.setStatus("WORKING");
        order.setProtectionType("HARD_STOP");
        order.setOrderType("STOP_MARKET");
        order.setWorkingType("MARK_PRICE");
        order.setExchangeOrderId(123L);
        order.setClientOrderId("QHARD_this_leg");
        order.setPositionCycleKey(currentCycle ? "cycle-a" : "old-cycle");
        order.setCredentialId(position.getCredentialId());
        order.setPositionId(position.getId());
        order.setSymbol(position.getSymbol());
        order.setPositionSide(position.getPositionSide());
        order.setQuantity(position.getQuantity());
        order.setStopPrice(BigDecimal.ONE);
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, position, new BigDecimal("0.03"), null));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.ensureMarginHardStop(3L, position, new BigDecimal("0.03"), true)).thenReturn(order);
        when(protectionService.isHardStopWorking(3L, position)).thenReturn(true);

        assertTrue(coordinator.ensureHardStop(1L, "LONG"));

        verify(protectionService, times(currentCycle ? 0 : 1)).isHardStopWorking(3L, position);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints={0,1,2})
    void armsExchangeFirstTakeProfitImmediatelyAfterThisLegsHardStopWithoutSendingALocalClose(int policyVersion) {
        var longPosition = position(11L, "LONG");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setEntryPrice(new BigDecimal("100"));
        state.setPositionCycleKey("long-cycle");
        state.setInitialPositionQty(new BigDecimal("2"));
        state.setFirstTakeProfitTargetQty(BigDecimal.ONE);
        state.setFrozenLeverage(10);
        if (policyVersion > 0) state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"firstProfitQuantityPolicyVersion\":"+policyVersion+"}}");
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03"), state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isHardStopWorking(3L, longPosition)).thenReturn(true);
        when(protectionService.syncStrategyProtections(eq(3L), eq(longPosition), any(), anyList(), any(), any(), eq(true), anyBoolean())).thenReturn(true);

        assertTrue(coordinator.ensureHardStop(1L, "LONG"));

        var ordered = inOrder(protectionService);
        ordered.verify(protectionService).ensureMarginHardStop(3L, longPosition, new BigDecimal("0.03"), true);
        ordered.verify(protectionService).isHardStopWorking(3L, longPosition);
        ordered.verify(protectionService).syncStrategyProtections(eq(3L), eq(longPosition), eq(new BigDecimal("2")),
            argThat(signals -> signals.size() == 1 && "FIRST_TP".equals(signals.getFirst().type())
                && "TAKE_PROFIT_MARKET".equals(signals.getFirst().orderType())
                && new BigDecimal("0.5").compareTo(signals.getFirst().quantityRate()) == 0
                && new BigDecimal("100.502512562814").compareTo(signals.getFirst().triggerPrice()) == 0),
            eq(BigDecimal.ONE), eq(BigDecimal.ZERO), eq(true), eq(policyVersion == 2));
        verify(protectionService, never()).isStrategyProtectionWorking(3L, longPosition, "FIRST_TP", true);
        verifyNoInteractions(hedgeCloseService);
    }

    @Test
    void firstProfitWithoutSamePassConfirmationStillPreciselyVerifiesRetainedOrder() {
        var position = position(11L, "LONG");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setEntryPrice(new BigDecimal("100")); state.setPositionCycleKey("long-cycle");
        state.setInitialPositionQty(new BigDecimal("2")); state.setFirstTakeProfitTargetQty(BigDecimal.ONE); state.setFrozenLeverage(10);
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, position, new BigDecimal("0.03"), state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isHardStopWorking(3L, position)).thenReturn(true);
        when(protectionService.isStrategyProtectionWorking(3L, position, "FIRST_TP", true)).thenReturn(true);
        assertTrue(coordinator.ensureHardStop(1L, "LONG"));
        verify(protectionService).isStrategyProtectionWorking(3L, position, "FIRST_TP", true);
        verifyNoInteractions(hedgeCloseService);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void nativeRoundedFirstProfitArmsOnlyTheRemainderWhenExactProofExists(boolean exact) {
        var position = position(12L, "SHORT");
        position.setQuantity(new BigDecimal("21033"));
        position.setProtectionCycleKey("ondo-cycle");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setPositionCycleKey("ondo-cycle");
        state.setOpenedAt(java.time.LocalDateTime.of(2026, 12, 21, 20, 50));
        state.setDirection("SHORT");
        state.setEntryPrice(new BigDecimal("0.1763"));
        state.setFrozenLeverage(10);
        state.setInitialPositionQty(new BigDecimal("42065"));
        state.setFirstTakeProfitTargetQty(new BigDecimal("21032.5"));
        state.setFirstTakeProfitExecutedQty(new BigDecimal("21032"));
        state.setFirstTakeProfitLocalExecutedQty(BigDecimal.ZERO);
        state.setMaximumReturnRate(new BigDecimal("12"));
        var facts = new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, position, new BigDecimal("0.03"), state);
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(facts);
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isHardStopWorking(3L, position)).thenReturn(true);
        var hedgeState = mock(DualHedgePositionStateService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(coordinator, "hedgePositionStateService", hedgeState);
        when(protectionService.provesRoundedNativeHedgeFirstTakeProfit(3L, position, state.getOpenedAt(),
            new BigDecimal("42065"), new BigDecimal("21032.5"), new BigDecimal("21032"))).thenReturn(exact);
        when(hedgeState.completeRoundedNativeFirstTakeProfit(state)).thenAnswer(call -> {
            state.setFirstTakeProfitTriggered(true);
            return true;
        });
        when(protectionService.confirmedProtectionStep(3L, position, "DUAL_HEDGE_STEP_SL")).thenReturn(2);
        when(stateService.confirmHedgeProtectionStep(eq(state), eq(2), any())).thenReturn(1);

        if (exact) {
            assertTrue(coordinator.ensureHardStop(1L, "SHORT"));
            verify(hedgeState).completeRoundedNativeFirstTakeProfit(state);
            verify(protectionService).syncStrategyProtections(eq(3L), eq(position), eq(new BigDecimal("42065")),
                argThat(signals -> signals.size() == 1 && "DUAL_HEDGE_STEP_SL".equals(signals.getFirst().type())
                    && signals.getFirst().quantityBase() == org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT), eq(true));
            verify(protectionService, never()).syncStrategyProtections(anyLong(), any(), any(), anyList(), any(), any(), anyBoolean(), anyBoolean());
        } else {
            assertThrows(IllegalStateException.class, () -> coordinator.ensureHardStop(1L, "SHORT"));
            verifyNoInteractions(hedgeState);
            verify(protectionService, never()).syncStrategyProtections(anyLong(), any(), any(), anyList(), anyBoolean());
        }
        verifyNoInteractions(hedgeCloseService);
    }

    @Test
    void firstTakeProfitImmediateTriggerUsesLocalHalfCloseOnlyAfterExactRecheck() {
        var longPosition = position(11L, "LONG");
        longPosition.setQuantity(new BigDecimal("2"));
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setEntryPrice(new BigDecimal("100"));
        state.setPositionCycleKey("long-cycle");
        state.setInitialPositionQty(new BigDecimal("2"));
        state.setFirstTakeProfitTargetQty(BigDecimal.ONE);
        state.setFrozenLeverage(10);
        state.setVersion(7);
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03"), state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isHardStopWorking(3L, longPosition)).thenReturn(true);
        doThrow(new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-2021, "immediate"))
            .when(protectionService).syncStrategyProtections(eq(3L), eq(longPosition), eq(new BigDecimal("2")),
                anyList(), eq(BigDecimal.ONE), eq(BigDecimal.ZERO), eq(true), eq(false));
        when(protectionService.firstTakeProfitExecutedQuantity(3L, longPosition)).thenReturn(BigDecimal.ZERO);

        assertFalse(coordinator.ensureHardStop(1L, "LONG"));

        verify(resolver, times(2)).requireProtectionPositionForRecovery(1L, "LONG");
        verify(hedgeCloseService).beginLegClose(eq(1L), eq("LONG"), eq(11L), eq("long-cycle"),
            eq(BigDecimal.ONE), anyString(), anyString(), eq("FIRST_TAKE_PROFIT"));
        verify(hedgeCloseService, never()).beginLegClose(anyLong(), anyString(), anyLong(), anyString(),
            any(), anyString(), anyString(), eq("CLOSE"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"0", "0.8"})
    void v2RejectedFirstProfitOnlyReservesThePreciselyExecutableQuantity(String executable) {
        var quantity = new BigDecimal(executable);
        var longPosition = position(11L, "LONG");
        longPosition.setQuantity(new BigDecimal("2"));
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setEntryPrice(new BigDecimal("100"));
        state.setPositionCycleKey("long-cycle");
        state.setInitialPositionQty(new BigDecimal("2"));
        state.setFirstTakeProfitTargetQty(BigDecimal.ONE);
        state.setFrozenLeverage(10);
        state.setVersion(7);
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"firstProfitQuantityPolicyVersion\":2}}");
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03"), state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isHardStopWorking(3L, longPosition)).thenReturn(true);
        doThrow(new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-2021, "immediate"))
            .when(protectionService).syncStrategyProtections(eq(3L), eq(longPosition), eq(new BigDecimal("2")),
                anyList(), eq(BigDecimal.ONE), eq(BigDecimal.ZERO), eq(true), eq(true));
        when(protectionService.firstTakeProfitExecutedQuantity(3L, longPosition)).thenReturn(BigDecimal.ZERO);
        when(protectionService.executableFirstProfitFallbackQuantity(3L, longPosition, new BigDecimal("2"), BigDecimal.ZERO,
            BigDecimal.ONE)).thenReturn(quantity);
        if (quantity.signum() == 0) {
            assertThrows(IllegalStateException.class, () -> coordinator.ensureHardStop(1L, "LONG"));
            verifyNoInteractions(hedgeCloseService);
            verify(stateService).updateHedgeProtectionRecoveryByCycle(21L, 11L, "long-cycle", true);
        } else {
            assertFalse(coordinator.ensureHardStop(1L, "LONG"));
            verify(hedgeCloseService).beginLegClose(eq(1L), eq("LONG"), eq(11L), eq("long-cycle"),
                eq(quantity), anyString(), anyString(), eq("FIRST_TAKE_PROFIT"));
        }
        assertEquals(BigDecimal.ONE, state.getFirstTakeProfitTargetQty());
        assertFalse(Boolean.TRUE.equals(state.getFirstTakeProfitTriggered()));
        verify(protectionService).ensureMarginHardStop(3L, longPosition, new BigDecimal("0.03"), true);
    }

    @Test
    void rebuildsProtectionWhileThePositionHasAProtectionRecoveryGate() {
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04")));
        when(protectionService.isHardStopWorking(3L, shortPosition)).thenReturn(true);
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("LIVE"));

        assertTrue(coordinator.ensureHardStop(1L, "SHORT"));

        verify(resolver).requireProtectionPositionForRecovery(1L, "SHORT");
        verify(resolver, never()).requireProtectionPosition(1L, "SHORT");
        verify(protectionService).ensureMarginHardStop(3L, shortPosition, new BigDecimal("0.04"), true);
        verify(stateService).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", false);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void deferredRetracementResumesThroughExistingExactStopReservation(boolean firstProfitFilled) throws Exception {
        var position = position(12L, "SHORT");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setPositionId(12L); state.setPositionCycleKey("short-cycle");
        state.setDirection("SHORT"); state.setPositionQty(BigDecimal.ONE);
        state.setFirstTakeProfitTriggered(firstProfitFilled);
        state.setFirstTakeProfitTargetQty(firstProfitFilled ? BigDecimal.ONE : BigDecimal.ZERO);
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"firstProfitQuantityPolicyVersion\":1}}");
        if (!firstProfitFilled) DualHedgeFirstProfitPolicy.freezeWholePositionDecision(state);
        var trigger = new org.dromara.quant.runtime.telemetry.CloseTriggerFacts(12L, "short-cycle", new BigDecimal("99.1"),
            1797148860000L, 10, new BigDecimal("0.0908"), "REALTIME_MARK");
        var params = new java.util.LinkedHashMap<>(org.dromara.quant.util.QuantJsonMapper.readMapOrThrow(state.getStrategyParamsSnapshot()));
        params.put("_hedgeDeferredFullExit", java.util.Map.of("cycle", "short-cycle", "hardStop", false, "time", trigger.markAtEpochMs(), "trigger", trigger.toMap()));
        state.setStrategyParamsSnapshot(org.dromara.quant.util.QuantJsonMapper.writeMap(params));
        when(resolver.requireProtectionPositionForRecovery(1L,"SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, position, new BigDecimal("0.03"), state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        assertFalse(coordinator.ensureHardStop(1L,"SHORT"));
        verify(hedgeCloseService).beginLegClose(eq(1L),eq("SHORT"),eq(12L),eq("short-cycle"),eq(BigDecimal.ONE),
            eq(org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent.idempotencyKey(12L,"short-cycle")),
            eq(org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent.clientOrderId(12L,"short-cycle")),eq("CLOSE"),eq(trigger));
        verifyNoInteractions(protectionService);
    }

    @Test
    void synchronizesAndConfirmsTheDualHedgeOwnedTrailingStepAfterExchangeConfirmation() {
        var shortPosition = position(12L, "SHORT");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setId(22L);
        state.setPositionId(12L);
        state.setPositionCycleKey("short-cycle");
        state.setDirection("SHORT");
        state.setEntryPrice(new BigDecimal("100"));
        state.setFrozenLeverage(5);
        state.setInitialPositionQty(new BigDecimal("2"));
        state.setMaximumReturnRate(new BigDecimal("19.99"));
        state.setFirstTakeProfitTriggered(true);
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition,
                new BigDecimal("0.04"), state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isHardStopWorking(3L, shortPosition)).thenReturn(true);
        when(protectionService.confirmedProtectionStep(3L, shortPosition, "DUAL_HEDGE_STEP_SL")).thenReturn(2);
        when(stateService.confirmHedgeProtectionStep(state, 2, new BigDecimal("98.039215686275"))).thenReturn(1);

        assertTrue(coordinator.ensureHardStop(1L, "SHORT"));

        var signalCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(protectionService).syncStrategyProtections(eq(3L), eq(shortPosition), eq(new BigDecimal("2")),
            signalCaptor.capture(), eq(true));
        assertEquals("DUAL_HEDGE_STEP_SL", ((org.dromara.quant.strategy.ProtectionSignal)
            signalCaptor.getValue().getFirst()).type());
        assertEquals(new BigDecimal("98.039215686275"),
            ((org.dromara.quant.strategy.ProtectionSignal) signalCaptor.getValue().getFirst()).triggerPrice());
        verify(stateService).confirmHedgeProtectionStep(state, 2, new BigDecimal("98.039215686275"));
    }

    @Test
    void immediateLadderRejectionReservesExactRemainderAndReportsLadderNotHardStop() {
        var shortPosition = position(12L, "SHORT");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setId(22L); state.setPositionId(12L); state.setPositionCycleKey("short-cycle");
        state.setDirection("SHORT"); state.setEntryPrice(new BigDecimal("100"));
        state.setFrozenLeverage(5); state.setInitialPositionQty(new BigDecimal("2"));
        state.setPositionQty(BigDecimal.ONE); state.setMaximumReturnRate(new BigDecimal("19.99"));
        state.setFirstTakeProfitTriggered(true);
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04"), state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isHardStopWorking(3L, shortPosition)).thenReturn(true);
        doThrow(new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-2021, "immediate"))
            .when(protectionService).syncStrategyProtections(eq(3L), eq(shortPosition), eq(new BigDecimal("2")),
                argThat(signals -> signals.size() == 1 && "DUAL_HEDGE_STEP_SL".equals(signals.getFirst().type())), eq(true));

        assertFalse(coordinator.ensureHardStop(1L, "SHORT"));
        verify(hedgeCloseService).beginLegClose(1L, "SHORT", 12L, "short-cycle", BigDecimal.ONE,
            "dualhedge-stop-trigger:12:short-cycle",
            org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent.clientOrderId(12L, "short-cycle"), "CLOSE");
        verify(tradeNotifications).notifyProtectionFailure(3L, 12L, 1L, "SHORT", "BTCUSDT",
            "阶梯回撤止盈触发条件已达到，交易所拒绝立即触发的保护单，已转入统一市价平仓执行队列");
        verify(stateService, never()).confirmHedgeProtectionStep(any(), anyInt(), any());
    }

    @Test
    void smallWholePositionStillHasIndependentHardStopAndNativeFullQuantityStep() {
        var shortPosition = position(12L, "SHORT");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setId(22L); state.setPositionId(12L); state.setPositionCycleKey("short-cycle");
        state.setDirection("SHORT"); state.setEntryPrice(new BigDecimal("100"));
        state.setFrozenLeverage(5); state.setInitialPositionQty(shortPosition.getQuantity());
        state.setFirstTakeProfitTargetQty(BigDecimal.ZERO); state.setFirstTakeProfitTriggered(false);
        state.setMaximumReturnRate(new BigDecimal("19.99"));
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"firstProfitQuantityPolicyVersion\":1}}");
        DualHedgeFirstProfitPolicy.freezeWholePositionDecision(state);
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04"), state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isHardStopWorking(3L, shortPosition)).thenReturn(true);
        when(protectionService.confirmedProtectionStep(3L, shortPosition, "DUAL_HEDGE_STEP_SL")).thenReturn(2);
        when(stateService.confirmHedgeProtectionStep(eq(state), eq(2), any())).thenReturn(1);
        assertTrue(coordinator.ensureHardStop(1L, "SHORT"));
        verify(protectionService).ensureMarginHardStop(3L, shortPosition, new BigDecimal("0.04"), true);
        verify(protectionService).syncStrategyProtections(eq(3L), eq(shortPosition), eq(shortPosition.getQuantity()),
            argThat(signals -> signals.size() == 1 && "DUAL_HEDGE_STEP_SL".equals(signals.getFirst().type())
                && signals.getFirst().quantityBase() == org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT
                && signals.getFirst().quantityRate().compareTo(BigDecimal.ONE) == 0), eq(true));
        verify(protectionService, never()).syncStrategyProtections(anyLong(), any(), any(), anyList(), any(), any(), anyBoolean(), anyBoolean());
        org.junit.jupiter.api.Assertions.assertFalse(state.getFirstTakeProfitTriggered());
    }

    @Test
    void routesAnImmediatelyTriggeredHardStopIntoTheUnifiedMarketCloseFlow() {
        var shortPosition = position(12L, "SHORT");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setPositionId(12L);
        state.setPositionCycleKey("short-cycle");
        state.setPositionQty(BigDecimal.ONE);
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition,
                new BigDecimal("0.03"), state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        doThrow(new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-2021,
            "Order would immediately trigger."))
            .when(protectionService).ensureMarginHardStop(3L, shortPosition, new BigDecimal("0.03"), true);

        assertFalse(coordinator.ensureHardStop(1L, "SHORT"));

        verify(hedgeCloseService).beginLegClose(1L, "SHORT", 12L, "short-cycle", BigDecimal.ONE,
            "dualhedge-stop-trigger:12:short-cycle",
            org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent.clientOrderId(12L, "short-cycle"), "CLOSE");
        verify(stateService, never()).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", true);
        verify(tradeNotifications).notifyProtectionFailure(3L, 12L, 1L, "SHORT", "BTCUSDT",
            "止损触发条件已达到，交易所拒绝立即触发的保护单，已转入统一市价平仓执行队列");
    }

    @Test
    void preSubmitCrossingCarriesOriginalMarkRatherThanLaterRefreshPrice() {
        var position = position(12L, "SHORT");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setPositionId(12L); state.setPositionCycleKey("short-cycle"); state.setPositionQty(BigDecimal.ONE);
        state.setDirection("SHORT"); state.setEntryPrice(new BigDecimal("100")); state.setFrozenLeverage(10);
        var observed = java.time.Instant.now().minusMillis(100);
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, position, new BigDecimal("0.03"), state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        doThrow(new org.dromara.quant.protection.ProtectionOrderService.HardStopAlreadyCrossedException(new BigDecimal("104"), observed))
            .when(protectionService).ensureMarginHardStop(3L, position, new BigDecimal("0.03"), true);
        assertFalse(coordinator.ensureHardStop(1L, "SHORT"));
        verify(hedgeCloseService).beginLegClose(eq(1L), eq("SHORT"), eq(12L), eq("short-cycle"), eq(BigDecimal.ONE),
            anyString(), anyString(), eq("CLOSE"), argThat(f -> f != null && f.markPrice().compareTo(new BigDecimal("104")) == 0
                && f.markAtEpochMs()==observed.toEpochMilli() && f.returnRate().signum()<0 && "PRECHECK_MARK".equals(f.source())));
    }

    @Test
    void immediateStopRejectionDoesNotBlockAConcurrentFullCloseOfTheSameCycle() {
        var longPosition = position(12L, "LONG");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setPositionId(12L);
        state.setPositionCycleKey("long-cycle");
        state.setPositionQty(BigDecimal.ONE);
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG"))
            .thenReturn(new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, longPosition,
                new BigDecimal("0.03"), state))
            .thenThrow(new DualHedgeProtectionPositionResolver.PositionConflictException(1L, "LONG", "CLOSING"));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        doThrow(new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-2021,
            "Order would immediately trigger."))
            .when(protectionService).ensureMarginHardStop(3L, longPosition, new BigDecimal("0.03"), true);
        when(hedgeCloseService.hasExistingFullClose(1L, "LONG", 12L, "long-cycle")).thenReturn(true);

        assertFalse(coordinator.ensureHardStop(1L, "LONG"));

        verify(hedgeCloseService, never()).beginLegClose(anyLong(), anyString(), anyLong(), anyString(),
            any(BigDecimal.class), anyString(), anyString(), anyString());
        verifyNoInteractions(stateService, tradeNotifications);
    }

    @Test
    void routesImmediatelyTriggeredStopUsingRefreshedPositionQuantity() {
        var initialPosition = position(12L, "SHORT");
        var refreshedPosition = position(12L, "SHORT");
        refreshedPosition.setQuantity(new BigDecimal("0.7"));
        var initialState = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        initialState.setPositionId(12L);
        initialState.setPositionCycleKey("short-cycle");
        initialState.setPositionQty(BigDecimal.ONE);
        var refreshedState = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        refreshedState.setPositionId(12L);
        refreshedState.setPositionCycleKey("short-cycle");
        refreshedState.setPositionQty(new BigDecimal("0.7"));
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, initialPosition,
                new BigDecimal("0.03"), initialState),
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, refreshedPosition,
                new BigDecimal("0.03"), refreshedState));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        doThrow(new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-2021,
            "Order would immediately trigger."))
            .when(protectionService).ensureMarginHardStop(3L, initialPosition, new BigDecimal("0.03"), true);

        assertFalse(coordinator.ensureHardStop(1L, "SHORT"));

        verify(resolver, times(2)).requireProtectionPositionForRecovery(1L, "SHORT");
        verify(hedgeCloseService).beginLegClose(1L, "SHORT", 12L, "short-cycle", new BigDecimal("0.7"),
            "dualhedge-stop-trigger:12:short-cycle",
            org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent.clientOrderId(12L, "short-cycle"), "CLOSE");
        verify(tradeNotifications).notifyProtectionFailure(3L, 12L, 1L, "SHORT", "BTCUSDT",
            "止损触发条件已达到，交易所拒绝立即触发的保护单，已转入统一市价平仓执行队列");
        verify(stateService, never()).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", true);
    }

    @Test
    void doesNotRouteAnImmediateStopIntoAReplacementPositionCycle() {
        var initialPosition = position(12L, "SHORT");
        var refreshedPosition = position(12L, "SHORT");
        refreshedPosition.setQuantity(new BigDecimal("0.7"));
        var initialState = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        initialState.setPositionId(12L);
        initialState.setPositionCycleKey("short-cycle");
        initialState.setPositionQty(BigDecimal.ONE);
        var refreshedState = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        refreshedState.setPositionId(12L);
        refreshedState.setPositionCycleKey("replacement-cycle");
        refreshedState.setPositionQty(new BigDecimal("0.7"));
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, initialPosition,
                new BigDecimal("0.03"), initialState),
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, refreshedPosition,
                new BigDecimal("0.03"), refreshedState));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        doThrow(new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-2021,
            "Order would immediately trigger."))
            .when(protectionService).ensureMarginHardStop(3L, initialPosition, new BigDecimal("0.03"), true);

        assertThrows(org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException.class,
            () -> coordinator.ensureHardStop(1L, "SHORT"));

        verify(resolver, times(2)).requireProtectionPositionForRecovery(1L, "SHORT");
        verify(hedgeCloseService, never()).beginLegClose(anyLong(), anyString(), anyLong(), anyString(),
            any(BigDecimal.class), anyString(), anyString(), anyString());
        verify(stateService).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", true);
    }

    @Test
    void confirmedHedgeRungAndTriggerCannotRegressWhenPeakStateIsStale() {
        var position = position(12L, "SHORT");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setEntryPrice(new BigDecimal("100")); state.setDirection("SHORT"); state.setPositionCycleKey("short-cycle");
        state.setInitialPositionQty(new BigDecimal("2")); state.setFrozenLeverage(5);
        state.setMaximumReturnRate(new BigDecimal("5")); state.setConfirmedProtectionStep(3); state.setStopLossPrice(new BigDecimal("96"));
        state.setFirstTakeProfitTriggered(true);
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, position, new BigDecimal("0.04"), state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isHardStopWorking(3L, position)).thenReturn(true);
        when(protectionService.confirmedProtectionStep(3L, position, "DUAL_HEDGE_STEP_SL")).thenReturn(3);
        when(stateService.confirmHedgeProtectionStep(state, 3, new BigDecimal("96"))).thenReturn(1);
        assertTrue(coordinator.ensureHardStop(1L, "SHORT"));
        verify(protectionService).syncStrategyProtections(eq(3L), eq(position), eq(new BigDecimal("2")),
            argThat(signals -> signals.getFirst().stepIndex() == 3 && signals.getFirst().triggerPrice().compareTo(new BigDecimal("96")) == 0), eq(true));
    }

    @Test
    void triggeringFirstProfitDoesNotSendHardStopFailureAfterConfirmedHardStop() {
        var longPosition = position(11L, "LONG");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setEntryPrice(new BigDecimal("100")); state.setPositionCycleKey("long-cycle");
        state.setInitialPositionQty(new BigDecimal("2")); state.setFirstTakeProfitTargetQty(BigDecimal.ONE);
        state.setFrozenLeverage(10);
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03"), state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isHardStopWorking(3L, longPosition)).thenReturn(true);
        doThrow(new org.dromara.quant.protection.ProtectionExecutionPendingException())
            .when(protectionService).syncStrategyProtections(eq(3L), eq(longPosition), any(), anyList(), any(), any(), eq(true), anyBoolean());
        assertThrows(org.dromara.quant.protection.ProtectionExecutionPendingException.class, () -> coordinator.ensureHardStop(1L, "LONG"));
        verify(stateService).updateHedgeProtectionRecoveryByCycle(21L, 11L, "long-cycle", true);
        verify(tradeNotifications).notifyProtectionFailure(eq(3L), eq(11L), eq(1L), eq("LONG"), eq("BTCUSDT"),
            startsWith("硬止损已确认，其他保护待核验："));
        verifyNoInteractions(hedgeCloseService);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs={500L, 20000L, -1000L})
    void onlyRecentVerifiedFirstProfitWithHardStopConfirmedGetsSettlementGrace(long ageMillis) {
        var longPosition = position(11L, "LONG");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setEntryPrice(new BigDecimal("100")); state.setPositionCycleKey("long-cycle");
        state.setInitialPositionQty(new BigDecimal("2")); state.setFirstTakeProfitTargetQty(BigDecimal.ONE); state.setFrozenLeverage(10);
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03"), state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isHardStopWorking(3L, longPosition)).thenReturn(true);
        doThrow(new org.dromara.quant.protection.ProtectionExecutionPendingException("first profit confirmed", System.currentTimeMillis()-ageMillis))
            .when(protectionService).syncStrategyProtections(eq(3L), eq(longPosition), any(), anyList(), any(), any(), eq(true), anyBoolean());
        assertThrows(org.dromara.quant.protection.ProtectionExecutionPendingException.class, () -> coordinator.ensureHardStop(1L, "LONG"));
        verify(stateService).updateHedgeProtectionRecoveryByCycle(21L, 11L, "long-cycle", true);
        verify(tradeNotifications, times(ageMillis==500L ? 0 : 1)).notifyProtectionFailure(any(), any(), any(), any(), any(), any());
        verifyNoInteractions(hedgeCloseService);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs={500L, 20000L, -1000L, 0L})
    void onlyRecentExactFullProtectionFillGetsSettlementGraceWithoutDroppingRecoveryFence(long ageMillis) {
        var position = position(11L, "LONG");
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setPositionCycleKey("long-cycle");
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L,position,new BigDecimal("0.03"),state));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.ensureMarginHardStop(3L,position,new BigDecimal("0.03"),true)).thenThrow(
            new org.dromara.quant.protection.ProtectionOrderService.ConfirmedFullProtectionSettlementPendingException(
                ageMillis == 0L ? 0L : System.currentTimeMillis()-ageMillis));
        assertThrows(org.dromara.quant.protection.ProtectionExecutionPendingException.class, () -> coordinator.ensureHardStop(1L,"LONG"));
        verify(stateService).updateHedgeProtectionRecoveryByCycle(21L,11L,"long-cycle",true);
        verify(tradeNotifications,times(ageMillis==500L ? 0 : 1)).notifyProtectionFailure(any(),any(),any(),any(),any(),any());
        verifyNoInteractions(hedgeCloseService);
    }

    @Test
    void keepsOnlyTheManagedLegBlockedWhenItsHardStopCannotBeConfirmed() {
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04")));
        when(protectionService.isHardStopWorking(3L, shortPosition)).thenReturn(false);
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));

        assertThrows(IllegalStateException.class, () -> coordinator.ensureHardStop(1L, "SHORT"));

        verify(stateService).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", true);
        verify(tradeNotifications).notifyProtectionFailure(3L, 12L, 1L, "SHORT", "BTCUSDT", "双向策略 SHORT 腿硬止损尚未确认，持仓保持保护阻断");
        verify(resolver, never()).requireProtectionPosition(1L, "LONG");
    }


    @Test
    void rejectsPaperModeBeforeSubmittingSingleLegProtection() {
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04")));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("PAPER"));

        assertThrows(IllegalArgumentException.class, () -> coordinator.ensureHardStop(1L, "SHORT"));

        verify(protectionService, never()).ensureMarginHardStop(
            anyLong(), any(QuantPosition.class), any(BigDecimal.class), anyBoolean());
        verify(stateService).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", true);
        verifyNoInteractions(tradeNotifications);
    }

    @Test
    void keepsRoundBlockedWhenLongProtectionIsNotConfirmed() {
        var longPosition = position(11L, "LONG");
        when(resolver.requireProtectionPosition(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03")));
        when(protectionService.isHardStopWorking(3L, longPosition)).thenReturn(false);

        assertThrows(IllegalStateException.class, () -> coordinator.ensureBothHardStops(1L, true));

        verify(protectionService).ensureMarginHardStop(3L, longPosition, new BigDecimal("0.03"), true);
        verify(stateService).updateHedgeProtectionRecoveryByCycle(21L, 11L, "long-cycle", true);
        verify(tradeNotifications).notifyProtectionFailure(3L, 11L, 1L, "LONG", "BTCUSDT", "双向策略 LONG 腿硬止损尚未确认，轮次保持保护阻断");
        verify(resolver, never()).requireProtectionPosition(1L, "SHORT");
    }

    @Test
    void keepsRoundBlockedWhenShortProtectionIsNotConfirmed() {
        var longPosition = position(11L, "LONG");
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPosition(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03")));
        when(resolver.requireProtectionPosition(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04")));
        when(protectionService.isHardStopWorking(3L, longPosition)).thenReturn(true);
        when(protectionService.isHardStopWorking(3L, shortPosition)).thenReturn(false);

        assertThrows(IllegalStateException.class, () -> coordinator.ensureBothHardStops(1L, true));

        verify(protectionService).ensureMarginHardStop(3L, longPosition, new BigDecimal("0.03"), true);
        verify(protectionService).ensureMarginHardStop(3L, shortPosition, new BigDecimal("0.04"), true);
        verify(stateService).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", true);
    }

    @Test
    void recoveryOnlyConfirmsExistingOrdersAndClearsFlagsAfterExchangeConfirmation() {
        var longPosition = position(11L, "LONG");
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03")));
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04")));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isSingleHardStopWorking(3L, longPosition)).thenReturn(true);
        when(protectionService.isSingleHardStopWorking(3L, shortPosition)).thenReturn(true);

        var result = coordinator.reconcileExistingHardStops(1L);

        assertTrue(result.ready());
        verify(stateService).updateHedgeProtectionRecoveryByCycle(21L, 11L, "long-cycle", false);
        verify(stateService).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", false);
        verify(protectionService, never()).ensureMarginHardStop(
            anyLong(), any(QuantPosition.class), any(BigDecimal.class), anyBoolean());
    }

    @Test
    void recoveryKeepsOnlyUnconfirmedLegBlockedAndNeverResubmits() {
        var longPosition = position(11L, "LONG");
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03")));
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04")));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isSingleHardStopWorking(3L, longPosition)).thenReturn(true);
        when(protectionService.isSingleHardStopWorking(3L, shortPosition)).thenReturn(false);

        var result = coordinator.reconcileExistingHardStops(1L);

        assertFalse(result.ready());
        assertTrue(result.longProtected());
        assertFalse(result.shortProtected());
        verify(stateService).updateHedgeProtectionRecoveryByCycle(21L, 11L, "long-cycle", false);
        verify(stateService).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", true);
        verify(protectionService, never()).ensureMarginHardStop(
            anyLong(), any(QuantPosition.class), any(BigDecimal.class), anyBoolean());
    }

    @Test
    void recoveryKeepsOnlyLongLegBlockedWhenShortProtectionIsConfirmed() {
        var longPosition = position(11L, "LONG");
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03")));
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04")));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("LIVE"));
        when(protectionService.isSingleHardStopWorking(3L, longPosition)).thenReturn(false);
        when(protectionService.isSingleHardStopWorking(3L, shortPosition)).thenReturn(true);

        var result = coordinator.reconcileExistingHardStops(1L);

        assertFalse(result.ready());
        assertFalse(result.longProtected());
        assertTrue(result.shortProtected());
        verify(stateService).updateHedgeProtectionRecoveryByCycle(21L, 11L, "long-cycle", true);
        verify(stateService).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", false);
        verify(protectionService).isSingleHardStopWorking(3L, longPosition);
        verify(protectionService).isSingleHardStopWorking(3L, shortPosition);
        verify(protectionService, never()).ensureMarginHardStop(
            anyLong(), any(QuantPosition.class), any(BigDecimal.class), anyBoolean());
    }

    @Test
    void recoveryContinuesWithShortWhenLongRecoveryStatePersistenceFails() {
        var longPosition = position(11L, "LONG");
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03")));
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04")));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isSingleHardStopWorking(3L, longPosition)).thenReturn(true);
        when(protectionService.isSingleHardStopWorking(3L, shortPosition)).thenReturn(true);
        doThrow(new IllegalStateException("LONG保护状态持久化失败"))
            .when(stateService).updateHedgeProtectionRecoveryByCycle(21L, 11L, "long-cycle", false);

        var result = coordinator.reconcileExistingHardStops(1L);

        assertFalse(result.ready());
        assertFalse(result.longProtected());
        assertTrue(result.shortProtected());
        verify(protectionService).isSingleHardStopWorking(3L, longPosition);
        verify(protectionService).isSingleHardStopWorking(3L, shortPosition);
        verify(stateService).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", false);
    }

    @Test
    void recoveryContinuesWithShortWhenLongPositionResolutionFails() {
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG"))
            .thenThrow(new DualHedgeProtectionPositionResolver.PositionConflictException(1L, "LONG", "identity conflict"));
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04")));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isSingleHardStopWorking(3L, shortPosition)).thenReturn(true);

        var result = coordinator.reconcileExistingHardStops(1L);

        assertFalse(result.ready());
        assertFalse(result.longProtected());
        assertTrue(result.shortProtected());
        verify(stateService).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", false);
        verify(protectionService).isSingleHardStopWorking(3L, shortPosition);
    }

    @Test
    void recoveryContinuesWithLongWhenShortPositionResolutionFails() {
        var longPosition = position(11L, "LONG");
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03")));
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT"))
            .thenThrow(new DualHedgeProtectionPositionResolver.PositionConflictException(1L, "SHORT", "identity conflict"));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("TESTNET"));
        when(protectionService.isSingleHardStopWorking(3L, longPosition)).thenReturn(true);

        var result = coordinator.reconcileExistingHardStops(1L);

        assertFalse(result.ready());
        assertTrue(result.longProtected());
        assertFalse(result.shortProtected());
        verify(stateService).updateHedgeProtectionRecoveryByCycle(21L, 11L, "long-cycle", false);
        verify(protectionService).isSingleHardStopWorking(3L, longPosition);
    }

    @Test
    void keepsLongLegRecoveryBlockedWhenShortPositionResolutionFails() {
        var longPosition = position(11L, "LONG");
        when(resolver.requireProtectionPosition(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03")));
        when(protectionService.isHardStopWorking(3L, longPosition)).thenReturn(true);
        when(resolver.requireProtectionPosition(1L, "SHORT"))
            .thenThrow(new DualHedgeProtectionPositionResolver.PositionConflictException(1L, "SHORT", "identity conflict"));

        assertThrows(DualHedgeProtectionPositionResolver.PositionConflictException.class,
            () -> coordinator.ensureBothHardStops(1L, true));

        verify(protectionService).ensureMarginHardStop(3L, longPosition, new BigDecimal("0.03"), true);
        verify(stateService).updateHedgeProtectionRecoveryByCycle(21L, 11L, "long-cycle", true);
    }

    @Test
    void rejectsPaperModeAndMissingRoundBeforeResolvingPositions() {
        assertThrows(IllegalArgumentException.class, () -> coordinator.ensureBothHardStops(1L, false));
        assertThrows(IllegalArgumentException.class, () -> coordinator.ensureBothHardStops(null, true));
        verifyNoInteractions(resolver, protectionService, stateService);
    }


    @Test
    void paperRecoveryNeverQueriesOrCancelsExchangeProtectionOrders() {
        var longPosition = position(11L, "LONG");
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03")));
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT"))
            .thenThrow(new DualHedgeProtectionPositionResolver.PositionConflictException(1L, "SHORT", "not open"));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("PAPER"));

        var result = coordinator.reconcileExistingHardStops(1L);

        assertFalse(result.ready());
        assertFalse(result.longProtected());
        verify(protectionService, never()).isSingleHardStopWorking(anyLong(), any(QuantPosition.class));
        verify(protectionService, never()).ensureMarginHardStop(anyLong(), any(QuantPosition.class), any(BigDecimal.class), anyBoolean());
        verify(stateService).updateHedgeProtectionRecoveryByCycle(21L, 11L, "long-cycle", true);
    }


    @Test
    void paperRecoveryBlocksBothConfirmedLegsWithoutExchangeProtectionCalls() {
        var longPosition = position(11L, "LONG");
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(21L, longPosition, new BigDecimal("0.03")));
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(22L, shortPosition, new BigDecimal("0.04")));
        when(executionService.requireRuntimeCredential(3L)).thenReturn(credential("PAPER"));

        var result = coordinator.reconcileExistingHardStops(1L);

        assertFalse(result.ready());
        assertFalse(result.longProtected());
        assertFalse(result.shortProtected());
        verify(executionService, times(2)).requireRuntimeCredential(3L);
        verify(protectionService, never()).isSingleHardStopWorking(anyLong(), any(QuantPosition.class));
        verify(protectionService, never()).ensureMarginHardStop(anyLong(), any(QuantPosition.class), any(BigDecimal.class), anyBoolean());
        verify(stateService).updateHedgeProtectionRecoveryByCycle(21L, 11L, "long-cycle", true);
        verify(stateService).updateHedgeProtectionRecoveryByCycle(22L, 12L, "short-cycle", true);
    }


    @Test
    void recoveryNotifiesWhenPositionFactsCannotBeResolvedButRoundIdentityIsKnown() {
        when(resolver.requireProtectionPositionForRecovery(1L, "LONG"))
            .thenThrow(new DualHedgeProtectionPositionResolver.PositionConflictException(
                1L, "LONG", 3L, 11L, "BTCUSDT", "position state identity conflict"));
        when(resolver.requireProtectionPositionForRecovery(1L, "SHORT"))
            .thenThrow(new DualHedgeProtectionPositionResolver.PositionConflictException(1L, "SHORT", "not open"));

        var result = coordinator.reconcileExistingHardStops(1L);

        assertFalse(result.ready());
        assertFalse(result.longProtected());
        assertFalse(result.shortProtected());
        verify(tradeNotifications).notifyProtectionFailure(
            3L, 11L, 1L, "LONG", "BTCUSDT",
            "双向策略保护持仓身份校验失败: roundId=1, legKey=LONG, reason=position state identity conflict");
        verifyNoMoreInteractions(tradeNotifications);
    }

    private RuntimeCredentialSnapshot credential(String runMode) {
        return new RuntimeCredentialSnapshot(3L, runMode, "0", 1L);
    }

    private QuantPosition position(Long id, String side) {
        var position = new QuantPosition();
        position.setId(id);
        position.setCredentialId(3L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide(side);
        position.setQuantity(BigDecimal.ONE);
        position.setEntryPrice(new BigDecimal("60000"));
        position.setProtectionCycleKey(side.toLowerCase() + "-cycle");
        return position;
    }
}
