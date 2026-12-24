package org.dromara.quant.strategy.klineslope;

import org.dromara.quant.strategy.*;
import org.dromara.quant.strategy.spi.telemetry.StrategySlopeTelemetryCapability;


import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@org.junit.jupiter.api.Tag("dev")
class KlineSlopeRateStrategyTest {
    private final KlineSlopeRateStrategy strategy = new KlineSlopeRateStrategy();

    @Test
    void exposesSlopeEvaluationThroughStrategyCapability() {
        assertTrue(strategy instanceof StrategySlopeTelemetryCapability);
        StrategyContext context = context(null, null, new BigDecimal("100"), new BigDecimal("102"), false, null, null);
        assertTrue(strategy.evaluateSlope(context, Map.of()).entryApproved());
    }

    @Test
    void exposesFrozenProtectionRequirementsAndInitialTakeProfitQuantity() {
        assertTrue(strategy.requiresFrozenProtectionFacts());
        assertEquals(0, new BigDecimal("1.00").compareTo(
            strategy.initialTakeProfitTargetQuantity(new BigDecimal("2.00"), Map.of())));
    }

    @Test
    void exposesVersionedProtectionPricingAndExitCapabilities() {
        Map<String, Object> legacy = Map.of();
        Map<String, Object> v2 = Map.of(KlineSlopeRateStrategy.PROTECTION_POLICY_VERSION_KEY, 2);
        Map<String, Object> v3 = Map.of(KlineSlopeRateStrategy.PROTECTION_POLICY_VERSION_KEY, 3);

        assertTrue(!strategy.usesUnifiedProtection(legacy));
        assertTrue(strategy.usesUnifiedProtection(v2));
        assertTrue(strategy.usesMarkPriceProtection(v3));
        assertTrue(!strategy.usesMarkPriceProtection(v2));
        assertEquals(0, new BigDecimal("102.0408163265306122").compareTo(
            strategy.protectionPrice(new BigDecimal("100"), "LONG", new BigDecimal("0.20"), 10, v3)));
        assertEquals(KlineSlopeRateStrategy.EXIT_FIRST_TP,
            strategy.protectionExitType(KlineSlopeRateStrategy.PROTECTION_FIRST_TP));
        assertTrue(strategy.supportsSymbolStopLossProtection(legacy));
        assertTrue(!strategy.supportsSymbolStopLossProtection(v2));
    }

    @Test
    void freezesAndRestoresVersionedProtectionPolicyThroughPluginContract() {
        Map<String, Object> configured = Map.of("localStopLossRate", 0.08d);
        Map<String, Object> snapshot = strategy.snapshotPositionParams(configured);
        assertEquals(4, strategy.protectionPolicyVersion(snapshot));
        assertEquals(0, new BigDecimal("0.08").compareTo(strategy.frozenStopLossRatio(snapshot)));
        assertTrue(strategy.usesUnifiedProtection(snapshot));
        assertTrue(strategy.usesMarkPriceProtection(snapshot));

        Map<String, Object> legacy = strategy.legacyPositionParams(snapshot);
        assertTrue(!legacy.containsKey(KlineSlopeRateStrategy.PROTECTION_POLICY_VERSION_KEY));
        assertTrue(strategy.protectionPolicyVersion(legacy) == null);
        assertTrue(!strategy.usesUnifiedProtection(legacy));
    }

    @Test
    void refreshedConfigurationDoesNotMutateExistingPositionSnapshot() {
        Map<String, Object> configured = new java.util.HashMap<>();
        configured.put("localStopLossRate", 0.08d);
        configured.put("entryAngleDegrees", 60);

        Map<String, Object> snapshot = strategy.snapshotPositionParams(configured);
        configured.put("localStopLossRate", 0.12d);
        configured.put("entryAngleDegrees", 70);

        assertEquals(0, new BigDecimal("0.08").compareTo(strategy.frozenStopLossRatio(snapshot)));
        assertEquals(60, snapshot.get("entryAngleDegrees"));
        assertEquals(4, strategy.protectionPolicyVersion(snapshot));
    }

