package org.dromara.quant.runtime.telemetry;

import org.dromara.quant.strategy.StrategyContext;

import java.time.Instant;

/** 策略斜率遥测使用的上下文快照。 */
public record SlopeContextSnapshot(StrategyContext context, Instant receivedAt, String source, String eventType) {
}
