package org.dromara.quant.market;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("dev")
class MarketStreamHubIsolationTest {
    @Test
    void independentProtectionMarkIsDeliveredDuringUnfinishedKlineRecoveryWithoutOpeningEntryGate() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var callback = new java.util.concurrent.atomic.AtomicReference<Consumer<ExchangeGateway.MarketEvent>>();
        CountDownLatch recoveryStarted = new CountDownLatch(1);
        CountDownLatch releaseHistory = new CountDownLatch(1);
        CountDownLatch protectionReceived = new CountDownLatch(1);
        AtomicInteger entryMarks = new AtomicInteger();
        AtomicInteger protectionMarks = new AtomicInteger();
        when(gateway.subscribeMarket(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any())).thenAnswer(call -> {
            callback.set(call.getArgument(3));
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        when(gateway.queryKlines(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), anyInt())).thenAnswer(call -> {
            recoveryStarted.countDown();
            releaseHistory.await(3, TimeUnit.SECONDS);
            return java.util.List.of();
        });
        var hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        try {
            hub.subscribe("TESTNET", "BTCUSDT", "15m", event -> {
                if ("MARK".equals(event.type())) entryMarks.incrementAndGet();
            }, ignored -> {});
            var subscription = hub.subscribeProtectionMarks("TESTNET", "BTCUSDT", "15m", event -> {
                protectionMarks.incrementAndGet();
                protectionReceived.countDown();
            });
            org.junit.jupiter.api.Assertions.assertTrue(recoveryStarted.await(2, TimeUnit.SECONDS));
            Instant now = Instant.now();
            callback.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.ONE,
                null, now, null, now, false));
            org.junit.jupiter.api.Assertions.assertTrue(protectionReceived.await(2, TimeUnit.SECONDS));
            assertEquals(0, entryMarks.get());
            assertEquals(1, protectionMarks.get());
            subscription.close();
            callback.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.TEN,
                null, Instant.now(), null, Instant.now(), false));
            assertEquals(1, protectionMarks.get());
            verify(gateway, times(1)).subscribeMarket(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any());
        } finally {
            releaseHistory.countDown();
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void lateProtectionSubscriberReceivesOriginalFreshMarkWithoutAnotherTickOrRestRecovery() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var callback = new java.util.concurrent.atomic.AtomicReference<Consumer<ExchangeGateway.MarketEvent>>();
        var recoveryStarted = new CountDownLatch(1);
        var releaseHistory = new CountDownLatch(1);
        var received = new java.util.concurrent.CompletableFuture<ExchangeGateway.MarketEvent>();
        when(gateway.subscribeMarket(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any())).thenAnswer(call -> {
            callback.set(call.getArgument(3));
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        when(gateway.queryKlines(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), anyInt())).thenAnswer(call -> {
            recoveryStarted.countDown(); releaseHistory.await(5, TimeUnit.SECONDS); return java.util.List.of();
        });
        var hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        try {
            hub.subscribe("TESTNET", "BTCUSDT", "15m", ignored -> {}, ignored -> {});
            org.junit.jupiter.api.Assertions.assertTrue(recoveryStarted.await(2, TimeUnit.SECONDS));
            Instant now = Instant.now();
            var mark = new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.TEN, null, now, null, now, false);
            callback.get().accept(mark);
            callback.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.ONE,
                null, now.minusMillis(50), null, now, false));
            hub.subscribeProtectionMarks("TESTNET", "BTCUSDT", "15m", received::complete);
            assertEquals(mark, received.get(2, TimeUnit.SECONDS));
            verify(gateway, times(1)).subscribeMarket(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any());
        } finally { releaseHistory.countDown(); hub.close(); scheduler.shutdownNow(); }
    }

    @Test
    void staleOrReplayedMarkCannotSeedLateProtectionConsumer() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var callback = new java.util.concurrent.atomic.AtomicReference<Consumer<ExchangeGateway.MarketEvent>>();
        var recoveryStarted = new CountDownLatch(1);
        var releaseHistory = new CountDownLatch(1);
        var received = new java.util.concurrent.CompletableFuture<ExchangeGateway.MarketEvent>();
        when(gateway.subscribeMarket(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any())).thenAnswer(call -> {
            callback.set(call.getArgument(3)); return mock(ExchangeGateway.MarketStreamSession.class);
        });
        when(gateway.queryKlines(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), anyInt())).thenAnswer(call -> {
            recoveryStarted.countDown(); releaseHistory.await(5, TimeUnit.SECONDS); return java.util.List.of();
        });
        var hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        try {
            hub.subscribe("TESTNET", "BTCUSDT", "15m", ignored -> {}, ignored -> {});
            org.junit.jupiter.api.Assertions.assertTrue(recoveryStarted.await(2, TimeUnit.SECONDS));
            Instant now = Instant.now();
            callback.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.ONE,
                null, now.minusSeconds(10), null, now.minusSeconds(10), false));
            callback.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.ONE,
                null, now, null, now, true));
            hub.subscribeProtectionMarks("TESTNET", "BTCUSDT", "15m", received::complete);
            org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.TimeoutException.class,
                () -> received.get(200, TimeUnit.MILLISECONDS));
            Instant current = Instant.now();
            var fresh = new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "15m", BigDecimal.TEN,
                null, current, null, current, false);
            callback.get().accept(fresh);
            assertEquals(fresh, received.get(2, TimeUnit.SECONDS));
        } finally { releaseHistory.countDown(); hub.close(); scheduler.shutdownNow(); }
    }

    @Test
    void lateProtectionMarkSubscriptionCannotPinReplayWatermarksOrQueueTradeCursors() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var properties = new QuantProperties();
        properties.getMarket().setReconnectDelaySeconds(10);
        when(gateway.queryKlines("BTCUSDT", "1m", 8)).thenAnswer(call -> history("1m"));
        when(gateway.subscribeMarket(eq("BTCUSDT"), eq("1m"), any()))
            .thenReturn(mock(ExchangeGateway.MarketStreamSession.class));
        var hub = new MarketStreamHub(gateway, scheduler, properties);
        var ready = new CountDownLatch(1);
        try {
            hub.subscribe("BTCUSDT", "1m", event -> {
                if ("KLINE_READY".equals(event.type())) ready.countDown();
            });
            org.junit.jupiter.api.Assertions.assertTrue(ready.await(3, TimeUnit.SECONDS));

            var streams = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(hub, "streams");
            Object stream = streams.values().iterator().next();
            var tradeCursors = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(stream, "consumedTradeIds");
            var klineCursors = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(stream, "consumedKlineOpens");
            Instant priorOpen = (Instant) org.springframework.test.util.ReflectionTestUtils.getField(stream, "lastKlineOpen");
            // Simulate one already consumed trade with a known upstream cursor before a late join.
            org.springframework.test.util.ReflectionTestUtils.setField(stream, "lastTradeId", 10L);
            // A normal listener that excludes TRADE must still consume internal boundary cursors.
            hub.subscribe("LIVE", "BTCUSDT", "1m", ignored -> {}, ignored -> {},
                event -> !"TRADE".equals(event.type()) && !"TRADE_CURSOR".equals(event.type()));
            hub.subscribeProtectionMarks("LIVE", "BTCUSDT", "1m", ignored -> {});

            var marks = (java.util.Set<?>) org.springframework.test.util.ReflectionTestUtils.getField(stream, "protectionMarkListeners");
            var listeners = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(stream, "listeners");
            Object markId = marks.iterator().next();
            var markConsumer = (StreamEventConsumer<?>) listeners.get(markId);
            assertEquals(false, tradeCursors.containsKey(markId));
            assertEquals(false, klineCursors.containsKey(markId));
            String before = markConsumer.statistics();

            long generation = (long) org.springframework.test.util.ReflectionTestUtils.getField(stream, "generation");
            Instant now = Instant.now();
            var boundaryTrade = new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.ONE,
                null, now, 11L, now, false);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(stream, "publishTradeCursor", generation, boundaryTrade);
            var nextOpen = priorOpen.plusSeconds(60);
            var nextKline = new ExchangeGateway.Kline(nextOpen, nextOpen.plusSeconds(60).minusMillis(1),
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, false);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(stream, "publishReplay", generation,
                new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null, nextKline, now, null, now, true));

            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while ((!tradeCursors.values().stream().allMatch(value -> Long.valueOf(11).equals(value))
                || !klineCursors.values().stream().allMatch(nextOpen::equals)
                || tradeCursors.size() != 2 || klineCursors.size() != 2) && System.nanoTime() < until) {
                Thread.sleep(5);
            }
            assertEquals(2, tradeCursors.size());
            assertEquals(2, klineCursors.size());
            org.junit.jupiter.api.Assertions.assertTrue(tradeCursors.values().stream().allMatch(value -> Long.valueOf(11).equals(value)));
            org.junit.jupiter.api.Assertions.assertTrue(klineCursors.values().stream().allMatch(nextOpen::equals));
            assertEquals(before, markConsumer.statistics(), "ordinary recovery markers must never occupy MARK queue");

            org.springframework.test.util.ReflectionTestUtils.setField(stream, "lastTradeId", 12L);
            org.springframework.test.util.ReflectionTestUtils.setField(stream, "lastKlineOpen", nextOpen.plusSeconds(60));
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(stream, "disconnect", new IllegalStateException("test"));
            // The ordinary consumed watermark still governs exact recovery; upstream receipt is not consumption.
            assertEquals(11L, org.springframework.test.util.ReflectionTestUtils.getField(stream, "lastTradeId"));
            assertEquals(nextOpen, org.springframework.test.util.ReflectionTestUtils.getField(stream, "lastKlineOpen"));
            verify(gateway, times(1)).subscribeMarket(eq("BTCUSDT"), eq("1m"), any());
        } finally {
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void protectionPriceSnapshotUsesOnlyRecentSamplesAtOrBeforeTriggerTime() {
        var history = new MarketStreamHub.ProtectionPriceHistory();
        Instant triggerTime = Instant.parse("2026-11-21T03:38:13.071Z");
        history.record("MARK", triggerTime.minusMillis(900), new BigDecimal("1583.19"));
        history.record("TRADE", triggerTime.minusMillis(80), new BigDecimal("1609.08"));
        history.record("MARK", triggerTime.plusMillis(10), new BigDecimal("1583.50"));
        history.record("TRADE", triggerTime.plusMillis(20), new BigDecimal("1610.00"));

        var snapshot = history.at(triggerTime);

        assertEquals(new BigDecimal("1583.19"), snapshot.markPrice());
        assertEquals(triggerTime.minusMillis(900), snapshot.markPriceTime());
        assertEquals(new BigDecimal("1609.08"), snapshot.contractTradePrice());
        assertEquals(triggerTime.minusMillis(80), snapshot.contractTradeTime());
        assertNull(history.at(triggerTime.plusSeconds(6)));
    }

    @Test
    void sameSymbolInLiveAndTestnetHasIndependentUpstreamAndReferenceReplay() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        var liveReplay = new java.util.concurrent.CopyOnWriteArrayList<BigDecimal>();
        var testReplay = new java.util.concurrent.CopyOnWriteArrayList<BigDecimal>();
        var ready = new CountDownLatch(4);
        var liveTicks = new CountDownLatch(1);
        var testTicks = new CountDownLatch(1);
        var liveConnected = new CountDownLatch(1);
        var testConnected = new CountDownLatch(1);
        var liveCallback = new java.util.concurrent.atomic.AtomicReference<Consumer<ExchangeGateway.MarketEvent>>();
        var testCallback = new java.util.concurrent.atomic.AtomicReference<Consumer<ExchangeGateway.MarketEvent>>();
        Instant open = Instant.now().minusSeconds(5);
        var liveHistory = java.util.List.of(new ExchangeGateway.Kline(open.minusSeconds(60), open.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE,
            BigDecimal.ONE, true), new ExchangeGateway.Kline(open, open.plusSeconds(60), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, false));
        var testHistory = liveHistory.stream().map(c -> new ExchangeGateway.Kline(c.openTime(), c.closeTime(), BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN,
            BigDecimal.ONE, c.closed())).toList();
        when(gateway.queryKlines("BTCUSDT", "1m", 8)).thenReturn(liveHistory);
        when(gateway.queryKlines("TESTNET", "BTCUSDT", "1m", 8)).thenReturn(testHistory);
        when(gateway.subscribeMarket(eq("BTCUSDT"), eq("1m"), any())).thenAnswer(invocation -> {
            liveCallback.set(invocation.getArgument(2));
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        when(gateway.subscribeMarket(eq("TESTNET"), eq("BTCUSDT"), eq("1m"), any())).thenAnswer(invocation -> {
            testCallback.set(invocation.getArgument(3));
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        var hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        try {
            hub.subscribe("LIVE", "BTCUSDT", "1m", event -> {
                if (event.replay() && event.kline() != null) {
                    liveReplay.add(event.kline().open());
                    ready.countDown();
                }
                if ("TRADE".equals(event.type()) && !event.replay()) {
                    liveTicks.countDown();
                }
                if ("CONNECTED".equals(event.type())) {
                    liveConnected.countDown();
                }
            }, ignored -> {
            });
            hub.subscribe("TESTNET", "BTCUSDT", "1m", event -> {
                if (event.replay() && event.kline() != null) {
                    testReplay.add(event.kline().open());
                    ready.countDown();
                }
                if ("TRADE".equals(event.type()) && !event.replay()) {
                    testTicks.countDown();
                }
                if ("CONNECTED".equals(event.type())) {
                    testConnected.countDown();
                }
            }, ignored -> {
            });
            org.junit.jupiter.api.Assertions.assertTrue(ready.await(2, TimeUnit.SECONDS));
            assertEquals(java.util.List.of(BigDecimal.ONE, BigDecimal.ONE), liveReplay);
            assertEquals(java.util.List.of(BigDecimal.TEN, BigDecimal.TEN), testReplay);
            // Both environments must deliver real-time ticks independently after REST reference recovery.
            for (var callback : java.util.List.of(liveCallback.get(), testCallback.get())) {
                callback.accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.ONE, null, Instant.now()));
                callback.accept(new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.ONE, null, Instant.now()));
            }
            org.junit.jupiter.api.Assertions.assertTrue(liveTicks.await(2, TimeUnit.SECONDS), "LIVE realtime tick missing");
            org.junit.jupiter.api.Assertions.assertTrue(testTicks.await(2, TimeUnit.SECONDS), "TESTNET realtime tick missing");
            org.junit.jupiter.api.Assertions.assertTrue(liveConnected.await(2, TimeUnit.SECONDS), "LIVE trading readiness missing after fresh MARK");
            org.junit.jupiter.api.Assertions.assertTrue(testConnected.await(2, TimeUnit.SECONDS), "TESTNET trading readiness missing after fresh MARK");
            verify(gateway, times(1)).subscribeMarket(eq("BTCUSDT"), eq("1m"), any());
            verify(gateway, times(1)).subscribeMarket(eq("TESTNET"), eq("BTCUSDT"), eq("1m"), any());
        } finally {
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void concurrentRecoveryAndQuietCheckShareTheSameKlineHistoryRead() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        var queryEntered = new CountDownLatch(1);
        var releaseQuery = new CountDownLatch(1);
        when(gateway.queryKlines("BTCUSDT", "1m", 8)).thenAnswer(invocation -> {
            queryEntered.countDown();
            org.junit.jupiter.api.Assertions.assertTrue(releaseQuery.await(3, TimeUnit.SECONDS));
            return history("1m");
        });
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        var hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        var queryExecutor = Executors.newSingleThreadExecutor();
        try {
            hub.subscribe("BTCUSDT", "1m", ignored -> { });
            org.junit.jupiter.api.Assertions.assertTrue(queryEntered.await(2, TimeUnit.SECONDS));

            var streams = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(hub, "streams");
            Object stream = streams.values().iterator().next();
            var reads = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(stream, "klineHistoryReads");
            var sharedRead = (java.util.concurrent.CompletableFuture<?>) reads.values().iterator().next();
            var joinedRead = queryExecutor.submit(() ->
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(stream, "queryHistoryShared", 1L, null, 8));

            long joinDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (sharedRead.getNumberOfDependents() == 0 && System.nanoTime() < joinDeadline) {
                Thread.sleep(5L);
            }
            org.junit.jupiter.api.Assertions.assertTrue(sharedRead.getNumberOfDependents() > 0,
                "the concurrent KLINE read did not join the in-flight recovery request");

            releaseQuery.countDown();
            assertEquals(2, ((java.util.List<?>) joinedRead.get(2, TimeUnit.SECONDS)).size());
            verify(gateway, times(1)).queryKlines("BTCUSDT", "1m", 8);
        } finally {
            releaseQuery.countDown();
            hub.close();
            scheduler.shutdownNow();
            queryExecutor.shutdownNow();
        }
    }

    @Test
    void periodSwitchRecoveryIsStaggeredAfterDecisionGateCloses() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        when(gateway.queryKlines("BTCUSDT", "1m", 8)).thenAnswer(invocation -> history("1m"));
        when(gateway.queryKlinesFrom(eq("BTCUSDT"), eq("1m"), any(), anyInt())).thenAnswer(invocation -> history("1m"));
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        var hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        var ready = new CountDownLatch(1);
        try {
            hub.subscribe("BTCUSDT", "1m", event -> {
                if ("KLINE_READY".equals(event.type())) {
                    ready.countDown();
                }
            });
            org.junit.jupiter.api.Assertions.assertTrue(ready.await(3, TimeUnit.SECONDS),
                "initial KLINE recovery did not finish");

            var streams = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(hub, "streams");
            Object stream = streams.values().iterator().next();
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(stream, "beginRecovery",
                "K线周期已切换，REST校验当前状态", null);

            verify(gateway, times(1)).queryKlines("BTCUSDT", "1m", 8);
            verify(gateway, timeout(3_500).atLeastOnce()).queryKlinesFrom(eq("BTCUSDT"), eq("1m"), any(), anyInt());
        } finally {
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void nextPeriodTradeBeforeKlineDoesNotStartRecoveryOrReachStrategy() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        Instant now = Instant.now();
        Instant currentOpen = now.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        Instant previousOpen = currentOpen.minusSeconds(60);
        var history = java.util.List.of(
            new ExchangeGateway.Kline(previousOpen.minusSeconds(60), previousOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true),
            new ExchangeGateway.Kline(previousOpen, currentOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true));
        when(gateway.queryKlines("BTCUSDT", "1m", 8)).thenReturn(history);
        var callback = new java.util.concurrent.atomic.AtomicReference<Consumer<ExchangeGateway.MarketEvent>>();
        when(gateway.subscribeMarket(eq("BTCUSDT"), eq("1m"), any())).thenAnswer(invocation -> {
            callback.set(invocation.getArgument(2));
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        var ready = new CountDownLatch(1);
        var tradeDelivered = new CountDownLatch(1);
        var deliveredTradeIds = new java.util.concurrent.CopyOnWriteArrayList<Long>();
        MarketStreamHub hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        try {
            hub.subscribe("BTCUSDT", "1m", event -> {
                if ("KLINE_READY".equals(event.type())) {
                    ready.countDown();
                }
                if ("TRADE".equals(event.type()) && !event.replay()) {
                    deliveredTradeIds.add(event.sequenceId());
                    tradeDelivered.countDown();
                }
            });
            org.junit.jupiter.api.Assertions.assertTrue(ready.await(3, TimeUnit.SECONDS), "initial KLINE history was not restored");

            callback.get().accept(new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.ONE, null,
                now, 100L, now, false));
            callback.get().accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null,
                new ExchangeGateway.Kline(currentOpen, currentOpen.plusSeconds(60).minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                    BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, false), now.plusMillis(1), null, now.plusMillis(1), false));
            callback.get().accept(new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.ONE, null,
                now.plusMillis(2), 101L, now.plusMillis(2), false));

            org.junit.jupiter.api.Assertions.assertTrue(tradeDelivered.await(2, TimeUnit.SECONDS), "fresh trade after KLINE confirmation was not delivered");
            assertEquals(java.util.List.of(101L), deliveredTradeIds, "boundary trade must advance the cursor but must not trigger strategy evaluation");
            verify(gateway, never()).queryKlinesFrom(any(), any(), any(), anyInt());
            verify(gateway, never()).queryAggregateTradesFrom(any(), any(), anyLong(), anyInt());
        } finally {
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void latePreviousPeriodTradeAtBoundaryDoesNotTriggerRestoration() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        Instant localNow = Instant.now();
        Instant currentOpen = localNow.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        Instant initialExchangeNow = currentOpen.plusSeconds(30);
        Instant previousOpen = currentOpen.minusSeconds(60);
        var history = java.util.List.of(
            new ExchangeGateway.Kline(previousOpen.minusSeconds(60), previousOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true),
            new ExchangeGateway.Kline(previousOpen, currentOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true),
            new ExchangeGateway.Kline(currentOpen, currentOpen.plusSeconds(60).minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, false));
        when(gateway.queryKlines("BTCUSDT", "1m", 8)).thenReturn(history);
        var exchangeOffsetMillis = new java.util.concurrent.atomic.AtomicLong(
            java.time.Duration.between(localNow, initialExchangeNow).toMillis());
        when(gateway.exchangeTimeOffsetMillis("LIVE")).thenAnswer(invocation -> exchangeOffsetMillis.get());
        var callback = new java.util.concurrent.atomic.AtomicReference<Consumer<ExchangeGateway.MarketEvent>>();
        when(gateway.subscribeMarket(eq("BTCUSDT"), eq("1m"), any())).thenAnswer(invocation -> {
            callback.set(invocation.getArgument(2));
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        var initialReady = new CountDownLatch(1);
        var initiallyConnected = new CountDownLatch(1);
        var gateClosed = new CountDownLatch(1);
        var gateRestored = new CountDownLatch(1);
        var connectedOnce = new java.util.concurrent.atomic.AtomicBoolean();
        var deliveredTrades = new java.util.concurrent.CopyOnWriteArrayList<Long>();
        MarketStreamHub hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        try {
            hub.subscribe("LIVE", "BTCUSDT", "1m", event -> {
                if ("KLINE_READY".equals(event.type())) {
                    initialReady.countDown();
                }
                if ("TRADE".equals(event.type()) && !event.replay()) {
                    deliveredTrades.add(event.sequenceId());
                }
            }, healthy -> {
                if (healthy) {
                    if (connectedOnce.compareAndSet(false, true)) {
                        initiallyConnected.countDown();
                    } else {
                        gateRestored.countDown();
                    }
                } else if (connectedOnce.get()) {
                    gateClosed.countDown();
                }
            });
            org.junit.jupiter.api.Assertions.assertTrue(initialReady.await(3, TimeUnit.SECONDS), "initial KLINE history was not restored");
            callback.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.ONE, null,
                initialExchangeNow, null, Instant.now(), false));
            org.junit.jupiter.api.Assertions.assertTrue(initiallyConnected.await(2, TimeUnit.SECONDS), "initial market health was not established");

            Instant nextOpen = currentOpen.plusSeconds(60);
            Instant lateTradeTime = nextOpen.minusMillis(41L);
            Instant exchangeNow = nextOpen.plusMillis(61L);
            exchangeOffsetMillis.set(java.time.Duration.between(Instant.now(), exchangeNow).toMillis());
            callback.get().accept(new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.ONE, null,
                lateTradeTime, 100L, Instant.now(), false));
            org.junit.jupiter.api.Assertions.assertTrue(gateClosed.await(2, TimeUnit.SECONDS),
                "decision gate must close when exchange time has entered the next period");

            callback.get().accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null,
                new ExchangeGateway.Kline(currentOpen, nextOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                    BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true),
                nextOpen.plusMillis(10L), null, Instant.now(), false));
            callback.get().accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null,
                new ExchangeGateway.Kline(nextOpen, nextOpen.plusSeconds(60).minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                    BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, false),
                nextOpen.plusMillis(20L), null, Instant.now(), false));
            callback.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.ONE, null,
                nextOpen.plusMillis(30L), null, Instant.now(), false));

            org.junit.jupiter.api.Assertions.assertTrue(gateRestored.await(2, TimeUnit.SECONDS),
                "decision gate must reopen after the next KLINE and fresh MARK arrive");
            assertEquals(java.util.List.of(), deliveredTrades, "late previous-period trade must not reach strategy evaluation");
            verify(gateway, times(1)).queryKlines("BTCUSDT", "1m", 8);
            verify(gateway, never()).queryKlinesFrom(any(), any(), any(), anyInt());
            verify(gateway, never()).queryAggregateTradesFrom(any(), any(), anyLong(), anyInt());
        } finally {
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void watchdogWaitsForAdjacentPeriodKlineBeforeRestoration() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        Instant localNow = Instant.now();
        Instant currentOpen = localNow.truncatedTo(java.time.temporal.ChronoUnit.MINUTES).plusSeconds(60);
        Instant initialExchangeNow = currentOpen.plusSeconds(30);
        Instant nextOpen = currentOpen.plusSeconds(60);
        var history = java.util.List.of(
            new ExchangeGateway.Kline(currentOpen.minusSeconds(60), currentOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true),
            new ExchangeGateway.Kline(currentOpen, nextOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, false));
        when(gateway.queryKlines("BTCUSDT", "1m", 8)).thenReturn(history);
        var exchangeOffsetMillis = new java.util.concurrent.atomic.AtomicLong(
            java.time.Duration.between(localNow, initialExchangeNow).toMillis());
        when(gateway.exchangeTimeOffsetMillis("LIVE")).thenAnswer(invocation -> exchangeOffsetMillis.get());
        var callback = new java.util.concurrent.atomic.AtomicReference<Consumer<ExchangeGateway.MarketEvent>>();
        when(gateway.subscribeMarket(eq("BTCUSDT"), eq("1m"), any())).thenAnswer(invocation -> {
            callback.set(invocation.getArgument(2));
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        var initialReady = new CountDownLatch(1);
        var initiallyConnected = new CountDownLatch(1);
        var gateClosed = new CountDownLatch(1);
        var gateRestored = new CountDownLatch(1);
        var connectedOnce = new java.util.concurrent.atomic.AtomicBoolean();
        MarketStreamHub hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        try {
            hub.subscribe("LIVE", "BTCUSDT", "1m", event -> {
                if ("KLINE_READY".equals(event.type())) {
                    initialReady.countDown();
                }
            }, healthy -> {
                if (healthy) {
                    if (connectedOnce.compareAndSet(false, true)) {
                        initiallyConnected.countDown();
                    } else {
                        gateRestored.countDown();
                    }
                } else if (connectedOnce.get()) {
                    gateClosed.countDown();
                }
            });
            org.junit.jupiter.api.Assertions.assertTrue(initialReady.await(3, TimeUnit.SECONDS));
            callback.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.ONE, null,
                initialExchangeNow, null, Instant.now(), false));
            org.junit.jupiter.api.Assertions.assertTrue(initiallyConnected.await(2, TimeUnit.SECONDS));

            exchangeOffsetMillis.set(java.time.Duration.between(Instant.now(), nextOpen.plusMillis(100)).toMillis());
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                org.springframework.test.util.ReflectionTestUtils.getField(hub, "streams") instanceof java.util.Map<?, ?> streams
                    ? streams.values().iterator().next() : null, "checkHealth");
            org.junit.jupiter.api.Assertions.assertTrue(gateClosed.await(1, TimeUnit.SECONDS),
                "decision gate must close at the period boundary");

            callback.get().accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null,
                new ExchangeGateway.Kline(currentOpen, nextOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                    BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true),
                nextOpen.minusMillis(1), null, Instant.now(), false));
            callback.get().accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null,
                new ExchangeGateway.Kline(nextOpen, nextOpen.plusSeconds(60).minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                    BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, false),
                nextOpen.plusMillis(100), null, Instant.now(), false));
            callback.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.ONE, null,
                nextOpen.plusMillis(200), null, Instant.now(), false));

            org.junit.jupiter.api.Assertions.assertTrue(gateRestored.await(2, TimeUnit.SECONDS),
                "decision gate must reopen after the new KLINE and fresh MARK arrive");
            Thread.sleep(1_200L);
            verify(gateway, times(1)).queryKlines("BTCUSDT", "1m", 8);
            verify(gateway, never()).queryKlinesFrom(any(), any(), any(), anyInt());
        } finally {
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void boundaryWaitAllowsIngressKlineToDrainBeforeStartingRestRecovery() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        when(gateway.queryKlines(any(), any(), anyInt())).thenAnswer(i -> history(i.getArgument(1)));
        when(gateway.queryKlinesFrom(any(), any(), any(), anyInt())).thenReturn(java.util.List.of());
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        var ready = new CountDownLatch(1);
        var hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        try {
            hub.subscribe("BTCUSDT", "1m", event -> {
                if ("KLINE_READY".equals(event.type())) {
                    ready.countDown();
                }
            });
            org.junit.jupiter.api.Assertions.assertTrue(ready.await(3, TimeUnit.SECONDS));

            var streams = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(hub, "streams");
            Object stream = streams.values().iterator().next();
            Instant lastOpen = (Instant) org.springframework.test.util.ReflectionTestUtils.getField(stream, "lastKlineOpen");
            Instant expectedOpen = lastOpen.plusSeconds(60);
            Thread.sleep(2_000L);
            org.springframework.test.util.ReflectionTestUtils.setField(stream, "latestKlineIngressOpen", expectedOpen);
            org.springframework.test.util.ReflectionTestUtils.setField(stream, "latestKlineIngressAt", Instant.now());
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(stream, "scheduleBoundaryRecovery", expectedOpen);

            Thread.sleep(1_300L);
            verify(gateway, never()).queryKlinesFrom(any(), any(), any(), anyInt());

            org.springframework.test.util.ReflectionTestUtils.setField(stream, "boundaryKlineIngressAt", Instant.now().minusSeconds(4));
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(stream, "checkBoundaryRecovery", expectedOpen,
                (long) org.springframework.test.util.ReflectionTestUtils.getField(stream, "generation"));
            verify(gateway, timeout(2_000)).queryKlinesFrom(any(), any(), any(), anyInt());
        } finally {
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void nextPeriodBoundaryClosesDecisionGateUntilFreshKlineAndMarkArrive(boolean delayedKline) throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        Instant localNow = Instant.now();
        Instant currentOpen = localNow.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        Instant previousOpen = currentOpen.minusSeconds(60);
        var history = java.util.List.of(
            new ExchangeGateway.Kline(previousOpen.minusSeconds(60), previousOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true),
            new ExchangeGateway.Kline(previousOpen, currentOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true),
            new ExchangeGateway.Kline(currentOpen, currentOpen.plusSeconds(60).minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, false));
        when(gateway.queryKlines("BTCUSDT", "1m", 8)).thenReturn(history);
        var exchangeOffsetMillis = new java.util.concurrent.atomic.AtomicLong();
        when(gateway.exchangeTimeOffsetMillis("LIVE")).thenAnswer(invocation -> exchangeOffsetMillis.get());
        var callback = new java.util.concurrent.atomic.AtomicReference<Consumer<ExchangeGateway.MarketEvent>>();
        when(gateway.subscribeMarket(eq("BTCUSDT"), eq("1m"), any())).thenAnswer(invocation -> {
            callback.set(invocation.getArgument(2));
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        var initialReady = new CountDownLatch(1);
        var initiallyConnected = new CountDownLatch(1);
        var gateClosed = new CountDownLatch(1);
        var gateRestored = new CountDownLatch(1);
        var connectedOnce = new java.util.concurrent.atomic.AtomicBoolean();
        var gateCloseCount = new java.util.concurrent.atomic.AtomicInteger();
        MarketStreamHub hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        try {
            hub.subscribe("LIVE", "BTCUSDT", "1m", event -> {
                if ("KLINE_READY".equals(event.type())) {
                    initialReady.countDown();
                }
            }, healthy -> {
                if (healthy) {
                    if (connectedOnce.compareAndSet(false, true)) {
                        initiallyConnected.countDown();
                    } else {
                        gateRestored.countDown();
                    }
                } else if (connectedOnce.get()) {
                    gateCloseCount.incrementAndGet();
                    gateClosed.countDown();
                }
            });
            org.junit.jupiter.api.Assertions.assertTrue(initialReady.await(3, TimeUnit.SECONDS), "initial KLINE history was not restored");
            callback.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.ONE, null,
                localNow, null, Instant.now(), false));
            org.junit.jupiter.api.Assertions.assertTrue(initiallyConnected.await(2, TimeUnit.SECONDS), "initial market health was not established");

            Instant nextOpen = currentOpen.plusSeconds(60);
            Instant nextPeriodTradeTime = nextOpen.plusMillis(500L);
            exchangeOffsetMillis.set(java.time.Duration.between(localNow, nextPeriodTradeTime).toMillis());
            if (delayedKline) {
                callback.get().accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null,
                    new ExchangeGateway.Kline(currentOpen, nextOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                        BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, false),
                    nextPeriodTradeTime, null, Instant.now(), false));
            } else {
                callback.get().accept(new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.ONE, null,
                    nextPeriodTradeTime, 100L, Instant.now(), false));
            }
            org.junit.jupiter.api.Assertions.assertTrue(gateClosed.await(2, TimeUnit.SECONDS),
                "decision gate must close as soon as the current KLINE becomes invalid");

            callback.get().accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null,
                new ExchangeGateway.Kline(currentOpen, nextOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                    BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true),
                nextOpen.minusMillis(1), null, Instant.now(), false));
            callback.get().accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null,
                new ExchangeGateway.Kline(nextOpen, nextOpen.plusSeconds(60).minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                    BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, false),
                nextPeriodTradeTime, null, Instant.now(), false));
            callback.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.ONE, null,
                nextPeriodTradeTime.plusMillis(1), null, Instant.now(), false));

            org.junit.jupiter.api.Assertions.assertTrue(gateRestored.await(2, TimeUnit.SECONDS),
                "decision gate must reopen only after the new KLINE and fresh MARK are received");
            if (!delayedKline) {
                assertEquals(1, gateCloseCount.get(), "A boundary trade must close the same decision gate exactly once");
            }
            verify(gateway, times(1)).queryKlines("BTCUSDT", "1m", 8);
            verify(gateway, never()).queryKlinesFrom(any(), any(), any(), anyInt());
        } finally {
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void freshMarkAtExpiredKlineBoundaryClosesDecisionGateImmediately() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        Instant localNow = Instant.now();
        Instant currentOpen = localNow.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        Instant previousOpen = currentOpen.minusSeconds(60);
        var history = java.util.List.of(
            new ExchangeGateway.Kline(previousOpen.minusSeconds(60), previousOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true),
            new ExchangeGateway.Kline(previousOpen, currentOpen.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true),
            new ExchangeGateway.Kline(currentOpen, currentOpen.plusSeconds(60).minusMillis(1), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, false));
        when(gateway.queryKlines("BTCUSDT", "1m", 8)).thenReturn(history);
        var exchangeOffsetMillis = new java.util.concurrent.atomic.AtomicLong();
        when(gateway.exchangeTimeOffsetMillis("LIVE")).thenAnswer(invocation -> exchangeOffsetMillis.get());
        var callback = new java.util.concurrent.atomic.AtomicReference<Consumer<ExchangeGateway.MarketEvent>>();
        when(gateway.subscribeMarket(eq("BTCUSDT"), eq("1m"), any())).thenAnswer(invocation -> {
            callback.set(invocation.getArgument(2));
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        var initialReady = new CountDownLatch(1);
        var initiallyConnected = new CountDownLatch(1);
        var gateClosed = new CountDownLatch(1);
        var connectedOnce = new java.util.concurrent.atomic.AtomicBoolean();
        MarketStreamHub hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        try {
            hub.subscribe("LIVE", "BTCUSDT", "1m", event -> {
                if ("KLINE_READY".equals(event.type())) {
                    initialReady.countDown();
                }
            }, healthy -> {
                if (healthy) {
                    if (connectedOnce.compareAndSet(false, true)) {
                        initiallyConnected.countDown();
                    }
                } else if (connectedOnce.get()) {
                    gateClosed.countDown();
                }
            });
            org.junit.jupiter.api.Assertions.assertTrue(initialReady.await(3, TimeUnit.SECONDS),
                "initial KLINE history was not restored");
            callback.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.ONE, null,
                localNow, null, Instant.now(), false));
            org.junit.jupiter.api.Assertions.assertTrue(initiallyConnected.await(2, TimeUnit.SECONDS),
                "initial market health was not established");

            Instant nextPeriodMarkTime = currentOpen.plusSeconds(60).plusMillis(500L);
            exchangeOffsetMillis.set(java.time.Duration.between(localNow, nextPeriodMarkTime).toMillis());
            callback.get().accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.ONE, null,
                nextPeriodMarkTime, null, Instant.now(), false));

            org.junit.jupiter.api.Assertions.assertTrue(gateClosed.await(2, TimeUnit.SECONDS),
                "a fresh MARK must close the gate immediately when the current KLINE has expired");
        } finally {
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void upstreamDisconnectReconnectsAndRestoresHealthOnlyAfterFreshMark() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        when(gateway.queryKlines(any(), any(), anyInt())).thenAnswer(i -> history(i.getArgument(1)));
        var recoveryKlineCalls = new AtomicInteger();
        when(gateway.queryKlinesFrom(any(), any(), any(), anyInt())).thenAnswer(i -> {
            if (recoveryKlineCalls.getAndIncrement() == 0) {
                throw new org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException(
                    "QUERY_KLINES", null, null, "temporary network failure", "SdkException", "java.io.IOException");
            }
            return history(i.getArgument(1));
        });
        var scheduler = Executors.newScheduledThreadPool(2);
        var properties = new QuantProperties();
        properties.getMarket().setReconnectDelaySeconds(1);
        var callbacks = new java.util.concurrent.CopyOnWriteArrayList<Consumer<ExchangeGateway.MarketEvent>>();
        var initialSubscription = new CountDownLatch(1);
        var reconnectSubscription = new CountDownLatch(1);
        when(gateway.subscribeMarket(any(), any(), any())).thenAnswer(invocation -> {
            callbacks.add(invocation.getArgument(2));
            if (callbacks.size() == 1) {
                initialSubscription.countDown();
            } else {
                reconnectSubscription.countDown();
            }
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        var initialHealthy = new CountDownLatch(1);
        var unhealthyAfterDisconnect = new CountDownLatch(1);
        var healthyAfterReconnect = new CountDownLatch(1);
        var deliveredSecondMark = new CountDownLatch(1);
        var healthyCount = new AtomicInteger();
        var deliveredMarks = new AtomicInteger();
        var hub = new MarketStreamHub(gateway, scheduler, properties);
        try {
            hub.subscribe("BTCUSDT", "1m", event -> {
                if ("MARK".equals(event.type()) && deliveredMarks.incrementAndGet() == 2) {
                    deliveredSecondMark.countDown();
                }
            }, healthy -> {
                if (healthy) {
                    if (healthyCount.incrementAndGet() == 1) {
                        initialHealthy.countDown();
                    } else {
                        healthyAfterReconnect.countDown();
                    }
                } else if (healthyCount.get() > 0) {
                    unhealthyAfterDisconnect.countDown();
                }
            });

            org.junit.jupiter.api.Assertions.assertTrue(initialSubscription.await(3, TimeUnit.SECONDS),
                "initial upstream subscription was not created");
            var firstCallback = callbacks.get(0);
            firstCallback.accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.ONE, null,
                Instant.now(), null, Instant.now(), false));
            org.junit.jupiter.api.Assertions.assertTrue(initialHealthy.await(3, TimeUnit.SECONDS),
                "initial stream did not become healthy after fresh MARK");
            firstCallback.accept(new ExchangeGateway.MarketEvent("DISCONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));

            org.junit.jupiter.api.Assertions.assertTrue(unhealthyAfterDisconnect.await(2, TimeUnit.SECONDS),
                "upstream disconnect did not close the health gate");
            org.junit.jupiter.api.Assertions.assertTrue(reconnectSubscription.await(4, TimeUnit.SECONDS),
                "upstream was not resubscribed after disconnect");

            var reconnectedCallback = callbacks.get(1);
            org.junit.jupiter.api.Assertions.assertTrue(healthyAfterReconnect.getCount() == 1,
                "health must remain closed until the reconnected stream supplies fresh MARK");
            reconnectedCallback.accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.ONE, null,
                Instant.now(), null, Instant.now(), false));
            org.junit.jupiter.api.Assertions.assertTrue(healthyAfterReconnect.await(3, TimeUnit.SECONDS),
                "reconnected stream did not restore health after fresh MARK");
            org.junit.jupiter.api.Assertions.assertTrue(deliveredSecondMark.await(3, TimeUnit.SECONDS),
                "fresh MARK was not delivered to the downstream subscriber");
            assertEquals(2, deliveredMarks.get());
            firstCallback.accept(new ExchangeGateway.MarketEvent("MARK", "BTCUSDT", "1m", BigDecimal.TEN, null,
                Instant.now(), null, Instant.now(), false));
            Thread.sleep(150);
            assertEquals(2, deliveredMarks.get(),
                "events from the previous upstream generation must not reach current subscribers");
            verify(gateway, times(2)).subscribeMarket(any(), any(), any());
            org.junit.jupiter.api.Assertions.assertTrue(recoveryKlineCalls.get() >= 2,
                "sanitized network exceptions must be retried by the recovery boundary");
        } finally {
            hub.close();
            scheduler.shutdownNow();
        }
    }

    private java.util.List<ExchangeGateway.Kline> history(String interval) {
        long seconds = interval.equals("15m") ? 900 : 60;
        var open = Instant.ofEpochSecond(Instant.now().getEpochSecond() / seconds * seconds);
        return java.util.List.of(new ExchangeGateway.Kline(open.minusSeconds(seconds), open.minusMillis(1), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE,
            BigDecimal.ONE, true), new ExchangeGateway.Kline(open, open.plusSeconds(seconds).minusMillis(1), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE,
            BigDecimal.ONE, false));
    }

    @Test
    void downstreamOverflowReplaysFromConsumedInsteadOfReceivedTradeId() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        Instant now = Instant.now();
        Instant marketOpen = now.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        long offsetMillis = java.time.Duration.between(now, marketOpen.plusSeconds(10)).toMillis();
        when(gateway.exchangeTimeOffsetMillis("LIVE")).thenReturn(offsetMillis);
        var candles = java.util.List.of(
            new ExchangeGateway.Kline(marketOpen.minusSeconds(60), marketOpen.minusMillis(1),
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true),
            new ExchangeGateway.Kline(marketOpen, marketOpen.plusSeconds(60).minusMillis(1),
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, false));
        when(gateway.queryKlines(any(), any(), anyInt())).thenReturn(candles);
        when(gateway.queryKlinesFrom(any(), any(), any(), anyInt())).thenReturn(candles);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var properties = new QuantProperties();
        properties.getMarket().setQueueCapacity(4);
        properties.getMarket().setReconnectDelaySeconds(1);
        var callback = new java.util.concurrent.atomic.AtomicReference<Consumer<ExchangeGateway.MarketEvent>>();
        when(gateway.subscribeMarket(any(), any(), any())).thenAnswer(invocation -> {
            callback.set(invocation.getArgument(2));
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        CountDownLatch ready = new CountDownLatch(1);
        CountDownLatch blocked = new CountDownLatch(1), release = new CountDownLatch(1), recovery = new CountDownLatch(1);
        var fromId = new java.util.concurrent.atomic.AtomicLong();
        when(gateway.queryAggregateTradesFrom(any(), any(), anyLong(), anyInt())).thenAnswer(invocation -> {
            fromId.set(invocation.getArgument(2));
            recovery.countDown();
            return java.util.List.of();
        });
        MarketStreamHub hub = new MarketStreamHub(gateway, scheduler, properties);
        try {
            hub.subscribe("BTCUSDT", "1m", event -> {
                if ("KLINE_READY".equals(event.type())) {
                    ready.countDown();
                }
                if ("TRADE".equals(event.type()) && event.sequenceId() == 10L) {
                    blocked.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            org.junit.jupiter.api.Assertions.assertTrue(ready.await(5, TimeUnit.SECONDS), "initial Kline history");
            Instant received = Instant.now();
            callback.get().accept(new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.ONE, null,
                received.plusMillis(offsetMillis), 10L, received, false));
            org.junit.jupiter.api.Assertions.assertTrue(blocked.await(5, TimeUnit.SECONDS));
            for (long id = 11; id <= 15; id++) {
                received = Instant.now();
                callback.get().accept(new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.ONE, null,
                    received.plusMillis(offsetMillis), id, received, false));
                Thread.sleep(30);
            }
            org.junit.jupiter.api.Assertions.assertTrue(recovery.await(5, TimeUnit.SECONDS));
            assertEquals(10L, fromId.get(), "unconsumed trade 10 and queued trades must be replayed");
        } finally {
            release.countDown();
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void sameSymbolDifferentIntervalsShareConcurrentAggregateTradeRecoveryPage() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        when(gateway.queryKlines(any(), any(), anyInt())).thenAnswer(i -> history(i.getArgument(1)));
        when(gateway.queryKlinesFrom(any(), any(), any(), anyInt())).thenAnswer(i -> history(i.getArgument(1)));
        var scheduler = Executors.newScheduledThreadPool(2);
        var callbacks = new java.util.concurrent.ConcurrentHashMap<String, Consumer<ExchangeGateway.MarketEvent>>();
        when(gateway.subscribeMarket(any(), any(), any())).thenAnswer(invocation -> {
            callbacks.put(invocation.getArgument(1), invocation.getArgument(2));
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        var aggregateQueryEntered = new CountDownLatch(1);
        var releaseAggregateQuery = new CountDownLatch(1);
        when(gateway.queryAggregateTradesFrom(any(), any(), anyLong(), anyInt())).thenAnswer(invocation -> {
            aggregateQueryEntered.countDown();
            assertDoesNotThrow(() -> org.junit.jupiter.api.Assertions.assertTrue(releaseAggregateQuery.await(5, TimeUnit.SECONDS)));
            return java.util.List.of(
                new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", invocation.getArgument(1), BigDecimal.ONE, null, Instant.now(), 11L, Instant.now(), true),
                new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", invocation.getArgument(1), BigDecimal.ONE, null, Instant.now(), 12L, Instant.now(), true));
        });
        var hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        var recoveryDone = new CountDownLatch(2);
        try {
            hub.subscribe("LIVE", "BTCUSDT", "1m", event -> {
                if (event.replay() && "TRADE".equals(event.type()) && event.sequenceId() == 12L) {
                    recoveryDone.countDown();
                }
            }, ignored -> { });
            hub.subscribe("LIVE", "BTCUSDT", "5m", event -> {
                if (event.replay() && "TRADE".equals(event.type()) && event.sequenceId() == 12L) {
                    recoveryDone.countDown();
                }
            }, ignored -> { });
            long readyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((callbacks.size() < 2) && System.nanoTime() < readyDeadline) {
                Thread.sleep(5L);
            }
            assertEquals(2, callbacks.size());
            for (String interval : java.util.List.of("1m", "5m")) {
                Consumer<ExchangeGateway.MarketEvent> callback = callbacks.get(interval);
                callback.accept(new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", interval, BigDecimal.ONE, null, Instant.now(), 10L, Instant.now(), false));
                callback.accept(new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", interval, BigDecimal.ONE, null, Instant.now(), 12L, Instant.now(), false));
            }
            org.junit.jupiter.api.Assertions.assertTrue(aggregateQueryEntered.await(3, TimeUnit.SECONDS));
            long shareDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            boolean sharedWaiterJoined = false;
            while (System.nanoTime() < shareDeadline) {
                var reads = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(hub, "aggregateTradeReads");
                if (reads != null && reads.size() == 1) {
                    var future = (java.util.concurrent.CompletableFuture<?>) reads.values().iterator().next();
                    if (future.getNumberOfDependents() > 0) {
                        sharedWaiterJoined = true;
                        break;
                    }
                }
                Thread.sleep(5L);
            }
            org.junit.jupiter.api.Assertions.assertTrue(sharedWaiterJoined, "second interval did not join the in-flight aggregate-trade request");
            releaseAggregateQuery.countDown();
            org.junit.jupiter.api.Assertions.assertTrue(recoveryDone.await(5, TimeUnit.SECONDS), "both intervals should replay the shared aggregate-trade page");
            verify(gateway, times(1)).queryAggregateTradesFrom(any(), any(), anyLong(), anyInt());
        } finally {
            releaseAggregateQuery.countDown();
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void consumerFailureTriggersSharedRecoveryAndOtherConsumersResume() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        when(gateway.queryKlines(any(), any(), anyInt())).thenAnswer(i -> history(i.getArgument(1)));
        when(gateway.queryKlinesFrom(any(), any(), any(), anyInt())).thenAnswer(i -> history(i.getArgument(1)));
        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
        var properties = new QuantProperties();
        properties.getMarket().setReconnectDelaySeconds(1);
        var callbacks = new java.util.concurrent.CopyOnWriteArrayList<Consumer<ExchangeGateway.MarketEvent>>();
        when(gateway.subscribeMarket(eq("BTCUSDT"), eq("15m"), any())).thenAnswer(invocation -> {
            callbacks.add(invocation.getArgument(2));
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        MarketStreamHub hub = new MarketStreamHub(gateway, scheduler, properties);
        try {
            AutoCloseable first = hub.subscribe("BTCUSDT", "15m", event -> {
                if ("TRADE".equals(event.type())) {
                    throw new IllegalStateException("consumer failed");
                }
            });
            AtomicInteger received = new AtomicInteger();
            AutoCloseable second = hub.subscribe("BTCUSDT", "15m", event -> {
                if ("TRADE".equals(event.type())) {
                    received.incrementAndGet();
                }
            });
            long initialDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (callbacks.isEmpty() && System.nanoTime() < initialDeadline) {
                Thread.sleep(10);
            }
            assertEquals(1, callbacks.size(), "shared stream should establish one upstream subscription");
            assertDoesNotThrow(() -> callbacks.get(0).accept(new ExchangeGateway.MarketEvent(
                "TRADE", "BTCUSDT", "15m", null, null, Instant.now())));
            long deliveryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (received.get() == 0 && System.nanoTime() < deliveryDeadline) {
                Thread.sleep(10);
            }
            assertEquals(1, received.get());

            long reconnectDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (callbacks.size() < 2 && System.nanoTime() < reconnectDeadline) {
                Thread.sleep(10);
            }
            assertEquals(2, callbacks.size(), "consumer failure should trigger shared-stream recovery");
            first.close();
            Consumer<ExchangeGateway.MarketEvent> reconnected = callbacks.get(1);
            reconnected.accept(new ExchangeGateway.MarketEvent(
                "MARK", "BTCUSDT", "15m", BigDecimal.ONE, null, Instant.now(), null, Instant.now(), false));
            reconnected.accept(new ExchangeGateway.MarketEvent(
                "TRADE", "BTCUSDT", "15m", null, null, Instant.now()));
            long resumedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (received.get() < 2 && System.nanoTime() < resumedDeadline) {
                Thread.sleep(10);
            }
            assertEquals(2, received.get(),
                "remaining subscriber should resume delivery after shared-stream recovery");
            verify(gateway, times(2)).subscribeMarket(eq("BTCUSDT"), eq("15m"), any());
            second.close();
        } finally {
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void blockedListenerMustNotBlockAnotherSubscriberOrSocketReader() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        when(gateway.queryKlines(any(), any(), anyInt())).thenAnswer(i -> history(i.getArgument(1)));
        when(gateway.queryKlinesFrom(any(), any(), any(), anyInt())).thenAnswer(i -> history(i.getArgument(1)));
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        @SuppressWarnings("unchecked") Consumer<ExchangeGateway.MarketEvent>[] callback = new Consumer[1];
        when(gateway.subscribeMarket(any(), any(), any())).thenAnswer(invocation -> {
            callback[0] = invocation.getArgument(2);
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        MarketStreamHub hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch fast = new CountDownLatch(1);
        try {
            hub.subscribe("BTCUSDT", "1m", event -> {
                if ("TRADE".equals(event.type())) {
                    blocked.countDown();
                    try {
                        release.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            hub.subscribe("BTCUSDT", "1m", event -> {
                if ("TRADE".equals(event.type())) {
                    fast.countDown();
                }
            });
            long start = System.nanoTime();
            callback[0].accept(new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.ONE, null, Instant.now()));
            org.junit.jupiter.api.Assertions.assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(300), "socket callback blocked");
            org.junit.jupiter.api.Assertions.assertTrue(blocked.await(1, TimeUnit.SECONDS));
            org.junit.jupiter.api.Assertions.assertTrue(fast.await(1, TimeUnit.SECONDS), "fast subscriber blocked by slow subscriber");
        } finally {
            release.countDown();
            hub.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void olderSameCandleUpdateCannotOverwriteNewerEvent() throws Exception {
        ExchangeGateway gateway = mock(ExchangeGateway.class);
        when(gateway.queryKlines(any(), any(), anyInt())).thenAnswer(i -> history(i.getArgument(1)));
        when(gateway.queryKlinesFrom(any(), any(), any(), anyInt())).thenAnswer(i -> history(i.getArgument(1)));
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        @SuppressWarnings("unchecked") Consumer<ExchangeGateway.MarketEvent>[] callback = new Consumer[1];
        when(gateway.subscribeMarket(any(), any(), any())).thenAnswer(invocation -> {
            callback[0] = invocation.getArgument(2);
            return mock(ExchangeGateway.MarketStreamSession.class);
        });
        var hub = new MarketStreamHub(gateway, scheduler, new QuantProperties());
        var processed = new CountDownLatch(1);
        var candles = new AtomicInteger();
        try {
            hub.subscribe("BTCUSDT", "1m", event -> {
                if ("KLINE".equals(event.type()) && !event.replay()) {
                    candles.incrementAndGet();
                }
                if ("TRADE".equals(event.type())) {
                    processed.countDown();
                }
            });
            var open = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
            var time = Instant.now();
            var candle = new ExchangeGateway.Kline(open, open.plusSeconds(60), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, false);
            callback[0].accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null, candle, time));
            callback[0].accept(new ExchangeGateway.MarketEvent("KLINE", "BTCUSDT", "1m", null, candle, time.minusMillis(1)));
            callback[0].accept(new ExchangeGateway.MarketEvent("TRADE", "BTCUSDT", "1m", BigDecimal.ONE, null, Instant.now()));
            org.junit.jupiter.api.Assertions.assertTrue(processed.await(2, TimeUnit.SECONDS));
            assertEquals(1, candles.get());
        } finally {
            hub.close();
            scheduler.shutdownNow();
        }
    }
}
