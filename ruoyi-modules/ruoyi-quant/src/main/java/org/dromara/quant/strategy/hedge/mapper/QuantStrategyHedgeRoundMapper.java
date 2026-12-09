package org.dromara.quant.strategy.hedge.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.strategy.hedge.domain.QuantStrategyHedgeRound;

/**
 * 双向策略开仓轮次持久化 Mapper。
 */
@Mapper
public interface QuantStrategyHedgeRoundMapper extends BaseMapperPlus<QuantStrategyHedgeRound, QuantStrategyHedgeRound> {
}
