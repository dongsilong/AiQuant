package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetry;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import java.util.ArrayList;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.never;
import org.dromara.quant.strategy.EntrySignal;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetryHub;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyDescriptor;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.spi.StrategyRuntimeExtension;
import org.dromara.quant.strategy.StrategyRuntimeExtensionCoordinator;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.StrategyRuntimeTestSnapshots;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.exchange.ExchangeGateway;
import java.util.function.Consumer;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

class DualHedgeStrategyPluginContractTest {
    private static final Instant KLINE_OPEN_TIME = Instant.parse("2026-11-25T00:00:00Z");

    @Test
    void dualHedgePluginIsRegisteredAsIndependentRuntimeAndKeepsBothLegSignals() {
        DualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(plugin));

        assertTrue(plugin instanceof StrategyRuntimeExtension);
        assertEquals(List.of(plugin), registry.runtimeExtensions());

        var evaluation = registry.require("dual_hedge_slope") instanceof DualHedgeStrategyPlugin dualPlugin
            ? dualPlugin.evaluateDualEntry("15m", KLINE_OPEN_TIME, new BigDecimal("102"),
                new BigDecimal("100"), Map.of()).orElseThrow()
            : null;

        assertTrue(evaluation != null);
        assertTrue(evaluation.entryApproved());
        assertTrue(evaluation.toSignal().openLong());
        assertTrue(evaluation.toSignal().openShort());

