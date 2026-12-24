package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.ExecutionResult;
import org.dromara.quant.execution.OpenPositionCommand;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.AccountBalanceCache;
import org.dromara.quant.market.AccountPositionCache;
import org.dromara.quant.market.AccountBalanceSnapshot;
import org.dromara.quant.risk.OpenCapacityService;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DualHedgeOpenReservationConsumerTest {

    private final QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
    private final QuantStrategyHedgeOpeningCoordinator opening = mock(QuantStrategyHedgeOpeningCoordinator.class);
    private final StrategyRuntimeExecutionCapability execution = mock(StrategyRuntimeExecutionCapability.class);
    private final ExecutionRecordService executionRecords = mock(ExecutionRecordService.class);
    private final AccountBalanceCache balances = mock(AccountBalanceCache.class);
    private final AccountPositionCache positions = mock(AccountPositionCache.class);
    private final StrategyRuntimeLeaseService leases = mock(StrategyRuntimeLeaseService.class);
    private final DualHedgeOpenReservationConsumer consumer = new DualHedgeOpenReservationConsumer(
        rounds, opening, execution, executionRecords, balances, positions, leases);

    @BeforeEach
    void acquireTradeLeaseByDefault() {
        when(leases.acquireOrRenew(anyLong(), anyLong(), anyString(), anyLong())).thenReturn(true);
    }

    @Test
    void rejectsOpeningWhenTheInstanceHasNoCurrentComputeLease() {
        when(rounds.findById(11L)).thenReturn(round("OPENING"));

        assertThrows(IllegalStateException.class,
            () -> consumer.consume(11L, new StrategyRuntimeInstanceContext(7L, 8L, 9L), 3L, preparation()));

        verify(execution, never()).requireRuntimeCredential(anyLong());
        verifyNoInteractions(opening, balances, positions);
    }

    @Test
    void abortsSignalReadyRoundWhenPermanentRiskRefusalInvalidatesTheSignal() {
        QuantStrategyHedgeRound round = round("SIGNAL_READY");
        round.setLongLegStatus("NOT_STARTED");
        round.setShortLegStatus("NOT_STARTED");
        when(rounds.findById(11L)).thenReturn(round);
        when(rounds.abortSignalReady(11L)).thenReturn(true);
        when(execution.requireRuntimeCredential(8L)).thenReturn(credential());

        long snapshotAt = System.nanoTime();
        AccountBalanceSnapshot balance = new AccountBalanceSnapshot(8L, new BigDecimal("1000"),
            new BigDecimal("1000"), java.util.Set.of(), snapshotAt + TimeUnit.SECONDS.toNanos(30));
        when(balances.requireSnapshotView(8L)).thenReturn(
            new AccountBalanceCache.SnapshotView(balance, 1L, 1L, snapshotAt));
        when(positions.requireSnapshotView(8L)).thenReturn(
            new AccountPositionCache.SnapshotView(java.util.List.of(), snapshotAt, 1L, 1L));
        doThrow(new OpenCapacityService.CapacityBlockedException("当日亏损达到上限", false, true))
            .when(opening).reserveAndBeginDispatch(eq(11L), eq(4), any(), any(), any(), any(), anyList(), any(), any());

        consumer.consume(11L, context(17L), 3L, preparation());

        verify(rounds).abortSignalReady(11L);
        verify(rounds, never()).transition(11L, "SIGNAL_READY", "ABORTED", 4);
        verify(opening, never()).claimReservedOpenForDispatch(anyLong(), anyLong(), anyLong(),
            anyString(), anyString(), anyString());
        verify(execution, never()).openPreapprovedHedgeLegByRuntime(any(), anyString(), anyString(), anyString(),
            any(BigDecimal.class), anyInt(), anyString(), any(Long.class), any(Long.class),
            any(java.time.Instant.class), any(OpenPositionCommand.ExecutionRuleSnapshot.class));
    }

    @Test
    void keepsSignalReadyRoundWhenCapacityBlockIsRetryable() {
        QuantStrategyHedgeRound round = round("SIGNAL_READY");
        round.setLongLegStatus("NOT_STARTED");
        round.setShortLegStatus("NOT_STARTED");
        when(rounds.findById(11L)).thenReturn(round);
        when(execution.requireRuntimeCredential(8L)).thenReturn(credential());

        long snapshotAt = System.nanoTime();
        AccountBalanceSnapshot balance = new AccountBalanceSnapshot(8L, new BigDecimal("1000"),
            new BigDecimal("1000"), java.util.Set.of(), snapshotAt + TimeUnit.SECONDS.toNanos(30));
        when(balances.requireSnapshotView(8L)).thenReturn(
            new AccountBalanceCache.SnapshotView(balance, 1L, 1L, snapshotAt));
        when(positions.requireSnapshotView(8L)).thenReturn(
            new AccountPositionCache.SnapshotView(java.util.List.of(), snapshotAt, 1L, 1L));
        doThrow(new OpenCapacityService.CapacityBlockedException("账户快照暂不可用"))
            .when(opening).reserveAndBeginDispatch(eq(11L), eq(4), any(), any(), any(), any(), anyList(), any(), any());

        assertThrows(OpenCapacityService.CapacityBlockedException.class,
            () -> consumer.consume(11L, context(17L), 3L, preparation()));

        verify(rounds, never()).transition(anyLong(), anyString(), anyString(), anyInt());
        verify(opening, never()).claimReservedOpenForDispatch(anyLong(), anyLong(), anyLong(),
            anyString(), anyString(), anyString());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"ACCEPTED", "FILLED"})
    void dispatchesBothClaimedLegsWithTheOriginalComputeEpochAndFrozenRule(String status) {
        var events = mock(org.springframework.context.ApplicationEventPublisher.class);
        consumer.setApplicationEventPublisher(events);
        QuantStrategyHedgeRound round = round("OPENING");
        when(rounds.findById(11L)).thenReturn(round, round, round, round, round);
        RuntimeCredentialSnapshot credential = credential();
        when(execution.requireRuntimeCredential(8L)).thenReturn(credential);
        when(execution.openPreapprovedHedgeLegByRuntime(any(QuantExecutionRecord.class), anyString(), anyString(), anyString(),
            any(BigDecimal.class), anyInt(), anyString(), any(Long.class), any(Long.class),
            any(java.time.Instant.class), any(OpenPositionCommand.ExecutionRuleSnapshot.class)))
            .thenAnswer(invocation -> {
                String side = invocation.getArgument(1);
                if ("SHORT".equals(side) && "FILLED".equals(status)) {
                    verify(events).publishEvent(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L, 11L, true, "LONG"));
                }
                return new ExecutionResult(true, status,
                    "LONG".equals(side) ? 991L : 992L,
                    "LONG".equals(side) ? "long-open" : "short-open");
            });

        when(opening.claimReservedOpenForDispatch(eq(8L), eq(9L), eq(7L), eq("BTCUSDT"),
            eq("long-open"), eq("long-open"))).thenReturn(claim("LONG", "long-open", "long-token"));
        when(opening.claimReservedOpenForDispatch(eq(8L), eq(9L), eq(7L), eq("BTCUSDT"),
            eq("short-open"), eq("short-open"))).thenReturn(claim("SHORT", "short-open", "short-token"));

        consumer.consume(11L, context(17L), 3L, preparation());

        verify(execution).openPreapprovedHedgeLegByRuntime(argThat(record ->
                "long-open".equals(record.getIdempotencyKey()) && "long-token".equals(record.getClaimToken())),
            eq("LONG"), eq("long-token"), eq("short-open"), eq(new BigDecimal("100")), eq(10), eq("CROSSED"),
            eq(3L), eq(17L), any(java.time.Instant.class), any(OpenPositionCommand.ExecutionRuleSnapshot.class));
        verify(execution).openPreapprovedHedgeLegByRuntime(argThat(record ->
                "short-open".equals(record.getIdempotencyKey()) && "short-token".equals(record.getClaimToken())),
            eq("SHORT"), eq("short-token"), eq("long-open"), eq(new BigDecimal("100")), eq(10), eq("CROSSED"),
            eq(3L), eq(17L), any(java.time.Instant.class), any(OpenPositionCommand.ExecutionRuleSnapshot.class));
        verify(rounds).attachExecutionOrder(11L, "LONG", 991L, "long-open", "long-open");
        verify(rounds).attachExecutionOrder(11L, "SHORT", 992L, "short-open", "short-open");
        verify(rounds, times(2)).updateLegStatus(eq(11L), anyString(), eq("ACCEPTED"), eq(4));
        verify(opening, never()).reserveAndBeginDispatch(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(events, times("FILLED".equals(status) ? 1 : 0)).publishEvent(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L, 11L, true, "LONG"));
        verify(events, times("FILLED".equals(status) ? 1 : 0)).publishEvent(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L, 11L, true, "SHORT"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"TESTNET,FAILED", "TESTNET,UNKNOWN", "LIVE,FAILED", "LIVE,UNKNOWN"})
    void parallelSuccessfulLegWakesProtectionWhileOtherLegStillAwaitsItsResult(String mode, String outcome) throws Exception {
        var events = mock(org.springframework.context.ApplicationEventPublisher.class);
        consumer.setApplicationEventPublisher(events);
        var round = round("OPENING");
        when(rounds.findById(11L)).thenReturn(round);
        when(execution.requireRuntimeCredential(8L)).thenReturn(new RuntimeCredentialSnapshot(8L, mode, "0", 3L));
        when(opening.claimReservedOpenForDispatch(8L, 9L, 7L, "BTCUSDT", "long-open", "long-open"))
            .thenReturn(claim("LONG", "long-open", "long-token"));
        when(opening.claimReservedOpenForDispatch(8L, 9L, 7L, "BTCUSDT", "short-open", "short-open"))
            .thenReturn(claim("SHORT", "short-open", "short-token"));
        var shortSent = new java.util.concurrent.CountDownLatch(1);
        var longProtectionSignaled = new java.util.concurrent.CountDownLatch(1);
        var overlapped = new java.util.concurrent.atomic.AtomicBoolean();
        var protectedBeforeShortFinished = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> { longProtectionSignaled.countDown(); return null; })
            .when(events).publishEvent(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L, 11L, true, "LONG"));
        when(executionRecords.find(8L, "short-open")).thenReturn(executionRecord("short-open", outcome));
        when(opening.clearFailedUnsentOpenPending(eq(7L), eq("SHORT"), any())).thenReturn(true);
        when(execution.openPreapprovedHedgeLegByRuntime(any(QuantExecutionRecord.class), anyString(), anyString(), anyString(),
            any(BigDecimal.class), anyInt(), anyString(), any(Long.class), any(Long.class),
            any(java.time.Instant.class), any(OpenPositionCommand.ExecutionRuleSnapshot.class)))
            .thenAnswer(call -> {
                if ("SHORT".equals(call.getArgument(1))) {
                    shortSent.countDown();
                    protectedBeforeShortFinished.set(longProtectionSignaled.await(3, TimeUnit.SECONDS));
                    throw new IllegalStateException("synthetic " + outcome);
                }
                overlapped.set(shortSent.await(3, TimeUnit.SECONDS));
                return new ExecutionResult(true, "FILLED", 991L, "long-open");
            });

        try (var worker = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            consumer.setTestnetLegExecutor(worker::execute);
            consumer.consume(11L, context(17L), 3L, preparation());
        }

        org.junit.jupiter.api.Assertions.assertTrue(overlapped.get(), "LONG cannot wait for SHORT response");
        org.junit.jupiter.api.Assertions.assertTrue(protectedBeforeShortFinished.get(), "LONG must wake recovery independently");
        verify(rounds).attachExecutionOrder(11L, "LONG", 991L, "long-open", "long-open");
        verify(rounds, times("UNKNOWN".equals(outcome) ? 1 : 0)).updateLegStatus(11L, "SHORT", outcome, 4);
        verify(opening, times("FAILED".equals(outcome) ? 1 : 0)).reconcileTerminalOpenFacts(11L);
        verify(opening).claimReservedOpenForDispatch(8L, 9L, 7L, "BTCUSDT", "short-open", "short-open");
        verify(events).publishEvent(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L, 11L, true, "LONG"));
    }

    @Test
    void recordsDefiniteSingleLegFailureAndStillDispatchesTheOtherLeg() {
        QuantStrategyHedgeRound round = round("OPENING");
        when(rounds.findById(11L)).thenReturn(round, round, round, round, round, round);
        RuntimeCredentialSnapshot credential = credential();
        when(execution.requireRuntimeCredential(8L)).thenReturn(credential);
        when(opening.claimReservedOpenForDispatch(eq(8L), eq(9L), eq(7L), eq("BTCUSDT"),
            eq("long-open"), eq("long-open"))).thenReturn(claim("LONG", "long-open", "long-token"));
        when(opening.claimReservedOpenForDispatch(eq(8L), eq(9L), eq(7L), eq("BTCUSDT"),
            eq("short-open"), eq("short-open"))).thenReturn(claim("SHORT", "short-open", "short-token"));
        when(execution.openPreapprovedHedgeLegByRuntime(argThat(record -> record != null && "long-open".equals(record.getIdempotencyKey())),
            eq("LONG"), eq("long-token"), eq("short-open"), any(BigDecimal.class), anyInt(), anyString(),
            any(Long.class), any(Long.class), any(java.time.Instant.class),
            any(OpenPositionCommand.ExecutionRuleSnapshot.class)))
            .thenThrow(new IllegalStateException("exchange rejected before send"));
        when(execution.openPreapprovedHedgeLegByRuntime(argThat(record -> record != null && "short-open".equals(record.getIdempotencyKey())),
            eq("SHORT"), eq("short-token"), eq("long-open"), any(BigDecimal.class), anyInt(), anyString(),
            any(Long.class), any(Long.class), any(java.time.Instant.class),
            any(OpenPositionCommand.ExecutionRuleSnapshot.class)))
            .thenReturn(new ExecutionResult(true, "ACCEPTED", 992L, "short-open"));
        when(executionRecords.find(8L, "long-open")).thenReturn(executionRecord("long-open", "FAILED"));
        when(opening.clearFailedUnsentOpenPending(eq(7L), eq("LONG"), any(QuantExecutionRecord.class)))
            .thenReturn(true);

        consumer.consume(11L, context(17L), 3L, preparation());

        verify(opening).reconcileTerminalOpenFacts(11L);
        verify(rounds, never()).updateLegStatus(11L, "LONG", "FAILED", 4);
        verify(execution).openPreapprovedHedgeLegByRuntime(argThat(record -> "short-open".equals(record.getIdempotencyKey())),
            eq("SHORT"), eq("short-token"), eq("long-open"), eq(new BigDecimal("100")), eq(10), eq("CROSSED"),
            eq(3L), eq(17L), any(java.time.Instant.class), any(OpenPositionCommand.ExecutionRuleSnapshot.class));
    }

    private static QuantExecutionRecord executionRecord(String idempotencyKey, String status) {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setCredentialId(8L);
        record.setStrategyId(9L);
        record.setStrategyInstanceId(7L);
        record.setSymbol("BTCUSDT");
        record.setOperationType("OPEN");
        record.setExecutionStatus(status);
        record.setIdempotencyKey(idempotencyKey);
        record.setClientOrderId(idempotencyKey);
        return record;
    }

    @Test
    void expiredSignalAbortsBeforeBalancePreparationOrReservation() {
        var round = round("SIGNAL_READY");
        round.setLongLegStatus("NOT_STARTED");
        round.setShortLegStatus("NOT_STARTED");
        when(rounds.findById(11L)).thenReturn(round);
        when(execution.requireRuntimeCredential(8L)).thenReturn(credential());
        when(execution.openSignalExpiryCutoffForRuntime("TESTNET"))
            .thenReturn(round.getSignalEventTime().toInstant(java.time.ZoneOffset.UTC));
        when(rounds.abortExpiredSignalReady(11L, round.getSignalEventTime().toInstant(java.time.ZoneOffset.UTC))).thenReturn(true);

        consumer.consume(11L, context(17L), 3L, preparation());

        verify(rounds).abortExpiredSignalReady(11L, round.getSignalEventTime().toInstant(java.time.ZoneOffset.UTC));
        verifyNoInteractions(opening);
        verify(execution, never()).requireCurrentPreparationForRuntime(any(), any(), any());
    }

    @Test
    void expiredOpeningRoundNeverClaimsEitherLegAndOnlyRequestsSafeCleanup() {
        var round = round("OPENING");
        when(rounds.findById(11L)).thenReturn(round);
        when(execution.requireRuntimeCredential(8L)).thenReturn(credential());
        var cutoff = round.getSignalEventTime().toInstant(java.time.ZoneOffset.UTC).plusMillis(1);
        when(execution.openSignalExpiryCutoffForRuntime("TESTNET")).thenReturn(cutoff);

        consumer.consume(11L, context(17L), 3L, preparation());

        verify(opening).abandonUnsentOpenForExpiredSignal(11L, "LONG", cutoff);
        verify(opening).abandonUnsentOpenForExpiredSignal(11L, "SHORT", cutoff);
        verify(opening).abortFailedOpening(11L);
        verify(opening, never()).claimReservedOpenForDispatch(any(), any(), any(), any(), any(), any());
    }

    @Test
    void expiryBetweenLegsSkipsTheShortDispatchAndPreservesTheFilledWake() {
        var round = round("OPENING");
        when(rounds.findById(11L)).thenReturn(round);
        when(execution.requireRuntimeCredential(8L)).thenReturn(credential());
        var expires = round.getSignalEventTime().toInstant(java.time.ZoneOffset.UTC);
        var fresh = expires.minusMillis(1);
        when(execution.openSignalExpiryCutoffForRuntime("TESTNET"))
            .thenReturn(fresh, fresh, fresh, expires);
        when(opening.claimReservedOpenForDispatch(eq(8L), eq(9L), eq(7L), eq("BTCUSDT"),
            eq("long-open"), eq("long-open"))).thenReturn(claim("LONG", "long-open", "long-token"));
        when(execution.openPreapprovedHedgeLegByRuntime(any(QuantExecutionRecord.class), eq("LONG"), anyString(), anyString(),
            any(BigDecimal.class), anyInt(), anyString(), any(Long.class), any(Long.class),
            any(java.time.Instant.class), any(OpenPositionCommand.ExecutionRuleSnapshot.class)))
            .thenReturn(new ExecutionResult(true, "FILLED", 991L, "long-open"));
        var events = mock(org.springframework.context.ApplicationEventPublisher.class);
        consumer.setApplicationEventPublisher(events);

        consumer.consume(11L, context(17L), 3L, preparation());

        verify(opening, never()).claimReservedOpenForDispatch(any(), any(), any(), any(), eq("short-open"), eq("short-open"));
        verify(opening).abandonUnsentOpenForExpiredSignal(11L, "SHORT", expires);
        verify(events).publishEvent(new DualHedgeOpenReservationConsumer.FilledHedgeOpen(7L, 11L, true, "LONG"));
    }


    @Test
    void abortsSignalReadyRoundWhenItsOriginalComputeEpochIsNoLongerCurrent() {
        QuantStrategyHedgeRound round = round("SIGNAL_READY");
        round.setLongLegStatus("NOT_STARTED");
        round.setShortLegStatus("NOT_STARTED");
        when(rounds.findById(11L)).thenReturn(round);
        when(rounds.abortSignalReady(11L)).thenReturn(true);

        consumer.consume(11L, context(18L), 3L, preparation());

        verify(rounds).abortSignalReady(11L);
        verify(rounds, never()).transition(11L, "SIGNAL_READY", "ABORTED", 4);
        verify(opening, never()).reserveAndBeginDispatch(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(execution, never()).openReservedByRuntime(any(), anyString(), anyString(), any(),
            anyInt(), anyString(), any(), any(), any(), any());
    }

    @Test
    void abandonsOnlyUnsentReservedLegsWhenAnOpeningRoundHasAnOldComputeEpoch() {
        when(rounds.findById(11L)).thenReturn(round("OPENING"));

        consumer.consume(11L, context(18L), 3L, preparation());

        verify(opening).abandonUnsentOpenForStaleComputeEpoch(11L, "LONG", 17L, 18L);
        verify(opening).abandonUnsentOpenForStaleComputeEpoch(11L, "SHORT", 17L, 18L);
        verify(opening).abortFailedOpening(11L);
        verify(opening, never()).claimReservedOpenForDispatch(anyLong(), anyLong(), anyLong(),
            anyString(), anyString(), anyString());
        verify(execution, never()).openReservedByRuntime(any(), anyString(), anyString(), any(),
            anyInt(), anyString(), any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void warnsOnlyWhenOldEpochActuallyCleansUpStateWithoutDispatching(boolean abandoned) {
        var round = round("DEGRADED");
        round.setShortLegStatus("OPEN");
        when(rounds.findById(11L)).thenReturn(round);
        when(opening.abandonUnsentOpenForStaleComputeEpoch(11L, "LONG", 17L, 18L)).thenReturn(abandoned, false);
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(DualHedgeOpenReservationConsumer.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            consumer.consume(11L, context(18L), 3L, preparation());
            consumer.consume(11L, context(18L), 3L, preparation());
            var warnings = appender.list.stream()
                .filter(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .toList();
            org.junit.jupiter.api.Assertions.assertEquals(abandoned ? 1 : 0, warnings.size());
            if (abandoned) {
                org.junit.jupiter.api.Assertions.assertTrue(warnings.getFirst()
                    .contains("longReservedAbandoned=true shortReservedAbandoned=false roundAborted=false"));
            }
            verifyNoInteractions(execution);
            verify(opening, never()).claimReservedOpenForDispatch(anyLong(), anyLong(), anyLong(),
                anyString(), anyString(), anyString());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void doesNotResubmitWhenTheExecutionLedgerNoLongerAllowsReservedClaim() {
        when(rounds.findById(11L)).thenReturn(round("OPENING"));
        RuntimeCredentialSnapshot credential = credential();
        when(execution.requireRuntimeCredential(8L)).thenReturn(credential);
        when(opening.claimReservedOpenForDispatch(anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyString()))
            .thenThrow(new IllegalStateException("execution is PENDING/UNKNOWN"));

        consumer.consume(11L, context(17L), 3L, preparation());

        verify(execution, never()).openReservedByRuntime(any(), anyString(), anyString(), any(),
            anyInt(), anyString(), any(), any(), any(), any());
    }

    @Test
    void keepsReservedLegWhenTradeLeaseCannotBeProven() {
        when(rounds.findById(11L)).thenReturn(round("OPENING"));
        when(execution.requireRuntimeCredential(8L)).thenReturn(credential());
        when(leases.acquireOrRenew(7L, 8L, "BTCUSDT", 3L)).thenReturn(false);

        consumer.consume(11L, context(17L), 3L, preparation());

        verify(opening, never()).claimReservedOpenForDispatch(anyLong(), anyLong(), anyLong(),
            anyString(), anyString(), anyString());
        verify(execution, never()).openReservedByRuntime(any(), anyString(), anyString(), any(),
            anyInt(), anyString(), any(), any(), any(), any());
    }

    private static QuantStrategyHedgeRound round(String status) {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(11L);
        round.setCredentialId(8L);
        round.setStrategyId(9L);
        round.setInstanceId(7L);
        round.setSymbol("BTCUSDT");
        round.setStatus(status);
        round.setVersion(4);
        round.setLongLegStatus("DISPATCHING");
        round.setShortLegStatus("DISPATCHING");
        round.setLongIdempotencyKey("long-open");
        round.setShortIdempotencyKey("short-open");
        round.setLongClientOrderId("long-open");
        round.setShortClientOrderId("short-open");
        round.setReferencePrice(new BigDecimal("100"));
        round.setLeverage(10);
        round.setSignalEventTime(LocalDateTime.of(2026, 12, 13, 9, 0));
        round.setStrategyParamsSnapshot("""
            {"_executionSnapshot":{
              "marginMode":"CROSSED",
              "marketQuantityStep":0.01,
              "marketMinQuantity":0.01,
              "marketMaxQuantity":0,
              "minNotional":5,
              "quantityPerLeg":0.1,
              "computeEpoch":17
            }}
            """);
        return round;
    }

    private static RuntimeCredentialSnapshot credential() {
        return new RuntimeCredentialSnapshot(8L, "TESTNET", "0", 3L);
    }

    private static RuntimeTradingPreparationSnapshot preparation() {
        ExchangeGateway.SymbolRule rule = new ExchangeGateway.SymbolRule(
            "BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"), new BigDecimal("0.01"),
            new BigDecimal("0.01"), BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("5"),
            "TRADING", BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("0.01"));
        return new RuntimeTradingPreparationSnapshot(new ExchangeGateway.PositionMode(true), rule,
            System.nanoTime() + TimeUnit.MINUTES.toNanos(1));
    }

    private static StrategyRuntimeInstanceContext context(long epoch) {
        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(7L, 8L, 9L);
        context.registerEntryLease(new StrategyRuntimeInstanceContext.EntryLease() {
            @Override
            public boolean renew() {
                return true;
            }

            @Override
            public boolean isValid() {
                return true;
            }

            @Override
            public void requireCurrent() {
            }

            @Override
            public long epoch() {
                return epoch;
            }

            @Override
            public void close() {
            }
        });
        return context;
    }

    private static QuantStrategyHedgeOpeningCoordinator.ReservedOpenDispatch claim(
        String leg, String idempotencyKey, String token) {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setId(20L);
        record.setCredentialId(8L);
        record.setStrategyId(9L);
        record.setStrategyInstanceId(7L);
        record.setSymbol("BTCUSDT");
        record.setOperationType("OPEN");
        record.setExecutionStatus("RESERVED");
        record.setTargetQuantity(new BigDecimal("0.1"));
        record.setIdempotencyKey(idempotencyKey);
        record.setClientOrderId(idempotencyKey);
        record.setClaimToken(token);
        return new QuantStrategyHedgeOpeningCoordinator.ReservedOpenDispatch(record, leg, token);
    }
}
