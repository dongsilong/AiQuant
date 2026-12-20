package org.dromara.quant.runtime.protection;

import java.math.BigDecimal;

/**
 * 固定硬止损比例的优先级解析。
 */
public final class StrategyRuntimeHardStopRatio {
    private StrategyRuntimeHardStopRatio() {
    }

    public static BigDecimal resolve(BigDecimal frozenRatio, BigDecimal snapshotRatio,
                              BigDecimal strategyDefaultRatio, BigDecimal strategyStopLossRatio,
                              BigDecimal symbolHardStopMarginLossRatio, BigDecimal strategyHardStopMarginLossRatio) {
        for (BigDecimal ratio : new BigDecimal[]{frozenRatio, snapshotRatio, strategyDefaultRatio,
            strategyStopLossRatio, symbolHardStopMarginLossRatio, strategyHardStopMarginLossRatio}) {
            if (ratio != null && ratio.signum() > 0) {
                return ratio;
            }
        }
        return null;
    }
}
