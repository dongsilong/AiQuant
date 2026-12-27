package org.dromara.quant.runtime.telemetry;

import org.dromara.quant.execution.TradeTimingTelemetry;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;

class SingleOpenCommitTelemetryTest {
    private static QuantStrategyPositionState state(String cycle) {
        var s=new QuantStrategyPositionState();
        s.setId(11L);s.setInstanceId(12L);s.setPositionId(13L);s.setPositionCycleKey(cycle);
        s.setStatus("OPEN");s.setDirection("LONG");s.setLegKey("SINGLE");
        return s;
    }

    @Test void onlyExactSavedSingleStateCanRegisterCommitAndNoScopeLeaks() {
        var state=state("cycle-a");
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();
        try (var scope=SingleOpenCommitTelemetry.begin("TESTNET",state,"client-a",21L)) {
            SingleOpenCommitTelemetry.observeSavedState(state("cycle-a"));
            assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
            state.setPositionCycleKey("cycle-b");
            SingleOpenCommitTelemetry.observeSavedState(state);
            assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
            state.setPositionCycleKey("cycle-a");
            state.setLegKey("LONG");
            SingleOpenCommitTelemetry.observeSavedState(state);
            assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
            state.setLegKey("SINGLE");
            for(String mode:new String[]{"LIVE","PAPER",null,"UNKNOWN"}) {
                try(var nested=SingleOpenCommitTelemetry.begin(mode,state,"client-a",21L)) {
                    SingleOpenCommitTelemetry.observeSavedState(state);
                    assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
                }
            }
            SingleOpenCommitTelemetry.observeSavedState(state);
            SingleOpenCommitTelemetry.observeSavedState(state);
            assertEquals(TradeTimingTelemetry.enabled("TESTNET")?1:0,TransactionSynchronizationManager.getSynchronizations().size());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();
        try {
            SingleOpenCommitTelemetry.observeSavedState(state);
            assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }
}
