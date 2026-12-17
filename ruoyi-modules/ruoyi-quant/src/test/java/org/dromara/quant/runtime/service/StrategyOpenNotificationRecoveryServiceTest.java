package org.dromara.quant.runtime.service;

import org.dromara.quant.execution.ConfirmedOpenExecution;
import org.dromara.quant.notification.StrategyOpenNotification;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.util.QuantJsonMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class StrategyOpenNotificationRecoveryServiceTest {
    @Test
    void keepsSnapshotWhenOutboxWriteFailsAndClearsItAfterRetrySucceeds() throws Exception {
        var stateService = mock(StrategyPositionStateService.class);
        var notificationService = mock(StrategyTradeNotificationCapability.class);
        var state = new QuantStrategyPositionState();
        state.setInstanceId(30L);
        state.setPositionId(40L);
        state.setPositionCycleKey("cycle-1");
        String snapshot = QuantJsonMapper.writeMap(notification().toMap());
        state.setOpenNotificationSnapshot(snapshot);
        when(stateService.findPendingOpenNotificationsAfter(null)).thenReturn(List.of(state));
        when(notificationService.enqueueOpen(any())).thenReturn(false, true);
        when(stateService.clearOpenNotificationSnapshot(state, snapshot)).thenReturn(true);
        var recovery = new StrategyOpenNotificationRecoveryService(stateService, notificationService);

        recovery.recoverPendingOpenNotifications();
        assertEquals(snapshot, state.getOpenNotificationSnapshot());
        verify(stateService, never()).clearOpenNotificationSnapshot(any(), any());

        recovery.recoverPendingOpenNotifications();

        verify(stateService).clearOpenNotificationSnapshot(state, snapshot);
    }

    @Test
    void doesNotClearSnapshotUntilEveryLogicalOpenFactIsEnqueued() throws Exception {
        var stateService = mock(StrategyPositionStateService.class);
        var notificationService = mock(StrategyTradeNotificationCapability.class);
        var state = new QuantStrategyPositionState();
        state.setInstanceId(30L);
        state.setPositionId(40L);
        state.setPositionCycleKey("cycle-1");
        String snapshot = QuantJsonMapper.writeMap(StrategyOpenNotification.toSnapshotMap(
            List.of(notification("OPEN:1", 1L), notification("OPEN:2", 2L))));
        state.setOpenNotificationSnapshot(snapshot);
        when(stateService.findPendingOpenNotificationsAfter(null)).thenReturn(List.of(state));
        when(notificationService.enqueueOpen(any())).thenReturn(true, false);
        var recovery = new StrategyOpenNotificationRecoveryService(stateService, notificationService);

        recovery.recoverPendingOpenNotifications();

        verify(notificationService, times(2)).enqueueOpen(any());
        verify(stateService, never()).clearOpenNotificationSnapshot(any(), any());
    }

    @Test
    void continuesPastTheFirstFiftyRowsWhenEarlierFactsCannotBeEnqueued() throws Exception {
        var stateService = mock(StrategyPositionStateService.class);
        var notificationService = mock(StrategyTradeNotificationCapability.class);
        var firstPage = new java.util.ArrayList<QuantStrategyPositionState>();
        for (long id = 1; id <= 50; id++) {
            firstPage.add(state(id));
        }
        var laterState = state(51L);
        when(stateService.findPendingOpenNotificationsAfter(null)).thenReturn(firstPage);
        when(stateService.findPendingOpenNotificationsAfter(50L)).thenReturn(List.of(laterState));
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        when(notificationService.enqueueOpen(any())).thenAnswer(invocation -> attempts.incrementAndGet() == 51);
        when(stateService.clearOpenNotificationSnapshot(eq(laterState), any())).thenReturn(true);

        var recovery = new StrategyOpenNotificationRecoveryService(stateService, notificationService);
        recovery.recoverPendingOpenNotifications();

        verify(notificationService, times(50)).enqueueOpen(any());
        verify(stateService, never()).clearOpenNotificationSnapshot(any(), any());

        recovery.recoverPendingOpenNotifications();

        verify(notificationService, times(51)).enqueueOpen(any());
        verify(stateService).clearOpenNotificationSnapshot(eq(laterState), any());
    }

    private static QuantStrategyPositionState state(long id) throws Exception {
        var state = new QuantStrategyPositionState();
        state.setId(id);
        state.setInstanceId(30L);
        state.setPositionId(40L);
        state.setPositionCycleKey("cycle-" + id);
        state.setOpenNotificationSnapshot(QuantJsonMapper.writeMap(notification().toMap()));
        return state;
    }

    private static StrategyOpenNotification notification() {
        return notification("OPEN:42", 42L);
    }

    private static StrategyOpenNotification notification(String key, long orderId) {
        var execution = new ConfirmedOpenExecution(10L, 20L, 30L, 40L, key, "BTCUSDT", "LONG",
            "TESTNET", new BigDecimal("0.25"), null, new BigDecimal("0.25"), new BigDecimal("100"),
            Instant.parse("2026-12-17T12:00:00Z"), orderId, "client-" + orderId,
            ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER);
        return new StrategyOpenNotification(execution, "strategy", 5, new BigDecimal("0.2"), "entry",
            new BigDecimal("95"), 2, 1, false, new BigDecimal("0.1"), "待交易所确认", "HARD_STOP=95");
    }
}
