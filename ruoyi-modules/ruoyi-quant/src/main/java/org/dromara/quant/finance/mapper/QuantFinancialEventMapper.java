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

    /** Null means no matching income rows; a present zero must not activate the legacy fallback. */
    @org.apache.ibatis.annotations.Select("""
        SELECT SUM(COALESCE(amount, 0)) FROM quant_financial_event
        WHERE credential_id = #{credentialId} AND event_time >= #{from} AND event_time < #{to}
          AND event_type IN ('REALIZED_PNL', 'COMMISSION', 'FUNDING_FEE')
        """)
    java.math.BigDecimal sumDailyRiskIncome(@Param("credentialId") Long credentialId,
        @Param("from") java.time.LocalDateTime from, @Param("to") java.time.LocalDateTime to);
}
