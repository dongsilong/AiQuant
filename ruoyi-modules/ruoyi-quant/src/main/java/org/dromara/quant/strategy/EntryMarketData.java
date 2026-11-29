package org.dromara.quant.strategy;

import java.math.BigDecimal;
import java.util.Map;

/**
 * 公共运行时提供的附加行情指标快照；指标名称由具体策略解释。
 */
public record EntryMarketData(boolean ready, Map<String, BigDecimal> indicators, String unavailableReason, StrategyMarketTelemetry telemetry) {
    public EntryMarketData {
        indicators = indicators == null ? Map.of() : Map.copyOf(indicators);
    }

    public static EntryMarketData ready(Map<String, BigDecimal> indicators) {
        return new EntryMarketData(true, indicators, null, null);
    }

    public static EntryMarketData unavailable(String reason) {
        return new EntryMarketData(false, Map.of(), reason, null);
    }

    public EntryMarketData withTelemetry(StrategyMarketTelemetry value) {
        return new EntryMarketData(ready, indicators, unavailableReason, value);
    }
}
