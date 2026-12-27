package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.util.QuantJsonMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DualHedgeFirstProfitPolicyTest {
    private static BigDecimal bd(String n) { return new BigDecimal(n); }
    private static ExchangeGateway.SymbolRule rule(String step, String marketStep, String min, String marketMin, String notional) {
        return new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 4, 4, bd("0.01"), bd(step), bd(marketStep),
            BigDecimal.ZERO, BigDecimal.ZERO, bd(notional), "TRADING", BigDecimal.ZERO, BigDecimal.ZERO, bd(min), bd(marketMin));
    }
    static String freeze(ExchangeGateway.SymbolRule rule, String requested) throws Exception {
        Map<String, Object> fields = new LinkedHashMap<>(Map.of(
            "marketQuantityStep", rule.marketStepSize(), "marketMinQuantity", rule.marketMinQuantity(),
            "marketMaxQuantity", rule.marketMaxQuantity(), "minNotional", rule.minNotional(), "quantityPerLeg", bd(requested)));
        DualHedgeFirstProfitPolicy.freeze(fields, rule);
        return QuantJsonMapper.writeMap(Map.of("_executionSnapshot", fields));
    }
    @Test
    void zeroHalfAndBelowMinimumAreProvenUnderTheFrozenVenueRule() throws Exception {
        String tiny = freeze(rule("1", "1", "1", "1", "5"), "1");
        assertEquals(0, DualHedgeFirstProfitPolicy.target(tiny, "BTCUSDT", "LONG", bd("1"), bd("100"), 10).signum());
        String minimum = freeze(rule("0.1", "0.1", "1", "1", "5"), "1.2");
        assertEquals(0, DualHedgeFirstProfitPolicy.target(minimum, "BTCUSDT", "LONG", bd("1.2"), bd("100"), 10).signum());
    }
    @Test
    void validHalfUsesBothLotAndMarketGridNotGenericCatalogStep() throws Exception {
        String frozen = freeze(rule("0.3", "0.2", "0", "0", "5"), "2.4");
        assertEquals(0, bd("1.2").compareTo(DualHedgeFirstProfitPolicy.target(frozen,"BTCUSDT","SHORT", bd("2.4"), bd("100"),10)));
        assertFalse(DualHedgeFirstProfitPolicy.matchesFrozenLotRule(frozen, rule("0.1", "0.2", "0", "0", "5")));
    }
    @Test
    void newPolicyRejectsAnOtherwiseLegalHalfThatWouldLeaveUnexecutableRemainderAndPreservesV1() throws Exception {
        // Positive legal quantities on both grids are odd. 5 is a legal full leg, but any
        // legal partial reduction would leave an even quantity, which cannot be sent exactly.
        String frozen = freeze(rule("2", "2", "1", "1", "5"), "5");
        assertTrue(DualHedgeFirstProfitPolicy.target(frozen,"BTCUSDT","LONG",bd("5"),bd("100"),10).signum() == 0);
        String legacy = frozen.replace("\"firstProfitQuantityPolicyVersion\":2", "\"firstProfitQuantityPolicyVersion\":1");
        assertNotEquals(frozen, legacy);
        assertEquals(0, bd("1").compareTo(DualHedgeFirstProfitPolicy.target(legacy,"BTCUSDT","LONG",bd("5"),bd("100"),10)));
    }

    @Test
    void minNotionalAtExpectedTriggerIsConservativelyRespected() throws Exception {
        String frozen = freeze(rule("0.01", "0.01", "0", "0", "5"), "0.06");
        assertEquals(0, DualHedgeFirstProfitPolicy.target(frozen,"BTCUSDT","LONG",bd("0.06"),bd("100"),10).signum());
    }
    @Test
    void unknownRulesCannotBeTreatedAsTinyAndOldFrozenParamsAreUnchanged() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> DualHedgeFirstProfitPolicy.target(
            "{\"_executionSnapshot\":{\"firstProfitQuantityPolicyVersion\":1}}", "BTCUSDT", "LONG", bd("1"), bd("100"), 10));
        var state = new QuantStrategyPositionState(); state.setPositionCycleKey("cycle-new");
        state.setFirstTakeProfitTargetQty(BigDecimal.ZERO); state.setFirstTakeProfitTriggered(false);
        state.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"marketQuantityStep\":1}}");
        assertNull(DualHedgeFirstProfitPolicy.target(state.getStrategyParamsSnapshot(),"BTCUSDT","LONG",bd("1"),bd("100"),10));
        assertFalse(DualHedgeFirstProfitPolicy.ladderEligible(state));
        state.setStrategyParamsSnapshot(freeze(rule("1", "1", "1", "1", "5"), "1"));
        assertFalse(DualHedgeFirstProfitPolicy.ladderEligible(state));
        DualHedgeFirstProfitPolicy.freezeWholePositionDecision(state);
        assertTrue(DualHedgeFirstProfitPolicy.ladderEligible(state));
        assertFalse(state.getFirstTakeProfitTriggered());
        state.setFirstTakeProfitTargetQty(BigDecimal.ONE);
        assertFalse(DualHedgeFirstProfitPolicy.ladderEligible(state));
    }
}
