package org.dromara.quant.strategy;

import java.util.Optional;

/**
 * 策略开仓评估结果，区分无信号、等待行情和可执行信号。
 */
public record EntryEvaluation(Status status, EntrySignal entrySignal, String reason) {
    public enum Status {
        NO_SIGNAL,
        WAITING_MARKET_DATA,
        SIGNAL_READY
    }

    public static EntryEvaluation noSignal() {
        return new EntryEvaluation(Status.NO_SIGNAL, null, null);
    }

    public static EntryEvaluation waitingMarketData(String reason) {
        return new EntryEvaluation(Status.WAITING_MARKET_DATA, null, reason);
    }

    public static EntryEvaluation signalReady(EntrySignal signal) {
        return new EntryEvaluation(Status.SIGNAL_READY, signal, null);
    }

    public Optional<EntrySignal> signal() {
        return Optional.ofNullable(entrySignal);
    }
}
