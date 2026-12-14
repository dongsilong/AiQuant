package org.dromara.quant.finance.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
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
    int backfillStrategyAttributionFromExactTrades(@Param("credentialId") Long credentialId);
}
