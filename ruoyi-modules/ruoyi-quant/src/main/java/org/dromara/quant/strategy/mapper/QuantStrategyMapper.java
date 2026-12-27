package org.dromara.quant.strategy.mapper;

import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import java.util.List;
import java.util.Map;

/**
 * QuantStrategyMapper，负责对应实体的 MyBatis-Plus 持久化操作。
 */
public interface QuantStrategyMapper extends BaseMapperPlus<QuantStrategy, QuantStrategy> {
    /** Serialize infrequent configuration mutations across nodes, not the trading hot path. */
    @Select("SELECT id FROM quant_strategy ORDER BY id FOR UPDATE")
    List<Long> lockConfigurationRows();

    @Select("""
        <script>
        SELECT DISTINCT s.id AS strategyId, s.strategy_name AS strategyName,
            a.credential_id AS credentialId, c.account_name AS accountName, q.symbol AS symbol
        FROM quant_strategy s
        JOIN quant_strategy_account a ON a.strategy_id=s.id AND a.status='0'
        JOIN quant_strategy_symbol b ON b.strategy_id=s.id AND b.status='0'
        JOIN quant_credential c ON c.id=a.credential_id
        JOIN quant_symbol q ON q.id=b.symbol_id
        WHERE s.status='1'
        <if test="strategyId != null">AND s.id&lt;&gt;#{strategyId}</if>
        AND a.credential_id IN
        <foreach collection="credentialIds" item="id" open="(" separator="," close=")">#{id}</foreach>
        AND b.symbol_id IN
        <foreach collection="symbolIds" item="id" open="(" separator="," close=")">#{id}</foreach>
        ORDER BY a.credential_id, q.symbol, s.id
        </script>
        """)
    List<Map<String, Object>> findEnabledSymbolConflicts(@Param("strategyId") Long strategyId,
        @Param("credentialIds") List<Long> credentialIds, @Param("symbolIds") List<Long> symbolIds);
}
