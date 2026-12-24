package org.dromara.quant.execution;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.assertEquals;

class LedgerChangeHubTest {
    @Test
    void emitsOnlyAfterCommitAndOnlyForSubscribedAccountAndType() {
        var hub = new LedgerChangeHub();
        var signals = new AtomicInteger();
        var stop = hub.subscribe(LedgerChangeHub.Kind.ORDER, Set.of(8L, 9L), signals::incrementAndGet);
        TransactionSynchronizationManager.initSynchronization();
        try {
            hub.committed(LedgerChangeHub.Kind.ORDER, 9L);
            hub.committed(LedgerChangeHub.Kind.TRADE, 9L);
            hub.committed(LedgerChangeHub.Kind.ORDER, 99L);
            assertEquals(0, signals.get());
            TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCommit());
            assertEquals(1, signals.get());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        stop.run();
        hub.committed(LedgerChangeHub.Kind.ORDER, 8L);
        assertEquals(1, signals.get());
    }

    @Test
    void decisionInvalidationNeverWakesHistoryAndHistoryStaysAccountScoped() {
        var hub = new LedgerChangeHub();
        var history = new AtomicInteger();
        var decisions = new AtomicInteger();
        hub.subscribe(LedgerChangeHub.Kind.HISTORY, Set.of(7L), history::incrementAndGet);
        hub.subscribe(LedgerChangeHub.Kind.DECISION, Set.of(), decisions::incrementAndGet);
        TransactionSynchronizationManager.initSynchronization();
        try {
            hub.committed(LedgerChangeHub.Kind.HISTORY, 8L);
            hub.committed(LedgerChangeHub.Kind.HISTORY, 7L);
            hub.committed(LedgerChangeHub.Kind.DECISION, null);
            assertEquals(0, history.get() + decisions.get());
            TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCommit());
            assertEquals(1, history.get());
            assertEquals(1, decisions.get());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void rollbackDoesNotWakeTheList() {
        var hub = new LedgerChangeHub();
        var signals = new AtomicInteger();
        hub.subscribe(LedgerChangeHub.Kind.TRADE, Set.of(1L), signals::incrementAndGet);
        TransactionSynchronizationManager.initSynchronization();
        try {
            hub.committed(LedgerChangeHub.Kind.TRADE, 1L);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertEquals(0, signals.get());
    }
}
