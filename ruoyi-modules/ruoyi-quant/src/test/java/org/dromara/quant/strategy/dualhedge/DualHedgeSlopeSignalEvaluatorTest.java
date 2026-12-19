package org.dromara.quant.strategy.dualhedge;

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
    void positiveRealtimeAngleApprovesBothLegs() {
        var evaluation = DualHedgeSlopeSignalEvaluator.evaluateLive("15m", OPEN_TIME,
            new BigDecimal("102"), new BigDecimal("100"), Map.of()).orElseThrow();

        assertTrue(evaluation.entryApproved());
        assertEquals(new BigDecimal("2.00"), evaluation.slopePercent());
        assertTrue(evaluation.toSignal().openLong());
        assertTrue(evaluation.toSignal().openShort());
    }

    @Test
    void negativeRealtimeAngleAlsoApprovesBothLegs() {
        var evaluation = DualHedgeSlopeSignalEvaluator.evaluateLive("15m", OPEN_TIME,
            new BigDecimal("98"), new BigDecimal("100"), Map.of()).orElseThrow();

        assertTrue(evaluation.entryApproved());
        assertTrue(evaluation.angleDegrees().signum() < 0);
        assertTrue(evaluation.toSignal().openLong());
        assertTrue(evaluation.toSignal().openShort());
    }

    @Test
    void angleEqualToThresholdDoesNotApproveEntry() {
        var evaluation = DualHedgeSlopeSignalEvaluator.evaluateLive("15m", OPEN_TIME,
            new BigDecimal("101"), new BigDecimal("100"), Map.of()).orElseThrow();

        assertEquals(new BigDecimal("45.00"), evaluation.angleDegrees());
        assertFalse(evaluation.entryApproved());
    }

    @Test
    void belowThresholdSignalCannotOpenEitherLeg() {
        var evaluation = DualHedgeSlopeSignalEvaluator.evaluateLive("15m", OPEN_TIME,
            new BigDecimal("100.5"), new BigDecimal("100"), Map.of()).orElseThrow();

        assertFalse(evaluation.entryApproved());
        assertFalse(evaluation.toSignal().openLong());
        assertFalse(evaluation.toSignal().openShort());
    }

    @Test
    void immutableMarketSnapshotDrivesBothLegsFromOneMarkPrice() {
        var snapshot = new DualHedgeSlopeSignalEvaluator.MarketSnapshot(
            "BTCUSDT", "15m", OPEN_TIME, new BigDecimal("100"),
            new BigDecimal("102"), OPEN_TIME.plusSeconds(60), OPEN_TIME.plusSeconds(60),
            false, false);

        var evaluation = DualHedgeSlopeSignalEvaluator.evaluateLive(snapshot, Map.of()).orElseThrow();
        var signal = evaluation.toSignal();

        assertEquals(new BigDecimal("102"), signal.decisionPrice());
        assertEquals(new BigDecimal("100"), signal.referenceOpenPrice());
        assertTrue(signal.openLong());
        assertTrue(signal.openShort());
    }

    @Test
    void immutableMarketSnapshotRejectsReplayStaleAndPreKlineMark() {
        var replay = new DualHedgeSlopeSignalEvaluator.MarketSnapshot(
            "BTCUSDT", "15m", OPEN_TIME, new BigDecimal("100"), new BigDecimal("102"),
            OPEN_TIME.plusSeconds(60), OPEN_TIME.plusSeconds(60), true, false);
        var stale = new DualHedgeSlopeSignalEvaluator.MarketSnapshot(
            "BTCUSDT", "15m", OPEN_TIME, new BigDecimal("100"), new BigDecimal("102"),
            OPEN_TIME.plusSeconds(60), OPEN_TIME.plusSeconds(60), false, true);
        var markBeforeKline = new DualHedgeSlopeSignalEvaluator.MarketSnapshot(
            "BTCUSDT", "15m", OPEN_TIME, new BigDecimal("100"), new BigDecimal("102"),
            OPEN_TIME.minusSeconds(1), OPEN_TIME, false, false);
        var markAtNextPeriod = new DualHedgeSlopeSignalEvaluator.MarketSnapshot(
            "BTCUSDT", "15m", OPEN_TIME, new BigDecimal("100"), new BigDecimal("102"),
            OPEN_TIME.plusSeconds(15 * 60L), OPEN_TIME.plusSeconds(15 * 60L), false, false);

        assertTrue(DualHedgeSlopeSignalEvaluator.evaluateLive(replay, Map.of()).isEmpty());
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluateLive(stale, Map.of()).isEmpty());
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluateLive(markBeforeKline, Map.of()).isEmpty());
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluateLive(markAtNextPeriod, Map.of()).isEmpty());
    }

    @Test
    void rejectsNonFifteenMinuteOrInvalidMarketInputs() {
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluateLive("1m", OPEN_TIME,
            new BigDecimal("102"), new BigDecimal("100"), Map.of()).isEmpty());
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluateLive("15m", null,
            new BigDecimal("102"), new BigDecimal("100"), Map.of()).isEmpty());
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluateLive("15m", OPEN_TIME,
            BigDecimal.ZERO, new BigDecimal("100"), Map.of()).isEmpty());
        assertTrue(DualHedgeSlopeSignalEvaluator.evaluateLive("15m", OPEN_TIME,
            new BigDecimal("102"), BigDecimal.ZERO, Map.of()).isEmpty());
    }

    @Test
    void displayEvaluationDoesNotDependOnEntryApproval() {
        var display = DualHedgeSlopeSignalEvaluator.evaluateDisplay(
            new BigDecimal("100.5"), new BigDecimal("100"), Map.of()).orElseThrow();

        assertEquals(new BigDecimal("0.50"), display.slopePercent());
        assertFalse(display.entryApproved());
    }

    @Test
    void validatesAngleAndPerLegMarginRatio() {
        assertEquals(new BigDecimal("45"), DualHedgeSlopeSignalEvaluator.entryAngleDegrees(Map.of()));
        assertEquals(new BigDecimal("0.10"), DualHedgeSlopeSignalEvaluator.marginRatio(Map.of()));
        assertEquals(new BigDecimal("0.15"), DualHedgeSlopeSignalEvaluator.marginRatio(
            Map.of("marginRatio", "0.15")));
        assertThrows(IllegalArgumentException.class,
            () -> DualHedgeSlopeSignalEvaluator.entryAngleDegrees(Map.of("entryAngleDegrees", "90")));
        assertThrows(IllegalArgumentException.class,
            () -> DualHedgeSlopeSignalEvaluator.marginRatio(Map.of("marginRatio", "1")));
    }
}
