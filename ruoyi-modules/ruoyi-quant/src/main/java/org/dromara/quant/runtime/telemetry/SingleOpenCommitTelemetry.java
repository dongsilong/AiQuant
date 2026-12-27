package org.dromara.quant.runtime.telemetry;

import org.dromara.quant.execution.TradeTimingTelemetry;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import java.util.Objects;

/** Diagnostic context for the existing synchronous, strictly confirmed SINGLE state save. */
public final class SingleOpenCommitTelemetry {
    private SingleOpenCommitTelemetry() { }
    private record Facts(String runMode,QuantStrategyPositionState state, Long instanceId, Long positionId, String cycle,
                         String direction, String clientId, Long orderId,
                         java.util.concurrent.atomic.AtomicBoolean registered) { }
    private static final ThreadLocal<Facts> PENDING = new ThreadLocal<>();
    @FunctionalInterface public interface Scope extends AutoCloseable { @Override void close(); }
    private static final Scope NOOP = () -> { };

    public static Scope begin(String runMode,QuantStrategyPositionState state, String clientId, Long orderId) {
        if (!TradeTimingTelemetry.enabled(runMode) || state == null || state.getInstanceId() == null
            || state.getPositionId() == null || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || clientId == null || clientId.isBlank() || orderId == null || orderId <= 0
            || !"OPEN".equals(state.getStatus()) || state.getPendingAction() != null
            || !("LONG".equals(state.getDirection()) || "SHORT".equals(state.getDirection()))) {
            Facts previous=PENDING.get();
            if(previous==null)return NOOP;
            PENDING.remove();
            return ()->PENDING.set(previous);
        }
        Facts previous = PENDING.get();
        PENDING.set(new Facts(runMode,state,state.getInstanceId(),state.getPositionId(),state.getPositionCycleKey(),
            state.getDirection(),clientId,orderId,new java.util.concurrent.atomic.AtomicBoolean()));
        return () -> { if (previous == null) PENDING.remove(); else PENDING.set(previous); };
    }

    /** Called only after the original save returned normally inside its original transaction. */
    public static void observeSavedState(QuantStrategyPositionState state) {
        Facts facts = PENDING.get();
        if (facts == null || !TradeTimingTelemetry.enabled(facts.runMode()) || facts.state() != state || state.getId() == null
            || !Objects.equals(facts.instanceId(),state.getInstanceId()) || !Objects.equals(facts.positionId(),state.getPositionId())
            || !Objects.equals(facts.cycle(),state.getPositionCycleKey()) || !Objects.equals(facts.direction(),state.getDirection())
            || !"SINGLE".equals(state.getLegKey()) || !"OPEN".equals(state.getStatus()) || state.getPendingAction() != null) return;
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
            || !org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()
            || !facts.registered().compareAndSet(false,true)) return;
        TradeTimingTelemetry.afterCommit(facts.runMode(),() -> TradeTimingTelemetry.stage(facts.runMode(),"OPEN_POSITION_LINK_COMMITTED",
            facts.instanceId(), null, facts.direction(), facts.positionId(), facts.cycle(), null,
            facts.clientId(), facts.orderId(), null));
    }
}
