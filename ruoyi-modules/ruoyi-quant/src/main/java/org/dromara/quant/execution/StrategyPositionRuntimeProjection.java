package org.dromara.quant.execution;

import java.math.BigDecimal;

/**
 * Runtime position-state projection port.
 *
 * <p>Execution owns the verified-fill workflow; runtime provides the adapter
 * that updates its mutable strategy-position view.
 */
public interface StrategyPositionRuntimeProjection {
    boolean updateFillProjection(long instanceId, String legKey, String cycleKey,
                                 BigDecimal quantity, BigDecimal entryPrice, BigDecimal realizedPnl);
}
