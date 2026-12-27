package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.execution.LiveOrderDispatcher;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.execution.spi.StrategyRuntimeTradingAccess;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.strategy.dualhedge.DualHedgeRuntimeAdmissionFactsService;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.spi.StrategyRuntimeDefinitionSnapshot;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceSnapshot;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgePositionExitMonitor;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeRuntimeRecoveryCoordinator;
import org.dromara.quant.strategy.dualhedge.hedge.service.HedgeProtectionCleanupRecoveryService;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeEntryRoundFactory;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeOpenReservationConsumer;
import org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeRoundService;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.stereotype.Service;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DualHedgeStrategyRuntimePluginTest {
    @Test
    void recoveryWarningRepeatsOnlyAtHeartbeatOrChangedFacts() {
        var gate = new DualHedgeStrategyRuntimePlugin.AdmissionWarningGate();
        var record = new org.dromara.quant.execution.domain.QuantExecutionRecord();
        record.setId(42L);
        record.setExecutionStatus("UNKNOWN");
        var facts = new DualHedgeRuntimeAdmissionFactsService.Inspection(11L,
            DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED, null, null,
            java.util.List.of(), java.util.List.of(record));
        var first = DualHedgeStrategyRuntimePlugin.admissionFingerprint(facts, true);
        assertTrue(gate.shouldLog(11L, first, 0L));
        record.setRecoveryAttempts(2);
        record.setLastRecoveryAt(java.time.LocalDateTime.now());
        assertFalse(gate.shouldLog(11L, DualHedgeStrategyRuntimePlugin.admissionFingerprint(facts, true), 1L));
        assertTrue(gate.shouldLog(11L, first, 60_000_000_000L));
        record.setExchangeOrderId(99L);
        assertTrue(gate.shouldLog(11L, DualHedgeStrategyRuntimePlugin.admissionFingerprint(facts, true), 60_000_000_001L));
        gate.clear(11L);
        assertTrue(gate.shouldLog(11L, DualHedgeStrategyRuntimePlugin.admissionFingerprint(facts, true), 60_000_000_002L));
        assertTrue(facts.runtimeAdmission(true).isEmpty());
    }

    @org.junit.jupiter.api.Test
    void entryWarningGateLimitsOutputButKeepsDistinctCausesAndNewCandles() {
        var gate = new DualHedgeStrategyRuntimePlugin.EntryWarningGate();
        var candle = java.time.Instant.EPOCH;
        var qty = DualHedgeEntryRoundFactory.EntryBlock.BELOW_MIN_QTY;
        var skew = DualHedgeEntryRoundFactory.EntryBlock.SNAPSHOT_SKEW;
        org.junit.jupiter.api.Assertions.assertTrue(gate.shouldLog(candle, qty, 0L));
        org.junit.jupiter.api.Assertions.assertFalse(gate.shouldLog(candle, qty, 1L));
        org.junit.jupiter.api.Assertions.assertTrue(gate.shouldLog(candle, skew, 2L));
        org.junit.jupiter.api.Assertions.assertTrue(gate.shouldLog(candle, qty, 30_000_000_000L));
        org.junit.jupiter.api.Assertions.assertTrue(gate.shouldLog(candle.plusSeconds(900), qty, 30_000_000_001L));
    }


    @Test void sameCandleWatchRequiresCommittedAbortAndANewerLiveEvent() {
        var probe=new DualHedgeStrategyRuntimePlugin.CandleExpiryWatch();
        var candle=java.time.Instant.parse("2026-12-22T07:15:00Z"); var later=candle.plusSeconds(480);
        var original=new org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound();
        original.setId(44L); original.setSignalAttempt(0); original.setStatus("DEGRADED");
        original.setEntryKlineOpenTime(java.time.LocalDateTime.ofInstant(candle,java.time.ZoneOffset.UTC));
        original.setLongLegStatus("FAILED");original.setShortLegStatus("FAILED");probe.observe(original,candle);
        org.junit.jupiter.api.Assertions.assertNull(probe.eligible(later,1L,id->original)); // both true, roundAborted=false
        original.setStatus("ABORTED"); original.setExpiryRecheckAfterUtc(original.getEntryKlineOpenTime().plusSeconds(479));
        org.junit.jupiter.api.Assertions.assertNull(probe.eligible(later,2L,id->{throw new AssertionError("unbounded tick lookup");}));
        org.junit.jupiter.api.Assertions.assertNull(probe.eligible(later.minusSeconds(1),2_000_000_000L,id->original));
        org.junit.jupiter.api.Assertions.assertEquals(44L,probe.eligible(later,4_000_000_000L,id->original));
        original.setSignalAttempt(1); probe.observe(original,candle);
        org.junit.jupiter.api.Assertions.assertNull(probe.eligible(later,6_000_000_000L,id->{throw new AssertionError("third attempt");}));
    }

    @Test
    void signalReadyRetryGateSeparatesCapacityWaitFromTransientBackoff() {
        DualHedgeStrategyRuntimePlugin.SignalReadyRetryGate capacityGate =
            new DualHedgeStrategyRuntimePlugin.SignalReadyRetryGate();
        assertTrue(capacityGate.due(1000L));
        capacityGate.failed(1000L, true);
        assertFalse(capacityGate.due(5999L));
        assertTrue(capacityGate.due(6000L));

        DualHedgeStrategyRuntimePlugin.SignalReadyRetryGate transientGate =
            new DualHedgeStrategyRuntimePlugin.SignalReadyRetryGate();
        transientGate.failed(1000L, false);
        assertFalse(transientGate.due(1999L));
        assertTrue(transientGate.due(2000L));
        transientGate.failed(2000L, false);
        assertFalse(transientGate.due(3999L));
        assertTrue(transientGate.due(4000L));
    }

    @Test
    void overlappingRecoveryNeverGrantsNewEntryButAllowsConfirmedPositionManagement() {
        var recovery = mock(DualHedgeRuntimeRecoveryCoordinator.class);
        var facts = mock(DualHedgeRuntimeAdmissionFactsService.class);
        var plugin = new DualHedgeStrategyRuntimePlugin(mock(StrategyRuntimeLeaseService.class),
            mock(StrategyRuntimeTradingAccess.class), mock(QuantStrategySymbolMapper.class), mock(QuantSymbolMapper.class),
            mock(DualHedgeSignalSession.class), mock(DualHedgeEntryRoundFactory.class), mock(DualHedgeOpenReservationConsumer.class),
            mock(DualHedgePositionMonitorSession.class), mock(QuantStrategyHedgeRoundService.class), recovery,
            mock(HedgeProtectionCleanupRecoveryService.class), facts);
        var clear = new DualHedgeRuntimeAdmissionFactsService.Inspection(11L,
            DualHedgeRuntimeAdmissionFactsService.Classification.CLEAR, null, null, java.util.List.of(), java.util.List.of());
        var managed = new DualHedgeRuntimeAdmissionFactsService.Inspection(11L,
            DualHedgeRuntimeAdmissionFactsService.Classification.POSITION_MANAGEMENT_REQUIRED, null, null, java.util.List.of(), java.util.List.of());
        when(recovery.isRecoveryInProgress(11L)).thenReturn(true);
        when(facts.inspect(11L)).thenReturn(clear, managed, clear);
        assertTrue(plugin.inspectRuntimeAdmission(11L, true).isEmpty());
        var protectionOnly = plugin.inspectRuntimeAdmission(11L, true).orElseThrow();
        assertFalse(protectionOnly.allowNewEntries());
        assertTrue(protectionOnly.allowPositionManagement());
        when(recovery.isRecoveryInProgress(11L)).thenReturn(false);
        assertTrue(plugin.inspectRuntimeAdmission(11L, true).orElseThrow().allowNewEntries());
    }

    @Test
    void productionRuntimeOwnsPositionMarketSubscriptionUntilInstanceContextCloses() throws Exception {
        StrategyRuntimeLeaseService leaseService = mock(StrategyRuntimeLeaseService.class);
        StrategyRuntimeTradingAccess executionService = mock(StrategyRuntimeTradingAccess.class);
        QuantStrategySymbolMapper strategySymbolMapper = mock(QuantStrategySymbolMapper.class);
        QuantSymbolMapper symbolMapper = mock(QuantSymbolMapper.class);
        DualHedgeSignalSession signalSession = mock(DualHedgeSignalSession.class);
        DualHedgeEntryRoundFactory entryRoundFactory = mock(DualHedgeEntryRoundFactory.class);
        DualHedgeOpenReservationConsumer openReservationConsumer = mock(DualHedgeOpenReservationConsumer.class);
        QuantStrategyHedgeRoundService roundService = mock(QuantStrategyHedgeRoundService.class);
        DualHedgeRuntimeRecoveryCoordinator recoveryCoordinator = mock(DualHedgeRuntimeRecoveryCoordinator.class);
        DualHedgeRuntimeAdmissionFactsService admissionFactsService =
            mock(DualHedgeRuntimeAdmissionFactsService.class);
        when(admissionFactsService.inspect(11L)).thenReturn(
            new DualHedgeRuntimeAdmissionFactsService.Inspection(11L,
                DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED,
                null, null, java.util.List.of(), java.util.List.of()),
            new DualHedgeRuntimeAdmissionFactsService.Inspection(11L,
                DualHedgeRuntimeAdmissionFactsService.Classification.CLEAR,
                null, null, java.util.List.of(), java.util.List.of()));
        MarketStreamHub marketStreamHub = mock(MarketStreamHub.class);
        AutoCloseable subscription = mock(AutoCloseable.class);
        DualHedgePositionExitMonitor exitMonitor = mock(DualHedgePositionExitMonitor.class);

        when(exitMonitor.hasOpenPositions(11L)).thenReturn(true);
        when(marketStreamHub.subscribeProtectionMarks(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any()))
            .thenReturn(subscription);

        RuntimeCredentialSnapshot credential = new RuntimeCredentialSnapshot(22L, "TESTNET", "0", 1L);
        when(executionService.requireRuntimeCredential(22L)).thenReturn(credential);

        StrategyRuntimeDefinitionSnapshot strategy = new StrategyRuntimeDefinitionSnapshot(22L,
            "dual_hedge_slope", 10, "ISOLATED");
        StrategyRuntimeInstanceSnapshot instance = new StrategyRuntimeInstanceSnapshot(11L, 22L, 33L, 22L);

        QuantStrategySymbol binding = mock(QuantStrategySymbol.class);
        when(binding.getStrategyId()).thenReturn(22L);
        when(binding.getSymbolId()).thenReturn(44L);
        when(binding.getStatus()).thenReturn("0");
        when(binding.getIntervalCode()).thenReturn("15m");
        when(binding.getLeverage()).thenReturn(10);
        when(binding.getMarginMode()).thenReturn("ISOLATED");
        when(strategySymbolMapper.selectById(33L)).thenReturn(binding);
        QuantSymbol symbol = mock(QuantSymbol.class);
        when(symbol.getSymbol()).thenReturn("BTCUSDT");
        when(symbol.getStatus()).thenReturn("0");
        when(symbol.getExchangeStatus()).thenReturn("TRADING");
        when(symbolMapper.selectById(44L)).thenReturn(symbol);

        DualHedgePositionMonitorSession positionMonitorSession =
            new DualHedgePositionMonitorSession(new DualHedgeMarketDataSubscription(marketStreamHub), exitMonitor,
                mock(org.dromara.quant.exchange.ExchangeGateway.class), new org.dromara.quant.config.QuantProperties(),
                mock(java.util.concurrent.ScheduledExecutorService.class, invocation -> {
                    if ("scheduleWithFixedDelay".equals(invocation.getMethod().getName())) {
                        return mock(java.util.concurrent.ScheduledFuture.class);
                    }
                    return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
                }));
        DualHedgeStrategyRuntimePlugin plugin = new DualHedgeStrategyRuntimePlugin(
            leaseService, executionService, strategySymbolMapper, symbolMapper,
            signalSession, entryRoundFactory, openReservationConsumer, positionMonitorSession,
            roundService, recoveryCoordinator, mock(HedgeProtectionCleanupRecoveryService.class), admissionFactsService);
        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(11L, 22L, 33L);

        assertTrue(plugin.ensureRuntime(instance, strategy, Map.of(),
            new org.dromara.quant.strategy.spi.StrategyRuntimeExtension.RuntimeAdmission(false, true), context));

        verify(signalSession).start(eq(plugin), eq(context), eq(22L), eq("TESTNET"), eq("BTCUSDT"),
            any(), any(), any());
        assertTrue(plugin.ensureRuntime(instance, strategy, Map.of(),
            new org.dromara.quant.strategy.spi.StrategyRuntimeExtension.RuntimeAdmission(true, true), context));
        assertTrue(plugin.ensureRuntime(instance, strategy, Map.of(),
            new org.dromara.quant.strategy.spi.StrategyRuntimeExtension.RuntimeAdmission(true, true), context));
        verify(admissionFactsService, org.mockito.Mockito.times(2)).inspect(11L);
        verify(signalSession, org.mockito.Mockito.times(1)).start(eq(plugin), eq(context), eq(22L),
            eq("TESTNET"), eq("BTCUSDT"), any(), any(), any());
        // 清理未完成时继续只做旧轮次核验，事实清晰后开仓路径才再次申请租约。
        verify(leaseService, org.mockito.Mockito.times(3))
            .acquireComputeLease(eq(11L), eq(22L), eq(22L), eq("BTCUSDT"), eq(1L));
        verify(executionService, org.mockito.Mockito.never()).prepareOpenForRuntime(
            eq(22L), eq("BTCUSDT"), eq(10), eq("ISOLATED"));
        verify(marketStreamHub).subscribeProtectionMarks(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any());
        plugin.stopInstance(11L);
        verify(subscription, org.mockito.Mockito.never()).close();

        context.close();

        verify(subscription).close();
        verify(signalSession).stop(context);
    }

    @Test
    void committedPositionLinkStartsLocalProtectionWithoutWaitingForAnotherSupervisorTick() {
        var leases = mock(StrategyRuntimeLeaseService.class);
        var execution = mock(StrategyRuntimeTradingAccess.class);
        var bindings = mock(QuantStrategySymbolMapper.class);
        var symbols = mock(QuantSymbolMapper.class);
        var signals = mock(DualHedgeSignalSession.class);
        var monitor = mock(DualHedgePositionMonitorSession.class);
        when(monitor.hasOpenPositions(11L)).thenReturn(false, true);
        when(monitor.start(any(), eq(22L), eq(22L), eq("TESTNET"), eq("BTCUSDT"))).thenReturn(
            new DualHedgePositionMonitorSession.PreparedMonitor(22L, 22L, "TESTNET", "BTCUSDT", () -> true));
        when(execution.requireRuntimeCredential(22L)).thenReturn(new RuntimeCredentialSnapshot(22L, "TESTNET", "0", 1L));
        var binding = new QuantStrategySymbol(); binding.setStrategyId(22L); binding.setSymbolId(44L); binding.setStatus("0"); binding.setIntervalCode("15m");
        when(bindings.selectById(33L)).thenReturn(binding);
        var symbol = new QuantSymbol(); symbol.setSymbol("BTCUSDT"); symbol.setStatus("0"); symbol.setExchangeStatus("TRADING");
        when(symbols.selectById(44L)).thenReturn(symbol);
        var plugin = new DualHedgeStrategyRuntimePlugin(leases, execution, bindings, symbols, signals, mock(DualHedgeEntryRoundFactory.class),
            mock(DualHedgeOpenReservationConsumer.class), monitor, mock(QuantStrategyHedgeRoundService.class), mock(DualHedgeRuntimeRecoveryCoordinator.class),
            mock(HedgeProtectionCleanupRecoveryService.class), mock(DualHedgeRuntimeAdmissionFactsService.class));
        var context = new StrategyRuntimeInstanceContext(11L,22L,33L);
        assertTrue(plugin.ensureRuntime(new StrategyRuntimeInstanceSnapshot(11L,22L,33L,22L),
            new StrategyRuntimeDefinitionSnapshot(22L,"dual_hedge_slope",10,"ISOLATED"),Map.of(),
            new org.dromara.quant.strategy.spi.StrategyRuntimeExtension.RuntimeAdmission(false,true),context));
        verify(monitor,never()).start(any(),anyLong(),anyLong(),anyString(),anyString());
        plugin.onPositionLinked(new DualHedgeRuntimeRecoveryCoordinator.PositionLinked(11L,99L,"BTCUSDT",71L,"LONG",81L));
        verify(monitor,never()).start(any(),anyLong(),anyLong(),anyString(),anyString());
        plugin.onPositionLinked(new DualHedgeRuntimeRecoveryCoordinator.PositionLinked(11L,22L,"BTCUSDT",71L,"LONG",81L));
        plugin.onPositionLinked(new DualHedgeRuntimeRecoveryCoordinator.PositionLinked(11L,22L,"BTCUSDT",71L,"SHORT",82L));
        verify(monitor,timeout(2000).times(1)).start(context,22L,22L,"TESTNET","BTCUSDT");
        context.close();
    }

    @Test
    void testnetPrewarmDoesNotActivateUntilExactCommittedPositionLink() {
        var leases = mock(StrategyRuntimeLeaseService.class);
        var execution = mock(StrategyRuntimeTradingAccess.class);
        var bindings = mock(QuantStrategySymbolMapper.class);
        var symbols = mock(QuantSymbolMapper.class);
        var signals = mock(DualHedgeSignalSession.class);
        var positionMonitor = mock(DualHedgePositionMonitorSession.class);
        var lease = mock(StrategyRuntimeLeaseService.ComputeLease.class);
        when(lease.isValid()).thenReturn(true);
        when(lease.epoch()).thenReturn(7L);
        when(leases.acquireComputeLease(11L,22L,22L,"BTCUSDT",1L)).thenReturn(lease);
        when(execution.requireRuntimeCredential(22L)).thenReturn(new RuntimeCredentialSnapshot(22L,"TESTNET","0",1L));
        var binding = new QuantStrategySymbol(); binding.setStrategyId(22L); binding.setSymbolId(44L); binding.setStatus("0"); binding.setIntervalCode("15m");
        when(bindings.selectById(33L)).thenReturn(binding);
        var symbol = new QuantSymbol(); symbol.setSymbol("BTCUSDT"); symbol.setStatus("0"); symbol.setExchangeStatus("TRADING");
        when(symbols.selectById(44L)).thenReturn(symbol);
        var context = new StrategyRuntimeInstanceContext(11L,22L,33L);
        var activation = mock(java.util.function.BooleanSupplier.class);
        when(activation.getAsBoolean()).thenReturn(true);
        when(positionMonitor.prepare(context,22L,22L,"TESTNET","BTCUSDT")).thenReturn(
            new DualHedgePositionMonitorSession.PreparedMonitor(22L,22L,"TESTNET","BTCUSDT",activation));
        var plugin = new DualHedgeStrategyRuntimePlugin(leases,execution,bindings,symbols,signals,mock(DualHedgeEntryRoundFactory.class),
            mock(DualHedgeOpenReservationConsumer.class),positionMonitor,mock(QuantStrategyHedgeRoundService.class),mock(DualHedgeRuntimeRecoveryCoordinator.class),
            mock(HedgeProtectionCleanupRecoveryService.class),mock(DualHedgeRuntimeAdmissionFactsService.class));
        var instance = new StrategyRuntimeInstanceSnapshot(11L,22L,33L,22L);
        var strategy = new StrategyRuntimeDefinitionSnapshot(22L,"dual_hedge_slope",10,"ISOLATED");
        try {
            assertTrue(plugin.ensureRuntime(instance,strategy,Map.of(),new org.dromara.quant.strategy.spi.StrategyRuntimeExtension.RuntimeAdmission(true,true),context));
            verify(positionMonitor,timeout(2000).times(1)).prepare(context,22L,22L,"TESTNET","BTCUSDT");
            verify(activation,never()).getAsBoolean();
            plugin.onPositionLinked(new DualHedgeRuntimeRecoveryCoordinator.PositionLinked(11L,99L,"BTCUSDT",71L,"LONG",81L));
            verify(activation,never()).getAsBoolean();
            when(positionMonitor.hasOpenPositions(11L)).thenReturn(true);
            plugin.onPositionLinked(new DualHedgeRuntimeRecoveryCoordinator.PositionLinked(11L,22L,"BTCUSDT",71L,"LONG",81L));
            verify(activation,timeout(2000).times(1)).getAsBoolean();
            verify(positionMonitor,never()).start(any(),anyLong(),anyLong(),anyString(),anyString());
        } finally { context.close(); }
    }

    @Test
    void firstRuntimeKeepsPositionManagementAndRetriesComputeLeaseBeforeEntryPreparation() {
        var leases = mock(StrategyRuntimeLeaseService.class);
        var execution = mock(StrategyRuntimeTradingAccess.class);
        var bindings = mock(QuantStrategySymbolMapper.class);
        var symbols = mock(QuantSymbolMapper.class);
        var signals = mock(DualHedgeSignalSession.class);
        var positionMonitor = mock(DualHedgePositionMonitorSession.class);
        when(positionMonitor.hasOpenPositions(11L)).thenReturn(true);
        when(positionMonitor.start(any(), eq(22L), eq(22L), eq("TESTNET"), eq("BTCUSDT"))).thenReturn(
            new DualHedgePositionMonitorSession.PreparedMonitor(22L, 22L, "TESTNET", "BTCUSDT", () -> true));
        var recovery = mock(DualHedgeRuntimeRecoveryCoordinator.class);
        var entryFactory = mock(DualHedgeEntryRoundFactory.class);
        var reservations = mock(DualHedgeOpenReservationConsumer.class);
        var lease = mock(StrategyRuntimeLeaseService.ComputeLease.class);
        when(lease.isValid()).thenReturn(true);
        when(leases.acquireComputeLease(11L, 22L, 22L, "BTCUSDT", 1L)).thenReturn(null, null, lease);
        when(execution.requireRuntimeCredential(22L))
            .thenReturn(new RuntimeCredentialSnapshot(22L, "TESTNET", "0", 1L));
        var binding = new QuantStrategySymbol();
        binding.setStrategyId(22L);
        binding.setSymbolId(44L);
        binding.setStatus("0");
        binding.setIntervalCode("15m");
        when(bindings.selectById(33L)).thenReturn(binding);
        var symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        symbol.setStatus("0");
        symbol.setExchangeStatus("TRADING");
        when(symbols.selectById(44L)).thenReturn(symbol);
        when(execution.requireReadyForRuntime(22L, "BTCUSDT", 10, "ISOLATED"))
            .thenThrow(new IllegalStateException("账户准备尚未就绪"));

        var plugin = new DualHedgeStrategyRuntimePlugin(leases, execution, bindings, symbols,
            signals, entryFactory, reservations, positionMonitor, mock(QuantStrategyHedgeRoundService.class),
            recovery, mock(HedgeProtectionCleanupRecoveryService.class), mock(DualHedgeRuntimeAdmissionFactsService.class));
        var coordinator = new org.dromara.quant.strategy.StrategyRuntimeExtensionCoordinator(
            new org.dromara.quant.strategy.StrategyPluginRegistry(java.util.List.of(plugin)));
        var instance = new StrategyRuntimeInstanceSnapshot(11L, 22L, 33L, 22L);
        var strategy = new StrategyRuntimeDefinitionSnapshot(22L, "dual_hedge_slope", 10, "ISOLATED");
        var admission = new org.dromara.quant.strategy.spi.StrategyRuntimeExtension.RuntimeAdmission(true, true);

        assertTrue(coordinator.ensureRuntime(plugin, instance, strategy, Map.of(), admission));
        assertTrue(coordinator.ensureRuntime(plugin, instance, strategy, Map.of(), admission));
        assertTrue(coordinator.hasRuntimeContext(plugin, 11L));
        coordinator.reconcileManagedPositions();
        verify(recovery).reconcileManagedPositions(11L);
        var captured = org.mockito.ArgumentCaptor.forClass(StrategyRuntimeInstanceContext.class);
        verify(signals).start(eq(plugin), captured.capture(), eq(22L), eq("TESTNET"), eq("BTCUSDT"), any(), any(), any());
        var context = captured.getValue();
        verify(positionMonitor).start(context, 22L, 22L, "TESTNET", "BTCUSDT");
        assertFalse(context.canOpenEntries());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, context::requireCurrentEntryLease);
        verify(execution, org.mockito.Mockito.never()).prepareOpenForRuntime(22L, "BTCUSDT", 10, "ISOLATED");

        assertTrue(coordinator.ensureRuntime(plugin, instance, strategy, Map.of(), admission));
        assertTrue(context.canOpenEntries());
        verify(execution).prepareOpenForRuntime(22L, "BTCUSDT", 10, "ISOLATED");
        org.mockito.Mockito.verifyNoInteractions(entryFactory, reservations);
        verify(signals, org.mockito.Mockito.never()).stop(context);
    }

    @Test
    void latestApprovedSignalIsReevaluatedAfterBalancePreparationRecovers() {
        StrategyRuntimeLeaseService leaseService = mock(StrategyRuntimeLeaseService.class);
        StrategyRuntimeTradingAccess executionService = mock(StrategyRuntimeTradingAccess.class);
        QuantStrategySymbolMapper strategySymbolMapper = mock(QuantStrategySymbolMapper.class);
        QuantSymbolMapper symbolMapper = mock(QuantSymbolMapper.class);
        DualHedgeSignalSession signalSession = mock(DualHedgeSignalSession.class);
        DualHedgeEntryRoundFactory entryRoundFactory = mock(DualHedgeEntryRoundFactory.class);
        DualHedgeOpenReservationConsumer openReservationConsumer = mock(DualHedgeOpenReservationConsumer.class);
        QuantStrategyHedgeRoundService roundService = mock(QuantStrategyHedgeRoundService.class);
        DualHedgeRuntimeRecoveryCoordinator recoveryCoordinator = mock(DualHedgeRuntimeRecoveryCoordinator.class);
        DualHedgeRuntimeAdmissionFactsService admissionFactsService =
            mock(DualHedgeRuntimeAdmissionFactsService.class);
        MarketStreamHub marketStreamHub = mock(MarketStreamHub.class);
        DualHedgePositionExitMonitor exitMonitor = mock(DualHedgePositionExitMonitor.class);
        StrategyRuntimeLeaseService.ComputeLease computeLease =
            mock(StrategyRuntimeLeaseService.ComputeLease.class);
        var round = mock(org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound.class);
        when(round.getId()).thenReturn(88L);

        RuntimeCredentialSnapshot credential = new RuntimeCredentialSnapshot(22L, "TESTNET", "0", 1L);
        when(executionService.requireRuntimeCredential(22L)).thenReturn(credential);
        when(leaseService.acquireComputeLease(11L, 22L, 22L, "BTCUSDT", 1L)).thenReturn(computeLease);
        when(computeLease.isValid()).thenReturn(true);
        when(computeLease.epoch()).thenReturn(7L);

        StrategyRuntimeDefinitionSnapshot strategy = new StrategyRuntimeDefinitionSnapshot(22L,
            "dual_hedge_slope", 10, "ISOLATED");
        StrategyRuntimeInstanceSnapshot instance = new StrategyRuntimeInstanceSnapshot(11L, 22L, 33L, 22L);

        QuantStrategySymbol binding = new QuantStrategySymbol();
        binding.setStrategyId(22L);
        binding.setSymbolId(44L);
        binding.setIntervalCode("15m");
        binding.setStatus("0");
        binding.setLeverage(10);
        binding.setMarginMode("ISOLATED");
        when(strategySymbolMapper.selectById(33L)).thenReturn(binding);
        QuantSymbol symbol = mock(QuantSymbol.class);
        when(symbol.getSymbol()).thenReturn("BTCUSDT");
        when(symbol.getStatus()).thenReturn("0");
        when(symbol.getExchangeStatus()).thenReturn("TRADING");
        when(symbolMapper.selectById(44L)).thenReturn(symbol);

        var rule = new org.dromara.quant.exchange.ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3,
            java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ONE,
            java.math.BigDecimal.TEN, java.math.BigDecimal.TEN, java.math.BigDecimal.ONE, "TRADING");
        var prepared = new org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot(
            new org.dromara.quant.exchange.ExchangeGateway.PositionMode(true), rule,
            System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
        when(executionService.requireReadyForRuntime(22L, "BTCUSDT", 10, "ISOLATED"))
            .thenThrow(new IllegalStateException("BALANCE_SNAPSHOT"))
            .thenThrow(new IllegalStateException("BALANCE_SNAPSHOT"))
            .thenReturn(prepared);
        when(roundService.findUnfinishedByInstance(11L)).thenReturn(java.util.List.of());
        when(entryRoundFactory.create(eq("TESTNET"), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyLong(), any()))
            .thenReturn(round);
        when(round.getStatus()).thenReturn("SIGNAL_READY");
        when(roundService.abortSignalReady(88L)).thenReturn(true);

        DualHedgePositionMonitorSession positionMonitorSession =
            new DualHedgePositionMonitorSession(new DualHedgeMarketDataSubscription(marketStreamHub), exitMonitor,
                mock(org.dromara.quant.exchange.ExchangeGateway.class), new org.dromara.quant.config.QuantProperties(),
                mock(java.util.concurrent.ScheduledExecutorService.class, invocation -> {
                    if ("scheduleWithFixedDelay".equals(invocation.getMethod().getName())) {
                        return mock(java.util.concurrent.ScheduledFuture.class);
                    }
                    return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
                }));
        DualHedgeStrategyRuntimePlugin plugin = new DualHedgeStrategyRuntimePlugin(
            leaseService, executionService, strategySymbolMapper, symbolMapper,
            signalSession, entryRoundFactory, openReservationConsumer, positionMonitorSession,
            roundService, recoveryCoordinator, mock(HedgeProtectionCleanupRecoveryService.class), admissionFactsService);
        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(11L, 22L, 33L);
        org.mockito.Mockito.doThrow(new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException(
            "双向策略同交易对已有持仓", false, true))
            .when(openReservationConsumer).consume(eq(88L), eq(context), eq(1L), eq(prepared));

        var admission = new org.dromara.quant.strategy.spi.StrategyRuntimeExtension.RuntimeAdmission(true, true);
        assertTrue(plugin.ensureRuntime(instance, strategy, Map.of(), admission, context));

        var evaluatedAt = java.time.Instant.now();
        var klineOpenTime = evaluatedAt.minusSeconds(60);
        var snapshot = new DualHedgeSlopeSignalEvaluator.MarketSnapshot("BTCUSDT", "15m", klineOpenTime,
            new java.math.BigDecimal("100"), new java.math.BigDecimal("101"),
            evaluatedAt, evaluatedAt, false, false);
        var evaluation = new DualHedgeSlopeSignalEvaluator.LiveEvaluation(klineOpenTime,
            new java.math.BigDecimal("101"), new java.math.BigDecimal("100"),
            new java.math.BigDecimal("1"), new java.math.BigDecimal("45"),
            new java.math.BigDecimal("45"), true);
        var evaluated = new DualHedgeSignalSession.EvaluatedSnapshot(snapshot, evaluation);
        var callback = org.mockito.ArgumentCaptor.forClass(java.util.function.Consumer.class);
        var health = org.mockito.ArgumentCaptor.forClass(java.util.function.Consumer.class);
        verify(signalSession).start(eq(plugin), eq(context), eq(22L), eq("TESTNET"), eq("BTCUSDT"),
            any(), callback.capture(), health.capture());
        ((java.util.function.Consumer<Boolean>) health.getValue()).accept(true);
        ((java.util.function.Consumer<DualHedgeSignalSession.EvaluatedSnapshot>) callback.getValue()).accept(evaluated);

        verify(entryRoundFactory, org.mockito.Mockito.never()).create(eq("TESTNET"), any(), any(), any(), any(), any(),
            org.mockito.ArgumentMatchers.anyLong(), any());

        var dispatchTasks = new java.util.ArrayList<Runnable>();
        plugin.setEntryExecutor(dispatchTasks::add);
        assertTrue(plugin.ensureRuntime(instance, strategy, Map.of(), admission, context));
        org.junit.jupiter.api.Assertions.assertEquals(1, dispatchTasks.size());
        verify(openReservationConsumer, org.mockito.Mockito.never()).consume(any(), any(), any(), any());
        dispatchTasks.removeFirst().run();
        verify(entryRoundFactory).create(eq("TESTNET"), any(), any(), any(), eq(prepared), eq(evaluated),
            org.mockito.ArgumentMatchers.eq(7L), any());
        verify(openReservationConsumer).consume(eq(88L), eq(context), eq(1L), eq(prepared));
        verify(roundService).abortSignalReady(88L);

        var activeRound = mock(org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound.class);
        when(activeRound.getId()).thenReturn(99L);
        when(activeRound.getStatus()).thenReturn("OPEN");
        when(roundService.findActiveByScope(11L, "BTCUSDT")).thenReturn(activeRound);
        var nextReceivedAt = java.time.Instant.now();
        var nextKlineOpenTime = nextReceivedAt.minusSeconds(5);
        var nextSnapshot = new DualHedgeSlopeSignalEvaluator.MarketSnapshot("BTCUSDT", "15m",
            nextKlineOpenTime, new java.math.BigDecimal("101"), new java.math.BigDecimal("102"),
            nextReceivedAt, nextReceivedAt, false, false);
        var nextEvaluation = new DualHedgeSlopeSignalEvaluator.LiveEvaluation(nextKlineOpenTime,
            new java.math.BigDecimal("102"), new java.math.BigDecimal("101"),
            new java.math.BigDecimal("1"), new java.math.BigDecimal("45"),
            new java.math.BigDecimal("45"), true);
        callback.getValue().accept(new DualHedgeSignalSession.EvaluatedSnapshot(nextSnapshot, nextEvaluation));

        verify(roundService, org.mockito.Mockito.times(2)).findActiveByScope(11L, "BTCUSDT");
        verify(entryRoundFactory, org.mockito.Mockito.times(1)).create(eq("TESTNET"), any(), any(), any(), any(), any(),
            org.mockito.ArgumentMatchers.anyLong(), any());

        // A recovered/closed round on a new Runtime has no in-memory K-line guard yet.
        when(roundService.findActiveByScope(11L, "BTCUSDT")).thenReturn(null);
        var closed = new org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound();
        closed.setId(120L);
        closed.setStatus("CLOSED");
        when(entryRoundFactory.create(eq("TESTNET"), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyLong(), any()))
            .thenThrow(new QuantStrategyHedgeRoundService.ExistingSignalException(closed));
        var replayAt = java.time.Instant.now();
        var replayBar = nextKlineOpenTime.plusSeconds(1);
        var replaySnapshot = new DualHedgeSlopeSignalEvaluator.MarketSnapshot("BTCUSDT", "15m", replayBar,
            new java.math.BigDecimal("101"), new java.math.BigDecimal("102"),
            replayAt, replayAt, false, false);
        var replayEvaluation = new DualHedgeSlopeSignalEvaluator.LiveEvaluation(replayBar,
            new java.math.BigDecimal("102"), new java.math.BigDecimal("101"),
            new java.math.BigDecimal("1"), new java.math.BigDecimal("45"),
            new java.math.BigDecimal("45"), true);
        var replay = new DualHedgeSignalSession.EvaluatedSnapshot(replaySnapshot, replayEvaluation);
        callback.getValue().accept(replay);
        callback.getValue().accept(replay);
        verify(entryRoundFactory, org.mockito.Mockito.times(2)).create(eq("TESTNET"), any(), any(), any(), any(), any(),
            org.mockito.ArgumentMatchers.anyLong(), any());
        verify(openReservationConsumer, org.mockito.Mockito.never()).consume(eq(120L), any(), any(), any());

        context.close();
    }

    @Test
    void springComponentScanDiscoversProductionDualHedgeRuntimePluginAsIndependentExtension() {
        try (AnnotationConfigApplicationContext applicationContext = new AnnotationConfigApplicationContext()) {
            applicationContext.registerBean("quantHedgeEntryExecutor", org.springframework.core.task.TaskExecutor.class,
                org.springframework.core.task.SyncTaskExecutor::new);
            applicationContext.registerBean("quantTestnetHedgeLegExecutor", org.springframework.core.task.TaskExecutor.class,
                org.springframework.core.task.SyncTaskExecutor::new);
            applicationContext.registerBean("quantHedgeProtectionExecutor", org.springframework.core.task.TaskExecutor.class,
                org.springframework.core.task.SyncTaskExecutor::new);
            applicationContext.registerBean("quantTestnetHedgeLegExecutor", org.springframework.core.task.TaskExecutor.class,
                org.springframework.core.task.SyncTaskExecutor::new);
            applicationContext.registerBean(StrategyRuntimeLeaseService.class,
                () -> mock(StrategyRuntimeLeaseService.class));
            applicationContext.getBeanFactory().registerSingleton("tradeExecutionApplicationService",
                mock(StrategyRuntimeExecutionCapability.class));
            applicationContext.getBeanFactory().registerSingleton("liveOrderDispatcher",
                mock(LiveOrderDispatcher.class));
            applicationContext.registerBean(QuantStrategySymbolMapper.class,
                () -> mock(QuantStrategySymbolMapper.class));
            applicationContext.registerBean(QuantSymbolMapper.class,
                () -> mock(QuantSymbolMapper.class));
            applicationContext.registerBean(DualHedgeSignalSession.class,
                () -> mock(DualHedgeSignalSession.class));
            applicationContext.registerBean(DualHedgePositionMonitorSession.class,
                () -> mock(DualHedgePositionMonitorSession.class));
            applicationContext.registerBean(MarketStreamHub.class,
                () -> mock(MarketStreamHub.class));
            applicationContext.registerBean(org.dromara.quant.runtime.telemetry.StrategyPositionPerformanceHub.class,
                () -> mock(org.dromara.quant.runtime.telemetry.StrategyPositionPerformanceHub.class));
            applicationContext.registerBean(DualHedgePositionExitMonitor.class,
                () -> mock(DualHedgePositionExitMonitor.class));
            applicationContext.registerBean(org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgePositionStateService.class,
                () -> mock(org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgePositionStateService.class));
            applicationContext.registerBean(DualHedgeEntryRoundFactory.class,
                () -> mock(DualHedgeEntryRoundFactory.class));
            applicationContext.registerBean(DualHedgeOpenReservationConsumer.class,
                () -> mock(DualHedgeOpenReservationConsumer.class));
            applicationContext.registerBean(QuantStrategyHedgeRoundService.class,
                () -> mock(QuantStrategyHedgeRoundService.class));
            applicationContext.registerBean(org.dromara.quant.execution.StrategyOrderIntentMapper.class,
                () -> mock(org.dromara.quant.execution.StrategyOrderIntentMapper.class));
            applicationContext.registerBean(org.dromara.quant.execution.spi.VerifiedNativeCloseAllocations.class,
                () -> mock(org.dromara.quant.execution.spi.VerifiedNativeCloseAllocations.class));
            applicationContext.registerBean(DualHedgeRuntimeRecoveryCoordinator.class,
                () -> mock(DualHedgeRuntimeRecoveryCoordinator.class));
            applicationContext.registerBean(org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeExternalManualCloseRecoveryService.class,
                () -> mock(org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeExternalManualCloseRecoveryService.class));
            applicationContext.registerBean(HedgeProtectionCleanupRecoveryService.class,
                () -> mock(HedgeProtectionCleanupRecoveryService.class));
            applicationContext.registerBean(DualHedgeRuntimeAdmissionFactsService.class,
                () -> mock(DualHedgeRuntimeAdmissionFactsService.class));
            applicationContext.registerBean(StrategyPluginRegistry.class);
            assertTrue(DualHedgeStrategyRuntimePlugin.class.isAnnotationPresent(Service.class));
            ClassPathBeanDefinitionScanner scanner = new ClassPathBeanDefinitionScanner(applicationContext, false);
            scanner.addIncludeFilter(new AssignableTypeFilter(DualHedgeStrategyRuntimePlugin.class));
            scanner.scan("org.dromara.quant.strategy.dualhedge");
            applicationContext.refresh();

            DualHedgeStrategyRuntimePlugin plugin =
                applicationContext.getBean(DualHedgeStrategyRuntimePlugin.class);
            StrategyPluginRegistry registry = applicationContext.getBean(StrategyPluginRegistry.class);
            assertSame(plugin, registry.require(DualHedgeSlopeSignalEvaluator.CODE));
            assertTrue(registry.runtimeExtensions().contains(plugin));
        }
    }

}
