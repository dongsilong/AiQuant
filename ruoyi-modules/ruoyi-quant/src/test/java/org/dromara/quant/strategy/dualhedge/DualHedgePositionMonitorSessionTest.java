package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.strategy.StrategyRuntimeInstanceContext;
import org.dromara.quant.strategy.hedge.service.DualHedgePositionExitMonitor;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DualHedgePositionMonitorSessionTest {

    @Test
    void subscribesBeforeAnyPositionExistsSoLaterEntriesAreAlsoMonitored() {
        DualHedgeMarketDataSubscription subscription = mock(DualHedgeMarketDataSubscription.class);
        DualHedgePositionExitMonitor exitMonitor = mock(DualHedgePositionExitMonitor.class);
        StrategyRuntimeInstanceContext context = mock(StrategyRuntimeInstanceContext.class);
        when(context.instanceId()).thenReturn(7L);
        when(subscription.subscribeSnapshots(eq(context), eq("TESTNET"), eq("BTCUSDT"), any(), any()))
            .thenReturn(() -> { });

        DualHedgePositionMonitorSession session =
            new DualHedgePositionMonitorSession(subscription, exitMonitor);

        org.junit.jupiter.api.Assertions.assertTrue(
            session.start(context, 8L, 9L, "TESTNET", "BTCUSDT"));

        verify(subscription).subscribeSnapshots(eq(context), eq("TESTNET"), eq("BTCUSDT"), any(), any());
        verifyNoInteractions(exitMonitor);
    }
}
