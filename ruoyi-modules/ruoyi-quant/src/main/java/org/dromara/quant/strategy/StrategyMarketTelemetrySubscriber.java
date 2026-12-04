package org.dromara.quant.strategy;

import java.util.function.Consumer;

/**
 * 策略行情遥测订阅端口；终端控制器只依赖通用遥测协议。
 */
public interface StrategyMarketTelemetrySubscriber {
    AutoCloseable subscribe(Long strategyId, Long credentialId, Consumer<StrategyMarketTelemetrySnapshot> listener);
}
