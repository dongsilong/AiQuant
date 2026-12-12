package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.strategy.StrategyRuntimeInstanceContext;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("dev")
class DualHedgeSignalSessionTest {

    @Test
    void stopReleasesOnlySignalSubscriptionAndContextCloseDoesNotCloseItTwice() throws Exception {
        DualHedgeMarketDataSubscription marketData = mock(DualHedgeMarketDataSubscription.class);
        AutoCloseable subscription = mock(AutoCloseable.class);
        when(marketData.subscribeSnapshots(any(), anyString(), anyString(), any(), any()))
            .thenReturn(subscription);
        DualHedgeSignalSession session = new DualHedgeSignalSession(marketData);
        StrategyRuntimeInstanceContext context = contextWithLease();

        session.start(mock(DualHedgeStrategyPlugin.class), context, "TESTNET", "BTCUSDT",
            Map.of(), ignored -> { }, ignored -> { });
        session.stop(context);
        context.close();

        verify(subscription, times(1)).close();
    }

    @Test
    void stoppingUnknownSessionIsSafe() {
        DualHedgeSignalSession session = new DualHedgeSignalSession(
            mock(DualHedgeMarketDataSubscription.class));

        assertDoesNotThrow(() -> session.stop(null));
        assertDoesNotThrow(() -> session.stop(new StrategyRuntimeInstanceContext(10L, 20L, 30L)));
    }

    @Test
    void duplicateStartForSameContextIsRejected() throws Exception {
        DualHedgeMarketDataSubscription marketData = mock(DualHedgeMarketDataSubscription.class);
        AutoCloseable subscription = mock(AutoCloseable.class);
        when(marketData.subscribeSnapshots(any(), anyString(), anyString(), any(), any()))
            .thenReturn(subscription);
        DualHedgeSignalSession session = new DualHedgeSignalSession(marketData);
        StrategyRuntimeInstanceContext context = contextWithLease();
        DualHedgeStrategyPlugin plugin = mock(DualHedgeStrategyPlugin.class);

        session.start(plugin, context, "TESTNET", "BTCUSDT", Map.of(), ignored -> { }, ignored -> { });
        assertThrows(IllegalStateException.class,
            () -> session.start(plugin, context, "TESTNET", "BTCUSDT", Map.of(), ignored -> { }, ignored -> { }));

        session.stop(context);
        context.close();
        verify(subscription, times(1)).close();
    }

    private StrategyRuntimeInstanceContext contextWithLease() {
        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(10L, 20L, 30L);
        StrategyRuntimeInstanceContext.EntryLease lease = mock(StrategyRuntimeInstanceContext.EntryLease.class);
        when(lease.isValid()).thenReturn(true);
        when(lease.epoch()).thenReturn(1L);
        context.registerEntryLease(lease);
        return context;
    }
}
