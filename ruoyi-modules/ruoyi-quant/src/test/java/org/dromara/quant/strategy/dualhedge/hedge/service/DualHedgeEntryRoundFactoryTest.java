package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.market.AccountBalanceCache;
import org.dromara.quant.market.AccountBalanceSnapshot;
import org.dromara.quant.market.AccountPositionCache;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeTradingAccess;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.spi.StrategyRuntimeDefinitionSnapshot;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceSnapshot;
import org.dromara.quant.strategy.dualhedge.DualHedgeSignalSession;
import org.dromara.quant.strategy.dualhedge.DualHedgeSlopeSignalEvaluator;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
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
    @Test
    void marketQuantityClassifiesEachBoundaryButAllowsTheSameSignalAfterPriceChanges() {
        var zero = BigDecimal.ZERO; var one = BigDecimal.ONE; var ten = BigDecimal.TEN;
        assertEquals(DualHedgeEntryRoundFactory.EntryBlock.ZERO_QTY, assertThrows(DualHedgeEntryRoundFactory.EntryBlocked.class,
            () -> DualHedgeEntryRoundFactory.requireMarketQuantity(zero, one, one, ten, ten)).reason());
        assertEquals(DualHedgeEntryRoundFactory.EntryBlock.BELOW_MIN_QTY, assertThrows(DualHedgeEntryRoundFactory.EntryBlocked.class,
            () -> DualHedgeEntryRoundFactory.requireMarketQuantity(one, ten, ten, ten, ten)).reason());
        assertEquals(DualHedgeEntryRoundFactory.EntryBlock.ABOVE_MAX_QTY, assertThrows(DualHedgeEntryRoundFactory.EntryBlocked.class,
            () -> DualHedgeEntryRoundFactory.requireMarketQuantity(ten, ten, one, one, ten)).reason());
        assertEquals(DualHedgeEntryRoundFactory.EntryBlock.BELOW_MIN_NOTIONAL, assertThrows(DualHedgeEntryRoundFactory.EntryBlocked.class,
            () -> DualHedgeEntryRoundFactory.requireMarketQuantity(one, one, one, ten, ten)).reason());
        DualHedgeEntryRoundFactory.requireMarketQuantity(one, ten, one, ten, ten);
    }

    private final QuantProperties properties = new QuantProperties();
    private final AccountBalanceCache balances = mock(AccountBalanceCache.class);
    private final AccountPositionCache positions = mock(AccountPositionCache.class);
    private final StrategyRuntimeTradingAccess tradingAccess = mock(StrategyRuntimeTradingAccess.class);
    private final QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
    private final ExchangeGateway gateway = mock(ExchangeGateway.class);
    private final DualHedgeEntryRoundFactory factory = new DualHedgeEntryRoundFactory(properties, balances, positions, tradingAccess, rounds, gateway);

    @Test
    void createsBothLegTargetsFromOneFreshEquityAndMarketSnapshot() throws Exception {
        when(balances.requireSnapshotView(3L)).thenReturn(balanceView(new BigDecimal("10000"), 1L));
        when(positions.requireSnapshotView(3L)).thenReturn(positionView(1L));
        when(rounds.createNewSignal(any())).thenAnswer(call -> call.getArgument(0));

        var evaluatedSnapshot = signal();
        QuantStrategyHedgeRound round = factory.create("TESTNET", strategy(), instance(), strategySymbol(), prepared(), evaluatedSnapshot,
            17L, Map.of("marginRatio", new BigDecimal("0.10")));

        assertEquals(new BigDecimal("10000.0000000000000000"), round.getEntryEquitySnapshot());
        assertEquals(new BigDecimal("1000.0000000000000000"), round.getTargetMarginPerLeg());
        assertEquals(new BigDecimal("10000.0000000000000000"), round.getTargetNotionalPerLeg());
        assertEquals(10, round.getLeverage());
        var executionSnapshot = org.dromara.quant.util.QuantJsonMapper.readMap(round.getStrategyParamsSnapshot())
            .get("_executionSnapshot");
        assertNotNull(executionSnapshot);
        assertEquals(2, ((Map<?, ?>) executionSnapshot).get("firstProfitQuantityPolicyVersion"));
        assertEquals(0, new BigDecimal("0.001").compareTo(new BigDecimal(((Map<?, ?>) executionSnapshot).get("lotQuantityStep").toString())));
        assertEquals("ISOLATED", ((Map<?, ?>) executionSnapshot).get("marginMode"));
        assertEquals(17, new BigDecimal(((Number) ((Map<?, ?>) executionSnapshot).get("computeEpoch")).toString()).intValueExact());
        assertEquals(new BigDecimal("90.909"), new BigDecimal(((Number) ((Map<?, ?>) executionSnapshot).get("quantityPerLeg")).toString()));
        assertEquals(new BigDecimal("110"), round.getReferencePrice());
        assertEquals(java.time.LocalDateTime.ofInstant(evaluatedSnapshot.snapshot().klineOpenTime(), java.time.ZoneOffset.UTC), round.getEntryKlineOpenTime());
        assertEquals(java.time.LocalDateTime.ofInstant(evaluatedSnapshot.snapshot().markEventTime(), java.time.ZoneOffset.UTC), round.getSignalEventTime());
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
        verify(balances, times(2)).requireSnapshotView(3L);
        verify(tradingAccess, times(2)).requireCurrentPreparationForRuntime(eq(3L), eq("BTCUSDT"), any());
        verify(rounds).createNewSignal(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void onlyExplicitlyEnabledTestnetNewRoundFreezesWholeLegHardStop(boolean enabled) throws Exception {
        properties.getProtection().setTestnetWholeLegHardStopEnabled(enabled);
        when(balances.requireSnapshotView(3L)).thenReturn(balanceView(new BigDecimal("10000"),1L));
        when(positions.requireSnapshotView(3L)).thenReturn(positionView(1L));
        when(rounds.createNewSignal(any())).thenAnswer(call -> call.getArgument(0));
        var round=factory.create("TESTNET",strategy(),instance(),strategySymbol(),prepared(),signal(),17L,
            Map.of("marginRatio",new BigDecimal("0.10"),"_executionSnapshot",Map.of("nativeWholeLegHardStopVersion",1)));
        assertEquals(enabled,DualHedgeWholeLegHardStopPolicy.frozen(round.getStrategyParamsSnapshot(),"TESTNET"));
        assertFalse(DualHedgeWholeLegHardStopPolicy.frozen(round.getStrategyParamsSnapshot(),"LIVE"));
        assertEquals(2,((Map<?,?>)org.dromara.quant.util.QuantJsonMapper.readMap(round.getStrategyParamsSnapshot()).get("_executionSnapshot")).get("firstProfitQuantityPolicyVersion"));
        properties.getProtection().setTestnetWholeLegHardStopEnabled(!enabled);
        assertEquals(enabled,DualHedgeWholeLegHardStopPolicy.frozen(round.getStrategyParamsSnapshot(),"TESTNET"));
        assertFalse(DualHedgeWholeLegHardStopPolicy.frozen("{}","TESTNET"));
    }

    @Test
    void wholeLegFlagCannotBeFrozenForLiveEvenIfPreviouslyPresent() throws Exception {
        var map=new java.util.LinkedHashMap<String,Object>(); map.put("nativeWholeLegHardStopVersion",1);
        DualHedgeWholeLegHardStopPolicy.freeze(map,"LIVE",true);
        assertFalse(DualHedgeWholeLegHardStopPolicy.frozen(org.dromara.quant.util.QuantJsonMapper.writeMap(Map.of("_executionSnapshot",map)),"TESTNET"));
    }

    @Test void retryRebuildsEquityPriceSizeAndEpochFromItsOwnLiveEvaluation() throws Exception {
        when(balances.requireSnapshotView(3L)).thenReturn(balanceView(new BigDecimal("8000"), 2L));
        when(positions.requireSnapshotView(3L)).thenReturn(positionView(2L));
        when(rounds.createAfterUnsentExpiry(eq(91L), any(), any(), any())).thenAnswer(call -> {
            assertTrue(((java.util.function.BooleanSupplier)call.getArgument(3)).getAsBoolean());
            return call.getArgument(1);
        });
        var now=java.time.Instant.now();
        var s=new DualHedgeSlopeSignalEvaluator.MarketSnapshot("BTCUSDT","15m",now.minusSeconds(60),
            new BigDecimal("100"),new BigDecimal("125"),now,now,false,false);
        var ev=new DualHedgeSlopeSignalEvaluator.LiveEvaluation(s.klineOpenTime(),s.markPrice(),s.klineOpenPrice(),
            new BigDecimal("25"),new BigDecimal("64"),new BigDecimal("45"),true);
        var r=factory.create("TESTNET", strategy(),instance(),strategySymbol(),prepared(),new DualHedgeSignalSession.EvaluatedSnapshot(s,ev),
            31L,Map.of("marginRatio",new BigDecimal("0.10")),91L);
        assertEquals(0,new BigDecimal("8000").compareTo(r.getEntryEquitySnapshot()));
        assertEquals(new BigDecimal("125"),r.getReferencePrice()); assertEquals(DualHedgeSlopeSignalEvaluator.evaluateLive(s,Map.of()).orElseThrow().angleDegrees(),r.getEntryAngleDegrees());
        var frozen=(Map<?,?>) org.dromara.quant.util.QuantJsonMapper.readMap(r.getStrategyParamsSnapshot()).get("_executionSnapshot");
        assertEquals(0,new BigDecimal("64").compareTo(new BigDecimal(frozen.get("quantityPerLeg").toString())));
        assertEquals("31",frozen.get("computeEpoch").toString());verify(rounds,never()).createNewSignal(any());
    }

    @Test void staleApprovalAgainstAnOldThresholdCannotCreateARecheck() {
        assertThrows(IllegalArgumentException.class,()->factory.create("TESTNET", strategy(),instance(),strategySymbol(),prepared(),signal(),
            31L,Map.of("entryAngleDegrees",new BigDecimal("89.9")),91L));
        verifyNoInteractions(rounds);
    }

    @Test
    void sameInstanceSymbolAndKlineProduceStableRoundIdentity() {
        when(balances.requireSnapshotView(3L)).thenReturn(balanceView(new BigDecimal("10000"), 1L));
        when(positions.requireSnapshotView(3L)).thenReturn(positionView(1L));
        when(rounds.createNewSignal(any())).thenAnswer(call -> call.getArgument(0));

        var first = factory.create("TESTNET", strategy(), instance(), strategySymbol(), prepared(), signal(), 17L, Map.of());
        var second = factory.create("TESTNET", strategy(), instance(), strategySymbol(), prepared(), signal(), 17L, Map.of());

        assertEquals(first.getHedgeRoundKey(), second.getHedgeRoundKey());
        assertEquals(first.getLongIdempotencyKey(), second.getLongIdempotencyKey());
        assertEquals(first.getShortIdempotencyKey(), second.getShortIdempotencyKey());
        assertEquals(first.getLongClientOrderId(), second.getLongClientOrderId());
        assertEquals(first.getShortClientOrderId(), second.getShortClientOrderId());
        verify(rounds, times(2)).createNewSignal(any());
    }

    @Test
    void missingEquityDoesNotFallBackToWalletOrAvailableBalance() {
        when(balances.requireSnapshotView(3L)).thenReturn(balanceView(null, 1L));
        when(positions.requireSnapshotView(3L)).thenReturn(positionView(1L));

        assertThrows(IllegalStateException.class,
            () -> factory.create("TESTNET", strategy(), instance(), strategySymbol(), prepared(), signal(), 17L, Map.of()));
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
            () -> factory.create("TESTNET", strategy(), instance(), strategySymbol(), prepared(), invalid, 17L, Map.of()));
        verifyNoInteractions(balances, rounds);
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs={-3750L,3750L})
    void calibratedTestnetMarkUsesExchangeClockRatherThanLocalClock(long offsetMillis) {
        when(gateway.exchangeTimeOffsetMillis("TESTNET")).thenReturn(offsetMillis);
        when(balances.requireSnapshotView(3L)).thenReturn(balanceView(new BigDecimal("10000"), 1L));
        when(positions.requireSnapshotView(3L)).thenReturn(positionView(1L));
        when(rounds.createNewSignal(any())).thenAnswer(call -> call.getArgument(0));
        Instant localNow = Instant.now();
        Instant exchangeEvent = localNow.plusMillis(offsetMillis);
        Instant open = exchangeEvent.minusSeconds(30);
        var snapshot = new DualHedgeSlopeSignalEvaluator.MarketSnapshot("BTCUSDT","15m",open,
            new BigDecimal("100"),new BigDecimal("110"),exchangeEvent,localNow,false,false);
        var evaluated = new DualHedgeSignalSession.EvaluatedSnapshot(snapshot,
            DualHedgeSlopeSignalEvaluator.evaluateLive(snapshot,Map.of()).orElseThrow());
        assertNotNull(factory.create("TESTNET", strategy(), instance(), strategySymbol(), prepared(), evaluated, 17L, Map.of()));
        verify(gateway, atLeast(2)).exchangeTimeOffsetMillis("TESTNET");
        verify(gateway, never()).exchangeTimeOffsetMillis("LIVE");
    }

    @Test
    void calibratedClockDoesNotPermitStaleLocalReceiveOrCrossEnvironmentReuse() {
        when(gateway.exchangeTimeOffsetMillis("TESTNET")).thenReturn(-3750L);
        Instant localNow = Instant.now();
        Instant exchangeEvent = localNow.minusMillis(3750);
        Instant open = exchangeEvent.minusSeconds(30);
        var staleReceive = new DualHedgeSlopeSignalEvaluator.MarketSnapshot("BTCUSDT","15m",open,
            new BigDecimal("100"),new BigDecimal("110"),exchangeEvent,localNow.minusSeconds(4),false,false);
        var stale = new DualHedgeSignalSession.EvaluatedSnapshot(staleReceive,
            DualHedgeSlopeSignalEvaluator.evaluateLive(staleReceive,Map.of()).orElseThrow());
        var failure = assertThrows(DualHedgeEntryRoundFactory.EntryBlocked.class,
            () -> factory.create("TESTNET", strategy(), instance(), strategySymbol(), prepared(), stale, 17L, Map.of()));
        assertEquals("LOCAL_RECEIVE_STALE",failure.getMessage());
        var fresh = new DualHedgeSlopeSignalEvaluator.MarketSnapshot("BTCUSDT","15m",open,
            new BigDecimal("100"),new BigDecimal("110"),exchangeEvent,localNow,false,false);
        var evaluated = new DualHedgeSignalSession.EvaluatedSnapshot(fresh,
            DualHedgeSlopeSignalEvaluator.evaluateLive(fresh,Map.of()).orElseThrow());
        assertEquals("EXCHANGE_EVENT_STALE",assertThrows(DualHedgeEntryRoundFactory.EntryBlocked.class,
            () -> factory.create("LIVE", strategy(), instance(), strategySymbol(), prepared(), evaluated, 17L, Map.of())).getMessage());
        verifyNoInteractions(balances, positions, rounds);
    }

    @Test
    void oldMarkEventIsRejectedEvenWhenSubscriptionDidNotMarkItStale() {
        var current = signal();
        var snapshot = current.snapshot();
        Instant now = Instant.now();
        Instant klineOpenTime = now.minusSeconds(60);
        Instant markEventTime = now.minusSeconds(10);
        var oldEvent = new DualHedgeSlopeSignalEvaluator.MarketSnapshot(snapshot.symbol(), snapshot.interval(),
            klineOpenTime, snapshot.klineOpenPrice(), snapshot.markPrice(),
            markEventTime, now, false, false);
        var evaluation = new DualHedgeSlopeSignalEvaluator.LiveEvaluation(
            klineOpenTime, snapshot.markPrice(), snapshot.klineOpenPrice(),
            current.evaluation().slopePercent(), current.evaluation().angleDegrees(),
            current.evaluation().entryThresholdDegrees(), true);
        var staleByAge = new DualHedgeSignalSession.EvaluatedSnapshot(oldEvent, evaluation);

        var failure = assertThrows(DualHedgeEntryRoundFactory.EntryBlocked.class,
            () -> factory.create("TESTNET", strategy(), instance(), strategySymbol(), prepared(), staleByAge, 17L, Map.of()));
        assertEquals(DualHedgeEntryRoundFactory.EntryBlock.MARKET_STALE, failure.reason());
        assertEquals("EXCHANGE_EVENT_STALE", failure.getMessage());
        verifyNoInteractions(balances, positions, rounds);
    }

    @Test
    void markThatExpiresDuringRoundConstructionCannotBePersisted() throws InterruptedException {
        properties.getMarket().setMaxEventAgeMillis(100L);
        when(balances.requireSnapshotView(3L)).thenReturn(balanceView(new BigDecimal("10000"), 1L));
        when(positions.requireSnapshotView(3L)).thenAnswer(call -> {
            Thread.sleep(150L);
            return positionView(1L);
        });

        assertThrows(IllegalStateException.class,
            () -> factory.create("TESTNET", strategy(), instance(), strategySymbol(), prepared(), signal(), 17L, Map.of()));
        verifyNoInteractions(rounds);
    }

    @Test
    void balanceAndPositionSnapshotSkewBeyondBalanceFreshnessWindowRejectsRound() {
        long sampledAt = System.nanoTime();
        var balance = new AccountBalanceSnapshot(3L, new BigDecimal("5000"), new BigDecimal("10000"), Set.of(),
            sampledAt + TimeUnit.SECONDS.toNanos(30));
        when(balances.requireSnapshotView(3L)).thenReturn(
            new AccountBalanceCache.SnapshotView(balance, 1L, 0L, sampledAt));
        when(positions.requireSnapshotView(3L)).thenReturn(
            positionViewAt(1L, sampledAt - TimeUnit.SECONDS.toNanos(31)));

        assertThrows(IllegalStateException.class,
            () -> factory.create("TESTNET", strategy(), instance(), strategySymbol(), prepared(), signal(), 17L, Map.of()));
        verifyNoInteractions(rounds);
    }

    @Test
    void changedPositionSnapshotDuringRoundConstructionRejectsPersistence() {
        var original = positionView(1L);
        var changed = positionView(2L);
        when(balances.requireSnapshotView(3L)).thenReturn(balanceView(new BigDecimal("10000"), 1L));
        when(positions.requireSnapshotView(3L)).thenReturn(original, changed);

        assertThrows(IllegalStateException.class,
            () -> factory.create("TESTNET", strategy(), instance(), strategySymbol(), prepared(), signal(), 17L, Map.of()));
        verifyNoInteractions(rounds);
    }

    @Test
    void changedBalanceSnapshotDuringRoundConstructionRejectsPersistence() {
        var original = balanceView(new BigDecimal("10000"), 1L);
        var changed = balanceView(new BigDecimal("9000"), 2L);
        when(balances.requireSnapshotView(3L)).thenReturn(original, changed);
        when(positions.requireSnapshotView(3L)).thenReturn(positionView(1L));

        assertThrows(IllegalStateException.class,
            () -> factory.create("TESTNET", strategy(), instance(), strategySymbol(), prepared(), signal(), 17L, Map.of()));
        verifyNoInteractions(rounds);
    }

    private AccountPositionCache.SnapshotView positionView(long revision) {
        return positionViewAt(revision, System.nanoTime());
    }

    private AccountPositionCache.SnapshotView positionViewAt(long revision, long snapshotAtNanos) {
        return new AccountPositionCache.SnapshotView(java.util.List.of(), snapshotAtNanos, revision, 0L);
    }

    private RuntimeTradingPreparationSnapshot prepared() {
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3,
            new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("0.001"),
            BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("5"), "TRADING",
            BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        return new RuntimeTradingPreparationSnapshot(new ExchangeGateway.PositionMode(true), rule,
            System.nanoTime() + TimeUnit.SECONDS.toNanos(60));
    }

    private AccountBalanceCache.SnapshotView balanceView(BigDecimal equity, long revision) {
        var snapshot = new AccountBalanceSnapshot(3L, new BigDecimal("5000"), equity, Set.of(),
            System.nanoTime() + TimeUnit.SECONDS.toNanos(30));
        return new AccountBalanceCache.SnapshotView(snapshot, revision, 0L, System.nanoTime());
    }

    private StrategyRuntimeDefinitionSnapshot strategy() {
        return new StrategyRuntimeDefinitionSnapshot(1L, DualHedgeSlopeSignalEvaluator.CODE, 10, "ISOLATED");
    }

    private StrategyRuntimeInstanceSnapshot instance() {
        return new StrategyRuntimeInstanceSnapshot(2L, 1L, 4L, 3L);
    }

    private QuantStrategySymbol strategySymbol() {
        var symbol = new QuantStrategySymbol();
        symbol.setId(4L);
        symbol.setStrategyId(1L);
        symbol.setMarginMode("ISOLATED");
        return symbol;
    }

    private DualHedgeSignalSession.EvaluatedSnapshot signal() {
        Instant now = Instant.now();
        Instant open = Instant.ofEpochSecond((now.getEpochSecond() / 900L) * 900L);
        var snapshot = new DualHedgeSlopeSignalEvaluator.MarketSnapshot(
            "BTCUSDT", "15m", open, new BigDecimal("100"), new BigDecimal("110"),
            now, now, false, false);
        var evaluation = new DualHedgeSlopeSignalEvaluator.LiveEvaluation(
            open, new BigDecimal("110"), new BigDecimal("100"), new BigDecimal("10"),
            new BigDecimal("50"), new BigDecimal("45"), true);
        return new DualHedgeSignalSession.EvaluatedSnapshot(snapshot, evaluation);
    }
}
