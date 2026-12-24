package org.dromara.quant.runtime.market;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.MarketRuntime;
import org.dromara.quant.runtime.internal.StrategyRuntimeCallbacks;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionService;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.macross.MaCrossStepStrategy;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyCrossoverHistoryRecoveryServiceTest {
    private static final long SECONDS = 900L;
    private static final Instant OPEN = Instant.parse("2025-01-01T00:00:00Z");
    private static final BigDecimal BASE = BigDecimal.valueOf(100);
    private final MaCrossStepStrategy policy = new MaCrossStepStrategy();

    private static ExchangeGateway.Kline bar(Instant open, BigDecimal close) {
        return new ExchangeGateway.Kline(open, open.plusSeconds(SECONDS).minusMillis(1), BASE, BASE, close, close,
            BigDecimal.ONE, true);
    }

    private static List<ExchangeGateway.Kline> bars(Instant from, int count, int adverseIndex) {
        var result = new ArrayList<ExchangeGateway.Kline>();
        for (int i = 0; i < count; i++) result.add(bar(from.plusSeconds(i * SECONDS),
            i == adverseIndex ? BigDecimal.valueOf(90) : BASE));
        return result;
    }

    private StrategyCrossoverHistoryRecoveryService.Scan scan(Instant positionOpen, int completeBars) {
        var scope = new StrategyCrossoverHistoryRecoveryService.Scope(1L, 1L, "TESTNET", "BTCUSDT", "15m", 1L);
        var proof = new StrategyCrossoverHistoryRecoveryService.PositionProof(2L, "cycle", "LONG", positionOpen);
        return new StrategyCrossoverHistoryRecoveryService.Scan(scope, proof, policy,
            positionOpen.plusSeconds(completeBars * SECONDS));
    }

    @Test
    void readyWindowStillNeedsTailRecoveryWhenStreamIsUnreadyOrClosedWatermarkIsBehind() {
        Instant boundary = OPEN.plusSeconds(SECONDS);
        assertTrue(StrategyCrossoverHistoryRecoveryService.needsTailRecovery(true, false, OPEN, boundary, SECONDS));
        assertTrue(StrategyCrossoverHistoryRecoveryService.needsTailRecovery(true, true,
            OPEN.minusSeconds(SECONDS), boundary, SECONDS));
        assertFalse(StrategyCrossoverHistoryRecoveryService.needsTailRecovery(true, true, OPEN, boundary, SECONDS));
    }

    @Test
    void completedScanResumesFromItsCursorAndFindsLaterAdverseExitDuringStreamOutage() {
        var scan = scan(OPEN, 1);
        assertNull(StrategyCrossoverHistoryRecoveryService.evaluatePage(scan, bars(scan.cursor, 64, -1)));
        assertTrue(scan.finished());
        Instant cursor = scan.cursor;
        scan.extendForTail(true, true, cursor, cursor.plusSeconds(SECONDS));
        assertTrue(scan.finished(), "healthy current watermark needs no redundant REST read");
        scan.extendForTail(true, false, cursor.minusSeconds(SECONDS), cursor.plusSeconds(SECONDS));
        assertFalse(scan.finished());
        assertEquals(cursor, scan.cursor);
        var adverse = StrategyCrossoverHistoryRecoveryService.evaluatePage(scan, bars(cursor, 1, 0));
        assertNotNull(adverse);
        assertEquals("MA60_EXIT", adverse.signal().type());
    }

    @Test
    void scansChronologicallyAcrossMoreThanOneThousandBars() {
        var scan = scan(OPEN, 1_500);
        Instant first = scan.cursor;
        var page = bars(first, 1_000, -1);
        assertNull(StrategyCrossoverHistoryRecoveryService.evaluatePage(scan, page));
        assertEquals(first.plusSeconds(1_000 * SECONDS), scan.cursor);
        var second = StrategyCrossoverHistoryRecoveryService.contiguousPrefix(bars(scan.cursor, 20, 6),
            scan.cursor, scan.targetExclusive, SECONDS);
        var exit = StrategyCrossoverHistoryRecoveryService.evaluatePage(scan, second);
        assertNotNull(exit);
        assertEquals("MA60_EXIT", exit.signal().type());
        assertEquals(first.plusSeconds(1_007 * SECONDS).minusMillis(1), exit.closeTime());
        assertEquals(first.plusSeconds(1_006 * SECONDS), scan.cursor); // not advanced over unpersisted exit.
    }

    @Test
    void adverseCandleOlderThanLatestThousandStillFound() {
        var scan = scan(OPEN, 2_000);
        Instant first = scan.cursor;
        var exit = StrategyCrossoverHistoryRecoveryService.evaluatePage(scan, bars(first, 1_000, 70));
        assertNotNull(exit);
        assertEquals(first.plusSeconds(71 * SECONDS).minusMillis(1), exit.closeTime());
        assertTrue(exit.closeTime().isBefore(scan.targetExclusive.minusSeconds(1_000 * SECONDS)));
    }

    @Test
    void gapNeverSkipsTheMissingBarOrUsesAFormingCandle() {
        var scan = scan(OPEN, 100);
        Instant first = scan.cursor;
        var page = bars(first, 80, -1);
        page.remove(5);
        var verified = StrategyCrossoverHistoryRecoveryService.contiguousPrefix(page, first, scan.targetExclusive, SECONDS);
        assertEquals(5, verified.size());
        assertNull(StrategyCrossoverHistoryRecoveryService.evaluatePage(scan, verified));
        assertEquals(first.plusSeconds(5 * SECONDS), scan.cursor);
        assertTrue(StrategyCrossoverHistoryRecoveryService.contiguousPrefix(
            List.of(new ExchangeGateway.Kline(scan.cursor, scan.cursor.plusSeconds(SECONDS).minusMillis(1),
                BASE, BASE, BASE, BASE, BigDecimal.ONE, false)), scan.cursor, scan.targetExclusive, SECONDS).isEmpty());
        assertNull(StrategyCrossoverHistoryRecoveryService.evaluatePage(scan, bars(scan.cursor, 10, -1)));
        assertEquals(first.plusSeconds(15 * SECONDS), scan.cursor);
    }

    @Test
    void replacesOnlyExactWindowAndNeedsFreshTradeAfterWarmup() {
        var incomplete = MarketRuntime.fromHistory(bars(OPEN, 5, -1), policy.newWindow("15m"));
        Instant live = OPEN.plusSeconds(4 * SECONDS);
        var full = bars(live.minusSeconds(62 * SECONDS), 63, -1);
        assertFalse(incomplete.crossover().ready());
        assertEquals(63, StrategyCrossoverHistoryRecoveryService.contiguousPrefix(full, full.getFirst().openTime(),
            live.plusSeconds(SECONDS), SECONDS).size());
        incomplete.replaceCrossoverHistory(MarketRuntime.fromHistory(full, policy.newWindow("15m")));
        assertEquals(live, incomplete.currentKlineOpen());
        assertTrue(incomplete.crossover().ready());
        assertTrue(incomplete.crossover().trade(live.plusSeconds(SECONDS), BASE, 10L).isEmpty());
    }

    @Test
    void historyFromBeforePositionOpenCannotTriggerRecoveredExit() {
        var scan = scan(OPEN, 100);
        // First adverse bar is pre-open; no later adverse closed bars.
        var exit = StrategyCrossoverHistoryRecoveryService.evaluatePage(scan, bars(scan.cursor, 100, 60));
        assertNull(exit);
    }

    @Test
    void warmupQueriesExactMissingWindowWithoutOpeningEntryGate() throws Exception {
        var gateway = mock(ExchangeGateway.class);
        var contexts = mock(StrategyRuntimeContextService.class);
        var protection = mock(StrategyRuntimeProtectionService.class);
        var service = new StrategyCrossoverHistoryRecoveryService(gateway, contexts, protection);
        var instance = new QuantStrategyInstance(); instance.setId(1L);
        var credential = new QuantCredential(); credential.setId(2L); credential.setRunMode("PAPER");
        var strategySymbol = new QuantStrategySymbol(); strategySymbol.setIntervalCode("15m");
        var symbol = new QuantSymbol(); symbol.setSymbol("BTCUSDT");
        var market = MarketRuntime.fromHistory(bars(OPEN, 5, -1), policy.newWindow("15m"));
        var runtime = new ActiveRuntime(instance, new QuantStrategy(), strategySymbol, credential, symbol, policy, Map.of(), market);
        Instant expectedLastClosed = OPEN.plusSeconds(4 * SECONDS);
        Instant from = expectedLastClosed.minusSeconds(62 * SECONDS);
        when(gateway.queryKlinesFrom("LIVE", "BTCUSDT", "15m", from, 63)).thenReturn(bars(from, 63, -1));
        try (var executor = Executors.newSingleThreadExecutor()) {
            service.schedule(new StrategyRuntimeCallbacks(executor, ignored -> fail("unexpected reconciliation"),
                (ignored, ignoredContext, force) -> fail("unexpected exit")), runtime);
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
        verify(gateway).queryKlinesFrom("LIVE", "BTCUSDT", "15m", from, 63);
        assertTrue(runtime.market.crossover().ready());
        assertEquals(expectedLastClosed, runtime.market.lastClosedKlineOpenTime());
        assertFalse(runtime.decision.isMarketReadyForDecision());
        assertTrue(runtime.market.crossover().trade(expectedLastClosed.plusSeconds(SECONDS), BASE, 1L).isEmpty());
        verify(protection, never()).recordFullExit(any(), any(), any());
    }

    @Test
    void historicalPageCannotCloseReplacementCycleAfterRestReturns() throws Exception {
        var gateway = mock(ExchangeGateway.class);
        var contexts = mock(StrategyRuntimeContextService.class);
        var protection = mock(StrategyRuntimeProtectionService.class);
        when(contexts.frozenParams(any())).thenReturn(Map.of());
        var service = new StrategyCrossoverHistoryRecoveryService(gateway, contexts, protection);
        var instance = new QuantStrategyInstance();
        instance.setId(1L);
        var credential = new QuantCredential();
        credential.setId(2L);
        credential.setRunMode("PAPER");
        var strategySymbol = new QuantStrategySymbol();
        strategySymbol.setIntervalCode("15m");
        var symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        // Current MA window is ready; only the long-position history scan is needed.
        var market = MarketRuntime.fromHistory(bars(OPEN.minusSeconds(63 * SECONDS), 63, -1), policy.newWindow("15m"));
        var runtime = new ActiveRuntime(instance, new QuantStrategy(), strategySymbol, credential, symbol, policy, Map.of(), market);
        var state = new QuantStrategyPositionState();
        state.setStatus("OPEN"); state.setDirection("LONG"); state.setPositionId(3L); state.setPositionQty(BigDecimal.ONE);
        state.setOpenedAt(LocalDateTime.ofInstant(OPEN, ZoneId.of("Asia/Shanghai")));
        state.setPositionCycleKey("old");
        runtime.state = state;
        var position = new QuantPosition();
        position.setId(3L); position.setPositionSide("LONG"); position.setQuantity(BigDecimal.ONE);
        runtime.position = position;
        runtime.markPositionFactsVerified();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(gateway.queryKlinesFrom(eq("LIVE"), eq("BTCUSDT"), eq("15m"), any(Instant.class), anyInt())).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(3, TimeUnit.SECONDS));
            return bars(call.getArgument(3), call.getArgument(4), 70);
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            service.schedule(new StrategyRuntimeCallbacks(executor, ignored -> fail("unexpected reconciliation"),
                (ignored, ignoredContext, force) -> fail("unexpected exit")), runtime);
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            synchronized (runtime) { runtime.state.setPositionCycleKey("replacement"); }
            release.countDown();
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        } finally { release.countDown(); }
        verify(protection, never()).recordFullExit(any(), any(), any());
    }
}
