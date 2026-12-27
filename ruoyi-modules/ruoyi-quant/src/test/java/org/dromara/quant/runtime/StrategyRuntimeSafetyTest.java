package org.dromara.quant.runtime;

import org.dromara.quant.strategy.spi.StrategyProtectionPolicy;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.ProtectionExecutionPendingException;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseRenewalService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.execution.StrategyManualCloseProtectionFillService;
import org.dromara.quant.runtime.execution.StrategyRuntimeExecutionService;
import org.dromara.quant.runtime.execution.StrategyRuntimeNotificationService;
import org.dromara.quant.runtime.execution.StrategyRuntimePendingStateService;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.EntryMaSnapshot;
import org.dromara.quant.runtime.internal.MarketRuntime;
import org.dromara.quant.runtime.internal.StrategyRuntimeCalculations;
import org.dromara.quant.runtime.internal.StrategyRuntimeCallbacks;
import org.dromara.quant.runtime.lifecycle.StrategyRuntimeDeletionGuardService;
import org.dromara.quant.runtime.lifecycle.StrategyRuntimeShutdownService;
import org.dromara.quant.runtime.lifecycle.StrategySymbolRuntimeToggleService;
import org.dromara.quant.runtime.market.StrategyEntryMarketDataService;
import org.dromara.quant.runtime.market.StrategyMarketDataReadinessService;
import org.dromara.quant.runtime.market.StrategyRuntimeContextService;
import org.dromara.quant.runtime.market.StrategyRuntimeDecisionService;
import org.dromara.quant.runtime.position.StrategyPositionPerformanceService;
import org.dromara.quant.runtime.position.StrategyRuntimePositionService;
import org.dromara.quant.runtime.position.StrategyRuntimePositionSettlementService;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionCalculations;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionCleanupService;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionService;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionStatusService;
import org.dromara.quant.runtime.recovery.PendingExecutionSnapshot;
import org.dromara.quant.runtime.recovery.StrategyClosedProtectionCleanupRecoveryService;
import org.dromara.quant.runtime.recovery.StrategyManualCloseReservationFacts;
import org.dromara.quant.runtime.recovery.StrategyPendingExecutionProofEvaluator;
import org.dromara.quant.runtime.recovery.StrategyPendingOrderFacts;
import org.dromara.quant.runtime.recovery.StrategyRuntimeExecutionRecoveryService;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.runtime.telemetry.StrategyPositionPerformanceHub;
import org.dromara.quant.runtime.telemetry.StrategyRuntimeTelemetryService;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetry;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetryHub;
import org.dromara.quant.strategy.*;
import org.dromara.quant.strategy.klineslope.KlineSlopeRateStrategy;
import org.dromara.quant.strategy.macross.MaCrossStepStrategy;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("dev")
class StrategyRuntimeSafetyTest {
    @Test
    void protectionTargetKeyIsStableAcrossSignalOrderAndNormalizesDecimalScale() {
        var first = new ProtectionSignal("TAKE_PROFIT", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"),
            ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("110.00"), "first");
        var second = new ProtectionSignal("STOP_LOSS", "STOP_MARKET", BigDecimal.ONE,
            ProtectionSignal.QuantityBase.CURRENT, null, "stop");
        String expected = StrategyRuntimeProtectionCalculations.buildProtectionTargetKey(9L, "LONG", new BigDecimal("2.000"),
            List.of(first, second));

        assertEquals(expected, StrategyRuntimeProtectionCalculations.buildProtectionTargetKey(9L, "LONG", new BigDecimal("2"),
            List.of(second, first)));
        assertTrue(expected.contains("TAKE_PROFIT_MARKET"));
        assertTrue(expected.contains(":null"));
        assertNotEquals(expected, StrategyRuntimeProtectionCalculations.buildProtectionTargetKey(9L, "SHORT", new BigDecimal("2"),
            List.of(first, second)));
    }

    @Test
    void closingSubscriptionsContinuesAfterOneHandleFailsAndDoesNotCloseTwice() {
        ActiveRuntime runtime = new ActiveRuntime(mock(QuantStrategyInstance.class), mock(QuantStrategy.class),
            mock(QuantStrategySymbol.class), mock(QuantCredential.class), mock(QuantSymbol.class),
            mock(StrategyPlugin.class), Map.of(), new MarketRuntime());
        List<String> closed = new ArrayList<>();
        synchronized (runtime) {
            runtime.registerMarketSubscription(() -> {
                closed.add("market");
                throw new IllegalStateException("market handle failed");
            });
            runtime.registerProtectionMarkSubscription(() -> closed.add("protection-mark"));
            runtime.registerEntryMaSubscription(() -> closed.add("entry-ma"));
            runtime.registerUserSubscription(() -> closed.add("user"));

            runtime.closeSubscriptions();
            runtime.closeSubscriptions();
        }
        assertEquals(List.of("market", "protection-mark", "entry-ma", "user"), closed);
        assertFalse(runtime.hasEntryMaSubscription());
    }

    @Test
    void protectionDegradedClearsOnlyAfterClosedPositionAndRecoveryCleanupAreConfirmed() {
        ActiveRuntime runtime = new ActiveRuntime(
            mock(QuantStrategyInstance.class),
            mock(QuantStrategy.class),
            mock(QuantStrategySymbol.class),
            mock(QuantCredential.class),
            mock(QuantSymbol.class),
            mock(StrategyPlugin.class),
            Map.of(),
            new MarketRuntime());
        var state = new QuantStrategyPositionState();
        state.setStatus("CLOSED");
        runtime.state = state;
        runtime.protection.setDegraded(true);

        var service = new StrategyRuntimeProtectionStatusService(
            mock(StrategyPositionStateService.class),
            mock(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class));

        runtime.protection.setCleanupPending(true);
        service.clearProtectionDegradedAfterConfirmedFlat(runtime);
        assertTrue(runtime.protection.isDegraded());

        runtime.protection.setCleanupPending(false);
        ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(runtime.protection, "protectionSyncing")).set(true);
        service.clearProtectionDegradedAfterConfirmedFlat(runtime);
        assertTrue(runtime.protection.isDegraded());

        ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(runtime.protection, "protectionSyncing")).set(false);
        state.setPendingAction("CLOSE");
        service.clearProtectionDegradedAfterConfirmedFlat(runtime);
        assertTrue(runtime.protection.isDegraded());

        state.setPendingAction(null);
        service.clearProtectionDegradedAfterConfirmedFlat(runtime);
        assertFalse(runtime.protection.isDegraded());
    }

    @Test
    void hardStopRatioUsesFrozenThenSnapshotThenConfiguredFallbackPriority() {
        BigDecimal frozen = new BigDecimal("0.11");
        BigDecimal snapshot = new BigDecimal("0.12");
        BigDecimal strategyDefault = new BigDecimal("0.13");
        BigDecimal strategyStop = new BigDecimal("0.14");
        BigDecimal symbolMargin = new BigDecimal("0.15");
        BigDecimal strategyMargin = new BigDecimal("0.16");

        assertEquals(frozen, StrategyRuntimeProtectionCalculations.resolveHardStopRatio(frozen, snapshot, strategyDefault,
            strategyStop, symbolMargin, strategyMargin));
        assertEquals(snapshot, StrategyRuntimeProtectionCalculations.resolveHardStopRatio(BigDecimal.ZERO, snapshot, strategyDefault,
            strategyStop, symbolMargin, strategyMargin));
        assertEquals(strategyDefault, StrategyRuntimeProtectionCalculations.resolveHardStopRatio(null, null, strategyDefault,
            strategyStop, symbolMargin, strategyMargin));
        assertEquals(strategyStop, StrategyRuntimeProtectionCalculations.resolveHardStopRatio(null, null, BigDecimal.ZERO,
            strategyStop, symbolMargin, strategyMargin));
        assertEquals(symbolMargin, StrategyRuntimeProtectionCalculations.resolveHardStopRatio(null, null, null,
            null, symbolMargin, strategyMargin));
        assertEquals(strategyMargin, StrategyRuntimeProtectionCalculations.resolveHardStopRatio(null, null, null,
            null, null, strategyMargin));
        assertNull(StrategyRuntimeProtectionCalculations.resolveHardStopRatio(null, null, null, null, null, BigDecimal.ZERO));
    }

    private void closeRuntime(Fixture fixture) {
        Object shutdownService = fixture.dependencies.get(StrategyRuntimeShutdownService.class);
        ReflectionTestUtils.invokeMethod(shutdownService, "closeRuntime", fixture.runtime);
    }
    @Test
    void closedProtectionCleanupRequiresProtectionRecoverySourceNotOrdinaryRecovery() {
        var state = new QuantStrategyPositionState();
        state.setStatus("CLOSED");
        state.setPositionQty(BigDecimal.ZERO);
        state.setRecoveryRequired(true);
        state.setProtectionRecoveryRequired(true);
        state.setOtherRecoveryRequired(false);
        state.setOtherUnsafeRecovery(false);

        assertTrue(StrategyClosedProtectionCleanupRecoveryService.hasProtectionRecoverySource(state));
        assertEquals("PROTECTION_CLEANUP_RECOVERY_REQUIRED",
            StrategyRuntimeDecisionService.entryRecoveryBlockCode(state));
        assertTrue(StrategyRuntimeDecisionService.shouldRequestEntryRecoveryVerification(state, false));
        assertFalse(StrategyRuntimeDecisionService.shouldRequestEntryRecoveryVerification(state, true));

        state.setOtherRecoveryRequired(true);
        assertEquals("RECOVERY_REQUIRED", StrategyRuntimeDecisionService.entryRecoveryBlockCode(state));

        var ordinaryRecovery = new QuantStrategyPositionState();
        ordinaryRecovery.setRecoveryRequired(true);
        ordinaryRecovery.setUnsafeRecovery(true);
        assertFalse(StrategyClosedProtectionCleanupRecoveryService.hasProtectionRecoverySource(ordinaryRecovery));
        ordinaryRecovery.setProtectionUnsafeRecovery(true);
        assertTrue(StrategyClosedProtectionCleanupRecoveryService.hasProtectionRecoverySource(ordinaryRecovery));
    }

    @Test
    void provesCloseWasNotExecutedOnlyWithCompleteNoTradeAndUnchangedPositionFacts() {
        Instant attempt = Instant.parse("2026-11-20T09:23:23Z");
        Instant from = attempt.minusSeconds(1);
        Instant to = attempt.plusSeconds(30);
        BigDecimal quantity = new BigDecimal("1264695");
        var position = new ExchangeGateway.PositionSnapshot("JCTUSDT", "BOTH", quantity.negate(),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
            10, null, null);
        var preAttemptTrade = new ExchangeGateway.TradeSnapshot("JCTUSDT", 1L, 11L, "SELL",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, attempt.minusMillis(500));

        var proof = StrategyPendingExecutionProofEvaluator.evaluatePendingCloseNotExecutedProof(
            "JCTUSDT", "SHORT", quantity, new ExchangeGateway.PositionMode(false),
            List.of(), List.of(preAttemptTrade), List.of(position), attempt, from, to);

        assertTrue(proof.proven());
        assertEquals("NO_TRADE_AFTER_CLOSE_ATTEMPT", proof.reason());
    }

    @Test
    void rejectsCloseNonExecutionProofWhenAnyPostAttemptTradeExists() {
        Instant attempt = Instant.parse("2026-11-20T09:23:23Z");
        Instant from = attempt.minusSeconds(1);
        Instant to = attempt.plusSeconds(30);
        BigDecimal quantity = new BigDecimal("100");
        var position = new ExchangeGateway.PositionSnapshot("JCTUSDT", "BOTH", quantity.negate(),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
            10, null, null);
        var postAttemptTrade = new ExchangeGateway.TradeSnapshot("JCTUSDT", 2L, 12L, "BUY",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, attempt.plusMillis(1));

        var proof = StrategyPendingExecutionProofEvaluator.evaluatePendingCloseNotExecutedProof(
            "JCTUSDT", "SHORT", quantity, new ExchangeGateway.PositionMode(false),
            List.of(), List.of(postAttemptTrade), List.of(position), attempt, from, to);

        assertFalse(proof.proven());
        assertEquals("TRADE_AFTER_CLOSE_ATTEMPT", proof.reason());
    }

    @Test
    void matchesHedgeModePositionByPositionSideRatherThanQuantitySign() {
        Instant attempt = Instant.parse("2026-11-20T09:23:23Z");
        Instant from = attempt.minusSeconds(1);
        Instant to = attempt.plusSeconds(30);
        BigDecimal quantity = new BigDecimal("100");
        var hedgeShort = new ExchangeGateway.PositionSnapshot("JCTUSDT", "SHORT", quantity,
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
            10, null, null);

        var proof = StrategyPendingExecutionProofEvaluator.evaluatePendingCloseNotExecutedProof(
            "JCTUSDT", "SHORT", quantity, new ExchangeGateway.PositionMode(true),
            List.of(), List.of(), List.of(hedgeShort), attempt, from, to);

        assertTrue(proof.proven());
    }

    @Test
    void rejectsCloseNonExecutionProofWhenPositionOrOrdersAreNotUnambiguous() {
        Instant attempt = Instant.parse("2026-11-20T09:23:23Z");
        Instant from = attempt.minusSeconds(1);
        Instant to = attempt.plusSeconds(30);
        BigDecimal quantity = new BigDecimal("100");
        var changedPosition = new ExchangeGateway.PositionSnapshot("JCTUSDT", "BOTH", new BigDecimal("-99"),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
            10, null, null);

        var changed = StrategyPendingExecutionProofEvaluator.evaluatePendingCloseNotExecutedProof(
            "JCTUSDT", "SHORT", quantity, new ExchangeGateway.PositionMode(false),
            List.of(), List.of(), List.of(changedPosition), attempt, from, to);
        var activeOrder = StrategyPendingExecutionProofEvaluator.evaluatePendingCloseNotExecutedProof(
            "JCTUSDT", "SHORT", quantity, new ExchangeGateway.PositionMode(false),
            java.util.Collections.singletonList(null), List.of(),
            List.of(new ExchangeGateway.PositionSnapshot("JCTUSDT", "BOTH", quantity.negate(),
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                10, null, null)), attempt, from, to);
        var unknownTrades = StrategyPendingExecutionProofEvaluator.evaluatePendingCloseNotExecutedProof(
            "JCTUSDT", "SHORT", quantity, new ExchangeGateway.PositionMode(false),
            List.of(), null,
            List.of(new ExchangeGateway.PositionSnapshot("JCTUSDT", "BOTH", quantity.negate(),
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                10, null, null)), attempt, from, to);

        assertFalse(changed.proven());
        assertEquals("POSITION_QUANTITY_OR_DIRECTION_CHANGED", changed.reason());
        assertFalse(activeOrder.proven());
        assertEquals("OPEN_ORDERS_PRESENT", activeOrder.reason());
        assertFalse(unknownTrades.proven());
        assertEquals("TRADE_HISTORY_UNKNOWN", unknownTrades.reason());
    }

    @Test
    void reportsTheFirstFailedEntryProtectionProofCondition() {
        assertEquals("RUNTIME_CLOSED", StrategyRuntimeProtectionService.entryProtectionProofStateFailureReason(
            true, true, true, false, 1L, 2L, "cycle-a", "cycle-b"));
        assertEquals("POSITION_EXISTS", StrategyRuntimeProtectionService.entryProtectionProofStateFailureReason(
            false, true, true, false, 1L, 2L, "cycle-a", "cycle-b"));
        assertEquals("PENDING_ACTION", StrategyRuntimeProtectionService.entryProtectionProofStateFailureReason(
            false, false, true, false, 1L, 2L, "cycle-a", "cycle-b"));
        assertEquals("POSITION_FACTS_NOT_READY", StrategyRuntimeProtectionService.entryProtectionProofStateFailureReason(
            false, false, false, false, 1L, 2L, "cycle-a", "cycle-b"));
        assertEquals("GENERATION_CHANGED", StrategyRuntimeProtectionService.entryProtectionProofStateFailureReason(
            false, false, false, true, 1L, 2L, "cycle-a", "cycle-b"));
        assertEquals("CYCLE_CHANGED", StrategyRuntimeProtectionService.entryProtectionProofStateFailureReason(
            false, false, false, true, 1L, 1L, "cycle-a", "cycle-b"));
        assertNull(StrategyRuntimeProtectionService.entryProtectionProofStateFailureReason(
            false, false, false, true, 1L, 1L, "cycle-a", "cycle-a"));
    }

    @Test
    void distinguishesUnavailableAndChangedProtectionProofLeaseEpoch() {
        assertEquals("LEASE_EPOCH_UNAVAILABLE", StrategyRuntimeProtectionService.entryProtectionProofLeaseFailureReason(7L, null));
        assertEquals("LEASE_EPOCH_CHANGED", StrategyRuntimeProtectionService.entryProtectionProofLeaseFailureReason(7L, 8L));
        assertNull(StrategyRuntimeProtectionService.entryProtectionProofLeaseFailureReason(7L, 7L));
    }

    @Test
    void identifiesStaleOrUnavailableTradeFeedForProtectionFallback() {
        Instant now = Instant.parse("2026-11-09T12:00:00Z");

        assertTrue(StrategyRuntimeDecisionService.isMarketPriceStale(false, true, now, now, 5_000L));
        assertTrue(StrategyRuntimeDecisionService.isMarketPriceStale(true, false, now, now, 5_000L));
        assertTrue(StrategyRuntimeDecisionService.isMarketPriceStale(true, true, null, now, 5_000L));
        assertTrue(StrategyRuntimeDecisionService.isMarketPriceStale(true, true, now.minusMillis(5_001), now, 5_000L));
        assertTrue(StrategyRuntimeDecisionService.isMarketPriceStale(true, true, now.plusMillis(1), now, 5_000L));
        assertFalse(StrategyRuntimeDecisionService.isMarketPriceStale(true, true, now.minusMillis(5_000), now, 5_000L));
    }

    @Test
    void mapsExchangeCloseTimeToTheOwningKlineForSupportedIntervals() {
        assertEquals(Instant.parse("2026-10-17T08:00:00Z"), StrategyRuntimeCalculations.klineOpenAt(Instant.parse("2026-10-17T08:14:59.999Z"), "15m"));
        assertEquals(Instant.parse("2026-10-17T00:00:00Z"), StrategyRuntimeCalculations.klineOpenAt(Instant.parse("2026-10-17T23:59:59Z"), "1d"));
        assertEquals(Instant.parse("2026-10-01T00:00:00Z"), StrategyRuntimeCalculations.klineOpenAt(Instant.parse("2026-10-19T00:00:00Z"), "1M"));
        assertNull(StrategyRuntimeCalculations.klineOpenAt(Instant.now(), "unsupported"));
    }

    @Test
    void confirmedPartialCloseUsesSharedPostCloseStateTransition() throws Exception {
        Fixture f = fixture();
        try {
            Instant closeCandle = Instant.parse("2026-12-05T10:15:00Z");
            var runtime = f.runtime;
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(runtime, "state");
            state.setPendingAction("TAKE_PROFIT");
            state.setPendingIdempotencyKey("exit-attempt-1");
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            var remaining = new QuantPosition();
            remaining.setId(4L);
            remaining.setSymbol("BTCUSDT");
            remaining.setPositionSide("LONG");
            remaining.setEntryPrice(new BigDecimal("100"));
            remaining.setQuantity(new BigDecimal("0.5"));
            ReflectionTestUtils.setField(runtime, "position", remaining);

            Boolean completed = ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionSettlementService.class), "completeConfirmedClose", runtime, closeCandle, "LONG",
                new BigDecimal("0.5"), new BigDecimal("100"), new BigDecimal("110"), new BigDecimal("5"), new BigDecimal("0.1"),
                "TAKE_PROFIT", "partial close", true, new BigDecimal("0.5"));

            assertTrue(completed);
            assertEquals("OPEN", state.getStatus());
            assertEquals(new BigDecimal("0.5"), state.getPositionQty());
            assertTrue(state.getFirstTakeProfitTriggered());
            assertNull(state.getPendingIdempotencyKey());
            assertFalse(state.getRecoveryRequired());
            assertFalse(state.getUnsafeRecovery());
            verify((StrategyPositionStateService) f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class)).save(state);
        } finally {
            closeRuntime(f);
        }
    }

    @Test
    void partialPositionReconciliationUpdatesRemainingQuantityWithoutChangingInitialQuantity() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = f.runtime;
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(runtime, "state");
            state.setPositionId(4L);
            state.setPositionCycleKey("cycle-1");
            state.setInitialPositionQty(new BigDecimal("1.0"));
            state.setPositionQty(BigDecimal.ONE);
            state.setStatus("OPEN");
            var remaining = new QuantPosition();
            remaining.setId(4L);
            remaining.setSymbol("BTCUSDT");
            remaining.setPositionSide("LONG");
            remaining.setEntryPrice(new BigDecimal("100"));
            remaining.setQuantity(new BigDecimal("0.4"));
            ReflectionTestUtils.setField(runtime, "position", remaining);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionService.class), "syncRuntimeStateWithPosition", runtime);

            assertEquals(new BigDecimal("0.4"), state.getPositionQty());
            assertEquals(new BigDecimal("1.0"), state.getInitialPositionQty());
            assertEquals("cycle-1", state.getPositionCycleKey());
            assertEquals(4L, state.getPositionId());
            assertEquals("OPEN", state.getStatus());
            verify((StrategyPositionStateService) f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class)).save(state);
        } finally {
            closeRuntime(f);
        }
    }

    @Test
    void externalPartialDecreasePersistsIdempotentPositionFactWithoutInventingFillPrice() throws Exception {
        Fixture f = fixture();
        try {
            var before = new QuantPosition();
            before.setId(4L);
            before.setSymbol("BTCUSDT");
            before.setPositionSide("LONG");
            before.setQuantity(BigDecimal.ONE);
            before.setUpdatedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1));
            var remaining = new QuantPosition();
            remaining.setId(4L);
            remaining.setSymbol("BTCUSDT");
            remaining.setPositionSide("LONG");
            remaining.setQuantity(new BigDecimal("0.4"));
            ReflectionTestUtils.setField(f.runtime, "position", remaining);
            var logs = mock(org.dromara.quant.decision.TradeDecisionLogService.class);
            f.dependencies.replace("decisionLogs", logs);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionSettlementService.class), "recordPositionDecrease", f.runtime, before,
                new BigDecimal("0.6"), "外部部分减仓，成交来源待确认");
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionSettlementService.class), "recordPositionDecrease", f.runtime, before,
                new BigDecimal("0.6"), "外部部分减仓，成交来源待确认");

            var captor = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.decision.DecisionLogEvent.class);
            verify(logs, org.mockito.Mockito.times(2)).record(captor.capture());
            var first = captor.getAllValues().get(0);
            var replay = captor.getAllValues().get(1);
            assertEquals("POSITION_CHANGE", first.recordType());
            assertEquals("POSITION_CONFIRMED", first.status());
            assertEquals("EXCHANGE_POSITION_CHANGE", first.reasonCode());
            assertEquals(new BigDecimal("0.6"), first.quantity());
            assertEquals("P:3:4:0.4", first.eventKey());
            assertEquals(first.eventKey(), replay.eventKey());
            assertEquals(null, first.price());
            assertEquals(null, first.averagePrice());
            assertEquals(null, first.tradeId());
            var entryGuard = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class);
            verify(entryGuard, org.mockito.Mockito.times(2)).blockClosedCandle(eq(1L), eq(3L), eq("BTCUSDT"), any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void confirmedFullCloseCleansProtectionBeforeMarkingStateClosed() throws Exception {
        Fixture f = fixture();
        try {
            Instant closeCandle = Instant.parse("2026-12-05T10:15:00Z");
            var runtime = f.runtime;
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(runtime, "state");
            state.setPendingAction("STOP_LOSS");
            state.setPendingIdempotencyKey("exit-attempt-2");
            ReflectionTestUtils.setField(runtime, "position", null);
            when(f.protection.cancelActiveProtectionOrders(3L, 4L, true)).thenReturn(true);
            when(((ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class))
                .queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
            var stateService = (StrategyPositionStateService) f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);

            Boolean completed = ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionSettlementService.class), "completeConfirmedClose", runtime, closeCandle, "LONG",
                BigDecimal.ONE, new BigDecimal("100"), new BigDecimal("90"), new BigDecimal("-10"), new BigDecimal("-0.1"),
                "STOP_LOSS", "full close", false, BigDecimal.ONE);

            assertTrue(completed);
            var order = inOrder(f.protection, stateService);
            order.verify(f.protection).cancelActiveProtectionOrders(3L, 4L, true);
            order.verify(stateService).markClosed(state);
        } finally {
            closeRuntime(f);
        }
    }

    @Test
    void fullCloseKeepsRecoveryGateWhenExchangeStillHasProtectionOrders() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = f.runtime;
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(runtime, "state");
            state.setPendingAction("STOP_LOSS");
            state.setPendingIdempotencyKey("exit-attempt-unmatched-protection");
            ReflectionTestUtils.setField(runtime, "position", null);
            when(f.protection.cancelActiveProtectionOrders(3L, 4L, true)).thenReturn(true);
            when(((ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class))
                .queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
                    new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 99L, "orphan-protection", "NEW",
                        "SELL", "LONG", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("90"), Instant.now(),
                        BigDecimal.ZERO)));

            Boolean completed = ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionSettlementService.class), "completeConfirmedClose", runtime,
                Instant.parse("2026-12-05T10:15:00Z"), "LONG", BigDecimal.ONE,
                new BigDecimal("100"), new BigDecimal("90"), new BigDecimal("-10"), new BigDecimal("-0.1"),
                "STOP_LOSS", "exchange protection remains after local cleanup", false, BigDecimal.ONE);

            assertFalse(completed);
            assertEquals("CLOSED", state.getStatus());
            assertEquals(BigDecimal.ZERO, state.getPositionQty());
            assertTrue(state.getProtectionRecoveryRequired());
            assertTrue(state.getProtectionUnsafeRecovery());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            assertTrue(((ActiveRuntime) runtime).protection.isCleanupPending());
            // Local journal cancellation is insufficient while the exchange still reports an active algo order.
            verify(f.protection).cancelActiveProtectionOrders(3L, 4L, true);
        } finally {
            closeRuntime(f);
        }
    }

    @Test
    void failedFullCloseProtectionCleanupKeepsRecoveryBlockAfterConfirmedFlat() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = f.runtime;
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(runtime, "state");
            state.setPendingAction("STOP_LOSS");
            state.setPendingIdempotencyKey("exit-attempt-cleanup-failed");
            ReflectionTestUtils.setField(runtime, "position", null);
            when(f.protection.cancelActiveProtectionOrders(3L, 4L, true)).thenReturn(false);
            var stateService = (StrategyPositionStateService) f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);

            Boolean completed = ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionSettlementService.class), "completeConfirmedClose", runtime,
                Instant.parse("2026-12-05T10:15:00Z"), "LONG", BigDecimal.ONE,
                new BigDecimal("100"), new BigDecimal("90"), new BigDecimal("-10"), new BigDecimal("-0.1"),
                "STOP_LOSS", "full close protection cleanup failed", false, BigDecimal.ONE);

            assertFalse(completed);
            assertEquals("CLOSED", state.getStatus());
            assertEquals(BigDecimal.ZERO, state.getPositionQty());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            assertTrue(((ActiveRuntime) runtime).protection.isCleanupPending());
            assertNull(state.getPendingAction());
            verify(f.protection).cancelActiveProtectionOrders(3L, 4L, true);
            verify(stateService, never()).markClosed(state);
            verify(stateService).save(state);
        } finally {
            closeRuntime(f);
        }
    }

    @Test
    void exchangeProtectedFlatWithoutVerifiedFillKeepsOrdinaryRecoveryGate() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = f.runtime;
            var before = (QuantPosition) ReflectionTestUtils.getField(runtime, "position");
            before.setUpdatedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1));
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(runtime, "state");
            var protection = f.protection;
            when(protection.quiesceCycleProtections(3L, before)).thenReturn(true);
            when(protection.cancelActiveProtectionOrders(3L, 4L, true)).thenReturn(true);
            var reconciliation = (org.dromara.quant.reconcile.TradingReconciliationService)
                f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            when(reconciliation.refreshSymbolPosition(any(), eq("BTCUSDT"), any()))
                .thenReturn(List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "BOTH", BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                    10, null, null)));
            var positionMapper = (org.dromara.quant.position.mapper.QuantPositionMapper)
                f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            when(positionMapper.selectList(any())).thenReturn(List.of());
            var stateService = (StrategyPositionStateService) f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);

            Boolean handled = ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionService.class), "handleExchangeProtectedExit", f.callbacks(), runtime,
                new org.dromara.quant.strategy.StrategyContext("BTCUSDT", "LONG", new BigDecimal("100"),
                    new BigDecimal("90"), null, Instant.now(), false, Instant.now(), BigDecimal.ONE, BigDecimal.ONE),
                new org.dromara.quant.strategy.ExitSignal("STOP_LOSS", BigDecimal.ONE, "test", false, "STOP_MARKET"));

            assertTrue(handled);
            assertEquals("CLOSED", state.getStatus());
            assertEquals(BigDecimal.ZERO, state.getPositionQty());
            assertTrue(state.getOtherRecoveryRequired());
            assertTrue(state.getOtherUnsafeRecovery());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            verify(stateService).updateOtherRecoveryState(state.getId(), true, true);
            verify(stateService).markClosedPreservingRecovery(state);
            verify(stateService, never()).markClosed(state);
            verify(protection).cancelActiveProtectionOrders(3L, 4L, true);
        } finally {
            closeRuntime(f);
        }
    }

    @Test
    void restProtectionResponseCannotCrossReusedStateAndPositionIntoNewCycle() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = staleProtectionRuntime(f, 3L, "LIVE");
            var gateway = f.dependencies.get(ExchangeGateway.class);
            var originalState = runtime.state;
            var originalPosition = runtime.position;
            when(gateway.queryLastTradePrice("LIVE", "BTCUSDT")).thenAnswer(call -> {
                // The ordinary single strategy reuses its state object and may reuse an aggregate position id.
                synchronized (runtime) {
                    runtime.state.setPositionCycleKey("new-cycle");
                    runtime.position.setProtectionCycleKey("new-cycle");
                }
                return new ExchangeGateway.PriceSnapshot("BTCUSDT", new BigDecimal("99"), null, Instant.now());
            });
            f.dependencies.get(StrategyRuntimeDecisionService.class).checkStaleMarketProtectionPrices(
                inlineRestProtectionCallbacks(f), List.of(runtime));
            assertSame(originalState, runtime.state);
            assertSame(originalPosition, runtime.position);
            verify(gateway).queryLastTradePrice("LIVE", "BTCUSDT");
            verify(f.plugin, never()).evaluateExit(any(), anyMap());
        } finally { f.service.destroy(); }
    }

    @Test
    void restProtectionSubmitsExitWhileStillHoldingValidatedRuntimeLock() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = staleProtectionRuntime(f, 3L, "LIVE");
            var gateway = f.dependencies.get(ExchangeGateway.class);
            when(gateway.queryLastTradePrice("LIVE", "BTCUSDT")).thenAnswer(call ->
                new ExchangeGateway.PriceSnapshot("BTCUSDT", new BigDecimal("99"), null, Instant.now()));
            var coordinator = spy(f.dependencies.get(StrategyRuntimeExecutionService.class));
            var calledUnderLock = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer(call -> {
                calledUnderLock.set(Thread.holdsLock(runtime));
                return call.callRealMethod();
            }).when(coordinator).evaluateExit(any(StrategyRuntimeCallbacks.class), eq(runtime), any(StrategyContext.class));
            var decisions = f.dependencies.get(StrategyRuntimeDecisionService.class);
            ReflectionTestUtils.setField(decisions, "executionServiceCoordinator", coordinator);
            decisions.checkStaleMarketProtectionPrices(inlineRestProtectionCallbacks(f), List.of(runtime));
            assertTrue(calledUnderLock.get(), "old-cycle context and exit preparation must be in one runtime critical section");
            verify(f.plugin).evaluateExit(any(), anyMap());
        } finally { f.service.destroy(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"fresh,false", "stale,true", "pre-entry,true", "zero,true", "unknown-entry,true"})
    void independentMarkFreshnessControlsRestWithoutKlineReadiness(String markStatus, boolean expectedRest) throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            when(((StrategyProtectionPolicy) f.plugin).usesMarkPriceProtection(anyMap())).thenReturn(true);
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", false);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", false);
            Instant now = Instant.now();
            Instant openedAt = "pre-entry".equals(markStatus) ? now.minusMillis(1000) : now.minusSeconds(60);
            if (!"unknown-entry".equals(markStatus)) {
                runtime.state.setOpenedAt(java.time.LocalDateTime.ofInstant(openedAt, java.time.ZoneId.of("Asia/Shanghai")));
            }
            Instant observedAt = switch (markStatus) {
                case "stale" -> now.minusSeconds(30);
                case "pre-entry" -> now.minusMillis(1500);
                default -> now.minusMillis(100);
            };
            runtime.market.recordMarkEvent(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m",
                "zero".equals(markStatus) ? BigDecimal.ZERO : BigDecimal.valueOf(101), null, observedAt));
            var gateway = f.dependencies.get(ExchangeGateway.class);
            when(gateway.queryMarkPriceForProtection("LIVE", "BTCUSDT")).thenAnswer(call ->
                new ExchangeGateway.PriceSnapshot("BTCUSDT", null, BigDecimal.valueOf(99), Instant.now()));
            f.dependencies.get(StrategyRuntimeDecisionService.class)
                .checkStaleMarketProtectionPrices(inlineRestProtectionCallbacks(f), List.of(runtime));
            verify(gateway, times(expectedRest ? 1 : 0)).queryMarkPriceForProtection("LIVE", "BTCUSDT");
            verify(gateway, never()).queryLastTradePrice(anyString(), anyString());
            verify(f.plugin, times(expectedRest ? 1 : 0)).evaluateExit(any(), anyMap());
        } finally { f.service.destroy(); }
    }

    @Test
    void delayedRestMarkCannotOverrideNewIndependentWsMarkWhileKlineUnready() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            when(((StrategyProtectionPolicy) f.plugin).usesMarkPriceProtection(anyMap())).thenReturn(true);
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", false);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", false);
            Instant now = Instant.now();
            runtime.state.setOpenedAt(java.time.LocalDateTime.ofInstant(now.minusSeconds(60), java.time.ZoneId.of("Asia/Shanghai")));
            var gateway = f.dependencies.get(ExchangeGateway.class);
            when(gateway.queryMarkPriceForProtection("LIVE", "BTCUSDT")).thenAnswer(call -> {
                assertFalse(Thread.holdsLock(runtime));
                runtime.market.recordMarkEvent(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m",
                    BigDecimal.valueOf(101), null, Instant.now()));
                return new ExchangeGateway.PriceSnapshot("BTCUSDT", null, BigDecimal.valueOf(90), now.minusMillis(100));
            });
            f.dependencies.get(StrategyRuntimeDecisionService.class)
                .checkStaleMarketProtectionPrices(inlineRestProtectionCallbacks(f), List.of(runtime));
            verify(gateway).queryMarkPriceForProtection("LIVE", "BTCUSDT");
            verify(f.plugin, never()).evaluateExit(any(), anyMap());
            assertEquals(BigDecimal.valueOf(101), runtime.market.latestMarkEvent().price());
        } finally { f.service.destroy(); }
    }

    @Test
    void staleMarketRestPriceEvaluatesOnlyExistingPositionExitSignals() throws Exception {
        Fixture f = fixture();
        try {
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            var runtime = (ActiveRuntime) f.runtime;
            runtime.instance.setStatus("STOPPED");
            runtime.setProtectionOnly(true);
            runtime.setRuntimeEnabled(false);
            runtime.strategySymbol.setRuntimeEnabled(false);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketHealthy", false);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", false);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).market, "latestTradeEventAt", null);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "nextRestProtectionPollAt", 0L);
            var priceFetched = new java.util.concurrent.atomic.AtomicBoolean();
            when(gateway.queryLastTradePrice("LIVE", "BTCUSDT")).thenAnswer(call -> {
                priceFetched.set(true);
                return new ExchangeGateway.PriceSnapshot("BTCUSDT", new BigDecimal("99"), null, Instant.now());
            });
            when(gateway.exchangeTimeOffsetMillis("LIVE")).thenAnswer(call -> {
                if (!priceFetched.get()) {
                    throw new IllegalStateException("断流时暂不可取得时钟偏移");
                }
                return 0L;
            });

            f.service.checkStaleMarketProtectionPrices();

            verify(gateway, timeout(2_000)).queryLastTradePrice("LIVE", "BTCUSDT");
            verify(f.plugin, timeout(2_000)).evaluateExit(any(), anyMap());
            verify(gateway).exchangeTimeOffsetMillis("LIVE");
            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void freshMarkEventEvaluatesExitWithoutOverwritingEntryInputs() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", true);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", true);
            when(((StrategyProtectionPolicy) f.plugin).usesMarkPriceProtection(anyMap())).thenReturn(true);
            var now = Instant.now();
            var trade = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("103"), null, now);
            org.springframework.test.util.ReflectionTestUtils.setField(runtime.decision, "latestDecisionMarketEvent", trade);
            org.springframework.test.util.ReflectionTestUtils.setField(runtime.decision, "latestMaBlockedEntryEvent", trade);
            var mark = new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", new BigDecimal("99"), null, now);
            f.dependencies.get(StrategyRuntimeDecisionService.class).onMarketEvent(f.callbacks(), runtime, mark);
            verify(f.plugin).evaluateExit(argThat(context -> mark.price().equals(context.markPrice())), anyMap());
            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
            assertSame(trade, runtime.decision.latestDecisionMarketEvent());
            assertSame(trade, org.springframework.test.util.ReflectionTestUtils.getField(runtime.decision, "latestMaBlockedEntryEvent"));
            assertEquals(null, runtime.state.getHighestPriceSinceEntry());

            var stale = new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", new BigDecimal("98"), null, now.minusSeconds(120));
            f.dependencies.get(StrategyRuntimeDecisionService.class).onMarketEvent(f.callbacks(), runtime, stale);
            verify(f.plugin, times(1)).evaluateExit(any(), anyMap());
            assertSame(mark, runtime.market.latestMarkEvent());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void freshMarkProtectsExistingPositionEvenWhileKlineEntryGateIsUnready() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", false);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", false);
            when(((StrategyProtectionPolicy) f.plugin).usesMarkPriceProtection(anyMap())).thenReturn(true);
            var now = Instant.now();
            var trade = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.valueOf(103), null, now);
            ReflectionTestUtils.setField(runtime.decision, "latestDecisionMarketEvent", trade);
            var mark = new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.valueOf(99), null, now);
            var decisions = f.dependencies.get(StrategyRuntimeDecisionService.class);
            decisions.onProtectionMarkEvent(f.callbacks(), runtime, trade);
            decisions.onProtectionMarkEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent(
                "MARK", "ETHUSDT", "1m", BigDecimal.valueOf(99), null, now));
            verify(f.plugin, never()).evaluateExit(any(), anyMap());
            decisions.onProtectionMarkEvent(f.callbacks(), runtime, mark);
            verify(f.plugin).evaluateExit(argThat(c -> BigDecimal.valueOf(99).equals(c.markPrice())), anyMap());
            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
            assertSame(trade, runtime.decision.latestDecisionMarketEvent());
            assertFalse(runtime.decision.isMarketReadyForDecision());
            decisions.onProtectionMarkEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent(
                "MARK", "BTCUSDT", "1m", BigDecimal.valueOf(98), null, now.minusSeconds(120)));
            verify(f.plugin, times(1)).evaluateExit(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void disconnectedMarkProtectionUsesTimestampedMarkAndDoesNotUseTheTradePrice() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", false);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", false);
            runtime.position.setMarkPrice(new BigDecimal("85")); // Stale account snapshot is not a market observation.
            when(((StrategyProtectionPolicy) f.plugin).usesMarkPriceProtection(anyMap())).thenReturn(true);
            var gateway = f.dependencies.get(ExchangeGateway.class);
            when(gateway.queryMarkPriceForProtection("LIVE", "BTCUSDT")).thenAnswer(call ->
                new ExchangeGateway.PriceSnapshot("BTCUSDT", null, new BigDecimal("99"), Instant.now()));
            f.service.checkStaleMarketProtectionPrices();

            verify(gateway, timeout(2_000)).queryMarkPriceForProtection("LIVE", "BTCUSDT");
            verify(f.plugin, timeout(2_000)).evaluateExit(argThat(context -> new BigDecimal("99").equals(context.markPrice())), anyMap());
            verify(gateway, never()).queryLastTradePrice(anyString(), anyString());
            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void readyMarketDecisionReadsClockOffsetOnceAndStillEvaluatesProtectionOnlyExit() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            runtime.instance.setStatus("STOPPED");
            runtime.setProtectionOnly(true);
            runtime.setRuntimeEnabled(false);
            runtime.strategySymbol.setRuntimeEnabled(false);
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", true);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", true);
            ReflectionTestUtils.setField(runtime.decision, "nextProtectionSyncAt", Long.MAX_VALUE);
            var gateway = f.dependencies.get(ExchangeGateway.class);
            var decision = f.dependencies.get(StrategyRuntimeDecisionService.class);
            var event = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("99"), null, Instant.now());
            long start = System.nanoTime();

            ReflectionTestUtils.invokeMethod(decision, "evaluate", f.callbacks(), runtime, event, start, start, start);

            verify(gateway).exchangeTimeOffsetMillis("LIVE");
            verify(f.plugin).evaluateExit(any(), anyMap());
            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", false);
            ReflectionTestUtils.invokeMethod(decision, "evaluate", f.callbacks(), runtime, event, start, start, start);
            verify(gateway).exchangeTimeOffsetMillis("LIVE");
            verify(f.plugin).evaluateExit(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void staleMarketProtectionReusesOnlyCompletedPricesForTheSameMarketInOneRound() throws Exception {
        Fixture live = fixture();
        Fixture otherLive = fixture();
        Fixture testnet = fixture();
        try {
            var first = staleProtectionRuntime(live, 3L, "LIVE");
            var second = staleProtectionRuntime(otherLive, 5L, "LIVE");
            var third = staleProtectionRuntime(testnet, 7L, "TESTNET");
            var gateway = live.dependencies.get(ExchangeGateway.class);
            when(gateway.queryLastTradePrice("LIVE", "BTCUSDT")).thenAnswer(call ->
                new ExchangeGateway.PriceSnapshot("BTCUSDT", new BigDecimal("99"), null, Instant.now()));
            when(gateway.queryLastTradePrice("TESTNET", "BTCUSDT")).thenAnswer(call ->
                new ExchangeGateway.PriceSnapshot("BTCUSDT", new BigDecimal("98"), null, Instant.now()));
            var decision = live.dependencies.get(StrategyRuntimeDecisionService.class);
            var callbacks = inlineRestProtectionCallbacks(live);

            decision.checkStaleMarketProtectionPrices(callbacks, List.of(first, second, third));

            verify(gateway).queryLastTradePrice("LIVE", "BTCUSDT");
            verify(gateway).queryLastTradePrice("TESTNET", "BTCUSDT");
            for (Fixture f : List.of(live, otherLive, testnet)) {
                verify(f.plugin).evaluateExit(any(), anyMap());
                verify(f.plugin, never()).evaluateEntry(any(), anyMap());
            }
            verify(live.plugin).evaluateExit(argThat(context -> new BigDecimal("99").compareTo(context.currentPrice()) == 0), anyMap());
            verify(otherLive.plugin).evaluateExit(argThat(context -> new BigDecimal("99").compareTo(context.currentPrice()) == 0), anyMap());
            verify(testnet.plugin).evaluateExit(argThat(context -> new BigDecimal("98").compareTo(context.currentPrice()) == 0), anyMap());
            ReflectionTestUtils.setField(first.decision, "nextRestProtectionPollAt", 0L);
            ReflectionTestUtils.setField(second.decision, "nextRestProtectionPollAt", 0L);
            decision.checkStaleMarketProtectionPrices(callbacks, List.of(first, second));
            verify(gateway, times(2)).queryLastTradePrice("LIVE", "BTCUSDT");
            verify(live.plugin, times(2)).evaluateExit(any(), anyMap());
            verify(otherLive.plugin, times(2)).evaluateExit(any(), anyMap());
        } finally {
            live.service.destroy();
            otherLive.service.destroy();
            testnet.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void invalidSharedMarketPriceDoesNotPreventAnotherAccountFromQuerying(boolean requestFailed) throws Exception {
        Fixture live = fixture();
        Fixture otherLive = fixture();
        try {
            var first = staleProtectionRuntime(live, 3L, "LIVE");
            var second = staleProtectionRuntime(otherLive, 5L, "LIVE");
            var gateway = live.dependencies.get(ExchangeGateway.class);
            when(gateway.queryLastTradePrice("LIVE", "BTCUSDT")).thenAnswer(call -> {
                if (requestFailed) {
                    throw new IllegalStateException("price request failed");
                }
                return new ExchangeGateway.PriceSnapshot("BTCUSDT", new BigDecimal("99"), null, Instant.now().minusSeconds(60));
            }).thenAnswer(call -> new ExchangeGateway.PriceSnapshot("BTCUSDT", new BigDecimal("99"), null, Instant.now()));

            live.dependencies.get(StrategyRuntimeDecisionService.class).checkStaleMarketProtectionPrices(
                inlineRestProtectionCallbacks(live), List.of(first, second));

            verify(gateway, times(2)).queryLastTradePrice("LIVE", "BTCUSDT");
            verify(live.plugin, never()).evaluateExit(any(), anyMap());
            verify(otherLive.plugin).evaluateExit(any(), anyMap());
        } finally {
            live.service.destroy();
            otherLive.service.destroy();
        }
    }

    @Test
    void pendingPublicPriceRequestDoesNotBlockIndependentAccountProtection() throws Exception {
        Fixture live = fixture();
        Fixture otherLive = fixture();
        var firstStarted = new java.util.concurrent.CountDownLatch(1);
        var releaseFirst = new java.util.concurrent.CountDownLatch(1);
        Thread firstQuery = null;
        try {
            var first = staleProtectionRuntime(live, 3L, "LIVE");
            var second = staleProtectionRuntime(otherLive, 5L, "LIVE");
            var gateway = live.dependencies.get(ExchangeGateway.class);
            when(gateway.queryLastTradePrice("LIVE", "BTCUSDT")).thenAnswer(call -> {
                firstStarted.countDown();
                assertTrue(releaseFirst.await(2, java.util.concurrent.TimeUnit.SECONDS));
                return new ExchangeGateway.PriceSnapshot("BTCUSDT", new BigDecimal("99"), null, Instant.now());
            }).thenAnswer(call -> new ExchangeGateway.PriceSnapshot("BTCUSDT", new BigDecimal("99"), null, Instant.now()));
            List<Runnable> tasks = new ArrayList<>();
            var executor = mock(java.util.concurrent.ExecutorService.class);
            doAnswer(call -> {
                tasks.add(call.getArgument(0));
                return null;
            }).when(executor).execute(any(Runnable.class));
            var callbacks = new StrategyRuntimeCallbacks(executor, live.callbacks().reconciliation(), live.callbacks().exitEvaluation());
            live.dependencies.get(StrategyRuntimeDecisionService.class).checkStaleMarketProtectionPrices(callbacks, List.of(first, second));
            assertEquals(2, tasks.size());

            firstQuery = Thread.startVirtualThread(tasks.getFirst());
            assertTrue(firstStarted.await(2, java.util.concurrent.TimeUnit.SECONDS));
            tasks.get(1).run();

            verify(gateway, times(2)).queryLastTradePrice("LIVE", "BTCUSDT");
            verify(otherLive.plugin).evaluateExit(any(), anyMap());
            verify(live.plugin, never()).evaluateExit(any(), anyMap());
            releaseFirst.countDown();
            firstQuery.join(2_000L);
            assertFalse(firstQuery.isAlive());
            verify(live.plugin).evaluateExit(any(), anyMap());
        } finally {
            releaseFirst.countDown();
            if (firstQuery != null) {
                firstQuery.join(2_000L);
            }
            live.service.destroy();
            otherLive.service.destroy();
        }
    }

    @Test
    void lockedLaterRuntimeDoesNotDelayEarlierAccountPriceQuery() throws Exception {
        Fixture live = fixture();
        Fixture otherLive = fixture();
        Thread scan = null;
        try {
            var first = staleProtectionRuntime(live, 3L, "LIVE");
            var second = staleProtectionRuntime(otherLive, 5L, "LIVE");
            var gateway = live.dependencies.get(ExchangeGateway.class);
            when(gateway.queryLastTradePrice("LIVE", "BTCUSDT")).thenAnswer(call ->
                new ExchangeGateway.PriceSnapshot("BTCUSDT", new BigDecimal("99"), null, Instant.now()));
            var decision = live.dependencies.get(StrategyRuntimeDecisionService.class);
            var callbacks = inlineRestProtectionCallbacks(live);

            synchronized (second) {
                scan = Thread.startVirtualThread(() ->
                    decision.checkStaleMarketProtectionPrices(callbacks, List.of(first, second)));
                verify(live.plugin, timeout(2_000)).evaluateExit(any(), anyMap());
                verify(otherLive.plugin, never()).evaluateExit(any(), anyMap());
            }
            scan.join(2_000L);
            assertFalse(scan.isAlive());
            verify(otherLive.plugin).evaluateExit(any(), anyMap());
            verify(gateway).queryLastTradePrice("LIVE", "BTCUSDT");
        } finally {
            if (scan != null) {
                scan.join(2_000L);
            }
            live.service.destroy();
            otherLive.service.destroy();
        }
    }

    @Test
    void sharedMarketPriceCannotBypassPositionIdentityOrLeaseChecks() throws Exception {
        Fixture live = fixture();
        Fixture otherLive = fixture();
        Fixture leaseLost = fixture();
        try {
            var first = staleProtectionRuntime(live, 3L, "LIVE");
            var second = staleProtectionRuntime(otherLive, 5L, "LIVE");
            var third = staleProtectionRuntime(leaseLost, 7L, "LIVE");
            var gateway = live.dependencies.get(ExchangeGateway.class);
            when(gateway.queryLastTradePrice("LIVE", "BTCUSDT")).thenAnswer(call -> {
                var replacement = new QuantStrategyPositionState();
                org.springframework.beans.BeanUtils.copyProperties(second.state, replacement);
                second.state = replacement;
                third.updateLeaseSnapshot(null);
                return new ExchangeGateway.PriceSnapshot("BTCUSDT", new BigDecimal("99"), null, Instant.now());
            }).thenAnswer(call -> new ExchangeGateway.PriceSnapshot("BTCUSDT", new BigDecimal("99"), null, Instant.now()));

            live.dependencies.get(StrategyRuntimeDecisionService.class).checkStaleMarketProtectionPrices(
                inlineRestProtectionCallbacks(live), List.of(first, second, third));

            verify(gateway, times(2)).queryLastTradePrice("LIVE", "BTCUSDT");
            verify(live.plugin).evaluateExit(any(), anyMap());
            verify(otherLive.plugin).evaluateExit(any(), anyMap());
            verify(leaseLost.plugin, never()).evaluateExit(any(), anyMap());
        } finally {
            live.service.destroy();
            otherLive.service.destroy();
            leaseLost.service.destroy();
        }
    }

    private ActiveRuntime staleProtectionRuntime(Fixture fixture, long credentialId, String mode) {
        var runtime = (ActiveRuntime) fixture.runtime;
        runtime.credential.setId(credentialId);
        runtime.credential.setRunMode(mode);
        runtime.instance.setId(credentialId);
        runtime.instance.setCredentialId(credentialId);
        runtime.position.setId(credentialId + 100L);
        runtime.position.setCredentialId(credentialId);
        runtime.state.setInstanceId(runtime.instance.getId());
        runtime.state.setPositionId(runtime.position.getId());
        runtime.state.setPositionCycleKey("cycle-" + credentialId);
        ReflectionTestUtils.setField(runtime.decision, "marketHealthy", false);
        ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", false);
        ReflectionTestUtils.setField(runtime.market, "latestTradeEventAt", null);
        ReflectionTestUtils.setField(runtime.decision, "nextRestProtectionPollAt", 0L);
        return runtime;
    }

    private StrategyRuntimeCallbacks inlineRestProtectionCallbacks(Fixture fixture) {
        var executor = mock(java.util.concurrent.ExecutorService.class);
        doAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        return new StrategyRuntimeCallbacks(executor, fixture.callbacks().reconciliation(), fixture.callbacks().exitEvaluation());
    }

    @Test
    void supervisionBatchLoadsRecoveryInstancesWithoutChangingDiscoveryPriority() throws Exception {
        Fixture f = fixture();
        try {
            var instances = f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class);
            var definitions = f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class);
            var extension = f.dependencies.get(StrategyRuntimeExtensionCoordinator.class);
            var stateService = f.dependencies.get(StrategyPositionStateService.class);
            f.dependencies.get(QuantProperties.class).getRuntime().setEnabled(true);
            var running = new QuantStrategyInstance();
            running.setId(1L);
            running.setStrategyId(101L);
            running.setStatus("RUNNING");
            var stopped = new QuantStrategyInstance();
            stopped.setId(2L);
            stopped.setStrategyId(102L);
            stopped.setStatus("STOPPED");
            var nonStopped = new QuantStrategyInstance();
            nonStopped.setId(3L);
            nonStopped.setStrategyId(103L);
            nonStopped.setStatus("RUNNING");
            var extensionOnly = new QuantStrategyInstance();
            extensionOnly.setId(5L);
            extensionOnly.setStrategyId(105L);
            extensionOnly.setStatus("RUNNING");
            var fresh = new QuantStrategyInstance();
            fresh.setId(7L);
            fresh.setStrategyId(107L);
            fresh.setStatus("RUNNING");
            when(instances.selectList(any())).thenReturn(List.of(fresh, running));
            when(stateService.findUnclosedInstanceIds()).thenReturn(List.of(1L, 2L, 2L, 3L, 4L));
            when(extension.unresolvedInstanceIds()).thenReturn(new LinkedHashSet<>(List.of(3L, 4L, 5L, 6L)));
            // Result database order must not change discovery precedence.
            when(instances.selectByIds(List.of(2L, 3L, 4L, 5L, 6L))).thenReturn(List.of(extensionOnly, nonStopped, stopped));

            f.service.supervise();

            verify(instances).selectByIds(List.of(2L, 3L, 4L, 5L, 6L));
            verify(instances, times(1)).selectByIds(anyCollection());
            verify(stateService, never()).findUnclosed();
            verify(instances, never()).selectById(any());
            var order = inOrder(definitions);
            order.verify(definitions).selectById(101L);
            order.verify(definitions).selectById(102L);
            order.verify(definitions).selectById(105L);
            order.verify(definitions).selectById(107L);
            verify(definitions, never()).selectById(103L);
            verify(extension).retainOnly(Set.of(1L, 2L, 3L, 4L, 5L, 6L, 7L));
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {10, 100, 500})
    void supervisionLoadsEachBaseTableOncePerPass(int count) throws Exception {
        Fixture f = fixture();
        try {
            var runtime = coldStartFixture(f, f.plugin);
            var instances = f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class);
            var strategies = f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class);
            var bindings = f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper.class);
            var credentials = f.dependencies.get(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
            var symbols = f.dependencies.get(org.dromara.quant.market.mapper.QuantSymbolMapper.class);
            var rows = java.util.stream.LongStream.rangeClosed(1, count).mapToObj(id -> {
                var row = new QuantStrategyInstance();
                row.setId(id);
                row.setStrategyId(2L);
                row.setCredentialId(id);
                row.setStrategySymbolId(8L);
                return row;
            }).toList();
            when(instances.selectList(any())).thenReturn(rows);
            when(bindings.selectByIds(List.of(8L))).thenReturn(List.of(runtime.strategySymbol));
            when(strategies.selectByIds(List.of(2L))).thenReturn(List.of(runtime.strategy));
            when(symbols.selectByIds(List.of(9L))).thenReturn(List.of(runtime.symbol));
            when(credentials.selectByIds(anyCollection())).thenReturn(List.of());
            f.service.supervise();
            verify(credentials).selectByIds(rows.stream().map(QuantStrategyInstance::getCredentialId).toList());
            verify(bindings).selectByIds(List.of(8L));
            verify(strategies).selectByIds(List.of(2L));
            verify(symbols).selectByIds(List.of(9L));
            verify(credentials, never()).selectById(any());
            verify(strategies, never()).selectById(any());
            verify(bindings, never()).selectById(any());
            verify(symbols, never()).selectById(any());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void foreignPositionRejectsCleanStartupAndReleasesOnlyUnusedLease(boolean unresolved) throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            ((Map<?, ?>) ReflectionTestUtils.getField(f.service, "activeRuntimes")).clear();
            runtime.instance.setStrategyId(2L);
            runtime.instance.setCredentialId(3L);
            runtime.instance.setStrategySymbolId(8L);
            runtime.strategy.setPluginCode("ma_cross_step");
            runtime.strategy.setStatus("1");
            runtime.strategySymbol.setId(8L);
            runtime.strategySymbol.setStrategyId(2L);
            runtime.strategySymbol.setSymbolId(9L);
            runtime.strategySymbol.setIntervalCode("15m");
            runtime.strategySymbol.setStatus("0");
            runtime.credential.setStatus("0");
            runtime.credential.setRunMode("TESTNET");
            runtime.symbol.setId(9L);
            runtime.symbol.setStatus("0");
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            runtime.state.setOtherRecoveryRequired(unresolved);
            f.dependencies.get(QuantProperties.class).getRuntime().setEnabled(true);
            when(f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class).selectList(any())).thenReturn(List.of(runtime.instance));
            when(f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class).selectById(2L)).thenReturn(runtime.strategy);
            when(f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper.class).selectById(8L)).thenReturn(runtime.strategySymbol);
            when(f.dependencies.get(org.dromara.quant.credential.mapper.QuantCredentialMapper.class).selectById(3L)).thenReturn(runtime.credential);
            when(f.dependencies.get(org.dromara.quant.market.mapper.QuantSymbolMapper.class).selectById(9L)).thenReturn(runtime.symbol);
            when(f.dependencies.get(StrategyPluginRegistry.class).require("ma_cross_step")).thenReturn(new MaCrossStepStrategy());
            when(f.dependencies.get(StrategyPositionStateService.class).findByInstance(1L)).thenReturn(runtime.state);
            when(f.protection.recoverDispatchBeforeStrategyStart(3L, "BTCUSDT")).thenReturn(true);
            when(f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class).selectList(any())).thenReturn(List.of(runtime.position));
            var gateway = f.dependencies.get(ExchangeGateway.class);
            when(gateway.queryKlines(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), anyInt())).thenReturn(List.of());
            when(f.dependencies.get(org.dromara.quant.exchange.ExchangeTradingRuleCache.class).get(eq("TESTNET"), any(), eq("BTCUSDT")))
                .thenReturn(new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"),
                    new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ONE, "TRADING"));

            f.service.supervise();
            var lease = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
            verify(lease, times(unresolved ? 0 : 1)).releaseUnstartedTrade(eq(1L), eq(3L), eq("BTCUSDT"), any());
            if (!unresolved) {
                verify(gateway, never()).queryKlines(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), anyInt());
            }
            assertTrue(((Map<?, ?>) ReflectionTestUtils.getField(f.service, "activeRuntimes")).isEmpty());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void failedSupervisionBatchDoesNotEvictRuntimeOrExtensionRecoveryFacts() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            var instances = f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class);
            var extension = f.dependencies.get(StrategyRuntimeExtensionCoordinator.class);
            var stateService = f.dependencies.get(StrategyPositionStateService.class);
            f.dependencies.get(QuantProperties.class).getRuntime().setEnabled(true);
            when(instances.selectList(any())).thenReturn(List.of(f.instance));
            when(stateService.findUnclosedInstanceIds()).thenReturn(List.of(8L));
            when(instances.selectByIds(List.of(8L))).thenThrow(new IllegalStateException("database unavailable"));

            assertThrows(IllegalStateException.class, f.service::supervise);
            assertFalse(runtime.isClosed());
            verify(extension, never()).retainOnly(anySet());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void supervisorReadFailureRetainsOwnedProtectionOnlyWithSameLeaseEpoch(boolean sameEpoch) throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            runtime.instance.setStrategyId(2L);
            runtime.instance.setCredentialId(3L);
            f.dependencies.get(QuantProperties.class).getRuntime().setEnabled(true);
            when(f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class).selectList(any()))
                .thenReturn(List.of(runtime.instance));
            when(f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class).selectById(2L))
                .thenThrow(new IllegalStateException("transient definition read"));
            when(f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class)
                .requireCurrentEpoch(1L, 3L, "BTCUSDT", 1L)).thenReturn(sameEpoch ? 1L : 2L);
            f.service.supervise();
            assertEquals(!sameEpoch, runtime.isClosed());
            if (sameEpoch) {
                assertTrue(runtime.isProtectionOnly());
                assertTrue(runtime.isEntrySetupBlocked());
            }
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void disablingRuntimeStopsLocalProtectionForAnExistingPosition() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            assertNotNull(runtime.position);
            var gateway = f.dependencies.get(ExchangeGateway.class);
            var extensionCoordinator = f.dependencies.get(StrategyRuntimeExtensionCoordinator.class);
            f.dependencies.get(QuantProperties.class).getRuntime().setEnabled(false);

            f.service.supervise();
            f.service.checkStaleMarketProtectionPrices();

            assertTrue(runtime.isClosed());
            assertEquals("OPEN", runtime.state.getStatus());
            verify(extensionCoordinator).stopAll();
            verify(gateway, never()).queryLastTradePrice(anyString(), anyString());
            verify(f.plugin, never()).evaluateExit(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void entrySetupFailureKeepsExistingRuntimeInProtectionModeUntilNextSuccessfulSupervision(boolean maSubscriptionFailure) throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            runtime.instance.setStrategyId(2L);
            runtime.instance.setCredentialId(3L);
            runtime.instance.setStrategySymbolId(8L);
            runtime.strategy.setPluginCode("test-strategy");
            runtime.strategy.setStatus("1");
            runtime.strategySymbol.setId(8L);
            runtime.strategySymbol.setStrategyId(2L);
            runtime.strategySymbol.setSymbolId(9L);
            runtime.strategySymbol.setStatus("0");
            runtime.credential.setStatus("0");
            runtime.symbol.setId(9L);
            runtime.symbol.setStatus("0");
            f.dependencies.get(QuantProperties.class).getRuntime().setEnabled(true);
            var instances = f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class);
            when(instances.selectList(any())).thenReturn(List.of(runtime.instance));
            when(f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class).selectById(2L)).thenReturn(runtime.strategy);
            when(f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper.class).selectById(8L)).thenReturn(runtime.strategySymbol);
            when(f.dependencies.get(org.dromara.quant.credential.mapper.QuantCredentialMapper.class).selectById(3L)).thenReturn(runtime.credential);
            when(f.dependencies.get(org.dromara.quant.market.mapper.QuantSymbolMapper.class).selectById(9L)).thenReturn(runtime.symbol);
            when(f.dependencies.get(StrategyPluginRegistry.class).require("test-strategy")).thenReturn(f.plugin);
            when(f.dependencies.get(org.dromara.quant.market.UserDataStreamHub.class).hasLiveStreamOwnership(3L)).thenReturn(true);
            when(f.dependencies.get(StrategyPositionStateService.class).findByInstance(1L)).thenReturn(runtime.state);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);

            if (maSubscriptionFailure) {
                var entryMarketData = mock(StrategyEntryMarketDataService.class);
                f.dependencies.replace("entryMarketDataService", entryMarketData);
                doThrow(new IllegalStateException("entry MA unavailable")).doNothing().when(entryMarketData).configure(eq(runtime), any());
            } else {
                doThrow(new IllegalStateException("entry preparation unavailable")).doNothing()
                    .when(execution).prepareOpenForRuntime(eq(3L), eq("BTCUSDT"), anyInt(), anyString());
            }

            f.service.supervise();

            assertTrue(runtime.isEntrySetupBlocked());
            assertFalse(runtime.isProtectionOnly());
            assertFalse(runtime.isClosed());
            assertEquals("OPEN", runtime.state.getStatus());
            var gateway = f.dependencies.get(ExchangeGateway.class);
            when(gateway.queryLastTradePrice("LIVE", "BTCUSDT")).thenAnswer(call ->
                new ExchangeGateway.PriceSnapshot("BTCUSDT", new BigDecimal("99"), null, Instant.now()));
            f.service.checkStaleMarketProtectionPrices();
            verify(f.plugin, timeout(2_000)).evaluateExit(any(), anyMap());
            verify(f.plugin, never()).evaluateEntry(any(), anyMap());

            f.service.supervise();

            assertFalse(runtime.isEntrySetupBlocked());
            assertFalse(runtime.isProtectionOnly());
            assertFalse(runtime.isClosed());
            assertTrue(runtime.ensureEventLease());
        } finally {
            f.service.destroy();
        }
    }

    private ActiveRuntime coldStartFixture(Fixture f, StrategyPlugin plugin) {
        var runtime = (ActiveRuntime) f.runtime;
        ((Map<?, ?>) ReflectionTestUtils.getField(f.service, "activeRuntimes")).clear();
        runtime.instance.setStrategyId(2L);
        runtime.instance.setCredentialId(3L);
        runtime.instance.setStrategySymbolId(8L);
        runtime.strategy.setPluginCode("test-strategy");
        runtime.strategy.setStatus("1");
        runtime.strategySymbol.setId(8L);
        runtime.strategySymbol.setStrategyId(2L);
        runtime.strategySymbol.setSymbolId(9L);
        runtime.strategySymbol.setStatus("0");
        runtime.credential.setStatus("0");
        runtime.credential.setRunMode("TESTNET");
        runtime.symbol.setId(9L);
        runtime.symbol.setStatus("0");
        f.dependencies.get(QuantProperties.class).getRuntime().setEnabled(true);
        when(f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class).selectList(any())).thenReturn(List.of(runtime.instance));
        when(f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class).selectById(2L)).thenReturn(runtime.strategy);
        when(f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper.class).selectById(8L)).thenReturn(runtime.strategySymbol);
        when(f.dependencies.get(org.dromara.quant.credential.mapper.QuantCredentialMapper.class).selectById(3L)).thenReturn(runtime.credential);
        when(f.dependencies.get(org.dromara.quant.market.mapper.QuantSymbolMapper.class).selectById(9L)).thenReturn(runtime.symbol);
        when(f.dependencies.get(StrategyPluginRegistry.class).require("test-strategy")).thenReturn(plugin);
        when(f.dependencies.get(StrategyPositionStateService.class).findByInstance(1L)).thenReturn(runtime.state);
        when(f.protection.recoverDispatchBeforeStrategyStart(3L, "BTCUSDT")).thenReturn(true);
        when(f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class).selectList(any())).thenReturn(List.of(runtime.position));
        when(f.dependencies.get(org.dromara.quant.exchange.ExchangeTradingRuleCache.class).get(eq("TESTNET"), any(), eq("BTCUSDT")))
            .thenReturn(new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"),
                new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ONE, "TRADING"));
        return runtime;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"missing", "gap", "timeout", "invalid", "foreign", "flat"})
    void coldStartKeepsOwnedSlopeProtectionWithoutEntryInputs(String failure) throws Exception {
        Fixture f = fixture();
        try {
            var plugin = new KlineSlopeRateStrategy();
            var original = coldStartFixture(f, plugin);
            original.state.setStrategyParamsSnapshot(StrategyRuntimeContextService.writeParams(plugin.snapshotPositionParams(Map.of())));
            var previous = new ExchangeGateway.Kline(Instant.EPOCH, Instant.ofEpochMilli(59999), BigDecimal.TEN,
                BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ONE, true);
            var current = new ExchangeGateway.Kline(Instant.ofEpochSecond(60), Instant.ofEpochMilli(119999), BigDecimal.TEN,
                BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ONE, false);
            var history = when(f.dependencies.get(ExchangeGateway.class).queryKlines(eq("TESTNET"), eq("BTCUSDT"), eq("1m"), anyInt()));
            switch (failure) {
                case "timeout" -> history.thenThrow(new IllegalStateException("history unavailable"));
                case "invalid" -> {
                    history.thenReturn(List.of(previous, current));
                    original.strategy.setParamsJson("{\"entryAngleDegrees\":100}");
                }
                case "foreign" -> {
                    history.thenReturn(List.of());
                    original.state.setPositionId(66L);
                }
                case "flat" -> {
                    history.thenReturn(List.of());
                    original.state.setStatus("CLOSED");
                    original.state.setPositionQty(BigDecimal.ZERO);
                    when(f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class).selectList(any())).thenReturn(List.of());
                }
                case "gap" -> history.thenReturn(List.of(previous, new ExchangeGateway.Kline(Instant.ofEpochSecond(120),
                    Instant.ofEpochMilli(179999), BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ONE, false)));
                default -> history.thenReturn(List.of());
            }
            var protection = mock(StrategyRuntimeProtectionService.class);
            f.dependencies.replace("protectionService", protection);
            f.service.supervise();
            var active = (ActiveRuntime) ((Map<?, ?>) ReflectionTestUtils.getField(f.service, "activeRuntimes")).get(1L);
            if ("foreign".equals(failure) || "flat".equals(failure)) {
                assertNull(active);
                verify(protection, never()).ensureHardStop(any(), any());
                return;
            }
            assertNotNull(active);
            verify(protection).ensureHardStop(any(), eq(active));
            verify(f.dependencies.get(MarketStreamHub.class)).subscribeProtectionMarks(eq("TESTNET"), eq("BTCUSDT"), eq("1m"), any());
            assertTrue(active.isEntrySetupBlocked() || active.isProtectionOnly());
            f.service.supervise();
            assertTrue(active.isEntrySetupBlocked() || active.isProtectionOnly());
            original.strategy.setParamsJson("{}");
            active.updateKline(previous, previous.closeTime());
            active.updateKline(current, current.openTime());
            f.service.supervise();
            assertFalse(active.isEntrySetupBlocked() || active.isProtectionOnly());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void invalidExtensionEntryConfigStillRequiresManagementAdmissionOnRestart() throws Exception {
        Fixture f = fixture();
        try {
            var plugin = mock(org.dromara.quant.strategy.spi.StrategyRuntimeExtension.class);
            coldStartFixture(f, plugin);
            var extensions = f.dependencies.get(StrategyRuntimeExtensionCoordinator.class);
            when(extensions.isRuntimeExtension(plugin)).thenReturn(true);
            doThrow(new IllegalArgumentException("invalid angle")).when(extensions).validateRuntimeExtension(eq(plugin), anyMap());
            var management = new org.dromara.quant.strategy.spi.StrategyRuntimeExtension.RuntimeAdmission(false, true);
            when(plugin.inspectRuntimeAdmission(1L, false)).thenReturn(java.util.Optional.of(management));
            f.service.supervise();
            verify(extensions).recoverBeforeAdmission(eq(plugin), any(), any(), anyMap());
            verify(plugin).inspectRuntimeAdmission(1L, false);
            verify(extensions).ensureRuntime(eq(plugin), any(), any(), anyMap(), eq(management), any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void invalidRefreshedConfigKeepsOwnedPositionProtectedAndRecoversOnNextValidRefresh() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            runtime.instance.setStrategyId(2L);
            runtime.instance.setCredentialId(3L);
            runtime.instance.setStrategySymbolId(8L);
            runtime.strategy.setPluginCode("test-strategy");
            runtime.strategy.setStatus("1");
            runtime.strategySymbol.setId(8L);
            runtime.strategySymbol.setStrategyId(2L);
            runtime.strategySymbol.setSymbolId(9L);
            runtime.strategySymbol.setStatus("0");
            runtime.credential.setStatus("0");
            runtime.symbol.setId(9L);
            runtime.symbol.setStatus("0");
            f.dependencies.get(QuantProperties.class).getRuntime().setEnabled(true);
            var instances = f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class);
            when(instances.selectList(any())).thenReturn(List.of(runtime.instance));
            when(f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class).selectById(2L)).thenReturn(runtime.strategy);
            when(f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper.class).selectById(8L)).thenReturn(runtime.strategySymbol);
            when(f.dependencies.get(org.dromara.quant.credential.mapper.QuantCredentialMapper.class).selectById(3L)).thenReturn(runtime.credential);
            when(f.dependencies.get(org.dromara.quant.market.mapper.QuantSymbolMapper.class).selectById(9L)).thenReturn(runtime.symbol);
            when(f.dependencies.get(StrategyPluginRegistry.class).require("test-strategy")).thenReturn(f.plugin);
            when(f.dependencies.get(org.dromara.quant.market.UserDataStreamHub.class).hasLiveStreamOwnership(3L)).thenReturn(true);
            when(f.dependencies.get(StrategyPositionStateService.class).findByInstance(1L)).thenReturn(runtime.state);
            var priorParams = runtime.params;
            doThrow(new IllegalArgumentException("invalid refreshed config")).doNothing()
                .when(f.plugin).validateConfig(anyMap());
            f.service.supervise();
            assertFalse(runtime.isClosed());
            assertTrue(runtime.isProtectionOnly());
            assertTrue(runtime.isEntrySetupBlocked());
            assertSame(priorParams, runtime.params);
            assertTrue(runtime.ensureEventLease());
            f.service.supervise();
            assertFalse(runtime.isClosed());
            assertFalse(runtime.isProtectionOnly());
            assertFalse(runtime.isEntrySetupBlocked());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void entryPreparationFailureStillRejectsRuntimeWithoutPositionManagementFacts() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            runtime.position = null;
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            doThrow(new IllegalStateException("entry preparation unavailable"))
                .when(execution).prepareOpenForRuntime(eq(3L), eq("BTCUSDT"), anyInt(), anyString());
            assertThrows(IllegalStateException.class,
                () -> ReflectionTestUtils.invokeMethod(f.service, "prepareTrading", runtime));
            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void retainedEntrySetupBlockStillPreventsOpenAfterPositionBecomesFlat() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            runtime.blockEntrySetup();
            runtime.position = null;
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE,
                Instant.now(), false, Instant.now(), BigDecimal.ZERO, BigDecimal.ZERO);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntryLocked",
                f.callbacks(), runtime, context, f.entryMaSnapshot(), null, null, null);
            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
            verify(f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class), never())
                .tryClaim(any(), any(), any(), any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void publishesNewPositionPeakOnlyAfterStateSave() throws Exception {
        Fixture f = fixture();
        try {
            var stateService = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            StrategyPositionPerformanceHub hub = mock(StrategyPositionPerformanceHub.class);
            f.dependencies.replace("positionPerformanceService", new StrategyPositionPerformanceService(stateService, hub));
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setHighestPriceSinceEntry(new BigDecimal("110"));

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionService.class), "updateRuntimeExtrema", f.callbacks(), f.runtime, new BigDecimal("120"));

            var order = inOrder(stateService, hub);
            order.verify(stateService).save(state);
            order.verify(hub).publish(argThat(event -> event.instanceId().equals(1L) && event.positionId().equals(4L) && event.highestPriceSinceEntry().equals(new BigDecimal("120"))));
            verifyNoMoreInteractions(hub);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void preparingNewOpenClearsPositionIdFromPreviousCycle() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            state.setPositionId(4L);

            var pending = f.dependencies.get(StrategyRuntimePendingStateService.class).prepareOpen((ActiveRuntime) f.runtime, "LONG", BigDecimal.ONE,
                new BigDecimal("100"), Instant.parse("2026-10-17T08:00:00Z"), "open-key",
                () -> f.dependencies.get(StrategyRuntimeContextService.class).resolveHardStopRatio((ActiveRuntime) f.runtime));

            assertEquals("OPEN_PENDING", pending.getStatus());
            assertEquals("OPEN", pending.getPendingAction());
            assertNull(pending.getPositionId());
            verify(f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class)).save(pending);
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LIVE", "TESTNET"})
    void marketRecoveryStatusKeepsTradingClosedUntilExplicitReady(String mode) throws Exception {
        Fixture f = fixture();
        try {
            var credential = (QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential");
            credential.setRunMode(mode);
            var connected = new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now());
            var recovering = new ExchangeGateway.MarketEvent("CONNECTING", "BTCUSDT", "1m", null, null, Instant.now());
            var disconnected = new ExchangeGateway.MarketEvent("DISCONNECTED", "BTCUSDT", "1m", null, null, Instant.now());

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, connected);
            assertTrue((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).decision, "marketHealthy"));
            // CONNECTING also means Kline REST recovery while WS remains open.
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, recovering);
            assertFalse((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).decision, "marketHealthy"));
            assertFalse((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).decision, "marketStreamReady"));

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, disconnected);
            assertFalse((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).decision, "marketHealthy"));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, connected);
            assertTrue((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).decision, "marketHealthy"));
            // CONNECTED event alone is insufficient: the independent hub health callback must also approve trading.
            assertFalse((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).decision, "marketStreamReady"));
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LIVE", "TESTNET"})
    void freshTradeUpdatesSlopeTelemetryWithoutOpeningTradeGate(String mode) throws Exception {
        Fixture f = fixture();
        try {
            var credential = (QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential");
            credential.setRunMode(mode);
            ReflectionTestUtils.setField(f.runtime, "plugin", new KlineSlopeRateStrategy());
            Object market = ReflectionTestUtils.getField(f.runtime, "market");
            ReflectionTestUtils.setField(market, "previousKlineOpen", new BigDecimal("100"));
            Instant open = Instant.now().minusSeconds(5);
            ReflectionTestUtils.setField(market, "currentKline", new ExchangeGateway.Kline(open, open.plusSeconds(60), new BigDecimal("101"), new BigDecimal("103"),
                new BigDecimal("99"), new BigDecimal("102"), BigDecimal.ONE, false));
            var event = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("102"), null, Instant.now());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, event);
            assertEquals(new BigDecimal("102"), ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).market, "latestTradePrice"));
            assertFalse((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).decision, "marketHealthy"));
            assertFalse((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).decision, "marketStreamReady"));
            var telemetry = f.dependencies.get(StrategySlopeTelemetryHub.class);
            verify(telemetry, atLeastOnce()).publish(any());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LIVE", "TESTNET"})
    void readyRealtimeTradeDispatchesEntryEvaluationWithoutSendingAnOrder(String mode) throws Exception {
        Fixture f = fixture();
        try {
            var credential = (QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential");
            credential.setRunMode(mode);
            ReflectionTestUtils.setField(f.runtime, "position", null);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            Object market = ReflectionTestUtils.getField(f.runtime, "market");
            Instant open = Instant.now().minusSeconds(5);
            ReflectionTestUtils.setField(market, "currentKline", new ExchangeGateway.Kline(open, open.plusSeconds(60), new BigDecimal("100"), new BigDecimal("103"),
                new BigDecimal("99"), new BigDecimal("101"), BigDecimal.ONE, false));
            ReflectionTestUtils.setField(market, "previousKlineOpen", new BigDecimal("100"));
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketHealthy", true);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", true);
            when(f.plugin.evaluateEntry(any(), anyMap())).thenReturn(Optional.empty());

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("102"), null,
                Instant.now()));

            verify(f.plugin, times(1)).evaluateEntry(argThat(ctx -> new BigDecimal("102").compareTo(ctx.currentPrice()) == 0), anyMap());
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            verify(execution, never()).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void nextFreshTradeReevaluatesEntryAfterBalanceSnapshotRecovers() throws Exception {
        Fixture f = fixture();
        try {
            var credential = (QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential");
            credential.setRunMode("LIVE");
            ReflectionTestUtils.setField(f.runtime, "position", null);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            var strategy = (QuantStrategy) ReflectionTestUtils.getField(f.runtime, "strategy");
            strategy.setDefaultOpenRatio(new BigDecimal("0.1"));
            Object market = ReflectionTestUtils.getField(f.runtime, "market");
            Instant open = Instant.now().minusSeconds(5);
            ReflectionTestUtils.setField(market, "currentKline", new ExchangeGateway.Kline(open, open.plusSeconds(60), new BigDecimal("100"), new BigDecimal("103"),
                new BigDecimal("99"), new BigDecimal("101"), BigDecimal.ONE, false));
            ReflectionTestUtils.setField(market, "previousKlineOpen", new BigDecimal("100"));
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketHealthy", true);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", true);
            when(f.plugin.evaluateEntry(any(), anyMap())).thenReturn(
                Optional.of(new EntrySignal(EntrySignal.Direction.LONG, "test-entry")),
                Optional.of(new EntrySignal(EntrySignal.Direction.LONG, "test-entry")));
            var balance = f.dependencies.get(org.dromara.quant.market.AccountBalanceCache.class);
            var snapshot = new org.dromara.quant.market.AccountBalanceSnapshot(3L, new BigDecimal("100"),
                new BigDecimal("100"), Set.of(), System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
            when(balance.requireSnapshot(3L)).thenThrow(
                new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("账户余额未就绪")).thenReturn(snapshot);
            var capacity = f.dependencies.get(org.dromara.quant.risk.OpenCapacityService.class);
            when(capacity.availableBalance(3L, snapshot)).thenReturn(BigDecimal.ZERO);

            Instant firstAt = Instant.now();
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime,
                new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("102"), null, firstAt));
            Instant secondAt = Instant.now();
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime,
                new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("103"), null, secondAt));

            verify(f.plugin, times(2)).evaluateEntry(any(), anyMap());
            verify(balance, times(2)).requireSnapshot(3L);
            verify(capacity).availableBalance(3L, snapshot);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            verify(execution, never()).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void oneMinuteMaFeedMaintainsIndependentClosedCandlesAndRequiresReadyFreshStream() throws Exception {
        Fixture f = fixture();
        try {
            ((QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential")).setRunMode("LIVE");
            ExchangeGateway gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            when(gateway.exchangeTimeOffsetMillis("LIVE")).thenReturn(0L);
            KlineSlopeRateStrategy slopePlugin = org.mockito.Mockito.spy(new KlineSlopeRateStrategy());
            ReflectionTestUtils.setField(f.runtime, "plugin", slopePlugin);
            ReflectionTestUtils.setField(f.runtime, "params", Map.of("entryAngleDegrees", 30));
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "entryMaEnabled", true);

            Instant latestClosedOpen = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MINUTES).minusSeconds(60L);
            List<ExchangeGateway.Kline> closedKlines = new ArrayList<>();
            for (int i = 1; i <= 7; i++) {
                Instant open = latestClosedOpen.minusSeconds((7L - i) * 60L);
                var kline = new ExchangeGateway.Kline(open, open.plusSeconds(59), BigDecimal.ONE, BigDecimal.TEN,
                    BigDecimal.ZERO, BigDecimal.valueOf(i), BigDecimal.ONE, true);
                closedKlines.add(kline);
                var ma = org.dromara.quant.market.OneMinuteMovingAverage.calculate(closedKlines);
                Instant now = Instant.now();
                var event = new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null, kline, now, null, now, false)
                    .withOneMinuteMa(ma.ma5(), ma.ma7(), ma.trend(), ma.ready());
                ReflectionTestUtils.invokeMethod(f.service, "onEntryMaMarketEvent", f.runtime, event);
            }

            Instant currentOpen = latestClosedOpen.plusSeconds(60L);
            Instant currentEventTime = Instant.now();
            var formingKline = new ExchangeGateway.Kline(currentOpen, currentOpen.plusSeconds(59), BigDecimal.ONE, BigDecimal.TEN,
                BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE, false);
            var ma = org.dromara.quant.market.OneMinuteMovingAverage.calculate(closedKlines);
            ReflectionTestUtils.invokeMethod(f.service, "onEntryMaMarketEvent", f.runtime,
                new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null, formingKline, currentEventTime, null, currentEventTime, false)
                    .withOneMinuteMa(ma.ma5(), ma.ma7(), ma.trend(), ma.ready()));
            Instant readyAt = Instant.now();
            ReflectionTestUtils.invokeMethod(f.service, "onEntryMaMarketEvent", f.runtime,
                new ExchangeGateway.MarketEvent("KLINE_READY", "BTCUSDT", "1m", null, null, readyAt, null, readyAt, false));
            ReflectionTestUtils.invokeMethod(f.service, "onEntryMaMarketEvent", f.runtime,
                new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, readyAt, null, readyAt, false));

            Object entryMa = ReflectionTestUtils.getField(f.runtime, "entryMa");
            Object snapshot = ReflectionTestUtils.invokeMethod(entryMa, "snapshot");
            assertTrue((boolean) ReflectionTestUtils.invokeMethod(snapshot, "ready"));
            assertEquals(0, new BigDecimal("5").compareTo((BigDecimal) ReflectionTestUtils.invokeMethod(snapshot, "ma5")));
            assertEquals(0, new BigDecimal("4").compareTo((BigDecimal) ReflectionTestUtils.invokeMethod(snapshot, "ma7")));
            assertEquals(latestClosedOpen, ReflectionTestUtils.invokeMethod(snapshot, "lastClosedKlineOpenTime"));

            Object maMarket = ReflectionTestUtils.getField(entryMa, "market");
            @SuppressWarnings("unchecked")
            Deque<BigDecimal> closedCloses = (Deque<BigDecimal>) ReflectionTestUtils.getField(maMarket, "closedKlineCloses");
            assertEquals(7, closedCloses.size());
            @SuppressWarnings("unchecked")
            Deque<BigDecimal> primaryCloses = (Deque<BigDecimal>) ReflectionTestUtils.getField(
                ReflectionTestUtils.getField(f.runtime, "market"), "closedKlineCloses");
            assertTrue(primaryCloses.isEmpty(), "1m candles must not be mixed into the strategy's primary interval market state");
            assertNull(ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyMarketDataReadinessService.class), "entryMaMarketBlockReason", f.runtime, snapshot));

            ((QuantStrategySymbol) ReflectionTestUtils.getField(f.runtime, "strategySymbol")).setIntervalCode("15m");
            ReflectionTestUtils.setField(f.runtime, "position", null);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            Instant decisionTime = Instant.now();
            var context = new org.dromara.quant.strategy.StrategyContext("BTCUSDT", null, null, BigDecimal.ONE, null,
                new BigDecimal("100"), decisionTime, false, decisionTime, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                10, null, null, false, 0);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntryLocked", f.callbacks(), f.runtime, context, f.entryMaSnapshot(), null, null, null);

            verify(slopePlugin).evaluateEntry(eq(context), eq(Map.of("entryAngleDegrees", 30)),
                argThat((BigDecimal ma5) -> ma5 != null && ma5.compareTo(new BigDecimal("5")) == 0),
                argThat((BigDecimal ma7) -> ma7 != null && ma7.compareTo(new BigDecimal("4")) == 0));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void unverifiedPositionFactsBlockNewEntryEvaluation() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ReflectionTestUtils.setField(f.runtime, "positionFactsReady", false);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            Object market = ReflectionTestUtils.getField(f.runtime, "market");
            Instant open = Instant.now().minusSeconds(5);
            ReflectionTestUtils.setField(market, "currentKline", new ExchangeGateway.Kline(open, open.plusSeconds(60), new BigDecimal("100"), new BigDecimal("103"),
                new BigDecimal("99"), new BigDecimal("101"), BigDecimal.ONE, false));
            ReflectionTestUtils.setField(market, "previousKlineOpen", new BigDecimal("100"));
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketHealthy", true);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", true);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("102"), null,
                Instant.now()));

            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void flatSnapshotMustFenceTheFirstFreshCandleBeforeRecoveryCanReleaseEntry() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ReflectionTestUtils.setField(f.runtime, "closed", true);
            Instant closeCandle = Instant.parse("2026-10-17T08:15:00Z");
            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE, closeCandle, false, Instant.now(),
                BigDecimal.ZERO, BigDecimal.ZERO);
            var guard = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "fenceSnapshotClosedCandle", f.callbacks(), f.runtime, context);

            verify(guard).blockClosedCandle(any(), any(), eq("BTCUSDT"), eq(closeCandle));
            // Repeated ticks must persist the closed-candle fence without resetting recovery backoff.
            long retryAt = System.currentTimeMillis() + 5_000L;
            ((ActiveRuntime) f.runtime).scheduleReconciliationAt(retryAt);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class),
                "fenceSnapshotClosedCandle", f.callbacks(), f.runtime, context);
            assertEquals(retryAt, ((ActiveRuntime) f.runtime).nextReconcileAt());
            verify(guard, times(2)).blockClosedCandle(any(), any(), eq("BTCUSDT"), eq(closeCandle));
            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void blockedEntryDiagnosticComputesSlopeOnceAndPreservesRecordedValues() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            runtime.position = null;
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            var plugin = mock(StrategyPlugin.class, withSettings().extraInterfaces(
                org.dromara.quant.strategy.spi.telemetry.StrategySlopeTelemetryCapability.class));
            ReflectionTestUtils.setField(runtime, "plugin", plugin);
            var telemetry = (org.dromara.quant.strategy.spi.telemetry.StrategySlopeTelemetryCapability) plugin;
            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("105"), BigDecimal.valueOf(100),
                BigDecimal.valueOf(100), Instant.parse("2026-12-23T11:00:00Z"), false, Instant.parse("2026-12-23T11:00:01Z"),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 10, null, null, false);
            var slope = KlineSlopeRateStrategy.calculateSlope(context, Map.of());
            assertTrue(slope.entryApproved());
            when(telemetry.evaluateSlope(any(), anyMap())).thenReturn(slope);
            var logs = mock(org.dromara.quant.decision.spi.StrategyDecisionLogCapability.class);
            f.dependencies.replace("decisionLogs", logs);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class),
                "logEntryDecision", runtime, context, "MAX_POSITIONS", "capacity");
            verify(telemetry, times(1)).evaluateSlope(eq(context), anyMap());
            verify(logs).record(argThat(e -> "MAX_POSITIONS".equals(e.reasonCode()) && "LONG".equals(e.direction())
                && slope.degrees().equals(e.angle()) && slope.entryThreshold().equals(e.threshold())));
            clearInvocations(telemetry, logs);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class),
                "logEntryDecision", runtime, context, "MAX_POSITIONS", "capacity", slope, true);
            verify(telemetry, never()).evaluateSlope(any(), anyMap());
            verify(logs).record(argThat(e -> "MAX_POSITIONS".equals(e.reasonCode()) && "LONG".equals(e.direction())
                && slope.degrees().equals(e.angle()) && slope.entryThreshold().equals(e.threshold())));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void protectionDegradedClearsOnlyAfterFlatStateAndProtectionCleanupAreConfirmed() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ((ActiveRuntime) f.runtime).protection.setDegraded(true);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionStatusService.class), "clearProtectionDegradedAfterConfirmedFlat", f.runtime);
            assertTrue(((ActiveRuntime) f.runtime).protection.isDegraded(), "unresolved protection cleanup must keep entries blocked");

            state.setRecoveryRequired(false);
            state.setUnsafeRecovery(false);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionStatusService.class), "clearProtectionDegradedAfterConfirmedFlat", f.runtime);
            assertFalse(((ActiveRuntime) f.runtime).protection.isDegraded());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void confirmedProtectionRecoveryClearsOnlyItsStaleInstanceError() throws Exception {
        Fixture f = fixture();
        try {
            var mapper = f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class);
            when(mapper.updateById(f.instance)).thenReturn(1);
            f.instance.setLastError("交易所保护创建/同步失败，保留本地止损并等待恢复: timeout");

            f.protectionStatusService.clearProtectionErrorAfterConfirmedSync((ActiveRuntime) f.runtime);

            assertEquals("", f.instance.getLastError());
            verify(mapper).updateById(f.instance);

            f.instance.setLastError("strategy execution failed");
            clearInvocations(mapper);
            f.protectionStatusService.clearProtectionErrorAfterConfirmedSync((ActiveRuntime) f.runtime);

            assertEquals("strategy execution failed", f.instance.getLastError());
            verify(mapper, never()).updateById(any(QuantStrategyInstance.class));
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LIVE", "TESTNET"})
    void staleRealtimeTradeNeverReachesEntryEvaluationEvenWhenMarketIsReady(String mode) throws Exception {
        Fixture f = fixture();
        try {
            ((QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential")).setRunMode(mode);
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketHealthy", true);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", true);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).market, "latestTradePrice", new BigDecimal("90"));
            Instant receivedAt = Instant.now();
            var staleTrade = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("102"), null, receivedAt.minusSeconds(120), 25L, receivedAt, false);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, staleTrade);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, staleTrade);
            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
            assertEquals(new BigDecimal("90"), ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).market, "latestTradePrice"), "stale events must not overwrite the runtime price");
            assertFalse(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconcileRequested")).get(),
                "stale market events must not enqueue repeated position reconciliation");
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            verify(execution, never()).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void exchangeFreshTradeIsNotDroppedBecauseLocalClockIsAhead() throws Exception {
        Fixture f = fixture();
        try {
            ExchangeGateway gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            when(gateway.exchangeTimeOffsetMillis("LIVE")).thenReturn(-2_979L);
            ((QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential")).setRunMode("LIVE");
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketHealthy", true);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", true);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            Instant now = Instant.now();
            Object market = ReflectionTestUtils.getField(f.runtime, "market");
            Instant open = now.minusSeconds(5);
            ReflectionTestUtils.setField(market, "currentKline", new ExchangeGateway.Kline(open, open.plusSeconds(60), new BigDecimal("100"), new BigDecimal("103"),
                new BigDecimal("99"), new BigDecimal("101"), BigDecimal.ONE, false));
            ReflectionTestUtils.setField(market, "previousKlineOpen", new BigDecimal("100"));
            when(f.plugin.evaluateEntry(any(), anyMap())).thenReturn(Optional.empty());

            Instant receivedAt = now.minusMillis(40);
            var event = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("102"), null, now.minusMillis(3_100), 25L, receivedAt, false);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, event);

            verify(f.plugin, times(1)).evaluateEntry(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LIVE", "TESTNET"})
    void fillReconciliationRequestIsRetainedDuringExitCoordination(String mode) throws Exception {
        Fixture f = fixture();
        try {
            ((QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential")).setRunMode(mode);
            var exitCoordinating = (java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "exitCoordinating");
            var reconcileRequested = (java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconcileRequested");
            exitCoordinating.set(true);
            // UserDataStreamHub's order-fill listener invokes this method; concurrent
            // exit coordination must coalesce the request instead of losing it.
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "requestReconciliation", f.callbacks(), f.runtime);
            assertTrue(reconcileRequested.get(), "fill-driven reconciliation must remain queued");
            assertFalse(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).get(), "exit coordinator owns the position until it " +
                "releases its gate");
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void newlyCreatedRuntimeMustNotAssumeMarketStreamIsReady() throws Exception {
        Fixture f = fixture();
        try {
            assertFalse((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).decision, "marketStreamReady"), "LIVE and TESTNET must wait for an explicit healthy market-stream callback");
            assertFalse((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).decision, "marketHealthy"), "No trading decision is allowed before live market readiness");
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void marketEventLeaseGateDoesNotPerformSynchronousLeaseRenewal() throws Exception {
        Fixture f = fixture();
        try {
            var lease = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
            ((ActiveRuntime) f.runtime).updateLeaseSnapshot(null);
            assertFalse((boolean) ((ActiveRuntime) f.runtime).ensureEventLease(),
                "an unverified lease must fail closed");
            verify(lease, never()).acquireOrRenew(any(), any(), any(), any());

            ((ActiveRuntime) f.runtime).updateLeaseSnapshot(leaseSnapshot());
            assertTrue((boolean) ((ActiveRuntime) f.runtime).ensureEventLease());
            verify(lease, never()).acquireOrRenew(any(), any(), any(), any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void independentLeaseRenewalFailureFencesRuntimeDecisions() throws Exception {
        Fixture f = fixture();
        try {
            var lease = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketHealthy", true);
            when(lease.acquireOrRenewSnapshot(any(), any(), any(), any())).thenReturn(null);

            ((ActiveRuntime) f.runtime).updateLeaseSnapshot(null);
            f.service.renewActiveRuntimeLeases();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "leaseRenewing")).get()
                && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }

            assertNull(((ActiveRuntime) f.runtime).leaseSnapshot(), "failed renewal cannot create an ownership proof");
            assertTrue((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).decision, "marketHealthy"),
                "lease renewal failure must not poison the independent public-market health state");
            assertFalse((boolean) ((ActiveRuntime) f.runtime).ensureEventLease());
            verify(lease, atLeastOnce()).acquireOrRenewSnapshot(any(), any(), any(), any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void shutdownDoesNotWaitForeverOrReleaseLeaseWhileRenewalIsStuck() throws Exception {
        Fixture f = fixture();
        var lease = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        var renewalEntered = new java.util.concurrent.CountDownLatch(1);
        var allowRenewalToFinish = new java.util.concurrent.CountDownLatch(1);
        try {
            when(lease.acquireOrRenewSnapshot(any(), any(), any(), any())).thenAnswer(invocation -> {
                renewalEntered.countDown();
                assertTrue(allowRenewalToFinish.await(5, java.util.concurrent.TimeUnit.SECONDS));
                return leaseSnapshot();
            });
            f.service.renewActiveRuntimeLeases();
            assertTrue(renewalEntered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            @SuppressWarnings("unchecked")
            java.util.Map<Long, ?> runtimes = (java.util.Map<Long, ?>) ReflectionTestUtils.getField(f.service, "activeRuntimes");
            runtimes.clear();

            long started = System.nanoTime();
            closeRuntime(f);
            long elapsedMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertTrue(elapsedMillis < 3_500L, "shutdown must be bounded when lease renewal is stuck");
            verify(lease, never()).release(1L, 3L, "BTCUSDT");
            assertNull(((ActiveRuntime) f.runtime).leaseSnapshot());
        } finally {
            allowRenewalToFinish.countDown();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "leaseRenewing")).get()
                && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            f.service.destroy();
        }
    }

    @Test
    void lateLeaseRenewalReleasesLeaseWhenRuntimeClosesInFlight() throws Exception {
        Fixture f = fixture();
        try {
            var lease = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
            var renewalEntered = new java.util.concurrent.CountDownLatch(1);
            var allowRenewalToFinish = new java.util.concurrent.CountDownLatch(1);
            when(lease.acquireOrRenewSnapshot(any(), any(), any(), any())).thenAnswer(invocation -> {
                renewalEntered.countDown();
                assertTrue(allowRenewalToFinish.await(2, java.util.concurrent.TimeUnit.SECONDS));
                return leaseSnapshot();
            });

            f.service.renewActiveRuntimeLeases();
            assertTrue(renewalEntered.await(2, java.util.concurrent.TimeUnit.SECONDS), "renewal task should reach the database call");
            var closeFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            Thread closer = Thread.ofVirtual().start(() -> {
                try {
                    closeRuntime(f);
                } catch (Throwable ex) {
                    closeFailure.set(ex);
                }
            });
            long closeDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (!(boolean) ReflectionTestUtils.getField(f.runtime, "closed") && System.nanoTime() < closeDeadline) {
                Thread.sleep(5);
            }
            assertTrue((boolean) ReflectionTestUtils.getField(f.runtime, "closed"), "shutdown should fence the runtime before waiting for lease operations");
            allowRenewalToFinish.countDown();
            closer.join(2_000);
            assertFalse(closer.isAlive(), "shutdown should release the lease after the in-flight renewal completes");
            assertNull(closeFailure.get(), "runtime shutdown must finish without exception");
            assertNull(((ActiveRuntime) f.runtime).leaseSnapshot());
            verify(lease).release(1L, 3L, "BTCUSDT");
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void shutdownRenewsLeaseWhileWaitingForInFlightProtectionTask() throws Exception {
        Fixture f = fixture();
        try {
            var lease = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
            java.util.concurrent.Future<?> protectionTask = mock(java.util.concurrent.Future.class);
            when(protectionTask.get(anyLong(), any(java.util.concurrent.TimeUnit.class)))
                .thenThrow(new java.util.concurrent.TimeoutException("still running"))
                .thenReturn(null);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).protection, "protectionTask", protectionTask);

            closeRuntime(f);

            verify(lease).acquireOrRenew(1L, 3L, "BTCUSDT", 1L);
            verify(lease).release(1L, 3L, "BTCUSDT");
            assertTrue(((ActiveRuntime) f.runtime).isClosed());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void leaseRenewalExceptionKeepsRuntimeFencedAndReleasesRenewalGuard() throws Exception {
        Fixture f = fixture();
        try {
            var lease = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
            when(lease.acquireOrRenewSnapshot(any(), any(), any(), any())).thenThrow(new IllegalStateException("database unavailable"));

            ((ActiveRuntime) f.runtime).updateLeaseSnapshot(null);
            f.service.renewActiveRuntimeLeases();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "leaseRenewing")).get()
                && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }

            assertNull(((ActiveRuntime) f.runtime).leaseSnapshot(),
                "an exception cannot renew an absent or expired proof");
            assertFalse(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "leaseRenewing")).get(),
                "the renewal guard must be released after an exception");
            assertFalse((boolean) ((ActiveRuntime) f.runtime).ensureEventLease());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void persistedStepIsRestoredAndExtremaAdvanceItWithoutRegression() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "plugin", new KlineSlopeRateStrategy());
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setHighestStep(7);
            state.setHighestPriceSinceEntry(new BigDecimal("100"));
            var event = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("100"), null, Instant.now());
            StrategyContext restored = ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeContextService.class), "buildContext", f.runtime, new BigDecimal("100"), event);
            assertEquals(7, restored.highestStep());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionService.class), "updateRuntimeExtrema", f.callbacks(), f.runtime, new BigDecimal("110"));
            assertTrue(state.getHighestStep() > 7);
            int peak = state.getHighestStep();
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionService.class), "updateRuntimeExtrema", f.callbacks(), f.runtime, new BigDecimal("100"));
            assertEquals(peak, state.getHighestStep());
            verify(f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class), atLeastOnce()).save(state);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void extremaVersionConflictKeepsStreamConnectedAndBlocksDecisionsUntilReconciliation() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            var states = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            doThrow(new org.dromara.quant.runtime.service.StrategyPositionStateService.StateConflictException(1L)).when(states).save(state);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketHealthy", true);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", true);
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).set(true);
            var event = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("120"), null, Instant.now());
            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, event));
            assertEquals(true, ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).decision, "marketHealthy"));
            assertEquals(true, ReflectionTestUtils.getField(f.runtime, "stateRefreshRequired"));
            assertEquals(false, ReflectionTestUtils.getField(f.runtime, "positionFactsReady"));
            assertEquals(new BigDecimal("120"), state.getHighestPriceSinceEntry());
            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime,
                new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("125"), null, Instant.now())));
            verify(states, times(1)).save(state);
            verify(f.plugin, never()).evaluateExit(any(), anyMap());
            assertEquals(new BigDecimal("125"), state.getHighestPriceSinceEntry());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,false,OPEN", "false,false,OPEN", "true,true,OPEN", "true,false,CLOSED"})
    void versionReloadPreservesUnpersistedExtremaOnlyWithinSamePositionCycle(boolean sameCycle, boolean costChanged, String status) throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setVersion(1);
            state.setHighestPriceSinceEntry(new BigDecimal("120"));
            state.setLowestPriceSinceEntry(new BigDecimal("90"));
            state.setHighestStep(4);
            ReflectionTestUtils.setField(f.runtime, "extremaPersistencePending", true);
            var latest = new QuantStrategyPositionState();
            org.springframework.beans.BeanUtils.copyProperties(state, latest);
            latest.setVersion(2);
            latest.setHighestPriceSinceEntry(new BigDecimal("110"));
            latest.setLowestPriceSinceEntry(new BigDecimal("95"));
            latest.setHighestStep(2);
            latest.setStatus(status);
            if (costChanged) {
                latest.setEntryPrice(new BigDecimal("101"));
            }
            if (!sameCycle) {
                latest.setPositionCycleKey("next-cycle");
            }
            var states = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            when(states.findByInstance(1L)).thenReturn(latest);
            var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(
                new org.apache.ibatis.session.Configuration(), "extrema-reload-test"), QuantPosition.class);
            when(mapper.selectList(any())).thenReturn(List.of());
            var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            when(reconciliation.runtimePositionSnapshot(any())).thenReturn(List.of());

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePosition", f.callbacks(), f.runtime);

            assertSame(latest, ReflectionTestUtils.getField(f.runtime, "state"));
            boolean merge = sameCycle && !"CLOSED".equals(status);
            assertEquals(new BigDecimal(merge ? "120" : "110"), latest.getHighestPriceSinceEntry());
            assertEquals(new BigDecimal(merge ? "90" : "95"), latest.getLowestPriceSinceEntry());
            assertEquals(merge && !costChanged ? 4 : 2, latest.getHighestStep());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void completedPositionVerificationReleasesStateConflictBarrier() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setVersion(2);
            ReflectionTestUtils.setField(f.runtime, "stateRefreshRequired", true);
            ReflectionTestUtils.setField(f.runtime, "positionFactsReady", false);
            var states = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            when(states.findByInstance(1L)).thenReturn(state);
            var position = (QuantPosition) ReflectionTestUtils.getField(f.runtime, "position");
            var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(
                new org.apache.ibatis.session.Configuration(), "extrema-resume-test"), QuantPosition.class);
            when(mapper.selectList(any())).thenReturn(List.of(position));
            var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            when(reconciliation.runtimePositionSnapshot(any())).thenReturn(List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE,
                new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null)));

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePosition", f.callbacks(), f.runtime);

            verify(states).save(state);
            assertEquals(false, ReflectionTestUtils.getField(f.runtime, "stateRefreshRequired"));
            assertEquals(true, ReflectionTestUtils.getField(f.runtime, "positionFactsReady"));
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void protectionWorkDoesNotDispatchAfterExitCoordinationStarts(boolean beforeWorker) throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            var executor = mock(java.util.concurrent.ExecutorService.class);
            var work = new java.util.concurrent.atomic.AtomicReference<Runnable>();
            when(executor.submit(any(Runnable.class))).thenAnswer(call -> {
                work.set(call.getArgument(0));
                return java.util.concurrent.CompletableFuture.completedFuture(null);
            });
            var callbacks = new StrategyRuntimeCallbacks(executor, f.callbacks().reconciliation(), f.callbacks().exitEvaluation());
            if (!beforeWorker) {
                when(f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class)
                    .acquireOrRenew(any(), any(), any(), any())).thenAnswer(call -> {
                        runtime.tryBeginExit();
                        return true;
                    });
            }
            f.dependencies.get(StrategyRuntimeProtectionService.class).requestProtectionSync(callbacks, runtime, true);
            assertNotNull(work.get());
            if (beforeWorker) assertTrue(runtime.tryBeginExit());
            work.get().run();
            verify(f.protection, never()).ensureMarginHardStop(any(), any(), any(), anyBoolean());
            verify(f.protection, never()).syncStrategyProtections(any(), any(), any(), anyList(), any(), any(), anyBoolean());
        } finally {
            ((ActiveRuntime) f.runtime).finishExit();
            f.service.destroy();
        }
    }

    @Test
    void staleProtectionSyncRepeatsWithLatestPartialPositionQuantity() throws Exception {
        Fixture f = fixture();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        var quantities = new java.util.concurrent.CopyOnWriteArrayList<BigDecimal>();
        try {
            var position = (QuantPosition) ReflectionTestUtils.getField(f.runtime, "position");
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            position.setMarkPrice(new BigDecimal("100"));
            when(f.protection.confirmedStep(any(), any())).thenReturn(0);
            doAnswer(call -> {
                QuantPosition snapshot = call.getArgument(1);
                quantities.add(snapshot.getQuantity());
                if (first.compareAndSet(true, false)) {
                    entered.countDown();
                    assertTrue(release.await(2, java.util.concurrent.TimeUnit.SECONDS));
                }
                return new org.dromara.quant.protection.domain.QuantProtectionOrder();
            }).when(f.protection).ensureMarginHardStop(any(), any(), any(), anyBoolean());

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "requestProtectionSync", f.callbacks(), f.runtime, true);
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));

            position.setQuantity(new BigDecimal("0.4"));
            state.setPositionQty(new BigDecimal("0.4"));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "requestProtectionSync", f.callbacks(), f.runtime, true);
            release.countDown();

            ((ActiveRuntime) f.runtime).protection.currentTask()
                .get(10, java.util.concurrent.TimeUnit.SECONDS);

            assertTrue(quantities.size() >= 2, "数量变化后必须再次同步保护");
            assertEquals(new BigDecimal("0.4"), quantities.get(quantities.size() - 1),
                "最后一次保护同步必须使用已核实的剩余持仓数量");
        } finally {
            release.countDown();
            f.service.destroy();
        }
    }

    @Test
    void persistedOpenPositionRecoveryFlagBlocksEntryWithoutRuntimeDegradedFlag() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(false);
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ((ActiveRuntime) f.runtime).protection.setDegraded(false);
            ReflectionTestUtils.setField(f.runtime, "runtimeEnabled", true);
            ((org.dromara.quant.strategy.domain.QuantStrategySymbol) ReflectionTestUtils.getField(f.runtime, "strategySymbol")).setRuntimeEnabled(true);
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).set(true);

            ReflectionTestUtils.invokeMethod(f.service, "resumeRecoveryIfNeeded", f.runtime);
            assertTrue(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconcileRequested")).get());

            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE,
                Instant.parse("2026-10-16T00:00:00Z"), false, Instant.now(), BigDecimal.ONE, BigDecimal.ONE);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry", f.callbacks(), f.runtime, context, null,
                (KlineSlopeRateStrategy.SlopeEvaluation) null);

            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void confirmedStepOnlyAdvancesAfterSuccessfulCurrentCycleProtection() throws Exception {
        Fixture f = fixture();
        try {
            when(((StrategyProtectionPolicy) f.plugin).supportsStepProtection(anyMap())).thenReturn(true);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setHighestStep(5);
            state.setConfirmedProtectionStep(2);
            ((QuantPosition) ReflectionTestUtils.getField(f.runtime, "position")).setMarkPrice(new BigDecimal("100"));
            when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean())).thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());
            when(f.protection.confirmedStep(any(), any())).thenReturn(5);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "ensureHardStop", f.callbacks(), f.runtime);
            verify(f.protection, timeout(2_000)).confirmedStep(any(), any());
            for (int i = 0; i < 100 && ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "protectionSyncing")).get(); i++) {
                Thread.sleep(20);
            }
            assertEquals(5, state.getConfirmedProtectionStep());
            assertEquals(5, state.getHighestStep());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void strategyWithoutStepProtectionDoesNotReadOrPersistConfirmedStep() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setHighestStep(4);
            state.setConfirmedProtectionStep(1);
            ((QuantPosition) ReflectionTestUtils.getField(f.runtime, "position")).setMarkPrice(new BigDecimal("100"));
            when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean())).thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "ensureHardStop", f.callbacks(), f.runtime);
            for (int i = 0; i < 100 && ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "protectionSyncing")).get(); i++) {
                Thread.sleep(20);
            }

            verify(f.protection, never()).confirmedStep(any(), any());
            assertEquals(1, state.getConfirmedProtectionStep());
            assertEquals(4, state.getHighestStep());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void failedStepPersistenceIsRetriedAfterPriceRetraces() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "plugin", new KlineSlopeRateStrategy());
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            var states = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            doThrow(new IllegalStateException("database unavailable")).doNothing().when(states).save(state);
            assertThrows(IllegalStateException.class, () -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionService.class), "updateRuntimeExtrema", f.callbacks(), f.runtime, new BigDecimal("110")));
            int peak = state.getHighestStep();
            assertTrue(peak > 0);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionService.class), "updateRuntimeExtrema", f.callbacks(), f.runtime, new BigDecimal("100"));
            verify(states, times(2)).save(state);
            assertEquals(peak, state.getHighestStep());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void failedProtectionCannotAdvanceConfirmedStep() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setHighestStep(5);
            state.setConfirmedProtectionStep(2);
            doThrow(new IllegalStateException("query timeout")).when(f.protection).syncStrategyProtections(any(), any(), any(), anyList(), any(), any(), anyBoolean());
            when(f.protection.confirmedStep(any(), any())).thenReturn(5);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "ensureHardStop", f.callbacks(), f.runtime);
            for (int i = 0; i < 100 && ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "protectionSyncing")).get(); i++) {
                Thread.sleep(20);
            }
            assertEquals(2, state.getConfirmedProtectionStep());
            assertEquals(5, state.getHighestStep());
            verify(f.protection, never()).confirmedStep(any(), any());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void slowPendingOrderRecoveryMustNotBlockMarketOrOverwriteChangedPending(boolean fullReconciliation) throws Exception {
        Fixture f = fixture();
        var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
        state.setPendingAction("OPEN");
        state.setPendingOrderId(55L);
        state.setPendingOrderTime(System.currentTimeMillis());
        var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        when(gateway.queryOrder(any(), any(), any(), any())).thenAnswer(invocation -> {
            entered.countDown();
            release.await(3, java.util.concurrent.TimeUnit.SECONDS);
            return new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "old", "BUY", "MARKET", "CANCELED", BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, Instant.now());
        });
        try {
            var recovery = executor.submit(() -> ReflectionTestUtils.invokeMethod(
                f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class),
                fullReconciliation ? "reconcilePosition" : "reconcilePendingExecution", f.callbacks(), f.runtime));
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            var update = executor.submit(() -> {
                synchronized (f.runtime) {
                    state.setPendingOrderId(66L);
                    ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("110"), null
                        , Instant.now()));
                }
            });
            assertDoesNotThrow(() -> update.get(300, java.util.concurrent.TimeUnit.MILLISECONDS));
            release.countDown();
            recovery.get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(66L, state.getPendingOrderId());
            assertEquals("OPEN", state.getPendingAction());
        } finally {
            release.countDown();
            executor.shutdownNow();
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void missingOrderOnlyClearsConfirmedFailedFlatOpen(boolean failed) throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingAction("OPEN");
            var instance = (QuantStrategyInstance) ReflectionTestUtils.getField(f.runtime, "instance");
            state.setPendingIdempotencyKey("STRATEGY:" + instance.getId() + ":OPEN:1797000000000");
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setPendingOrderId(55L);
            state.setPendingNotFoundConfirmations(2);
            var record = new org.dromara.quant.execution.domain.QuantExecutionRecord();
            record.setExecutionStatus(failed ? "FAILED" : "UNKNOWN");
            var states = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, record, null, List.of());
            if (failed) {
                verify(states).markClosedClearingOtherRecovery(state);
                verify(f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class))
                    .releaseFailedOpenEntry(any(), any(), any(), any(), any());
            } else {
                verify(states, never()).markClosedClearingOtherRecovery(any());
                verify(f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class), never())
                    .releaseFailedOpenEntry(any(), any(), any(), any(), any());
                assertEquals("OPEN", state.getPendingAction());
                assertTrue(Boolean.TRUE.equals(state.getRecoveryRequired()));
            }
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void confirmedFailedFlatOpenReleasesItsExactCandleGuard() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            var instance = (QuantStrategyInstance) ReflectionTestUtils.getField(f.runtime, "instance");
            var credential = (org.dromara.quant.credential.domain.QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential");
            var symbol = (org.dromara.quant.market.domain.QuantSymbol) ReflectionTestUtils.getField(f.runtime, "symbol");
            long candleOpenMillis = 1_797_000_000_000L;
            state.setPendingAction("OPEN");
            state.setPendingIdempotencyKey("STRATEGY:" + instance.getId() + ":OPEN:" + candleOpenMillis);
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setPendingOrderId(55L);
            state.setPendingNotFoundConfirmations(2);
            var record = new org.dromara.quant.execution.domain.QuantExecutionRecord();
            record.setExecutionStatus("FAILED");
            var guard = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class);

            doCallRealMethod().when(guard).releaseFailedOpenEntry(any(), any(), any(), any(), any());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, record, null, List.of());

            verify(guard).release(instance.getId(), credential.getId(), symbol.getSymbol(), Instant.ofEpochMilli(candleOpenMillis));
            verify(f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class)).markClosedClearingOtherRecovery(state);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void missingOrderRetainsAndRefreshesConfirmedExposure() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingAction("OPEN");
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setPendingOrderId(55L);
            state.setPendingNotFoundConfirmations(2);
            var record = new org.dromara.quant.execution.domain.QuantExecutionRecord();
            record.setExecutionStatus("FAILED");
            var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(), "test"), QuantPosition.class);
            QuantPosition position = (QuantPosition) ReflectionTestUtils.getField(f.runtime, "position");
            position.setQuantity(new BigDecimal("0.5"));
            when(mapper.selectList(any())).thenReturn(List.of(position));
            var snapshots = List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("0.5"), new BigDecimal("100"), new BigDecimal("101"), BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.TEN, 10, null, null));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, record, null, snapshots);
            assertEquals(new BigDecimal("0.5"), ((QuantPosition) ReflectionTestUtils.getField(f.runtime, "position")).getQuantity());
            assertEquals("OPEN", state.getPendingAction());
            verify(f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class), never()).markClosed(any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void slopeWarmupRejectsMissingAndDiscontinuousReferenceCandles() throws Exception {
        Fixture f = fixture();
        try {
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            when(gateway.queryKlines(any(), any(), anyInt())).thenReturn(List.of());
            assertThrows(IllegalStateException.class, () -> ReflectionTestUtils.invokeMethod(f.service, "loadInitialMarket", "LIVE", "BTCUSDT", "1m", Map.of(), 1));
            var now = Instant.now();
            var older = new ExchangeGateway.Kline(now.minusSeconds(120), now.minusSeconds(60).minusMillis(1), BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN,
                BigDecimal.ONE, true);
            var current = new ExchangeGateway.Kline(now, now.plusSeconds(60).minusMillis(1), BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ONE, false);
            when(gateway.queryKlines(any(), any(), anyInt())).thenReturn(List.of(older, current));
            assertThrows(IllegalStateException.class, () -> ReflectionTestUtils.invokeMethod(f.service, "loadInitialMarket", "LIVE", "BTCUSDT", "1m", Map.of(), 1));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void identicalProtectionTargetsAreMergedButChangesAndPeriodicChecksRemain() throws Exception {
        Fixture f = fixture();
        try {
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "protectionSyncing")).set(true);
            var requested = (java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "protectionRequested");
            StrategyContext context = ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeContextService.class), "buildContext", f.runtime, new BigDecimal("100"), new ExchangeGateway.MarketEvent("TRADE",
                "BTCUSDT", "1m", new BigDecimal("100"), null, Instant.now()));
            when(((StrategyProtectionPolicy) f.plugin).evaluateProtection(any(), anyMap())).thenReturn(List.of(new ProtectionSignal("STEP_TP", "STOP_MARKET", BigDecimal.ONE,
                ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("99"), "test")));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "syncPluginProtections", f.callbacks(), f.runtime, context);
            assertTrue(requested.getAndSet(false));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "syncPluginProtections", f.callbacks(), f.runtime, context);
            assertFalse(requested.get());
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).protection, "lastProtectionRequestNanos", System.nanoTime() - java.util.concurrent.TimeUnit.SECONDS.toNanos(16));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "syncPluginProtections", f.callbacks(), f.runtime, context);
            assertTrue(requested.getAndSet(false));
            when(((StrategyProtectionPolicy) f.plugin).evaluateProtection(any(), anyMap())).thenReturn(List.of(new ProtectionSignal("STEP_TP", "STOP_MARKET", BigDecimal.ONE,
                ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("100"), "test")));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "syncPluginProtections", f.callbacks(), f.runtime, context);
            assertTrue(requested.get());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void protectionFailureKeepsLocalExitAndSupervisionAlive() throws Exception {
        Fixture f = fixture();
        when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean())).thenThrow(new IllegalStateException("timeout"));
        ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "ensureHardStop", f.callbacks(), f.runtime);
        assertEquals("RUNNING", f.instance.getStatus(), "must retain protection supervision");
        ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", true);
        ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
        ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("90"), null,
            Instant.now()));
        verify(f.plugin).evaluateExit(any(), anyMap());
    }

    @Test
    void routinePositionReconciliationDoesNotSuppressRiskReducingExitEvaluation() throws Exception {
        Fixture f = fixture();
        try {
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).set(true);
            ReflectionTestUtils.setField(f.runtime, "positionReconciling", true);
            var properties = (QuantProperties) f.dependencies.get(org.dromara.quant.config.QuantProperties.class);
            properties.getProtection().setConfirmationWaitMillis(10_000);
            when(f.plugin.evaluateExit(any(), anyMap())).thenReturn(List.of(new ExitSignal("LOCAL_STOP_LOSS", BigDecimal.ONE, "test", false, "LOCAL_STOP",
                ExitSignal.QuantityBase.CURRENT)));
            var context = new StrategyContext("BTCUSDT", "LONG", new BigDecimal("100"), new BigDecimal("90"), null, null, Instant.now(), false, Instant.now(), BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.TEN, 10, null, null, false);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionService.class), "evaluateExit", f.callbacks(), f.runtime, context);

            verify(f.plugin).evaluateExit(any(), anyMap());
            assertTrue(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "exitCoordinating")).get());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void historicalReplayOnlyUpdatesMarketAndMustNotTrade() throws Exception {
        Fixture f = fixture();
        ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
        var candle = new ExchangeGateway.Kline(Instant.now().minusSeconds(60), Instant.now(), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true);
        var replay = new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null, candle, Instant.now(), null, Instant.now(), true);
        ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, replay);
        verify(f.plugin, never()).evaluateExit(any(), anyMap());
        verify(f.plugin, never()).evaluateEntry(any(), anyMap());
    }

    @Test
    void filledExitWithStalePositionMustRemainPending() throws Exception {
        Fixture f = fixture();
        var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("FIRST_TAKE_PROFIT");
        state.setPendingOrderId(55L);
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setDirection("LONG");
        var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
        var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
        var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(),
            "test"), QuantPosition.class);
        when(mapper.selectList(any())).thenReturn(List.of((QuantPosition) ReflectionTestUtils.getField(f.runtime, "position")));
        when(reconciliation.refreshSymbolPosition(any(), any(), any())).thenReturn(List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE,
            new BigDecimal("100"), new BigDecimal("101"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null)));
        when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "close", "SELL", "MARKET", "FILLED", BigDecimal.ZERO,
            new BigDecimal("0.5"), new BigDecimal("0.5"), Instant.now()));
        when(gateway.queryPositions(any(), any())).thenReturn(List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, new BigDecimal("100"),
            new BigDecimal("101"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null)));
        ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime);
        assertEquals("EXIT_PENDING", state.getStatus());
        assertEquals(55L, state.getPendingOrderId());
        assertFalse(Boolean.TRUE.equals(state.getFirstTakeProfitTriggered()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void partiallyFilledExitRetainsPendingEvenWhenPositionIsEmpty(boolean emptyPosition) throws Exception {
        Fixture f = fixture();
        var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
        var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
        var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
        var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(),
            "test"), QuantPosition.class);
        when(mapper.selectOne(any())).thenReturn((QuantPosition) ReflectionTestUtils.getField(f.runtime, "position"));
        when(gateway.queryPositions(any(), any())).thenReturn(emptyPosition ? List.of() : List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("0.9"),
            new BigDecimal("100"), new BigDecimal("101"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null)));
        when(execution.closeByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(new org.dromara.quant.execution.ExecutionResult(true, "PARTIALLY_FILLED"
            , 55L, "close"));
        when(f.plugin.evaluateExit(any(), anyMap())).thenReturn(List.of(new ExitSignal("FIRST_TAKE_PROFIT", new BigDecimal("0.5"), "test", true)));
        ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", true);
        ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
        ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("101"), null,
            Instant.now()));
        ((java.util.concurrent.Future<?>) ReflectionTestUtils.getField(f.runtime, "exitTask")).get(7, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals("EXIT_PENDING", state.getStatus());
        assertEquals(55L, state.getPendingOrderId());
        assertFalse(Boolean.TRUE.equals(state.getFirstTakeProfitTriggered()));
        f.service.destroy();
    }

    @Test
    void staleTradeDoesNotRestoreExtremaOrTrade() throws Exception {
        Fixture f = fixture();
        var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
        try {
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("110"), null,
                Instant.now().minusSeconds(4), 42L, Instant.now().minusSeconds(4), false));
            assertNull(state.getHighestPriceSinceEntry(), "expired events must not mutate position facts");
            verify(f.plugin, never()).evaluateExit(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void slowProtectionMustNotBlockMarketUpdates() throws Exception {
        Fixture f = fixture();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean())).thenAnswer(invocation -> {
            entered.countDown();
            release.await(3, java.util.concurrent.TimeUnit.SECONDS);
            return new org.dromara.quant.protection.domain.QuantProtectionOrder();
        });
        try {
            executor.submit(() -> {
                synchronized (f.runtime) {
                    ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "ensureHardStop", f.callbacks(), f.runtime);
                }
            });
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            var update = executor.submit(() -> {
                ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("110"), null,
                    Instant.now()));
            });
            assertDoesNotThrow(() -> update.get(300, java.util.concurrent.TimeUnit.MILLISECONDS));
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            assertEquals(new BigDecimal("110"), state.getHighestPriceSinceEntry());
        } finally {
            release.countDown();
            executor.shutdownNow();
            f.service.destroy();
        }
    }

    @Test
    void lateProtectionForClosedPositionIsCleanedWithoutConfirmingCurrentPosition() throws Exception {
        Fixture f = fixture();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean())).thenAnswer(invocation -> {
            entered.countDown();
            release.await(3, java.util.concurrent.TimeUnit.SECONDS);
            return new org.dromara.quant.protection.domain.QuantProtectionOrder();
        });
        try {
            var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
            executor.submit(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "ensureHardStop", f.callbacks(), f.runtime));
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            synchronized (f.runtime) {
                ReflectionTestUtils.setField(f.runtime, "position", null);
            }
            release.countDown();
            verify(f.protection, timeout(1000).atLeastOnce()).cancelActiveProtectionOrders(eq(3L), eq(4L), eq("cycle"), eq(true));
            assertFalse((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "hardStopConfirmed"));
            executor.shutdownNow();
        } finally {
            release.countDown();
            f.service.destroy();
        }
    }

    @Test
    void slowPositionReconciliationMustNotBlockMarketUpdates() throws Exception {
        Fixture f = fixture();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
        var lease = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        when(lease.acquireOrRenew(any(), any(), any(), any())).thenReturn(true);
        when(reconciliation.runtimePositionSnapshot(any())).thenAnswer(invocation -> {
            entered.countDown();
            release.await(3, java.util.concurrent.TimeUnit.SECONDS);
            return List.of();
        });
        try {
            executor.submit(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePosition", f.callbacks(), f.runtime));
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            var update = executor.submit(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m",
                new BigDecimal("110"), null, Instant.now())));
            assertDoesNotThrow(() -> update.get(300, java.util.concurrent.TimeUnit.MILLISECONDS));
        } finally {
            release.countDown();
            executor.shutdownNow();
            f.service.destroy();
        }
    }

    @Test
    void partialExitCannotRaceWithInFlightProtectionPlacement() throws Exception {
        Fixture f = fixture();
        ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "protectionSyncing")).set(true);
        when(f.plugin.evaluateExit(any(), anyMap())).thenReturn(List.of(new ExitSignal("FIRST_TAKE_PROFIT", new BigDecimal("0.5"), "test", true)));
        var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
        ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
        ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("110"), null,
            Instant.now()));
        verify(execution, never()).closeByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        f.service.destroy();
    }

    @Test
    void pendingOpenUsesLaterPositionInsteadOfEarlierEmptySnapshot() throws Exception {
        Fixture f = fixture();
        var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
        state.setStatus("OPEN_PENDING");
        state.setPendingAction("OPEN");
        state.setPendingOrderId(55L);
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setDirection("LONG");
        var position = (QuantPosition) ReflectionTestUtils.getField(f.runtime, "position");
        ReflectionTestUtils.setField(f.runtime, "position", null);
        var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
        var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
        var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(),
            "test"), QuantPosition.class);
        when(mapper.selectList(any())).thenReturn(List.of(position));
        when(reconciliation.refreshSymbolPosition(any(), any(), any())).thenReturn(List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, new BigDecimal("100"),
            new BigDecimal("101"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null)));
        when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "open", "BUY", "MARKET", "FILLED", BigDecimal.ZERO,
            BigDecimal.ONE, BigDecimal.ONE, Instant.now()));
        try {
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePosition", f.callbacks(), f.runtime);
            assertNotNull(ReflectionTestUtils.getField(f.runtime, "position"));
            var reads = inOrder(gateway);
            reads.verify(gateway).queryOrder(any(), any(), any(), any());
            verify(reconciliation).refreshSymbolPosition(any(), eq("BTCUSDT"), any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void partialOpenWithoutDirectionRemainsBlockedForRecovery() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("OPEN_PENDING");
            state.setPendingAction("OPEN");
            state.setPendingOrderId(55L);
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setDirection(null);
            var position = (QuantPosition) ReflectionTestUtils.getField(f.runtime, "position");
            position.setQuantity(new BigDecimal("0.5"));
            var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(),
                "test"), QuantPosition.class);
            when(mapper.selectList(any())).thenReturn(List.of(position));
            var partialOrder = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "open", "BUY", "MARKET", "CANCELED", BigDecimal.ZERO, new BigDecimal("0.5"),
                new BigDecimal("0.5"), Instant.now());

            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, null, partialOrder, List.of()));

            assertEquals("OPEN", state.getPendingAction());
            assertTrue(Boolean.TRUE.equals(state.getRecoveryRequired()));
            assertTrue(Boolean.TRUE.equals(state.getUnsafeRecovery()));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void closingRuntimeCannotReleaseLeaseBeforeProtectionRestFinishes() throws Exception {
        Fixture f = fixture();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        var lease = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean())).thenAnswer(invocation -> {
            entered.countDown();
            release.await(3, java.util.concurrent.TimeUnit.SECONDS);
            return new org.dromara.quant.protection.domain.QuantProtectionOrder();
        });
        try {
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "ensureHardStop", f.callbacks(), f.runtime);
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            var closing = executor.submit(() -> closeRuntime(f));
            Thread.sleep(100);
            verify(lease, never()).release(any(), any(), any());
            assertFalse(closing.isDone());
            release.countDown();
            closing.get(7, java.util.concurrent.TimeUnit.SECONDS);
            verify(lease).release(eq(1L), eq(3L), eq("BTCUSDT"));
        } finally {
            release.countDown();
            executor.shutdownNow();
            f.service.destroy();
        }
    }

    @Test
    void closingRuntimeCannotReleaseLeaseBeforeManualCloseTaskFinishes() throws Exception {
        Fixture f = fixture();
        var task = new java.util.concurrent.CompletableFuture<Void>();
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        var lease = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        try {
            ReflectionTestUtils.setField(f.runtime, "manualCloseTask", task);
            var closing = executor.submit(() -> closeRuntime(f));
            Thread.sleep(100);
            verify(lease, never()).release(any(), any(), any());
            assertFalse(closing.isDone());
            task.complete(null);
            closing.get(1, java.util.concurrent.TimeUnit.SECONDS);
            verify(lease).release(eq(1L), eq(3L), eq("BTCUSDT"));
        } finally {
            task.complete(null);
            executor.shutdownNow();
            f.service.destroy();
        }
    }

    @Test
    void reservedManualCloseRequiresFreshPositionIdentityAndExactQuantityBeforeDispatch() {
        QuantPosition cached = new QuantPosition();
        cached.setId(4L);
        cached.setSymbol("BTCUSDT");
        cached.setPositionSide("LONG");
        cached.setQuantity(BigDecimal.ONE);

        QuantPosition refreshed = new QuantPosition();
        refreshed.setId(4L);
        refreshed.setSymbol("BTCUSDT");
        refreshed.setPositionSide("LONG");
        refreshed.setQuantity(BigDecimal.ONE);

        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setPositionId(4L);
        state.setPositionCycleKey("cycle");
        state.setDirection("LONG");
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("MANUAL_CLOSE_RESERVED");
        state.setPendingIdempotencyKey("manual-close-key");
        state.setPendingClientOrderId("manual-close-client");
        state.setPositionQty(BigDecimal.ONE);

        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setPositionId(4L);
        record.setPositionCycleKey("cycle");
        record.setSymbol("BTCUSDT");
        record.setTargetQuantity(new BigDecimal("0.5"));
        record.setIdempotencyKey("manual-close-key");
        record.setClientOrderId("manual-close-client");
        record.setExecutionStatus("RESERVED");

        assertTrue(StrategyManualCloseReservationFacts.matchesReservedManualClosePositionFacts(cached, state, record, refreshed));

        refreshed.setQuantity(new BigDecimal("0.7"));
        assertFalse(StrategyManualCloseReservationFacts.matchesReservedManualClosePositionFacts(cached, state, record, refreshed),
            "保护单/外部操作已改变仓位数量时，不能按预留时的旧数量派发");
        refreshed.setQuantity(BigDecimal.ONE);
        refreshed.setId(5L);
        assertFalse(StrategyManualCloseReservationFacts.matchesReservedManualClosePositionFacts(cached, state, record, refreshed),
            "必须保持同一 positionId");
    }

    @Test
    void reservedManualCloseRejectsStaleExchangeQuantityBeforeOrderSubmission() throws Exception {
        Fixture f = fixture();
        try {
            var runtimePosition = (QuantPosition) ReflectionTestUtils.getField(f.runtime, "position");
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setId(78L);
            state.setStatus("EXIT_PENDING");
            state.setPositionId(4L);
            state.setPositionCycleKey("cycle");
            state.setDirection("LONG");
            state.setPositionQty(BigDecimal.ONE);
            state.setPendingAction("MANUAL_CLOSE_RESERVED");
            state.setPendingIdempotencyKey("manual-close-key");
            state.setPendingClientOrderId("manual-close-client");

            QuantExecutionRecord reservation = new QuantExecutionRecord();
            reservation.setId(91L);
            reservation.setCredentialId(3L);
            reservation.setStrategyId(2L);
            reservation.setStrategyInstanceId(1L);
            reservation.setOperationType("CLOSE");
            reservation.setSymbol("BTCUSDT");
            reservation.setPositionId(4L);
            reservation.setPositionCycleKey("cycle");
            reservation.setTargetQuantity(new BigDecimal("0.5"));
            reservation.setIdempotencyKey("manual-close-key");
            reservation.setClientOrderId("manual-close-client");
            reservation.setExecutionStatus("RESERVED");

            QuantExecutionRecord latest = new QuantExecutionRecord();
            latest.setId(91L);
            latest.setExecutionStatus("RESERVED");
            latest.setClaimToken("claim-1");

            var records = (org.dromara.quant.execution.ExecutionRecordService)
                f.dependencies.get(org.dromara.quant.execution.ExecutionRecordService.class);
            when(records.findById(91L)).thenReturn(latest);
            when(records.failReservedManualClose(eq(latest), eq("claim-1"), anyString())).thenAnswer(invocation -> {
                latest.setExecutionStatus("FAILED");
                return true;
            });

            var execution = (org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability)
                f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            var lease = (org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService)
                f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
            when(lease.acquireOrRenew(eq(1L), eq(3L), eq("BTCUSDT"), eq(1L))).thenReturn(true);

            var reconciliation = (org.dromara.quant.reconcile.TradingReconciliationService)
                f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            when(reconciliation.refreshSymbolPosition(any(), eq("BTCUSDT"), any())).thenReturn(List.of(
                new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("0.7"),
                    new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO,
                    BigDecimal.TEN, 10, null, null)));

            var positionMapper = (org.dromara.quant.position.mapper.QuantPositionMapper)
                f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(), "test"),
                QuantPosition.class);
            QuantPosition refreshed = new QuantPosition();
            refreshed.setId(4L);
            refreshed.setSymbol("BTCUSDT");
            refreshed.setPositionSide("LONG");
            refreshed.setQuantity(new BigDecimal("0.7"));
            refreshed.setEntryPrice(new BigDecimal("100"));
            when(positionMapper.selectList(any())).thenReturn(List.of(refreshed));

            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).set(true);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionService.class), "executeReservedManualClose", f.callbacks(), f.runtime, reservation, "claim-1");

            assertEquals(BigDecimal.ONE, runtimePosition.getQuantity(), "预检不得用新数量静默覆盖旧持仓基线");
            assertEquals("FAILED", latest.getExecutionStatus());
            assertEquals("OPEN", state.getStatus());
            assertNull(state.getPendingAction());
            assertTrue(state.getOtherRecoveryRequired(), "持仓变化必须继续保持恢复门禁");
            assertTrue(state.getOtherUnsafeRecovery());
            verify(execution, never()).closeReservedByRuntime(any(), any(), any(), any(), any());
            verify(records).failReservedManualClose(eq(latest), eq("claim-1"), contains("命令未发送"));
        } finally {
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).set(false);
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"FILLED", "CANCELED"})
    void filledManualCloseAttributesConcurrentProtectionFillSeparately(String status) throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("EXIT_PENDING");
            state.setDirection("LONG");
            state.setPendingAction("MANUAL_CLOSE");
            state.setPendingOrderId(55L);
            state.setPendingClientOrderId("manual-close-client");
            state.setPendingIdempotencyKey("manual-close-key");
            state.setPositionQty(BigDecimal.ONE);
            state.setEntryPrice(new BigDecimal("100"));
            var execution = new QuantExecutionRecord();
            execution.setCreatedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(2));
            configureFreshPosition(f, new BigDecimal("0.2"));
            var credential = (QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential");
            var executionService = (org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability)
                f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            var protectionFill = new org.dromara.quant.protection.ProtectionOrderJournalService.ConfirmedProtectionFill(
                new BigDecimal("0.3"), new BigDecimal("99"), Instant.now(), List.of(901L));
            when(f.protection.confirmedFillSince(eq(credential.getId()), any(QuantPosition.class),
                eq(execution.getCreatedAt()), eq(new BigDecimal("0.3")))).thenReturn(protectionFill);
            var notifications = (org.dromara.quant.notification.spi.StrategyTradeNotificationCapability)
                f.dependencies.get(org.dromara.quant.notification.spi.StrategyTradeNotificationCapability.class);
            var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "manual-close-client", "SELL", "MARKET", status,
                new BigDecimal("100"), new BigDecimal("0.5"), new BigDecimal("0.5"), Instant.now());

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, execution, order, List.of());

            assertEquals("OPEN", state.getStatus());
            assertNull(state.getPendingAction());
            assertEquals(new BigDecimal("0.2"), state.getPositionQty());
            verify(notifications).notifyCloseByOrder(any(), any(), eq("BTCUSDT"), eq("LONG"), eq(new BigDecimal("0.5")),
                eq(new BigDecimal("100")), eq(55L), any(), any(), any(), any(), eq("MANUAL_CLOSE"), any(), any());
            verify(notifications).notifyCloseByProtectionOrders(any(), any(), eq(1L), eq("cycle"), eq("BTCUSDT"),
                eq("LONG"), eq(new BigDecimal("0.3")), eq(new BigDecimal("100")), eq(List.of(901L)),
                any(), any(), any(), any(), eq("EXCHANGE_PROTECTION"), any(), any());
            verify(f.protection).confirmedFillSince(eq(credential.getId()), argThat(position ->
                Long.valueOf(4L).equals(position.getId()) && "cycle".equals(position.getProtectionCycleKey())
                    && "BTCUSDT".equals(position.getSymbol()) && "LONG".equals(position.getPositionSide())),
                eq(execution.getCreatedAt()), eq(new BigDecimal("0.3")));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void filledManualCloseKeepsRecoveryGateWhenConcurrentProtectionFillIsUnattributed() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("EXIT_PENDING");
            state.setDirection("LONG");
            state.setPendingAction("MANUAL_CLOSE");
            state.setPendingOrderId(55L);
            state.setPendingClientOrderId("manual-close-client");
            state.setPendingIdempotencyKey("manual-close-key");
            state.setPositionQty(BigDecimal.ONE);
            configureFreshPosition(f, new BigDecimal("0.2"));
            var execution = new QuantExecutionRecord();
            execution.setCreatedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(2));
            var executionService = (org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability)
                f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "manual-close-client", "SELL", "MARKET", "FILLED",
                new BigDecimal("100"), new BigDecimal("0.5"), new BigDecimal("0.5"), Instant.now());

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, execution, order, List.of());

            assertEquals("EXIT_PENDING", state.getStatus());
            assertEquals("MANUAL_CLOSE", state.getPendingAction());
            assertEquals(BigDecimal.ONE, state.getPositionQty());
            assertTrue(state.getOtherRecoveryRequired());
            assertTrue(state.getOtherUnsafeRecovery());
            verify((org.dromara.quant.notification.spi.StrategyTradeNotificationCapability)
                f.dependencies.get(org.dromara.quant.notification.spi.StrategyTradeNotificationCapability.class), never())
                .notifyCloseByOrder(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void canceledManualCloseWithZeroFillCanRecoverExactProtectionFill() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("EXIT_PENDING");
            state.setDirection("LONG");
            state.setPendingAction("MANUAL_CLOSE");
            state.setPendingOrderId(55L);
            state.setPendingClientOrderId("manual-close-client");
            state.setPendingIdempotencyKey("manual-close-key");
            state.setPositionQty(BigDecimal.ONE);
            state.setEntryPrice(new BigDecimal("100"));
            configureFreshPosition(f, new BigDecimal("0.7"));
            var credential = (QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential");
            var execution = new QuantExecutionRecord();
            execution.setCreatedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(2));
            var executionService = (org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability)
                f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            var protectionFill = new org.dromara.quant.protection.ProtectionOrderJournalService.ConfirmedProtectionFill(
                new BigDecimal("0.3"), new BigDecimal("99"), Instant.now(), List.of(902L));
            when(f.protection.confirmedFillSince(eq(credential.getId()), any(QuantPosition.class),
                eq(execution.getCreatedAt()), eq(new BigDecimal("0.3")))).thenReturn(protectionFill);
            var notifications = (org.dromara.quant.notification.spi.StrategyTradeNotificationCapability)
                f.dependencies.get(org.dromara.quant.notification.spi.StrategyTradeNotificationCapability.class);
            var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "manual-close-client", "SELL", "MARKET", "CANCELED",
                new BigDecimal("100"), new BigDecimal("0.5"), BigDecimal.ZERO, Instant.now());

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, execution, order, List.of());

            assertEquals("OPEN", state.getStatus());
            assertNull(state.getPendingAction());
            assertEquals(new BigDecimal("0.7"), state.getPositionQty());
            verify(notifications, never()).notifyCloseByOrder(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
            verify(notifications).notifyCloseByProtectionOrders(any(), any(), eq(1L), eq("cycle"), eq("BTCUSDT"),
                eq("LONG"), eq(new BigDecimal("0.3")), eq(new BigDecimal("100")), eq(List.of(902L)),
                any(), any(), any(), any(), eq("EXCHANGE_PROTECTION"), any(), any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void unknownManualCloseReconcilesExactConcurrentProtectionFillWithoutClearingManualGate() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("EXIT_PENDING");
            state.setDirection("LONG");
            state.setPositionId(4L);
            state.setPositionCycleKey("cycle");
            state.setPositionQty(BigDecimal.ONE);
            state.setEntryPrice(new BigDecimal("100"));
            state.setPendingAction("MANUAL_CLOSE");
            state.setPendingOrderId(55L);
            state.setPendingClientOrderId("manual-close-client");
            state.setPendingIdempotencyKey("manual-close-key");
            state.setOtherRecoveryRequired(true);
            state.setOtherUnsafeRecovery(true);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            configureFreshPosition(f, new BigDecimal("0.7"));

            var credential = (QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential");
            var execution = new QuantExecutionRecord();
            execution.setId(91L);
            execution.setExecutionStatus("UNKNOWN");
            execution.setCreatedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(2));
            var executionService = (org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability)
                f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            var fill = new org.dromara.quant.protection.ProtectionOrderJournalService.ConfirmedProtectionFill(
                new BigDecimal("0.3"), new BigDecimal("99"), Instant.now(), List.of(903L));
            when(f.protection.confirmedFillSince(eq(credential.getId()), any(QuantPosition.class),
                eq(execution.getCreatedAt()), eq(new BigDecimal("0.3")))).thenReturn(fill);
            var notifications = (org.dromara.quant.notification.spi.StrategyTradeNotificationCapability)
                f.dependencies.get(org.dromara.quant.notification.spi.StrategyTradeNotificationCapability.class);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, execution, null,
                List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("0.7"),
                    new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO,
                    BigDecimal.TEN, 10, null, null)));

            assertEquals("EXIT_PENDING", state.getStatus());
            assertEquals("MANUAL_CLOSE", state.getPendingAction());
            assertEquals(55L, state.getPendingOrderId());
            assertEquals("manual-close-client", state.getPendingClientOrderId());
            assertEquals(new BigDecimal("0.7"), state.getPositionQty());
            assertEquals(new BigDecimal("0.7"), ((QuantPosition) ReflectionTestUtils.getField(f.runtime, "position")).getQuantity());
            assertTrue(state.getOtherRecoveryRequired());
            assertTrue(state.getOtherUnsafeRecovery());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            verify(f.protection).confirmedFillSince(eq(credential.getId()), argThat(position ->
                Long.valueOf(4L).equals(position.getId()) && "cycle".equals(position.getProtectionCycleKey())
                    && "BTCUSDT".equals(position.getSymbol()) && "LONG".equals(position.getPositionSide())),
                eq(execution.getCreatedAt()), eq(new BigDecimal("0.3")));
            verify(notifications).notifyCloseByProtectionOrders(any(), any(), eq(1L), eq("cycle"), eq("BTCUSDT"),
                eq("LONG"), eq(new BigDecimal("0.3")), eq(new BigDecimal("100")), eq(List.of(903L)),
                any(), any(), any(), any(), eq("EXCHANGE_PROTECTION"), any(), any());
            verify(notifications, never()).notifyCloseByOrder(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void unknownManualCloseRequiresVerifiedAbsenceAndExactFullProtectionFillBeforeClosing(boolean absenceVerified) throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setId(78L);
            state.setStatus("EXIT_PENDING");
            state.setDirection("LONG");
            state.setPositionId(4L);
            state.setPositionCycleKey("cycle");
            state.setPositionQty(BigDecimal.ONE);
            state.setEntryPrice(new BigDecimal("100"));
            state.setPendingAction("MANUAL_CLOSE");
            state.setPendingOrderId(55L);
            state.setPendingClientOrderId("manual-close-client");
            state.setPendingIdempotencyKey("manual-close-key");
            state.setOtherRecoveryRequired(true);
            state.setOtherUnsafeRecovery(true);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            ReflectionTestUtils.setField(f.runtime, "position", null);

            var credential = (QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential");
            var execution = new QuantExecutionRecord();
            execution.setId(91L);
            execution.setCredentialId(3L);
            execution.setStrategyId(2L);
            execution.setStrategyInstanceId(1L);
            execution.setOperationType("CLOSE");
            execution.setSymbol("BTCUSDT");
            execution.setPositionId(4L);
            execution.setPositionCycleKey("cycle");
            execution.setIdempotencyKey("manual-close-key");
            execution.setClientOrderId("manual-close-client");
            execution.setExecutionStatus(absenceVerified ? "FAILED" : "UNKNOWN");
            execution.setErrorMessage(absenceVerified ? "VERIFIED_CLOSE_ABSENCE:完整核验未发现人工订单" : null);
            execution.setCreatedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(2));

            var records = (org.dromara.quant.execution.ExecutionRecordService)
                f.dependencies.get(org.dromara.quant.execution.ExecutionRecordService.class);
            when(records.hasVerifiedCloseAbsence(execution)).thenReturn(absenceVerified);
            when(records.hasVerifiedAbsencePending(execution)).thenReturn(false);
            var fill = new org.dromara.quant.protection.ProtectionOrderJournalService.ConfirmedProtectionFill(
                BigDecimal.ONE, new BigDecimal("99"), Instant.now(), List.of(904L));
            when(f.protection.confirmedFillSince(eq(credential.getId()), any(QuantPosition.class),
                eq(execution.getCreatedAt()), eq(BigDecimal.ONE))).thenReturn(fill);

            var executionService = (org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability)
                f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            when(f.protection.cancelActiveProtectionOrders(3L, 4L, true)).thenReturn(true);
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
            var notifications = (org.dromara.quant.notification.spi.StrategyTradeNotificationCapability)
                f.dependencies.get(org.dromara.quant.notification.spi.StrategyTradeNotificationCapability.class);
            var stateService = (org.dromara.quant.runtime.service.StrategyPositionStateService)
                f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, execution, null,
                List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ZERO,
                    new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO,
                    BigDecimal.ZERO, 10, null, null)), false, true, false, false);

            if (absenceVerified) {
                verify(f.protection).confirmedFillSince(eq(credential.getId()), argThat(position ->
                    Long.valueOf(4L).equals(position.getId()) && "cycle".equals(position.getProtectionCycleKey())
                        && "BTCUSDT".equals(position.getSymbol()) && "LONG".equals(position.getPositionSide())),
                    eq(execution.getCreatedAt()), eq(BigDecimal.ONE));
                verify(notifications).notifyCloseByProtectionOrders(any(), any(), eq(1L), eq("cycle"), eq("BTCUSDT"),
                    eq("LONG"), eq(BigDecimal.ONE), eq(new BigDecimal("100")), eq(List.of(904L)),
                    any(), any(), any(), any(), eq("EXCHANGE_PROTECTION"), any(), any());
                verify(f.protection).cancelActiveProtectionOrders(3L, 4L, true);
                verify(stateService).markClosed(state);
                assertNull(ReflectionTestUtils.getField(f.runtime, "state"));
            } else {
                verify(f.protection, never()).confirmedFillSince(any(), any(), any(), any());
                assertEquals("EXIT_PENDING", state.getStatus());
                assertEquals("MANUAL_CLOSE", state.getPendingAction());
                assertEquals(55L, state.getPendingOrderId());
                assertTrue(state.getOtherRecoveryRequired());
                assertTrue(state.getOtherUnsafeRecovery());
                verify(notifications, never()).notifyCloseByProtectionOrders(any(), any(), any(), any(), any(),
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
                verify(f.protection, never()).cancelActiveProtectionOrders(any(), any(), anyBoolean());
                verify(stateService, never()).markClosed(any());
            }
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void unknownManualCloseRequiresTwoRuntimeAbsenceChecksBeforeClosingAfterFullProtectionFill() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setId(78L);
            state.setStatus("EXIT_PENDING");
            state.setDirection("LONG");
            state.setPositionId(4L);
            state.setPositionCycleKey("cycle");
            state.setPositionQty(BigDecimal.ONE);
            state.setEntryPrice(new BigDecimal("100"));
            state.setPendingAction("MANUAL_CLOSE");
            state.setPendingOrderId(55L);
            state.setPendingClientOrderId("manual-close-client");
            state.setPendingIdempotencyKey("manual-close-key");
            state.setOtherRecoveryRequired(true);
            state.setOtherUnsafeRecovery(true);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            ReflectionTestUtils.setField(f.runtime, "position", null);

            var credential = (QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential");
            var execution = new QuantExecutionRecord();
            execution.setId(91L);
            execution.setCredentialId(3L);
            execution.setStrategyId(2L);
            execution.setStrategyInstanceId(1L);
            execution.setOperationType("CLOSE");
            execution.setSymbol("BTCUSDT");
            execution.setPositionId(4L);
            execution.setPositionCycleKey("cycle");
            execution.setIdempotencyKey("manual-close-key");
            execution.setClientOrderId("manual-close-client");
            execution.setExecutionStatus("UNKNOWN");
            execution.setCreatedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(2));

            var records = (org.dromara.quant.execution.ExecutionRecordService)
                f.dependencies.get(org.dromara.quant.execution.ExecutionRecordService.class);
            var absencePending = new java.util.concurrent.atomic.AtomicBoolean();
            var absenceVerified = new java.util.concurrent.atomic.AtomicBoolean();
            when(records.hasVerifiedCloseAbsence(execution)).thenAnswer(invocation -> absenceVerified.get());
            when(records.hasVerifiedAbsencePending(execution)).thenAnswer(invocation -> absencePending.get());
            when(records.recordVerifiedCloseAbsence(eq(execution), anyString(), any())).thenAnswer(invocation -> {
                if (!absencePending.get()) {
                    absencePending.set(true);
                    execution.setErrorMessage("VERIFIED_ABSENCE_PENDING:complete history has no manual order");
                    return false;
                }
                absenceVerified.set(true);
                execution.setExecutionStatus("FAILED");
                execution.setErrorMessage("VERIFIED_CLOSE_ABSENCE:two complete absence checks");
                return true;
            });

            var fill = new org.dromara.quant.protection.ProtectionOrderJournalService.ConfirmedProtectionFill(
                BigDecimal.ONE, new BigDecimal("99"), Instant.now(), List.of(905L));
            when(f.protection.confirmedFillSince(eq(credential.getId()), any(QuantPosition.class),
                eq(execution.getCreatedAt()), eq(BigDecimal.ONE))).thenReturn(fill);
            var executionService = (org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability)
                f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            when(f.protection.cancelActiveProtectionOrders(3L, 4L, true)).thenReturn(true);
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
            var notifications = (org.dromara.quant.notification.spi.StrategyTradeNotificationCapability)
                f.dependencies.get(org.dromara.quant.notification.spi.StrategyTradeNotificationCapability.class);
            var stateService = (org.dromara.quant.runtime.service.StrategyPositionStateService)
                f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            doAnswer(invocation -> {
                state.setStatus("CLOSED");
                state.setPositionQty(BigDecimal.ZERO);
                state.setPendingAction(null);
                state.setPendingOrderId(null);
                state.setPendingClientOrderId(null);
                state.setPendingOrderTime(null);
                state.setPendingIdempotencyKey(null);
                return null;
            }).when(stateService).markClosed(state);
            when(stateService.findByInstance(1L)).thenReturn(null);
            var flat = List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ZERO,
                new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, 10, null, null));

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, execution, null,
                flat, false, true, false, true);

            assertTrue(absencePending.get());
            assertFalse(absenceVerified.get());
            assertEquals("EXIT_PENDING", state.getStatus());
            assertEquals("MANUAL_CLOSE", state.getPendingAction());
            assertTrue(state.getOtherRecoveryRequired());
            assertTrue(state.getOtherUnsafeRecovery());
            verify(stateService, never()).markClosed(any());
            verify(f.protection, never()).cancelActiveProtectionOrders(any(), any(), anyBoolean());

            // 仅有首轮 VERIFIED_ABSENCE_PENDING 标记，不代表第二轮完整历史核验已经完成。
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, execution, null,
                flat, false, true, false, false);

            assertFalse(absenceVerified.get());
            assertEquals("EXIT_PENDING", state.getStatus());
            assertEquals("MANUAL_CLOSE", state.getPendingAction());
            verify(records, times(1)).recordVerifiedCloseAbsence(eq(execution), anyString(), any());
            verify(stateService, never()).markClosed(any());

            // 第二轮也必须明确确认历史订单不存在，服务层再依据至少一分钟的时间间隔执行 FAILED CAS。
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, execution, null,
                flat, false, true, false, true);

            assertTrue(absenceVerified.get());
            assertEquals("FAILED", execution.getExecutionStatus());
            assertEquals("CLOSED", state.getStatus());
            assertNull(state.getPendingAction());
            assertEquals(BigDecimal.ZERO, state.getPositionQty());
            verify(records, times(2)).recordVerifiedCloseAbsence(eq(execution), anyString(), any());
            verify(notifications, times(2)).notifyCloseByProtectionOrders(any(), any(), eq(1L), eq("cycle"),
                eq("BTCUSDT"), eq("LONG"), eq(BigDecimal.ONE), eq(new BigDecimal("100")), eq(List.of(905L)),
                any(), any(), any(), any(), eq("EXCHANGE_PROTECTION"), any(), any());
            verify(f.protection).cancelActiveProtectionOrders(3L, 4L, true);
            verify(stateService).markClosed(state);
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"FILLED", "CANCELED"})
    void nonManualExitCannotAbsorbConcurrentProtectionDecrease(String status) throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("EXIT_PENDING");
            state.setDirection("LONG");
            state.setPendingAction("STOP_LOSS");
            state.setPendingOrderId(55L);
            state.setPendingClientOrderId("strategy-close-client");
            state.setPendingIdempotencyKey("strategy-close-key");
            state.setPositionQty(BigDecimal.ONE);
            state.setEntryPrice(new BigDecimal("100"));
            configureFreshPosition(f, new BigDecimal("0.2"));

            var executionService = (org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability)
                f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "strategy-close-client", "SELL", "MARKET", status,
                new BigDecimal("100"), new BigDecimal("0.5"), new BigDecimal("0.5"), Instant.now());
            var notifications = (org.dromara.quant.notification.spi.StrategyTradeNotificationCapability)
                f.dependencies.get(org.dromara.quant.notification.spi.StrategyTradeNotificationCapability.class);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, null, order, List.of());

            assertEquals("EXIT_PENDING", state.getStatus());
            assertEquals("STOP_LOSS", state.getPendingAction());
            assertEquals(BigDecimal.ONE, state.getPositionQty(), "未归属减仓不能覆盖原策略持仓数量");
            assertTrue(state.getOtherRecoveryRequired());
            assertTrue(state.getOtherUnsafeRecovery());
            verify(notifications, never()).notifyCloseByOrder(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void stoppedProtectionRuntimeConsumesValidReservedManualClose() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            runtime.instance.setStatus("STOPPED");
            runtime.setProtectionOnly(true);
            runtime.blockEntrySetup();
            runtime.tryBeginReconciliation();
            var persisted = new QuantStrategyPositionState();
            org.springframework.beans.BeanUtils.copyProperties(runtime.state, persisted);
            persisted.setStatus("EXIT_PENDING");
            persisted.setPendingAction("MANUAL_CLOSE_RESERVED");
            persisted.setPendingIdempotencyKey("manual-close-key");
            persisted.setPendingClientOrderId("manual-close-client");
            when(f.dependencies.get(StrategyPositionStateService.class).findByInstance(1L)).thenReturn(persisted);

            QuantExecutionRecord reservation = new QuantExecutionRecord();
            reservation.setId(91L);
            reservation.setCredentialId(3L);
            reservation.setStrategyId(2L);
            reservation.setStrategyInstanceId(1L);
            reservation.setOperationType("CLOSE");
            reservation.setSymbol("BTCUSDT");
            reservation.setPositionId(4L);
            reservation.setPositionCycleKey("cycle");
            reservation.setTargetQuantity(new BigDecimal("0.5"));
            reservation.setIdempotencyKey("manual-close-key");
            reservation.setClientOrderId("manual-close-client");
            reservation.setExecutionStatus("RESERVED");
            var records = f.dependencies.get(org.dromara.quant.execution.ExecutionRecordService.class);
            when(records.findById(91L)).thenReturn(reservation);
            when(records.claimReservedManualClose(eq(reservation), anyString(), any(), any())).thenAnswer(call -> {
                reservation.setClaimToken(call.getArgument(1));
                return true;
            });
            var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            when(reconciliation.refreshSymbolPosition(any(), eq("BTCUSDT"), any())).thenReturn(List.of(
                new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, new BigDecimal("100"),
                    new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null)));
            var positionMapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            when(positionMapper.selectList(any())).thenReturn(List.of(runtime.position));
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            when(execution.closeReservedByRuntime(eq(reservation), eq("LONG"), anyString(), eq(1L), isNull()))
                .thenReturn(new org.dromara.quant.execution.ExecutionResult(true, "NEW", 55L, "manual-close-client"));

            assertTrue(f.service.dispatchReservedManualClose(1L, 91L));
            verify(execution, timeout(2_000)).closeReservedByRuntime(eq(reservation), eq("LONG"), anyString(), eq(1L), isNull());
            runtime.manualCloseTask().get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals("EXIT_PENDING", runtime.state.getStatus());
            assertEquals("MANUAL_CLOSE", runtime.state.getPendingAction());
            assertEquals(55L, runtime.state.getPendingOrderId());
            verify(records).claimReservedManualClose(eq(reservation), anyString(), any(), any());
            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
        } finally {
            ((ActiveRuntime) f.runtime).finishReconciliation();
            f.service.destroy();
        }
    }

    @Test
    void reservedManualCloseDefersWhileProtectionSynchronizationIsInFlight() throws Exception {
        Fixture f = fixture();
        try {
            var protectionSyncing = (java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "protectionSyncing");
            protectionSyncing.set(true);
            var records = f.dependencies.get(org.dromara.quant.execution.ExecutionRecordService.class);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);

            assertFalse(f.service.dispatchReservedManualClose(1L, 91L));

            assertTrue(protectionSyncing.get(), "人工平仓不能取消仍在运行的保护同步任务");
            assertFalse(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "exitCoordinating")).get());
            assertNull(ReflectionTestUtils.getField(f.runtime, "manualCloseTask"));
            assertEquals("OPEN", ((QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state")).getStatus());
            verify(records, never()).findById(91L);
            verify(execution, never()).closeReservedByRuntime(any(), any(), any(), any(), any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void delayedExchangeEventMustNotTradeEvenWhenJustReceived() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("110"), null,
                Instant.now().minusSeconds(10), 42L, Instant.now(), false));
            verify(f.plugin, never()).evaluateExit(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void staleTradePriceCannotOverrideFreshKline() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", true);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
            // 只设置旧价格缓存，避免过期事件触发异步持仓对账干扰本测试。
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).market, "latestTradePrice", new BigDecimal("90"));
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).market, "latestTradeEventAt", Instant.now().minusSeconds(10));
            var now = Instant.now();
            var candle = new ExchangeGateway.Kline(now.minusSeconds(30), now.plusSeconds(30), new BigDecimal("100"), new BigDecimal("111"), new BigDecimal("100"),
                new BigDecimal("110"), BigDecimal.ONE, false);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null, candle, now));
            verify(f.plugin).evaluateExit(argThat(context -> new BigDecimal("110").compareTo(context.currentPrice()) == 0), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void externalHealthGateStopsDecisionsBeforeQueuedDisconnectArrives() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", false);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("110"), null,
                Instant.now()));
            verify(f.plugin, never()).evaluateExit(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void disconnectDuringBalanceAdmissionCannotClaimAnEntry() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "position", null);
            var strategy = (QuantStrategy) ReflectionTestUtils.getField(f.runtime, "strategy");
            strategy.setDefaultOpenRatio(new BigDecimal("0.1"));
            when(f.plugin.evaluateEntry(any(), anyMap())).thenReturn(Optional.of(new EntrySignal(EntrySignal.Direction.LONG, "test")));
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            var capacity = f.dependencies.get(org.dromara.quant.risk.OpenCapacityService.class);
            when(capacity.availableBalance(any(), any())).thenAnswer(i -> {
                ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", false);
                return BigDecimal.TEN;
            });
            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE, Instant.now(), false, Instant.now(), BigDecimal.ZERO,
                BigDecimal.ZERO);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry", f.callbacks(), f.runtime, context, f.entryMaSnapshot(), null);
            var guard = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class);
            verify(guard, never()).tryClaim(any(), any(), any(), any());
        } finally {
            f.service.destroy();
        }
    }


    @Test
    void rejectedOpenReleasesClaimAndDoesNotFailMarketConsumer() throws Exception {
        verifyOpenFailure(false);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"LIVE,FILLED", "TESTNET,FILLED", "LIVE,NEW", "LIVE,PARTIALLY_FILLED"})
    void synchronousOpenReportsQueriedOrderFactWithoutPrivateStream(String mode, String status) throws Exception {
        Fixture f = fixture();
        try {
            var position = (QuantPosition) ReflectionTestUtils.getField(f.runtime, "position");
            ReflectionTestUtils.setField(f.runtime, "position", null);
            var credential = (QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential");
            credential.setRunMode(mode);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            ((QuantStrategySymbol) ReflectionTestUtils.getField(f.runtime, "strategySymbol")).setOpenRatio(new BigDecimal("0.1"));
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).set(true);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketHealthy", true);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", true);
            var capacity = f.dependencies.get(org.dromara.quant.risk.OpenCapacityService.class);
            when(capacity.availableBalance(any(), any())).thenReturn(new BigDecimal("100"));
            when(f.plugin.evaluateEntry(any(), anyMap())).thenReturn(Optional.of(new EntrySignal(EntrySignal.Direction.LONG, "test slope")));
            var guard = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class);
            when(guard.tryClaim(any(), any(), any(), any())).thenReturn(true);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            when(execution.openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any()))
                .thenReturn(new org.dromara.quant.execution.ExecutionResult(true, status, 55L, "confirmed-open"));
            var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            when(reconciliation.refreshSymbolPosition(any(), any(), any())).thenReturn(List.of());
            var positions = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(
                new org.apache.ibatis.session.Configuration(), "open-log-test"), QuantPosition.class);
            when(positions.selectList(any())).thenReturn(List.of(position));
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            BigDecimal filled = "NEW".equals(status) ? BigDecimal.ZERO : "PARTIALLY_FILLED".equals(status) ? new BigDecimal("0.5") : BigDecimal.ONE;
            var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "confirmed-open", "BUY", "MARKET", status,
                BigDecimal.ZERO, BigDecimal.ONE, filled, Instant.now(), new BigDecimal("101"));
            when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(order);
            var logs = mock(org.dromara.quant.decision.TradeDecisionLogService.class);
            f.dependencies.replace("decisionLogs", logs);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketHealthy", true);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", true);
            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE,
                Instant.now(), false, Instant.now(), BigDecimal.ZERO, BigDecimal.ZERO);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry", f.callbacks(), f.runtime, context, f.entryMaSnapshot(), null);

            verify(gateway).queryOrder(any(), eq("BTCUSDT"), eq(55L), eq("confirmed-open"));
            verify(logs).order(3L, order);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void unknownOpenRetainsClaimAndCannotRepeatOrder() throws Exception {
        verifyOpenFailure(true);
    }

    @Test
    void capacityFailureWaitsForReleasedSlotBeforeRetrying() throws Exception {
        verifyOpenFailure(false, true);
    }

    private void verifyOpenFailure(boolean unknown) throws Exception {
        verifyOpenFailure(unknown, false);
    }

    private void verifyOpenFailure(boolean unknown, boolean capacityBlocked) throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "position", null);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            var symbolConfig = (QuantStrategySymbol) ReflectionTestUtils.getField(f.runtime, "strategySymbol");
            symbolConfig.setOpenRatio(new BigDecimal("0.1"));
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).set(true);
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            var capacity = f.dependencies.get(org.dromara.quant.risk.OpenCapacityService.class);
            when(capacity.availableBalance(any(), any())).thenReturn(new BigDecimal("100"));
            when(f.plugin.evaluateEntry(any(), anyMap())).thenReturn(Optional.of(new EntrySignal(EntrySignal.Direction.LONG, "test")));
            var guard = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class);
            when(guard.tryClaim(any(), any(), any(), any())).thenReturn(true);
            var records = f.dependencies.get(org.dromara.quant.execution.ExecutionRecordService.class);
            var attempted = new java.util.concurrent.atomic.AtomicBoolean();
            var record = new org.dromara.quant.execution.domain.QuantExecutionRecord();
            record.setExecutionStatus(unknown ? "UNKNOWN" : "FAILED");
            when(records.find(any(), any())).thenAnswer(i -> attempted.get() ? record : null);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            doAnswer(i -> {
                assertEquals("CLOSED", state.getStatus(), "cleanup must run before pending overwrites close evidence");
                assertNull(state.getPendingAction());
                return null;
            }).when(execution).releaseClosedOpenReservationsForRuntime(any(), any(), any(), any());
            var capacityState = new java.util.concurrent.atomic.AtomicReference<>("occupied");
            doAnswer(i -> {
                if ("occupied".equals(capacityState.get())) {
                    throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("账户最大持仓数已达到", true);
                }
                return null;
            }).when(execution).requireOpenCapacityForRuntime(any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(),
                nullable(org.dromara.quant.market.AccountBalanceSnapshot.class));
            when(execution.openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any())).thenAnswer(i -> {
                attempted.set(true);
                if (unknown) {
                    throw new IllegalStateException("timeout", new java.net.SocketTimeoutException());
                }
                if (capacityBlocked) {
                    throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("账户最大持仓数已达到", true);
                }
                throw new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-4023, "step size");
            });
            var states = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            doAnswer(i -> {
                state.setStatus("CLOSED");
                state.setPositionQty(BigDecimal.ZERO);
                state.setPendingAction(null);
                return null;
            }).when(states).markClosedClearingOtherRecovery(state);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", true);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE, Instant.now(), false, Instant.now(), BigDecimal.ZERO,
                BigDecimal.ZERO);
            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry", f.callbacks(), f.runtime, context, f.entryMaSnapshot(), null));
            assertTrue(attempted.get(), "test must actually attempt execution");
            var order = inOrder(execution);
            order.verify(execution).releaseClosedOpenReservationsForRuntime(any(), any(), any(), any());
            order.verify(execution).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
            assertTrue((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).decision, "marketHealthy"));
            assertEquals(unknown ? "OPEN_PENDING" : "CLOSED", state.getStatus());
            if (unknown) {
                assertTrue(Boolean.TRUE.equals(state.getRecoveryRequired()));
                verify(guard, never()).release(any(), any(), any(), any());
            } else {
                verify(guard).release(any(), any(), any(), any());
                assertNull(state.getPendingAction());
                assertEquals(0, state.getPositionQty().signum());
                verify(f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class)).markClosedClearingOtherRecovery(state);
            }
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry", f.callbacks(), f.runtime, context, f.entryMaSnapshot(), null);
            verify(execution, times(1)).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
            // 价格或行情时间变化不能绕过执行退避，策略仍会评估信号。
            var changedPrice = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("101"), BigDecimal.ONE, context.klineOpenTime(), false, context.eventTime()
                , BigDecimal.ZERO, BigDecimal.ZERO);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry", f.callbacks(), f.runtime, changedPrice, f.entryMaSnapshot(), null);
            verify(execution, times(1)).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
            var fresh = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("102"), BigDecimal.ONE, context.klineOpenTime(), false,
                context.eventTime().plusMillis(1), BigDecimal.ZERO, BigDecimal.ZERO);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry", f.callbacks(), f.runtime, fresh, f.entryMaSnapshot(), null);
            verify(execution, times(1)).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
            if (!unknown) {
                var retryGate = ReflectionTestUtils.getField(f.runtime, "entryRetryGate");
                ReflectionTestUtils.setField(retryGate, "nextCheckAt", 0L);
                if (capacityBlocked) {
                    ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry", f.callbacks(), f.runtime, fresh, f.entryMaSnapshot(), null);
                    verify(execution, times(1)).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
                    capacityState.set("released");
                    ReflectionTestUtils.setField(retryGate, "nextCheckAt", 0L);
                }
                ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry", f.callbacks(), f.runtime, fresh, f.entryMaSnapshot(), null);
                verify(execution, times(2)).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
            }
            verify(gateway, never()).queryAccount(any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void failedReconciliationBacksOffInsteadOfImmediatelyQueueingAgain() throws Exception {
        Fixture f = fixture();
        try {
            var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            when(reconciliation.runtimePositionSnapshot(any())).thenThrow(new IllegalStateException("REST queue timeout"));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePosition", f.callbacks(), f.runtime);
            assertTrue((long) ReflectionTestUtils.getField(f.runtime, "nextReconcileAt") > System.currentTimeMillis());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "requestReconciliation", f.callbacks(), f.runtime);
            verify(reconciliation, times(1)).runtimePositionSnapshot(any());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void pendingProtectionExecutionWaitsForReconciliationWithoutRecordingRuntimeError() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            var position = (QuantPosition) ReflectionTestUtils.getField(f.runtime, "position");
            var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            position.setCredentialId(3L);
            f.instance.setLastError("previous-error");
            when(reconciliation.runtimePositionSnapshot(any())).thenReturn(List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE,
                new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null)));
            when(mapper.selectList(any())).thenReturn(List.of(position));
            when(f.protection.firstTakeProfitExecutedQuantity(any(), any())).thenThrow(new ProtectionExecutionPendingException());

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePosition", f.callbacks(), f.runtime);

            assertEquals("previous-error", f.instance.getLastError(), "transient protection execution is not a strategy runtime failure");
            assertFalse((boolean) ReflectionTestUtils.getField(f.runtime, "positionFactsReady"), "unresolved protection facts must continue blocking decisions");
            assertTrue((long) ReflectionTestUtils.getField(f.runtime, "nextReconcileAt") > System.currentTimeMillis(), "reconciliation must back off before retrying");
            verify(f.protection).firstTakeProfitExecutedQuantity(3L, position);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void pendingProtectionTargetKeepsEntryBlockedWithoutPersistingRuntimeFailure() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            var mapper = f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper.class);
            f.instance.setLastError("previous-error");

            f.protectionStatusService.markProtectionDegraded((ActiveRuntime) f.runtime, "交易所保护创建/同步失败",
                new org.dromara.quant.protection.ProtectionTargetCoordinator.PendingTargetException(null, 77L));

            assertTrue(((ActiveRuntime) f.runtime).protection.isDegraded());
            assertTrue(state.getRecoveryRequired());
            assertFalse(state.getUnsafeRecovery(), "保护未确认只阻断新开仓，不能否定可信持仓归属");
            assertEquals("previous-error", f.instance.getLastError());
            verify(mapper, never()).updateById(any(QuantStrategyInstance.class));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void pendingOrderStillPublishesChangingSlopeWithoutTrading() throws Exception {
        Fixture f = fixture();
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(StrategyRuntimeDecisionService.class);
        var originalLevel = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            ReflectionTestUtils.setField(f.runtime, "plugin", org.mockito.Mockito.spy(new KlineSlopeRateStrategy()));
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingAction("OPEN");
            state.setPendingOrderTime(System.currentTimeMillis());
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).decision, "marketStreamReady", true);
            var hub = f.dependencies.get(StrategySlopeTelemetryHub.class);
            // Anchor the next forming candle and both trades in the past so a fast
            // test cannot send trade events before the forming candle opens.
            var now = Instant.now().minusMillis(100);
            var candle = new ExchangeGateway.Kline(now.minusSeconds(60), now, new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("100"),
                BigDecimal.ONE, true);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, now));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null, candle, now));
            // The two subsequent fresh trades belong to the next forming candle, not the completed candle above.
            var forming = new ExchangeGateway.Kline(now.plusMillis(1), now.plusSeconds(60), new BigDecimal("100"),
                new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ONE, false);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime,
                new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null, forming, now.plusMillis(1)));
            var market = ReflectionTestUtils.getField(f.runtime, "market");
            for (String field : List.of("previousKlineOpen", "secondPreviousKlineOpen", "thirdPreviousKlineOpen")) {
                ReflectionTestUtils.setField(market, field, new BigDecimal("100"));
            }
            clearInvocations(hub);
            long eventOffset = 2;
            for (String price : List.of("101", "102")) {
                ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal(price), null,
                    now.plusMillis(eventOffset++)));
            }
            var updates = org.mockito.ArgumentCaptor.forClass(StrategySlopeTelemetry.class);
            verify(hub, times(2)).publish(updates.capture());
            assertNotEquals(updates.getAllValues().get(0).degrees(), updates.getAllValues().get(1).degrees());
            var plugin = (StrategyPlugin) ReflectionTestUtils.getField(f.runtime, "plugin");
            verify(plugin, never()).evaluateEntry(any(), anyMap());
            verify(plugin, never()).evaluateExit(any(), anyMap());
            assertEquals("OPEN", state.getPendingAction());
            assertTrue(appender.list.stream().anyMatch(event -> event.getFormattedMessage().contains("策略决策暂停") && event.getFormattedMessage().contains("pendingAction=OPEN")));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            logger.setLevel(originalLevel);
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void slowPositionReconciliationMustNotHoldMarketMonitor(boolean slowDatabase) throws Exception {
        Fixture f = fixture();
        var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(),
            "test"), QuantPosition.class);
        var existing = (QuantPosition) ReflectionTestUtils.getField(f.runtime, "position");
        existing.setCredentialId(3L);
        when(mapper.selectList(any())).thenReturn(List.of(existing));
        when(mapper.update(any(QuantPosition.class), any())).thenReturn(1);
        var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
        when(reconciliation.runtimePositionSnapshot(any())).thenReturn(List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, new BigDecimal("100"),
            new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null)));
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        if (slowDatabase) {
            var readCount = new java.util.concurrent.atomic.AtomicInteger();
            when(mapper.selectList(any())).thenAnswer(i -> {
                if (readCount.incrementAndGet() == 2) {
                    entered.countDown();
                    release.await(3, java.util.concurrent.TimeUnit.SECONDS);
                }
                return List.of(existing);
            });
        } else {
            when(f.protection.firstTakeProfitExecutedQuantity(any(), any())).thenAnswer(i -> {
                entered.countDown();
                release.await(3, java.util.concurrent.TimeUnit.SECONDS);
                return BigDecimal.ZERO;
            });
        }
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        try {
            var recovery = executor.submit(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePosition", f.callbacks(), f.runtime));
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            var update = executor.submit(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT",
                "1m", null, null, Instant.now())));
            assertDoesNotThrow(() -> update.get(300, java.util.concurrent.TimeUnit.MILLISECONDS));
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            synchronized (f.runtime) {
                state.setPendingAction("CLOSE");
                state.setPendingOrderId(66L);
            }
            release.countDown();
            recovery.get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals("CLOSE", state.getPendingAction(), "旧对账不能清理新待执行动作");
            assertEquals(66L, state.getPendingOrderId());
        } finally {
            release.countDown();
            executor.shutdownNow();
            f.service.destroy();
        }
    }

    @Test
    void changedDatabasePositionRejectsStaleReconciliationBeforeRuntimeCommit() throws Exception {
        Fixture f = fixture();
        try {
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(), "test"), QuantPosition.class);
            var existing = (QuantPosition) ReflectionTestUtils.getField(f.runtime, "position");
            existing.setCredentialId(3L);
            when(mapper.selectList(any())).thenReturn(List.of(existing));
            when(mapper.update(any(QuantPosition.class), any())).thenReturn(0);
            when(gateway.queryPositions(any(), any())).thenReturn(List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("0.5"), new BigDecimal("100"),
                new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null)));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePosition", f.callbacks(), f.runtime);
            assertSame(existing, ReflectionTestUtils.getField(f.runtime, "position"));
            assertEquals(BigDecimal.ONE, existing.getQuantity());
            verify(f.protection, never()).isFirstTakeProfitFilled(any(), any(), any());
            assertFalse((boolean) ReflectionTestUtils.getField(f.runtime, "positionReconciling"));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void persistedRecoveryFlagsRehydrateProtectionCleanupRetryAfterRestart() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            state.setPendingAction(null);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).set(true);

            ReflectionTestUtils.invokeMethod(f.service, "resumeRecoveryIfNeeded", f.runtime);

            assertTrue(((ActiveRuntime) f.runtime).protection.isCleanupPending());
            assertTrue(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconcileRequested")).get());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void persistedProtectionRecoveryFlagsRestoreRuntimeDegradedAfterRestart() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setProtectionRecoveryRequired(true);
            state.setProtectionUnsafeRecovery(true);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).set(true);

            assertFalse(((ActiveRuntime) f.runtime).protection.isDegraded());

            ReflectionTestUtils.invokeMethod(f.service, "resumeRecoveryIfNeeded", f.runtime);

            assertTrue(((ActiveRuntime) f.runtime).protection.isDegraded(),
                "持久化的保护恢复来源必须在 Runtime 重建后恢复到内存门禁");
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void restartedUnknownManualClosePreservesOrderIdentityAndBothRecoverySources() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("EXIT_PENDING");
            state.setPositionId(4L);
            state.setPositionCycleKey("cycle");
            state.setDirection("LONG");
            state.setPositionQty(BigDecimal.ONE);
            state.setPendingAction("MANUAL_CLOSE");
            state.setPendingOrderId(55L);
            state.setPendingClientOrderId("manual-close-client");
            state.setPendingIdempotencyKey("manual-close-key");
            state.setOtherRecoveryRequired(true);
            state.setOtherUnsafeRecovery(true);
            state.setProtectionRecoveryRequired(true);
            state.setProtectionUnsafeRecovery(true);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).set(true);

            ReflectionTestUtils.invokeMethod(f.service, "resumeRecoveryIfNeeded", f.runtime);

            assertEquals("EXIT_PENDING", state.getStatus());
            assertEquals("MANUAL_CLOSE", state.getPendingAction());
            assertEquals(55L, state.getPendingOrderId());
            assertEquals("manual-close-client", state.getPendingClientOrderId());
            assertEquals("manual-close-key", state.getPendingIdempotencyKey());
            assertTrue(state.getOtherRecoveryRequired());
            assertTrue(state.getOtherUnsafeRecovery());
            assertTrue(state.getProtectionRecoveryRequired());
            assertTrue(state.getProtectionUnsafeRecovery());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            assertTrue(((ActiveRuntime) f.runtime).protection.isDegraded());
            assertTrue(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconcileRequested")).get());
        } finally {
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).set(false);
            f.service.destroy();
        }
    }

    @Test
    void persistedPendingActionWithoutTimestampStartsFailClosedRecovery() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingAction("CLOSE");
            state.setPendingIdempotencyKey("STRATEGY:1:CLOSE:1792300500000");
            state.setRecoveryRequired(false);
            state.setUnsafeRecovery(false);
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).set(true);

            ReflectionTestUtils.invokeMethod(f.service, "resumeRecoveryIfNeeded", f.runtime);

            assertTrue(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconcileRequested")).get());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void failedProtectionCleanupKeepsRecoveryFlagsPersistedAfterFlatReconciliation() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("PROTECTION_CLEANUP");
            state.setPositionQty(new BigDecimal("30043.5"));
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            state.setPendingAction(null);
            ReflectionTestUtils.setField(f.runtime, "position", null);

            var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            var states = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            when(mapper.selectList(any())).thenReturn(List.of());
            when(reconciliation.runtimePositionSnapshot(any())).thenReturn(List.of());
            when(f.protection.cancelActiveProtectionOrders(3L, 4L, true)).thenReturn(false);
            when(states.findByInstance(1L)).thenReturn(state);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePosition", f.callbacks(), f.runtime);

            assertEquals("CLOSED", state.getStatus());
            assertEquals(BigDecimal.ZERO, state.getPositionQty());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            assertTrue(((ActiveRuntime) f.runtime).protection.isCleanupPending());
            verify(states).markClosedPreservingRecovery(state);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void completedFlatReconciliationLogsEntryReevaluationReadiness() throws Exception {
        Fixture f = fixture();
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(StrategyRuntimeExecutionRecoveryService.class);
        var originalLevel = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            ReflectionTestUtils.setField(f.runtime, "position", null);
            var gateway = f.dependencies.get(ExchangeGateway.class);
            var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            var states = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            when(mapper.selectList(any())).thenReturn(List.of());
            when(reconciliation.runtimePositionSnapshot(any())).thenReturn(List.of());
            when(f.protection.cancelActiveProtectionOrders(3L, 4L, true)).thenReturn(true);
            when(states.findByInstance(1L)).thenReturn(state);
            when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
            when(states.findByInstance(1L)).thenReturn(state);
            when(states.clearProtectionRecoveryStateIfUnchanged(state)).thenReturn(true);
            doAnswer(invocation -> {
                state.setStatus("CLOSED");
                state.setPositionQty(BigDecimal.ZERO);
                state.setPendingAction(null);
                state.setRecoveryRequired(false);
                state.setUnsafeRecovery(false);
                return null;
            }).when(states).markClosedPreservingRecovery(state);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePosition", f.callbacks(), f.runtime);

            assertTrue(appender.list.stream().anyMatch(event -> event.getFormattedMessage().contains("持仓核实完成")
                && event.getFormattedMessage().contains("恢复阻断已解除") && event.getFormattedMessage().contains("instanceId=1")
                && event.getFormattedMessage().contains("symbol=BTCUSDT")));
            assertFalse((boolean) ReflectionTestUtils.getField(f.runtime, "positionReconciling"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            logger.setLevel(originalLevel);
            f.service.destroy();
        }
    }

    @Test
    void missingPositionIdRequiresFlatExchangeProofAndCancelsProtectionOrdersBySymbol() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPositionId(null);
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            ReflectionTestUtils.setField(f.runtime, "position", null);

            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            when(gateway.queryPositions(nullable(ExchangeGateway.Credential.class), eq("BTCUSDT"))).thenReturn(List.of());
            when(f.protection.cancelActiveProtectionOrdersForSymbol(3L, "BTCUSDT", true)).thenReturn(true);

            assertTrue((boolean) ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionCleanupService.class), "cancelStaleProtection", f.runtime));
            verify(f.protection).cancelActiveProtectionOrdersForSymbol(3L, "BTCUSDT", true);
            assertFalse(state.getRecoveryRequired());
            assertFalse(state.getUnsafeRecovery());
            assertFalse(((ActiveRuntime) f.runtime).protection.isCleanupPending());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void missingPositionIdAndUnknownExchangePositionMustKeepRecoveryBlocked() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPositionId(null);
            state.setStatus("EXIT_PENDING");
            state.setPendingAction("CLOSE");
            state.setRecoveryRequired(false);
            state.setUnsafeRecovery(false);
            ReflectionTestUtils.setField(f.runtime, "position", null);

            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            when(gateway.queryPositions(nullable(ExchangeGateway.Credential.class), eq("BTCUSDT")))
                .thenThrow(new IllegalStateException("REST unavailable"));

            assertFalse((boolean) ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionCleanupService.class), "cancelStaleProtection", f.runtime));
            verify(f.protection, never()).cancelActiveProtectionOrdersForSymbol(any(), anyString(), anyBoolean());
            assertEquals("EXIT_PENDING", state.getStatus());
            assertEquals("CLOSE", state.getPendingAction());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            assertTrue(((ActiveRuntime) f.runtime).protection.isCleanupPending());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void confirmedFlatClosedStateClearsStaleRecoveryFlags() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            state.setPendingAction(null);
            ReflectionTestUtils.setField(f.runtime, "position", null);

            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            var states = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(), "test"), QuantPosition.class);
            when(f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class).runtimePositionSnapshot(any())).thenReturn(List.of());
            when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
            when(mapper.selectList(any())).thenReturn(List.of());
            when(f.protection.cancelActiveProtectionOrders(any(), eq(4L), anyBoolean())).thenReturn(true);
            when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
            when(states.findByInstance(1L)).thenReturn(state);
            when(states.clearProtectionRecoveryStateIfUnchanged(state)).thenReturn(true);
            doAnswer(invocation -> {
                state.setRecoveryRequired(false);
                state.setUnsafeRecovery(false);
                return null;
            }).when(states).markClosedPreservingRecovery(state);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePosition", f.callbacks(), f.runtime);

            verify(states).markClosedPreservingRecovery(state);
            assertFalse(state.getRecoveryRequired());
            assertFalse(state.getUnsafeRecovery());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void filledOpenFlatOnlyClosesWithCompleteTradeProof() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingAction("OPEN");
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setPendingOrderId(55L);
            ReflectionTestUtils.setField(f.runtime, "position", null);
            var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "open", "BUY", "MARKET", "FILLED", BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ONE, Instant.now());
            var states = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            var gateway = f.dependencies.get(ExchangeGateway.class);
            when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
            when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, null, order, List.of());
            assertEquals("OPEN", state.getPendingAction());
            verify(states, never()).markClosedClearingOtherRecovery(any());
            when(f.protection.cancelActiveProtectionOrders(any(), any(), anyBoolean())).thenReturn(false);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution", f.callbacks(), f.runtime, null, order, List.of(), true);
            verify(states, never()).markClosedClearingOtherRecovery(any());
            assertEquals("CLOSED", state.getStatus());
            assertNull(state.getPendingAction());
            assertTrue(Boolean.TRUE.equals(state.getRecoveryRequired()), "failed protection cleanup must keep opening blocked");
            assertTrue(state.getProtectionRecoveryRequired());
            assertFalse(state.getOtherRecoveryRequired(), "complete trade proof resolves the execution recovery source");
            verify(f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class))
                .blockClosedCandle(eq(1L), eq(3L), eq("BTCUSDT"), any(Instant.class));
            when(f.protection.cancelActiveProtectionOrders(any(), any(), anyBoolean())).thenReturn(true);
            when(f.protection.cancelActiveProtectionOrders(any(), any(), any(), anyBoolean())).thenReturn(true);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "retryProtectionCleanupIfNeeded", f.callbacks(), f.runtime);
            assertFalse(Boolean.TRUE.equals(state.getRecoveryRequired()));
            assertFalse(Boolean.TRUE.equals(state.getUnsafeRecovery()));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void protectionCleanupRetryKeepsGateWhenExchangeAlgoQueryFails() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            state.setProtectionRecoveryRequired(true);
            state.setProtectionUnsafeRecovery(true);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ((ActiveRuntime) f.runtime).protection.setCleanupPending(true);
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
            when(f.protection.cancelActiveProtectionOrders(any(), eq(4L), eq("cycle"), anyBoolean())).thenReturn(true);
            when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenThrow(new IllegalStateException("algo query unavailable"));

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "retryProtectionCleanupIfNeeded", f.callbacks(), f.runtime);

            assertTrue(((ActiveRuntime) f.runtime).protection.isCleanupPending());
            assertTrue(state.getProtectionRecoveryRequired());
            assertTrue(state.getProtectionUnsafeRecovery());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            verify(f.protection).cancelActiveProtectionOrders(any(), eq(4L), eq("cycle"), anyBoolean());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void protectionCleanupRetryPreservesOrdersWhileExchangePositionIsOpen() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ((ActiveRuntime) f.runtime).protection.setCleanupPending(true);
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, new BigDecimal("100"),
                new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null)));

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "retryProtectionCleanupIfNeeded", f.callbacks(), f.runtime);

            verify(f.protection, never()).cancelActiveProtectionOrders(any(), any(), any(), anyBoolean());
            assertTrue(((ActiveRuntime) f.runtime).protection.isCleanupPending());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void protectionCleanupRetryAcceptsNewerStateWhenConcurrentWriterAlreadyClearedRecovery() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ((ActiveRuntime) f.runtime).protection.setCleanupPending(true);

            var latest = new QuantStrategyPositionState();
            latest.setInstanceId(state.getInstanceId());
            latest.setPositionId(state.getPositionId());
            latest.setPositionCycleKey(state.getPositionCycleKey());
            latest.setStatus("CLOSED");
            latest.setPositionQty(BigDecimal.ZERO);
            latest.setRecoveryRequired(false);
            latest.setUnsafeRecovery(false);
            var states = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            doThrow(new org.dromara.quant.runtime.service.StrategyPositionStateService.StateConflictException(1L)).when(states).save(state);
            when(states.findByInstance(1L)).thenReturn(latest);
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
            when(f.protection.cancelActiveProtectionOrders(any(), eq(4L), eq("cycle"), anyBoolean())).thenReturn(true);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "retryProtectionCleanupIfNeeded", f.callbacks(), f.runtime);

            assertSame(latest, ReflectionTestUtils.getField(f.runtime, "state"));
            assertFalse(((ActiveRuntime) f.runtime).protection.isCleanupPending());
            verify(states, never()).save(latest);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void protectionCleanupRetryKeepsEntryBlockedWhenConcurrentStateStillRequiresRecovery() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ((ActiveRuntime) f.runtime).protection.setCleanupPending(true);

            var latest = new QuantStrategyPositionState();
            latest.setInstanceId(state.getInstanceId());
            latest.setPositionId(state.getPositionId());
            latest.setPositionCycleKey(state.getPositionCycleKey());
            latest.setVersion(2);
            latest.setStatus("CLOSED");
            latest.setPositionQty(BigDecimal.ZERO);
            latest.setRecoveryRequired(true);
            latest.setUnsafeRecovery(true);
            var states = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            doThrow(new org.dromara.quant.runtime.service.StrategyPositionStateService.StateConflictException(1L)).when(states).save(state);
            when(states.findByInstance(1L)).thenReturn(latest);
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
            when(f.protection.cancelActiveProtectionOrders(any(), eq(4L), eq("cycle"), anyBoolean())).thenReturn(true);

            assertTrue((boolean) ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "retryProtectionCleanupIfNeeded", f.callbacks(), f.runtime));

            assertSame(latest, ReflectionTestUtils.getField(f.runtime, "state"));
            assertTrue(((ActiveRuntime) f.runtime).protection.isCleanupPending());
            assertTrue((boolean) ReflectionTestUtils.getField(f.runtime, "stateRefreshRequired"));
            assertFalse((boolean) ReflectionTestUtils.getField(f.runtime, "positionFactsReady"));
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"complete", "partial", "missingOpen", "duplicate", "otherOpen", "missingTime", "truncated"})
    void closedOpenProofRejectsIncompleteOrAmbiguousTrades(String scenario) throws Exception {
        Fixture f = fixture();
        try {
            Instant time = Instant.now();
            var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "open", "BUY", "MARKET", "FILLED", BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ONE, time);
            var open = new ExchangeGateway.TradeSnapshot("BTCUSDT", 1L, 55L, "BUY", BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, time);
            var close = new ExchangeGateway.TradeSnapshot("BTCUSDT", 2L, 66L, "SELL", scenario.equals("partial") ? new BigDecimal("0.5") : BigDecimal.ONE, BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.ZERO, scenario.equals("missingTime") ? null : time.plusSeconds(1));
            List<ExchangeGateway.TradeSnapshot> trades = new ArrayList<>(List.of(open, close));
            if (scenario.equals("missingOpen")) {
                trades.remove(0);
            }
            if (scenario.equals("duplicate")) {
                trades.add(close);
            }
            if (scenario.equals("otherOpen")) {
                trades.add(new ExchangeGateway.TradeSnapshot("BTCUSDT", 3L, 77L, "BUY", BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, time.plusSeconds(2)));
            }
            if (scenario.equals("truncated")) {
                trades = Collections.nCopies(1000, open);
            }
            boolean proof = StrategyPendingExecutionProofEvaluator.closedPendingOpenProven(order, "LONG", trades);
            assertEquals(scenario.equals("complete"), proof);
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void pendingRecoveryRequiresSingleDirectionAndRechecksFlatAfterTrades(boolean hedgeMode) throws Exception {
        Fixture f = fixture();
        try {
            Instant time = Instant.now().minusSeconds(2);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingAction("OPEN");
            state.setPendingOrderTime(time.toEpochMilli());
            state.setPendingOrderId(55L);
            state.setDirection("LONG");
            var gateway = f.dependencies.get(ExchangeGateway.class);
            when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
            var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            var states = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "open", "BUY", "MARKET", "FILLED", BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ONE, time);
            when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(order);
            when(reconciliation.refreshSymbolPosition(any(), any(), any())).thenReturn(List.of());
            when(gateway.queryPositionMode(any())).thenReturn(new ExchangeGateway.PositionMode(hedgeMode));
            when(gateway.queryTrades(any(), any(), any())).thenAnswer(invocation -> {
                assertFalse(Thread.holdsLock(f.runtime), "REST must remain outside the market lock");
                return List.of(new ExchangeGateway.TradeSnapshot("BTCUSDT", 1L, 55L, "BUY", BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, time),
                    new ExchangeGateway.TradeSnapshot("BTCUSDT", 2L, 66L, "SELL", BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, time.plusSeconds(1)));
            });
            when(f.protection.cancelActiveProtectionOrders(any(), any(), anyBoolean())).thenReturn(true);
            when(f.protection.cancelActiveProtectionOrders(any(), any(), any(), anyBoolean())).thenReturn(true);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime);
            if (hedgeMode) {
                verify(states, never()).markClosedClearingOtherRecovery(any());
                verify(gateway, never()).queryTrades(any(), any(), any());
                assertEquals("OPEN", state.getPendingAction());
            } else {
                verify(states).markClosedClearingOtherRecovery(state);
                verify(reconciliation, times(2)).refreshSymbolPosition(any(), eq("BTCUSDT"), any());
            }
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void missingPositionModeKeepsFilledFlatOpenPending() throws Exception {
        Fixture f = fixture();
        try {
            Instant time = Instant.now().minusSeconds(2);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingAction("OPEN");
            state.setPendingOrderTime(time.toEpochMilli());
            state.setPendingOrderId(55L);
            state.setDirection("LONG");
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(),
                "test"), QuantPosition.class);
            when(mapper.selectList(any())).thenReturn(List.of());
            when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "open", "BUY", "MARKET", "FILLED",
                BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ONE, time));
            when(gateway.queryPositions(any(), any())).thenReturn(List.of());
            when(gateway.queryPositionMode(any())).thenReturn(null);

            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime));

            assertEquals("OPEN", state.getPendingAction());
            assertTrue(Boolean.TRUE.equals(state.getRecoveryRequired()));
            assertTrue(Boolean.TRUE.equals(state.getUnsafeRecovery()));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void preparationNoticeMustNotBlockMarketAndMustBeRateLimited() throws Exception {
        Fixture f = fixture();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        try {
            var notifications = f.dependencies.get(org.dromara.quant.notification.spi.StrategyTradeNotificationCapability.class);
            doAnswer(invocation -> {
                entered.countDown();
                release.await(2, java.util.concurrent.TimeUnit.SECONDS);
                return null;
            }).when(notifications).notifyLiveBlocked(any(), any(), any());
            var dispatch = executor.submit(() -> {
                ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "notifyPreparationBlocked", f.runtime, "系统未开启实盘");
                ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "notifyPreparationBlocked", f.runtime, "系统未开启实盘");
            });
            dispatch.get(300, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            verify(notifications, times(1)).notifyLiveBlocked(any(), eq("BTCUSDT"), eq("系统未开启实盘"));
        } finally {
            release.countDown();
            executor.shutdownNow();
            f.service.destroy();
        }
    }

    @Test
    void thresholdReachedWhileCapacityFullRecordsReasonAndCanRetryAfterCapacityFrees() throws Exception {
        Fixture f = fixture();
        try {
            var logs = mock(org.dromara.quant.decision.TradeDecisionLogService.class);
            f.dependencies.replace("decisionLogs", logs);
            ReflectionTestUtils.setField(f.runtime, "plugin", new KlineSlopeRateStrategy());
            var strategy = (QuantStrategy) ReflectionTestUtils.getField(f.runtime, "strategy");
            strategy.setMaxOpenCount(1);
            ((ActiveRuntime) f.runtime).position = null;
            ((ActiveRuntime) f.runtime).state.setStatus("CLOSED");
            ((ActiveRuntime) f.runtime).state.setPositionQty(BigDecimal.ZERO);
            strategy.setDefaultOpenRatio(new BigDecimal("0.1"));
            strategy.setStrategyName("当前策略快照");
            var ledger = f.dependencies.get(org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLedgerMapper.class);
            when(ledger.countStrategyExposures(anyLong(), anyLong())).thenReturn(1L, 0L);
            Map<String, Object> exposure = new HashMap<>();
            exposure.put("symbol", "ETHUSDT");
            exposure.put("positionSide", "SHORT");
            exposure.put("positionStatus", "OPEN");
            exposure.put("strategyQty", new BigDecimal("0.25"));
            exposure.put("localPositionQty", new BigDecimal("0.25"));
            exposure.put("openedAt", java.time.LocalDateTime.of(2026, 11, 20, 14, 30, 15));
            exposure.put("positionId", 101L);
            exposure.put("instanceId", 201L);
            when(ledger.findStrategyExposures(anyLong(), anyLong())).thenReturn(List.of(exposure));
            var context = new StrategyContext("BTCUSDT", null, null, new BigDecimal("102"), null, new BigDecimal("100"), Instant.now(), false, Instant.now(), null, null, null,
                10, null, null, false);
            var balance = f.dependencies.get(org.dromara.quant.market.AccountBalanceCache.class);
            when(balance.requireSnapshot(any())).thenThrow(new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("账户余额未就绪"));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry", f.callbacks(), f.runtime, context, new EntryMaSnapshot(true, true, true, new BigDecimal("5"), new BigDecimal("4"),
                context.eventTime(), context.eventTime(), 7, context.klineOpenTime().minusSeconds(60)), null);
            var captured = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.decision.DecisionLogEvent.class);
            verify(logs).record(captured.capture());
            assertEquals("MAX_POSITIONS", captured.getValue().reasonCode());
            assertTrue(captured.getValue().reason().contains("ETHUSDT 空头"));
            assertTrue(captured.getValue().reason().contains("开仓时间=2026-11-20 14:30:15"));
            assertTrue(captured.getValue().reason().contains("持仓ID=101"));
            assertEquals("当前策略快照", captured.getValue().strategyName());
            verify(ledger).findStrategyExposures(anyLong(), anyLong());
            verify(f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class), never()).tryClaim(any(),
                any(), any(), any());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry", f.callbacks(), f.runtime, context, new EntryMaSnapshot(true, true, true, new BigDecimal("5"), new BigDecimal("4"),
                context.eventTime(), context.eventTime(), 7, context.klineOpenTime().minusSeconds(60)), null);
            verify(logs, times(2)).record(captured.capture());
            assertEquals("ACCOUNT_NOT_READY", captured.getValue().reasonCode());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void protectionDegradedStatePreventsEntryEvaluation() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ((ActiveRuntime) f.runtime).protection.setDegraded(true);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE,
                Instant.parse("2026-10-16T00:00:00Z"), false, Instant.now(), BigDecimal.ONE, BigDecimal.ONE);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry", f.callbacks(), f.runtime, context, f.entryMaSnapshot(), null);

            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"TESTNET,LONG,10", "LIVE,LONG,10", "TESTNET,SHORT,20", "LIVE,SHORT,20"})
    void eachStopLayerUsesSameNormalizedBoundary(String mode, String direction, int leverage) throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "plugin", new KlineSlopeRateStrategy());
            var credential = (QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential");
            credential.setRunMode(mode);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setFrozenLeverage(leverage);
            var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ONE, "TRADING");
            ReflectionTestUtils.setField(f.runtime, "protectionRule", rule);
            for (String expected : List.of("HARD_STOP", "SYMBOL_STOP", "LOCAL_STOP")) {
                state.setFrozenStopLossRatio(new BigDecimal(expected.equals("HARD_STOP") ? "0.05" : "0.3"));
                state.setFrozenSymbolStopLossRatio(new BigDecimal(expected.equals("SYMBOL_STOP") ? "0.05" : "0.3"));
                ReflectionTestUtils.setField(f.runtime, "params", Map.of("localStopLossRate", expected.equals("LOCAL_STOP") ? "0.05" : "0.3"));
                BigDecimal trigger = org.dromara.quant.exchange.QuantityNormalizer.price(KlineSlopeRateStrategy.priceForReturn(new BigDecimal("100"), direction, new BigDecimal(
                    "-0.05"), leverage), rule);
                var context = new StrategyContext("BTCUSDT", direction, new BigDecimal("100"), trigger, null, BigDecimal.TEN, Instant.now(), false, Instant.now(), BigDecimal.ONE
                    , BigDecimal.ONE, BigDecimal.TEN, leverage, new BigDecimal("100"), new BigDecimal("100"), false);
                List<ExitSignal> exits = ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "protectionExits", f.runtime, context);
                assertEquals(expected, exits.getFirst().exchangeProtectionType());
                List<ProtectionSignal> signals = ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "protectionSignals", f.runtime, context, Map.of("localStopLossRate",
                    expected.equals("LOCAL_STOP") ? "0.05" : "0.3"));
                assertTrue(signals.stream().anyMatch(x -> x.type().equals("LOCAL_STOP")));
                assertTrue(signals.stream().anyMatch(x -> x.type().equals("SYMBOL_STOP")));
                assertFalse(signals.stream().anyMatch(x -> x.type().equals("STEP_TP")));
            }
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void exchangeProtectionSignalsDeduplicateSameStopAcrossLayers() {
        var position = new org.dromara.quant.position.domain.QuantPosition();
        position.setEntryPrice(new BigDecimal("0.1740736842105263157894736843"));
        position.setPositionSide("LONG");
        position.setQuantity(new BigDecimal("492"));
        var rule = new ExchangeGateway.SymbolRule("SYNUSDT", "USDT", 5, 0, new BigDecimal("0.00001"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, "TRADING");
        var duplicateLocalStop = new ProtectionSignal("LOCAL_STOP", "STOP_MARKET", BigDecimal.ONE, ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("0.16537"), "local");
        var duplicateSymbolStop = new ProtectionSignal("SYMBOL_STOP", "STOP_MARKET", BigDecimal.ONE, ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("0.1653700"), "symbol");
        var uniqueTakeProfit = new ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"), ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("0.1629"),
            "take profit");
        var samePriceStep = new ProtectionSignal("STEP_TP", "STOP_MARKET", BigDecimal.ONE, ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("0.16537"), "step state must be " +
            "confirmed", 1);

        var filtered = StrategyRuntimeProtectionCalculations.deduplicateExchangeProtectionSignals(List.of(duplicateLocalStop, duplicateSymbolStop, samePriceStep, uniqueTakeProfit), position,
            BigDecimal.ONE, new BigDecimal("0.05"), rule, 1);

        assertEquals(List.of("STEP_TP", "FIRST_TP"), filtered.stream().map(ProtectionSignal::type).toList());
        var withoutConfirmedHardStop = StrategyRuntimeProtectionCalculations.deduplicateExchangeProtectionSignals(List.of(duplicateLocalStop, duplicateSymbolStop, samePriceStep,
            uniqueTakeProfit), position, BigDecimal.ONE, null, rule, 1);
        assertEquals(List.of("LOCAL_STOP", "STEP_TP", "FIRST_TP"), withoutConfirmedHardStop.stream().map(ProtectionSignal::type).toList());
    }

    @Test
    void slowProtectionCancellationDoesNotBlockMarketOrSendUnknownExit() throws Exception {
        Fixture f = fixture();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        try {
            var properties = (QuantProperties) f.dependencies.get(org.dromara.quant.config.QuantProperties.class);
            properties.getProtection().setConfirmationWaitMillis(0);
            when(f.plugin.evaluateExit(any(), anyMap())).thenReturn(List.of(new ExitSignal("LOCAL_STOP_LOSS", BigDecimal.ONE, "test", false, "LOCAL_STOP",
                ExitSignal.QuantityBase.CURRENT)));
            when(f.protection.quiesceCycleProtections(any(), any())).thenAnswer(i -> {
                assertFalse(Thread.holdsLock(f.runtime));
                entered.countDown();
                release.await(3, java.util.concurrent.TimeUnit.SECONDS);
                return false;
            });
            var context = new StrategyContext("BTCUSDT", "LONG", new BigDecimal("100"), new BigDecimal("99"), null, null, Instant.now(), false, Instant.now(), BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.TEN, 10, null, null, false);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionService.class), "evaluateExit", f.callbacks(), f.runtime, context);
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            var future = executor.submit(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m",
                new BigDecimal("98"), null, Instant.now())));
            assertDoesNotThrow(() -> future.get(300, java.util.concurrent.TimeUnit.MILLISECONDS));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionService.class), "evaluateExit", f.callbacks(), f.runtime, context);
            verify(f.protection, times(1)).quiesceCycleProtections(any(), any());
            release.countDown();
            ((java.util.concurrent.Future<?>) ReflectionTestUtils.getField(f.runtime, "exitTask")).get(7, java.util.concurrent.TimeUnit.SECONDS);
            verify(f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class), never()).closeByRuntime(any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        } finally {
            release.countDown();
            executor.shutdownNow();
            f.service.destroy();
        }
    }

    @Test
    void exitClaimsCycleWhileProtectionSyncDrainsWithoutBlockingMarket() throws Exception {
        Fixture f = fixture();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        try {
            var properties = (QuantProperties) f.dependencies.get(org.dromara.quant.config.QuantProperties.class);
            properties.getProtection().setConfirmationWaitMillis(0);
            when(f.plugin.evaluateExit(any(), anyMap())).thenReturn(List.of(new ExitSignal("LOCAL_STOP_LOSS", BigDecimal.ONE, "test", false, "LOCAL_STOP",
                ExitSignal.QuantityBase.CURRENT)));
            var syncing = (java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "protectionSyncing");
            syncing.set(true);
            var protection = executor.submit(() -> {
                entered.countDown();
                release.await();
                syncing.set(false);
                return null;
            });
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).protection, "protectionTask", protection);
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            var context = new StrategyContext("BTCUSDT", "LONG", new BigDecimal("100"), new BigDecimal("99"), null, null, Instant.now(), false, Instant.now(), BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.TEN, 10, null, null, false);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionService.class), "evaluateExit", f.callbacks(), f.runtime, context);
            assertTrue(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "exitCoordinating")).get());
            verify(f.protection, never()).quiesceCycleProtections(any(), any());
            var event = executor.submit(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "onMarketEvent", f.callbacks(), f.runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m",
                new BigDecimal("98"), null, Instant.now())));
            assertDoesNotThrow(() -> event.get(300, java.util.concurrent.TimeUnit.MILLISECONDS));
            release.countDown();
            ((java.util.concurrent.Future<?>) ReflectionTestUtils.getField(f.runtime, "exitTask")).get(7, java.util.concurrent.TimeUnit.SECONDS);
            verify(f.protection).quiesceCycleProtections(any(), any());
        } finally {
            release.countDown();
            executor.shutdownNow();
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"TESTNET,false", "LIVE,false", "TESTNET,true", "LIVE,true"})
    void dynamicProtectionFailureStillConfirmsHardStop(String mode, boolean stopped) throws Exception {
        Fixture f = fixture();
        try {
            if (stopped) {
                var runtime = (ActiveRuntime) f.runtime;
                runtime.instance.setStatus("STOPPED");
                runtime.setProtectionOnly(true);
                runtime.setRuntimeEnabled(false);
                runtime.strategySymbol.setRuntimeEnabled(false);
            }
            ((QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential")).setRunMode(mode);
            ((QuantPosition) ReflectionTestUtils.getField(f.runtime, "position")).setMarkPrice(new BigDecimal("100"));
            when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean())).thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());
            doThrow(new IllegalStateException("take profit rejected")).when(f.protection).syncStrategyProtections(any(), any(), any(), anyList(), any(), any(), anyBoolean());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "ensureHardStop", f.callbacks(), f.runtime);
            ((ActiveRuntime) f.runtime).protection.currentTask().get(7, java.util.concurrent.TimeUnit.SECONDS);
            verify(f.protection).syncStrategyProtections(any(), any(), any(), anyList(), any(), any(), anyBoolean());
            assertTrue((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "hardStopConfirmed"));
            assertTrue(((ActiveRuntime) f.runtime).protection.isDegraded());
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            assertTrue(state.getRecoveryRequired());
            assertFalse(state.getUnsafeRecovery(), "动态保护失败仍须允许核实后的本地安全减仓");
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void onlyRejectedHardStopForcesFullPositionExit(boolean hardStopRejected) throws Exception {
        Fixture f = fixture();
        try {
            var reason = new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-2021, "would immediately trigger");
            if (hardStopRejected) {
                when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean())).thenThrow(reason);
            } else {
                when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean()))
                    .thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());
                doThrow(reason).when(f.protection).syncStrategyProtections(any(), any(), any(), anyList(), any(), any(), anyBoolean());
            }
            var runtime = (ActiveRuntime) f.runtime;
            runtime.position.setMarkPrice(new BigDecimal("100"));
            var forced = new java.util.ArrayList<Boolean>();
            var callbacks = new StrategyRuntimeCallbacks(f.callbacks().executor(), ignored -> {},
                (ignored, context, forceHardStop) -> forced.add(forceHardStop));
            var service = f.dependencies.get(StrategyRuntimeProtectionService.class);
            ReflectionTestUtils.invokeMethod(service, "requestProtectionSync", callbacks, runtime, true);
            runtime.protection.currentTask().get(7, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(List.of(hardStopRejected), forced);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void extremaAndProtectionReuseOnlyTheCurrentDecisionParameters() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            ReflectionTestUtils.setField(runtime, "plugin", new KlineSlopeRateStrategy());
            runtime.state.setStrategyParamsSnapshot("{\"_quantProtectionPolicyVersion\":3}");
            runtime.state.setMaximumReturnRate(BigDecimal.TEN);
            var contexts = org.mockito.Mockito.spy(f.dependencies.get(StrategyRuntimeContextService.class));
            var market = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.TEN, null, Instant.now());
            var frozen = contexts.frozenParams(runtime);
            contexts.buildPositionContext(runtime, market.price(), market, frozen);
            contexts.usesMarkPricePeak(runtime, frozen);
            verify(contexts, times(1)).parseParams(anyString());
            runtime.state.setStrategyParamsSnapshot("{\"_quantProtectionPolicyVersion\":2}");
            contexts.buildContext(runtime, market.price(), market);
            verify(contexts, times(2)).parseParams(anyString());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void v3UsesMarkForFirstTakeProfitWithoutConvertingItToAFullClose() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            ReflectionTestUtils.setField(runtime, "plugin", new KlineSlopeRateStrategy());
            runtime.state.setStrategyParamsSnapshot("{\"_quantProtectionPolicyVersion\":3}");
            runtime.state.setStopLossPrice(new BigDecimal("99"));
            runtime.position.setMarkPrice(new BigDecimal("98")); // An account snapshot is not proof of a live trigger.
            var market = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal("98"), null, Instant.now());
            var contexts = f.dependencies.get(StrategyRuntimeContextService.class);
            var protection = f.dependencies.get(StrategyRuntimeProtectionService.class);

            assertTrue(protection.protectionExits(runtime, contexts.buildContext(runtime, market.price(), market)).isEmpty());
            var context = contexts.buildContext(runtime, market.price(), market, new BigDecimal("101.02"));
            var exit = protection.protectionExits(runtime, context).getFirst();
            assertEquals("FIRST_TAKE_PROFIT", exit.type());
            assertEquals(0, new BigDecimal("0.50").compareTo(exit.quantityRate()));
            assertEquals(ExitSignal.QuantityBase.INITIAL, exit.quantityBase());
            runtime.state.setFirstTakeProfitTargetQty(BigDecimal.ZERO); // Exchange lot size made the partial target unexecutable.
            assertTrue(protection.protectionExits(runtime, context).isEmpty());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void hardStopCanSignalBeforeDynamicTargetsAreComputed() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            var plugin = org.mockito.Mockito.spy(new KlineSlopeRateStrategy());
            ReflectionTestUtils.setField(runtime, "plugin", plugin);
            runtime.state.setStrategyParamsSnapshot("{\"_quantProtectionPolicyVersion\":3}");
            runtime.state.setStopLossPrice(new BigDecimal("99"));
            doThrow(new IllegalArgumentException("bad dynamic target")).when(plugin).evaluateProtection(any(), anyMap());
            var now = Instant.now();
            var market = new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", new BigDecimal("98"), null, now);
            var context = f.dependencies.get(StrategyRuntimeContextService.class).buildContext(runtime, market.price(), market, market.price());
            var exit = f.dependencies.get(StrategyRuntimeProtectionService.class).protectionExits(runtime, context).getFirst();
            assertEquals("HARD_STOP_LOSS", exit.type());
            verify(plugin, never()).evaluateProtection(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void recoveredProtectionSyncClearsOnlyProtectionRecoverySource() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setProtectionRecoveryRequired(true);
            state.setProtectionUnsafeRecovery(true);
            state.setOtherRecoveryRequired(true);
            state.setOtherUnsafeRecovery(true);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "reconciling")).set(true);

            ReflectionTestUtils.invokeMethod(f.service, "resumeRecoveryIfNeeded", f.runtime);
            assertTrue(((ActiveRuntime) f.runtime).protection.isDegraded());

            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).market, "latestTradePrice", new BigDecimal("100"));
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).market, "latestTradeEventAt", Instant.now());
            ((QuantPosition) ReflectionTestUtils.getField(f.runtime, "position")).setMarkPrice(new BigDecimal("100"));
            when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean()))
                .thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "requestProtectionSync", f.callbacks(), f.runtime, true);
            ((ActiveRuntime) f.runtime).protection.currentTask()
                .get(7, java.util.concurrent.TimeUnit.SECONDS);

            assertFalse(state.getProtectionRecoveryRequired());
            assertFalse(state.getProtectionUnsafeRecovery());
            assertTrue(state.getOtherRecoveryRequired());
            assertTrue(state.getOtherUnsafeRecovery());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            assertFalse(((ActiveRuntime) f.runtime).protection.isDegraded());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void protectionSignalComputationFailureStillConfirmsHardStopAndPreservesOldTargets() throws Exception {
        Fixture f = fixture();
        try {
            ((QuantPosition) ReflectionTestUtils.getField(f.runtime, "position")).setMarkPrice(new BigDecimal("100"));
            when(((StrategyProtectionPolicy) f.plugin).evaluateProtection(any(), anyMap())).thenThrow(new IllegalStateException("invalid protection parameter"));
            when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean())).thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "ensureHardStop", f.callbacks(), f.runtime);
            ((ActiveRuntime) f.runtime).protection.currentTask().get(7, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "hardStopConfirmed"));
            assertTrue(((ActiveRuntime) f.runtime).protection.isDegraded());
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            assertTrue(state.getRecoveryRequired());
            verify((StrategyProtectionPolicy) f.plugin).evaluateProtection(any(), anyMap());
            verify(f.protection, never()).syncStrategyProtections(any(), any(), any(), anyList(), any(), any(), anyBoolean());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void missingProtectionPriceDoesNotCancelOrTreatStrategyTargetsAsConfirmed() throws Exception {
        Fixture f = fixture();
        try {
            when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean())).thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "ensureHardStop", f.callbacks(), f.runtime);
            ((ActiveRuntime) f.runtime).protection.currentTask().get(7, java.util.concurrent.TimeUnit.SECONDS);

            assertTrue((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "hardStopConfirmed"));
            assertTrue(((ActiveRuntime) f.runtime).protection.isDegraded());
            verify(f.protection, never()).syncStrategyProtections(any(), any(), any(), anyList(), any(), any(), anyBoolean());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void pendingExecutionDoesNotConsumeTheDynamicProtectionRequest() {
        var requested = new java.util.concurrent.atomic.AtomicBoolean(true);
        assertFalse(StrategyRuntimeProtectionService.consumeDynamicProtectionRequest(requested, true));
        assertTrue(requested.get());
        assertTrue(StrategyRuntimeProtectionService.consumeDynamicProtectionRequest(requested, false));
        assertFalse(StrategyRuntimeProtectionService.consumeDynamicProtectionRequest(requested, false));
    }

    @Test
    void hardStopFailureSkipsNonUrgentProtectionTargetsAndKeepsLocalFallback() throws Exception {
        Fixture f = fixture();
        try {
            ((QuantPosition) ReflectionTestUtils.getField(f.runtime, "position")).setMarkPrice(new BigDecimal("100"));
            doThrow(new IllegalStateException("hard stop rejected")).when(f.protection).ensureMarginHardStop(any(), any(), any(), anyBoolean());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "ensureHardStop", f.callbacks(), f.runtime);
            ((ActiveRuntime) f.runtime).protection.currentTask().get(7, java.util.concurrent.TimeUnit.SECONDS);
            verify(f.protection, never()).syncStrategyProtections(any(), any(), any(), anyList(), any(), any(), anyBoolean());
            assertFalse((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "hardStopConfirmed"));
            assertTrue(((ActiveRuntime) f.runtime).protection.isDegraded());
            assertTrue(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(
                ((ActiveRuntime) f.runtime).protection, "dynamicProtectionRequested")).get(), "hard stop failure must not lose the dynamic targets");
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            assertTrue(state.getRecoveryRequired(), "交易所硬止损未确认时必须保持恢复阻断");
            assertFalse(state.getUnsafeRecovery(), "保护单失败不能阻止本地安全减仓");
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void stalledProtectionWaitReleasesExitCoordinatorWithoutSendingDuplicateClose() throws Exception {
        Fixture f = fixture();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        try {
            var properties = (QuantProperties) f.dependencies.get(org.dromara.quant.config.QuantProperties.class);
            properties.getProtection().setConfirmationWaitMillis(0);
            properties.getProtection().setSyncWaitMillis(100);
            when(f.plugin.evaluateExit(any(), anyMap())).thenReturn(List.of(new ExitSignal("LOCAL_STOP_LOSS", BigDecimal.ONE, "test", false, "LOCAL_STOP",
                ExitSignal.QuantityBase.CURRENT)));
            var syncing = (java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "protectionSyncing");
            syncing.set(true);
            var protection = executor.submit(() -> {
                entered.countDown();
                release.await();
                syncing.set(false);
                return null;
            });
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).protection, "protectionTask", protection);
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            var context = new StrategyContext("BTCUSDT", "LONG", new BigDecimal("100"), new BigDecimal("99"), null, null, Instant.now(), false, Instant.now(), BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.TEN, 10, null, null, false);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionService.class), "evaluateExit", f.callbacks(), f.runtime, context);
            var exit = (java.util.concurrent.Future<?>) ReflectionTestUtils.getField(f.runtime, "exitTask");
            assertDoesNotThrow(() -> exit.get(7, java.util.concurrent.TimeUnit.SECONDS), "exit coordinator waited indefinitely for protection");
            assertFalse(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime, "exitCoordinating")).get());
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            assertTrue(state.getRecoveryRequired());
            assertFalse(state.getUnsafeRecovery(), "在途保护仍由精确停单门禁阻断，不能永久否定持仓归属");
            assertFalse(protection.isCancelled(), "timeout cannot cancel an uncertain exchange request and assume it was not sent");
            verify(f.protection, never()).quiesceCycleProtections(any(), any());
            verify(f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class), never()).closeByRuntime(any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        } finally {
            release.countDown();
            executor.shutdownNow();
            f.service.destroy();
        }
    }

    @Test
    void missingExactOrderUsesStrictlyMatchedOpenOrdersFallbackWithoutClearingUnknown() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingAction("OPEN");
            state.setPendingNotFoundConfirmations(2);
            state.setOtherRecoveryRequired(true);
            state.setOtherUnsafeRecovery(true);
            state.setPendingOrderId(55L);
            state.setPendingClientOrderId("open-client");
            state.setPendingIdempotencyKey("open-key");
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setDirection("LONG");
            state.setStatus("OPEN_PENDING");
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);

            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            var matching = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "open-client", "BUY", "MARKET", "NEW",
                new BigDecimal("100"), BigDecimal.ONE, BigDecimal.ZERO, Instant.now());
            when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(55L), eq("open-client"))).thenReturn(null);
            when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(matching));
            when(reconciliation.refreshSymbolPosition(any(), eq("BTCUSDT"), any())).thenReturn(List.of());

            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime));

            verify(gateway).queryOrder(any(), eq("BTCUSDT"), eq(55L), eq("open-client"));
            verify(gateway).queryOrders(any(), eq("BTCUSDT"));
            assertEquals("OPEN", state.getPendingAction(), "活动订单只能证明订单仍在交易所，不能清除待确认动作");
            assertEquals(55L, state.getPendingOrderId());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void exactOrderQueryFailureKeepsUnknownAndDoesNotCompoundWithOpenOrdersQuery() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingAction("OPEN");
            state.setPendingNotFoundConfirmations(2);
            state.setOtherRecoveryRequired(true);
            state.setOtherUnsafeRecovery(true);
            state.setPendingOrderId(56L);
            state.setPendingClientOrderId("open-client-56");
            state.setPendingIdempotencyKey("open-key-56");
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setDirection("LONG");
            state.setStatus("OPEN_PENDING");
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);

            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(56L), eq("open-client-56")))
                .thenThrow(new IllegalStateException("simulated REST rate limit"));
            when(reconciliation.refreshSymbolPosition(any(), eq("BTCUSDT"), any())).thenReturn(List.of());

            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime));

            verify(gateway).queryOrder(any(), eq("BTCUSDT"), eq(56L), eq("open-client-56"));
            verify(gateway, never()).queryOrders(any(), anyString());
            assertEquals("OPEN", state.getPendingAction(), "查询异常不能被解释为订单不存在");
            assertEquals(56L, state.getPendingOrderId());
            assertEquals("open-client-56", state.getPendingClientOrderId());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            assertEquals("IllegalStateException", ReflectionTestUtils.getField(f.runtime, "lastPendingOrderQueryFailure"));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void exactCloseOrderQueryFailureKeepsUnknownAndNeverResubmitsClose() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("EXIT_PENDING");
            state.setPositionId(4L);
            state.setPositionCycleKey("cycle");
            state.setDirection("LONG");
            state.setPositionQty(BigDecimal.ONE);
            state.setPendingAction("CLOSE");
            state.setPendingOrderId(58L);
            state.setPendingClientOrderId("close-client-58");
            state.setPendingIdempotencyKey("close-key-58");
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            state.setOtherRecoveryRequired(true);
            state.setOtherUnsafeRecovery(true);

            var execution = (org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability)
                f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            var reconciliation = (org.dromara.quant.reconcile.TradingReconciliationService)
                f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(58L), eq("close-client-58")))
                .thenThrow(new IllegalStateException("simulated REST rate limit"));
            when(reconciliation.refreshSymbolPosition(any(), eq("BTCUSDT"), any())).thenReturn(List.of(
                new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, new BigDecimal("100"),
                    new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null)));

            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime));

            verify(gateway).queryOrder(any(), eq("BTCUSDT"), eq(58L), eq("close-client-58"));
            verify(gateway, never()).queryOrders(any(), anyString());
            verify(execution, never()).closeByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
            assertEquals("CLOSE", state.getPendingAction(), "订单查询异常不能清除未知平仓动作");
            assertEquals(58L, state.getPendingOrderId());
            assertEquals("close-client-58", state.getPendingClientOrderId());
            assertEquals("close-key-58", state.getPendingIdempotencyKey());
            assertEquals("EXIT_PENDING", state.getStatus());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            assertEquals("IllegalStateException", ReflectionTestUtils.getField(f.runtime, "lastPendingOrderQueryFailure"));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void openOrdersFallbackRejectsMismatchedClientOrderIdAndKeepsUnknown() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingAction("OPEN");
            state.setPendingNotFoundConfirmations(2);
            state.setOtherRecoveryRequired(true);
            state.setOtherUnsafeRecovery(true);
            state.setPendingOrderId(57L);
            state.setPendingClientOrderId("expected-client-57");
            state.setPendingIdempotencyKey("open-key-57");
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setDirection("LONG");
            state.setStatus("OPEN_PENDING");
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);

            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
            var wrongIdentity = new ExchangeGateway.OrderSnapshot("BTCUSDT", 57L, "different-client-id", "BUY", "MARKET", "NEW",
                new BigDecimal("100"), BigDecimal.ONE, BigDecimal.ZERO, Instant.now());
            when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(57L), eq("expected-client-57"))).thenReturn(null);
            when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(wrongIdentity));
            when(reconciliation.refreshSymbolPosition(any(), eq("BTCUSDT"), any())).thenReturn(List.of());

            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime));

            verify(gateway).queryOrders(any(), eq("BTCUSDT"));
            assertEquals("OPEN", state.getPendingAction(), "订单号相同但客户订单号不符时不得接受模糊匹配");
            assertEquals(57L, state.getPendingOrderId());
            assertEquals("expected-client-57", state.getPendingClientOrderId());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void liveFlatExitCancelsResidualOrderAndClosesOnlyAfterCompleteTradeProof(boolean completeProof) throws Exception {
        Fixture f = fixture();
        try {
            Instant now = Instant.now();
            var active = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "close-client", "SELL", "MARKET", "NEW",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, now);
            var canceled = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "close-client", "SELL", "MARKET", "CANCELED",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, now);
            var trades = List.of(
                new ExchangeGateway.TradeSnapshot("BTCUSDT", 11L, 11L, "BUY", BigDecimal.ONE, new BigDecimal("100"),
                    BigDecimal.ZERO, BigDecimal.ZERO, now.minusSeconds(20)),
                new ExchangeGateway.TradeSnapshot("BTCUSDT", 12L, 66L, "SELL", BigDecimal.ONE, new BigDecimal("101"),
                    BigDecimal.ZERO, BigDecimal.ZERO, now.minusSeconds(10)));
            configureFlatLiveCloseRecovery(f, active, canceled, completeProof ? trades : trades.subList(0, 1));
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            var states = f.dependencies.get(StrategyPositionStateService.class);
            when(states.findByInstance(1L)).thenReturn(state);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            when(execution.cancelByRuntime(3L, "BTCUSDT", 55L, "close-client", "STRATEGY:CANCEL:3:BTCUSDT:55"))
                .thenReturn(new org.dromara.quant.execution.ExecutionResult(true, "CANCEL_ACCEPTED", 55L, "close-client"));

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime);

            verify(execution).cancelByRuntime(3L, "BTCUSDT", 55L, "close-client", "STRATEGY:CANCEL:3:BTCUSDT:55");
            var guard = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class);
            if (completeProof) {
                verify(states).markClosed(state);
                verify(guard).blockClosedCandle(eq(1L), eq(3L), eq("BTCUSDT"), any(Instant.class));
                assertEquals("CLOSED", state.getStatus());
                assertNull(state.getPendingAction());
            } else {
                verify(states, never()).markClosed(any());
                verify(guard, never()).blockClosedCandle(any(), any(), any(), any());
                assertEquals("EXIT_PENDING", state.getStatus());
                assertEquals("CLOSE", state.getPendingAction());
                assertTrue(state.getUnsafeRecovery());
            }
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void legacyFlatExitWithoutOriginalIdempotencyKeyStillCancelsExactOrder() throws Exception {
        Fixture f = fixture();
        try {
            Instant now = Instant.now();
            var active = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "close-client", "SELL", "MARKET", "NEW",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, now);
            var canceled = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "close-client", "SELL", "MARKET", "CANCELED",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, now);
            var trades = List.of(
                new ExchangeGateway.TradeSnapshot("BTCUSDT", 11L, 11L, "BUY", BigDecimal.ONE, new BigDecimal("100"),
                    BigDecimal.ZERO, BigDecimal.ZERO, now.minusSeconds(20)),
                new ExchangeGateway.TradeSnapshot("BTCUSDT", 12L, 66L, "SELL", BigDecimal.ONE, new BigDecimal("101"),
                    BigDecimal.ZERO, BigDecimal.ZERO, now.minusSeconds(10)));
            configureFlatLiveCloseRecovery(f, active, canceled, trades);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingIdempotencyKey(null);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            when(execution.cancelByRuntime(3L, "BTCUSDT", 55L, "close-client", "STRATEGY:CANCEL:3:BTCUSDT:55"))
                .thenReturn(new org.dromara.quant.execution.ExecutionResult(true, "CANCEL_ACCEPTED", 55L, "close-client"));

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime);

            verify(execution).cancelByRuntime(3L, "BTCUSDT", 55L, "close-client", "STRATEGY:CANCEL:3:BTCUSDT:55");
            verify(f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class))
                .markClosed(state);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void liveFlatExitDoesNotCloseWhenCancelAcceptedButOrderRemainsActive() throws Exception {
        Fixture f = fixture();
        try {
            Instant now = Instant.now();
            var active = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "close-client", "SELL", "MARKET", "NEW",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, now);
            configureFlatLiveCloseRecovery(f, active, active, List.of());
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            when(execution.cancelByRuntime(3L, "BTCUSDT", 55L, "close-client", "STRATEGY:CANCEL:3:BTCUSDT:55"))
                .thenReturn(new org.dromara.quant.execution.ExecutionResult(true, "CANCEL_ACCEPTED", 55L, "close-client"));

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime);

            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            verify(execution).cancelByRuntime(3L, "BTCUSDT", 55L, "close-client", "STRATEGY:CANCEL:3:BTCUSDT:55");
            verify(f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class), never())
                .markClosed(any());
            assertEquals("CLOSE", state.getPendingAction());
            assertEquals("EXIT_PENDING", state.getStatus());
            assertEquals(BigDecimal.ONE, state.getPositionQty());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void liveFlatExitKeepsCapacityBlockedWhenTradeHistoryIsIncomplete() throws Exception {
        Fixture f = fixture();
        try {
            Instant now = Instant.now();
            var active = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "close-client", "SELL", "MARKET", "NEW",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, now);
            var canceled = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "close-client", "SELL", "MARKET", "CANCELED",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, now);
            configureFlatLiveCloseRecovery(f, active, canceled, null);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            when(execution.cancelByRuntime(3L, "BTCUSDT", 55L, "close-client", "STRATEGY:CANCEL:3:BTCUSDT:55"))
                .thenReturn(new org.dromara.quant.execution.ExecutionResult(true, "CANCEL_ACCEPTED", 55L, "close-client"));

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime);

            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            verify(execution).cancelByRuntime(3L, "BTCUSDT", 55L, "close-client", "STRATEGY:CANCEL:3:BTCUSDT:55");
            verify(f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class), never())
                .markClosed(any());
            assertEquals("CLOSE", state.getPendingAction());
            assertEquals("EXIT_PENDING", state.getStatus());
            assertEquals(BigDecimal.ONE, state.getPositionQty());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void liveFlatExitUsesTheSameIdempotentCancelKeyWhenCancelOutcomeIsUnknown() throws Exception {
        Fixture f = fixture();
        try {
            Instant now = Instant.now();
            var active = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "close-client", "SELL", "MARKET", "NEW",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, now);
            configureFlatLiveCloseRecovery(f, active, active, null);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            doThrow(new IllegalStateException("cancel outcome unknown")).when(execution)
                .cancelByRuntime(3L, "BTCUSDT", 55L, "close-client", "STRATEGY:CANCEL:3:BTCUSDT:55");

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime);

            verify(execution, times(2)).cancelByRuntime(3L, "BTCUSDT", 55L, "close-client", "STRATEGY:CANCEL:3:BTCUSDT:55");
            verify(f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class), never())
                .markClosed(any());
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            assertEquals("CLOSE", state.getPendingAction());
            assertEquals("EXIT_PENDING", state.getStatus());
            assertEquals(BigDecimal.ONE, state.getPositionQty());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"CANCELED", "EXPIRED", "REJECTED"})
    void terminalPartialOpenReadsFreshPositionBeforeApplyingExecution(String status) throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingAction("OPEN");
            state.setPendingOrderId(55L);
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setDirection("LONG");
            state.setUnsafeRecovery(true);
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            var reconciliation = configureFreshPosition(f, new BigDecimal("0.5"));
            Instant terminalUpdate = Instant.now();
            state.setOpenedAt(java.time.LocalDateTime.ofInstant(terminalUpdate.minusSeconds(60), java.time.ZoneId.of("Asia/Shanghai")));
            when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "open", "BUY", "MARKET", status,
                new BigDecimal("100"), BigDecimal.ONE, new BigDecimal("0.5"), terminalUpdate));

            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime));

            var reads = inOrder(gateway, reconciliation);
            reads.verify(gateway).queryOrder(any(), any(), any(), any());
            reads.verify(reconciliation).refreshSymbolPosition(any(), eq("BTCUSDT"), any());
            assertNull(state.getPendingAction());
            assertEquals("OPEN", state.getStatus());
            assertFalse(state.getUnsafeRecovery());
            assertEquals(new BigDecimal("0.5"), state.getInitialPositionQty());
            assertEquals(java.time.LocalDateTime.ofInstant(terminalUpdate, java.time.ZoneId.of("Asia/Shanghai")), state.getOpenedAt());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void confirmedPartialOpenGetsHardStopWithoutFreezingFinalTargets() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "plugin", mock(KlineSlopeRateStrategy.class));
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingAction("OPEN");
            state.setPendingOrderId(55L);
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setDirection("LONG");
            state.setFirstTakeProfitTargetQty(null);
            state.setHighestPriceSinceEntry(new BigDecimal("110"));
            state.setLowestPriceSinceEntry(new BigDecimal("90"));
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            configureFreshPosition(f, new BigDecimal("0.5"));
            when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean())).thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());
            when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "open", "BUY", "MARKET", "PARTIALLY_FILLED",
                new BigDecimal("100"), BigDecimal.ONE, new BigDecimal("0.5"), Instant.now()));

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "ensureHardStop", f.callbacks(), f.runtime);
            var task = ((ActiveRuntime) f.runtime).protection.currentTask();
            assertNotNull(task, "已确认部分成交必须请求硬止损");
            task.get(7, java.util.concurrent.TimeUnit.SECONDS);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime);

            verify(f.protection, atLeastOnce()).ensureMarginHardStop(any(), argThat(p -> p.getQuantity().compareTo(new BigDecimal("0.5")) == 0), any(), eq(true));
            verify(f.protection, never()).syncStrategyProtections(any(), any(), any(), anyList(), any(), any(), anyBoolean());
            assertNull(state.getFirstTakeProfitTargetQty());
            assertEquals(BigDecimal.ONE, state.getInitialPositionQty());
            assertEquals(new BigDecimal("110"), state.getHighestPriceSinceEntry());
            assertEquals(new BigDecimal("90"), state.getLowestPriceSinceEntry());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "TESTNET,CANCELED", "LIVE,CANCELED", "LIVE,STILL_ACTIVE", "TESTNET,CANCEL_UNKNOWN",
        "LIVE,POSITION_MISMATCH", "LIVE,POSITION_MISMATCH_AFTER_CANCEL", "LIVE,PROTECTION_UNKNOWN"
    })
    void unprotectedPartialOpenRequiresExactCancellationBeforeEmergencyExit(String mode, String outcome) throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            runtime.credential.setRunMode(mode);
            ReflectionTestUtils.setField(runtime, "plugin", mock(KlineSlopeRateStrategy.class));
            var state = runtime.state;
            state.setStatus("OPEN_PENDING");
            state.setPendingAction("OPEN");
            state.setPendingOrderId(55L);
            state.setPendingClientOrderId("open-client");
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setDirection("LONG");
            var quantity = new BigDecimal("0.5");
            var reconciliation = configureFreshPosition(f, quantity);
            runtime.position.setMarkPrice(new BigDecimal("100"));
            runtime.position.setProtectionCycleKey(state.getPositionCycleKey());
            runtime.protection.setPartialOpenVerified(true);
            ReflectionTestUtils.setField(runtime.protection, "hardStopUnprotectedSince", System.currentTimeMillis() - 6_000L);
            ReflectionTestUtils.setField(runtime.protection, "hardStopConfirmationPending", "PROTECTION_UNKNOWN".equals(outcome));
            var gateway = f.dependencies.get(ExchangeGateway.class);
            var active = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "open-client", "BUY", "MARKET", "PARTIALLY_FILLED",
                new BigDecimal("100"), BigDecimal.ONE, quantity, Instant.now());
            var terminalQuantity = new BigDecimal("0.75");
            var terminal = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "open-client", "BUY", "MARKET", "CANCELED",
                new BigDecimal("100"), BigDecimal.ONE, terminalQuantity, Instant.now());
            boolean confirmedCancellation = "CANCELED".equals(outcome);
            boolean mismatchAfterCancel = "POSITION_MISMATCH_AFTER_CANCEL".equals(outcome);
            when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(55L), eq("open-client")))
                .thenReturn(active, confirmedCancellation || mismatchAfterCancel ? terminal : active);

            var position = runtime.position;
            var snapshot = new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", quantity, new BigDecimal("100"),
                new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null);
            if (confirmedCancellation) {
                when(reconciliation.refreshSymbolPosition(any(), any(), any())).thenReturn(List.of(snapshot)).thenAnswer(call -> {
                    position.setQuantity(terminalQuantity);
                    return List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", terminalQuantity,
                        new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null));
                });
            } else if ("POSITION_MISMATCH".equals(outcome)) {
                when(reconciliation.refreshSymbolPosition(any(), any(), any())).thenReturn(List.of(new ExchangeGateway.PositionSnapshot(
                    "BTCUSDT", "SHORT", quantity, new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.TEN, 10, null, null)));
            }

            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            if ("CANCEL_UNKNOWN".equals(outcome)) {
                when(execution.cancelByRuntime(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("撤单响应未知"));
            }
            doThrow(new IllegalStateException("硬止损明确被拒绝")).when(f.protection).ensureMarginHardStop(any(), any(), any(), anyBoolean());
            var callbacks = mock(StrategyRuntimeCallbacks.class);
            when(callbacks.executor()).thenReturn(f.callbacks().executor());
            var protection = f.dependencies.get(StrategyRuntimeProtectionService.class);
            if (confirmedCancellation) {
                ReflectionTestUtils.invokeMethod(protection, "checkHardStopFailureExit", callbacks, runtime,
                    position.getId(), state.getPositionCycleKey(), state);
                verify(callbacks).reconcile(runtime);
                verify(callbacks, never()).exit(any(), any(), anyBoolean());
            }

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class),
                "reconcilePendingExecution", callbacks, runtime);

            if (confirmedCancellation) {
                var sequence = inOrder(gateway, execution, reconciliation);
                sequence.verify(gateway).queryOrder(any(), eq("BTCUSDT"), eq(55L), eq("open-client"));
                sequence.verify(reconciliation).refreshSymbolPosition(any(), any(), any());
                sequence.verify(execution).cancelByRuntime(3L, "BTCUSDT", 55L, "open-client", "STRATEGY:CANCEL:3:BTCUSDT:55");
                sequence.verify(gateway).queryOrder(any(), eq("BTCUSDT"), eq(55L), eq("open-client"));
                sequence.verify(reconciliation).refreshSymbolPosition(any(), any(), any());
                assertEquals("OPEN", state.getStatus());
                assertNull(state.getPendingAction());
                assertEquals(terminalQuantity, state.getPositionQty());
                var exitContext = org.mockito.ArgumentCaptor.forClass(StrategyContext.class);
                verify(callbacks, timeout(12_000).atLeastOnce()).exit(eq(runtime), exitContext.capture(), eq(true));
                when(f.protection.quiesceCycleProtections(eq(3L), any())).thenReturn(true);
                when(f.protection.firstTakeProfitExecutedQuantity(eq(3L), any())).thenReturn(BigDecimal.ZERO);
                when(execution.closeByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(new org.dromara.quant.execution.ExecutionResult(true, "NEW", 77L, "emergency-close"));

                f.callbacks().exit(runtime, exitContext.getValue(), true);
                f.callbacks().exit(runtime, exitContext.getValue(), true);
                var exitTask = (java.util.concurrent.Future<?>) ReflectionTestUtils.getField(runtime, "exitTask");
                assertNotNull(exitTask);
                exitTask.get(7, java.util.concurrent.TimeUnit.SECONDS);

                verify(execution).closeByRuntime(eq(3L), eq(2L), eq(1L), eq("BTCUSDT"), eq("SELL"), eq("LONG"),
                    argThat(candidate -> candidate.compareTo(terminalQuantity) == 0), anyString(), any(), any(), eq(position.getId()));
            } else {
                boolean attempted = "STILL_ACTIVE".equals(outcome) || "CANCEL_UNKNOWN".equals(outcome) || mismatchAfterCancel;
                verify(execution, times(attempted ? 1 : 0)).cancelByRuntime(3L, "BTCUSDT", 55L, "open-client", "STRATEGY:CANCEL:3:BTCUSDT:55");
                assertEquals("OPEN", state.getPendingAction());
                assertEquals(55L, state.getPendingOrderId());
                verify(callbacks, never()).exit(any(), any(), anyBoolean());
            }
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void canceledZeroFillOpenCannotAdoptAnUnrelatedAccountPosition() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setPendingAction("OPEN");
            state.setPendingOrderId(55L);
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setDirection("LONG");
            configureFreshPosition(f, BigDecimal.ONE);
            var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "open", "BUY", "MARKET", "CANCELED",
                new BigDecimal("100"), BigDecimal.ONE, BigDecimal.ZERO, Instant.now()));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "reconcilePendingExecution", f.callbacks(), f.runtime);
            assertEquals("OPEN", state.getPendingAction());
            assertTrue(state.getUnsafeRecovery());
            assertTrue(state.getRecoveryRequired());
            verify(f.protection, never()).cancelActiveProtectionOrders(any(), any(), anyBoolean());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(value = {"1.1618,1.1618%", "0,0%", "NULL,N/A"}, nullValues = "NULL")
    void successfulProtectedExitLogsAlreadyPercentScaledMaximumReturnRate(String peak, String expected) throws Exception {
        Fixture f = fixture();
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(StrategyRuntimeExecutionService.class);
        var originalLevel = logger.getLevel();
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.setLevel(ch.qos.logback.classic.Level.INFO);
        logger.addAppender(appender);
        try {
            var runtime = (ActiveRuntime) f.runtime;
            runtime.credential.setRunMode("PAPER");
            runtime.state.setMaximumReturnRate(peak == null ? null : new BigDecimal(peak));
            var context = new StrategyContext("BTCUSDT", "LONG", new BigDecimal("100"), new BigDecimal("99"), null, null,
                Instant.parse("2026-10-20T00:00:00Z"), false, Instant.now(), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.TEN, 10, null, null, false);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            when(execution.closeByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new org.dromara.quant.execution.ExecutionResult(true, "FILLED", 56L, "paper-exit"));
            var paper = f.dependencies.get(org.dromara.quant.paper.PaperTradingService.class);
            when(paper.settlePaperExecution(any(), any(), any(), any(), any(), any())).thenReturn(
                new org.dromara.quant.paper.PaperTradingService.PaperCloseSettlement(null, BigDecimal.TEN,
                    BigDecimal.ONE.negate(), BigDecimal.ONE, context.currentPrice(), Instant.now()));
            when(f.protection.cancelActiveProtectionOrders(3L, 4L, false)).thenReturn(true);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionService.class), "executeProtectedExit",
                f.callbacks(), runtime, context, new java.util.concurrent.atomic.AtomicBoolean(true),
                new ExitSignal("LOCAL_STOP_LOSS", BigDecimal.ONE, "test", false), null);

            verify(execution).closeByRuntime(eq(3L), eq(2L), eq(1L), eq("BTCUSDT"), eq("SELL"), eq("LONG"),
                argThat(q -> q.compareTo(BigDecimal.ONE) == 0), any(), any(), any(), eq(4L));
            assertNull(runtime.position);
            var loggedPeaks = appender.list.stream().map(event -> event.getFormattedMessage())
                .filter(message -> message.contains("maximumReturnRate=")).toList();
            assertEquals(1, loggedPeaks.size());
            assertTrue(loggedPeaks.getFirst().contains("maximumReturnRate=" + expected + " reason="), loggedPeaks.getFirst());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            logger.setLevel(originalLevel);
            f.service.destroy();
        }
    }

    @Test
    void failedProtectedExitUsesNewAttemptInSameCandle() throws Exception {
        Fixture f = fixture();
        try {
            var context = new StrategyContext("BTCUSDT", "LONG", new BigDecimal("100"), new BigDecimal("99"), null, null,
                Instant.parse("2026-10-20T00:00:00Z"), false, Instant.now(), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.TEN, 10, null, null, false);
            when(f.plugin.evaluateExit(any(), anyMap())).thenReturn(List.of(new ExitSignal("LOCAL_STOP_LOSS", BigDecimal.ONE, "test", false)));
            var records = f.dependencies.get(org.dromara.quant.execution.ExecutionRecordService.class);
            var failed = new org.dromara.quant.execution.domain.QuantExecutionRecord();
            failed.setExecutionStatus("FAILED");
            String base = "STRATEGY:1:LOCAL_STOP_LOSS:" + context.klineOpenTime().toEpochMilli();
            when(records.find(3L, base)).thenReturn(failed);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            doThrow(new IllegalStateException("not sent")).when(execution).closeByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

            assertThrows(IllegalStateException.class, () -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionService.class), "executeProtectedExit", f.callbacks(), f.runtime, context,
                new java.util.concurrent.atomic.AtomicBoolean(true), new ExitSignal("LOCAL_STOP_LOSS", BigDecimal.ONE, "test", false), null));

            verify(execution).closeByRuntime(eq(3L), eq(2L), eq(1L), eq("BTCUSDT"), eq("SELL"), eq("LONG"), any(), startsWith(base + ":RETRY:"), eq(1L), eq(context.currentPrice()), eq(4L));
        } finally {
            f.service.destroy();
        }
    }

    private org.dromara.quant.reconcile.TradingReconciliationService configureFreshPosition(Fixture f, BigDecimal quantity) {
        var position = (QuantPosition) ReflectionTestUtils.getField(f.runtime, "position");
        position.setQuantity(quantity);
        var mapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(),
            "test"), QuantPosition.class);
        when(mapper.selectList(any())).thenReturn(List.of(position));
        var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
        when(reconciliation.refreshSymbolPosition(any(), any(), any())).thenReturn(List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", quantity,
            new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null)));
        return reconciliation;
    }

    @Test
    void protectionFailureMustNotInvalidatePreviouslyVerifiedPositionOwnership() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            f.protectionStatusService.markProtectionDegraded((ActiveRuntime) f.runtime, "test", new IllegalStateException("timeout"));
            assertTrue(state.getRecoveryRequired());
            assertFalse(state.getUnsafeRecovery(), "保护失败不能使 LIVE 的本地安全减仓被归属门禁拒绝");
            state.setUnsafeRecovery(true);
            f.protectionStatusService.markProtectionDegraded((ActiveRuntime) f.runtime, "test", new IllegalStateException("timeout"));
            assertTrue(state.getUnsafeRecovery(), "既有归属未知状态不能因保护失败而被清除");
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void successfulProtectionSyncCannotClearUnknownPositionOwnership() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setProtectionRecoveryRequired(true);
            state.setOtherRecoveryRequired(true);
            state.setOtherUnsafeRecovery(true);
            state.setUnsafeRecovery(true);
            state.setRecoveryRequired(true);
            ((ActiveRuntime) f.runtime).protection.setDegraded(true);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).market, "latestTradePrice", new BigDecimal("100"));
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).market, "latestTradeEventAt", Instant.now());
            ((QuantPosition) ReflectionTestUtils.getField(f.runtime, "position")).setMarkPrice(new BigDecimal("100"));
            when(f.protection.ensureMarginHardStop(any(), any(), any(), anyBoolean())).thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "requestProtectionSync", f.callbacks(), f.runtime, true);
            ((ActiveRuntime) f.runtime).protection.currentTask().get(7, java.util.concurrent.TimeUnit.SECONDS);
            verify(f.protection).syncStrategyProtections(any(), any(), any(), anyList(), any(), any(), anyBoolean());
            assertFalse(state.getProtectionRecoveryRequired());
            assertTrue(state.getOtherRecoveryRequired());
            assertTrue(state.getOtherUnsafeRecovery());
            assertTrue(state.getUnsafeRecovery());
            assertTrue(state.getRecoveryRequired());
            assertFalse(((ActiveRuntime) f.runtime).protection.isDegraded());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void liveFallbackAfterProtectionFailurePassesRealOwnershipGateOnlyAfterQuiesce() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            configureFreshPosition(f, BigDecimal.ONE);
            when(f.protection.quiesceCycleProtections(any(), any())).thenReturn(true);
            when(f.plugin.evaluateExit(any(), anyMap())).thenReturn(List.of(new ExitSignal("LOCAL_STOP_LOSS", BigDecimal.ONE, "test", false,
                "LOCAL_STOP", ExitSignal.QuantityBase.CURRENT)));
            f.protectionStatusService.markProtectionDegraded((ActiveRuntime) f.runtime, "test", new IllegalStateException("timeout"));
            var ownership = mock(org.dromara.quant.runtime.coordination.mapper.StrategyCloseOwnershipMapper.class);
            var guard = new org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard(ownership);
            when(ownership.pendingOwnedExit(anyLong(), anyLong(), anyLong(), anyString(),
                nullable(Long.class), nullable(String.class))).thenAnswer(call -> Map.of("status", state.getStatus(), "direction", state.getDirection(),
                "position_qty", state.getPositionQty(), "pending_action", state.getPendingAction(), "pending_idempotency_key", state.getPendingIdempotencyKey(),
                "unsafe_recovery", state.getUnsafeRecovery()));
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            doAnswer(call -> {
                guard.requireOwnedClose(3L, 2L, 1L, "BTCUSDT", "SELL", call.getArgument(6), call.getArgument(7));
                throw new org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException("test stop before network");
            }).when(execution).closeByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
            var context = new StrategyContext("BTCUSDT", "LONG", new BigDecimal("100"), new BigDecimal("90"), null, null,
                Instant.now(), false, Instant.now(), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.TEN, 10, null, null, false);

            assertThrows(org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException.class,
                () -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionService.class), "executeProtectedExit", f.callbacks(), f.runtime, context, new java.util.concurrent.atomic.AtomicBoolean(true), new ExitSignal("LOCAL_STOP_LOSS", BigDecimal.ONE, "test", false, "LOCAL_STOP", ExitSignal.QuantityBase.CURRENT), null));
            var sequence = inOrder(f.protection, execution);
            sequence.verify(f.protection).quiesceCycleProtections(any(), any());
            sequence.verify(execution).closeByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
            verify(ownership).pendingOwnedExit(1L, 3L, 2L, "BTCUSDT", null, null);
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"PENDING", "UNKNOWN"})
    void uncertainCloseCannotGenerateAnotherAttempt(String status) throws Exception {
        Fixture f = fixture();
        try {
            Instant candle = Instant.now();
            String base = "STRATEGY:1:LOCAL_STOP_LOSS:" + candle.toEpochMilli();
            var record = new org.dromara.quant.execution.domain.QuantExecutionRecord();
            record.setExecutionStatus(status);
            var records = f.dependencies.get(org.dromara.quant.execution.ExecutionRecordService.class);
            when(records.find(3L, base)).thenReturn(record);
            assertThrows(IllegalStateException.class, () -> ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionService.class), "nextExitAttemptKey", f.runtime, "LOCAL_STOP_LOSS", candle));
            verify(records, never()).find(3L, base + ":RETRY:1");
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void newCycleFreezesServerPolicyAndLocalStopInsteadOfLegacyDefault() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "plugin", new KlineSlopeRateStrategy());
            ReflectionTestUtils.setField(f.runtime, "params", Map.of("localStopLossRate", "0.05", "_quantProtectionPolicyVersion", 999));
            ReflectionTestUtils.setField(f.runtime, "position", null);
            var state = f.dependencies.get(StrategyRuntimePendingStateService.class).prepareOpen(
                (ActiveRuntime) f.runtime, "LONG", BigDecimal.ONE, new BigDecimal("100"), Instant.now(), "open-policy-v2",
                () -> f.dependencies.get(StrategyRuntimeContextService.class).resolveHardStopRatio((ActiveRuntime) f.runtime));
            assertEquals(0, new BigDecimal("0.05").compareTo(state.getFrozenStopLossRatio()));
            assertEquals(4, org.dromara.quant.strategy.spi.StrategyPositionLifecyclePolicy.resolve(((ActiveRuntime) f.runtime).plugin)
                .protectionPolicyVersion(org.dromara.quant.util.QuantJsonMapper.readMap(state.getStrategyParamsSnapshot())));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void maNewCycleFreezesConfiguredStopAndSubsequentConfigDoesNotChangeIt() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            var plugin = new org.dromara.quant.strategy.macross.MaCrossStepStrategy();
            ReflectionTestUtils.setField(runtime, "plugin", plugin);
            ReflectionTestUtils.setField(runtime, "params", plugin.descriptor().paramsExample());
            ReflectionTestUtils.setField(runtime, "position", null);
            runtime.strategy.setDefaultStopLossRatio(new BigDecimal("0.07"));
            runtime.strategySymbol.setStopLossRatio(new BigDecimal("0.03"));
            var state = f.dependencies.get(StrategyRuntimePendingStateService.class).prepareOpen(
                runtime, "LONG", BigDecimal.ONE, new BigDecimal("100"), Instant.now(), "ma-stop-bound",
                () -> new BigDecimal("0.99"));
            assertEquals(0, new BigDecimal("0.03").compareTo(state.getFrozenStopLossRatio()));
            var frozen = org.dromara.quant.util.QuantJsonMapper.readMap(state.getStrategyParamsSnapshot());
            assertEquals(0, new BigDecimal("0.03").compareTo(plugin.frozenStopLossRatio(frozen)));
            runtime.strategySymbol.setStopLossRatio(new BigDecimal("0.08"));
            assertEquals(0, new BigDecimal("0.03").compareTo(plugin.frozenStopLossRatio(
                f.dependencies.get(StrategyRuntimeContextService.class).frozenParams(runtime))));
            runtime.strategySymbol.setStopLossRatio(null);
            var inherited = f.dependencies.get(StrategyRuntimePendingStateService.class).prepareOpen(
                runtime, "LONG", BigDecimal.ONE, new BigDecimal("100"), Instant.now(), "ma-stop-default",
                () -> new BigDecimal("0.99"));
            assertEquals(0, new BigDecimal("0.07").compareTo(inherited.getFrozenStopLossRatio()));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void entryCleanupIsAsyncCoalescedAndPrivateEventsInvalidateItsProof() throws Exception {
        Fixture f = fixture();
        var release = new java.util.concurrent.CountDownLatch(1);
        var entered = new java.util.concurrent.CountDownLatch(1);
        try {
            ReflectionTestUtils.setField(f.runtime, "plugin", new KlineSlopeRateStrategy());
            ReflectionTestUtils.setField(f.runtime, "position", null);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            var lease = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
            when(lease.requireCurrentEpoch(any(), any(), any(), any())).thenReturn(1L);
            when(f.protection.prepareEntryProtectionCleanup(any(), any(), anyBoolean())).thenAnswer(call -> {
                entered.countDown();
                release.await(3, java.util.concurrent.TimeUnit.SECONDS);
                return true;
            });
            long start = System.nanoTime();
            assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "entryProtectionReady", f.callbacks(), f.runtime));
            assertTrue(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 500);
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "entryProtectionReady", f.callbacks(), f.runtime));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "invalidateEntryProtectionCleanup", f.runtime);
            release.countDown();
            ((java.util.concurrent.Future<?>) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "entryProtectionCleanupTask")).get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(false, ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "entryProtectionCleanupReady"));
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).protection, "nextEntryProtectionCleanupAt", 0L);
            assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "entryProtectionReady", f.callbacks(), f.runtime));
            ((java.util.concurrent.Future<?>) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "entryProtectionCleanupTask")).get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "entryProtectionReady", f.callbacks(), f.runtime));
            verify(f.protection, times(2)).prepareEntryProtectionCleanup(any(), any(), anyBoolean());
        } finally {
            release.countDown();
            f.service.destroy();
        }
    }

    @Test
    void unifiedLocalHardStopUsesPersistedTriggerAfterEntryAverageChanges() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "plugin", new KlineSlopeRateStrategy());
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStrategyParamsSnapshot("{\"_quantProtectionPolicyVersion\":2,\"localStopLossRate\":0.05}");
            state.setFrozenStopLossRatio(new BigDecimal("0.05"));
            state.setStopLossPrice(new BigDecimal("99"));
            var context = new StrategyContext("BTCUSDT", "LONG", new BigDecimal("101"), new BigDecimal("99.5"), null, new BigDecimal("100"),
                Instant.now(), false, Instant.now(), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.TEN, 10, new BigDecimal("101"), new BigDecimal("99.5"), false);
            List<ExitSignal> exits = ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "protectionExits", f.runtime, context);
            assertTrue(exits.isEmpty());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void privateEventInvalidatesEntryProofWithoutWaitingForMarketLock() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).protection, "entryProtectionCleanupReady", true);
            var task = new java.util.concurrent.FutureTask<Void>(() -> {
                ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "invalidateEntryProtectionCleanup", f.runtime);
                return null;
            });
            synchronized (f.runtime) {
                Thread.ofVirtual().start(task);
                task.get(1, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(false, ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "entryProtectionCleanupReady"));
            }
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void failedHardStopFreezeDoesNotLeaveAnUnpersistedTriggerInRuntime() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "plugin", new KlineSlopeRateStrategy());
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStrategyParamsSnapshot("{\"_quantProtectionPolicyVersion\":2,\"localStopLossRate\":0.05}");
            state.setFrozenStopLossRatio(new BigDecimal("0.05"));
            var stateService = f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            doThrow(new org.dromara.quant.runtime.service.StrategyPositionStateService.StateConflictException(1L)).doNothing().when(stateService).save(state);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "requestProtectionSync", f.callbacks(), f.runtime, false);
            ((ActiveRuntime) f.runtime).protection.currentTask().get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertNull(state.getStopLossPrice());
            verify(f.protection, never()).ensureMarginHardStop(any(), any(), any(), anyBoolean());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void entryMaBlockReasonRequiresLatestClosedOneMinuteKlineTime() throws Exception {
        Fixture f = fixture();
        try {
            ((QuantCredential) ReflectionTestUtils.getField(f.runtime, "credential")).setRunMode("LIVE");
            ExchangeGateway gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
            when(gateway.exchangeTimeOffsetMillis("LIVE")).thenReturn(0L);

            ReflectionTestUtils.setField(f.runtime, "plugin", new KlineSlopeRateStrategy());
            Object entryMa = ReflectionTestUtils.getField(f.runtime, "entryMa");
            Object market = ReflectionTestUtils.getField(entryMa, "market");
            assertEquals("HISTORY_NOT_READY", ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyMarketDataReadinessService.class), "entryMaMarketBlockReason",
                f.runtime, ReflectionTestUtils.invokeMethod(entryMa, "snapshot")));

            ReflectionTestUtils.setField(entryMa, "historyReady", true);
            ReflectionTestUtils.setField(entryMa, "streamReady", true);
            Instant now = Instant.now();
            ReflectionTestUtils.setField(entryMa, "eventTime", now);
            ReflectionTestUtils.setField(entryMa, "receivedAt", now);

            @SuppressWarnings("unchecked")
            Deque<BigDecimal> closes = (Deque<BigDecimal>) ReflectionTestUtils.getField(market, "closedKlineCloses");
            for (int i = 1; i <= 6; i++) {
                closes.addLast(BigDecimal.valueOf(i));
            }
            assertEquals("INSUFFICIENT_CLOSED_KLINES", ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyMarketDataReadinessService.class), "entryMaMarketBlockReason",
                f.runtime, ReflectionTestUtils.invokeMethod(entryMa, "snapshot")));

            closes.addLast(BigDecimal.valueOf(7));
            ReflectionTestUtils.setField(entryMa, "ma5", new BigDecimal("5"));
            ReflectionTestUtils.setField(entryMa, "ma7", new BigDecimal("4"));
            assertEquals("LATEST_CLOSED_KLINE_MISSING", ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyMarketDataReadinessService.class), "entryMaMarketBlockReason",
                f.runtime, ReflectionTestUtils.invokeMethod(entryMa, "snapshot")));

            Instant expectedLatestClosedOpen = now.truncatedTo(java.time.temporal.ChronoUnit.MINUTES).minusSeconds(60L);
            ReflectionTestUtils.setField(market, "lastClosedKlineOpenTime", expectedLatestClosedOpen.minusSeconds(60L));
            assertEquals("LATEST_CLOSED_KLINE_STALE", ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyMarketDataReadinessService.class), "entryMaMarketBlockReason",
                f.runtime, ReflectionTestUtils.invokeMethod(entryMa, "snapshot")));

            ReflectionTestUtils.setField(market, "lastClosedKlineOpenTime", expectedLatestClosedOpen);
            ReflectionTestUtils.setField(entryMa, "eventTime", null);
            assertEquals("EVENT_TIME_MISSING", ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyMarketDataReadinessService.class), "entryMaMarketBlockReason",
                f.runtime, ReflectionTestUtils.invokeMethod(entryMa, "snapshot")));

            ReflectionTestUtils.setField(entryMa, "eventTime", now.minusSeconds(60L));
            assertEquals("STALE_EVENT", ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyMarketDataReadinessService.class), "entryMaMarketBlockReason",
                f.runtime, ReflectionTestUtils.invokeMethod(entryMa, "snapshot")));

            ReflectionTestUtils.setField(entryMa, "eventTime", Instant.now());
            ReflectionTestUtils.setField(entryMa, "receivedAt", Instant.now());
            assertNull(ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyMarketDataReadinessService.class), "entryMaMarketBlockReason",
                f.runtime, ReflectionTestUtils.invokeMethod(entryMa, "snapshot")));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void cleanupReturningFalseDoesNotEstablishEntryProtectionProof() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "plugin", new KlineSlopeRateStrategy());
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ReflectionTestUtils.setField(f.runtime, "positionFactsReady", true);
            var lease = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
            when(lease.requireCurrentEpoch(any(), any(), any(), any())).thenReturn(1L);
            when(f.protection.prepareEntryProtectionCleanup(3L, "BTCUSDT", true)).thenReturn(false);

            assertFalse((boolean) ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "entryProtectionReady", f.callbacks(), f.runtime));
            ((java.util.concurrent.Future<?>) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "entryProtectionCleanupTask")).get(3, java.util.concurrent.TimeUnit.SECONDS);

            assertFalse((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "entryProtectionCleanupReady"));
            assertFalse((boolean) ReflectionTestUtils.getField(((ActiveRuntime) f.runtime).protection, "entryProtectionCleanupRunning"));
            verify(f.protection).prepareEntryProtectionCleanup(3L, "BTCUSDT", true);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void cleanupCompletionRequiresAnExchangeEventStrictlyAfterItsProof() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "plugin", new KlineSlopeRateStrategy());
            ReflectionTestUtils.setField(f.runtime, "position", null);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).protection, "entryProtectionCleanupReady", true);
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).protection, "entryProtectionCleanupEpoch", 1L);
            var lease = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
            when(lease.requireCurrentEpoch(any(), any(), any(), any())).thenReturn(1L);
            Instant completed = Instant.now();
            ReflectionTestUtils.setField(((ActiveRuntime) f.runtime).protection, "entryProtectionCleanupConfirmedAt", completed);
            for (int delta : new int[] {-1, 0, 1}) {
                var context = new StrategyContext("BTCUSDT", null, null, new BigDecimal("100"), null, Instant.now(), false,
                    completed.plusMillis(delta), BigDecimal.ONE, BigDecimal.TEN);
                assertEquals(delta > 0, ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeProtectionService.class), "entryProtectionReadyForEvent", f.callbacks(), f.runtime, context));
            }
            verify(f.protection, never()).prepareEntryProtectionCleanup(any(), any(), anyBoolean());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.api.Test
    void disabledStrategySymbolBlocksEntryEvaluation() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "runtimeEnabled", false);
            ReflectionTestUtils.setField(f.runtime, "position", null);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);

            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE,
                Instant.now(), false, Instant.now(), BigDecimal.ZERO, BigDecimal.ZERO);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry", f.callbacks(), f.runtime, context, f.entryMaSnapshot(), null);

            verify(f.plugin, never()).evaluateEntry(any(), anyMap());
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            verify(execution, never()).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.api.Test
    void disabledStrategySymbolStillEvaluatesExitProtectionForExistingPosition() throws Exception {
        Fixture f = fixture();
        try {
            ReflectionTestUtils.setField(f.runtime, "runtimeEnabled", false);
            var context = new StrategyContext("BTCUSDT", "LONG", new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ONE,
                Instant.now(), false, Instant.now(), BigDecimal.ZERO, BigDecimal.ZERO);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionService.class), "evaluateExit", f.callbacks(), f.runtime, context);

            verify(f.plugin, times(1)).evaluateExit(any(), anyMap());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.api.Test
    void symbolRuntimeTogglePersistsStateUnderDistributedLock() throws Exception {
        Fixture f = fixture();
        try {
            var binding = (QuantStrategySymbol) ReflectionTestUtils.getField(f.runtime, "strategySymbol");
            binding.setId(10L);
            var mapper = f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper.class);
            var redisson = f.dependencies.get(org.redisson.api.RedissonClient.class);
            var lock = mock(org.redisson.api.RLock.class);
            when(redisson.getLock("quant:strategy-symbol-runtime:10")).thenReturn(lock);
            when(lock.isHeldByCurrentThread()).thenReturn(true);
            when(mapper.selectById(10L)).thenReturn(binding);
            when(mapper.updateById(binding)).thenReturn(1);

            f.service.setStrategySymbolRuntimeEnabled(10L, false);
            f.service.setStrategySymbolRuntimeEnabled(10L, false);

            assertEquals(Boolean.FALSE, binding.getRuntimeEnabled());
            assertEquals(false, ReflectionTestUtils.getField(f.runtime, "runtimeEnabled"));
            verify(lock, times(2)).lock();
            verify(lock, times(2)).unlock();
            verify(mapper, times(1)).updateById(binding);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void paperRecoveryUpdatesDoNotClearProtectionRecoverySource() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setId(77L);
            state.setProtectionRecoveryRequired(true);
            state.setProtectionUnsafeRecovery(true);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionService.class), "updateOtherRecoveryState", state, true, true);
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionService.class), "updateOtherRecoveryState", state, false, false);
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            assertFalse(state.getOtherRecoveryRequired());
            assertFalse(state.getOtherUnsafeRecovery());

            var stateService = (StrategyPositionStateService) f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            verify(stateService).updateOtherRecoveryState(77L, true, true);
            verify(stateService).updateOtherRecoveryState(77L, false, false);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void unverifiedPositionReconciliationPersistsUnsafeRecoveryGate() throws Exception {
        Fixture f = fixture();
        try {
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
            state.setId(78L);
            state.setStatus("OPEN");
            state.setPositionQty(new BigDecimal("0.4"));

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimePositionService.class), "updateOtherRecoveryState", state, true, true);

            assertTrue(state.getOtherRecoveryRequired());
            assertTrue(state.getOtherUnsafeRecovery());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            var stateService = (StrategyPositionStateService) f.dependencies.get(org.dromara.quant.runtime.service.StrategyPositionStateService.class);
            verify(stateService).updateOtherRecoveryState(78L, true, true);
        } finally {
            f.service.destroy();
        }
    }

    private void configureFlatLiveCloseRecovery(Fixture f, ExchangeGateway.OrderSnapshot active,
                                                    ExchangeGateway.OrderSnapshot terminal,
                                                    List<ExchangeGateway.TradeSnapshot> trades) throws Exception {
        Instant now = Instant.now();
        var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime, "state");
        state.setStatus("EXIT_PENDING");
        state.setPositionId(4L);
        state.setDirection("LONG");
        state.setPositionQty(BigDecimal.ONE);
        state.setInitialPositionQty(BigDecimal.ONE);
        state.setPendingAction("CLOSE");
        state.setPendingIdempotencyKey("STRATEGY:1:CLOSE:cycle-close");
        state.setPendingOrderId(55L);
        state.setPendingClientOrderId("close-client");
        state.setPendingOrderTime(now.minusSeconds(5).toEpochMilli());
        state.setOpenedAt(java.time.LocalDateTime.ofInstant(now.minusSeconds(60), java.time.ZoneId.of("Asia/Shanghai")));
        state.setRecoveryRequired(true);
        state.setUnsafeRecovery(true);
        ReflectionTestUtils.setField(f.runtime, "position", null);

        var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
        var gateway = (ExchangeGateway) f.dependencies.get(org.dromara.quant.exchange.ExchangeGateway.class);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(55L), eq("close-client"))).thenReturn(active, terminal);
        when(gateway.queryPositionMode(any())).thenReturn(new ExchangeGateway.PositionMode(false));
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenReturn(trades);
        var reconciliation = f.dependencies.get(org.dromara.quant.reconcile.TradingReconciliationService.class);
        when(reconciliation.refreshSymbolPosition(any(), eq("BTCUSDT"), any())).thenReturn(List.of());
        var positionMapper = f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(), "test"), QuantPosition.class);
        when(positionMapper.selectList(any())).thenReturn(List.of());
        when(f.protection.cancelActiveProtectionOrders(any(), eq(4L), anyBoolean())).thenReturn(true);
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
    }

    @Test
    void paperManualCloseSettlementFailureKeepsRecoveryGate() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = f.runtime;
            var credential = (QuantCredential) ReflectionTestUtils.getField(runtime, "credential");
            credential.setRunMode("PAPER");
            ReflectionTestUtils.setField(((ActiveRuntime) runtime).market, "latestTradePrice", new BigDecimal("110"));
            ReflectionTestUtils.setField(((ActiveRuntime) runtime).market, "latestTradeEventAt", Instant.now());

            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(runtime, "state");
            state.setStatus("EXIT_PENDING");
            state.setDirection("LONG");
            state.setPendingAction("MANUAL_CLOSE_RESERVED");
            state.setPendingIdempotencyKey("paper-manual-close-1");
            state.setOtherRecoveryRequired(false);
            state.setOtherUnsafeRecovery(false);
            state.setRecoveryRequired(false);
            state.setUnsafeRecovery(false);

            var reservation = new QuantExecutionRecord();
            reservation.setId(91L);
            reservation.setCredentialId(3L);
            reservation.setStrategyId(2L);
            reservation.setStrategyInstanceId(1L);
            reservation.setOperationType("CLOSE");
            reservation.setSymbol("BTCUSDT");
            reservation.setIdempotencyKey("paper-manual-close-1");
            reservation.setClientOrderId("paper-close-client");
            reservation.setPositionId(4L);
            reservation.setPositionCycleKey("cycle");
            reservation.setTargetQuantity(BigDecimal.ONE);
            reservation.setClaimToken("claim-1");
            reservation.setExecutionStatus("RESERVED");

            var execution = (org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability)
                f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            when(execution.closeReservedByRuntime(eq(reservation), eq("LONG"), eq("claim-1"), any(), any()))
                .thenReturn(new org.dromara.quant.execution.ExecutionResult(true, "FILLED", null, "paper-close-client"));

            var paper = (org.dromara.quant.paper.PaperTradingService)
                f.dependencies.get(org.dromara.quant.paper.PaperTradingService.class);
            when(paper.settlePaperExecution(eq(3L), eq("paper-manual-close-1"), eq(4L), eq(BigDecimal.ONE),
                eq(new BigDecimal("110")), any(org.dromara.quant.notification.PaperTradeNotificationContext.class)))
                .thenThrow(new IllegalStateException("模拟结算故障"));

            var latest = new QuantExecutionRecord();
            latest.setId(91L);
            latest.setExecutionStatus("CONFIRMED");
            var records = (org.dromara.quant.execution.ExecutionRecordService)
                f.dependencies.get(org.dromara.quant.execution.ExecutionRecordService.class);
            when(records.findById(91L)).thenReturn(latest);

            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionService.class), "executeReservedManualClose", f.callbacks(), runtime, reservation, "claim-1");

            assertEquals("EXIT_PENDING", state.getStatus());
            assertEquals("MANUAL_CLOSE", state.getPendingAction());
            assertEquals("paper-manual-close-1", state.getPendingIdempotencyKey());
            assertTrue(state.getOtherRecoveryRequired());
            assertTrue(state.getOtherUnsafeRecovery());
            assertTrue(state.getRecoveryRequired());
            assertTrue(state.getUnsafeRecovery());
            verify(paper).settlePaperExecution(eq(3L), eq("paper-manual-close-1"), eq(4L), eq(BigDecimal.ONE),
                eq(new BigDecimal("110")), any(org.dromara.quant.notification.PaperTradeNotificationContext.class));
            verify(execution).closeReservedByRuntime(eq(reservation), eq("LONG"), eq("claim-1"), any(), eq(new BigDecimal("110")));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void pendingOrderFactsClassifyStatusesAndRequireExactIdentity() {
        var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "client-55", "BUY", "LIMIT", "NEW",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, Instant.now());

        assertTrue(StrategyPendingOrderFacts.isActiveOrder("new"));
        assertTrue(StrategyPendingOrderFacts.isActiveOrder("PARTIALLY_FILLED"));
        assertFalse(StrategyPendingOrderFacts.isActiveOrder("UNKNOWN"));
        assertTrue(StrategyPendingOrderFacts.isTerminalOrder("filled"));
        assertTrue(StrategyPendingOrderFacts.isTerminalOrder("CANCELED"));
        assertFalse(StrategyPendingOrderFacts.isTerminalOrder("UNKNOWN"));
        assertTrue(StrategyPendingOrderFacts.hasExactOrderIdentity(order, "btcusdt", 55L, "client-55"));
        assertFalse(StrategyPendingOrderFacts.hasExactOrderIdentity(order, "BTCUSDT", 56L, "client-55"));
        assertFalse(StrategyPendingOrderFacts.hasExactOrderIdentity(order, "BTCUSDT", 55L, "other-client"));
    }

    @Test
    void pendingOrderFactsOnlyTreatCompleteZeroPositionSnapshotAsFlat() {
        var flat = new ExchangeGateway.PositionSnapshot("BTCUSDT", "BOTH", BigDecimal.ZERO, BigDecimal.ZERO, null, null, null, null, null, null, null);
        var open = new ExchangeGateway.PositionSnapshot("BTCUSDT", "BOTH", BigDecimal.ONE, BigDecimal.ZERO, null, null, null, null, null, null, null);

        assertTrue(StrategyPendingOrderFacts.isVerifiedFlatSnapshot(List.of(flat), "BTCUSDT"));
        assertFalse(StrategyPendingOrderFacts.isVerifiedFlatSnapshot(List.of(open), "BTCUSDT"));
        assertFalse(StrategyPendingOrderFacts.isVerifiedFlatSnapshot(null, "BTCUSDT"));
    }

    @Test
    void pendingOrderFactsMatchConfirmedOpenOrderSideAndIdentity() {
        var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 88L, "open-client", "BUY", "LIMIT", "FILLED",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, Instant.now());

        assertTrue(StrategyPendingOrderFacts.matchesConfirmedOpenOrder(order, "btcusdt", "LONG", 88L, "open-client"));
        assertFalse(StrategyPendingOrderFacts.matchesConfirmedOpenOrder(order, "BTCUSDT", "SHORT", 88L, "open-client"));
        assertFalse(StrategyPendingOrderFacts.matchesConfirmedOpenOrder(order, "BTCUSDT", "LONG", 89L, "open-client"));
    }

    @Test
    void pendingExecutionSnapshotCapturesOnlyPendingIdentityFields() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setPendingAction("CLOSE");
        state.setPendingIdempotencyKey("close-key");
        state.setPendingOrderId(55L);
        state.setPendingClientOrderId("client-55");
        state.setPendingOrderTime(123456L);
        state.setStatus("CLOSING");
        state.setPositionQty(new BigDecimal("2.5"));
        state.setPendingNotFoundConfirmations(3);

        PendingExecutionSnapshot snapshot = PendingExecutionSnapshot.from(state);

        assertEquals("CLOSE", snapshot.pendingAction());
        assertEquals("close-key", snapshot.pendingIdempotencyKey());
        assertEquals(55L, snapshot.pendingOrderId());
        assertEquals("client-55", snapshot.pendingClientOrderId());
        assertEquals(123456L, snapshot.pendingOrderTime());
        assertEquals("CLOSING", snapshot.status());
        assertEquals(new BigDecimal("2.5"), snapshot.positionQty());
        assertEquals(3, snapshot.pendingNotFoundConfirmations());
    }

    @Test
    void pendingOrderFactsClassifyAllKnownOrderStatesAndUnknown() {
        assertEquals(StrategyPendingOrderFacts.OrderStatus.ACTIVE, StrategyPendingOrderFacts.classifyOrderStatus("NEW"));
        assertEquals(StrategyPendingOrderFacts.OrderStatus.ACTIVE, StrategyPendingOrderFacts.classifyOrderStatus("partially_filled"));
        assertEquals(StrategyPendingOrderFacts.OrderStatus.FILLED, StrategyPendingOrderFacts.classifyOrderStatus("filled"));
        assertEquals(StrategyPendingOrderFacts.OrderStatus.TERMINAL, StrategyPendingOrderFacts.classifyOrderStatus("EXPIRED"));
        assertEquals(StrategyPendingOrderFacts.OrderStatus.TERMINAL, StrategyPendingOrderFacts.classifyOrderStatus("REJECTED"));
        assertEquals(StrategyPendingOrderFacts.OrderStatus.UNKNOWN, StrategyPendingOrderFacts.classifyOrderStatus("PENDING_NEW"));
        assertEquals(StrategyPendingOrderFacts.OrderStatus.UNKNOWN, StrategyPendingOrderFacts.classifyOrderStatus(null));
    }


    @Test
    void pendingOrderFactsCalculateCloseFillQuantitiesWithoutAcceptingUnexplainedGrowth() {
        var partial = StrategyPendingOrderFacts.calculateCloseFillQuantities(
            new BigDecimal("10"), new BigDecimal("4"), new BigDecimal("5"));
        assertEquals(new BigDecimal("6"), partial.expectedRemaining());
        assertEquals(new BigDecimal("5"), partial.actualRemaining());
        assertEquals(BigDecimal.ONE, partial.additionalProtectedClose());

        var zeroFill = StrategyPendingOrderFacts.calculateCloseFillQuantities(
            new BigDecimal("10"), BigDecimal.ZERO, new BigDecimal("10"));
        assertEquals(BigDecimal.ZERO, zeroFill.additionalProtectedClose());

        assertNull(StrategyPendingOrderFacts.calculateCloseFillQuantities(
            new BigDecimal("10"), new BigDecimal("11"), BigDecimal.ZERO));
        assertNull(StrategyPendingOrderFacts.calculateCloseFillQuantities(
            new BigDecimal("10"), new BigDecimal("4"), new BigDecimal("7")));
        assertNull(StrategyPendingOrderFacts.calculateCloseFillQuantities(
            null, BigDecimal.ZERO, BigDecimal.ZERO));
    }

    @Test
    void pendingOrderFactsRequireExactIdentityAndMatchingPositionForConfirmedOpenFill() {
        var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 12L, "client-12", "BUY", "MARKET",
            "FILLED", BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("0.8"), Instant.EPOCH,
            new BigDecimal("100"), "LONG", false);
        assertTrue(StrategyPendingOrderFacts.isConfirmedOpenFill(order, "BTCUSDT", "LONG",
            12L, "client-12", "LONG", new BigDecimal("0.8")));
        assertFalse(StrategyPendingOrderFacts.isConfirmedOpenFill(order, "BTCUSDT", "LONG",
            13L, "client-12", "LONG", new BigDecimal("0.8")));
        assertFalse(StrategyPendingOrderFacts.isConfirmedOpenFill(order, "BTCUSDT", "SHORT",
            12L, "client-12", "LONG", new BigDecimal("0.8")));
        assertFalse(StrategyPendingOrderFacts.isConfirmedOpenFill(order, "BTCUSDT", "LONG",
            12L, "client-12", "LONG", BigDecimal.ONE));
        var noFill = new ExchangeGateway.OrderSnapshot("BTCUSDT", 12L, "client-12", "BUY", "MARKET",
            "FILLED", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, Instant.EPOCH,
            BigDecimal.ZERO, "LONG", false);
        assertFalse(StrategyPendingOrderFacts.isConfirmedOpenFill(noFill, "BTCUSDT", "LONG",
            12L, "client-12", "LONG", BigDecimal.ZERO));
    }

    @Test
    void pendingOrderFactsRequireConfirmedCloseIdentityAndFlatnessFacts() {
        var valid = StrategyPendingOrderFacts.calculateConfirmedCloseFillQuantities(
            new BigDecimal("10"), new BigDecimal("4"), new BigDecimal("6"), "LONG", "LONG", false);
        assertEquals(new BigDecimal("6"), valid.expectedRemaining());
        assertNull(StrategyPendingOrderFacts.calculateConfirmedCloseFillQuantities(
            new BigDecimal("10"), BigDecimal.ZERO, new BigDecimal("10"), "LONG", "LONG", false));
        assertNull(StrategyPendingOrderFacts.calculateConfirmedCloseFillQuantities(
            new BigDecimal("10"), new BigDecimal("4"), new BigDecimal("6"), "LONG", "SHORT", false));
        assertNull(StrategyPendingOrderFacts.calculateConfirmedCloseFillQuantities(
            new BigDecimal("10"), new BigDecimal("4"), new BigDecimal("6"), "LONG", null, false));
        assertNotNull(StrategyPendingOrderFacts.calculateConfirmedCloseFillQuantities(
            new BigDecimal("10"), new BigDecimal("10"), BigDecimal.ZERO, "LONG", null, true));
    }
    private static org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot() {
        return new org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.LeaseSnapshot(
            1L, System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1));
    }

    @Test
    void realtimeCrossoverOpensOnPaperTradeAndExitsOnlyOnConfirmedCandle() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            var plugin = new MaCrossStepStrategy();
            ReflectionTestUtils.setField(runtime, "plugin", plugin);
            runtime.credential.setRunMode("PAPER");
            runtime.strategySymbol.setIntervalCode("15m");
            runtime.strategySymbol.setOpenRatio(new BigDecimal("0.1"));
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", true);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", true);
            QuantPosition fill = runtime.position;
            runtime.position = null;
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            Instant open = Instant.now().minusSeconds(60);
            BigDecimal base = new BigDecimal("100");
            ReflectionTestUtils.setField(runtime.market, "crossover", plugin.newWindow("15m"));
            for (int i = 63; i >= 0; i--) {
                Instant time = open.minusSeconds(i * 900L);
                runtime.updateKline(new ExchangeGateway.Kline(time, time.plusMillis(899999), base, base, base, base, BigDecimal.ONE, i > 0), time);
            }
            ReflectionTestUtils.setField(runtime.protection, "entryProtectionCleanupReady", true);
            ReflectionTestUtils.setField(runtime.protection, "entryProtectionCleanupEpoch", 1L);
            ReflectionTestUtils.setField(runtime.protection, "entryProtectionCleanupConfirmedAt", open);
            var paper = f.dependencies.get(org.dromara.quant.paper.PaperTradingService.class);
            when(paper.availableBalance(3L)).thenReturn(new BigDecimal("101"));
            when(f.protection.ensureMarginHardStop(any(), any(), any(), eq(false)))
                .thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());
            fill.setEntryPrice(new BigDecimal("101"));
            fill.setMargin(new BigDecimal("10.1"));
            fill.setMarkPrice(fill.getEntryPrice());
            when(paper.recordOpenFill(eq(3L), any(), eq("BTCUSDT"), eq("LONG"), any(), any(), eq(10), any())).thenReturn(fill);
            var guard = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class);
            when(guard.tryClaim(1L, 3L, "BTCUSDT", open)).thenReturn(true);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            when(execution.openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any()))
                .thenReturn(new org.dromara.quant.execution.ExecutionResult(true, "FILLED", 55L, "paper-entry"));
            var decisions = f.dependencies.get(StrategyRuntimeDecisionService.class);
            decisions.onMarketEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "15m", base, null,
                Instant.now(), 1L, Instant.now(), false));
            assertNull(runtime.position);
            decisions.onMarketEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "15m", fill.getEntryPrice(), null,
                Instant.now(), 2L, Instant.now(), false));
            assertSame(fill, runtime.position);
            assertEquals("OPEN", runtime.state.getStatus());
            assertEquals(0, new BigDecimal("0.05").compareTo(runtime.state.getFrozenStopLossRatio()));
            assertEquals(0, new BigDecimal("0.5").compareTo(runtime.state.getFirstTakeProfitTargetQty()));
            var down = new BigDecimal("99.99");
            when(execution.closeByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new org.dromara.quant.execution.ExecutionResult(true, "FILLED", 56L, "paper-exit"));
            when(paper.settlePaperExecution(any(), any(), any(), any(), any(), any())).thenReturn(
                new org.dromara.quant.paper.PaperTradingService.PaperCloseSettlement(null, fill.getMargin(), down.subtract(fill.getEntryPrice()),
                    BigDecimal.ONE, down, Instant.now()));
            for (boolean closed : List.of(false, true)) {
                var bar = new ExchangeGateway.Kline(open, open.plusMillis(899999), base, fill.getEntryPrice(), down, down, BigDecimal.ONE, closed);
                decisions.onMarketEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "15m", null, bar, Instant.now()));
                if (!closed) {
                    assertNull(runtime.exitTask());
                }
            }
            assertNotNull(runtime.exitTask());
            runtime.exitTask().get(15, java.util.concurrent.TimeUnit.SECONDS);
            verify(execution).closeByRuntime(eq(3L), eq(2L), eq(1L), eq("BTCUSDT"), eq("SELL"), eq("LONG"),
                argThat(q -> BigDecimal.ONE.compareTo(q) == 0), any(), any(), any(), eq(4L));
            assertNull(runtime.position);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void crossoverSmallPositionKeepsHardStopAndLadderWhenHalfCannotBeTraded() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            var plugin = new MaCrossStepStrategy();
            ReflectionTestUtils.setField(runtime, "plugin", plugin);
            ReflectionTestUtils.setField(runtime.market, "crossover", plugin.newWindow("15m"));
            runtime.protectionRule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"),
                new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ONE, "TRADING");
            runtime.position.setQuantity(new BigDecimal("0.001"));
            runtime.state.setInitialPositionQty(runtime.position.getQuantity());
            runtime.state.setFrozenStopLossRatio(new BigDecimal("0.05"));
            runtime.state.setStrategyParamsSnapshot(StrategyRuntimeContextService.writeParams(plugin.snapshotPositionParams(Map.of())));
            var protection = f.dependencies.get(StrategyRuntimeProtectionService.class);
            protection.freezeFilledProtection(runtime);
            assertEquals(BigDecimal.ZERO, runtime.state.getFirstTakeProfitTargetQty());
            var contexts = f.dependencies.get(StrategyRuntimeContextService.class);
            runtime.market.recordMarkEvent(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", new BigDecimal("99"), null, Instant.now()));
            assertEquals("HARD_STOP_LOSS", protection.protectionExits(runtime, contexts.recoveryContext(runtime)).getFirst().type());
            runtime.market.recordMarkEvent(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", new BigDecimal("101.5"), null, Instant.now()));
            assertTrue(protection.protectionExits(runtime, contexts.recoveryContext(runtime)).isEmpty());
            runtime.state.setHighestStep(1);
            runtime.market.recordMarkEvent(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", new BigDecimal("100"), null, Instant.now()));
            assertEquals("STEP_TRAILING_TAKE_PROFIT", protection.protectionExits(runtime, contexts.recoveryContext(runtime)).getFirst().type());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void realSingleAdmissionDoesNotHoldMarketMonitorDuringSlowOrderQuery() throws Exception {
        Fixture f = fixture();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        try {
            ActiveRuntime runtime = crossoverRuntime(f);
            runtime.position = null;
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            runtime.strategySymbol.setId(10L);
            runtime.strategySymbol.setOpenRatio(new BigDecimal("0.1"));
            Instant now = Instant.now();
            runtime.updateKline(new ExchangeGateway.Kline(now.minusSeconds(1), now.plusSeconds(899), BigDecimal.valueOf(100),
                BigDecimal.valueOf(100), BigDecimal.valueOf(100), BigDecimal.valueOf(100), BigDecimal.ONE, false), now);
            seedCrossoverCandidate(runtime);
            var gateway = f.dependencies.get(ExchangeGateway.class);
            when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenAnswer(call -> {
                entered.countDown();
                release.await(2, java.util.concurrent.TimeUnit.SECONDS);
                return null; // a missing exchange proof must block
            });
            var lock = mock(org.redisson.api.RLock.class);
            when(f.dependencies.get(org.redisson.api.RedissonClient.class).getLock(anyString())).thenReturn(lock);
            when(lock.tryLock()).thenReturn(true);
            when(lock.isHeldByCurrentThread()).thenReturn(true);
            var event = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "15m", new BigDecimal("100"), null, now);
            var context = f.dependencies.get(StrategyRuntimeContextService.class).buildContext(runtime, event.price(), event);
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeDecisionService.class), "evaluateEntry",
                f.callbacks(), runtime, context, runtime.entryMa.snapshot(), null, new EntrySignal(EntrySignal.Direction.LONG, "test cross"));
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            var monitor = new java.util.concurrent.CountDownLatch(1);
            Thread.ofVirtual().start(() -> { synchronized(runtime) { monitor.countDown(); } });
            assertTrue(monitor.await(500, java.util.concurrent.TimeUnit.MILLISECONDS));
            release.countDown();
            runtime.entryTask().get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(runtime.isEntryEvaluating());
            verify(f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class), never())
                .openGuardedByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any());
        } finally {
            release.countDown();
            f.service.destroy();
        }
    }

    @Test
    void deferredSingleOpenKeepsMonitorFreeAndUsesPendingRecovery() throws Exception {
        Fixture f = fixture();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        try {
            ActiveRuntime runtime = crossoverRuntime(f);
            runtime.position = null;
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            Instant now = Instant.now();
            runtime.updateKline(new ExchangeGateway.Kline(now.minusSeconds(1), now.plusSeconds(899), BigDecimal.valueOf(100),
                BigDecimal.valueOf(100), BigDecimal.valueOf(100), BigDecimal.valueOf(100), BigDecimal.ONE, false), now);
            var context = f.dependencies.get(StrategyRuntimeContextService.class).buildContext(runtime, BigDecimal.valueOf(100),
                new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "15m", BigDecimal.valueOf(100), null, now));
            seedCrossoverCandidate(runtime);
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            when(execution.openGuardedByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> { entered.countDown(); release.await(3, java.util.concurrent.TimeUnit.SECONDS);
                    return new org.dromara.quant.execution.ExecutionResult(true, "NEW", 44L, "actual-client"); });
            Runnable work;
            synchronized (runtime) {
                work = f.dependencies.get(StrategyRuntimeExecutionService.class).prepareDeferredSingleOpen(f.callbacks(), runtime, context,
                    new EntrySignal(EntrySignal.Direction.LONG, "test"), BigDecimal.ONE, BigDecimal.TEN, 10);
            }
            var thread = Thread.ofVirtual().start(work);
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            var monitor = new java.util.concurrent.CountDownLatch(1);
            Thread.ofVirtual().start(() -> { synchronized(runtime) { monitor.countDown(); } });
            assertTrue(monitor.await(500, java.util.concurrent.TimeUnit.MILLISECONDS));
            assertEquals("OPEN", runtime.state.getPendingAction());
            release.countDown();thread.join(3000);
            assertFalse(thread.isAlive());
            assertEquals(44L, runtime.state.getPendingOrderId());
            assertEquals("actual-client", runtime.state.getPendingClientOrderId());
            assertTrue(runtime.isReconciliationRequested());
            assertNull(runtime.position);
        } finally {
            release.countDown();
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"104,true", "98,false", "100,false"})
    void levelAdmissionRefreshesQuantityAfterAccountPreparationButStillRequiresSameDirection(String refreshedPrice,
            boolean approved) throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            ReflectionTestUtils.setField(runtime, "plugin", new KlineSlopeRateStrategy());
            ReflectionTestUtils.setField(runtime, "params", Map.of("entryMaDirectionFilterEnabled", false));
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", true);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", true);
            runtime.position = null;
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            runtime.strategySymbol.setId(10L);
            runtime.strategySymbol.setOpenRatio(new BigDecimal("0.1"));
            runtime.protectionRule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"),
                new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ONE, "TRADING");
            Instant now = Instant.now(), start = now.minusSeconds(1);
            BigDecimal base = BigDecimal.valueOf(100);
            runtime.updateKline(new ExchangeGateway.Kline(start.minusSeconds(60), start.minusMillis(1),
                base, base, base, base, BigDecimal.ONE, true), now);
            runtime.updateKline(new ExchangeGateway.Kline(start, start.plusMillis(59999),
                base, base, base, base, BigDecimal.ONE, false), now);
            ReflectionTestUtils.setField(runtime.protection, "entryProtectionCleanupReady", true);
            ReflectionTestUtils.setField(runtime.protection, "entryProtectionCleanupEpoch", 1L);
            ReflectionTestUtils.setField(runtime.protection, "entryProtectionCleanupProofGeneration", runtime.protection.cleanupGeneration());
            ReflectionTestUtils.setField(runtime.protection, "entryProtectionCleanupConfirmedAt", start);

            var initial = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.valueOf(102), null, now);
            ReflectionTestUtils.setField(runtime.decision, "latestDecisionMarketEvent", initial);
            var latest = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.MarketEvent>();
            var capacity = f.dependencies.get(org.dromara.quant.risk.OpenCapacityService.class);
            when(capacity.availableBalance(any(), any())).thenAnswer(call -> {
                var quote = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", new BigDecimal(refreshedPrice), null, Instant.now());
                latest.set(quote);
                ReflectionTestUtils.setField(runtime.decision, "latestDecisionMarketEvent", quote);
                return new BigDecimal("1040");
            });
            // Make the existing retry capacity check execute, using the refreshed price/quantity.
            runtime.entryRetryGate.failed(0L, true);
            var lock = mock(org.redisson.api.RLock.class);
            when(f.dependencies.get(org.redisson.api.RedissonClient.class).getLock(anyString())).thenReturn(lock);
            when(lock.tryLock()).thenReturn(true);
            when(lock.isHeldByCurrentThread()).thenReturn(true);
            when(f.dependencies.get(org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper.class).selectById(10L))
                .thenReturn(runtime.strategySymbol);
            var guard = f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class);
            when(guard.tryClaim(any(), any(), any(), any())).thenReturn(true);
            var decision = f.dependencies.get(StrategyRuntimeDecisionService.class);
            var coordinator = mock(StrategyRuntimeExecutionService.class);
            ReflectionTestUtils.setField(decision, "executionServiceCoordinator", coordinator);
            var context = f.dependencies.get(StrategyRuntimeContextService.class).buildContext(runtime, initial.price(), initial);
            ReflectionTestUtils.invokeMethod(decision, "evaluateEntry", f.callbacks(), runtime, context, runtime.entryMa.snapshot(), null);
            runtime.entryTask().get(3, java.util.concurrent.TimeUnit.SECONDS);

            assertNotNull(latest.get(), "Account preparation must actually run");
            assertFalse(runtime.isEntryEvaluating());
            if (approved) {
                verify(guard).tryClaim(eq(1L), eq(3L), eq("BTCUSDT"), eq(start));
                verify(coordinator).prepareDeferredSingleOpen(any(), same(runtime),
                    argThat(c -> c.currentPrice().compareTo(new BigDecimal("104")) == 0 && c.eventTime().equals(latest.get().eventTime())),
                    argThat(signal -> signal.direction() == EntrySignal.Direction.LONG),
                    argThat(q -> q.compareTo(BigDecimal.TEN) == 0),
                    argThat(m -> m.compareTo(new BigDecimal("104")) == 0), eq(10), any());
                verify(f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class))
                    .requireOpenCapacityForRuntime(eq(3L), eq(2L), eq(1L), eq("BTCUSDT"), eq("BUY"),
                        argThat(q -> q.compareTo(BigDecimal.TEN) == 0), eq(new BigDecimal("104")), eq(10),
                        any(), eq("LIVE"), nullable(org.dromara.quant.market.AccountBalanceSnapshot.class));
            } else {
                verify(guard, never()).tryClaim(any(), any(), any(), any());
                verifyNoInteractions(coordinator);
            }
        } finally { f.service.destroy(); }
    }

    @Test
    void levelDispatchRechecksLatestPriceDirectionAndMaInsteadOfOriginalSignal() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            ReflectionTestUtils.setField(runtime, "plugin", new KlineSlopeRateStrategy());
            ReflectionTestUtils.setField(runtime, "params", Map.of("entryMaDirectionFilterEnabled", true));
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", true);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", true);
            runtime.position = null;
            Instant now = Instant.now();
            Instant start = now.minusSeconds(1);
            BigDecimal base = BigDecimal.valueOf(100);
            runtime.updateKline(new ExchangeGateway.Kline(start.minusSeconds(60), start.minusMillis(1),
                base, base, base, base, BigDecimal.ONE, true), now);
            runtime.updateKline(new ExchangeGateway.Kline(start, start.plusMillis(59999),
                base, base, base, base, BigDecimal.ONE, false), now);
            Instant minute = now.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
            for (int i = 7; i >= 1; i--) {
                Instant open = minute.minusSeconds(i * 60L);
                var bar = new ExchangeGateway.Kline(open, open.plusMillis(59999), base, base, base, base, BigDecimal.ONE, true);
                runtime.entryMa.update(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", base, bar,
                    open.plusMillis(59999), null, now, true));
            }
            runtime.entryMa.setHistoryReady(true);
            runtime.entryMa.update(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", base, null, now)
                .withOneMinuteMa(BigDecimal.valueOf(101), base, "UP", true));
            var event = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.valueOf(102), null, now);
            ReflectionTestUtils.setField(runtime.decision, "latestDecisionMarketEvent", event);
            var context = f.dependencies.get(StrategyRuntimeContextService.class).buildContext(runtime, event.price(), event);
            var decisions = f.dependencies.get(StrategyRuntimeDecisionService.class);
            BigDecimal notional = BigDecimal.valueOf(1020), quantity = BigDecimal.TEN;
            StrategyContext approved = ReflectionTestUtils.invokeMethod(decisions, "validLevelDispatchContext", runtime,
                context, EntrySignal.Direction.LONG, notional, quantity);
            assertNotNull(approved);
            ReflectionTestUtils.setField(runtime.decision, "latestDecisionPriceEvent", event);
            ReflectionTestUtils.setField(runtime.decision, "latestDecisionPriceKlineOpen", runtime.market.currentKlineOpen());
            // Binance KLINE has null MarketEvent.price. A newer same-candle structure frame cannot
            // cancel or re-date the valid TRADE, even when its candle close differs.
            var structural = new ExchangeGateway.Kline(start, start.plusMillis(59999), base, base, base,
                BigDecimal.valueOf(100), BigDecimal.ONE, false);
            decisions.onMarketEvent(f.callbacks(), runtime,
                new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null, structural, Instant.now()));
            StrategyContext preserved = ReflectionTestUtils.invokeMethod(decisions, "validLevelDispatchContext", runtime,
                context, EntrySignal.Direction.LONG, notional, quantity);
            assertNotNull(preserved);
            assertEquals(event.eventTime(), preserved.eventTime());
            assertEquals(event.price(), preserved.currentPrice());
            // Newer MA reverses while the original price is still fresh.
            runtime.entryMa.update(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", base, null, Instant.now())
                .withOneMinuteMa(BigDecimal.valueOf(99), base, "DOWN", true));
            assertNull(ReflectionTestUtils.invokeMethod(decisions, "validLevelDispatchContext", runtime,
                context, EntrySignal.Direction.LONG, notional, quantity));
            runtime.entryMa.update(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", base, null, Instant.now())
                .withOneMinuteMa(BigDecimal.valueOf(101), base, "UP", true));
            for (BigDecimal next : List.of(BigDecimal.valueOf(101), BigDecimal.valueOf(98), BigDecimal.valueOf(103))) {
                var latest = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", next, null, Instant.now());
                ReflectionTestUtils.setField(runtime.decision, "latestDecisionMarketEvent", latest);
                assertNull(ReflectionTestUtils.invokeMethod(decisions, "validLevelDispatchContext", runtime,
                    context, EntrySignal.Direction.LONG, notional, quantity));
            }
            runtime.updateKline(new ExchangeGateway.Kline(start.plusSeconds(60), start.plusMillis(119999),
                base, base, base, base, BigDecimal.ONE, false), now);
            assertNull(ReflectionTestUtils.invokeMethod(decisions, "validLevelDispatchContext", runtime,
                context, EntrySignal.Direction.LONG, notional, quantity));
        } finally { f.service.destroy(); }
    }

    @Test
    void maRecoveryReevaluatesAcceptedTradeWithoutReplayingItsSequence() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            ReflectionTestUtils.setField(runtime, "plugin", new KlineSlopeRateStrategy());
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", true);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", true);
            ReflectionTestUtils.setField(runtime.decision, "entryMaEnabled", true);
            runtime.position = null;
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            Instant now = Instant.now(), start = now.minusSeconds(1);
            BigDecimal base = BigDecimal.valueOf(100);
            runtime.updateKline(new ExchangeGateway.Kline(start.minusSeconds(60), start.minusMillis(1),
                base, base, base, base, BigDecimal.ONE, true), now);
            runtime.updateKline(new ExchangeGateway.Kline(start, start.plusMillis(59999),
                base, base, base, base, BigDecimal.ONE, false), now);
            var trade = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.valueOf(102),
                null, now, 123L, now, false);
            assertTrue(runtime.market.recordTrade(trade.price(), trade.eventTime(), trade.sequenceId()));
            ReflectionTestUtils.setField(runtime.decision, "latestDecisionMarketEvent", trade);
            ReflectionTestUtils.setField(runtime.decision, "latestDecisionPriceEvent", trade);
            ReflectionTestUtils.setField(runtime.decision, "latestDecisionPriceKlineOpen", runtime.market.currentKlineOpen());
            ReflectionTestUtils.setField(runtime.decision, "latestMaBlockedEntryEvent", trade);
            f.dependencies.get(StrategyRuntimeDecisionService.class).scheduleEntryMaRecoveryEvaluation(f.callbacks(), runtime);
            verify(f.dependencies.get(StrategySlopeTelemetryHub.class), timeout(2000)).publish(any());
            assertEquals(trade.eventTime(), runtime.market.latestTradeEventAt());
            verify(f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class), never())
                .openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
        } finally { f.service.destroy(); }
    }

    @Test
    void staleTradeCannotBeRedatedByNullPriceKlineButFreshCandleCloseIsItsOwnEvidence() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            ReflectionTestUtils.setField(runtime, "plugin", new KlineSlopeRateStrategy());
            ReflectionTestUtils.setField(runtime, "params", Map.of("entryMaDirectionFilterEnabled", false));
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", true);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", true);
            runtime.position = null;
            Instant now = Instant.now();
            Instant start = now.minusSeconds(35);
            BigDecimal base = BigDecimal.valueOf(100);
            runtime.updateKline(new ExchangeGateway.Kline(start.minusSeconds(60), start.minusMillis(1),
                base, base, base, base, BigDecimal.ONE, true), now);
            runtime.updateKline(new ExchangeGateway.Kline(start, start.plusMillis(59999),
                base, base, base, base, BigDecimal.ONE, false), now);
            var original = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m",
                BigDecimal.valueOf(102), null, now.minusSeconds(20), 1L, now.minusSeconds(20), false);
            ReflectionTestUtils.setField(runtime.decision, "latestDecisionPriceEvent", original);
            ReflectionTestUtils.setField(runtime.decision, "latestDecisionPriceKlineOpen", runtime.market.currentKlineOpen());
            var context = f.dependencies.get(StrategyRuntimeContextService.class).buildContext(runtime, original.price(), original);
            var ds = f.dependencies.get(StrategyRuntimeDecisionService.class);
            var low = new ExchangeGateway.Kline(start, start.plusMillis(59999), base, base, base, base, BigDecimal.ONE, false);
            ReflectionTestUtils.setField(runtime.decision, "latestDecisionMarketEvent",
                new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null, low, now));
            assertNull(ReflectionTestUtils.invokeMethod(ds, "validLevelDispatchContext", runtime, context,
                EntrySignal.Direction.LONG, BigDecimal.valueOf(1020), BigDecimal.TEN));
            var high = new ExchangeGateway.Kline(start, start.plusMillis(59999), base, base, base, BigDecimal.valueOf(102), BigDecimal.ONE, false);
            var liveCandle = new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null, high, Instant.now());
            ReflectionTestUtils.setField(runtime.decision, "latestDecisionMarketEvent", liveCandle);
            StrategyContext eligible = ReflectionTestUtils.invokeMethod(ds, "validLevelDispatchContext", runtime, context,
                EntrySignal.Direction.LONG, BigDecimal.valueOf(1020), BigDecimal.TEN);
            assertNotNull(eligible);
            assertEquals(liveCandle.eventTime(), eligible.eventTime());
            assertEquals(BigDecimal.valueOf(102), eligible.currentPrice());
        } finally { f.service.destroy(); }
    }

    @Test
    void deferredLevelDispatchUsesFinalValidatedQuoteOrDoesNotSend() throws Exception {
        for (boolean stillApproved : List.of(false, true)) {
            Fixture f = fixture();
            try {
                ActiveRuntime runtime = (ActiveRuntime) f.runtime;
                ReflectionTestUtils.setField(runtime, "plugin", new KlineSlopeRateStrategy());
                ReflectionTestUtils.setField(runtime.decision, "marketHealthy", true);
                ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", true);
                runtime.position = null;
                runtime.state.setStatus("CLOSED");
                runtime.state.setPositionQty(BigDecimal.ZERO);
                Instant now = Instant.now();
                var price = BigDecimal.valueOf(102);
                runtime.updateKline(new ExchangeGateway.Kline(now.minusSeconds(1), now.plusSeconds(58),
                    price, price, price, price, BigDecimal.ONE, false), now);
                var contexts = f.dependencies.get(StrategyRuntimeContextService.class);
                var initial = contexts.buildContext(runtime, price,
                    new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", price, null, now));
                var latestPrice = BigDecimal.valueOf(103);
                var latest = contexts.buildContext(runtime, latestPrice,
                    new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", latestPrice, null, Instant.now()));
                var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
                when(execution.openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any()))
                    .thenReturn(new org.dromara.quant.execution.ExecutionResult(true, "NEW", 45L, "final"));
                Runnable work;
                synchronized (runtime) {
                    work = f.dependencies.get(StrategyRuntimeExecutionService.class).prepareDeferredSingleOpen(f.callbacks(), runtime,
                        initial, new EntrySignal(EntrySignal.Direction.LONG, "test"), BigDecimal.ONE, BigDecimal.TEN, 10,
                        () -> stillApproved ? latest : null);
                }
                work.run();
                if (stillApproved) {
                    verify(execution).openByRuntime(any(), any(), any(), any(), any(), any(), eq(BigDecimal.ONE),
                        eq(latestPrice), anyInt(), any(), any(), eq(latest.eventTime()), any());
                } else {
                    verify(execution, never()).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(),
                        any(), any(), any(), any());
                    verify(f.dependencies.get(StrategyPositionStateService.class)).markClosedClearingOtherRecovery(runtime.state);
                }
            } finally { f.service.destroy(); }
        }
    }

    @Test
    void marketTradePriceCannotRegressAcrossTimeOrSequence() {
        var market = new MarketRuntime();
        Instant at = Instant.now();
        assertTrue(market.recordTrade(BigDecimal.valueOf(100), at, 10L));
        assertFalse(market.recordTrade(BigDecimal.valueOf(99), at.minusMillis(1), 11L));
        assertFalse(market.recordTrade(BigDecimal.valueOf(99), at, 9L));
        assertFalse(market.recordTrade(BigDecimal.valueOf(99), at, 10L));
        assertEquals(BigDecimal.valueOf(100), market.latestTradePrice());
        assertTrue(market.recordTrade(BigDecimal.valueOf(101), at, 11L));
        assertEquals(BigDecimal.valueOf(101), market.latestTradePrice());
    }

    @Test
    void lateOrReplayedPreEntryTradeCannotChangePositionExtrema() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            ReflectionTestUtils.setField(runtime, "plugin", new KlineSlopeRateStrategy());
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", false);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", false);
            runtime.state.setStrategyParamsSnapshot(StrategyRuntimeContextService.writeParams(Map.of("_quantProtectionPolicyVersion", 3)));
            runtime.state.setHighestPriceSinceEntry(BigDecimal.valueOf(100));
            Instant now = Instant.now();
            runtime.state.setOpenedAt(java.time.LocalDateTime.ofInstant(now.minusMillis(200), java.time.ZoneId.of("Asia/Shanghai")));
            var bar = new ExchangeGateway.Kline(now.minusSeconds(2), now.plusSeconds(57), BigDecimal.valueOf(100),
                BigDecimal.valueOf(100), BigDecimal.valueOf(100), BigDecimal.valueOf(100), BigDecimal.ONE, false);
            runtime.updateKline(bar, now);
            var decisions = f.dependencies.get(StrategyRuntimeDecisionService.class);
            for (boolean replay : List.of(false, true)) {
                decisions.onMarketEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m",
                    BigDecimal.valueOf(110), null, now.minusMillis(300), 1L, now, replay));
                assertEquals(BigDecimal.valueOf(100), runtime.state.getHighestPriceSinceEntry());
            }
            decisions.onMarketEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m",
                BigDecimal.valueOf(105), null, now.minusMillis(100), 2L, now, true));
            assertEquals(BigDecimal.valueOf(105), runtime.state.getHighestPriceSinceEntry());
        } finally { f.service.destroy(); }
    }

    private void seedCrossoverCandidate(ActiveRuntime runtime) {
        Instant open = runtime.market.currentKlineOpen();
        var window = runtime.market.crossover();
        for (int age = 63; age > 0; age--) window.close(open.minusSeconds(age * 900L), BigDecimal.valueOf(100));
        assertTrue(window.trade(open, BigDecimal.valueOf(100), 1L).isEmpty());
        assertTrue(window.trade(open, BigDecimal.valueOf(101), 2L).isPresent());
    }

    @Test
    void deferredSingleOpenDoesNotSendAfterOppositeCrossEvenWhenCandleStillFresh() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = crossoverRuntime(f);
            runtime.position = null;
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            Instant now = Instant.now();
            runtime.updateKline(new ExchangeGateway.Kline(now.minusSeconds(1), now.plusSeconds(899), BigDecimal.valueOf(100),
                BigDecimal.valueOf(100), BigDecimal.valueOf(100), BigDecimal.valueOf(100), BigDecimal.ONE, false), now);
            seedCrossoverCandidate(runtime);
            var context = f.dependencies.get(StrategyRuntimeContextService.class).buildContext(runtime, BigDecimal.valueOf(101),
                new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "15m", BigDecimal.valueOf(101), null, now));
            Runnable work;
            synchronized (runtime) {
                work = f.dependencies.get(StrategyRuntimeExecutionService.class).prepareDeferredSingleOpen(f.callbacks(), runtime, context,
                    new EntrySignal(EntrySignal.Direction.LONG, "test"), BigDecimal.ONE, BigDecimal.TEN, 10);
                assertEquals(EntrySignal.Direction.SHORT,
                    runtime.market.crossover().trade(runtime.market.currentKlineOpen(), BigDecimal.valueOf(99), 3L).orElseThrow().direction());
            }
            work.run();
            verify(f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class), never())
                .openGuardedByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any());
            verify(f.dependencies.get(StrategyPositionStateService.class)).markClosedClearingOtherRecovery(runtime.state);
        } finally { f.service.destroy(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void deferredSingleOpenRejectsOppositeCrossOrExpiredCandleDuringExecutionPreparation(boolean expiredCandle) throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = crossoverRuntime(f);
            runtime.position = null;
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            Instant now = Instant.now();
            Instant closeAt = expiredCandle ? now.plusMillis(1500) : now.plusSeconds(899);
            f.dependencies.get(QuantProperties.class).getMarket().setMaxEventAgeMillis(10_000);
            runtime.updateKline(new ExchangeGateway.Kline(now.minusSeconds(1), closeAt, BigDecimal.valueOf(100),
                BigDecimal.valueOf(100), BigDecimal.valueOf(100), BigDecimal.valueOf(100), BigDecimal.ONE, false), now);
            seedCrossoverCandidate(runtime);
            var context = f.dependencies.get(StrategyRuntimeContextService.class).buildContext(runtime, BigDecimal.valueOf(101),
                new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "15m", BigDecimal.valueOf(101), null, now));
            Runnable work;
            synchronized (runtime) {
                work = f.dependencies.get(StrategyRuntimeExecutionService.class).prepareDeferredSingleOpen(f.callbacks(), runtime, context,
                    new EntrySignal(EntrySignal.Direction.LONG, "test"), BigDecimal.ONE, BigDecimal.TEN, 10);
            }
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            var record = new org.dromara.quant.execution.domain.QuantExecutionRecord();
            record.setExecutionStatus("FAILED");
            when(f.dependencies.get(org.dromara.quant.execution.ExecutionRecordService.class).find(eq(3L), anyString())).thenReturn(record);
            when(execution.openGuardedByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any())).thenAnswer(call -> {
                    var approval = (java.util.function.BooleanSupplier) call.getArgument(13);
                    assertTrue(approval.getAsBoolean());
                    if (expiredCandle) {
                        Thread.sleep(Math.max(0, java.time.Duration.between(Instant.now(), closeAt).toMillis()) + 5);
                        assertEquals(context.klineOpenTime(), runtime.market.currentKlineOpen());
                        assertTrue(runtime.market.crossover().entryStillApproved(EntrySignal.Direction.LONG));
                    } else {
                        synchronized (runtime) {
                            assertEquals(EntrySignal.Direction.SHORT,
                                runtime.market.crossover().trade(runtime.market.currentKlineOpen(), BigDecimal.valueOf(99), 3L).orElseThrow().direction());
                        }
                    }
                    org.dromara.quant.exchange.ExchangeTradingPort.requireDispatchApproval(approval);
                    fail("reversed candidate must not reach exchange");
                    return null;
                });
            work.run();
            verify(f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyEntryGuardService.class))
                .release(eq(1L), eq(3L), eq("BTCUSDT"), eq(context.klineOpenTime()));
            verify(f.dependencies.get(StrategyPositionStateService.class)).markClosedClearingOtherRecovery(runtime.state);
        } finally { f.service.destroy(); }
    }

    @Test
    void deferredSingleOpenDoesNotSendAfterRuntimeDisabled() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = crossoverRuntime(f);
            runtime.position = null;runtime.state.setStatus("CLOSED");runtime.state.setPositionQty(BigDecimal.ZERO);
            Instant now = Instant.now();
            runtime.updateKline(new ExchangeGateway.Kline(now.minusSeconds(1), now.plusSeconds(899), BigDecimal.valueOf(100),
                BigDecimal.valueOf(100), BigDecimal.valueOf(100), BigDecimal.valueOf(100), BigDecimal.ONE, false), now);
            var context = f.dependencies.get(StrategyRuntimeContextService.class).buildContext(runtime, BigDecimal.valueOf(100),
                new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "15m", BigDecimal.valueOf(100), null, now));
            Runnable work;
            synchronized (runtime) {
                work = f.dependencies.get(StrategyRuntimeExecutionService.class).prepareDeferredSingleOpen(f.callbacks(), runtime, context,
                    new EntrySignal(EntrySignal.Direction.LONG, "test"), BigDecimal.ONE, BigDecimal.TEN, 10);
            }
            runtime.setRuntimeEnabled(false);
            work.run();
            verify(f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class), never())
                .openGuardedByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any());
            verify(f.dependencies.get(StrategyPositionStateService.class)).markClosedClearingOtherRecovery(runtime.state);
        } finally { f.service.destroy(); }
    }

    @Test
    void klineNeverAdoptsClosedCycleOrDifferentPositionAndLatchesPendingHardStop() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            var plugin = new KlineSlopeRateStrategy();
            ReflectionTestUtils.setField(runtime, "plugin", plugin);
            runtime.state.setStatus("CLOSED");
            assertTrue(StrategyRuntimePositionService.isExternalPosition(runtime, runtime.position));
            runtime.state.setStatus("OPEN");
            assertFalse(StrategyRuntimePositionService.isExternalPosition(runtime, runtime.position));
            runtime.position.setId(999L);
            assertTrue(StrategyRuntimePositionService.isExternalPosition(runtime, runtime.position));
            runtime.position.setId(4L);
            runtime.state.setStrategyParamsSnapshot(StrategyRuntimeContextService.writeParams(plugin.snapshotPositionParams(Map.of())));
            runtime.state.setFrozenStopLossRatio(new BigDecimal("0.05"));
            runtime.state.setPendingAction("FIRST_TAKE_PROFIT");
            runtime.state.setPendingOrderId(73L);
            Instant now = Instant.now();
            var contexts = f.dependencies.get(StrategyRuntimeContextService.class);
            var event = new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", new BigDecimal("99"), null, now);
            f.dependencies.get(StrategyRuntimeExecutionService.class).evaluateExit(f.callbacks(), runtime,
                contexts.buildContext(runtime, event.price(), event, event.price()));
            assertNull(runtime.exitTask());
            assertEquals(73L, runtime.state.getPendingOrderId());
            runtime.state.setPendingAction(null);
            var rebound = new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", new BigDecimal("100"), null, now.plusMillis(1));
            var protection = f.dependencies.get(StrategyRuntimeProtectionService.class);
            var exit = protection.protectionExits(runtime, contexts.buildContext(runtime, rebound.price(), rebound, rebound.price())).getFirst();
            assertEquals("HARD_STOP_LOSS", exit.type());
            assertEquals("HARD_STOP", exit.exchangeProtectionType());
            runtime.state.setPositionCycleKey("new-cycle");
            assertNull(protection.confirmedFullExit(runtime, contexts.frozenParams(runtime)));
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void klineNewMarkPeakAdvancesFromMarkEventWhileIgnoringContractPeak() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            var plugin = new KlineSlopeRateStrategy();
            ReflectionTestUtils.setField(runtime, "plugin", plugin);
            runtime.state.setStrategyParamsSnapshot(StrategyRuntimeContextService.writeParams(plugin.snapshotPositionParams(Map.of())));
            runtime.state.setFrozenStopLossRatio(new BigDecimal("0.05"));
            runtime.state.setHighestPriceSinceEntry(new BigDecimal("130"));
            runtime.state.setHighestStep(0);
            runtime.state.setMaximumReturnRate(BigDecimal.ZERO);
            runtime.state.setPendingAction("FIRST_TAKE_PROFIT");
            var states = f.dependencies.get(StrategyPositionStateService.class);
            when(states.updateMaximumReturnRate(eq(1L), eq(4L), eq("cycle"), any())).thenReturn(1);
            var decisions = f.dependencies.get(StrategyRuntimeDecisionService.class);
            ReflectionTestUtils.setField(decisions, "positionPerformanceService",
                new StrategyPositionPerformanceService(states, mock(StrategyPositionPerformanceHub.class)));
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", true);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", true);
            var event = new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", new BigDecimal("102"), null, Instant.now());
            decisions.onMarketEvent(f.callbacks(), runtime, event);
            assertEquals(1, runtime.state.getHighestStep());
            assertTrue(runtime.state.getMaximumReturnRate().compareTo(new BigDecimal("19")) > 0);
            assertTrue(runtime.state.getMaximumReturnRate().compareTo(new BigDecimal("20")) < 0);
            assertNull(runtime.exitTask());
            assertEquals("FIRST_TAKE_PROFIT", runtime.state.getPendingAction());
            verify(states).updateMaximumReturnRate(eq(1L), eq(4L), eq("cycle"), any());
        } finally { f.service.destroy(); }
    }

    @Test
    void crossoverRejectsMarkBeforeConfirmedEntryAndRestPeakAdvancesLadder() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = crossoverRuntime(f);
            Instant now = Instant.now();
            runtime.state.setOpenedAt(java.time.LocalDateTime.ofInstant(now.minusSeconds(60), java.time.ZoneId.of("Asia/Shanghai")));
            runtime.state.setFirstTakeProfitTriggered(true);
            runtime.state.setFirstTakeProfitExecutedQty(runtime.state.getFirstTakeProfitTargetQty());
            runtime.market.recordMarkEvent(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",
                new BigDecimal("120"), null, now.minusSeconds(61)));
            var contexts = f.dependencies.get(StrategyRuntimeContextService.class);
            var event = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "15m", new BigDecimal("100"), null, now);
            assertNull(contexts.buildContext(runtime, event.price(), event).markPrice());
            ReflectionTestUtils.setField(runtime.decision, "marketHealthy", false);
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", false);
            var gateway = f.dependencies.get(ExchangeGateway.class);
            when(gateway.queryMarkPriceForProtection("LIVE", "BTCUSDT")).thenAnswer(call ->
                new ExchangeGateway.PriceSnapshot("BTCUSDT", null, new BigDecimal("102"), Instant.now()));
            var states = f.dependencies.get(StrategyPositionStateService.class);
            when(states.updateMaximumReturnRate(eq(1L), eq(4L), eq("cycle"), any())).thenReturn(1);
            var performance = new StrategyPositionPerformanceService(states, mock(StrategyPositionPerformanceHub.class));
            ReflectionTestUtils.setField(f.dependencies.get(StrategyRuntimeDecisionService.class), "positionPerformanceService", performance);
            runtime.state.setPendingAction("FIRST_TAKE_PROFIT"); // observe only; no protection/close order races
            f.service.checkStaleMarketProtectionPrices();
            verify(states, timeout(2000)).updateMaximumReturnRate(eq(1L), eq(4L), eq("cycle"), argThat(rate -> rate.compareTo(BigDecimal.TEN) > 0));
            long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while ((runtime.state.getHighestStep() == null || runtime.state.getHighestStep() < 1) && System.nanoTime() < until) {
                Thread.sleep(10);
            }
            assertTrue(runtime.state.getHighestStep() >= 1);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void crossoverPendingPartialExitRetainsCandleDecisionAcrossRecoveryAndNeverReusesIt() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = (ActiveRuntime) f.runtime;
            var plugin = new MaCrossStepStrategy();
            ReflectionTestUtils.setField(runtime, "plugin", plugin);
            ReflectionTestUtils.setField(runtime.market, "crossover", plugin.newWindow("1h"));
            var protection = f.dependencies.get(StrategyRuntimeProtectionService.class);
            var contexts = f.dependencies.get(StrategyRuntimeContextService.class);
            runtime.state.setStrategyParamsSnapshot(StrategyRuntimeContextService.writeParams(plugin.snapshotPositionParams(Map.of())));
            runtime.state.setFrozenStopLossRatio(new BigDecimal("0.05"));
            runtime.state.setPendingAction("FIRST_TAKE_PROFIT");
            runtime.state.setPendingOrderId(73L);
            assertFalse(StrategyRuntimePositionService.isExternalPosition(runtime, runtime.position));
            var external = new QuantPosition();
            external.setId(5L);
            external.setPositionSide("LONG");
            assertTrue(StrategyRuntimePositionService.isExternalPosition(runtime, external));
            ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", false);
            Instant now = Instant.now();
            Instant open = now.minusSeconds(3600);
            runtime.state.setOpenedAt(java.time.LocalDateTime.ofInstant(open.minusSeconds(1), java.time.ZoneId.of("Asia/Shanghai")));
            var base = BigDecimal.valueOf(100);
            for (int i = 63; i > 0; i--) {
                runtime.market.crossover().close(open.minusSeconds(3600L * i), base);
            }
            var down = new BigDecimal("99.99");
            var bar = new ExchangeGateway.Kline(open, now.minusMillis(1), base, base, down, down, BigDecimal.ONE, true);
            var decisions = f.dependencies.get(StrategyRuntimeDecisionService.class);
            decisions.onMarketEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1h", null, bar, now));
            assertNull(runtime.exitTask());
            assertEquals("FIRST_TAKE_PROFIT", runtime.state.getPendingAction());
            assertEquals(73L, runtime.state.getPendingOrderId());
            runtime.state.setPendingAction(null);
            runtime.state.setPendingOrderId(null);
            runtime.position.setQuantity(new BigDecimal("0.8"));
            runtime.market.recordMarkEvent(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", new BigDecimal("101"), null, Instant.now()));
            runtime.position.setMarkPrice(new BigDecimal("101"));
            var context = contexts.recoveryContext(runtime);
            var exit = protection.protectionExits(runtime, context).getFirst();
            assertEquals("MA60_EXIT", exit.type());
            assertEquals(ExitSignal.QuantityBase.CURRENT, exit.quantityBase());
            runtime.state.setPositionCycleKey("next");
            assertTrue(protection.protectionExits(runtime, context).isEmpty());
            assertEquals(0, plugin.reachedProtectionStep(context, Map.of()));
            runtime.market.recordMarkEvent(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", new BigDecimal("101.02"), null, Instant.now()));
            runtime.position.setMarkPrice(new BigDecimal("101.02"));
            context = contexts.recoveryContext(runtime);
            assertEquals(1, plugin.reachedProtectionStep(context, Map.of()));
            assertTrue(protection.protectionExits(runtime, context).getFirst().markFirstTakeProfitTriggered());
            runtime.state.setFirstTakeProfitTargetQty(BigDecimal.ZERO);
            assertTrue(protection.protectionExits(runtime, context).isEmpty());
            runtime.state.setHighestStep(3);
            runtime.market.recordMarkEvent(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", new BigDecimal("102"), null, Instant.now()));
            runtime.position.setMarkPrice(new BigDecimal("102"));
            assertEquals("STEP_TRAILING_TAKE_PROFIT", protection.protectionExits(runtime, contexts.recoveryContext(runtime)).getFirst().type());
        } finally {
            f.service.destroy();
        }
    }

    private ActiveRuntime crossoverRuntime(Fixture f) {
        ActiveRuntime runtime = (ActiveRuntime) f.runtime;
        var plugin = new MaCrossStepStrategy();
        ReflectionTestUtils.setField(runtime, "plugin", plugin);
        ReflectionTestUtils.setField(runtime.market, "crossover", plugin.newWindow("15m"));
        runtime.strategySymbol.setIntervalCode("15m");
        ReflectionTestUtils.setField(runtime.decision, "marketHealthy", true);
        ReflectionTestUtils.setField(runtime.decision, "marketStreamReady", true);
        runtime.state.setFrozenStopLossRatio(new BigDecimal("0.05"));
        runtime.state.setStrategyParamsSnapshot(StrategyRuntimeContextService.writeParams(plugin.snapshotPositionParams(Map.of())));
        return runtime;
    }

    @Test
    void actualFilteredCrossoverIsLoggedWithoutDispatchOrCatchUp() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = crossoverRuntime(f);
            runtime.position = null;
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            runtime.credential.setRunMode("PAPER");
            Instant open = Instant.now().minusSeconds(30);
            for (int age = 63; age >= 0; age--) {
                Instant time = open.minusSeconds(age * 900L);
                BigDecimal close = BigDecimal.valueOf(age == 5 ? 80 : age >= 60 ? 90 : age >= 1 && age <= 4 ? 101 : 100);
                runtime.updateKline(new ExchangeGateway.Kline(time, time.plusMillis(899999), close, close, close, close, BigDecimal.ONE, age > 0), time);
            }
            var logs = mock(org.dromara.quant.decision.TradeDecisionLogService.class);
            f.dependencies.replace("decisionLogs", logs);
            var decisions = f.dependencies.get(StrategyRuntimeDecisionService.class);
            long id = 1L;
            for (int price : new int[]{93, 95, 101}) {
                decisions.onMarketEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "15m",
                    BigDecimal.valueOf(price), null, Instant.now(), id++, Instant.now(), false));
            }
            var captor = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.decision.DecisionLogEvent.class);
            verify(logs).record(captor.capture());
            assertEquals("MA_CROSS_FILTER_REJECTED", captor.getValue().reasonCode());
            assertEquals("LONG", captor.getValue().direction());
            assertTrue(captor.getValue().reason().contains("成交价位置=不通过"));
            verify(f.dependencies.get(org.dromara.quant.paper.PaperTradingService.class), never()).availableBalance(any());
            assertNull(runtime.position);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void returnToPriorClosedMaSideDoesNotReachExecutionGate() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = crossoverRuntime(f);
            runtime.position = null;
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            runtime.credential.setRunMode("PAPER");
            Instant open = Instant.now().minusSeconds(30);
            for (int age = 63; age >= 0; age--) {
                Instant time = open.minusSeconds(age * 900L);
                BigDecimal close = BigDecimal.valueOf(age >= 60 ? 90 : age >= 1 && age <= 4 ? 101 : 100);
                runtime.updateKline(new ExchangeGateway.Kline(time, time.plusMillis(899999), close, close, close, close, BigDecimal.ONE, age > 0), time);
            }
            var logs = mock(org.dromara.quant.decision.TradeDecisionLogService.class);
            f.dependencies.replace("decisionLogs", logs);
            var decisions = f.dependencies.get(StrategyRuntimeDecisionService.class);
            long id = 1L;
            for (int price : new int[]{101, 95, 101}) {
                decisions.onMarketEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "15m",
                    BigDecimal.valueOf(price), null, Instant.now(), id++, Instant.now(), false));
            }
            var captor = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.decision.DecisionLogEvent.class);
            verify(logs).record(captor.capture());
            assertEquals("MA_CROSS_FILTER_REJECTED", captor.getValue().reasonCode());
            assertEquals("SHORT", captor.getValue().direction());
            verify(f.dependencies.get(org.dromara.quant.paper.PaperTradingService.class), never()).availableBalance(any());
            assertNull(runtime.position);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void crossoverLateTradeCannotSupplyNewCandleBaselineOrTriggerCatchUp() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = crossoverRuntime(f);
            runtime.position = null;
            runtime.state.setStatus("CLOSED");
            runtime.state.setPositionQty(BigDecimal.ZERO);
            Instant open = Instant.now().minusMillis(100);
            var base = BigDecimal.valueOf(100);
            for (int i = 63; i >= 0; i--) {
                Instant time = open.minusSeconds(i * 900L);
                runtime.updateKline(new ExchangeGateway.Kline(time, time.plusMillis(899999), base, base, base, base, BigDecimal.ONE, i > 0), time);
            }
            runtime.credential.setRunMode("PAPER");
            runtime.strategySymbol.setOpenRatio(new BigDecimal("0.1"));
            var paper = f.dependencies.get(org.dromara.quant.paper.PaperTradingService.class);
            var decisions = f.dependencies.get(StrategyRuntimeDecisionService.class);
            for (long i = 1; i <= 3; i++) {
                decisions.onMarketEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "15m",
                    BigDecimal.valueOf(99 + i), null, i == 1 ? open.minusMillis(1) : Instant.now(), i, Instant.now(), false));
            }
            verify(paper, never()).availableBalance(any());
            // 新死叉被余额门禁阻止，后续连续同侧的成交不能重试该信号。
            for (long i = 4; i <= 5; i++) {
                decisions.onMarketEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "15m",
                    BigDecimal.valueOf(103 - i), null, Instant.now(), i, Instant.now(), false));
            }
            verify(paper, times(1)).availableBalance(3L);
            assertNull(runtime.position);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void crossoverPeakAndBreachDuringFirstProfitSurviveReboundAndRestart() throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = crossoverRuntime(f);
            var stateService = f.dependencies.get(StrategyPositionStateService.class);
            when(stateService.updateMaximumReturnRate(eq(1L), eq(4L), eq("cycle"), any())).thenReturn(1);
            f.dependencies.replace("positionPerformanceService", new StrategyPositionPerformanceService(stateService, null));
            runtime.state.setHighestStep(1);
            runtime.state.setPendingAction("FIRST_TAKE_PROFIT");
            runtime.state.setPendingOrderId(73L);
            ReflectionTestUtils.setField(runtime, "positionReconciling", true);
            runtime.tryBeginExit();
            Instant now = Instant.now();
            BigDecimal base = BigDecimal.valueOf(100);
            runtime.updateKline(new ExchangeGateway.Kline(now.minusSeconds(60), now.plusSeconds(840), base, base, base, base, BigDecimal.ONE, false), now);
            var decisions = f.dependencies.get(StrategyRuntimeDecisionService.class);
            for (String mark : List.of("103.7", "102", "103")) {
                decisions.onMarketEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",
                    new BigDecimal(mark), null, Instant.now()));
            }
            verify(stateService).updateMaximumReturnRate(eq(1L), eq(4L), eq("cycle"), argThat(rate ->
                rate.compareTo(BigDecimal.valueOf(35)) > 0 && rate.compareTo(BigDecimal.valueOf(36)) < 0));
            assertNull(runtime.exitTask());
            assertEquals(73L, runtime.state.getPendingOrderId());
            // 重建运行态，仅保留该周期持久化的峰值及退出信号。
            var saved = new QuantStrategyPositionState();
            org.springframework.beans.BeanUtils.copyProperties(runtime.state, saved);
            runtime.state = saved;
            runtime.finishExit();
            saved.setPendingAction(null);
            saved.setPendingOrderId(null);
            saved.setFirstTakeProfitTriggered(true);
            runtime.position.setQuantity(new BigDecimal("0.5"));
            var context = f.dependencies.get(StrategyRuntimeContextService.class).recoveryContext(runtime);
            assertEquals(3, context.highestStep());
            assertEquals("STEP_TRAILING_TAKE_PROFIT",
                f.dependencies.get(StrategyRuntimeProtectionService.class).protectionExits(runtime, context).getFirst().type());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"OPEN", "MA60_EXIT", "FIRST_TAKE_PROFIT"})
    void crossoverPendingOrdersNeverAdoptAnUnrelatedPosition(String action) throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = crossoverRuntime(f);
            runtime.state.setPendingAction(action);
            runtime.state.setPendingOrderId(55L);
            runtime.state.setPendingClientOrderId("mine");
            runtime.state.setStatus("OPEN".equals(action) ? "OPEN_PENDING" : "EXIT_PENDING");
            if ("OPEN".equals(action)) {
                runtime.state.setPositionId(null);
            }
            configureFreshPosition(f, new BigDecimal("0.5"));
            runtime.position.setId(99L);
            var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "mine",
                "OPEN".equals(action) ? "BUY" : "SELL", "MARKET", "FILLED", new BigDecimal("100"), BigDecimal.ONE,
                "OPEN".equals(action) ? BigDecimal.ONE : new BigDecimal("0.5"), Instant.now());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution",
                f.callbacks(), runtime, null, order, List.of());
            assertNull(runtime.position);
            assertEquals(action, runtime.state.getPendingAction());
            assertEquals(55L, runtime.state.getPendingOrderId());
            assertTrue(runtime.state.getUnsafeRecovery());
            assertFalse(runtime.isPositionFactsReady());
            verify(f.protection, never()).ensureMarginHardStop(any(), any(), any(), anyBoolean());
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void crossoverPaperRestartReplaysExactRequestedQuantityEvenAfterFlat(boolean flat) throws Exception {
        Fixture f = fixture();
        try {
            ActiveRuntime runtime = crossoverRuntime(f);
            runtime.credential.setRunMode("PAPER");
            var state = runtime.state;
            state.setPendingAction(flat ? "MA60_EXIT" : "FIRST_TAKE_PROFIT");
            state.setPendingIdempotencyKey("paper-close");
            state.setStatus("EXIT_PENDING");
            var execution = new QuantExecutionRecord();
            execution.setExecutionStatus("CONFIRMED");
            execution.setPositionId(4L);
            execution.setPaperSettled(flat);
            BigDecimal qty = flat ? BigDecimal.ONE : new BigDecimal("0.5");
            BigDecimal price = new BigDecimal("102");
            execution.setTargetQuantity(qty);
            execution.setPaperClosePrice(price);
            when(f.dependencies.get(org.dromara.quant.execution.ExecutionRecordService.class).find(3L, "paper-close")).thenReturn(execution);
            var paper = f.dependencies.get(org.dromara.quant.paper.PaperTradingService.class);
            var remaining = flat ? null : new QuantPosition();
            if (flat) {
                runtime.position = null;
                when(f.protection.cancelActiveProtectionOrders(3L, 4L, false)).thenReturn(true);
            } else {
                org.springframework.beans.BeanUtils.copyProperties(runtime.position, remaining);
                remaining.setQuantity(qty);
            }
            when(paper.settlePaperExecution(eq(3L), eq("paper-close"), eq(4L), eq(qty), eq(price), any()))
                .thenReturn(new org.dromara.quant.paper.PaperTradingService.PaperCloseSettlement(remaining, BigDecimal.ZERO,
                    BigDecimal.ONE, qty, price, Instant.now()));
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class),
                "reconcilePaperPendingExecution", f.callbacks(), runtime);
            verify(paper).settlePaperExecution(eq(3L), eq("paper-close"), eq(4L), eq(qty), eq(price), any());
            if (flat) {
                verify(f.dependencies.get(StrategyPositionStateService.class)).markClosed(state);
            } else {
                assertNull(state.getPendingAction());
                assertTrue(state.getFirstTakeProfitTriggered());
                assertEquals(0, qty.compareTo(state.getFirstTakeProfitExecutedQty()));
                assertEquals(0, qty.compareTo(state.getPositionQty()));
            }
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void crossoverPaperTradeCannotPromoteLadderWithoutMark() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = crossoverRuntime(f);
            runtime.credential.setRunMode("PAPER");
            runtime.state.setHighestStep(0);
            runtime.position.setMarkPrice(BigDecimal.valueOf(100));
            ReflectionTestUtils.setField(runtime.decision, "nextProtectionSyncAt", Long.MAX_VALUE);
            var paper = f.dependencies.get(org.dromara.quant.paper.PaperTradingService.class);
            var decisions = f.dependencies.get(StrategyRuntimeDecisionService.class);
            decisions.onMarketEvent(f.callbacks(), runtime, new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "15m",
                BigDecimal.valueOf(105), null, Instant.now(), 1L, Instant.now(), false));
            verify(paper, never()).updateMarkPrice(any(), any());
            assertEquals(0, runtime.state.getHighestStep());
            assertNull(runtime.exitTask());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void crossoverFullExitSurvivesUnconfirmedCancellationAndPriceRebound() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = crossoverRuntime(f);
            runtime.state.setHighestStep(3);
            runtime.state.setFirstTakeProfitTriggered(true);
            runtime.market.recordMarkEvent(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.valueOf(102), null, Instant.now()));
            var contexts = f.dependencies.get(StrategyRuntimeContextService.class);
            var execution = f.dependencies.get(StrategyRuntimeExecutionService.class);
            when(f.protection.quiesceCycleProtections(any(), any())).thenReturn(false);
            var callbacks = mock(StrategyRuntimeCallbacks.class);
            when(callbacks.executor()).thenReturn(f.callbacks().executor());
            execution.evaluateExit(callbacks, runtime, contexts.recoveryContext(runtime));
            runtime.exitTask().get(7, java.util.concurrent.TimeUnit.SECONDS);
            verify(f.protection).quiesceCycleProtections(eq(3L), any());
            verify(f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class), never())
                .closeByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
            runtime.market.recordMarkEvent(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.valueOf(104), null, Instant.now()));
            var exits = f.dependencies.get(StrategyRuntimeProtectionService.class).protectionExits(runtime, contexts.recoveryContext(runtime));
            assertEquals("STEP_TRAILING_TAKE_PROFIT", exits.getFirst().type());
            assertEquals(BigDecimal.ONE, exits.getFirst().quantityRate());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void crossoverCloseWithMismatchedOrderCannotConsumeFirstProfit() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = crossoverRuntime(f);
            runtime.state.setPendingAction("FIRST_TAKE_PROFIT");
            runtime.state.setPendingOrderId(55L);
            runtime.state.setPendingClientOrderId("mine");
            configureFreshPosition(f, new BigDecimal("0.5"));
            var other = new ExchangeGateway.OrderSnapshot("BTCUSDT", 56L, "other", "SELL", "MARKET", "FILLED",
                BigDecimal.valueOf(102), new BigDecimal("0.5"), new BigDecimal("0.5"), Instant.now());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution",
                f.callbacks(), runtime, null, other, List.of());
            assertEquals(55L, runtime.state.getPendingOrderId());
            assertTrue(runtime.state.getUnsafeRecovery());
            assertEquals(BigDecimal.ZERO, runtime.state.getFirstTakeProfitExecutedQty());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void crossoverWholeExitReplacesUnsentHalfWhileWaitingForProtection() throws Exception {
        Fixture f = fixture();
        var barrier = new java.util.concurrent.CompletableFuture<Void>();
        try {
            var runtime = crossoverRuntime(f);
            runtime.credential.setRunMode("PAPER");
            runtime.market.recordMarkEvent(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.valueOf(102), null, Instant.now()));
            runtime.position.setMarkPrice(BigDecimal.valueOf(102));
            var context = f.dependencies.get(StrategyRuntimeContextService.class).recoveryContext(runtime);
            var protection = f.dependencies.get(StrategyRuntimeProtectionService.class);
            assertTrue(protection.protectionExits(runtime, context).getFirst().markFirstTakeProfitTriggered());
            ReflectionTestUtils.setField(runtime.protection, "protectionTask", barrier);
            var callbacks = mock(StrategyRuntimeCallbacks.class);
            when(callbacks.executor()).thenReturn(f.callbacks().executor());
            var orders = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            when(orders.closeByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new org.dromara.quant.execution.ExecutionResult(true, "FILLED", 56L, "exit"));
            var paper = f.dependencies.get(org.dromara.quant.paper.PaperTradingService.class);
            when(paper.settlePaperExecution(any(), any(), any(), any(), any(), any())).thenReturn(
                new org.dromara.quant.paper.PaperTradingService.PaperCloseSettlement(null, BigDecimal.TEN, BigDecimal.ONE,
                    BigDecimal.ONE, BigDecimal.valueOf(102), Instant.now()));
            when(f.protection.cancelActiveProtectionOrders(3L, 4L, false)).thenReturn(true);
            f.dependencies.get(StrategyRuntimeExecutionService.class).evaluateExit(callbacks, runtime, context);
            assertTrue(runtime.isExitCoordinating());
            protection.recordFullExit(runtime, new ExitSignal("MA60_EXIT", BigDecimal.ONE, "趋势失效"), Instant.now());
            barrier.complete(null);
            runtime.exitTask().get(7, java.util.concurrent.TimeUnit.SECONDS);
            verify(orders, times(1)).closeByRuntime(eq(3L), eq(2L), eq(1L), eq("BTCUSDT"), eq("SELL"), eq("LONG"),
                argThat(q -> q.compareTo(BigDecimal.ONE) == 0), any(), any(), any(), eq(4L));
            assertNull(runtime.position);
        } finally {
            barrier.complete(null);
            f.service.destroy();
        }
    }

    @Test
    void crossoverExactPartialOpenKeepsHardStopWithoutBindingExtraQuantity() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = crossoverRuntime(f);
            runtime.state.setPendingAction("OPEN");
            runtime.state.setPendingOrderId(55L);
            runtime.state.setPendingClientOrderId("mine");
            runtime.state.setPositionId(null);
            runtime.state.setFirstTakeProfitTargetQty(null);
            var half = new BigDecimal("0.5");
            configureFreshPosition(f, half);
            Instant fillWatermark = Instant.now();
            runtime.state.setOpenedAt(java.time.LocalDateTime.ofInstant(fillWatermark.minusSeconds(30), java.time.ZoneId.of("Asia/Shanghai")));
            runtime.state.setHighestPriceSinceEntry(BigDecimal.valueOf(150));
            runtime.state.setLowestPriceSinceEntry(BigDecimal.valueOf(50));
            var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 55L, "mine", "BUY", "MARKET", "PARTIALLY_FILLED",
                BigDecimal.valueOf(100), BigDecimal.ONE, half, fillWatermark);
            when(f.protection.ensureMarginHardStop(any(), any(), any(), eq(true)))
                .thenReturn(new org.dromara.quant.protection.domain.QuantProtectionOrder());
            ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class), "applyPendingExecution",
                f.callbacks(), runtime, null, order, List.of());
            assertTrue(runtime.protection.isPartialOpenVerified());
            assertEquals(4L, runtime.state.getPositionId());
            assertEquals(half, runtime.state.getPositionQty());
            assertEquals(java.time.LocalDateTime.ofInstant(fillWatermark, java.time.ZoneId.of("Asia/Shanghai")), runtime.state.getOpenedAt());
            assertEquals(0, runtime.state.getHighestPriceSinceEntry().compareTo(runtime.state.getEntryPrice()));
            assertEquals(0, runtime.state.getLowestPriceSinceEntry().compareTo(runtime.state.getEntryPrice()));
            assertNull(runtime.state.getFirstTakeProfitTargetQty());
            assertEquals("OPEN", runtime.state.getPendingAction());
            runtime.protection.currentTask().get(7, java.util.concurrent.TimeUnit.SECONDS);
            verify(f.protection).ensureMarginHardStop(eq(3L), argThat(p -> p.getQuantity().compareTo(half) == 0), any(), eq(true));
        } finally {
            f.service.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"verified", "split-verified", "split-ambiguous", "missing", "unresolved", "stale-protection", "ambiguous", "lease-lost"})
    void closedNativeStopCanReleaseCapacityOnlyWithCompleteFacts(String scenario) throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            runtime.position = null;
            var state = runtime.state;
            state.setLegKey("SINGLE");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            state.setOpenedAt(java.time.LocalDateTime.parse("2026-12-23T10:26:01"));
            state.setOtherRecoveryRequired(true);
            state.setOtherUnsafeRecovery(true);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            var scope = new org.dromara.quant.execution.spi.VerifiedNativeCloseAllocations.Scope(3L, 2L, 1L,
                "BTCUSDT", "LONG", 4L, "cycle", BigDecimal.ONE, java.time.LocalDateTime.parse("2026-12-23T02:26:01"), "");
            var mapper = f.dependencies.get(org.dromara.quant.execution.mapper.StrategyFillAllocationMapper.class);
            var child = new org.dromara.quant.order.domain.QuantOrder();
            child.setExchangeOrderId(904L);
            child.setExchangeCreatedAt(java.time.LocalDateTime.parse("2026-12-23T02:59:09"));
            when(mapper.findFullyAllocatedNativeCloseForRecovery(scope)).thenReturn("missing".equals(scenario) || scenario.startsWith("split-") ? List.of()
                : "ambiguous".equals(scenario) ? List.of(child, child) : List.of(child));
            when(mapper.findFullyAllocatedNativeSplitCloseForRecovery(scope)).thenReturn("split-verified".equals(scenario) ? List.of(child)
                : "split-ambiguous".equals(scenario) ? List.of(child, child) : List.of());
            var records = f.dependencies.get(org.dromara.quant.execution.ExecutionRecordService.class);
            if ("unresolved".equals(scenario)) {
                when(records.findUnresolvedByStrategyInstance(1L)).thenReturn(List.of(new QuantExecutionRecord()));
            }
            if ("lease-lost".equals(scenario)) {
                when(f.dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class)
                    .acquireOrRenew(any(), any(), any(), any())).thenReturn(false);
            }
            var states = f.dependencies.get(StrategyPositionStateService.class);
            when(states.findByInstance(1L)).thenReturn(state);
            doAnswer(call -> {
                state.setRecoveryRequired(false); state.setUnsafeRecovery(false);
                state.setOtherRecoveryRequired(false); state.setOtherUnsafeRecovery(false);
                return null;
            }).when(states).markClosed(state);
            Boolean result = ReflectionTestUtils.invokeMethod(f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class),
                "recoverFullyAllocatedNativeClose", runtime, !"stale-protection".equals(scenario));
            boolean verified = "verified".equals(scenario) || "split-verified".equals(scenario);
            assertEquals(verified, result);
            if (!scenario.startsWith("split-") && !"missing".equals(scenario)) {
                verify(mapper, never()).findFullyAllocatedNativeSplitCloseForRecovery(any());
            }
            var execution = f.dependencies.get(org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.class);
            verify(states, times(verified ? 1 : 0)).markClosed(state);
            verify(execution, times(verified ? 1 : 0)).releaseClosedOpenReservationsForRuntime(3L, 1L, "BTCUSDT", "LIVE");
            assertEquals(!verified, state.getOtherRecoveryRequired());
            if ("unresolved".equals(scenario)) verifyNoInteractions(mapper);
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void slopeFirstProfitMustNotLeaveAnUnexecutableRemainder() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            var plugin = new KlineSlopeRateStrategy();
            ReflectionTestUtils.setField(runtime, "plugin", plugin);
            runtime.position.setQuantity(new BigDecimal("7"));
            runtime.state.setInitialPositionQty(runtime.position.getQuantity());
            runtime.state.setFrozenStopLossRatio(new BigDecimal("0.05"));
            runtime.state.setStrategyParamsSnapshot(StrategyRuntimeContextService.writeParams(plugin.snapshotPositionParams(Map.of())));
            runtime.protectionRule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"),
                new BigDecimal("2"), new BigDecimal("2"), new BigDecimal("100"), new BigDecimal("100"),
                BigDecimal.ONE, "TRADING", BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("3"), new BigDecimal("3"));
            var protection = f.dependencies.get(StrategyRuntimeProtectionService.class);
            protection.freezeFilledProtection(runtime);
            assertEquals(BigDecimal.ZERO, runtime.state.getFirstTakeProfitTargetQty());
            assertFalse(Boolean.TRUE.equals(runtime.state.getFirstTakeProfitTriggered()));
            var event = new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", new BigDecimal("99"), null, Instant.now());
            var context = f.dependencies.get(StrategyRuntimeContextService.class).buildContext(runtime, event.price(), event, event.price());
            assertEquals("HARD_STOP_LOSS", protection.protectionExits(runtime, context).getFirst().type());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    void slopeTinyFirstProfitTargetDoesNotPreventHardStopProtection() throws Exception {
        Fixture f = fixture();
        try {
            var runtime = (ActiveRuntime) f.runtime;
            ReflectionTestUtils.setField(runtime, "plugin", new KlineSlopeRateStrategy());
            runtime.state.setInitialPositionQty(new BigDecimal("0.001"));
            runtime.protectionRule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"),
                new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ONE, "TRADING");
            var protection = f.dependencies.get(StrategyRuntimeProtectionService.class);
            runtime.position.setQuantity(new BigDecimal("0.001"));
            runtime.state.setFrozenStopLossRatio(new BigDecimal("0.05"));
            runtime.state.setStrategyParamsSnapshot(StrategyRuntimeContextService.writeParams(((KlineSlopeRateStrategy) runtime.plugin).snapshotPositionParams(Map.of())));
            protection.freezeFilledProtection(runtime);
            assertEquals(BigDecimal.ZERO, runtime.state.getFirstTakeProfitTargetQty());
            var event = new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", new BigDecimal("99"), null, Instant.now());
            var context = f.dependencies.get(StrategyRuntimeContextService.class).buildContext(runtime, event.price(), event, event.price());
            assertEquals("HARD_STOP_LOSS", protection.protectionExits(runtime, context).getFirst().type());
        } finally {
            f.service.destroy();
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="QUANT_TIMING_MYSQL_URL", matches="jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/aq_timing_fixture.*")
    void isolatedSingleRecoveryVerifiesFillAndCommitsOriginalStateTransactionAfterCasFailure() throws Exception {
        String url=System.getenv("QUANT_TIMING_MYSQL_URL");
        assertFalse(url.contains(":3306/"),"Timing integration must never connect to the application database");
        var source=new org.springframework.jdbc.datasource.DriverManagerDataSource();
        source.setDriverClassName("com.mysql.cj.jdbc.Driver");
        source.setUrl(url);source.setUsername(System.getenv("QUANT_TIMING_MYSQL_USER"));
        source.setPassword(System.getenv("QUANT_TIMING_MYSQL_PASSWORD"));
        var jdbc=new org.springframework.jdbc.core.JdbcTemplate(source);
        assertTrue(jdbc.queryForObject("SELECT @@datadir",String.class).contains("isolated-mysql-"));
        assertTrue(jdbc.queryForObject("SELECT DATABASE()",String.class).startsWith("aq_timing_fixture"));
        final long stateId=998877665544398001L;
        final String client="timing-single-recovery-fixture";
        final String cycle="cycle-single-timing";
        jdbc.update("DELETE FROM quant_strategy_position_state WHERE id=?",stateId);
        jdbc.update("""
            INSERT INTO quant_strategy_position_state
                (id,instance_id,leg_key,position_cycle_key,status,direction,entry_price,position_qty,
                 initial_position_qty,initial_margin,frozen_leverage,frozen_stop_loss_ratio,
                 first_take_profit_target_qty,first_take_profit_executed_qty,first_take_profit_local_executed_qty,
                 pending_action,pending_idempotency_key,pending_client_order_id,pending_order_id,pending_order_time,
                 updated_at,version)
            VALUES (?,1,'SINGLE',?,'OPEN_PENDING','LONG',100,1,1,10,10,0.1,0.5,0,0,
                    'OPEN','timing-single-key',?,55,1765274400000,UTC_TIMESTAMP(3),0)
            """,stateId,cycle,client);
        var configuration=new com.baomidou.mybatisplus.core.MybatisConfiguration();
        configuration.addMapper(org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper.class);
        configuration.setEnvironment(new org.apache.ibatis.mapping.Environment("timing-mysql-test",
            new org.mybatis.spring.transaction.SpringManagedTransactionFactory(),source));
        var interceptor=new com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor());
        configuration.addInterceptor(interceptor);
        var resource=new org.springframework.core.io.ClassPathResource("mapper/quant/QuantStrategyPositionStateMapper.xml");
        try(var input=resource.getInputStream()) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(input,configuration,resource.toString(),
                configuration.getSqlFragments()).parse();
        }
        var session=new org.mybatis.spring.SqlSessionTemplate(new org.apache.ibatis.session.SqlSessionFactoryBuilder().build(configuration));
        var real=new StrategyPositionStateService(session.getMapper(org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper.class));
        var factory=new org.springframework.aop.framework.ProxyFactory(real);
        factory.setProxyTargetClass(true);
        factory.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(source),
            new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        var transactional=(StrategyPositionStateService)factory.getProxy();
        Fixture f=fixture();
        var runtime=(ActiveRuntime)f.runtime;
        runtime.credential.setRunMode("TESTNET");
        var mapper=f.dependencies.get(org.dromara.quant.position.mapper.QuantPositionMapper.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(),"timing-fixture"),QuantPosition.class);
        when(mapper.selectList(any())).thenReturn(List.of(runtime.position));
        var snapshots=List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT","LONG",BigDecimal.ONE,
            new BigDecimal("100"),new BigDecimal("101"),BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.TEN,10,null,null));
        var recovery=f.dependencies.get(StrategyRuntimeExecutionRecoveryService.class);
        ReflectionTestUtils.setField(recovery,"stateService",transactional);
        var order=new ExchangeGateway.OrderSnapshot("BTCUSDT",55L,client,"BUY","MARKET","FILLED",
            new BigDecimal("100"),BigDecimal.ONE,BigDecimal.ONE,Instant.now(),new BigDecimal("100"),"LONG",false,Instant.now());
        var logger=(ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.dromara.quant.execution.TradeTimingTelemetry.class);
        var events=new java.util.concurrent.ConcurrentLinkedQueue<String>();
        var appender=new ch.qos.logback.core.AppenderBase<ch.qos.logback.classic.spi.ILoggingEvent>() {
            @Override protected void append(ch.qos.logback.classic.spi.ILoggingEvent event) {
                String msg=event.getFormattedMessage();
                if(msg.contains("clientKey="+org.dromara.quant.execution.TradeTimingTelemetry.key(client))) events.add(msg);
            }
        };
        appender.start();logger.addAppender(appender);
        try {
            var stale=transactional.findByInstance(1L,"SINGLE");
            assertNotNull(stale);stale.setVersion(99);
            ReflectionTestUtils.setField(runtime,"state",stale);
            assertThrows(RuntimeException.class,()->ReflectionTestUtils.invokeMethod(recovery,
                "applyPendingExecution",f.callbacks(),runtime,null,order,snapshots));
            assertEquals("OPEN_PENDING",jdbc.queryForObject("SELECT status FROM quant_strategy_position_state WHERE id=?",String.class,stateId));
            var reloaded=transactional.findByInstance(1L,"SINGLE");
            ReflectionTestUtils.setField(runtime,"state",reloaded);
            assertEquals(Boolean.TRUE,ReflectionTestUtils.invokeMethod(recovery,"reconcileFilledOpenOrderWithPosition",
                f.callbacks(),runtime,null,order,"timing-single-key"));
            assertEquals("OPEN",jdbc.queryForObject("SELECT status FROM quant_strategy_position_state WHERE id=?",String.class,stateId));
            assertEquals(4L,jdbc.queryForObject("SELECT position_id FROM quant_strategy_position_state WHERE id=?",Long.class,stateId));
            assertNull(jdbc.queryForObject("SELECT pending_action FROM quant_strategy_position_state WHERE id=?",String.class,stateId));
            assertEquals(Boolean.FALSE,ReflectionTestUtils.invokeMethod(recovery,"applyPendingExecution",
                f.callbacks(),runtime,null,order,snapshots),"A duplicate wake after clearing pending must not re-adopt the opening");
            if(org.dromara.quant.execution.TradeTimingTelemetry.enabled("TESTNET")) {
                long until=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
                while(events.stream().noneMatch(x->x.contains("stage=OPEN_POSITION_LINK_COMMITTED")) && System.nanoTime()<until) Thread.sleep(10);
                assertEquals(1,events.stream().filter(x->x.contains("stage=OPEN_POSITION_LINK_COMMITTED")).count());
                assertTrue(events.stream().anyMatch(x->x.contains("stage=OPEN_FILLED_RECOVERY_VERIFIED")&&x.contains("orderId=55 ")));
                assertTrue(events.stream().anyMatch(x->x.contains("stage=OPEN_POSITION_LINK_COMMITTED")&&x.contains("positionId=4 ")
                    &&x.contains("cycleKey="+org.dromara.quant.execution.TradeTimingTelemetry.key(cycle)+" ")));
            } else assertTrue(events.isEmpty());
        } finally {
            logger.detachAppender(appender);appender.stop();f.service.destroy();
            jdbc.update("DELETE FROM quant_strategy_position_state WHERE id=?",stateId);
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="QUANT_TIMING_MYSQL_URL", matches="jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/aq_timing_fixture.*")
    void isolatedLadderWriteCountDoesNotProveThatThisWriterAdvancedTheStep() throws Exception {
        var source=new org.springframework.jdbc.datasource.DriverManagerDataSource();
        String url=System.getenv("QUANT_TIMING_MYSQL_URL");
        assertFalse(url.contains(":3306/"));
        source.setDriverClassName("com.mysql.cj.jdbc.Driver");source.setUrl(url);
        source.setUsername(System.getenv("QUANT_TIMING_MYSQL_USER"));source.setPassword(System.getenv("QUANT_TIMING_MYSQL_PASSWORD"));
        var jdbc=new org.springframework.jdbc.core.JdbcTemplate(source);
        assertTrue(jdbc.queryForObject("SELECT @@datadir",String.class).contains("isolated-mysql-"));
        assertTrue(jdbc.queryForObject("SELECT DATABASE()",String.class).startsWith("aq_timing_fixture"));
        long id=998877665544398002L;
        jdbc.update("DELETE FROM quant_strategy_position_state WHERE id=?",id);
        jdbc.update("""
            INSERT INTO quant_strategy_position_state
                (id,instance_id,position_id,position_cycle_key,leg_key,status,direction,position_qty,
                 highest_step,maximum_return_rate,highest_price_since_entry,updated_at,version)
            VALUES (?,2,4,'timing-ladder-cycle','LONG','OPEN','LONG',1,1,0.1,100,UTC_TIMESTAMP(3),0)
            """,id);
        var configuration=new com.baomidou.mybatisplus.core.MybatisConfiguration();
        configuration.addMapper(org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper.class);
        configuration.setEnvironment(new org.apache.ibatis.mapping.Environment("timing-mysql-test",
            new org.mybatis.spring.transaction.SpringManagedTransactionFactory(),source));
        var resource=new org.springframework.core.io.ClassPathResource("mapper/quant/QuantStrategyPositionStateMapper.xml");
        try(var input=resource.getInputStream()) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(input,configuration,resource.toString(),
                configuration.getSqlFragments()).parse();
        }
        var session=new org.mybatis.spring.SqlSessionTemplate(new org.apache.ibatis.session.SqlSessionFactoryBuilder().build(configuration));
        var states=new StrategyPositionStateService(session.getMapper(org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper.class));
        try {
            var stale=states.findByInstance(2L,"LONG");
            assertEquals(1,stale.getHighestStep());
            var tx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(source));
            tx.executeWithoutResult(status -> {
                assertEquals(1,states.updateHedgeLadderState(stale,new BigDecimal("110"),new BigDecimal("0.3"),3));
                status.setRollbackOnly();
            });
            assertEquals(1,jdbc.queryForObject("SELECT highest_step FROM quant_strategy_position_state WHERE id=?",Integer.class,id));
            assertEquals(1,states.updateHedgeLadderState(stale,new BigDecimal("110"),new BigDecimal("0.3"),3));
            assertEquals(3,jdbc.queryForObject("SELECT highest_step FROM quant_strategy_position_state WHERE id=?",Integer.class,id));
            // A stale writer may match because its other monotone extrema/ROI became newer.
            // Affected row count=1 is not evidence that writer committed the supplied step 2.
            assertEquals(1,states.updateHedgeLadderState(stale,new BigDecimal("120"),new BigDecimal("0.4"),2));
            assertEquals(3,jdbc.queryForObject("SELECT highest_step FROM quant_strategy_position_state WHERE id=?",Integer.class,id));
            assertEquals(3,states.findByInstance(2L,"LONG").getHighestStep());
        } finally {
            jdbc.update("DELETE FROM quant_strategy_position_state WHERE id=?",id);
        }
    }

    private Fixture fixture() throws Exception {
        var dependencies = new RuntimeTestDependencies();
        var service = dependencies.get(StrategyRuntimeService.class);
        var gateway = dependencies.get(ExchangeGateway.class);
        var lease = dependencies.get(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.class);
        when(lease.acquireOrRenew(any(), any(), any(), any())).thenReturn(true);
        when(lease.acquireOrRenewSnapshot(any(), any(), any(), any())).thenAnswer(call -> leaseSnapshot());
        when(lease.requireCurrentEpoch(any(), any(), any(), any())).thenReturn(1L);
        when(gateway.queryKlines(any(), any(), anyInt())).thenReturn(List.of());
        var instance = new QuantStrategyInstance();
        instance.setId(1L);
        instance.setStatus("RUNNING");
        var strategy = new QuantStrategy();
        strategy.setId(2L);
        strategy.setDefaultLeverage(10);
        strategy.setStopLossRatio(new BigDecimal("0.1"));
        var symbolConfig = new QuantStrategySymbol();
        symbolConfig.setIntervalCode("1m");
        symbolConfig.setLeverage(10);
        var credential = new QuantCredential();
        credential.setId(3L);
        credential.setCredentialRuntimeVersion(1L);
        credential.setRunMode("LIVE");
        var symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        var plugin = mock(StrategyPlugin.class, withSettings().extraInterfaces(StrategyProtectionPolicy.class));
        when(plugin.evaluateExit(any(), anyMap())).thenReturn(List.of());
        when(((StrategyProtectionPolicy) plugin).evaluateProtection(any(), anyMap())).thenReturn(List.of());
        Object runtime = new ActiveRuntime(instance, strategy, symbolConfig, credential, symbol, plugin, Map.of(), new MarketRuntime());
        var position = new QuantPosition();
        position.setId(4L);
        position.setEntryPrice(new BigDecimal("100"));
        position.setQuantity(BigDecimal.ONE);
        position.setPositionSide("LONG");
        position.setSymbol("BTCUSDT");
        position.setLeverage(10);
        var state = new QuantStrategyPositionState();
        state.setInstanceId(1L);
        state.setPositionId(4L);
        state.setStatus("OPEN");
        state.setDirection("LONG");
        state.setPositionQty(BigDecimal.ONE);
        state.setInitialPositionQty(BigDecimal.ONE);
        state.setUnsafeRecovery(false);
        state.setRecoveryRequired(false);
        state.setFirstTakeProfitTriggered(false);
        state.setPositionCycleKey("cycle");
        state.setFrozenLeverage(10);
        state.setEntryPrice(new BigDecimal("100"));
        state.setFrozenStopLossRatio(new BigDecimal("0.1"));
        state.setFirstTakeProfitTargetQty(new BigDecimal("0.5"));
        state.setFirstTakeProfitExecutedQty(BigDecimal.ZERO);
        state.setFirstTakeProfitLocalExecutedQty(BigDecimal.ZERO);
        when(((StrategyProtectionCapability) dependencies.get(StrategyProtectionCapability.class)).firstTakeProfitExecutedQuantity(any(), any())).thenReturn(BigDecimal.ZERO);
        ReflectionTestUtils.setField(runtime, "position", position);
        ReflectionTestUtils.setField(runtime, "positionFactsReady", true);
        ReflectionTestUtils.setField(runtime, "positionFactsVerifiedAt", System.currentTimeMillis());
        ReflectionTestUtils.setField(runtime, "state", state);
        ReflectionTestUtils.setField(runtime, "lastEvaluatedKlineOpenTime", Instant.now());
        ReflectionTestUtils.setField(runtime, "leaseSnapshot",
            new org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.LeaseSnapshot(
                1L, System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1)));
        ((java.util.Map) ReflectionTestUtils.getField(service, "activeRuntimes")).put(1L, runtime);
        return new Fixture(service, runtime, plugin, instance, dependencies.get(StrategyProtectionCapability.class),
            dependencies.get(StrategyRuntimeProtectionStatusService.class), dependencies);
    }

    private record Fixture(StrategyRuntimeService service, Object runtime, StrategyPlugin plugin, QuantStrategyInstance instance, StrategyProtectionCapability protection, StrategyRuntimeProtectionStatusService protectionStatusService, RuntimeTestDependencies dependencies) {
        EntryMaSnapshot entryMaSnapshot() {
            return ((ActiveRuntime) runtime).entryMa.snapshot();
        }

        StrategyRuntimeCallbacks callbacks() {
            return (StrategyRuntimeCallbacks) ReflectionTestUtils.getField(service, "callbacks");
        }
    }

    /** Construct the runtime services with the same mock dependency shared by each caller. */
    private static final class RuntimeTestDependencies {
        private static final Set<Class<?>> REAL = Set.of(
            StrategyRuntimeService.class,
            StrategyRuntimeExecutionRecoveryService.class,
            StrategyRuntimeProtectionService.class,
            StrategyRuntimeDecisionService.class,
            StrategyRuntimeExecutionService.class,
            StrategyRuntimePositionService.class,
            StrategyRuntimeContextService.class,
            StrategyRuntimeProtectionStatusService.class,
            StrategyRuntimeProtectionCleanupService.class,
            org.dromara.quant.runtime.service.StrategyPendingOrderFactsReader.class,
            org.dromara.quant.runtime.service.StrategyPositionFactsReader.class,
            StrategyRuntimePendingStateService.class,
            StrategyRuntimePositionSettlementService.class,
            StrategyRuntimeNotificationService.class,
            StrategyRuntimeTelemetryService.class,
            StrategyEntryMarketDataService.class,
            StrategyMarketDataReadinessService.class,
            StrategyRuntimeShutdownService.class,
            StrategyRuntimeLeaseRenewalService.class,
            StrategySymbolRuntimeToggleService.class,
            StrategyRuntimeDeletionGuardService.class,
            StrategyManualCloseProtectionFillService.class
        );
        private final Map<Class<?>, Object> instances = new HashMap<>();

        <T> T get(Class<T> type) {
            if (!instances.containsKey(type)) {
                instances.put(type, create(type));
            }
            return type.cast(instances.get(type));
        }

        private Object create(Class<?> type) {
            if (type == QuantProperties.class) {
                return new QuantProperties();
            }
            if (type == org.dromara.quant.decision.spi.StrategyDecisionLogCapability.class) {
                return null;
            }
            if (!REAL.contains(type)) {
                return mock(type);
            }
            var constructor = type.getDeclaredConstructors()[0];
            var arguments = Arrays.stream(constructor.getParameterTypes()).map(this::get).toArray();
            try {
                return constructor.newInstance(arguments);
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException("Unable to construct runtime test dependency " + type.getName(), ex);
            }
        }

        void replace(String fieldName, Object value) {
            for (Class<?> type : REAL) {
                if (instances.containsKey(type)
                    && org.springframework.util.ReflectionUtils.findField(type, fieldName) != null) {
                    ReflectionTestUtils.setField(instances.get(type), fieldName, value);
                }
            }
        }
    }
}
