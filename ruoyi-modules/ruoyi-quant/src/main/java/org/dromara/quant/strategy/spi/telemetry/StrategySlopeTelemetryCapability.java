package org.dromara.quant.strategy.spi.telemetry;

import org.dromara.quant.strategy.StrategyContext;

import java.util.Map;

/**
 * 可选的策略斜率遥测能力；不参与通用开平仓和订单生命周期契约。
 */
public interface StrategySlopeTelemetryCapability {

    /** 计算当前行情上下文对应的策略斜率。 */
    StrategySlopeEvaluation evaluateSlope(StrategyContext context, Map<String, Object> params);
}
