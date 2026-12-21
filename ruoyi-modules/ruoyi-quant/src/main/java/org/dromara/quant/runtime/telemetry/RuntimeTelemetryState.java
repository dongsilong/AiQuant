package org.dromara.quant.runtime.telemetry;

import java.util.concurrent.atomic.AtomicLong;

/** 单个 Runtime 的遥测序号、去重和日志状态，由遥测包维护。 */
public final class RuntimeTelemetryState {
    final AtomicLong slopeTelemetrySequence = new AtomicLong();
    final Object slopeTelemetryLock = new Object();
    volatile SlopeContextSnapshot latestSlopeContext;
    volatile String lastSlopeUnavailableReason;
    long nextPendingSlopeLogNanos;
    long nextSlopeDiagLogAt;
    long nextSlopeCompareLogAt;

    public Object lock() {
        return slopeTelemetryLock;
    }

    public SlopeContextSnapshot latestContext() {
        return latestSlopeContext;
    }
}
