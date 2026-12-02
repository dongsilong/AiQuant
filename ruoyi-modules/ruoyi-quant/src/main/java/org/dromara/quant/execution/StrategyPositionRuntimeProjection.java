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

    /** 当前 Runtime 持仓周期键；用于把旧 TESTNET 成交序列绑定到其已持久化的当前周期。 */
    default String currentCycleKey(long instanceId, String legKey, BigDecimal expectedQuantity, BigDecimal expectedEntryPrice) {
        return null;
    }

    /** 只确认 Runtime 当前已平仓且数量为零，不允许把旧历史周期键绑定到一个未知活动仓位。 */
    default boolean isFlat(long instanceId, String legKey) {
        return false;
    }
}
