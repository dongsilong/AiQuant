package org.dromara.quant.runtime.telemetry;

import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/** Immutable notification-only fact captured at the local exit decision, never inferred from its eventual fill. */
public record CloseTriggerFacts(Long positionId, String cycleKey, BigDecimal markPrice, long markAtEpochMs,
                                Integer leverage, BigDecimal returnRate, String source) {
    public static CloseTriggerFacts from(QuantStrategyPositionState state, BigDecimal mark, Instant observed, String source) {
        if (state == null || observed == null || !("LONG".equals(state.getDirection()) || "SHORT".equals(state.getDirection())) || state.getOpenedAt() != null
            && observed.isBefore(state.getOpenedAt().toInstant(java.time.ZoneOffset.UTC))) return null;
        try {
            BigDecimal roi = StrategyPositionReturnRate.calculate(state.getDirection(), state.getPositionQty(),
                state.getEntryPrice(), mark, state.getFrozenLeverage());
            if (roi == null) return null;
            var fact = new CloseTriggerFacts(state.getPositionId(), state.getPositionCycleKey(), mark,
                observed.toEpochMilli(), state.getFrozenLeverage(), roi.movePointLeft(2), source);
            return fact.validFor(state.getPositionId(), state.getPositionCycleKey()) ? fact : null;
        } catch (RuntimeException invalid) { return null; }
    }

    public boolean validFor(Long position, String cycle) {
        return position != null && position.equals(positionId) && cycle != null && !cycle.isBlank() && cycle.equals(cycleKey)
            && markPrice != null && markPrice.signum() > 0 && fits(markPrice, 32, 16)
            && markAtEpochMs > 0 && leverage != null && leverage > 0 && returnRate != null && fits(returnRate, 38, 16)
            && ("REALTIME_MARK".equals(source) || "PRECHECK_MARK".equals(source) || "REJECTION_MARK".equals(source));
    }

    private static boolean fits(BigDecimal value, int precision, int scale) {
        return value.setScale(scale, java.math.RoundingMode.HALF_UP).precision() <= precision;
    }

    /** Persist exact decimal text in the existing same-cycle deferred-exit snapshot. */
    public Map<String, Object> toMap() {
        return Map.of("mark", markPrice.toPlainString(), "markTime", markAtEpochMs, "leverage", leverage,
            "roi", returnRate.toPlainString(), "source", source, "position", positionId.toString());
    }

    public static CloseTriggerFacts fromMap(QuantStrategyPositionState state, Object value) {
        if (state == null || !(value instanceof Map<?, ?> m)) return null;
        try {
            var fact = new CloseTriggerFacts(Long.valueOf(String.valueOf(m.get("position"))), state.getPositionCycleKey(),
                new BigDecimal(String.valueOf(m.get("mark"))), Long.parseLong(String.valueOf(m.get("markTime"))),
                Integer.valueOf(String.valueOf(m.get("leverage"))), new BigDecimal(String.valueOf(m.get("roi"))),
                String.valueOf(m.get("source")));
            return fact.validFor(state.getPositionId(), state.getPositionCycleKey()) ? fact : null;
        } catch (RuntimeException invalid) { return null; }
    }
}
