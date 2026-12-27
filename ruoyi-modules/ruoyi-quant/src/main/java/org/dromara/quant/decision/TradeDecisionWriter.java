package org.dromara.quant.decision;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * 有界非阻塞投递；数据库、重试、告警均只在日志线程执行。
 */
public final class TradeDecisionWriter implements AutoCloseable {
    private final LinkedBlockingQueue<DecisionLogEvent> queue;
    private final Semaphore evaluationSlots;
    private final Consumer<List<DecisionLogEvent>> sink;
    private final LongConsumer alarm;
    private final Consumer<RuntimeException> writeFailure;
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong droppedCritical = new AtomicLong();
    private volatile boolean closing;
    private Thread worker;
    private long nextAlarmAt;
    private long announced;

    public TradeDecisionWriter(int capacity, Consumer<List<DecisionLogEvent>> sink, LongConsumer alarm) {
        this(capacity, sink, alarm, ignored -> {
        });
    }

    public TradeDecisionWriter(int capacity, Consumer<List<DecisionLogEvent>> sink, LongConsumer alarm, Consumer<RuntimeException> writeFailure) {
        // Preserve ordinary admission capacity; extra bounded headroom is reserved for execution facts.
        int emergency = capacity >= 10 ? Math.min(1000, capacity / 10) : 0;
        this.queue = new LinkedBlockingQueue<>(Math.addExact(capacity, emergency));
        this.evaluationSlots = emergency == 0 ? null : new Semaphore(capacity);
        this.sink = sink;
        this.alarm = alarm;
        this.writeFailure = writeFailure;
    }

    /**
     * 将事件放入有界队列；队列满时计数并拒收，不阻塞交易线程。
     */
    public boolean offer(DecisionLogEvent event) {
        if (closing) {
            drop(event);
            return false;
        }
        boolean limitedEvaluation = evaluationSlots != null && !critical(event);
        if (limitedEvaluation && !evaluationSlots.tryAcquire()) {
            drop(event);
            return false;
        }
        if (!queue.offer(event)) {
            releaseSlot(event);
            drop(event);
            return false;
        }
        if (closing && queue.remove(event)) {
            releaseSlot(event);
            drop(event);
            return false;
        }
        return true;
    }

    private static boolean critical(DecisionLogEvent event) {
        return event == null || !"EVALUATION".equals(event.recordType());
    }

    private void releaseSlot(DecisionLogEvent event) {
        if (evaluationSlots != null && !critical(event)) evaluationSlots.release();
    }

    private void drop(DecisionLogEvent event) {
        if (critical(event)) droppedCritical.incrementAndGet();
        dropped.incrementAndGet();
    }

    private void drop(List<DecisionLogEvent> events) {
        events.forEach(this::drop);
    }

    public long droppedCritical() { return droppedCritical.get(); }

    /**
     * 返回队列溢出导致的累计丢弃事件数。
     */
    public long dropped() {
        return dropped.get();
    }

    /**
     * 启动唯一后台写入线程。
     */
    public void start() {
        worker = Thread.ofPlatform().daemon().name("quant-trade-decision-log").start(this::run);
    }

    private void run() {
        while (!closing || !queue.isEmpty()) {
            List<DecisionLogEvent> batch = new ArrayList<>(200);
            try {
                DecisionLogEvent first = queue.poll(500, TimeUnit.MILLISECONDS);
                if (first != null) {
                    releaseSlot(first);
                    batch.add(first);
                    boolean urgent = critical(first);
                    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
                    while (batch.size() < 200 && !closing && !urgent) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) {
                            break;
                        }
                        DecisionLogEvent next = queue.poll(remaining, TimeUnit.NANOSECONDS);
                        if (next == null) {
                            break;
                        }
                        releaseSlot(next);
                        batch.add(next);
                        urgent = critical(next);
                    }
                    if (urgent || closing) {
                        // Flush critical facts now, preserving FIFO and batching all already queued records.
                        int before = batch.size();
                        queue.drainTo(batch, 200 - before);
                        for (int i = before; i < batch.size(); i++) releaseSlot(batch.get(i));
                    }
                    persist(batch);
                }
                announceLoss();
            } catch (InterruptedException ex) {
                drop(batch);
                var pending = new ArrayList<DecisionLogEvent>();
                queue.drainTo(pending);
                drop(pending);
                announceLoss();
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void persist(List<DecisionLogEvent> batch) throws InterruptedException {
        long[] delay = {1000, 2000, 5000};
        for (int attempt = 0; ; attempt++) {
            try {
                sink.accept(batch);
                return;
            } catch (RuntimeException ex) {
                if (attempt == delay.length || closing) {
                    drop(batch);
                    try {
                        writeFailure.accept(ex);
                    } catch (RuntimeException ignored) {
                    }
                    return;
                }
                try {
                    Thread.sleep(delay[attempt]);
                } catch (InterruptedException interrupted) {
                    throw interrupted;
                }
            }
        }
    }

    private void announceLoss() {
        long count = dropped.get();
        long now = System.currentTimeMillis();
        if (count > announced && now >= nextAlarmAt) {
            nextAlarmAt = now + 60_000;
            try {
                alarm.accept(count);
                announced = count;
            } catch (RuntimeException ignored) {
                // 告警故障不能终止写入线程。
            }
        }
    }

    /**
     * 停止接收事件并关闭后台写入线程。
     */
    @Override
    public void close() {
        closing = true;
        if (worker == null) {
            return;
        }
        try {
            worker.join(5000);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        if (worker.isAlive()) {
            worker.interrupt();
        }
    }
}
