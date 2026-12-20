package org.dromara.quant.runtime.recovery;

import org.dromara.quant.runtime.domain.QuantStrategyPositionState;

import java.math.BigDecimal;

/** 待确认执行恢复期间用于检测运行状态变化的不可变身份快照。 */
public record PendingExecutionSnapshot(
    String pendingAction,
    String pendingIdempotencyKey,
    Long pendingOrderId,
    String pendingClientOrderId,
    Long pendingOrderTime,
    String status,
    BigDecimal positionQty,
    Integer pendingNotFoundConfirmations
) {
    public static PendingExecutionSnapshot from(QuantStrategyPositionState state) {
        return new PendingExecutionSnapshot(state.getPendingAction(), state.getPendingIdempotencyKey(), state.getPendingOrderId(),
            state.getPendingClientOrderId(), state.getPendingOrderTime(), state.getStatus(), state.getPositionQty(),
            state.getPendingNotFoundConfirmations());
    }
}
