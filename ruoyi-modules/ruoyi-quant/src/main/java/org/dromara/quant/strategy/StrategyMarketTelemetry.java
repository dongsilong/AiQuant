package org.dromara.quant.strategy;

import java.math.BigDecimal;

/**
 * 策略插件提供的通用行情遥测数据。具体指标含义由插件负责，运行时不依赖策略实现类。
 */
public record StrategyMarketTelemetry(
    BigDecimal currentPrice,
    BigDecimal referenceOpenPrice,
    BigDecimal slopePercent,
    BigDecimal degrees,
    double rawDegrees,
    BigDecimal entryThreshold,
    boolean entryApproved
) {
}