    @Test
    void rejectsUnknownFrozenProtectionPolicyVersion() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> strategy.protectionPolicyVersion(Map.of(KlineSlopeRateStrategy.PROTECTION_POLICY_VERSION_KEY, 5)));
    }

    @Test
    void newMarkPeakUsesTheSameReturnDenominatorAsProtectionPriceAndOldV3DoesNotChange() {
        Map<String, Object> v4 = strategy.snapshotPositionParams(Map.of());
        Map<String, Object> v3 = Map.of(KlineSlopeRateStrategy.PROTECTION_POLICY_VERSION_KEY, 3);
        var context = new StrategyContext("BTCUSDT", "LONG", new BigDecimal("100"), new BigDecimal("180"),
            new BigDecimal("100"), new BigDecimal("100"), Instant.EPOCH, false, Instant.EPOCH, BigDecimal.ONE,
            BigDecimal.ONE, BigDecimal.TEN, 1, new BigDecimal("180"), new BigDecimal("100"), true, 0, new BigDecimal("150"));
        assertTrue(strategy.usesMarkPricePeak(v4));
        assertTrue(!strategy.usesMarkPricePeak(v3));
        assertEquals(3, strategy.reachedProtectionStep(context, v4));
        assertEquals(8, strategy.reachedProtectionStep(context, v3));
        BigDecimal markPeak = strategy.positionPerformanceReturnRate("LONG", new BigDecimal("150"), new BigDecimal("100"), 1, v4);
        assertEquals(3, strategy.stepFromMarkPeak(markPeak.movePointRight(2), v4));
        var step = strategy.evaluateProtection(context, v4).stream().filter(x -> x.type().equals("STEP_TP")).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("125").compareTo(step.triggerPrice()));
        assertTrue(strategy.evaluateExit(context, v4).isEmpty());
        assertEquals(0, new BigDecimal("0.25").compareTo(strategy.positionPerformanceReturnRate(
            "SHORT", new BigDecimal("80"), new BigDecimal("100"), 1, v4)));
        assertEquals(2, strategy.stepFromMarkPeak(new BigDecimal("25"), v4));
    }

    @Test
    void declaresRuntimeLifecycleCapabilities() {
        assertTrue(strategy.requiresEntryProtectionCleanup());
        assertTrue(strategy.evaluateExitAfterOpen());
    }

    @Test
    void exposesMonotonicStepProtectionAndPerformanceReturnCapabilities() {
        assertTrue(strategy.supportsStepProtection(Map.of("stepRatio", "0.10")));
        StrategyContext context = context("LONG", new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("102"), false, null, null);
        assertEquals(2, strategy.reachedProtectionStep(context, Map.of("stepRatio", "0.10")));
        StrategyContext priorStep = new StrategyContext(
            context.symbol(), context.direction(), context.entryPrice(), context.currentPrice(), context.referencePrice(),
            context.previousKlineOpenPrice(), context.klineOpenTime(), context.klineClosed(), context.eventTime(),
            context.quantity(), context.initialPositionQuantity(), context.initialMargin(), context.leverage(),
            context.highestPriceSinceEntry(), context.lowestPriceSinceEntry(), context.firstTakeProfitTriggered(),
            context.highestStep() + 4, context.markPrice());
        assertEquals(priorStep.highestStep(), strategy.reachedProtectionStep(priorStep, Map.of("stepRatio", "0.10")));
        assertEquals(0, new BigDecimal("0.20").compareTo(strategy.positionPerformanceReturnRate(
            "LONG", new BigDecimal("120"), new BigDecimal("100"), 1)));
    }

    @Test
    void declaresOneReferenceKlineForSlopeCalculation() {
        assertEquals(1, strategy.referenceKlineLookbackBars(Map.of()));
    }

    @Test
    void slopeDiagnosticLogIsRateLimitedPerSymbol() {
        String symbol = "TEST-" + java.util.UUID.randomUUID();
        assertTrue(KlineSlopeRateStrategy.shouldLogSlope(symbol, 1_000));
        org.junit.jupiter.api.Assertions.assertFalse(KlineSlopeRateStrategy.shouldLogSlope(symbol, 1_001));
        assertTrue(KlineSlopeRateStrategy.shouldLogSlope(symbol, 6_000));
    }

    @Test
    void entryThresholdUsesUnroundedChangeForBothDirections() {
        // At 60 degrees the exact change is about 1.73205%; 1.733% must pass and 1.731% must not.
        for (String price : List.of("101.733", "98.267", "101.731", "98.269")) {
            var context = context(null, null, new BigDecimal("100"), new BigDecimal(price), false, null, null);
            boolean approved = price.equals("101.733") || price.equals("98.267");
            var signals = strategy.evaluateEntry(context, Map.of("entryAngleDegrees", 60, "entryMaDirectionFilterEnabled", false));
            assertEquals(approved, signals.isPresent(), price);
            if (approved) {
                assertEquals(price.startsWith("101") ? EntrySignal.Direction.LONG : EntrySignal.Direction.SHORT,
                    signals.orElseThrow().direction());
            }
        }
        var below = context(null, null, new BigDecimal("100"), new BigDecimal("101.736"), false, null, null);
        assertTrue(strategy.evaluateEntry(below, Map.of("entryAngleDegrees", 60.1, "entryMaDirectionFilterEnabled", false)).isEmpty(),
            "rounding 1.736% upward to 1.74% must not create an order");
    }

    @Test
    void legacyLocalStopAliasIsReadValidatedAndOverriddenByCanonicalKey() {
        assertEquals(new BigDecimal("0.08"), KlineSlopeRateStrategy.localStopLossRate(Map.of("stopLossRatio", "0.08")));
        assertEquals(new BigDecimal("0.09"), KlineSlopeRateStrategy.localStopLossRate(Map.of("StopLossRatio", "0.09")));
        assertEquals(new BigDecimal("0.06"), KlineSlopeRateStrategy.localStopLossRate(
            Map.of("localStopLossRate", "0.06", "stopLossRatio", "0.08")));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> strategy.validateConfig(Map.of("stopLossRatio", "-0.08")));
    }

    @Test
    void opensLongWhenRealtimeSlopeExceedsThreshold() {
        StrategyContext c = context(null, null, new BigDecimal("100"), new BigDecimal("102"), false, null, null);
        assertEquals(EntrySignal.Direction.LONG, strategy.evaluateEntry(c, Map.of("entryAngleDegrees", 60, "entryMaDirectionFilterEnabled", false)).orElseThrow().direction());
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
    void reportsExactMaDirectionRejectionWithoutChangingTheEntryFilter() {
        StrategyMarketDataSnapshot opposite = new StrategyMarketDataSnapshot(
            true, true, new BigDecimal("101.0"), new BigDecimal("101.2"), 7,
            Instant.ofEpochMilli(2_000), Instant.ofEpochMilli(2_010), Instant.ofEpochMilli(60_000));
        StrategyMarketDataSnapshot equal = new StrategyMarketDataSnapshot(
            true, true, new BigDecimal("101.2"), new BigDecimal("101.2"), 7,
            Instant.ofEpochMilli(2_000), Instant.ofEpochMilli(2_010), Instant.ofEpochMilli(60_000));

        assertEquals("MA5_MA7_DIRECTION_MISMATCH",
            strategy.entryMarketDataRejectionReason(Map.of(), opposite, EntrySignal.Direction.LONG));
        assertEquals(null,
            strategy.entryMarketDataRejectionReason(Map.of(), opposite, EntrySignal.Direction.SHORT));
        StrategyMarketDataSnapshot oppositeForShort = new StrategyMarketDataSnapshot(
            true, true, new BigDecimal("101.2"), new BigDecimal("101.0"), 7,
            Instant.ofEpochMilli(2_000), Instant.ofEpochMilli(2_010), Instant.ofEpochMilli(60_000));
        assertEquals("MA5_MA7_DIRECTION_MISMATCH",
            strategy.entryMarketDataRejectionReason(Map.of(), oppositeForShort, EntrySignal.Direction.SHORT));
        assertEquals("MA5_MA7_EQUAL",
            strategy.entryMarketDataRejectionReason(Map.of(), equal, EntrySignal.Direction.LONG));
        assertEquals("SNAPSHOT_NOT_READY",
            strategy.entryMarketDataRejectionReason(Map.of(),
                new StrategyMarketDataSnapshot(false, true, opposite.ma5(), opposite.ma7(), 7,
                    opposite.eventTime(), opposite.receivedAt(), opposite.lastClosedKlineOpenTime()),
                EntrySignal.Direction.LONG));
        assertTrue(strategy.entryMarketDataRejectionReason(
            Map.of("entryMaDirectionFilterEnabled", false), opposite, EntrySignal.Direction.LONG) == null);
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
        assertTrue(exit.reason().contains("阶梯实际最高回报率=21%"));
        assertTrue(exit.reason().contains("回撤保护比例=10%"));
    }

    @Test
    void protectionContainsBinanceFirstTpAndLocalStopBeforePartialClose() {
        StrategyContext c = context("LONG", new BigDecimal("100"), null, new BigDecimal("100.5"), false, new BigDecimal("100.5"), null);
        var protections = strategy.evaluateProtection(c, Map.of());
        assertEquals(2, protections.size());
        var firstTakeProfit = protections.stream().filter(p -> p.type().equals(KlineSlopeRateStrategy.PROTECTION_FIRST_TP)).findFirst().orElseThrow();
        var localStop = protections.stream().filter(p -> p.type().equals(KlineSlopeRateStrategy.PROTECTION_LOCAL_STOP)).findFirst().orElseThrow();
        assertEquals("TAKE_PROFIT_MARKET", firstTakeProfit.orderType());
        assertEquals(ProtectionSignal.QuantityBase.INITIAL, firstTakeProfit.quantityBase());
        assertTrue(strategy.isFirstTakeProfitProtection(firstTakeProfit));
        assertEquals("STOP_MARKET", localStop.orderType());
        assertEquals(ProtectionSignal.QuantityBase.CURRENT, localStop.quantityBase());
        assertTrue(!strategy.isFirstTakeProfitProtection(localStop));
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
    void tinyValidStepCannotWrapHighestStepAndDropTrailingProtection() {
        var context = context("LONG", new BigDecimal("100"), null, new BigDecimal("101"), true, new BigDecimal("101"), null);
        var params = Map.<String, Object>of("stepRatio", "0.00000000004");
        strategy.validateConfig(params);
        assertEquals(Integer.MAX_VALUE, strategy.reachedProtectionStep(context, params));
        assertTrue(strategy.evaluateProtection(context, params).stream()
            .anyMatch(signal -> "STEP_TP".equals(signal.type()) && signal.stepIndex() == Integer.MAX_VALUE));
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

    @Test
    void v3RecoveryPriceCannotAdvanceTheContractLadderWithoutTradeEvidence() {
        var params = Map.<String, Object>of(KlineSlopeRateStrategy.PROTECTION_POLICY_VERSION_KEY, 3);
        var context = context("LONG", new BigDecimal("100"), null, new BigDecimal("120"), false, null, null);
        assertEquals(0, strategy.reachedProtectionStep(context, params));
        assertTrue(strategy.evaluateProtection(context, params).stream().noneMatch(signal -> "STEP_TP".equals(signal.type())));
    }

    @Test
    void declaresOneMinuteClosedCandleMovingAverageRequirement() {
        StrategyMarketDataRequirement requirement = strategy.marketDataRequirement(Map.of());

        assertEquals("1m", requirement.interval());
        assertEquals(java.util.List.of(5, 7), requirement.movingAveragePeriods());
        assertEquals(7, requirement.minimumClosedKlines());
        assertTrue(requirement.closedKlinesOnly());
        assertTrue(requirement.requiresData());
        assertTrue(requirement.supportedByCurrentMarketProvider());
        assertTrue(new StrategyMarketDataSnapshot(true, true, new BigDecimal("101.5"),
            new BigDecimal("101.2"), 7, Instant.ofEpochMilli(2_000), Instant.ofEpochMilli(2_010),
            Instant.ofEpochMilli(60_000)).ready(requirement));
        assertTrue(strategy.requiresEntryMarketData(Map.of()));
        org.junit.jupiter.api.Assertions.assertFalse(
            strategy.requiresEntryMarketData(Map.of("entryMaDirectionFilterEnabled", false)));
    }

    @Test
    void evaluatesEntryFromTypedMarketDataSnapshot() {
        StrategyContext context = context(null, null, new BigDecimal("100"), new BigDecimal("102"), false, null, null);
        StrategyMarketDataSnapshot marketData = new StrategyMarketDataSnapshot(
            true, true, new BigDecimal("101.5"), new BigDecimal("101.2"), 7,
            Instant.ofEpochMilli(2_000), Instant.ofEpochMilli(2_010), Instant.ofEpochMilli(60_000));

        EntrySignal signal = strategy.evaluateEntry(context, Map.of(), marketData).orElseThrow();

        assertEquals(EntrySignal.Direction.LONG, signal.direction());
        assertTrue(signal.reason().contains("1分钟5MA高于7MA"));
    }

    @Test
    void typedMarketDataSnapshotMustBeReadyWhenMaFilterIsEnabled() {
        StrategyContext context = context(null, null, new BigDecimal("100"), new BigDecimal("102"), false, null, null);
        StrategyMarketDataSnapshot marketData = new StrategyMarketDataSnapshot(
            false, true, new BigDecimal("101.5"), new BigDecimal("101.2"), 7,
            Instant.ofEpochMilli(2_000), Instant.ofEpochMilli(2_010), Instant.ofEpochMilli(60_000));

        assertTrue(strategy.evaluateEntry(context, Map.of(), marketData).isEmpty());
        assertEquals(EntrySignal.Direction.LONG, strategy.evaluateEntry(context,
            Map.of("entryMaDirectionFilterEnabled", false), marketData).orElseThrow().direction());
    }

    private StrategyContext context(String direction, BigDecimal entry, BigDecimal previousOpen, BigDecimal current, boolean firstTp, BigDecimal high, BigDecimal low) {
        return new StrategyContext("BTCUSDT", direction, entry, current, current, previousOpen == null ? new BigDecimal("100") : previousOpen, Instant.ofEpochMilli(1_000), false
            , Instant.ofEpochMilli(2_000), direction == null ? BigDecimal.ZERO : new BigDecimal("1"), direction == null ? BigDecimal.ZERO : new BigDecimal("1"),
            direction == null ? BigDecimal.ZERO : new BigDecimal("10"), 10, high, low, firstTp);
    }
}
