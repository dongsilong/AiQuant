package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class DualHedgeExitEvaluatorTest {

    private final DualHedgeExitEvaluator evaluator = new DualHedgeExitEvaluator();
    private static final BigDecimal QTY = new BigDecimal("2.4");
    private static final BigDecimal HALF = new BigDecimal("1.2");

    @Test
    void hardStopClosesTheEntireRemainingLeg() {
        var decision = evaluator.evaluate(new BigDecimal("-3"), new BigDecimal("8"), false, QTY, HALF);

        assertEquals(DualHedgeExitEvaluator.Action.CLOSE_ALL, decision.action());
        assertEquals(QTY, decision.quantity());
        assertEquals(new BigDecimal("-3"), decision.triggerRoi());
    }

    @Test
    void firstTakeProfitUsesThePreNormalizedHalfQuantity() {
        var decision = evaluator.evaluate(new BigDecimal("5"), new BigDecimal("5"), false, QTY, HALF);

        assertEquals(DualHedgeExitEvaluator.Action.CLOSE_HALF, decision.action());
        assertEquals(HALF, decision.quantity());
        assertEquals(new BigDecimal("5"), decision.triggerRoi());
    }

    @Test
    void skipsUnexecutableFirstTakeProfitWhenNormalizedQuantityIsZero() {
        var decision = evaluator.evaluate(new BigDecimal("5"), new BigDecimal("5"), false,
            QTY, BigDecimal.ZERO);

        assertEquals(DualHedgeExitEvaluator.Action.NONE, decision.action());
        assertEquals(BigDecimal.ZERO, decision.quantity());
        assertNull(decision.triggerRoi());
    }

    @Test
    void trailingFloorUsesFivePercentUntilTenPercentPeak() {
        var decision = evaluator.evaluate(new BigDecimal("4.99"), new BigDecimal("9.99"), true, QTY, HALF);

        assertEquals(DualHedgeExitEvaluator.Action.CLOSE_ALL, decision.action());
        assertEquals(new BigDecimal("5"), decision.triggerRoi());
    }

    @Test
    void trailingFloorAdvancesInTenPointStepsAndContinuesAboveSeventy() {
        assertEquals(0, new BigDecimal("10").compareTo(evaluator.evaluate(new BigDecimal("10"),
            new BigDecimal("19.99"), true, QTY, HALF).triggerRoi()));
        assertEquals(0, new BigDecimal("70").compareTo(evaluator.evaluate(new BigDecimal("70"),
            new BigDecimal("79.99"), true, QTY, HALF).triggerRoi()));
        assertEquals(0, new BigDecimal("80").compareTo(evaluator.evaluate(new BigDecimal("80"),
            new BigDecimal("89.99"), true, QTY, HALF).triggerRoi()));
    }

    @Test
    void currentRoiAbovePersistedPeakUsesCurrentRoiAsTheEffectivePeak() {
        var decision = evaluator.evaluate(new BigDecimal("10.5"), new BigDecimal("9.99"), true, QTY, HALF);

        assertEquals(DualHedgeExitEvaluator.Action.NONE, decision.action());
        assertNull(decision.triggerRoi());
    }

    @Test
    void doesNotCloseWhenCurrentRoiRemainsAboveTrailingFloor() {
        var decision = evaluator.evaluate(new BigDecimal("10.01"), new BigDecimal("19.99"), true, QTY, HALF);

        assertEquals(DualHedgeExitEvaluator.Action.NONE, decision.action());
        assertEquals(BigDecimal.ZERO, decision.quantity());
        assertNull(decision.triggerRoi());
    }

    @Test
    void rejectsInvalidPositionOrUnnormalizedFirstTakeProfitQuantity() {
        assertThrows(IllegalArgumentException.class, () -> evaluator.evaluate(BigDecimal.ONE,
            BigDecimal.ONE, false, BigDecimal.ZERO, HALF));
        assertThrows(IllegalArgumentException.class, () -> evaluator.evaluate(new BigDecimal("5"),
            BigDecimal.ONE, false, QTY, null));
        assertThrows(IllegalArgumentException.class, () -> evaluator.evaluate(new BigDecimal("5"),
            BigDecimal.ONE, false, QTY, new BigDecimal("3")));
    }

    @Test
    void calculatesDualHedgeLadderAndContractTriggerWithoutKlineRules() {
        assertEquals(0, evaluator.highestStep(new BigDecimal("4.99")));
        assertEquals(1, evaluator.highestStep(new BigDecimal("9.99")));
        assertEquals(2, evaluator.highestStep(new BigDecimal("19.99")));
        assertEquals(3, evaluator.highestStep(new BigDecimal("20")));
        assertEquals(0, new BigDecimal("10").compareTo(evaluator.protectionRoi(new BigDecimal("19.99"), true)));
        assertEquals(new BigDecimal("5"), evaluator.protectionRoi(new BigDecimal("9.99"), true));
        assertNull(evaluator.protectionRoi(new BigDecimal("9.99"), false));
        assertEquals(new BigDecimal("102.040816326531"), evaluator.protectionPrice(
            "LONG", new BigDecimal("100"), 5, new BigDecimal("10")));
        assertEquals(new BigDecimal("98.039215686275"), evaluator.protectionPrice(
            "SHORT", new BigDecimal("100"), 5, new BigDecimal("10")));
    }
    @Test
    void extremeShortPeakCannotOverflowStepIndex() {
        assertEquals(Integer.MAX_VALUE, evaluator.highestStep(new BigDecimal("100000000000000000000000")));
    }
}
