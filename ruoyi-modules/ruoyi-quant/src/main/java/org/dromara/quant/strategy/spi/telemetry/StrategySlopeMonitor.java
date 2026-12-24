package org.dromara.quant.strategy.spi.telemetry;

import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.strategy.domain.QuantStrategy;

/** Read-only slope monitoring for a strategy plugin, independent of Runtime admission. */
public interface StrategySlopeMonitor {
    boolean supports(String pluginCode);

    AutoCloseable subscribe(QuantStrategy strategy, RuntimeCredentialSnapshot credential, String fallbackInterval);
}
