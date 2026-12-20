package org.dromara.quant.runtime.protection;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.QuantityNormalizer;
import org.dromara.quant.strategy.ExitSignal;
import org.dromara.quant.strategy.ProtectionSignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.spi.StrategyProtectionPolicy;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 本地保护信号触发判断的纯计算逻辑。
 */
public final class StrategyRuntimeProtectionExitCalculations {
    private StrategyRuntimeProtectionExitCalculations() {
    }

    public static List<ExitSignal> evaluate(StrategyProtectionPolicy policy, List<ProtectionSignal> signals,
                                     StrategyContext context, ExchangeGateway.SymbolRule protectionRule,
                                     Map<String, Object> params) {
        for (ProtectionSignal signal : signals) {
            BigDecimal trigger = protectionRule == null ? signal.triggerPrice()
                : QuantityNormalizer.protectionPrice(signal.triggerPrice(), protectionRule, context.direction(), signal.orderType());
            boolean shortPosition = "SHORT".equalsIgnoreCase(context.direction());
            boolean profit = "TAKE_PROFIT_MARKET".equals(signal.orderType());
            BigDecimal triggerPrice = policy.usesMarkPriceProtection(params) ? context.markPrice() : context.currentPrice();
            if (triggerPrice == null) {
                continue;
            }
            boolean triggered = shortPosition == profit ? triggerPrice.compareTo(trigger) <= 0 : triggerPrice.compareTo(trigger) >= 0;
            if (!triggered) {
                continue;
            }
            String type = policy.protectionExitType(signal.type());
            boolean firstTakeProfit = policy.isFirstTakeProfitProtection(signal);
            ExitSignal.QuantityBase quantityBase = signal.quantityBase() == ProtectionSignal.QuantityBase.INITIAL
                ? ExitSignal.QuantityBase.INITIAL : ExitSignal.QuantityBase.CURRENT;
            return List.of(new ExitSignal(type, signal.quantityRate(), "本地镜像保护触发，规范化价格=" + trigger,
                firstTakeProfit, signal.type(), quantityBase));
        }
        return List.of();
    }
}
