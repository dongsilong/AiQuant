package org.dromara.quant.account.mapper;

import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.account.domain.QuantTrade;
import org.dromara.quant.account.domain.vo.QuantTradeVo;

/**
 * QuantTradeMapper，负责对应实体的 MyBatis-Plus 持久化操作。
 */
public interface QuantTradeMapper extends BaseMapperPlus<QuantTrade, QuantTradeVo> {
    record OrderFillCount(Long credentialId, String symbol, Long exchangeOrderId, Long fillCount) { }

    @org.apache.ibatis.annotations.Select("""
        <script>
        SELECT credential_id, symbol, exchange_order_id, COUNT(*) AS fill_count
        FROM quant_trade
        WHERE credential_id IN
        <foreach collection="credentialIds" item="id" open="(" separator="," close=")">#{id}</foreach>
        AND exchange_order_id IN
        <foreach collection="orderIds" item="id" open="(" separator="," close=")">#{id}</foreach>
        GROUP BY credential_id, symbol, CAST(symbol AS BINARY), exchange_order_id
        </script>
        """)
    @org.apache.ibatis.annotations.ConstructorArgs({
        @org.apache.ibatis.annotations.Arg(column="credential_id", javaType=Long.class),
        @org.apache.ibatis.annotations.Arg(column="symbol", javaType=String.class),
        @org.apache.ibatis.annotations.Arg(column="exchange_order_id", javaType=Long.class),
        @org.apache.ibatis.annotations.Arg(column="fill_count", javaType=Long.class)
    })
    java.util.List<OrderFillCount> countFillsByOrder(
        @org.apache.ibatis.annotations.Param("credentialIds") java.util.List<Long> credentialIds,
        @org.apache.ibatis.annotations.Param("orderIds") java.util.List<Long> orderIds);

    @org.apache.ibatis.annotations.Select("""
        SELECT COALESCE(SUM(COALESCE(realized_pnl, 0) + COALESCE(funding_fee, 0)), 0)
        FROM quant_trade WHERE credential_id = #{credentialId} AND trade_time >= #{from} AND trade_time < #{to}
        """)
    java.math.BigDecimal sumLegacyDailyRiskPnl(@org.apache.ibatis.annotations.Param("credentialId") Long credentialId,
        @org.apache.ibatis.annotations.Param("from") java.time.LocalDateTime from,
        @org.apache.ibatis.annotations.Param("to") java.time.LocalDateTime to);
}
