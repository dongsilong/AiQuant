package org.dromara.quant.runtime.protection;

import java.time.Instant;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** 保护同步及开仓前保护清理的实例状态。由保护包维护，沿用 ActiveRuntime 的锁和原有原子标志。 */
public final class RuntimeProtectionState {
    final AtomicBoolean protectionSyncing = new AtomicBoolean();
    final AtomicBoolean protectionRequested = new AtomicBoolean();
    final AtomicBoolean dynamicProtectionRequested = new AtomicBoolean();
    String lastProtectionTarget;
    long lastProtectionRequestNanos;
    volatile boolean entryProtectionCleanupReady;
    boolean entryProtectionCleanupRunning;
    final AtomicLong entryProtectionCleanupGeneration = new AtomicLong();
    long entryProtectionCleanupProofGeneration;
    long entryProtectionCleanupEpoch;
    Instant entryProtectionCleanupConfirmedAt;
    long nextEntryProtectionCleanupAt;
    Future<?> entryProtectionCleanupTask;
    volatile Future<?> protectionTask;
    volatile long entryProtectionCleanupConfirmedAtNanos;
    boolean entryProtectionPostCleanupEventWaitLogged;
    boolean hardStopConfirmed;
    long hardStopUnprotectedSince;
    boolean hardStopConfirmationPending;

    private volatile boolean protectionCleanupPending;
    private volatile boolean protectionDegraded;
    private boolean partialOpenProtectionVerified;

    public boolean isCleanupPending() {
        return protectionCleanupPending;
    }

    public void setCleanupPending(boolean value) {
        protectionCleanupPending = value;
    }

    public boolean isDegraded() {
        return protectionDegraded;
    }

    public void setDegraded(boolean value) {
        protectionDegraded = value;
    }

    public boolean isPartialOpenVerified() {
        return partialOpenProtectionVerified;
    }

    public void setPartialOpenVerified(boolean value) {
        partialOpenProtectionVerified = value;
    }

    public Future<?> currentTask() {
        return protectionTask;
    }

    public boolean isSyncing() {
        return protectionSyncing.get();
    }

    public void invalidateEntryCleanup() {
        entryProtectionCleanupGeneration.incrementAndGet();
        entryProtectionCleanupReady = false;
    }

    public void clearTarget() {
        lastProtectionTarget = null;
    }

    public boolean cleanupReady() {
        return entryProtectionCleanupReady;
    }

    public boolean cleanupRunning() {
        return entryProtectionCleanupRunning;
    }

    public long cleanupGeneration() {
        return entryProtectionCleanupGeneration.get();
    }

    public long cleanupProofGeneration() {
        return entryProtectionCleanupProofGeneration;
    }

    public Instant cleanupConfirmedAt() {
        return entryProtectionCleanupConfirmedAt;
    }
}
