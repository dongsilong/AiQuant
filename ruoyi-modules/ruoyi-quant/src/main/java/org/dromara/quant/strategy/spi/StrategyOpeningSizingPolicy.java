package org.dromara.quant.strategy.spi;

import org.dromara.quant.exchange.ExchangeGateway;

import java.math.BigDecimal;
import java.util.Map;

/**
 * 策略开仓资金与数量计算策略 SPI。
 */
public interface StrategyOpeningSizingPolicy {
    String strategyCode();

    SizingResult calculate(SizingInput input);

    record SizingInput(BigDecimal availableBalance, BigDecimal equityBalance, BigDecimal price,
                       ExchangeGateway.SymbolRule rule, int leverage, BigDecimal openRatio,
                       Map<String, Object> params, boolean hedgeMode) {
    }

    record SizingResult(BigDecimal quantity, BigDecimal requiredMargin) {
    }
}
