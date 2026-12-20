package org.dromara.quant.runtime.protection;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.strategy.ProtectionSignal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 交易所保护单目标的纯计算逻辑。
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
            BigDecimal priceRate = hardStopRatio.negate().divide(BigDecimal.valueOf(Math.max(1, leverage)), 12, RoundingMode.HALF_UP);
            BigDecimal stop = "SHORT".equalsIgnoreCase(position.getPositionSide())
                ? position.getEntryPrice().multiply(BigDecimal.ONE.subtract(priceRate))
                : position.getEntryPrice().multiply(BigDecimal.ONE.add(priceRate));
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
}
