package org.dromara.quant.strategy.klineslope;

import org.dromara.quant.strategy.EntryEvaluation;
import org.dromara.quant.strategy.EntryMarketData;
import org.dromara.quant.strategy.EntrySignal;
import org.dromara.quant.strategy.ExitSignal;
import org.dromara.quant.strategy.ProtectionSignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyMarketTelemetry;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@org.junit.jupiter.api.Tag("dev")
class KlineSlopeRateStrategyTest {
    private final KlineSlopeRateStrategy strategy = new KlineSlopeRateStrategy();

    @Test
    void exposesDecimalStrategyDefaultsAsBigDecimalValues() {
        Map<String, Object> example = strategy.descriptor().paramsExample();

        assertTrue(example.get("entryAngleDegrees") instanceof BigDecimal);
        assertTrue(example.get("firstProfitTakingRate") instanceof BigDecimal);
        assertTrue(example.get("firstClosePositionRate") instanceof BigDecimal);
        assertTrue(example.get("stepRatio") instanceof BigDecimal);
        assertTrue(example.get("localStopLossRate") instanceof BigDecimal);
    }

    @Test
    void decisionContextExposesMaFilterFreshnessAndProtectionStep() {
        StrategyContext context = context("LONG", new BigDecimal("100"), null, new BigDecimal("104"),
            true, new BigDecimal("104"), null);
        Map<String, Object> indicators = Map.of(
            "maReady", true,
            "ma5", new BigDecimal("101"),
            "ma7", new BigDecimal("100"),
            "lastClosedKlineOpenTime", "2026-12-03T10:00:00Z",
            "closedKlines", 7);

        Map<String, Object> extension = strategy.decisionContext(context,
            Map.of("entryMaDirectionFilterEnabled", true), indicators);

        assertEquals(true, extension.get("entryMaDirectionFilterEnabled"));
        assertEquals(new BigDecimal("101"), extension.get("ma5"));
        assertEquals(new BigDecimal("100"), extension.get("ma7"));
        assertEquals("2026-12-03T10:00:00Z", extension.get("lastClosedKlineOpenTime"));
        assertEquals(7, extension.get("closedKlines"));
        assertEquals(context.highestStep(), extension.get("highestStep"));
    }

    @Test
    void freezesAndResolvesProtectionPolicyVersionsThroughPluginContract() {
        Map<String, Object> frozen = strategy.freezePositionParams(Map.of("localStopLossRate", "0.08"));
        assertEquals(3, strategy.protectionPolicyVersion(frozen));
        assertTrue(strategy.supportsFrozenPositionParams(frozen));
        org.junit.jupiter.api.Assertions.assertNull(strategy.frozenStopLossRatio(frozen));
        assertEquals(0, new BigDecimal("0.08").compareTo(KlineSlopeRateStrategy.localStopLossRate(frozen)));

        Map<String, Object> legacyV2 = Map.of(KlineSlopeRateStrategy.PROTECTION_POLICY_VERSION_KEY, 2);
        assertEquals(2, strategy.protectionPolicyVersion(legacyV2));
        assertTrue(strategy.supportsFrozenPositionParams(legacyV2));
        assertTrue(strategy.supportsFrozenPositionParams(Map.of()));
        org.junit.jupiter.api.Assertions.assertFalse(strategy.supportsFrozenPositionParams(
            Map.of(KlineSlopeRateStrategy.PROTECTION_POLICY_VERSION_KEY, 4)));
        org.junit.jupiter.api.Assertions.assertFalse(strategy.currentPositionParams(frozen)
            .containsKey(KlineSlopeRateStrategy.PROTECTION_POLICY_VERSION_KEY));
    }

    @Test
    void protectionStopPricePreservesV2ContractAndV3MarkPriceRules() {
        BigDecimal entry = new BigDecimal("100");
        BigDecimal ratio = new BigDecimal("0.05");
        BigDecimal v2 = strategy.protectionStopPrice(entry, "LONG", ratio, 10,
            Map.of(KlineSlopeRateStrategy.PROTECTION_POLICY_VERSION_KEY, 2));
        BigDecimal v3 = strategy.protectionStopPrice(entry, "LONG", ratio, 10,
            Map.of(KlineSlopeRateStrategy.PROTECTION_POLICY_VERSION_KEY, 3));
        assertEquals(0, new BigDecimal("99.5").compareTo(v2));
        assertTrue(v3.compareTo(v2) > 0);
    }

