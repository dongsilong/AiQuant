package org.dromara.quant.strategy.dualhedge.hedge.service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.TimeUnit;

import org.dromara.quant.execution.PrivateReductionFillHint;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper.ProtectionWakeTarget;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Private fills bring forward a read/verify pass; only exact child evidence may settle a leg. */
@Component
public class DualHedgePrivateFillWake {
    private final QuantStrategyHedgeRoundMapper rounds;
    private final DualHedgeRuntimeRecoveryCoordinator recovery;
    private final TaskExecutor executor;
    private final java.util.concurrent.ScheduledExecutorService wakeScheduler;
    private final java.util.concurrent.atomic.AtomicBoolean wakeQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private record Key(Long credentialId, String mode, String symbol, String leg, Long orderId) { }
    private static final class Pending {
        final PrivateReductionFillHint hint;
        final long born = System.nanoTime();
        ProtectionWakeTarget target;
        boolean running;
        long due;
        int attempts;
        Pending(PrivateReductionFillHint hint) { this.hint = hint; this.due = born; }
    }
    private final Map<Key,Pending> pending = new LinkedHashMap<>();

    public DualHedgePrivateFillWake(QuantStrategyHedgeRoundMapper rounds, DualHedgeRuntimeRecoveryCoordinator recovery,
            @Qualifier("quantHedgeProtectionExecutor") TaskExecutor executor,
            @Qualifier("quantScheduledExecutorService") java.util.concurrent.ScheduledExecutorService wakeScheduler) {
        this.rounds = rounds;
        this.recovery = recovery;
        this.executor = executor;
        this.wakeScheduler = wakeScheduler;
    }

    @EventListener
    public void accept(PrivateReductionFillHint hint) {
        if (hint == null || hint.at() == null || hint.credentialId() == null || hint.orderId() == null
            || hint.symbol() == null || !("LONG".equals(hint.leg()) || "SHORT".equals(hint.leg()))
            || !("TESTNET".equals(hint.mode()) || "LIVE".equals(hint.mode()))) return;
        boolean inserted;
        synchronized (this) {
            inserted = pending.size() < 256 && pending.putIfAbsent(
                new Key(hint.credentialId(), hint.mode(), hint.symbol(), hint.leg(), hint.orderId()), new Pending(hint)) == null;
        }
        // Never perform database or exchange work on the private-stream callback.
        // The existing bounded drain and scheduled retry remain authoritative.
        if (inserted && wakeQueued.compareAndSet(false, true)) {
            try {
                wakeScheduler.execute(() -> {
                    wakeQueued.set(false);
                    drain();
                });
            } catch (java.util.concurrent.RejectedExecutionException unavailable) {
                wakeQueued.set(false);
            }
        }
    }

    @Scheduled(fixedDelay = 500, initialDelay = 1000)
    public void drain() {
        Map<Key,Pending> batch = new LinkedHashMap<>();
        synchronized (this) {
            long now = System.nanoTime();
            pending.entrySet().removeIf(e -> !e.getValue().running && now - e.getValue().born >= TimeUnit.SECONDS.toNanos(30));
            long slots = 2 - pending.values().stream().filter(p -> p.running).count();
            for (var entry : pending.entrySet()) {
                if (batch.size() >= slots) break;
                var p = entry.getValue();
                if (!p.running && now - p.due >= 0) {
                    p.running = true;
                    batch.put(entry.getKey(), p);
                }
            }
        }
        batch.forEach((k,p) -> {
            try {
                executor.execute(() -> verify(k,p));
            } catch (RuntimeException rejected) {
                finished(k,p,false);
            }
        });
    }

    private void verify(Key key, Pending p) {
        boolean done = false;
        try {
            var h = p.hint;
            if (p.target == null) {
                var candidates = rounds.findProtectionWakeCandidates(h.credentialId(), h.symbol(), h.leg(), LocalDateTime.ofInstant(h.at(), ZoneOffset.UTC));
                if (candidates == null || candidates.size() != 1) {
                    // Ambiguous or unrelated manual fill: no order action. The periodic full account reconciliation remains.
                    done = true; return;
                }
                p.target = candidates.getFirst();
            }
            done = recovery.tryVerifyPrivateChild(h, p.target);
        } catch (RuntimeException unavailable) {
            // Read-side transient failure: keep a bounded exact retry, never send a close or release a ticket.
        } finally {
            finished(key,p,done);
        }
    }

    private synchronized void finished(Key k, Pending p, boolean done) {
        if (done) pending.remove(k,p);
        else {
            p.due = System.nanoTime() + TimeUnit.SECONDS.toNanos(1L << Math.min(p.attempts++, 3));
            p.running = false;
        }
    }
}
