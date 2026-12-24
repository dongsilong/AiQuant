package org.dromara.quant.strategy.spi;

import org.dromara.quant.strategy.StrategyPlugin;

/** 该策略开仓和持仓期间，同一凭证下的交易对不得被其他方向或实例占用。 */
public interface ExclusiveSymbolStrategy extends StrategyPlugin {
}
