package org.dromara.quant.strategy.spi;

import org.dromara.quant.strategy.EntrySignal;
import org.dromara.quant.strategy.ExitSignal;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;

/** 主周期收盘更新窗口，实时成交触发交叉。每个绑定独立维护行情状态。 */
public interface RealtimeCrossoverPolicy {
    void validateInterval(String interval);

    int requiredCloses();

    Window newWindow(String interval);

    /** Observability only: a real continuous cross that did not pass its trend/price filter. */
    record RejectedCross(EntrySignal.Direction direction, BigDecimal fastMa, BigDecimal slowMa,
                         BigDecimal historicalSlowMa, BigDecimal price, boolean trendApproved, boolean priceApproved) { }

    interface Window {
        default Optional<RejectedCross> rejectedCross() { return Optional.empty(); }

        void close(Instant openTime, BigDecimal close);

        void resetTrade();
        default boolean ready() { return true; }

        /** Candidate fence; changes when continuity or the currently eligible direction changes. */
        default long entryRevision() { return 0L; }

        default boolean entryStillApproved(EntrySignal.Direction direction) { return true; }

        Optional<EntrySignal> trade(Instant candle, BigDecimal price, Long sequence);

        Optional<ExitSignal> closeExit(String direction);
    }
}
