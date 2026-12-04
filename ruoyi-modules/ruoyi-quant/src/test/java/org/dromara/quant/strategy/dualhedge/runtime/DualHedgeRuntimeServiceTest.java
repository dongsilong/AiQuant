package org.dromara.quant.strategy.dualhedge.runtime;

import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.NavigableMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DualHedgeRuntimeServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-25T12:15:00Z");

    @Test
    void shutdownWaitsForInFlightMarketCallbackAndRenewsLeaseWhileWaiting() throws Exception {
        java.util.concurrent.locks.ReentrantLock eventLock = new java.util.concurrent.locks.ReentrantLock();
        java.util.concurrent.atomic.AtomicInteger renewals = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch finished = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        eventLock.lock();
        try {
            Thread closer = Thread.ofVirtual().start(() -> {
                try {
                    DualHedgeRuntimeService.awaitEventProcessingLock(eventLock, renewals::incrementAndGet);
                } catch (Throwable ex) {
                    failure.set(ex);
                } finally {
                    finished.countDown();
                }
            });
            Thread.sleep(3_200L);
            assertEquals(1, renewals.get(), "shutdown should renew the compute lease while the callback is still active");
            assertEquals(1L, finished.getCount(), "shutdown must not pass the callback barrier");
        } finally {
            eventLock.unlock();
        }
        assertTrue(finished.await(2, java.util.concurrent.TimeUnit.SECONDS));
        assertNull(failure.get());
        assertEquals(1, renewals.get());
    }

    @Test
    void acceptsOnlyFreshClosedFifteenMinuteKlinesForTheSubscribedSymbol() {
        assertTrue(DualHedgeRuntimeService.isFreshClosed15mKlineEvent(
            event("BTCUSDT", "15m", true, false, NOW), "BTCUSDT", NOW, NOW, 3_000));
    }

    @Test
    void rejectsReplayUnclosedWrongIntervalAndWrongSymbolEvents() {
        assertFalse(isAccepted(event("BTCUSDT", "15m", true, true, NOW)));
        assertFalse(isAccepted(event("BTCUSDT", "15m", false, false, NOW)));
        assertFalse(isAccepted(event("BTCUSDT", "1m", true, false, NOW)));
        assertFalse(isAccepted(event("ETHUSDT", "15m", true, false, NOW)));
    }

    @Test
    void acceptsLiveTradeMarkAndUnclosedKlineEventsForLiveSlope() {
        ExchangeGateway.MarketEvent trade = new ExchangeGateway.MarketEvent(
            "TRADE", "BTCUSDT", "15m", new BigDecimal("101"), null, NOW, 1L, NOW, false);
        ExchangeGateway.MarketEvent mark = new ExchangeGateway.MarketEvent(
            "MARK", "BTCUSDT", "15m", new BigDecimal("102"), null, NOW, null, NOW, false);
        ExchangeGateway.MarketEvent unclosedKline = event("BTCUSDT", "15m", false, false, NOW);
        ExchangeGateway.MarketEvent closedKline = event("BTCUSDT", "15m", true, false, NOW);

        assertTrue(DualHedgeRuntimeService.isLiveDisplayEvent(trade));
        assertTrue(DualHedgeRuntimeService.isLiveDisplayEvent(mark));
        assertTrue(DualHedgeRuntimeService.isLiveDisplayEvent(unclosedKline));
        assertFalse(DualHedgeRuntimeService.isLiveDisplayEvent(closedKline));
    }

    @Test
    void staleClosedKlineRemainsEligibleForDisplayButNotForEntryDecision() {
        ExchangeGateway.MarketEvent stale = event("BTCUSDT", "15m", true, false, NOW.minusSeconds(5));

        assertTrue(DualHedgeRuntimeService.isClosed15mKlineEvent(stale, "BTCUSDT"));
        assertFalse(DualHedgeRuntimeService.isFreshClosed15mKlineEvent(stale, "BTCUSDT", NOW, NOW, 3_000));
    }

    @Test
    void rejectsStaleEventsForEntryDecision() {
        assertFalse(isAccepted(event("BTCUSDT", "15m", true, false, NOW.minusSeconds(5))));
    }

    @Test
    void expiredOrMissingRuntimeLeaseCannotAuthorizeMarketProcessing() {
        assertFalse(DualHedgeRuntimeService.isLeaseSnapshotValid(null));
        assertTrue(DualHedgeRuntimeService.isLeaseSnapshotValid(
            new org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.LeaseSnapshot(
                1L, System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5))));
        assertFalse(DualHedgeRuntimeService.isLeaseSnapshotValid(
            new org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.LeaseSnapshot(
                1L, System.nanoTime() - 1L)));
    }

    @Test
    void rechecksSameKlineAfterBlockingRoundInsteadOfSuppressingItPermanently() {
        Instant klineOpenTime = NOW;
        assertTrue(DualHedgeRuntimeService.isSameKlineSignalSuppressed(
            klineOpenTime, klineOpenTime, null, 0L, 1_000L));
        assertTrue(DualHedgeRuntimeService.isSameKlineSignalSuppressed(
            klineOpenTime, klineOpenTime, klineOpenTime, 6_000L, 5_000L));
        assertFalse(DualHedgeRuntimeService.isSameKlineSignalSuppressed(
            klineOpenTime, klineOpenTime, klineOpenTime, 6_000L, 6_000L));
        assertFalse(DualHedgeRuntimeService.isSameKlineSignalSuppressed(
            NOW.plusSeconds(900), klineOpenTime, klineOpenTime, 6_000L, 5_000L));
    }

    @Test
    void pendingSignalMustStillBeFreshWhenAccountSnapshotBecomesAvailable() {
        assertTrue(DualHedgeRuntimeService.isPendingSignalFresh(
            NOW.minusMillis(1_000), NOW.minusMillis(900), NOW, NOW, 3_000));
        assertFalse(DualHedgeRuntimeService.isPendingSignalFresh(
            NOW.minusMillis(5_000), NOW.minusMillis(4_900), NOW, NOW, 3_000));
    }

    @Test
    void derivesCurrentFifteenMinuteOpenTimeFromLiveTradeAndMarkEvents() {
        ExchangeGateway.MarketEvent trade = new ExchangeGateway.MarketEvent(
            "TRADE", "BTCUSDT", "15m", new BigDecimal("101"), null,
            NOW.plusSeconds(17), 1L, NOW.plusSeconds(17), false);
        ExchangeGateway.MarketEvent mark = new ExchangeGateway.MarketEvent(
            "MARK", "BTCUSDT", "15m", new BigDecimal("102"), null,
            NOW.plusSeconds(31), null, NOW.plusSeconds(31), false);
        ExchangeGateway.MarketEvent unclosedKline = event("BTCUSDT", "15m", false, false, NOW);

        assertEquals(NOW, DualHedgeRuntimeService.current15mKlineOpenTime(trade));
        assertEquals(NOW, DualHedgeRuntimeService.current15mKlineOpenTime(mark));
        assertEquals(NOW.minusSeconds(900),
            DualHedgeRuntimeService.current15mKlineOpenTime(unclosedKline));
    }

    @Test
    void doesNotDeriveLiveDecisionPeriodFromClosedKlineEvent() {
        ExchangeGateway.MarketEvent closedKline = event("BTCUSDT", "15m", true, false, NOW);
        assertNull(DualHedgeRuntimeService.current15mKlineOpenTime(closedKline));
    }

    @Test
    void rejectsWrongIntervalAndReplayForLiveDecisionPeriod() {
        ExchangeGateway.MarketEvent wrongInterval = new ExchangeGateway.MarketEvent(
            "TRADE", "BTCUSDT", "1m", new BigDecimal("101"), null, NOW, 1L, NOW, false);
        ExchangeGateway.MarketEvent replay = new ExchangeGateway.MarketEvent(
            "TRADE", "BTCUSDT", "15m", new BigDecimal("101"), null, NOW, 1L, NOW, true);

        assertNull(DualHedgeRuntimeService.current15mKlineOpenTime(wrongInterval));
        assertNull(DualHedgeRuntimeService.current15mKlineOpenTime(replay));
    }

    @Test
    void liveSlopeReferenceUsesImmediatelyPreviousClosedKlineOpen() {
        ExchangeGateway.Kline previous = new ExchangeGateway.Kline(
            NOW.minusSeconds(900), NOW.minusMillis(1), new BigDecimal("100"),
            new BigDecimal("103"), new BigDecimal("99"), new BigDecimal("102"),
            BigDecimal.ONE, true);
        ExchangeGateway.Kline current = new ExchangeGateway.Kline(
            NOW, NOW.plusSeconds(899), new BigDecimal("102"),
            new BigDecimal("104"), new BigDecimal("101"), new BigDecimal("103"),
            BigDecimal.ONE, false);
        NavigableMap<Instant, ExchangeGateway.Kline> history = new TreeMap<>();
        history.put(previous.openTime(), previous);

        assertEquals(new BigDecimal("100"),
            DualHedgeRuntimeService.liveReferenceOpenPrice(history, NOW));
        history.put(current.openTime(), current);
        assertEquals(new BigDecimal("100"),
            DualHedgeRuntimeService.liveReferenceOpenPrice(history, NOW));
    }

    @Test
    void liveSlopeReferenceRejectsMissingOrDiscontinuousPreviousKline() {
        NavigableMap<Instant, ExchangeGateway.Kline> history = new TreeMap<>();
        assertNull(DualHedgeRuntimeService.liveReferenceOpenPrice(history, NOW));

        ExchangeGateway.Kline gap = new ExchangeGateway.Kline(
            NOW.minusSeconds(901), NOW.minusSeconds(2), new BigDecimal("100"),
            new BigDecimal("102"), new BigDecimal("99"), new BigDecimal("101"),
            BigDecimal.ONE, true);
        history.put(gap.openTime(), gap);
        assertNull(DualHedgeRuntimeService.liveReferenceOpenPrice(history, NOW));
    }

    @Test
    void usesImmediatelyPreviousClosedKlineOpenAsSlopeReference() {
        ExchangeGateway.Kline previous = new ExchangeGateway.Kline(
            NOW.minusSeconds(1_800), NOW.minusSeconds(900).minusMillis(1), new BigDecimal("100"),
            new BigDecimal("103"), new BigDecimal("99"), new BigDecimal("102"),
            BigDecimal.ONE, true);
        ExchangeGateway.Kline current = new ExchangeGateway.Kline(
            NOW.minusSeconds(900), NOW.minusSeconds(1), new BigDecimal("102"),
            new BigDecimal("104"), new BigDecimal("101"), new BigDecimal("103"),
            BigDecimal.ONE, true);
        NavigableMap<Instant, ExchangeGateway.Kline> history = new TreeMap<>();
        history.put(previous.openTime(), previous);
        history.put(current.openTime(), current);

        assertEquals(new BigDecimal("100"),
            DualHedgeRuntimeService.referenceOpenPrice(history, current));
    }

    @Test
    void usesLatestClosedKlineOpenAsLiveDisplayReferenceUntilNextKlineArrives() {
        ExchangeGateway.Kline latestClosed = new ExchangeGateway.Kline(
            NOW.minusSeconds(900), NOW.minusMillis(1), new BigDecimal("102"),
            new BigDecimal("104"), new BigDecimal("101"), new BigDecimal("103"),
            BigDecimal.ONE, true);
        NavigableMap<Instant, ExchangeGateway.Kline> history = new TreeMap<>();
        history.put(latestClosed.openTime(), latestClosed);

        assertEquals(new BigDecimal("102"), DualHedgeRuntimeService.displayReferenceOpenPrice(history));
    }

    @Test
    void usesPreviousClosedKlineOpenForTheCurrentUnclosedDisplayCandle() {
        ExchangeGateway.Kline previous = new ExchangeGateway.Kline(
            NOW.minusSeconds(1_800), NOW.minusSeconds(900).minusMillis(1), new BigDecimal("100"),
            new BigDecimal("103"), new BigDecimal("99"), new BigDecimal("102"),
            BigDecimal.ONE, true);
        ExchangeGateway.Kline current = new ExchangeGateway.Kline(
            NOW.minusSeconds(900), NOW.minusSeconds(1), new BigDecimal("102"),
            new BigDecimal("104"), new BigDecimal("101"), new BigDecimal("103"),
            BigDecimal.ONE, false);
        NavigableMap<Instant, ExchangeGateway.Kline> history = new TreeMap<>();
        history.put(previous.openTime(), previous);
        history.put(current.openTime(), current);

        assertEquals(new BigDecimal("100"), DualHedgeRuntimeService.displayReferenceOpenPrice(history));
    }

    @Test
    void rejectsMissingUnclosedOrDiscontinuousReferenceKline() {
        ExchangeGateway.Kline current = event("BTCUSDT", "15m", true, false, NOW).kline();
        NavigableMap<Instant, ExchangeGateway.Kline> history = new TreeMap<>();
        assertNull(DualHedgeRuntimeService.referenceOpenPrice(history, current));

        ExchangeGateway.Kline unclosedPrevious = new ExchangeGateway.Kline(
            current.openTime().minusSeconds(900), current.openTime().minusMillis(1),
            new BigDecimal("100"), new BigDecimal("102"), new BigDecimal("99"),
            new BigDecimal("101"), BigDecimal.ONE, false);
        history.put(unclosedPrevious.openTime(), unclosedPrevious);
        assertNull(DualHedgeRuntimeService.referenceOpenPrice(history, current));

        ExchangeGateway.Kline gapPrevious = new ExchangeGateway.Kline(
            current.openTime().minusSeconds(901), current.openTime().minusSeconds(2),
            new BigDecimal("100"), new BigDecimal("102"), new BigDecimal("99"),
            new BigDecimal("101"), BigDecimal.ONE, true);
        history.clear();
        history.put(gapPrevious.openTime(), gapPrevious);
        assertNull(DualHedgeRuntimeService.referenceOpenPrice(history, current));
    }

    private static boolean isAccepted(ExchangeGateway.MarketEvent event) {
        return DualHedgeRuntimeService.isFreshClosed15mKlineEvent(event, "BTCUSDT", NOW, NOW, 3_000);
    }

    private static ExchangeGateway.MarketEvent event(String symbol, String interval, boolean closed,
                                                       boolean replay, Instant eventTime) {
        ExchangeGateway.Kline kline = new ExchangeGateway.Kline(
            NOW.minusSeconds(900), NOW.minusSeconds(1), new BigDecimal("100"),
            new BigDecimal("102"), new BigDecimal("99"), new BigDecimal("101"),
            BigDecimal.ONE, closed);
        return new ExchangeGateway.MarketEvent("KLINE", symbol, interval, new BigDecimal("101"),
            kline, eventTime, 1L, eventTime, replay);
    }
}