    @Test
    void protectionStepCalculationIsProvidedByPluginContractAndNeverRegresses() {
        StrategyContext peak = context("LONG", new BigDecimal("100"), null, new BigDecimal("100.5"),
            false, new BigDecimal("104"), null);
        int reached = strategy.evaluateProtectionStep(peak, Map.of("stepRatio", "0.10"));
        assertEquals(4, reached);

        StrategyContext retraced = context("LONG", new BigDecimal("100"), null, new BigDecimal("100.5"),
            false, new BigDecimal("104"), null);
        StrategyContext withPersistedStep = new StrategyContext(retraced.symbol(), retraced.direction(), retraced.entryPrice(),
            retraced.currentPrice(), retraced.referencePrice(), retraced.previousKlineOpenPrice(), retraced.klineOpenTime(),
            retraced.klineClosed(), retraced.eventTime(), retraced.quantity(), retraced.initialPositionQuantity(),
            retraced.initialMargin(), retraced.leverage(), retraced.highestPriceSinceEntry(), retraced.lowestPriceSinceEntry(),
            retraced.firstTakeProfitTriggered(), 5, retraced.markPrice());
        assertEquals(5, strategy.evaluateProtectionStep(withPersistedStep, Map.of("stepRatio", "0.10")));
        assertTrue(strategy.supportsProtectionSteps());
        assertTrue(strategy.syncProtectionsOnStepAdvance());
    }

    @Test
    void maximumFavorableReturnRateUsesPersistedPriceExtrema() {
        StrategyContext context = context("LONG", new BigDecimal("100"), null, new BigDecimal("100.5"),
            false, new BigDecimal("104"), null);
        assertEquals(0, new BigDecimal("0.4").compareTo(
            strategy.maximumFavorableReturnRate(context, Map.of("stepRatio", "0.10"))));
    }

    @Test
    void declaresStrategyProtectionLifecycleCapabilitiesThroughPluginContract() {
        assertTrue(strategy.supportsMarketTelemetry());
        assertTrue(strategy.requiresEntryProtectionCleanup());
        assertTrue(strategy.requiresPostOpenLocalProtectionCheck());
    }

    @Test
    void declaresPrimaryMarketHistoryRequirementsThroughPluginContract() {
        assertEquals(2, strategy.requiredPrimaryMarketHistoryBars("15m", Map.of()));
        assertEquals(8, strategy.requiredPrimaryMarketHistoryBars("1m", Map.of()));
        assertTrue(strategy.requiresPrimaryMarketReference());
    }

    @Test
    void entryMarketDataRequirementDefaultsToEnabledAndCanBeDisabled() {
        assertTrue(strategy.requiresEntryMarketData(Map.of()));
        assertTrue(strategy.requiresEntryMarketData(null));
        org.junit.jupiter.api.Assertions.assertFalse(
            strategy.requiresEntryMarketData(Map.of("entryMaDirectionFilterEnabled", false)));
    }

    @Test
    void waitsForFreshMarketDataOnlyAfterSlopeEntryConditionIsMet() {
        StrategyContext rising = context(null, null, new BigDecimal("100"), new BigDecimal("102"), false, null, null);
        EntryEvaluation waiting = strategy.evaluateEntry(rising, Map.of(), EntryMarketData.unavailable("STALE_EVENT"));
        assertEquals(EntryEvaluation.Status.WAITING_MARKET_DATA, waiting.status());
        assertEquals("STALE_EVENT", waiting.reason());

        StrategyContext flat = context(null, null, new BigDecimal("100"), new BigDecimal("100.1"), false, null, null);
        assertEquals(EntryEvaluation.Status.NO_SIGNAL,
            strategy.evaluateEntry(flat, Map.of(), EntryMarketData.unavailable("STALE_EVENT")).status());
    }

