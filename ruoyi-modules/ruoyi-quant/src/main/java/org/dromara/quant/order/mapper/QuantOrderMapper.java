package org.dromara.quant.order.mapper;

import org.apache.ibatis.annotations.Param;
import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.order.domain.QuantOrder;

/**
 * QuantOrderMapper，负责对应实体的 MyBatis-Plus 持久化操作。
 */
public interface QuantOrderMapper extends BaseMapperPlus<QuantOrder, QuantOrder> {

    /** Lock one exact exchange order fact inside the caller transaction. */
    QuantOrder findByExchangeOrderForUpdate(@Param("credentialId") Long credentialId,
                                            @Param("symbol") String symbol,
                                            @Param("exchangeOrderId") Long exchangeOrderId);

    /** 已归属到同腿、同持仓周期的精确本地减仓成交，时间来自交易所原始流水。 */
    java.math.BigDecimal sumVerifiedLocalCloseBetween(@Param("parent") org.dromara.quant.protection.domain.QuantProtectionOrder parent,
        @Param("side") String side, @Param("createdAt") java.time.LocalDateTime createdAt,
        @Param("triggerAt") java.time.LocalDateTime triggerAt);

    /** Verify exact FILLED MARKET quantity against the executable grid for a locked close order. */
    boolean hasVerifiedCloseStepRounding(@Param("orderId") Long orderId, @Param("executionId") Long executionId);

    /** Read-only comparison of order fill quantities with the exact credential/symbol history coverage interval. */
    java.util.Map<String, Object> auditExecutedFillCoverage(@Param("credentialId") Long credentialId);

    /** Distinct symbols already known to this credential, including symbols whose positions are now closed. */
    java.util.List<String> selectHistoricalSymbolsByCredential(@Param("credentialId") Long credentialId);

    /** Read-only comparison of persisted cumulative order fills against account trade rows. */
    java.util.Map<String, Object> auditExecutedFillQuantities(@Param("credentialId") Long credentialId);

    int claimPostFillBalanceSnapshot(@Param("id") Long id, @Param("requestedAt") java.time.LocalDateTime requestedAt, @Param("fillTime") java.time.LocalDateTime fillTime);

    int savePostFillBalanceSnapshot(@Param("id") Long id, @Param("balance") java.math.BigDecimal balance, @Param("observedAt") java.time.LocalDateTime observedAt);

    /**
     * A late WS/REST snapshot may not decrease cumulative fills, roll back a terminal
     * state, overwrite another strategy's ownership, or change the exchange order ID.
     * All guards must live in the SQL UPDATE to remain safe across app nodes.
     */

    int mergeExchangeFactIfMonotonic(@Param("fact") QuantOrder fact);
}
