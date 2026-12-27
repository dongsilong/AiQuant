package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.telemetry.CloseTriggerFacts;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/** Independent partial exit, never a full-stop reservation or an authorization to resend. */
public final class DualHedgeIndependentFirstProfitIntent {
    private static final String PREFIX = "dh-first-tp-local:";
    private DualHedgeIndependentFirstProfitIntent() {}

    public static String key() { return PREFIX + UUID.randomUUID(); }
    public static String client(String key) {
        return "QHFP" + UUID.fromString(key.substring(PREFIX.length())).toString().replace("-", "");
    }
    public static boolean isKey(String key) { return key != null && key.startsWith(PREFIX); }

    public static boolean identity(String key, String client) {
        if (!isKey(key) || client == null) return false;
        try { return client(key).equals(client); }
        catch (RuntimeException invalid) { return false; }
    }

    /** Only the frozen native TESTNET cycle and independently executable, not-yet-accounted local portion. */
    public static BigDecimal remaining(QuantStrategyPositionState state) {
        if (state == null || !DualHedgeWholeLegHardStopPolicy.frozen(state.getStrategyParamsSnapshot(), "TESTNET")
            || !("LONG".equals(state.getDirection()) || "SHORT".equals(state.getDirection()))
            || !Objects.equals(state.getLegKey(), state.getDirection())
            || state.getPositionId() == null || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || state.getInitialPositionQty() == null || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || state.getFirstTakeProfitTargetQty() == null || state.getFirstTakeProfitTargetQty().signum() <= 0
            || state.getFirstTakeProfitTargetQty().compareTo(state.getInitialPositionQty().multiply(new BigDecimal("0.5"))) > 0
            || Boolean.TRUE.equals(state.getFirstTakeProfitTriggered())
            || Boolean.TRUE.equals(state.getUnsafeRecovery()) || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            || Boolean.TRUE.equals(state.getOtherRecoveryRequired()) || Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(state.getRecoveryRequired()) && !Boolean.TRUE.equals(state.getProtectionRecoveryRequired())) return null;
        BigDecimal executed = state.getFirstTakeProfitExecutedQty() == null ? BigDecimal.ZERO : state.getFirstTakeProfitExecutedQty();
        BigDecimal local = state.getFirstTakeProfitLocalExecutedQty() == null ? BigDecimal.ZERO : state.getFirstTakeProfitLocalExecutedQty();
        // A previous native partial fill must use the original attribution/recovery route, not this new intent.
        if (executed.signum() < 0 || executed.compareTo(local) != 0
            || state.getInitialPositionQty().subtract(executed).compareTo(state.getPositionQty()) != 0) return null;
        BigDecimal remaining = state.getFirstTakeProfitTargetQty().subtract(executed);
        return remaining.signum() > 0 && remaining.compareTo(state.getPositionQty()) < 0 ? remaining : null;
    }

    public static boolean pending(QuantStrategyPositionState state) {
        return state != null && "EXIT_PENDING".equals(state.getStatus()) && "FIRST_TAKE_PROFIT".equals(state.getPendingAction())
            && identity(state.getPendingIdempotencyKey(), state.getPendingClientOrderId());
    }

    public static boolean matches(QuantStrategyPositionState state, QuantExecutionRecord record) {
        if (!pending(state) || record == null || record.getId() == null || !"CLOSE".equals(record.getOperationType())
            || !Objects.equals(state.getInstanceId(), record.getStrategyInstanceId())
            || !Objects.equals(state.getPositionId(), record.getPositionId())
            || !Objects.equals(state.getPositionCycleKey(), record.getPositionCycleKey())
            || !Objects.equals(state.getPendingIdempotencyKey(), record.getIdempotencyKey())
            || !Objects.equals(state.getPendingClientOrderId(), record.getClientOrderId())
            || record.getTargetQuantity() == null || record.getTargetQuantity().signum() <= 0) return false;
        BigDecimal left = remaining(state);
        if (left == null || record.getTargetQuantity().compareTo(left) > 0
            || record.getCloseTriggerAtEpochMs() == null || !Objects.equals(state.getFrozenLeverage(), record.getCloseTriggerLeverage())
            || !"PRECHECK_MARK".equals(record.getCloseTriggerSource())) return false;
        var trigger = CloseTriggerFacts.from(state, record.getCloseTriggerMarkPrice(),
            java.time.Instant.ofEpochMilli(record.getCloseTriggerAtEpochMs()), "PRECHECK_MARK");
        return trigger != null && record.getCloseTriggerReturnRate() != null
            && trigger.returnRate().compareTo(new BigDecimal("0.05")) >= 0
            && record.getCloseTriggerReturnRate().compareTo(new BigDecimal("0.05")) >= 0
            && trigger.returnRate().setScale(16,java.math.RoundingMode.HALF_UP)
                .compareTo(record.getCloseTriggerReturnRate().setScale(16,java.math.RoundingMode.HALF_UP)) == 0;
    }

    public static boolean reserved(QuantStrategyPositionState state, QuantExecutionRecord record) {
        return matches(state, record) && state.getPendingOrderId() == null
            && "RESERVED".equals(record.getExecutionStatus()) && record.getExchangeOrderId() == null
            && (record.getExchangeOrderStatus() == null || record.getExchangeOrderStatus().isBlank());
    }
}
