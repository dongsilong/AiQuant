package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/**
 * 硬止损被交易所明确拒绝后，由保护协调器持久化的全量平仓意图。
 */
public final class DualHedgeStopCloseIntent {
    private DualHedgeStopCloseIntent() {
    }

    public static String idempotencyKey(Long positionId, String cycleKey) {
        return "dualhedge-stop-trigger:" + positionId + ":" + cycleKey;
    }

    /** A position row may be reused; the position cycle is not. */
    public static String clientOrderId(Long positionId, String cycleKey) {
        return "QHSC" + UUID.nameUUIDFromBytes(idempotencyKey(positionId, cycleKey).getBytes(StandardCharsets.UTF_8))
            .toString().replace("-", "");
    }

    public static boolean hasLegacyIdentity(Long positionId, String cycleKey, String key, String clientId) {
        return matchesKey(positionId, cycleKey, key) && ("QHST" + positionId).equals(clientId);
    }

    public static boolean hasIdentity(Long positionId, String cycleKey, String key, String clientId) {
        return matchesKey(positionId, cycleKey, key)
            && (("QHST" + positionId).equals(clientId) || clientOrderId(positionId, cycleKey).equals(clientId));
    }

    private static boolean matchesKey(Long positionId, String cycleKey, String key) {
        return positionId != null && positionId > 0 && cycleKey != null && !cycleKey.isBlank()
            && idempotencyKey(positionId, cycleKey).equals(key);
    }

    public static boolean isProtectionRecovery(QuantStrategyPositionState state) {
        return matchesPending(state) && Boolean.TRUE.equals(state.getProtectionRecoveryRequired());
    }

    private static boolean matchesPending(QuantStrategyPositionState state) {
        return state != null && "CLOSE".equals(state.getPendingAction()) && matchesPendingExit(state);
    }

    private static boolean matchesPendingExit(QuantStrategyPositionState state) {
        return "EXIT_PENDING".equals(state.getStatus())
            && state.getPositionId() != null && state.getPositionId() > 0
            && state.getPositionCycleKey() != null && !state.getPositionCycleKey().isBlank()
            && state.getPendingIdempotencyKey() != null && !state.getPendingIdempotencyKey().isBlank()
            && state.getPendingClientOrderId() != null && !state.getPendingClientOrderId().isBlank()
            && (!Boolean.TRUE.equals(state.getRecoveryRequired()) || Boolean.TRUE.equals(state.getProtectionRecoveryRequired()))
            && !Boolean.TRUE.equals(state.getUnsafeRecovery()) && !Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getOtherRecoveryRequired()) && !Boolean.TRUE.equals(state.getOtherUnsafeRecovery());
    }

    public static boolean matchesReservation(QuantStrategyPositionState state, QuantExecutionRecord execution) {
        return matchesFullClose(state, execution) && unsent(state, execution);
    }

    private static boolean unsent(QuantStrategyPositionState state, QuantExecutionRecord execution) {
        return state.getPendingOrderId() == null
            && "RESERVED".equals(execution.getExecutionStatus()) && execution.getExchangeOrderId() == null
            && (execution.getExchangeOrderStatus() == null || execution.getExchangeOrderStatus().isBlank());
    }

    public static boolean matchesFullClose(QuantStrategyPositionState state, QuantExecutionRecord execution) {
        return matchesPending(state) && sameClose(state, execution)
            && state.getPositionQty().compareTo(execution.getTargetQuantity()) == 0;
    }

    /** Only admits management. The consumer still locks, claims and verifies the exact reservation. */
    static boolean ordinaryReservation(QuantStrategyPositionState state, QuantExecutionRecord execution) {
        if (!matchesPendingExit(state) || Boolean.TRUE.equals(state.getRecoveryRequired())
            || !sameClose(state, execution) || !unsent(state, execution)) return false;
        boolean full = "CLOSE".equals(state.getPendingAction());
        if (!full && !"FIRST_TAKE_PROFIT".equals(state.getPendingAction())) return false;
        String prefix = full ? "dh-exit:" : "dh-first-tp:";
        String key = execution.getIdempotencyKey();
        if (!key.startsWith(prefix)) return false;
        try {
            if (!key.equals(prefix + UUID.fromString(key.substring(prefix.length())))
                || !execution.getClientOrderId().equals(UUID.fromString(execution.getClientOrderId()).toString())) return false;
        } catch (IllegalArgumentException malformed) {
            return false;
        }
        var quantity = execution.getTargetQuantity();
        if (full) return state.getPositionQty().compareTo(quantity) == 0;
        var executed = state.getFirstTakeProfitExecutedQty();
        return !Boolean.TRUE.equals(state.getFirstTakeProfitTriggered()) && state.getFirstTakeProfitTargetQty() != null
            && (executed == null || executed.signum() >= 0) && quantity.signum() > 0
            && quantity.compareTo(state.getPositionQty()) <= 0
            && quantity.compareTo(state.getFirstTakeProfitTargetQty().subtract(executed == null ? java.math.BigDecimal.ZERO : executed)) <= 0;
    }

    private static boolean sameClose(QuantStrategyPositionState state, QuantExecutionRecord execution) {
        return execution != null && execution.getId() != null && "CLOSE".equals(execution.getOperationType())
            && Objects.equals(state.getInstanceId(), execution.getStrategyInstanceId())
            && Objects.equals(state.getPositionId(), execution.getPositionId())
            && Objects.equals(state.getPositionCycleKey(), execution.getPositionCycleKey())
            && Objects.equals(state.getPendingIdempotencyKey(), execution.getIdempotencyKey())
            && Objects.equals(state.getPendingClientOrderId(), execution.getClientOrderId())
            && state.getPositionQty() != null && state.getPositionQty().signum() > 0
            && execution.getTargetQuantity() != null;
    }
}
