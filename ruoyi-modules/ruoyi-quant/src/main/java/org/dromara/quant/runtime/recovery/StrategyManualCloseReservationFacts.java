package org.dromara.quant.runtime.recovery;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;

import java.util.Objects;

/**
 * 人工平仓预留命令与持仓周期的身份事实校验。
 */
public final class StrategyManualCloseReservationFacts {
    private StrategyManualCloseReservationFacts() {
    }

    public static boolean matchesReservedManualCloseFacts(QuantStrategyInstance instance, QuantCredential credential,
            QuantStrategy strategy, QuantSymbol symbol, QuantPosition position, QuantStrategyPositionState currentState,
            QuantStrategyPositionState persistedState, QuantExecutionRecord record) {
        if (instance == null || credential == null || strategy == null || symbol == null || position == null
            || currentState == null || persistedState == null || record == null
            || !Objects.equals(persistedState.getInstanceId(), instance.getId())
            || !"EXIT_PENDING".equalsIgnoreCase(persistedState.getStatus())
            || !"MANUAL_CLOSE_RESERVED".equalsIgnoreCase(persistedState.getPendingAction())
            || persistedState.getPositionId() == null || !persistedState.getPositionId().equals(position.getId())
            || !Objects.equals(persistedState.getPositionCycleKey(), currentState.getPositionCycleKey())
            || persistedState.getPositionQty() == null || position.getQuantity() == null
            || persistedState.getPositionQty().compareTo(position.getQuantity()) != 0
            || persistedState.getDirection() == null
            || !persistedState.getDirection().equalsIgnoreCase(position.getPositionSide())
            || !("LONG".equalsIgnoreCase(persistedState.getDirection()) || "SHORT".equalsIgnoreCase(persistedState.getDirection()))
            || record.getId() == null || !Objects.equals(record.getCredentialId(), credential.getId())
            || !Objects.equals(record.getStrategyId(), strategy.getId())
            || !Objects.equals(record.getStrategyInstanceId(), instance.getId())
            || !symbol.getSymbol().equalsIgnoreCase(record.getSymbol())
            || !Objects.equals(record.getPositionId(), persistedState.getPositionId())
            || !Objects.equals(record.getPositionCycleKey(), persistedState.getPositionCycleKey())
            || record.getTargetQuantity() == null || record.getTargetQuantity().signum() <= 0
            || record.getTargetQuantity().compareTo(persistedState.getPositionQty()) > 0
            || !Objects.equals(record.getIdempotencyKey(), persistedState.getPendingIdempotencyKey())
            || !Objects.equals(record.getClientOrderId(), persistedState.getPendingClientOrderId())
            || !"CLOSE".equalsIgnoreCase(record.getOperationType())
            || !"RESERVED".equalsIgnoreCase(record.getExecutionStatus())
            || record.getExchangeOrderId() != null) {
            return false;
        }
        return true;
    }

    public static boolean matchesReservedManualClosePositionFacts(QuantPosition reservedPosition,
            QuantStrategyPositionState state, QuantExecutionRecord record, QuantPosition exchangePosition) {
        if (reservedPosition == null || state == null || record == null || exchangePosition == null
            || reservedPosition.getId() == null || !Objects.equals(reservedPosition.getId(), exchangePosition.getId())
            || !Objects.equals(state.getPositionId(), reservedPosition.getId())
            || !Objects.equals(record.getPositionId(), state.getPositionId())
            || !Objects.equals(record.getPositionCycleKey(), state.getPositionCycleKey())
            || !"EXIT_PENDING".equalsIgnoreCase(state.getStatus())
            || !"MANUAL_CLOSE_RESERVED".equalsIgnoreCase(state.getPendingAction())
            || !"RESERVED".equalsIgnoreCase(record.getExecutionStatus())
            || !Objects.equals(state.getPendingIdempotencyKey(), record.getIdempotencyKey())
            || !Objects.equals(state.getPendingClientOrderId(), record.getClientOrderId())
            || record.getTargetQuantity() == null || record.getTargetQuantity().signum() <= 0
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || reservedPosition.getQuantity() == null || exchangePosition.getQuantity() == null
            || reservedPosition.getQuantity().compareTo(state.getPositionQty()) != 0
            || exchangePosition.getQuantity().compareTo(state.getPositionQty()) != 0
            || record.getTargetQuantity().compareTo(exchangePosition.getQuantity()) > 0
            || state.getDirection() == null || reservedPosition.getPositionSide() == null
            || exchangePosition.getPositionSide() == null
            || !state.getDirection().equalsIgnoreCase(reservedPosition.getPositionSide())
            || !state.getDirection().equalsIgnoreCase(exchangePosition.getPositionSide())
            || reservedPosition.getSymbol() == null || exchangePosition.getSymbol() == null
            || !reservedPosition.getSymbol().equalsIgnoreCase(exchangePosition.getSymbol())
            || !reservedPosition.getSymbol().equalsIgnoreCase(record.getSymbol())) {
            return false;
        }
        return true;
    }

    public static void syncRecoveredClosePositionQuantity(QuantStrategyPositionState state, QuantPosition position) {
        if (state != null && position != null && position.getQuantity() != null) {
            state.setPositionQty(position.getQuantity());
        }
    }
}
