package org.dromara.quant.finance.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;
import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.finance.domain.QuantFinancialEvent;
import org.dromara.quant.finance.domain.vo.QuantFinancialEventVo;

/**
 * QuantFinancialEventMapper，负责对应实体的 MyBatis-Plus 持久化操作。
 */
@Mapper
public interface QuantFinancialEventMapper extends BaseMapperPlus<QuantFinancialEvent, QuantFinancialEventVo> {

    /**
     * Backfill only missing strategy ownership from an exact credential/symbol/trade-ID match.
     * Existing non-null mismatches are deliberately left untouched for the read-only audit.
     */
    @Update("""
        UPDATE quant_financial_event e
        JOIN quant_trade t
          ON t.credential_id = e.credential_id
         AND t.symbol = e.symbol
         AND t.exchange_trade_id = e.exchange_trade_id
        SET e.strategy_id = COALESCE(e.strategy_id, t.strategy_id),
            e.strategy_instance_id = COALESCE(e.strategy_instance_id, t.strategy_instance_id)
        WHERE e.credential_id = #{credentialId}
          AND e.exchange_trade_id IS NOT NULL
          AND ((e.strategy_id IS NULL AND t.strategy_id IS NOT NULL)
            OR (e.strategy_instance_id IS NULL AND t.strategy_instance_id IS NOT NULL))
          AND (e.strategy_id IS NULL OR e.strategy_id = t.strategy_id)
          AND (e.strategy_instance_id IS NULL OR e.strategy_instance_id = t.strategy_instance_id)
        """)
    int backfillStrategyAttributionFromExactTrades(@Param("credentialId") Long credentialId);
}
