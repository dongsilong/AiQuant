package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DualHedgeSlopeSignalEvaluatorTest {
    private static final Instant OPEN_TIME = Instant.parse("2026-11-25T00:00:00Z");

    @Test
    void positiveAngleTriggersBothLongAndShort() {
        var signal = DualHedgeSlopeSignalEvaluator.evaluate("15m", kline("102", true),
            new BigDecimal("100"), Map.of()).orElseThrow();

        assertTrue(signal.openLong());
        assertTrue(signal.openShort());
        assertEquals(OPEN_TIME, signal.klineOpenTime());
        assertEquals(new BigDecimal("45"), signal.entryThresholdDegrees());
        assertTrue(signal.angleDegrees().signum() > 0);
    }

    @Test
    void roundsSlopePercentToTwoDecimalsBeforeCalculatingAngle() {
        var signal = DualHedgeSlopeSignalEvaluator.evaluate("15m", kline("102.567", true),
            new BigDecimal("100"), Map.of()).orElseThrow();

        assertEquals(new BigDecimal("2.57"), signal.slopePercent());
    }

    @Test
    void negativeAngleAlsoTriggersBothLongAndShort() {
        var signal = DualHedgeSlopeSignalEvaluator.evaluate("15m", kline("98", true),
            new BigDecimal("100"), Map.of()).orElseThrow();

        assertTrue(signal.openLong());
        assertTrue(signal.openShort());
        assertTrue(signal.angleDegrees().signum() < 0);
    }

    @Test
    void telemetryRemainsAvailableWhenAngleDoesNotReachEntryThreshold() {
        var evaluation = DualHedgeSlopeSignalEvaluator.evaluateTelemetry("15m", kline("100.5", true),
            new BigDecimal("100"), Map.of()).orElseThrow();

        assertEquals(new BigDecimal("100.5"), evaluation.closePrice());
        assertFalse(evaluation.entryApproved());
        assertTrue(evaluation.angleDegrees().signum() > 0);
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluate("15m", kline("100.5", true),
            new BigDecimal("100"), Map.of()).isEmpty());
    }

    @Test
    void liveDisplayPriceUpdatesAngleWithoutCreatingAnEntrySignal() {
        var display = DualHedgeSlopeSignalEvaluator.evaluateDisplay(
            new BigDecimal("110"), new BigDecimal("100"), Map.of()).orElseThrow();

        assertEquals(new BigDecimal("110"), display.currentPrice());
        assertEquals(new BigDecimal("100"), display.referenceOpenPrice());
        assertEquals(new BigDecimal("10.00"), display.slopePercent());
        assertTrue(display.angleDegrees().signum() > 0);
        assertTrue(display.entryApproved());
    }

    @Test
    void liveDisplayRemainsAvailableBelowTheEntryThreshold() {
        var display = DualHedgeSlopeSignalEvaluator.evaluateDisplay(
            new BigDecimal("100.5"), new BigDecimal("100"), Map.of()).orElseThrow();

        assertFalse(display.entryApproved());
        assertTrue(display.angleDegrees().signum() > 0);
    }

    @Test
    void liveFifteenMinutePriceTriggersBothLegsWithoutWaitingForCandleClose() {
        var evaluation = DualHedgeSlopeSignalEvaluator.evaluateLive("15m", OPEN_TIME,
            new BigDecimal("102"), new BigDecimal("100"), Map.of()).orElseThrow();

        assertTrue(evaluation.entryApproved());
        assertEquals(OPEN_TIME, evaluation.klineOpenTime());
        assertEquals(new BigDecimal("102"), evaluation.currentPrice());
        assertEquals(new BigDecimal("2.00"), evaluation.slopePercent());
        var signal = evaluation.toSignal();
        assertTrue(signal.openLong());
        assertTrue(signal.openShort());
        assertEquals(new BigDecimal("102"), signal.decisionPrice());
    }

    @Test
    void liveNegativeAngleAlsoApprovesBothLegs() {
        var evaluation = DualHedgeSlopeSignalEvaluator.evaluateLive("15m", OPEN_TIME,
            new BigDecimal("98"), new BigDecimal("100"), Map.of()).orElseThrow();

        assertTrue(evaluation.entryApproved());
        assertTrue(evaluation.angleDegrees().signum() < 0);
        assertTrue(evaluation.toSignal().openLong());
        assertTrue(evaluation.toSignal().openShort());
    }

    @Test
    void liveAngleEqualToThresholdDoesNotTrigger() {
        var evaluation = DualHedgeSlopeSignalEvaluator.evaluateLive("15m", OPEN_TIME,
            new BigDecimal("101"), new BigDecimal("100"), Map.of()).orElseThrow();

        assertEquals(new BigDecimal("45.00"), evaluation.angleDegrees());
        assertFalse(evaluation.entryApproved());
    }

    @Test
    void liveEvaluationRequiresCurrentFifteenMinutePriceAndReference() {
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluateLive("1m", OPEN_TIME,
            new BigDecimal("102"), new BigDecimal("100"), Map.of()).isEmpty());
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluateLive("15m", null,
            new BigDecimal("102"), new BigDecimal("100"), Map.of()).isEmpty());
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluateLive("15m", OPEN_TIME,
            null, new BigDecimal("100"), Map.of()).isEmpty());
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluateLive("15m", OPEN_TIME,
            new BigDecimal("102"), BigDecimal.ZERO, Map.of()).isEmpty());
    }

    @Test
    void angleEqualToThresholdDoesNotTrigger() {
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluate("15m", kline("101", true),
            new BigDecimal("100"), Map.of()).isEmpty());
    }

    @Test
    void ignoresOtherIntervalsAndUnclosedCandles() {
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluate("1m", kline("102", true),
            new BigDecimal("100"), Map.of()).isEmpty());
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluate("15m", kline("102", false),
            new BigDecimal("100"), Map.of()).isEmpty());
    }

    @Test
    void ignoresMissingOrInvalidReferencePrice() {
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluate("15m", kline("102", true), null, Map.of()).isEmpty());
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluate("15m", kline("102", true),
            BigDecimal.ZERO, Map.of()).isEmpty());
    }

    @Test
    void readsConfiguredThresholdAndMarginRatio() {
        assertEquals(new BigDecimal("50"), DualHedgeSlopeSignalEvaluator.entryAngleDegrees(
            Map.of("entryAngleDegrees", "50")));
        assertEquals(new BigDecimal("0.15"), DualHedgeSlopeSignalEvaluator.marginRatio(
            Map.of("marginRatio", "0.15")));
        assertEquals(new BigDecimal("0.10"), DualHedgeSlopeSignalEvaluator.marginRatio(Map.of()));
    }

    @Test
    void rejectsInvalidThresholdAndMarginRatio() {
        assertThrows(IllegalArgumentException.class,
            () -> DualHedgeSlopeSignalEvaluator.entryAngleDegrees(Map.of("entryAngleDegrees", "90")));
        assertThrows(IllegalArgumentException.class,
            () -> DualHedgeSlopeSignalEvaluator.marginRatio(Map.of("marginRatio", "1")));
    }

    private static ExchangeGateway.Kline kline(String close, boolean closed) {
        return new ExchangeGateway.Kline(OPEN_TIME, OPEN_TIME.plusSeconds(899),
            new BigDecimal("100"), new BigDecimal("103"), new BigDecimal("97"),
            new BigDecimal(close), BigDecimal.ONE, closed);
    }
}
