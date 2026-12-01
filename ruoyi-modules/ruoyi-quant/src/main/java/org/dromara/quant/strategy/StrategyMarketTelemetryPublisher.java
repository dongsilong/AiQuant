package org.dromara.quant.strategy;

/**
 * 策略运行期行情遥测发布端口。公共运行时只依赖该协议，不依赖具体策略的遥测存储实现。
 */
public interface StrategyMarketTelemetryPublisher {
    void registerRuntime(Long strategyId, Long credentialId, String symbol, String interval, Long instanceId);

    void unregisterRuntime(Long strategyId, Long credentialId, String symbol, String interval, Long instanceId);

    void publish(StrategyMarketTelemetrySnapshot telemetry);
}
