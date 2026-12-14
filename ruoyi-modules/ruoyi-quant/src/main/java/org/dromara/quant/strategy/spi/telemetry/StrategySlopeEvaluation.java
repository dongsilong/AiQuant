package org.dromara.quant.strategy.spi.telemetry;

import java.math.BigDecimal;

/** 策略可选提供的斜率计算结果，供 Runtime 决策诊断和遥测展示复用。 */
public interface StrategySlopeEvaluation {
    BigDecimal currentPrice();
    BigDecimal referenceOpenPrice();
    BigDecimal slopePercent();
    BigDecimal degrees();
    double rawDegrees();
    BigDecimal entryThreshold();
    boolean entryApproved();
}