        var snapshot = new DualHedgeSlopeSignalEvaluator.MarketSnapshot(
            "BTCUSDT", "15m", KLINE_OPEN_TIME, new BigDecimal("100"),
            new BigDecimal("102"), KLINE_OPEN_TIME.plusSeconds(60),
            KLINE_OPEN_TIME.plusSeconds(60), false, false);
        var snapshotEvaluation = ((DualHedgeStrategyPlugin) registry.require("dual_hedge_slope"))
            .evaluateDualEntry(snapshot, Map.of()).orElseThrow();
        assertEquals(new BigDecimal("102"), snapshotEvaluation.currentPrice());
        assertTrue(snapshotEvaluation.toSignal().openLong());
        assertTrue(snapshotEvaluation.toSignal().openShort());
    }

    @Test
    void extensionFailsClosedWhenNewEntriesAreNotAllowedWithoutExplicitManagementMode() {
        DualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();

        assertThrows(IllegalStateException.class, () -> plugin.ensureRuntime(
            StrategyRuntimeTestSnapshots.instance(new QuantStrategyInstance()), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true)));
        assertThrows(IllegalStateException.class, () -> plugin.ensureRuntime(
            StrategyRuntimeTestSnapshots.instance(new QuantStrategyInstance()), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(true, false)));
        assertTrue(plugin.ensureRuntime(StrategyRuntimeTestSnapshots.instance(new QuantStrategyInstance()), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(true, true)));
    }

    @Test
    void coordinatorRejectsLegacyRuntimeEntryWithoutAdmission() {
        TestDualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(plugin)));

        assertThrows(IllegalStateException.class, () -> coordinator.ensureRuntime(plugin,
            StrategyRuntimeTestSnapshots.instance(new QuantStrategyInstance()), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of()));
        assertTrue(plugin.contexts.isEmpty());
    }

    @Test
    void coordinatorRejectsExtensionWithoutDeclaredPositionManagementCapability() {
        TestDualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();
        plugin.positionManagementSupported = false;
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(plugin)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(100L);
        instance.setCredentialId(200L);
        instance.setStrategySymbolId(300L);

        assertThrows(IllegalStateException.class, () -> coordinator.ensureRuntime(plugin, StrategyRuntimeTestSnapshots.instance(instance),
            StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(), new StrategyRuntimeExtension.RuntimeAdmission(true, true)));
        plugin.positionManagementSupported = true;
        assertThrows(IllegalStateException.class, () -> coordinator.ensureRuntime(plugin, StrategyRuntimeTestSnapshots.instance(instance),
            StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(), new StrategyRuntimeExtension.RuntimeAdmission(true, false)));
        assertTrue(plugin.contexts.isEmpty());
        assertEquals(0, plugin.closedResources.get());
    }

    @Test
    void coordinatorAllowsProtectionOnlyRuntimeWhenManagementCapabilityIsDeclared() {
        TestDualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();
        plugin.registerComputeLease = false;
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(plugin)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(99L);
        instance.setCredentialId(199L);
        instance.setStrategySymbolId(299L);

        assertTrue(coordinator.ensureRuntime(plugin, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true)));
        assertFalse(plugin.contexts.get(instance.getId()).canOpenEntries());
        coordinator.stopAll();
    }

    @Test
    void instanceContextsReleaseOnlyTheirOwnResourcesAndCloseIdempotently() {
        TestDualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(plugin)));
        QuantStrategyInstance first = new QuantStrategyInstance();
        first.setId(101L);
        first.setCredentialId(201L);
        first.setStrategySymbolId(301L);
        QuantStrategyInstance second = new QuantStrategyInstance();
        second.setId(102L);
        second.setCredentialId(201L);
        second.setStrategySymbolId(302L);

        assertTrue(coordinator.ensureRuntime(plugin, StrategyRuntimeTestSnapshots.instance(first), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(true, true)));
        assertTrue(coordinator.ensureRuntime(plugin, StrategyRuntimeTestSnapshots.instance(second), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(true, true)));
        assertEquals(2, plugin.contexts.size());

        assertTrue(coordinator.stopInstance(first.getId()));
        assertEquals(1, plugin.closedResources.get());
        assertEquals(1, plugin.contexts.size());
        assertTrue(coordinator.stopInstance(first.getId()));
        assertEquals(1, plugin.closedResources.get());

        coordinator.stopAll();
        assertEquals(2, plugin.closedResources.get());
        assertTrue(plugin.contexts.isEmpty());
    }

    @Test
    void failedRuntimeStartClosesResourcesRegisteredDuringInitialization() {
        TestDualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(plugin)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(103L);
        instance.setCredentialId(203L);
        instance.setStrategySymbolId(303L);
        plugin.failStart = true;

        assertThrows(IllegalStateException.class, () -> coordinator.ensureRuntime(plugin, StrategyRuntimeTestSnapshots.instance(instance),
            StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(), new StrategyRuntimeExtension.RuntimeAdmission(true, true)));
        assertEquals(1, plugin.closedResources.get());
        assertTrue(plugin.contexts.isEmpty());
    }

    @Test
    void instanceContextRejectsResourcesAfterCloseAndClosesInReverseOrder() {
        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(104L, 204L, 304L);
        java.util.List<Integer> closed = new java.util.ArrayList<>();
        context.register(() -> closed.add(1));
        context.register(() -> closed.add(2));

        context.close();
        context.close();

        assertEquals(List.of(2, 1), closed);
        assertTrue(context.isClosed());
        assertEquals(0, context.resourceCount());
        assertThrows(IllegalStateException.class, () -> context.register(() -> closed.add(3)));
        assertFalse(closed.contains(3));
    }

    @Test
    void coordinatorNotifiesExtensionWhenComputeLeaseIsLostWithoutClosingPositionResources() {
        TestDualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(plugin)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(105L);        instance.setCredentialId(205L);
        instance.setStrategySymbolId(305L);

        assertTrue(coordinator.ensureRuntime(plugin, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(true, true)));
        StrategyRuntimeInstanceContext context = plugin.contexts.get(instance.getId());
        TestEntryLease lease = new TestEntryLease();
        context.registerEntryLease(lease);

        coordinator.renewActiveRuntimeLeases();
        assertTrue(context.canOpenEntries());
        assertTrue(plugin.lostComputeLeaseInstances.isEmpty());

        lease.renewalSucceeds = false;
        coordinator.renewActiveRuntimeLeases();

        assertFalse(context.canOpenEntries());
        assertFalse(context.isClosed());
        assertTrue(plugin.lostComputeLeaseInstances.contains(instance.getId()));
        coordinator.renewActiveRuntimeLeases();
        assertEquals(1, plugin.lostComputeLeaseInstances.size());

        assertTrue(coordinator.ensureRuntime(plugin, StrategyRuntimeTestSnapshots.instance(instance), StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(true, true)));
        assertFalse(context.isClosed());
        assertEquals(0, plugin.closedResources.get());
        assertTrue(plugin.lostComputeLeaseInstances.contains(instance.getId()));

        coordinator.stopAll();
    }

    @Test
    void coordinatorRejectsEntryRuntimeWithoutComputeLease() {
        TestDualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();
        plugin.registerComputeLease = false;
        StrategyRuntimeExtensionCoordinator coordinator =
            new StrategyRuntimeExtensionCoordinator(new StrategyPluginRegistry(List.of(plugin)));
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(106L);
        instance.setCredentialId(206L);
        instance.setStrategySymbolId(306L);

        assertThrows(IllegalStateException.class, () -> coordinator.ensureRuntime(plugin, StrategyRuntimeTestSnapshots.instance(instance),
            StrategyRuntimeTestSnapshots.definition(new QuantStrategy()), Map.of(), new StrategyRuntimeExtension.RuntimeAdmission(true, true)));
        assertTrue(plugin.contexts.isEmpty());
        assertEquals(1, plugin.closedResources.get());
    }

    @Test
    void marketSubscriptionUsesSharedFifteenMinuteStreamAndRegistersItsLifecycle() throws Exception {
        MarketStreamHub hub = mock(MarketStreamHub.class);
        AutoCloseable subscription = mock(AutoCloseable.class);
        when(hub.subscribe(eq("TESTNET"), eq("BTCUSDT"), eq("15m"),
            any(), any())).thenReturn(subscription);
        DualHedgeMarketDataSubscription marketData = new DualHedgeMarketDataSubscription(hub);
        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(107L, 207L, 307L);
        Consumer<ExchangeGateway.MarketEvent> listener = ignored -> { };
        Consumer<Boolean> health = ignored -> { };

        marketData.subscribe(context, "TESTNET", "btcusdt", listener, health);

        verify(hub).subscribe(eq("TESTNET"), eq("BTCUSDT"), eq("15m"),
            any(), any());
        context.close();
        verify(subscription).close();
    }

    @Test
    void marketSubscriptionsKeepInstanceCallbacksAndHandlesIndependent() throws Exception {
        MarketStreamHub hub = mock(MarketStreamHub.class);
        @SuppressWarnings("unchecked")
        Consumer<ExchangeGateway.MarketEvent>[] listeners = new Consumer[2];
        @SuppressWarnings("unchecked")
        Consumer<Boolean>[] healthCallbacks = new Consumer[2];
        boolean[] active = new boolean[2];
        java.util.concurrent.atomic.AtomicInteger index = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(invocation -> {
            int current = index.getAndIncrement();
            listeners[current] = invocation.getArgument(3);
            healthCallbacks[current] = invocation.getArgument(4);
            healthCallbacks[current].accept(false);
            active[current] = true;
            return (AutoCloseable) () -> active[current] = false;
        }).when(hub).subscribe(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any(), any());
        DualHedgeMarketDataSubscription marketData = new DualHedgeMarketDataSubscription(hub);
        StrategyRuntimeInstanceContext first = new StrategyRuntimeInstanceContext(112L, 212L, 312L);
        StrategyRuntimeInstanceContext second = new StrategyRuntimeInstanceContext(113L, 213L, 313L);
        List<ExchangeGateway.MarketEvent> firstEvents = new java.util.ArrayList<>();
        List<ExchangeGateway.MarketEvent> secondEvents = new java.util.ArrayList<>();
        List<Boolean> firstHealth = new java.util.ArrayList<>();
        List<Boolean> secondHealth = new java.util.ArrayList<>();

        marketData.subscribe(first, "TESTNET", "BTCUSDT", firstEvents::add, firstHealth::add);
        marketData.subscribe(second, "TESTNET", "BTCUSDT", secondEvents::add, secondHealth::add);
        healthCallbacks[0].accept(true);
        healthCallbacks[1].accept(true);
        ExchangeGateway.MarketEvent event = new ExchangeGateway.MarketEvent(
            "KLINE", "BTCUSDT", "15m", BigDecimal.TEN, null, KLINE_OPEN_TIME, 3L,
            KLINE_OPEN_TIME, false);
        if (active[0]) listeners[0].accept(event);
        if (active[1]) listeners[1].accept(event);
        assertEquals(List.of(event), firstEvents);
        assertEquals(List.of(event), secondEvents);
        assertEquals(List.of(false, true), firstHealth);
        assertEquals(List.of(false, true), secondHealth);

        first.close();
        if (active[0]) listeners[0].accept(event);
        if (active[1]) listeners[1].accept(event);
        assertEquals(List.of(event), firstEvents);
        assertEquals(List.of(event, event), secondEvents);
        second.close();
    }

    @Test
    void marketSubscriptionSuppressesEventsUntilHealthyAndRejectsReplayOrStaleData() throws Exception {
        MarketStreamHub hub = mock(MarketStreamHub.class);
        @SuppressWarnings("unchecked")
        Consumer<ExchangeGateway.MarketEvent>[] eventConsumer = new Consumer[1];
        @SuppressWarnings("unchecked")
        Consumer<Boolean>[] healthConsumer = new Consumer[1];
        doAnswer(invocation -> {
            eventConsumer[0] = invocation.getArgument(3);
            healthConsumer[0] = invocation.getArgument(4);
            return (AutoCloseable) () -> { };
        }).when(hub).subscribe(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any(), any());
        DualHedgeMarketDataSubscription marketData = new DualHedgeMarketDataSubscription(hub);
        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(111L, 211L, 311L);
        List<ExchangeGateway.MarketEvent> received = new java.util.ArrayList<>();

        marketData.subscribe(context, "TESTNET", "BTCUSDT", received::add, ignored -> { });
        ExchangeGateway.MarketEvent live = new ExchangeGateway.MarketEvent(
            "KLINE", "BTCUSDT", "15m", BigDecimal.TEN, null, KLINE_OPEN_TIME, 1L,
            KLINE_OPEN_TIME, false);
        eventConsumer[0].accept(live);
        assertTrue(received.isEmpty());

        healthConsumer[0].accept(true);
        eventConsumer[0].accept(live);
        eventConsumer[0].accept(live.withStale(true));
        eventConsumer[0].accept(new ExchangeGateway.MarketEvent(
            "KLINE", "BTCUSDT", "15m", BigDecimal.TEN, null, KLINE_OPEN_TIME, 2L,
            KLINE_OPEN_TIME, true));
        assertEquals(List.of(live), received);

        healthConsumer[0].accept(false);
        eventConsumer[0].accept(live);
        assertEquals(List.of(live), received);
        context.close();
    }

    @Test
    void snapshotSubscriptionCombinesSamePeriodKlineAndFreshMarkForBothLegs() {
        MarketStreamHub hub = mock(MarketStreamHub.class);
        @SuppressWarnings("unchecked")
        Consumer<ExchangeGateway.MarketEvent>[] events = new Consumer[1];
        @SuppressWarnings("unchecked")
        Consumer<Boolean>[] health = new Consumer[1];
        doAnswer(invocation -> {
            events[0] = invocation.getArgument(3);
            health[0] = invocation.getArgument(4);
            return (AutoCloseable) () -> { };
        }).when(hub).subscribe(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any(), any());
        DualHedgeMarketDataSubscription subscription = new DualHedgeMarketDataSubscription(hub);
        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(114L, 214L, 314L);
        List<DualHedgeSlopeSignalEvaluator.MarketSnapshot> snapshots = new java.util.ArrayList<>();
        subscription.subscribeSnapshots(context, "TESTNET", "BTCUSDT", snapshots::add, ignored -> { });
        health[0].accept(true);

        ExchangeGateway.Kline kline = new ExchangeGateway.Kline(KLINE_OPEN_TIME,
            KLINE_OPEN_TIME.plusSeconds(15 * 60L), new BigDecimal("100"),
            new BigDecimal("103"), new BigDecimal("99"), new BigDecimal("102"),
            BigDecimal.ONE, false);
        events[0].accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "15m",
            null, kline, KLINE_OPEN_TIME, null, KLINE_OPEN_TIME, false));
        assertTrue(snapshots.isEmpty());
        events[0].accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",
            new BigDecimal("102"), null, KLINE_OPEN_TIME.plusSeconds(60), null,
            KLINE_OPEN_TIME.plusSeconds(60), false));
        assertEquals(1, snapshots.size());
        events[0].accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",
            new BigDecimal("101"), null, KLINE_OPEN_TIME.plusSeconds(30), null,
            KLINE_OPEN_TIME.plusSeconds(61), false));
        assertEquals(1, snapshots.size());
        assertEquals(new BigDecimal("102"), snapshots.get(0).markPrice());
        var evaluation = DualHedgeSlopeSignalEvaluator.evaluateLive(snapshots.get(0), Map.of()).orElseThrow();
        var signal = evaluation.toSignal();
        assertTrue(signal.openLong());
        assertTrue(signal.openShort());
        assertEquals(new BigDecimal("102"), signal.decisionPrice());
        assertEquals(new BigDecimal("100"), signal.referenceOpenPrice());

        ExchangeGateway.Kline nextKline = new ExchangeGateway.Kline(
            KLINE_OPEN_TIME.plusSeconds(15 * 60L), KLINE_OPEN_TIME.plusSeconds(30 * 60L),
            new BigDecimal("105"), new BigDecimal("106"), new BigDecimal("104"),
            new BigDecimal("105"), BigDecimal.ONE, false);
        events[0].accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "15m",
            null, nextKline, nextKline.openTime(), null, nextKline.openTime(), false));
        assertEquals(1, snapshots.size());
        events[0].accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",            new BigDecimal("106"), null, nextKline.openTime().plusSeconds(1), null,
            nextKline.openTime().plusSeconds(1), false));
        assertEquals(2, snapshots.size());
        assertEquals(new BigDecimal("105"), snapshots.get(1).klineOpenPrice());
        assertEquals(new BigDecimal("106"), snapshots.get(1).markPrice());

        health[0].accept(false);
        events[0].accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",
            new BigDecimal("107"), null, nextKline.openTime().plusSeconds(2), null,
            nextKline.openTime().plusSeconds(2), false));
        assertEquals(2, snapshots.size());
        health[0].accept(true);
        events[0].accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",
            new BigDecimal("108"), null, nextKline.openTime().plusSeconds(3), null,
            nextKline.openTime().plusSeconds(3), false));
        assertEquals(3, snapshots.size());
        context.close();
    }

    @Test
    void marketSubscriptionMapsPaperToLiveAndRejectsUnknownRunModes() throws Exception {
        MarketStreamHub hub = mock(MarketStreamHub.class);
        AutoCloseable subscription = mock(AutoCloseable.class);
        when(hub.subscribe(eq("LIVE"), eq("BTCUSDT"), eq("15m"), any(), any()))
            .thenReturn(subscription);
        DualHedgeMarketDataSubscription marketData = new DualHedgeMarketDataSubscription(hub);
        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(109L, 209L, 309L);

        marketData.subscribe(context, "PAPER", "btcusdt", ignored -> { }, ignored -> { });
        verify(hub).subscribe(eq("LIVE"), eq("BTCUSDT"), eq("15m"), any(), any());
        context.close();
        verify(subscription).close();

        StrategyRuntimeInstanceContext invalidContext = new StrategyRuntimeInstanceContext(110L, 210L, 310L);
        assertThrows(IllegalArgumentException.class,
            () -> marketData.subscribe(invalidContext, "UNKNOWN", "BTCUSDT", ignored -> { }, ignored -> { }));
        assertEquals(0, invalidContext.resourceCount());
    }

    @Test
    void marketSubscriptionClosesHandleWhenInstanceContextAlreadyClosed() throws Exception {
        MarketStreamHub hub = mock(MarketStreamHub.class);
        AutoCloseable subscription = mock(AutoCloseable.class);
        when(hub.subscribe(eq("LIVE"), eq("ETHUSDT"), eq("15m"),
            any(), any())).thenReturn(subscription);
        DualHedgeMarketDataSubscription marketData = new DualHedgeMarketDataSubscription(hub);
        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(108L, 208L, 308L);
        context.close();

        assertThrows(IllegalStateException.class,
            () -> marketData.subscribe(context, "LIVE", "ETHUSDT", ignored -> { }, ignored -> { }));
        verify(subscription).close();
    }

    @Test
    void signalSessionPublishesTelemetryWithoutComputeLeaseAndGatesEntryCallback() throws Exception {
        MarketStreamHub hub = mock(MarketStreamHub.class);
        @SuppressWarnings("unchecked")
        Consumer<ExchangeGateway.MarketEvent>[] events = new Consumer[1];
        @SuppressWarnings("unchecked")
        Consumer<Boolean>[] health = new Consumer[1];
        doAnswer(invocation -> {
            events[0] = invocation.getArgument(3);
            health[0] = invocation.getArgument(4);
            return (AutoCloseable) () -> { };
        }).when(hub).subscribe(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any(), any());

        StrategySlopeTelemetryHub telemetryHub = new StrategySlopeTelemetryHub();
        List<org.dromara.quant.runtime.telemetry.StrategySlopeTelemetry> telemetryEvents = new java.util.ArrayList<>();
        AutoCloseable telemetrySubscription = telemetryHub.subscribe(100L, 221L, telemetryEvents::add);
        DualHedgeSignalSession session = new DualHedgeSignalSession(new DualHedgeMarketDataSubscription(hub), telemetryHub);
        TestDualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();
        StrategyRuntimeInstanceContext missingLease = new StrategyRuntimeInstanceContext(120L, 221L, 320L);
        List<DualHedgeSignalSession.EvaluatedSnapshot> missingLeaseEntries = new java.util.ArrayList<>();
        session.start(plugin, missingLease, 100L, "TESTNET", "BTCUSDT", Map.of(),
            missingLeaseEntries::add, ignored -> { });
        assertEquals(1, missingLease.resourceCount());
        health[0].accept(true);
        ExchangeGateway.Kline noLeaseKline = new ExchangeGateway.Kline(KLINE_OPEN_TIME,
            KLINE_OPEN_TIME.plusSeconds(15 * 60L), new BigDecimal("100"),
            new BigDecimal("103"), new BigDecimal("99"), new BigDecimal("102"),
            BigDecimal.ONE, false);
        events[0].accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "15m",
            null, noLeaseKline, KLINE_OPEN_TIME, null, KLINE_OPEN_TIME, false));
        events[0].accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",
            new BigDecimal("102"), null, KLINE_OPEN_TIME.plusSeconds(1), null,
            KLINE_OPEN_TIME.plusSeconds(1), false));
        assertTrue(missingLeaseEntries.isEmpty());
        assertFalse(telemetryEvents.isEmpty());
        var noLeaseTelemetry = telemetryEvents.getLast();
        assertEquals(120L, noLeaseTelemetry.instanceId());
        assertEquals(new BigDecimal("102"), noLeaseTelemetry.currentPrice());
        assertEquals(new BigDecimal("100"), noLeaseTelemetry.referenceOpenPrice());
        assertTrue(noLeaseTelemetry.slopeReady());
        assertTrue(noLeaseTelemetry.entryApproved());
        assertTrue(noLeaseTelemetry.degrees().compareTo(noLeaseTelemetry.entryThreshold()) > 0);
        assertEquals("RUNTIME", noLeaseTelemetry.dataSource());
        session.stop(missingLease);
        missingLease.close();
        assertEquals(0, missingLease.resourceCount());

        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(121L, 221L, 321L);
        TestEntryLease lease = new TestEntryLease();
        context.registerEntryLease(lease);
        List<DualHedgeSignalSession.EvaluatedSnapshot> received = new java.util.ArrayList<>();
        List<Boolean> healthStates = new java.util.ArrayList<>();
        session.start(plugin, context, 100L, "TESTNET", "BTCUSDT", Map.of(), received::add, healthStates::add);
        int registeredResources = context.resourceCount();
        assertThrows(IllegalStateException.class, () -> session.start(plugin, context, 100L,
            "TESTNET", "BTCUSDT", Map.of(), received::add, healthStates::add));
        assertEquals(registeredResources, context.resourceCount());
        ExchangeGateway.Kline kline = new ExchangeGateway.Kline(KLINE_OPEN_TIME,
            KLINE_OPEN_TIME.plusSeconds(15 * 60L), new BigDecimal("100"),
            new BigDecimal("103"), new BigDecimal("99"), new BigDecimal("102"),
            BigDecimal.ONE, false);

        events[0].accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",
            new BigDecimal("102"), null, KLINE_OPEN_TIME.plusSeconds(1), null,
            KLINE_OPEN_TIME.plusSeconds(1), false));
        assertTrue(received.isEmpty());

        health[0].accept(true);
        events[0].accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "15m",
            null, kline, KLINE_OPEN_TIME, null, KLINE_OPEN_TIME, false));
        events[0].accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",
            new BigDecimal("102"), null, KLINE_OPEN_TIME.plusSeconds(2), null,
            KLINE_OPEN_TIME.plusSeconds(2), false));
        assertEquals(1, received.size());
        assertTrue(received.get(0).evaluation().toSignal().openLong());
        assertTrue(received.get(0).evaluation().toSignal().openShort());
        assertEquals(received.get(0).snapshot().markPrice(),
            received.get(0).evaluation().toSignal().decisionPrice());

        health[0].accept(false);
        events[0].accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",
            new BigDecimal("103"), null, KLINE_OPEN_TIME.plusSeconds(3), null,
            KLINE_OPEN_TIME.plusSeconds(3), false));
        assertEquals(1, received.size());

        health[0].accept(true);
        events[0].accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",
            new BigDecimal("100.5"), null, KLINE_OPEN_TIME.plusSeconds(4), null,
            KLINE_OPEN_TIME.plusSeconds(4), false));
        assertEquals(2, received.size());
        assertFalse(received.get(1).evaluation().entryApproved());
        assertFalse(received.get(1).evaluation().toSignal().openLong());
        assertFalse(received.get(1).evaluation().toSignal().openShort());

        lease.renewalSucceeds = false;
        assertFalse(context.renewEntryLeases());
        events[0].accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",
            new BigDecimal("104"), null, KLINE_OPEN_TIME.plusSeconds(5), null,
            KLINE_OPEN_TIME.plusSeconds(5), false));
        assertEquals(2, received.size());
        assertFalse(context.canOpenEntries());

        var latestTelemetry = telemetryEvents.getLast();
        assertEquals(100L, latestTelemetry.strategyId());
        assertEquals(121L, latestTelemetry.instanceId());
        assertEquals(221L, latestTelemetry.credentialId());
        assertEquals("BTCUSDT", latestTelemetry.symbol());
        assertEquals("15m", latestTelemetry.interval());
        assertEquals(new BigDecimal("104"), latestTelemetry.currentPrice());
        assertEquals(new BigDecimal("100"), latestTelemetry.referenceOpenPrice());
        assertTrue(latestTelemetry.slopeReady());
        assertTrue(latestTelemetry.sequence() > 1L);
        assertEquals("RUNTIME", latestTelemetry.dataSource());

        session.stop(context);
        context.close();
        telemetrySubscription.close();
    }

    @Test
    void signalSessionCanStopIndependentlyWithoutReleasingComputeLeaseOrLeakingSubscription() throws Exception {
        MarketStreamHub hub = mock(MarketStreamHub.class);
        @SuppressWarnings("unchecked")
        Consumer<ExchangeGateway.MarketEvent>[] events = new Consumer[1];
        @SuppressWarnings("unchecked")
        Consumer<Boolean>[] health = new Consumer[1];
        AutoCloseable subscription = mock(AutoCloseable.class);
        doAnswer(invocation -> {
            events[0] = invocation.getArgument(3);
            health[0] = invocation.getArgument(4);
            return subscription;
        }).when(hub).subscribe(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any(), any());

        DualHedgeSignalSession session = new DualHedgeSignalSession(new DualHedgeMarketDataSubscription(hub),
            mock(org.dromara.quant.runtime.telemetry.StrategySlopeTelemetryHub.class));
        TestDualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();
        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(122L, 222L, 322L);
        context.registerEntryLease(new TestEntryLease());
        List<DualHedgeSignalSession.EvaluatedSnapshot> received = new java.util.ArrayList<>();
        session.start(plugin, context, 100L, "TESTNET", "BTCUSDT", Map.of(), received::add, ignored -> { });
        health[0].accept(true);

        session.stop(context);
        assertTrue(context.canOpenEntries());
        ExchangeGateway.Kline kline = new ExchangeGateway.Kline(KLINE_OPEN_TIME,
            KLINE_OPEN_TIME.plusSeconds(15 * 60L), new BigDecimal("100"),
            new BigDecimal("103"), new BigDecimal("99"), new BigDecimal("102"),
            BigDecimal.ONE, false);
        events[0].accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "15m",
            null, kline, KLINE_OPEN_TIME, null, KLINE_OPEN_TIME, false));
        events[0].accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m",
            new BigDecimal("102"), null, KLINE_OPEN_TIME.plusSeconds(2), null,
            KLINE_OPEN_TIME.plusSeconds(2), false));
        assertTrue(received.isEmpty());

        context.close();
        verify(subscription).close();
    }

    @Test
    void dualHedgePluginRejectsPublicSingleDirectionEntryAndExitPaths() {
        DualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();
        StrategyContext context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ONE,
            BigDecimal.ONE, BigDecimal.ONE, KLINE_OPEN_TIME, false, KLINE_OPEN_TIME,
            BigDecimal.ONE, BigDecimal.ONE);

        assertThrows(UnsupportedOperationException.class, () -> plugin.evaluateEntry(context));
        assertThrows(UnsupportedOperationException.class, () -> plugin.evaluateEntry(context, Map.of()));
        assertThrows(UnsupportedOperationException.class, () -> plugin.evaluateExit(context));
        assertThrows(UnsupportedOperationException.class, () -> plugin.evaluateExit(context, Map.of()));
    }

    private static final class TestEntryLease implements StrategyRuntimeInstanceContext.EntryLease {
        private volatile boolean renewalSucceeds = true;
        private volatile boolean closed;

        @Override
        public boolean renew() {
            return renewalSucceeds && !closed;
        }

        @Override
        public boolean isValid() {
            return renewalSucceeds && !closed;
        }

        @Override
        public void requireCurrent() {
            if (!isValid()) {                throw new IllegalStateException("计算租约失效");
            }
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class TestDualHedgeStrategyPlugin implements DualHedgeStrategyPlugin {
        @Override
        public StrategyDescriptor descriptor() {
            return new StrategyDescriptor("dual_hedge_slope", "1.0", "双向斜率策略");
        }

        @Override
        public void validateConfig(Map<String, Object> params) {
            DualHedgeSlopeSignalEvaluator.entryAngleDegrees(params);
            DualHedgeSlopeSignalEvaluator.marginRatio(params);
        }

        @Override
        public Optional<StrategyRuntimeExtension.RuntimeAdmission> inspectRuntimeAdmission(
            Long instanceId, boolean tradingAllowed) {
            return Optional.of(new StrategyRuntimeExtension.RuntimeAdmission(tradingAllowed, true));
        }

        @Override
        public Optional<DualHedgeSlopeSignalEvaluator.LiveEvaluation> evaluateDualEntry(
            String interval, Instant klineOpenTime, BigDecimal currentPrice,
            BigDecimal referenceOpenPrice, Map<String, Object> params) {
            return DualHedgeSlopeSignalEvaluator.evaluateLive(interval, klineOpenTime,
                currentPrice, referenceOpenPrice, params);
        }

        private final Map<Long, StrategyRuntimeInstanceContext> contexts = new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.concurrent.atomic.AtomicInteger closedResources = new java.util.concurrent.atomic.AtomicInteger();
        private volatile boolean failStart;
        private volatile boolean registerComputeLease = true;
        private volatile boolean positionManagementSupported = true;
        private final java.util.Set<Long> lostComputeLeaseInstances = java.util.concurrent.ConcurrentHashMap.newKeySet();

        @Override
        public boolean supportsPositionManagement() {
            return positionManagementSupported;
        }

        @Override
        public boolean ensureRuntime(org.dromara.quant.strategy.spi.StrategyRuntimeInstanceSnapshot instance, org.dromara.quant.strategy.spi.StrategyRuntimeDefinitionSnapshot strategy,
                                     Map<String, Object> params) {
            return true;
        }

        @Override
        public boolean ensureRuntime(org.dromara.quant.strategy.spi.StrategyRuntimeInstanceSnapshot instance, org.dromara.quant.strategy.spi.StrategyRuntimeDefinitionSnapshot strategy,
                                     Map<String, Object> params, RuntimeAdmission admission,
                                     StrategyRuntimeInstanceContext context) {
            contexts.put(instance.id(), context);
            context.register(closedResources::incrementAndGet);
            if (registerComputeLease && admission.allowNewEntries()) {
                context.registerEntryLease(new TestEntryLease());
            }
            if (failStart) {
                throw new IllegalStateException("启动失败");
            }
            return true;
        }

        @Override
        public void stopInstance(Long instanceId) {
            contexts.remove(instanceId);
        }

        @Override
        public void stopAll() {
            contexts.clear();
        }

        @Override
        public void onComputeLeaseLost(Long instanceId) {
            lostComputeLeaseInstances.add(instanceId);
        }
    }

    @Test
    void stoppedInstanceGetsReadOnlySlopeAndRuntimeStillHasPriority() throws Exception {
        MarketStreamHub market = mock(MarketStreamHub.class);
        QuantStrategySymbolMapper bindings = mock(QuantStrategySymbolMapper.class);
        QuantSymbolMapper symbols = mock(QuantSymbolMapper.class);
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        StrategySlopeTelemetryHub telemetry = new StrategySlopeTelemetryHub();
        DualHedgeSlopeMonitorService service = new DualHedgeSlopeMonitorService(
            new DualHedgeMarketDataSubscription(market), telemetry, bindings, symbols, new QuantProperties(), gateway);
        QuantStrategy strategy = new QuantStrategy();
        strategy.setId(1L);
        strategy.setPluginCode("dual_hedge_slope");
        QuantStrategySymbol binding = new QuantStrategySymbol();
        binding.setSymbolId(3L);
        binding.setStatus("0");
        QuantSymbol symbol = new QuantSymbol();
        symbol.setSymbol("ONDOUSDT");
        symbol.setStatus("0");
        when(bindings.selectList(any())).thenReturn(List.of(binding));
        when(symbols.selectById(3L)).thenReturn(symbol);

        @SuppressWarnings("unchecked")
        Consumer<ExchangeGateway.MarketEvent>[] events = new Consumer[1];
        @SuppressWarnings("unchecked")
        Consumer<Boolean>[] health = new Consumer[1];
        AutoCloseable subscription = mock(AutoCloseable.class);
        when(market.subscribe(eq("TESTNET"), eq("ONDOUSDT"), eq("15m"), any(), any())).thenAnswer(call -> {
            events[0] = call.getArgument(3);
            health[0] = call.getArgument(4);
            return subscription;
        });
        List<StrategySlopeTelemetry> received = new ArrayList<>();
        try (AutoCloseable listener = telemetry.subscribe(1L, 2L, received::add)) {
            AutoCloseable first = service.subscribe(strategy, new RuntimeCredentialSnapshot(2L, "TESTNET", "0", 1L), "1m");
            AutoCloseable second = service.subscribe(strategy, new RuntimeCredentialSnapshot(2L, "TESTNET", "0", 1L), "15m");
            verify(market, times(1)).subscribe(eq("TESTNET"), eq("ONDOUSDT"), eq("15m"), any(), any());
            assertEquals("MONITOR", received.getLast().dataSource());
            assertFalse(received.getLast().slopeReady());
            health[0].accept(true);
            Instant now = Instant.now();
            Instant bar = Instant.ofEpochSecond(now.getEpochSecond() / 900 * 900);
            ExchangeGateway.Kline kline = new ExchangeGateway.Kline(bar, bar.plusSeconds(900), new BigDecimal("100"),
                new BigDecimal("103"), new BigDecimal("99"), new BigDecimal("102"), BigDecimal.ONE, false);
            events[0].accept(new ExchangeGateway.MarketEvent("KLINE", "ONDOUSDT", "15m", null, kline, now, null, now, false));
            events[0].accept(new ExchangeGateway.MarketEvent("MARK", "ONDOUSDT", "15m", new BigDecimal("102"), null, now, null, now, false));
            StrategySlopeTelemetry value = received.getLast();
            assertTrue(value.slopeReady());
            assertEquals("MONITOR", value.dataSource());
            assertNull(value.instanceId());
            assertFalse(value.entryApproved());
            assertEquals(new BigDecimal("102"), value.currentPrice());
            assertEquals(new BigDecimal("63.43"), value.degrees());
            assertEquals("MARK", value.displaySource());

            telemetry.registerRuntime(1L, 2L, "ONDOUSDT", "15m", 4L);
            int count = received.size();
            events[0].accept(new ExchangeGateway.MarketEvent("MARK", "ONDOUSDT", "15m", new BigDecimal("103"), null, now.plusMillis(1), null, now, false));
            assertEquals(count, received.size());
            assertEquals("RUNTIME", received.getLast().dataSource());
            telemetry.unregisterRuntime(1L, 2L, "ONDOUSDT", "15m", 4L);
            events[0].accept(new ExchangeGateway.MarketEvent("MARK", "ONDOUSDT", "15m", new BigDecimal("104"), null, now.plusMillis(2), null, now, false));
            assertEquals("MONITOR", received.getLast().dataSource());
            assertTrue(received.getLast().slopeReady());
            health[0].accept(false);
            assertFalse(received.getLast().slopeReady());
            assertNull(received.getLast().currentPrice());
            first.close();
            verify(subscription, never()).close();
            second.close();
            verify(subscription, times(1)).close();
            int afterClose = received.size();
            health[0].accept(true);
            events[0].accept(new ExchangeGateway.MarketEvent("MARK", "ONDOUSDT", "15m", new BigDecimal("105"), null, now.plusMillis(3), null, now, false));
            assertEquals(afterClose, received.size());
        } finally {
            service.close();
        }
    }
}