package org.dromara.quant.execution;

import org.dromara.quant.util.QuantTransactionCallbacks;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class LedgerChangeHub {
    public enum Kind { ORDER, TRADE, HISTORY, DECISION }

    private record Subscriber(Kind kind, Set<Long> accounts, Runnable signal) { }
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(LedgerChangeHub.class);
    private final CopyOnWriteArrayList<Subscriber> subscribers = new CopyOnWriteArrayList<>();

    public Runnable subscribe(Kind kind, Set<Long> accounts, Runnable signal) {
        var subscriber = new Subscriber(kind, Set.copyOf(accounts), signal);
        subscribers.add(subscriber);
        return () -> subscribers.remove(subscriber);
    }

    /** Only wake the list after commit; never perform socket writes on a trade thread. */
    public void committed(Kind kind, Long account) {
        if ((account == null && kind != Kind.DECISION) || subscribers.isEmpty()) return;
        QuantTransactionCallbacks.afterCommit(() -> {
            for (Subscriber subscriber : subscribers) {
                if (subscriber.kind() == kind && (kind == Kind.DECISION || subscriber.accounts().contains(account))) {
                    try {
                        subscriber.signal().run();
                    } catch (RuntimeException failure) {
                        LOG.debug("账本列表刷新事件未能入队", failure);
                    }
                }
            }
        });
    }
}
