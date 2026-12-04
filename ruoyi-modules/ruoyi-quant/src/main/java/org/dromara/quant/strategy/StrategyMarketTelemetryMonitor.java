package org.dromara.quant.strategy;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.strategy.domain.QuantStrategy;

/**
 * 策略只读行情监控端口；具体策略决定是否提供监控实现。
 */
public interface StrategyMarketTelemetryMonitor {
    AutoCloseable subscribe(QuantStrategy strategy, QuantCredential credential, String fallbackInterval);
}
