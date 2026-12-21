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

    interface Window {
        void close(Instant openTime, BigDecimal close);

        void resetTrade();

        Optional<EntrySignal> trade(Instant candle, BigDecimal price, Long sequence);

        Optional<ExitSignal> closeExit(String direction);
    }
}