    @Test
    void entryEvaluationAllowsSignalWhenMaDirectionMatches() {
        StrategyContext rising = context(null, null, new BigDecimal("100"), new BigDecimal("102"), false, null, null);
        EntryMarketData marketData = EntryMarketData.ready(Map.of(
            "ma5", new BigDecimal("101.5"), "ma7", new BigDecimal("101.2")));
        EntryEvaluation result = strategy.evaluateEntry(rising, Map.of(), marketData);
        assertEquals(EntryEvaluation.Status.SIGNAL_READY, result.status());
        assertEquals(EntrySignal.Direction.LONG, result.signal().orElseThrow().direction());
    }

    @Test
    void entryEvaluationReusesTelemetryCalculatedForTheSameMarketEvent() {
        StrategyContext context = context(null, null, new BigDecimal("100"), new BigDecimal("98"), false, null, null);
        StrategyMarketTelemetry telemetry = new StrategyMarketTelemetry(
            new BigDecimal("102"), new BigDecimal("100"), new BigDecimal("2.00"),
            new BigDecimal("63.43"), 63.43d, new BigDecimal("60"), true);
        EntryMarketData marketData = EntryMarketData.ready(Map.of(
            "ma5", new BigDecimal("101.5"), "ma7", new BigDecimal("101.2"))).withTelemetry(telemetry);

        EntryEvaluation result = strategy.evaluateEntry(context, Map.of(), marketData);

        assertEquals(EntryEvaluation.Status.SIGNAL_READY, result.status());
        assertEquals(EntrySignal.Direction.LONG, result.signal().orElseThrow().direction());
    }

    @Test
    void exposesSlopeThroughGenericMarketTelemetry() {
        StrategyContext context = context(null, null, new BigDecimal("100"), new BigDecimal("102"), false, null, null);
        assertTrue(strategy.supportsMarketTelemetry());
        StrategyMarketTelemetry telemetry = strategy.evaluateMarketTelemetry(context, Map.of("entryAngleDegrees", 60));
        assertEquals(EntrySignal.Direction.LONG,
            telemetry.rawDegrees() > 0 ? EntrySignal.Direction.LONG : EntrySignal.Direction.SHORT);
        assertEquals(0, new BigDecimal("2.00").compareTo(telemetry.slopePercent()));
        assertTrue(telemetry.entryApproved());
    }

    @Test
    void slopeDiagnosticLogIsRateLimitedPerSymbol() {
        String symbol = "TEST-" + java.util.UUID.randomUUID();
        assertTrue(KlineSlopeRateStrategy.shouldLogSlope(symbol, 1_000));
        org.junit.jupiter.api.Assertions.assertFalse(KlineSlopeRateStrategy.shouldLogSlope(symbol, 1_001));
        assertTrue(KlineSlopeRateStrategy.shouldLogSlope(symbol, 6_000));
    }

    @Test
    void slopeExactlyAtThresholdDoesNotApproveEntry() {
        StrategyContext context = context(null, null, new BigDecimal("100"), new BigDecimal("273.21"), false, null, null);
        KlineSlopeRateStrategy.SlopeEvaluation initial = KlineSlopeRateStrategy.calculateSlope(context, Map.of("entryAngleDegrees", 60));
        BigDecimal exactThreshold = BigDecimal.valueOf(initial.rawDegrees());

        KlineSlopeRateStrategy.SlopeEvaluation exact = KlineSlopeRateStrategy.calculateSlope(
            context, Map.of("entryAngleDegrees", exactThreshold));
        KlineSlopeRateStrategy.SlopeEvaluation below = KlineSlopeRateStrategy.calculateSlope(
            context, Map.of("entryAngleDegrees", exactThreshold.subtract(new BigDecimal("0.000001"))));

        org.junit.jupiter.api.Assertions.assertFalse(exact.entryApproved());
        assertTrue(below.entryApproved());
    }

    @Test
    void opensLongWhenRealtimeSlopeExceedsThreshold() {
        StrategyContext c = context(null, null, new BigDecimal("100"), new BigDecimal("102"), false, null, null);
        assertEquals(EntrySignal.Direction.LONG, strategy.evaluateEntry(c, Map.of("entryAngleDegrees", 1, "entryMaDirectionFilterEnabled", false)).orElseThrow().direction());
    }

