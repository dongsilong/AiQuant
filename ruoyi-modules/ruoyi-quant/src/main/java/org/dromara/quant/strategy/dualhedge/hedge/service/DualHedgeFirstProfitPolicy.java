package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.QuantityNormalizer;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.util.QuantJsonMapper;

import java.math.BigDecimal;
import java.util.Map;

/** New-round policy: an unexecutable half never manufactures a first-profit fill. */
final class DualHedgeFirstProfitPolicy {
    private static final String VERSION = "firstProfitQuantityPolicyVersion";
    private static final String WHOLE_POSITION_CYCLE = "_wholePositionLadderCycle";
    private static final BigDecimal HALF = new BigDecimal("0.5");

    private DualHedgeFirstProfitPolicy() { }

    static void freeze(Map<String, Object> executionSnapshot, ExchangeGateway.SymbolRule rule) {
        // The prepared rule is from the credential's actual environment (not the generic symbol catalog).
        executionSnapshot.put(VERSION, 2);
        executionSnapshot.put("lotQuantityStep", requireNonnegative(rule.stepSize()));
        executionSnapshot.put("lotMinQuantity", requireNonnegative(rule.minQuantity()));
        executionSnapshot.put("lotMaxQuantity", requireNonnegative(rule.maxQuantity()));
        // Absent rule values are not evidence that a filter is disabled.
        requireNonnegative(rule.marketMinQuantity());
        requireNonnegative(rule.marketMaxQuantity());
    }

    private static Map<?, ?> executionSnapshot(String json) {
        return executionSnapshot(QuantJsonMapper.readMapOrThrow(json));
    }

    private static Map<?, ?> executionSnapshot(Map<?, ?> params) {
        Object raw = params.get("_executionSnapshot");
        if (!(raw instanceof Map<?, ?> fields) || !fields.containsKey(VERSION)) return null;
        BigDecimal version = decimal(fields.get(VERSION));
        if (version.compareTo(BigDecimal.ONE) != 0 && version.compareTo(BigDecimal.valueOf(2)) != 0) {
            throw new IllegalArgumentException("Unknown frozen hedge first-profit quantity policy");
        }
        return fields;
    }

    static boolean enabled(String json) { return executionSnapshot(json) != null; }

    static boolean enforcesExecutableSplit(String json) {
        Map<?, ?> saved = executionSnapshot(json);
        return saved != null && decimal(saved.get(VERSION)).compareTo(BigDecimal.valueOf(2)) == 0;
    }

    static boolean matchesFrozenLotRule(String json, ExchangeGateway.SymbolRule current) {
        Map<?, ?> saved = executionSnapshot(json);
        return saved == null || current != null
            && decimal(saved.get("lotQuantityStep")).compareTo(requireNonnegative(current.stepSize())) == 0
            && decimal(saved.get("lotMinQuantity")).compareTo(requireNonnegative(current.minQuantity())) == 0
            && decimal(saved.get("lotMaxQuantity")).compareTo(requireNonnegative(current.maxQuantity())) == 0;
    }

    static boolean wholePositionLadder(QuantStrategyPositionState state) {
        if (state == null || state.getPositionCycleKey() == null || state.getFirstTakeProfitTargetQty() == null
            || state.getFirstTakeProfitTargetQty().signum() != 0) return false;
        var params = QuantJsonMapper.readMapOrThrow(state.getStrategyParamsSnapshot());
        return executionSnapshot(params) != null && state.getPositionCycleKey().equals(params.get(WHOLE_POSITION_CYCLE));
    }

    /** Persist the decision only alongside the exact newly initialized zero target. */
    static void freezeWholePositionDecision(QuantStrategyPositionState state) {
        var snapshot = state == null || state.getPositionCycleKey() == null ? null : QuantJsonMapper.readMapOrThrow(state.getStrategyParamsSnapshot());
        if (snapshot == null || executionSnapshot(snapshot) == null) {
            throw new IllegalArgumentException("Missing exact small-position cycle policy");
        }
        var params = new java.util.LinkedHashMap<>(snapshot);
        params.put(WHOLE_POSITION_CYCLE, state.getPositionCycleKey());
        try {
            state.setStrategyParamsSnapshot(QuantJsonMapper.writeMap(params));
        } catch (Exception ex) {
            throw new IllegalArgumentException("Cannot freeze whole-position ladder decision", ex);
        }
    }

