package org.dromara.quant.strategy.hedge.service;

import org.dromara.quant.market.AccountBalanceCache;
import org.dromara.quant.market.AccountBalanceSnapshot;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.dualhedge.DualHedgeSignalSession;
import org.dromara.quant.strategy.dualhedge.DualHedgeSlopeSignalEvaluator;
import org.dromara.quant.strategy.hedge.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Tag("dev")
class DualHedgeEntryRoundFactoryTest {
    private final AccountBalanceCache balances = mock(AccountBalanceCache.class);
    private final QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
    private final DualHedgeEntryRoundFactory factory = new DualHedgeEntryRoundFactory(balances, rounds);

    @Test
    void createsBothLegTargetsFromOneFreshEquityAndMarketSnapshot() {
        when(balances.requireSnapshot(3L)).thenReturn(new AccountBalanceSnapshot(
            3L, new BigDecimal("5000"), new BigDecimal("10000"), Set.of(), System.nanoTime() + TimeUnit.SECONDS.toNanos(30)));
        when(rounds.create(any())).thenAnswer(call -> call.getArgument(0));

        QuantStrategyHedgeRound round = factory.create(strategy(), instance(), strategySymbol(), signal(),
            Map.of("marginRatio", new BigDecimal("0.10")));

        assertEquals(new BigDecimal("10000.0000000000000000"), round.getEntryEquitySnapshot());
        assertEquals(new BigDecimal("1000.0000000000000000"), round.getTargetMarginPerLeg());
        assertEquals(new BigDecimal("10000.0000000000000000"), round.getTargetNotionalPerLeg());
        assertEquals(10, round.getLeverage());
        assertEquals(new BigDecimal("110"), round.getReferencePrice());
        assertEquals("2026-12-10T00:00", round.getEntryKlineOpenTime().toString());
        assertEquals("2026-12-10T00:05", round.getSignalEventTime().toString());
        assertNotNull(round.getHedgeRoundKey());
        assertEquals(36, round.getHedgeRoundKey().length());
        assertNotNull(round.getLongIdempotencyKey());
        assertNotNull(round.getShortIdempotencyKey());
        assertNotEquals(round.getLongIdempotencyKey(), round.getShortIdempotencyKey());
        assertEquals(round.getLongIdempotencyKey(), round.getLongClientOrderId());
        assertEquals(round.getShortIdempotencyKey(), round.getShortClientOrderId());
        assertEquals(35, round.getLongClientOrderId().length());
        assertEquals(35, round.getShortClientOrderId().length());
        assertTrue(round.getLongClientOrderId().matches("DHL[0-9a-f]{32}"));
        assertTrue(round.getShortClientOrderId().matches("DHS[0-9a-f]{32}"));
        verify(balances).requireSnapshot(3L);
        verify(rounds).create(any());
    }

    @Test
    void sameInstanceSymbolAndKlineProduceStableRoundIdentity() {
        when(balances.requireSnapshot(3L)).thenReturn(new AccountBalanceSnapshot(
            3L, new BigDecimal("5000"), new BigDecimal("10000"), Set.of(), System.nanoTime() + TimeUnit.SECONDS.toNanos(30)));
        when(rounds.create(any())).thenAnswer(call -> call.getArgument(0));

        var first = factory.create(strategy(), instance(), strategySymbol(), signal(), Map.of());
        var second = factory.create(strategy(), instance(), strategySymbol(), signal(), Map.of());

        assertEquals(first.getHedgeRoundKey(), second.getHedgeRoundKey());
        assertEquals(first.getLongIdempotencyKey(), second.getLongIdempotencyKey());
        assertEquals(first.getShortIdempotencyKey(), second.getShortIdempotencyKey());
        assertEquals(first.getLongClientOrderId(), second.getLongClientOrderId());
        assertEquals(first.getShortClientOrderId(), second.getShortClientOrderId());
        verify(rounds, times(2)).create(any());
    }

    @Test
    void missingEquityDoesNotFallBackToWalletOrAvailableBalance() {
        when(balances.requireSnapshot(3L)).thenReturn(new AccountBalanceSnapshot(
            3L, new BigDecimal("5000"), null, Set.of(), System.nanoTime() + TimeUnit.SECONDS.toNanos(30)));

        assertThrows(IllegalStateException.class,
            () -> factory.create(strategy(), instance(), strategySymbol(), signal(), Map.of()));
        verifyNoInteractions(rounds);
    }

    @Test
    void unapprovedOrStaleMarketSnapshotCannotCreateRound() {
        var stale = signal();
        var snapshot = stale.snapshot();
        var invalid = new DualHedgeSignalSession.EvaluatedSnapshot(
            new DualHedgeSlopeSignalEvaluator.MarketSnapshot(snapshot.symbol(), snapshot.interval(),
                snapshot.klineOpenTime(), snapshot.klineOpenPrice(), snapshot.markPrice(),
                snapshot.markEventTime(), snapshot.markReceivedAt(), false, true),
            stale.evaluation());

        assertThrows(IllegalArgumentException.class,
            () -> factory.create(strategy(), instance(), strategySymbol(), invalid, Map.of()));
        verifyNoInteractions(balances, rounds);
    }

    private QuantStrategy strategy() {
        var strategy = new QuantStrategy();
        strategy.setId(1L);
        strategy.setPluginCode(DualHedgeSlopeSignalEvaluator.CODE);
        strategy.setDefaultLeverage(10);
        return strategy;
    }

    private QuantStrategyInstance instance() {
        var instance = new QuantStrategyInstance();
        instance.setId(2L);
        instance.setStrategyId(1L);
        instance.setStrategySymbolId(4L);
        instance.setCredentialId(3L);
        return instance;
    }

    private QuantStrategySymbol strategySymbol() {
        var symbol = new QuantStrategySymbol();
        symbol.setId(4L);
        symbol.setStrategyId(1L);
        return symbol;
    }

    private DualHedgeSignalSession.EvaluatedSnapshot signal() {
        Instant open = Instant.parse("2026-12-10T00:00:00Z");
        var snapshot = new DualHedgeSlopeSignalEvaluator.MarketSnapshot(
            "BTCUSDT", "15m", open, new BigDecimal("100"), new BigDecimal("110"),
            open.plusSeconds(300), open.plusSeconds(301), false, false);
        var evaluation = new DualHedgeSlopeSignalEvaluator.LiveEvaluation(
            open, new BigDecimal("110"), new BigDecimal("100"), new BigDecimal("10"),
            new BigDecimal("50"), new BigDecimal("45"), true);
        return new DualHedgeSignalSession.EvaluatedSnapshot(snapshot, evaluation);
    }
}
