package org.dromara.quant.strategy.hedge.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class DualHedgeExitEvaluatorTest {

    private final DualHedgeExitEvaluator evaluator = new DualHedgeExitEvaluator();

    @Test
    void hardStopClosesTheEntireRemainingLeg() {
        var decision = evaluator.evaluate(new BigDecimal("-3"), new BigDecimal("8"), false,
            new BigDecimal("2.4"));

        assertEquals(DualHedgeExitEvaluator.Action.CLOSE_ALL, decision.action());
        assertEquals(new BigDecimal("2.4"), decision.quantity());
        assertEquals(new BigDecimal("-3"), decision.triggerRoi());
    }

    @Test
    void firstTakeProfitClosesHalfAtFivePercent() {
        var decision = evaluator.evaluate(new BigDecimal("5"), new BigDecimal("5"), false,
            new BigDecimal("2.4"));

        assertEquals(DualHedgeExitEvaluator.Action.CLOSE_HALF, decision.action());
        assertEquals(new BigDecimal("1.2000000000000000"), decision.quantity());
        assertEquals(new BigDecimal("5"), decision.triggerRoi());
    }

    @Test
    void trailingFloorUsesFivePercentUntilTenPercentPeak() {
        var decision = evaluator.evaluate(new BigDecimal("4.99"), new BigDecimal("9.99"), true,
            new BigDecimal("1.2"));

        assertEquals(DualHedgeExitEvaluator.Action.CLOSE_ALL, decision.action());
        assertEquals(new BigDecimal("5"), decision.triggerRoi());
    }

    @Test
    void trailingFloorAdvancesInTenPointStepsAndContinuesAboveSeventy() {
        assertEquals(new BigDecimal("10"), evaluator.evaluate(new BigDecimal("10"),
            new BigDecimal("19.99"), true, BigDecimal.ONE).triggerRoi());
        assertEquals(new BigDecimal("70"), evaluator.evaluate(new BigDecimal("70"),
            new BigDecimal("79.99"), true, BigDecimal.ONE).triggerRoi());
        assertEquals(new BigDecimal("80"), evaluator.evaluate(new BigDecimal("80"),
            new BigDecimal("89.99"), true, BigDecimal.ONE).triggerRoi());
    }

    @Test
    void doesNotCloseWhenCurrentRoiRemainsAboveTrailingFloor() {
        var decision = evaluator.evaluate(new BigDecimal("10.01"), new BigDecimal("19.99"), true,
            BigDecimal.ONE);

        assertEquals(DualHedgeExitEvaluator.Action.NONE, decision.action());
        assertEquals(BigDecimal.ZERO, decision.quantity());
        assertNull(decision.triggerRoi());
    }

    @Test
    void rejectsInvalidPositionOrInconsistentPeak() {
        assertThrows(IllegalArgumentException.class, () -> evaluator.evaluate(BigDecimal.ONE,
            BigDecimal.ZERO, false, BigDecimal.ONE));
        assertThrows(IllegalArgumentException.class, () -> evaluator.evaluate(BigDecimal.ONE,
            BigDecimal.ONE, false, BigDecimal.ZERO));
    }
}
