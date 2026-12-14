package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgePositionExitMonitor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DualHedgePositionMonitorSessionTest {

    @Test
    void startsDedicatedMarkSubscriptionForAnExistingManagedRuntime() {
        DualHedgeMarketDataSubscription subscription = mock(DualHedgeMarketDataSubscription.class);
        DualHedgePositionExitMonitor exitMonitor = mock(DualHedgePositionExitMonitor.class);
        StrategyRuntimeInstanceContext context = mock(StrategyRuntimeInstanceContext.class);
        when(context.instanceId()).thenReturn(7L);
        AtomicReference<Consumer<DualHedgeSlopeSignalEvaluator.MarketSnapshot>> listener = new AtomicReference<>();
        AtomicReference<Consumer<Boolean>> health = new AtomicReference<>();
        when(subscription.subscribeSnapshots(eq(context), eq("TESTNET"), eq("BTCUSDT"), any(), any()))
            .thenAnswer(invocation -> {
                listener.set(invocation.getArgument(3));
                health.set(invocation.getArgument(4));
                return (AutoCloseable) () -> { };
            });

        DualHedgePositionMonitorSession session =
            new DualHedgePositionMonitorSession(subscription, exitMonitor);

        org.junit.jupiter.api.Assertions.assertTrue(
            session.start(context, 8L, 9L, "TESTNET", "BTCUSDT"));

        verify(subscription).subscribeSnapshots(eq(context), eq("TESTNET"), eq("BTCUSDT"), any(), any());
        health.get().accept(true);
        DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot = new DualHedgeSlopeSignalEvaluator.MarketSnapshot(
            "BTCUSDT", "15m", Instant.parse("2026-12-13T00:00:00Z"),
            new BigDecimal("100"), new BigDecimal("106"),
            Instant.parse("2026-12-13T00:01:00Z"), Instant.parse("2026-12-13T00:01:01Z"), false, false);
        listener.get().accept(snapshot);
        verify(exitMonitor).onMarketSnapshot(7L, 8L, 9L, "BTCUSDT", snapshot);
    }
}
