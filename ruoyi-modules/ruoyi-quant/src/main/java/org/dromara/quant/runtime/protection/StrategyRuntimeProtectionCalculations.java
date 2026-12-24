package org.dromara.quant.runtime.protection;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.QuantityNormalizer;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.strategy.ExitSignal;
import org.dromara.quant.strategy.ProtectionSignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyPlugin;
import org.dromara.quant.strategy.spi.StrategyProtectionPolicy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 策略保护信号、退出触发、止损比例及交易所保护目标的纯计算逻辑。
 */
public final class StrategyRuntimeProtectionCalculations {
    private StrategyRuntimeProtectionCalculations() {
    }

    /**
     * 合并交易所侧完全相同的条件单目标。策略退出判断仍保留全部信号，
     * 这里只避免硬止损、策略止损和交易对止损重复创建相同的 Binance 单。
     */
    public static List<ProtectionSignal> deduplicateExchangeProtectionSignals(List<ProtectionSignal> signals,
            QuantPosition position, BigDecimal initialQuantity, BigDecimal hardStopRatio,
            ExchangeGateway.SymbolRule rule, int leverage) {
        if (signals == null || signals.isEmpty() || position == null || position.getQuantity() == null) {
            return List.of();
        }
        Set<String> targets = new HashSet<>();
        if (hardStopRatio != null && hardStopRatio.signum() > 0 && hardStopRatio.compareTo(BigDecimal.ONE) < 0
            && position.getEntryPrice() != null && position.getEntryPrice().signum() > 0) {
            BigDecimal stop = StrategyProtectionPolicy.contractPriceForReturn(position.getEntryPrice(),
                position.getPositionSide(), hardStopRatio.negate(), leverage);
            addProtectionTarget(targets, "STOP_MARKET", position.getQuantity(), stop, rule);
        }
        List<ProtectionSignal> result = new ArrayList<>();
        for (ProtectionSignal signal : signals) {
            if (signal == null) {
                continue;
            }
            if (signal.triggerPrice() == null) {
                result.add(signal);
                continue;
            }
            if (!Set.of("LOCAL_STOP", "SYMBOL_STOP").contains(signal.type())) {
                result.add(signal);
                continue;
            }
            BigDecimal base = signal.quantityBase() == ProtectionSignal.QuantityBase.INITIAL && initialQuantity != null
                ? initialQuantity : position.getQuantity();
            BigDecimal quantity = base.multiply(signal.quantityRate() == null ? BigDecimal.ONE : signal.quantityRate())
                .min(position.getQuantity());
            if (addProtectionTarget(targets, signal.orderType(), quantity, signal.triggerPrice(), rule)) {
                result.add(signal);
            }
        }
        return List.copyOf(result);
    }

    private static boolean addProtectionTarget(Set<String> targets, String orderType, BigDecimal quantity,
                                               BigDecimal triggerPrice, ExchangeGateway.SymbolRule rule) {
        if (quantity == null || quantity.signum() <= 0 || triggerPrice == null || triggerPrice.signum() <= 0) {
            return true;
        }
        if (rule != null) {
            quantity = org.dromara.quant.exchange.QuantityNormalizer.quantity(quantity, rule, "MARKET");
            triggerPrice = org.dromara.quant.exchange.QuantityNormalizer.price(triggerPrice, rule);
        }
        String key = (orderType == null ? "STOP_MARKET" : orderType.toUpperCase(Locale.ROOT)) + ":"
            + quantity.stripTrailingZeros().toPlainString() + ":"
            + triggerPrice.stripTrailingZeros().toPlainString();
        return targets.add(key);
    }

    /** 固定硬止损比例的优先级解析。 */
    public static BigDecimal resolveHardStopRatio(BigDecimal frozenRatio, BigDecimal snapshotRatio,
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

    /** 策略保护信号及交易对冻结止损信号。 */
    static List<ProtectionSignal> evaluateProtectionSignals(StrategyPlugin plugin, StrategyContext context,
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

    /** 本地保护信号触发判断。 */
    static List<ExitSignal> evaluateProtectionExits(StrategyProtectionPolicy policy, List<ProtectionSignal> signals,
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

    /** 动态保护目标的稳定去重键。 */
    public static String buildProtectionTargetKey(Long positionId, String positionSide, BigDecimal quantity, List<ProtectionSignal> signals) {
        return positionId + ":" + positionSide + ":" + quantity.stripTrailingZeros().toPlainString() + ":"
            + signals.stream().map(signal -> signal.type() + ":" + signal.orderType() + ":" + signal.quantityBase()
                + ":" + (signal.quantityRate() == null ? "1" : signal.quantityRate().stripTrailingZeros().toPlainString())
                + ":" + (signal.triggerPrice() == null ? "null" : signal.triggerPrice().stripTrailingZeros().toPlainString()))
                .sorted().collect(java.util.stream.Collectors.joining("|"));
    }
}