    @Test
    void oneMinuteMaDirectionFilterAllowsLongOnlyWhenMa5AboveMa7() {
        StrategyContext c = context(null, null, new BigDecimal("100"), new BigDecimal("102"), false, null, null);
        var signal = strategy.evaluateEntry(c, Map.of(), new BigDecimal("101.5"), new BigDecimal("101.2")).orElseThrow();
        assertEquals(EntrySignal.Direction.LONG, signal.direction());
        assertTrue(signal.reason().contains("1分钟5MA高于7MA"));
    }

    @Test
    void oneMinuteMaDirectionFilterRejectsLongWhenMa5BelowMa7() {
        StrategyContext c = context(null, null, new BigDecimal("100"), new BigDecimal("102"), false, null, null);
        assertTrue(strategy.evaluateEntry(c, Map.of(), new BigDecimal("101.0"), new BigDecimal("101.2")).isEmpty());
    }

    @Test
    void usesProvidedSlopeEvaluationInsteadOfRecalculatingFromContext() {
        StrategyContext context = context(null, null, new BigDecimal("100"), new BigDecimal("98"), false, null, null);
        KlineSlopeRateStrategy.SlopeEvaluation decisionSlope = new KlineSlopeRateStrategy.SlopeEvaluation(
            new BigDecimal("102"), new BigDecimal("100"), new BigDecimal("2.00"),
            new BigDecimal("63.43"), 63.43d, new BigDecimal("60"), true
        );

        EntrySignal signal = strategy.evaluateEntry(context, Map.of(), new BigDecimal("101.5"),
            new BigDecimal("101.2"), decisionSlope).orElseThrow();

        assertEquals(EntrySignal.Direction.LONG, signal.direction());
        assertTrue(signal.reason().contains("1分钟5MA高于7MA"));
    }


