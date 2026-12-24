package org.dromara.quant.strategy;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Runtime 在一次策略评估中提供的不可变附加行情快照。
 */
public record StrategyMarketDataSnapshot(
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
        new StrategyMarketDataSnapshot(false, false, null, null, 0, null, null, null);

    /**
     * 判断快照是否满足指定策略声明的数据需求；实时新鲜度仍由 Runtime 的统一门禁校验。
     */
    public boolean ready(StrategyMarketDataRequirement requirement) {
        if (requirement == null || !requirement.supportedByCurrentMarketProvider()
            || !historyReady || !streamReady || eventTime == null || receivedAt == null
            || lastClosedKlineOpenTime == null || closedKlines < requirement.minimumClosedKlines()) {
            return false;
        }
        return (!requirement.movingAveragePeriods().contains(5) || ma5 != null)
            && (!requirement.movingAveragePeriods().contains(7) || ma7 != null);
    }
}
