package org.dromara.quant.runtime.protection;

import org.dromara.quant.strategy.ProtectionSignal;

import java.math.BigDecimal;
import java.util.List;

/**
 * 动态保护目标的稳定去重键。
 */
public final class StrategyRuntimeProtectionTargetKey {
    private StrategyRuntimeProtectionTargetKey() {
    }

    public static String build(Long positionId, String positionSide, BigDecimal quantity, List<ProtectionSignal> signals) {
        return positionId + ":" + positionSide + ":" + quantity.stripTrailingZeros().toPlainString() + ":"
            + signals.stream().map(signal -> signal.type() + ":" + signal.orderType() + ":" + signal.quantityBase()
                + ":" + (signal.quantityRate() == null ? "1" : signal.quantityRate().stripTrailingZeros().toPlainString())
                + ":" + (signal.triggerPrice() == null ? "null" : signal.triggerPrice().stripTrailingZeros().toPlainString()))
                .sorted().collect(java.util.stream.Collectors.joining("|"));
    }
}
