package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgePositionExitMonitor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DualHedgePositionMonitorSessionTest {
    final DualHedgeMarketDataSubscription subscription = mock(DualHedgeMarketDataSubscription.class);
    final DualHedgePositionExitMonitor monitor = mock(DualHedgePositionExitMonitor.class);
    final ExchangeGateway gateway = mock(ExchangeGateway.class);
    final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    final ScheduledFuture<?> future = mock(ScheduledFuture.class);
    final StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(7L, 9L, 3L);
    final AtomicReference<Consumer<ExchangeGateway.MarketEvent>> listener = new AtomicReference<>();
    final AtomicReference<Runnable> poll = new AtomicReference<>();

    @SuppressWarnings({"rawtypes", "unchecked"})
    void mockInstallation() {
        when(subscription.subscribeProtectionMarks(eq(context), eq("TESTNET"), eq("BTCUSDT"), any()))
            .thenAnswer(invocation -> {
                listener.set(invocation.getArgument(3));
                return (AutoCloseable) () -> {};
            });
        when(scheduler.scheduleWithFixedDelay(any(), eq(0L), eq(2L), eq(TimeUnit.SECONDS)))
            .thenAnswer(invocation -> {
                poll.set(invocation.getArgument(0));
                return (ScheduledFuture) future;
            });
    }

    void start() {
        mockInstallation();
        assertNotNull(new DualHedgePositionMonitorSession(subscription, monitor, gateway, new QuantProperties(), scheduler)
            .start(context, 8L, 9L, "TESTNET", "BTCUSDT"));
    }

    @Test
    void prewarmIsPublicOnlyUntilActivateAndNeverReplaysUnarmedMark() {
        mockInstallation();
        var prepared = new DualHedgePositionMonitorSession(subscription, monitor, gateway, new QuantProperties(), scheduler)
            .prepare(context, 8L, 9L, "TESTNET", "BTCUSDT");
        Instant now = Instant.now();
        listener.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.ONE, null, now, null, now, false));
        poll.get().run();
        verifyNoInteractions(monitor, gateway);
        assertTrue(prepared.matches(8L,9L,"TESTNET","BTCUSDT"));
        assertFalse(prepared.matches(8L,99L,"TESTNET","BTCUSDT"));
        assertFalse(prepared.matches(8L,9L,"LIVE","BTCUSDT"));
        assertTrue(prepared.activate().getAsBoolean());
        verify(monitor, never()).onMarketSnapshot(any(),any(),any(),any(),any());
        Instant newMark = Instant.now();
        listener.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.TEN, null, newMark, null, newMark, false));
        verify(monitor).onMarketSnapshot(eq(7L),eq(8L),eq(9L),eq("BTCUSDT"),argThat(s -> s.markPrice().equals(BigDecimal.TEN)));
        verify(subscription,times(1)).subscribeProtectionMarks(eq(context),eq("TESTNET"),eq("BTCUSDT"),any());
        context.close();
        assertFalse(prepared.activate().getAsBoolean());
    }

    @Test
    void closedInactivePrewarmDoesNotActivateOrReadPositions() {
        mockInstallation();
        var prepared = new DualHedgePositionMonitorSession(subscription, monitor, gateway, new QuantProperties(), scheduler)
            .prepare(context,8L,9L,"TESTNET","BTCUSDT");
        context.close();
        assertFalse(prepared.activate().getAsBoolean());
        poll.get().run();
        verifyNoInteractions(monitor,gateway);
        verify(future).cancel(false);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void flatBurstSkipsFurtherReadsUntilCommittedLinkOrScheduledProbe(boolean linked) {
        mockInstallation();
        var prepared = new DualHedgePositionMonitorSession(subscription, monitor, gateway, new QuantProperties(), scheduler)
            .prepare(context, 8L, 9L, "TESTNET", "BTCUSDT");
        assertTrue(prepared.activate().getAsBoolean());
        when(monitor.onMarketSnapshot(eq(7L), eq(8L), eq(9L), eq("BTCUSDT"), any())).thenReturn(true, false);
        var now = Instant.now().minusMillis(120);
        for (int i = 0; i < 100; i++) {
            listener.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.ONE, null,
                now.plusMillis(i), null, now.plusMillis(i), false));
        }
        verify(monitor, times(1)).onMarketSnapshot(any(), any(), any(), any(), any());
        if (linked) assertTrue(prepared.activate().getAsBoolean());
        else poll.get().run();
        for (int i = 100; i < 102; i++) {
            listener.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.TEN, null,
                now.plusMillis(i), null, now.plusMillis(i), false));
        }
        verify(monitor, times(3)).onMarketSnapshot(any(), any(), any(), any(), any());
        verify(subscription, times(1)).subscribeProtectionMarks(any(), any(), any(), any());
        context.close();
    }

    @Test
    void receivesFreshMarkWithoutAnyKlineAndRejectsReplayStaleDuplicateAndClosedScope() {
        start();
        Instant now = Instant.now();
        var event = new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", new BigDecimal("96"), null, now, null, now, false);
        listener.get().accept(event);
        listener.get().accept(event);
        listener.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.ONE, null, now.minusSeconds(60), null, now, false));
        listener.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.ONE, null, now.plusMillis(1), null, now, true));
        verify(monitor).onMarketSnapshot(eq(7L), eq(8L), eq(9L), eq("BTCUSDT"), argThat(s ->
            s.klineOpenTime() == null && s.markPrice().compareTo(new BigDecimal("96")) == 0));
        context.close();
        listener.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.ONE, null, Instant.now(), null, Instant.now(), false));
        verifyNoMoreInteractions(monitor);
        verify(future).cancel(false);
    }

    @Test
    void restFallbackRequiresOpenPositionAndUsesExchangeTimestamp() {
        when(monitor.hasOpenPositions(7L)).thenReturn(true);
        when(gateway.queryMarkPriceForProtection("TESTNET", "BTCUSDT")).thenAnswer(i ->
            new ExchangeGateway.PriceSnapshot("BTCUSDT", null, new BigDecimal("96"), Instant.now()));
        start();
        try {
            poll.get().run();
            verify(monitor, timeout(2000)).onMarketSnapshot(eq(7L), eq(8L), eq(9L), eq("BTCUSDT"), argThat(s ->
                s.klineOpenTime() == null && s.markPrice().compareTo(new BigDecimal("96")) == 0 && s.markEventTime() != null));
            verify(gateway).queryMarkPriceForProtection("TESTNET", "BTCUSDT");
        } finally {
            context.close();
        }
    }

    @Test
    void lateRawMarkUsesOriginalReceiptAgeForRestFallback() throws Exception {
        start();
        when(monitor.hasOpenPositions(7L)).thenReturn(true);
        when(gateway.queryMarkPriceForProtection("TESTNET", "BTCUSDT")).thenAnswer(i ->
            new ExchangeGateway.PriceSnapshot("BTCUSDT", null, BigDecimal.TEN, Instant.now()));
        try {
            Instant original = Instant.now().minusMillis(2_000);
            listener.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.TEN,
                null, original, null, original, false));
            verify(monitor).onMarketSnapshot(eq(7L), eq(8L), eq(9L), eq("BTCUSDT"), any());
            Thread.sleep(1_200);
            poll.get().run();
            verify(gateway, timeout(2_000)).queryMarkPriceForProtection("TESTNET", "BTCUSDT");
        } finally { context.close(); }
    }

    @Test
    void freshWebsocketSuppressesRestPolling() {
        start();
        Instant now = Instant.now();
        listener.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.TEN, null, now, null, now, false));
        poll.get().run();
        verify(gateway, never()).queryMarkPriceForProtection(anyString(), anyString());
        context.close();
    }
}
