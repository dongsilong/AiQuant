package org.dromara.quant.strategy.kline;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.QuantityNormalizer;
import org.dromara.quant.strategy.spi.StrategyOpeningSizingPolicy;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

/**
 * kline_slope_rate 的开仓资金与市价数量计算规则。
 */
@Component
public class KlineSlopeRateOpeningSizingPolicy implements StrategyOpeningSizingPolicy {
    @Override
    public String strategyCode() {
        return "kline_slope_rate";
    }

    @Override
    public SizingResult calculate(SizingInput input) {
        requirePositive(input.availableBalance(), "可用余额");
        requirePositive(input.price(), "当前价格");
        requirePositive(input.openRatio(), "开仓比例");
        if (input.openRatio().compareTo(BigDecimal.ONE) > 0 || input.leverage() < 1) {
            throw new IllegalArgumentException("开仓比例或杠杆配置无效");
        }
        BigDecimal notional = input.availableBalance().multiply(input.openRatio())
            .multiply(BigDecimal.valueOf(input.leverage()));
        BigDecimal rawQuantity = notional.divide(input.price(), 16, RoundingMode.DOWN);
        BigDecimal quantity = QuantityNormalizer.quantity(rawQuantity, input.rule(), "MARKET");
        QuantityNormalizer.requireNotional(input.price(), quantity, input.rule());
        BigDecimal margin = quantity.multiply(input.price())
            .divide(BigDecimal.valueOf(input.leverage()), 16, RoundingMode.HALF_UP);
        requirePositive(margin, "计划保证金");
        return new SizingResult(quantity, margin);
    }

    private static void requirePositive(BigDecimal value, String name) {
        if (value == null || value.signum() <= 0) {
            throw new IllegalArgumentException(name + "必须大于零");
        }
    }
}
