package org.dromara.quant.runtime.protection;

import org.dromara.quant.strategy.ProtectionSignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyPlugin;
import org.dromara.quant.strategy.spi.StrategyProtectionPolicy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 策略保护信号及交易对冻结止损信号的纯计算逻辑。
 */
public final class StrategyRuntimeProtectionSignalCalculations {
    private StrategyRuntimeProtectionSignalCalculations() {
    }

    public static List<ProtectionSignal> evaluate(StrategyPlugin plugin, StrategyContext context,
                                           Map<String, Object> params, BigDecimal frozenSymbolStopLossRatio) {
        StrategyProtectionPolicy policy = StrategyProtectionPolicy.resolve(plugin);
        List<ProtectionSignal> signals = new ArrayList<>(policy.evaluateProtection(context, params));
        if (policy.supportsSymbolStopLossProtection(params) && frozenSymbolStopLossRatio != null) {
            signals.add(new ProtectionSignal("SYMBOL_STOP", "STOP_MARKET", BigDecimal.ONE,
                ProtectionSignal.QuantityBase.CURRENT,
                policy.protectionPrice(context.entryPrice(), context.direction(),
                    frozenSymbolStopLossRatio.negate(), context.leverage(), params),
                "交易对绑定止损"));
        }
        return signals;
    }
}