    @Test
    void oneMinuteMaDirectionFilterAllowsShortOnlyWhenMa5BelowMa7() {
        StrategyContext c = context(null, null, new BigDecimal("100"), new BigDecimal("98"), false, null, null);
        var signal = strategy.evaluateEntry(c, Map.of(), new BigDecimal("98.8"), new BigDecimal("99.0")).orElseThrow();
        assertEquals(EntrySignal.Direction.SHORT, signal.direction());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "LONG,101.2,101.2",
        "SHORT,99.0,99.0",
        "SHORT,99.2,99.0"
    })
    void oneMinuteMaDirectionFilterRejectsEqualOrOppositeAlignment(String direction, String ma5, String ma7) {
        StrategyContext c = context(null, null, new BigDecimal("100"),
            "LONG".equals(direction) ? new BigDecimal("102") : new BigDecimal("98"), false, null, null);
        assertTrue(strategy.evaluateEntry(c, Map.of(), new BigDecimal(ma5), new BigDecimal(ma7)).isEmpty());
    }

    @Test
    void oneMinuteMaDirectionFilterWaitsForSevenClosedCandlesUnlessDisabled() {
        StrategyContext c = context(null, null, new BigDecimal("100"), new BigDecimal("102"), false, null, null);
        assertTrue(strategy.evaluateEntry(c, Map.of(), null, null).isEmpty());
        assertEquals(EntrySignal.Direction.LONG, strategy.evaluateEntry(c, Map.of("entryMaDirectionFilterEnabled", false), null, null)
            .orElseThrow().direction());
    }

    @Test
    void firstTakeProfitClosesConfiguredHalf() {
        StrategyContext c = context("LONG", new BigDecimal("100"), null, new BigDecimal("101"), false, new BigDecimal("101"), null);
        var exit = strategy.evaluateExit(c, Map.of("firstProfitTakingRate", "0.10", "firstClosePositionRate", "0.50")).getFirst();
        assertEquals(KlineSlopeRateStrategy.EXIT_FIRST_TP, exit.type());
        assertEquals(0, new BigDecimal("0.50").compareTo(exit.quantityRate()));
        assertTrue(exit.reason().contains("首次止盈阈值=10%"));
    }

    @Test
    void exposesInitialTakeProfitQuantityRateThroughPluginContract() {
        assertEquals(0, new BigDecimal("0.50").compareTo(strategy.initialTakeProfitQuantityRate(Map.of())));
        assertEquals(0, new BigDecimal("0.30").compareTo(
            strategy.initialTakeProfitQuantityRate(Map.of("firstClosePositionRate", "0.30"))));
    }

    @Test
    void localFallbackStopLossUsesItsOwnParameterAndIsNotFrozenAsHardStop() {
        Map<String, Object> params = Map.of("localStopLossRate", "0.08");
        org.junit.jupiter.api.Assertions.assertNull(strategy.frozenStopLossRatio(params));

        StrategyContext beforeThreshold = context("LONG", new BigDecimal("100"), null,
            new BigDecimal("99.4"), false, new BigDecimal("100"), null);
        assertTrue(strategy.evaluateExit(beforeThreshold, params).isEmpty());

        StrategyContext atThreshold = context("LONG", new BigDecimal("100"), null,
            new BigDecimal("99.2"), false, new BigDecimal("100"), null);
        assertEquals(KlineSlopeRateStrategy.EXIT_LOCAL_STOP,
            strategy.evaluateExit(atThreshold, params).getFirst().type());
    }

    @Test
    void localStopUsesFivePercentReturnByDefault() {
        StrategyContext c = context("LONG", new BigDecimal("100"), null, new BigDecimal("99.4"), false, new BigDecimal("100"), null);
        var exit = strategy.evaluateExit(c, Map.of()).getFirst();
        assertEquals(KlineSlopeRateStrategy.EXIT_LOCAL_STOP, exit.type());
        assertTrue(exit.reason().contains("止损阈值=-5%"));
    }

    @Test
    void trailingClosesAtPreviousStepAfterFirstTakeProfit() {
        // 10x 杠杆：最高价 102.1 => 21% 回报率，处于 n=2；回撤到 101 => 10% 锁盈线，触发剩余全平。
        StrategyContext c = context("LONG", new BigDecimal("100"), null, new BigDecimal("101"), true, new BigDecimal("102.1"), null);
        var exit = strategy.evaluateExit(c, Map.of()).getFirst();
        assertEquals(KlineSlopeRateStrategy.EXIT_STEP_TP, exit.type());
        assertTrue(exit.reason().contains("阶梯实际最高回报率="));
        assertTrue(exit.reason().contains("回撤保护比例=10%"));
    }

    @Test
    void protectionContainsBinanceFirstTpAndLocalStopBeforePartialClose() {
        StrategyContext c = context("LONG", new BigDecimal("100"), null, new BigDecimal("100.5"), false, new BigDecimal("100.5"), null);
        var protections = strategy.evaluateProtection(c, Map.of());
        assertEquals(2, protections.size());
        assertTrue(protections.stream().anyMatch(p -> p.type().equals(KlineSlopeRateStrategy.PROTECTION_FIRST_TP) && p.orderType().equals("TAKE_PROFIT_MARKET")));
        assertTrue(protections.stream().anyMatch(p -> p.type().equals(KlineSlopeRateStrategy.PROTECTION_LOCAL_STOP) && p.orderType().equals("STOP_MARKET")));
    }

    @Test
    void frozenHardStopIsFirstProtectionIntent() {
        StrategyContext c = context("LONG", new BigDecimal("100"), null, new BigDecimal("100.5"), false, new BigDecimal("100.5"), null);
        var protections = strategy.evaluateProtection(c, Map.of(), new BigDecimal("0.05"), null, null);
        assertEquals("HARD_STOP", protections.getFirst().type());
        assertEquals(0, new BigDecimal("99.5").compareTo(protections.getFirst().triggerPrice()));
    }

    @Test
    void normalizedHardStopIntentProducesHardStopExit() {
        StrategyContext c = context("LONG", new BigDecimal("100"), null, new BigDecimal("99.5"), false, new BigDecimal("100"), null);
        ProtectionSignal hardStop = new ProtectionSignal("HARD_STOP", "STOP_MARKET", BigDecimal.ONE,
            ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("99.5"), "固定硬止损");
        var exits = strategy.evaluateProtectionExit(c, Map.of(), java.util.List.of(hardStop));
        assertEquals("HARD_STOP_LOSS", exits.getFirst().type());
        assertEquals("HARD_STOP", exits.getFirst().exchangeProtectionType());
    }


    @Test
    void shortProtectionPricesUseLeveragedReturnSemantics() {
        StrategyContext c = new StrategyContext("BTCUSDT", "SHORT", new BigDecimal("100"), new BigDecimal("99.5"), new BigDecimal("99.5"), new BigDecimal("100"),
            Instant.ofEpochMilli(1_000), false, Instant.ofEpochMilli(2_000), BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("10"), 10, null, new BigDecimal("99.5"), false);
        var protections = strategy.evaluateProtection(c, Map.of());
        var firstTp = protections.stream().filter(p -> p.type().equals(KlineSlopeRateStrategy.PROTECTION_FIRST_TP)).findFirst().orElseThrow();
        var localStop = protections.stream().filter(p -> p.type().equals(KlineSlopeRateStrategy.PROTECTION_LOCAL_STOP)).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("99.000000000000").compareTo(firstTp.triggerPrice().setScale(12)));
        assertEquals(0, new BigDecimal("100.500000000000").compareTo(localStop.triggerPrice().setScale(12)));
    }

    @Test
    void localStopMirrorRemainsAfterFirstTpBeforeNextStep() {
        StrategyContext c = context("LONG", new BigDecimal("100"), null, new BigDecimal("100.5"), true, new BigDecimal("100.5"), null);
        var protections = strategy.evaluateProtection(c, Map.of("stepRatio", "0.20"));
        assertTrue(protections.stream().anyMatch(p -> p.type().equals(KlineSlopeRateStrategy.PROTECTION_LOCAL_STOP)));
    }

    @Test
    void stepProtectionActivatesBeforeFirstTpFillConfirmation() {
        StrategyContext pending = context("LONG", new BigDecimal("100"), null, new BigDecimal("101"), false, new BigDecimal("101"), null);
        var pendingSignals = strategy.evaluateProtection(pending, Map.of("firstProfitTakingRate", "0.10", "stepRatio", "0.10"));
        assertTrue(pendingSignals.stream().anyMatch(p -> p.type().equals("FIRST_TP")));
        var pendingStep = pendingSignals.stream().filter(p -> p.type().equals("STEP_TP")).findFirst().orElseThrow();
        assertEquals(1, pendingStep.stepIndex());
        assertEquals(0, new BigDecimal("100").compareTo(pendingStep.triggerPrice()));

        StrategyContext confirmed = context("LONG", new BigDecimal("100"), null, new BigDecimal("101"), true, new BigDecimal("101"), null);
        var confirmedSignals = strategy.evaluateProtection(confirmed, Map.of("firstProfitTakingRate", "0.10", "stepRatio", "0.10"));
        var confirmedStep = confirmedSignals.stream().filter(p -> p.type().equals("STEP_TP")).findFirst().orElseThrow();
        assertEquals(1, confirmedStep.stepIndex());
        assertEquals(0, new BigDecimal("100").compareTo(confirmedStep.triggerPrice()));
    }

    @Test
    void ladderSignalPrecedesFirstTpWhenTheirTriggerPricesOverlap() {
        StrategyContext c = context("LONG", new BigDecimal("100"), null, new BigDecimal("101"), false, new BigDecimal("102"), null);
        var signals = strategy.evaluateProtection(c, Map.of("firstProfitTakingRate", "0.10", "stepRatio", "0.10"));
        int stepIndex = java.util.stream.IntStream.range(0, signals.size())
            .filter(index -> "STEP_TP".equals(signals.get(index).type())).findFirst().orElseThrow();
        int firstIndex = java.util.stream.IntStream.range(0, signals.size())
            .filter(index -> "FIRST_TP".equals(signals.get(index).type())).findFirst().orElseThrow();
        assertTrue(stepIndex < firstIndex);
        assertEquals(0, new BigDecimal("101").compareTo(signals.get(stepIndex).triggerPrice()));
    }

    @Test
    void stepExitDoesNotWaitForFirstTpFillConfirmation() {
        StrategyContext c = context("LONG", new BigDecimal("100"), null, new BigDecimal("100"), false, new BigDecimal("101"), null);
        var exit = strategy.evaluateExit(c, Map.of("firstProfitTakingRate", "0.10", "stepRatio", "0.10")).getFirst();
        assertEquals(KlineSlopeRateStrategy.EXIT_STEP_TP, exit.type());
        assertEquals(ExitSignal.QuantityBase.CURRENT, exit.quantityBase());
        assertEquals(0, BigDecimal.ONE.compareTo(exit.quantityRate()));
    }

    @Test
    void retracingBelowReachedStepKeepsSameStepProtectionAfterFirstTpFill() {
        StrategyContext c = context("LONG", new BigDecimal("100"), null, new BigDecimal("100.5"), true, new BigDecimal("101"), null);
        var step =
            strategy.evaluateProtection(c, Map.of("firstProfitTakingRate", "0.10", "stepRatio", "0.10")).stream().filter(p -> p.type().equals("STEP_TP")).findFirst().orElseThrow();
        assertEquals(1, step.stepIndex());
        assertEquals(0, new BigDecimal("100").compareTo(step.triggerPrice()));
    }

    @Test
    void twentyFivePercentPeakLocksTenPercentFromZeroAnchor() {
        StrategyContext c = context("LONG", new BigDecimal("100"), null, new BigDecimal("101"), true, new BigDecimal("102.5"), null);
        var step = strategy.evaluateProtection(c, Map.of()).stream().filter(p -> p.type().equals("STEP_TP")).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("101").compareTo(step.triggerPrice()));
        assertEquals(KlineSlopeRateStrategy.EXIT_STEP_TP, strategy.evaluateExit(c, Map.of()).getFirst().type());
    }

    @Test
    void shortMarkPricePeakAdvancesToFourthStepAndLocksThirtyPercent() {
        // MARK 最低价对应约 40.88% 杠杆回报率；即使当前成交价反弹，仍应保留第 4 阶。
        StrategyContext c = new StrategyContext("VVVUSDT", "SHORT", new BigDecimal("20.870"), new BigDecimal("20.057"),
            new BigDecimal("20.057"), null, Instant.ofEpochMilli(1_000), false, Instant.ofEpochMilli(2_000),
            new BigDecimal("73.81"), new BigDecimal("73.81"), new BigDecimal("148.04"), 10,
            null, new BigDecimal("20.0167"), true, 4);
        var step = strategy.evaluateProtection(c, Map.of("stepRatio", "0.10")).stream()
            .filter(p -> p.type().equals("STEP_TP")).findFirst().orElseThrow();

        assertEquals(4, step.stepIndex());
        assertEquals(0, new BigDecimal("20.2439").compareTo(step.triggerPrice().setScale(4, java.math.RoundingMode.HALF_UP)));
        assertTrue(step.reason().contains("锁定回报率=30%"));
    }

    @Test
    void persistedHighestStepDoesNotFallWhenPriceRetraces() {
        StrategyContext c = new StrategyContext("VVVUSDT", "SHORT", new BigDecimal("20.870"), new BigDecimal("20.300"),
            new BigDecimal("20.300"), null, Instant.ofEpochMilli(1_000), false, Instant.ofEpochMilli(2_000),
            new BigDecimal("73.81"), new BigDecimal("73.81"), new BigDecimal("148.04"), 10,
            null, new BigDecimal("20.0167"), true, 4);
        var step = strategy.evaluateProtection(c, Map.of("stepRatio", "0.10")).stream()
            .filter(p -> p.type().equals("STEP_TP")).findFirst().orElseThrow();

        assertEquals(4, step.stepIndex());
        assertEquals(0, new BigDecimal("20.2439").compareTo(step.triggerPrice().setScale(4, java.math.RoundingMode.HALF_UP)));
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"LONG,5", "SHORT,5", "LONG,20", "SHORT,20"})
    void stopThresholdEqualsBoundaryAndProfitConversionUsesSameLeverage(String direction, int leverage) {
        BigDecimal entry = new BigDecimal("100");
        BigDecimal stop = KlineSlopeRateStrategy.priceForReturn(entry, direction, new BigDecimal("-0.05"), leverage);
        var c = new StrategyContext("BTCUSDT", direction, entry, stop, null, entry, Instant.now(), false, Instant.now(), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.TEN, leverage
            , entry, entry, false);
        assertEquals(KlineSlopeRateStrategy.EXIT_LOCAL_STOP, strategy.evaluateExit(c, Map.of()).getFirst().type());
        var mirror = strategy.evaluateProtection(c, Map.of()).stream().filter(p -> p.type().equals("LOCAL_STOP")).findFirst().orElseThrow();
        assertEquals(0, stop.compareTo(mirror.triggerPrice()));
    }

    @Test
    void markPriceRoiConversionUsesMarkNotionalFormulaForBothDirections() {
        assertEquals(0, new BigDecimal("102.0408163265306122").compareTo(
            KlineSlopeRateStrategy.priceForMarkReturn(new BigDecimal("100"), "LONG", new BigDecimal("0.20"), 10)));
        assertEquals(0, new BigDecimal("98.0392156862745098").compareTo(
            KlineSlopeRateStrategy.priceForMarkReturn(new BigDecimal("100"), "SHORT", new BigDecimal("0.20"), 10)));
        assertEquals(0, new BigDecimal("99.5024875621890547").compareTo(
            KlineSlopeRateStrategy.priceForMarkReturn(new BigDecimal("100"), "LONG", new BigDecimal("-0.05"), 10)));
    }

    @Test
    void v3ProtectionSignalsUseMarkPriceRoiWithoutChangingContractPriceLadder() {
        StrategyContext context = context("LONG", new BigDecimal("100"), null, new BigDecimal("101"), false, new BigDecimal("101"), null);
        Map<String, Object> params = Map.of(
            KlineSlopeRateStrategy.PROTECTION_POLICY_VERSION_KEY, 3,
            "firstProfitTakingRate", "0.10",
            "stepRatio", "0.10"
        );
        var signals = strategy.evaluateProtection(context, params);
        var first = signals.stream().filter(signal -> signal.type().equals("FIRST_TP")).findFirst().orElseThrow();
        var step = signals.stream().filter(signal -> signal.type().equals("STEP_TP")).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("101.0101010101010101").compareTo(first.triggerPrice()));
        assertEquals(0, new BigDecimal("100").compareTo(step.triggerPrice()));
        assertEquals(1, step.stepIndex());
    }

    @Test
    void markPricePeakDoesNotAdvanceContractPriceLadder() {
        StrategyContext context = new StrategyContext("BTCUSDT", "LONG", new BigDecimal("100"), new BigDecimal("100"),
            new BigDecimal("100"), new BigDecimal("100"), Instant.now(), false, Instant.now(), BigDecimal.ONE, BigDecimal.ONE,
            BigDecimal.TEN, 10, new BigDecimal("100"), new BigDecimal("100"), false, 0, new BigDecimal("120"));
        assertEquals(0, KlineSlopeRateStrategy.reachedStep(context, Map.of("stepRatio", "0.10")));
        assertTrue(strategy.evaluateProtection(context, Map.of(
            KlineSlopeRateStrategy.PROTECTION_POLICY_VERSION_KEY, 3,
            "stepRatio", "0.10"
        )).stream().noneMatch(signal -> signal.type().equals("STEP_TP")));
    }

    private StrategyContext context(String direction, BigDecimal entry, BigDecimal previousOpen, BigDecimal current, boolean firstTp, BigDecimal high, BigDecimal low) {
        return new StrategyContext("BTCUSDT", direction, entry, current, current, previousOpen == null ? new BigDecimal("100") : previousOpen, Instant.ofEpochMilli(1_000), false
            , Instant.ofEpochMilli(2_000), direction == null ? BigDecimal.ZERO : new BigDecimal("1"), direction == null ? BigDecimal.ZERO : new BigDecimal("1"),
            direction == null ? BigDecimal.ZERO : new BigDecimal("10"), 10, high, low, firstTp);
    }
}
