package org.dromara.quant.runtime.controller;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StrategyPositionPerformanceControllerTest {

    @Test
    void closesSubscriptionWhenCleanupWinsBeforeRegistration() {
        AtomicBoolean closed = new AtomicBoolean(true);
        AtomicReference<AutoCloseable> subscription = new AtomicReference<>();
        AtomicInteger closeCount = new AtomicInteger();
        AutoCloseable candidate = closeCount::incrementAndGet;

        StrategyPositionPerformanceController.registerSubscription(closed, subscription, candidate);

        assertEquals(1, closeCount.get());
        assertNull(subscription.get());
    }

    @Test
    void cancelsHeartbeatWhenCleanupWinsBeforeRegistration() {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            AtomicBoolean closed = new AtomicBoolean(true);
            AtomicReference<ScheduledFuture<?>> heartbeat = new AtomicReference<>();
            ScheduledFuture<?> candidate = scheduler.schedule(() -> { }, 1, TimeUnit.DAYS);

            StrategyPositionPerformanceController.registerHeartbeat(closed, heartbeat, candidate);

            assertTrue(candidate.isCancelled());
            assertNull(heartbeat.get());
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void cleanupClosesRegisteredSubscriptionAndClearsReference() throws Exception {
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicReference<AutoCloseable> subscription = new AtomicReference<>();
        AtomicInteger closeCount = new AtomicInteger();
        AutoCloseable candidate = closeCount::incrementAndGet;

        StrategyPositionPerformanceController.registerSubscription(closed, subscription, candidate);
        assertSame(candidate, subscription.get());

        closed.set(true);
        AutoCloseable active = subscription.getAndSet(null);
        if (active != null) active.close();

        assertEquals(1, closeCount.get());
        assertNull(subscription.get());
    }
}
