package org.dromara.quant.runtime.controller;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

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
    void cleanupAndRegistrationCloseSubscriptionOnlyOnce() throws Exception {
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicReference<AutoCloseable> subscription = new AtomicReference<>();
        AtomicInteger closeCount = new AtomicInteger();
        AutoCloseable candidate = closeCount::incrementAndGet;

        StrategyPositionPerformanceController.registerSubscription(closed, subscription, candidate);
        assertSame(candidate, subscription.get());

        closed.set(true);
        AutoCloseable active = subscription.getAndSet(null);
        if (active != null) active.close();
        StrategyPositionPerformanceController.registerSubscription(closed, subscription, candidate);

        assertEquals(1, closeCount.get());
        assertNull(subscription.get());
    }
}
