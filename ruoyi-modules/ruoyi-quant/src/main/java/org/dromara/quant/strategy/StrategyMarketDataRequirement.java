package org.dromara.quant.strategy;

import java.util.List;

/**
 * 策略声明的附加行情数据需求。
 */
public record StrategyMarketDataRequirement(
    String interval,
    List<Integer> movingAveragePeriods,
    int minimumClosedKlines,
    boolean closedKlinesOnly
) {
    public static final StrategyMarketDataRequirement NONE =
        new StrategyMarketDataRequirement(null, List.of(), 0, true);

    public StrategyMarketDataRequirement {
        movingAveragePeriods = movingAveragePeriods == null ? List.of() : List.copyOf(movingAveragePeriods);
    }

    public boolean requiresData() {
        return interval != null && !interval.isBlank()
            && (!movingAveragePeriods.isEmpty() || minimumClosedKlines > 0);
    }

    /**
     * 当前共享行情源仅支持 1m 已收盘 K 线计算 MA5/MA7。
     */
    public boolean supportedByCurrentMarketProvider() {
        boolean hasRequirement = !movingAveragePeriods.isEmpty() || minimumClosedKlines > 0;
        return !hasRequirement || (interval != null && "1m".equalsIgnoreCase(interval) && closedKlinesOnly
            && movingAveragePeriods.stream().allMatch(period -> period != null && (period == 5 || period == 7)));
    }
}