    static boolean ladderEligible(QuantStrategyPositionState state) {
        return state != null && (Boolean.TRUE.equals(state.getFirstTakeProfitTriggered()) || wholePositionLadder(state));
    }

    /** Return null for pre-policy rounds; zero only on a proven insufficient half under valid frozen rules. */
    static BigDecimal target(String frozenParams, String symbol, String leg, BigDecimal allocated,
                             BigDecimal entryPrice, Integer leverage) {
        Map<?, ?> saved = executionSnapshot(frozenParams);
        if (saved == null) return null;
        BigDecimal lotStep = requireNonnegative(decimal(saved.get("lotQuantityStep")));
        BigDecimal lotMin = requireNonnegative(decimal(saved.get("lotMinQuantity")));
        BigDecimal lotMax = requireNonnegative(decimal(saved.get("lotMaxQuantity")));
        BigDecimal marketStep = positive(decimal(saved.get("marketQuantityStep")));
        BigDecimal marketMin = requireNonnegative(decimal(saved.get("marketMinQuantity")));
        BigDecimal marketMax = requireNonnegative(decimal(saved.get("marketMaxQuantity")));
        BigDecimal minNotional = positive(decimal(saved.get("minNotional")));
        BigDecimal planned = positive(decimal(saved.get("quantityPerLeg")));
        if (lotMax.signum() > 0 && lotMax.compareTo(lotMin) < 0
            || marketMax.signum() > 0 && marketMax.compareTo(marketMin) < 0
            || allocated == null || allocated.signum() <= 0 || allocated.compareTo(planned) > 0) {
            throw new IllegalArgumentException("Frozen hedge quantity limits do not match the open fill");
        }
        var frozen = new ExchangeGateway.SymbolRule(symbol, "", 0, 0, BigDecimal.ZERO, lotStep,
            marketStep, lotMax, marketMax, minNotional, "TRADING", BigDecimal.ZERO, BigDecimal.ZERO, lotMin, marketMin);
        // First prove the frozen filters have a legal common quantity. Never classify a malformed rule
        // (or an unknown exchange result) as an unexecutable half.
        QuantityNormalizer.quantity(planned, frozen, "MARKET");
        BigDecimal half;
        if (decimal(saved.get(VERSION)).compareTo(BigDecimal.ONE) == 0) {
            // Preserve the exact legacy frozen policy, even when a previous round has not linked its fill yet.
            try {
                half = QuantityNormalizer.quantity(allocated.multiply(HALF), frozen, "MARKET");
            } catch (IllegalArgumentException belowLegalGrid) {
                return BigDecimal.ZERO;
            }
        } else {
            // New rounds also require the remaining leg to be executable without rounding away quantity.
            half = QuantityNormalizer.executablePartialCloseQuantity(allocated.multiply(HALF), allocated, frozen);
            if (half.signum() == 0) return BigDecimal.ZERO;
        }
        // A conditional reduction must meet the known notional floor at its intended first-profit trigger.
        // Be conservative rather than assume the venue will exempt any particular reduction from minNotional.
        BigDecimal trigger = new DualHedgeExitEvaluator().protectionPrice(leg, entryPrice, leverage,
            DualHedgeExitEvaluator.FIRST_TAKE_PROFIT_ROI);
        return half.multiply(trigger).compareTo(minNotional) < 0 ? BigDecimal.ZERO : half;
    }

    private static BigDecimal decimal(Object value) {
        if (value instanceof Number || value instanceof String) return new BigDecimal(value.toString());
        throw new IllegalArgumentException("Missing frozen hedge quantity rule");
    }

    private static BigDecimal requireNonnegative(BigDecimal value) {
        if (value == null || value.signum() < 0) throw new IllegalArgumentException("Invalid frozen hedge quantity rule");
        return value;
    }

    private static BigDecimal positive(BigDecimal value) {
        if (value == null || value.signum() <= 0) throw new IllegalArgumentException("Invalid frozen hedge quantity rule");
        return value;
    }
}
