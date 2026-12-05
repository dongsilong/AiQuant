package org.dromara.quant.strategy;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Runtime 在一次策略评估中提供的不可变附加行情快照。
 */
public record StrategyMarketDataSnapshot(
    boolean ready,
    boolean historyReady,
    boolean streamReady,
    BigDecimal ma5,
    BigDecimal ma7,
    int closedKlines,
    Instant eventTime,
    Instant receivedAt,
    Instant lastClosedKlineOpenTime
) {
    public static final StrategyMarketDataSnapshot EMPTY =
        new StrategyMarketDataSnapshot(false, false, false, null, null, 0, null, null, null);
}
