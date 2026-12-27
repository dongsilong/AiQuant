package org.dromara.quant.execution.mapper;

import org.apache.ibatis.annotations.*;
import org.dromara.quant.execution.spi.VerifiedNativeCloseAllocations.Scope;
import org.dromara.quant.order.domain.QuantOrder;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 读写成交归属及策略持仓投影，并以事务约束防止重复分配。
 */
@Mapper
public interface StrategyFillAllocationMapper {

    List<QuantOrder> findFullNativeCloseForReplay(@Param("s") Scope scope);

    /** Read-only proof that a full native hard stop has already been completely allocated. */
    List<QuantOrder> findFullyAllocatedNativeCloseForRecovery(@Param("s") Scope scope);

    /** Exact first-profit plus terminal native stop/step, with all original cycle fills attributed. */
    List<QuantOrder> findFullyAllocatedNativeSplitCloseForRecovery(@Param("s") Scope scope);

    List<Map<String, Object>> getAllocations(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                                             @Param("tradeIds") java.util.Collection<Long> tradeIds);

    Map<String, Object> getAllocation(@Param("credentialId") Long credentialId, @Param("symbol") String symbol, @Param("tradeId") Long tradeId);

    /** Current/locking read for duplicate-key recovery under MySQL REPEATABLE READ. */
    Map<String, Object> getAllocationForUpdate(@Param("credentialId") Long credentialId, @Param("symbol") String symbol, @Param("tradeId") Long tradeId);

    /** Read-only account-level cross-ledger integrity counts; does not classify unknown fills as external. */
    Map<String, Object> auditAccountFillLedger(@Param("credentialId") Long credentialId);

    List<Map<String, Object>> findAllocationsByOrder(@Param("credentialId") Long credentialId,
                                                       @Param("symbol") String symbol,
                                                       @Param("orderId") Long orderId);

    int insertAllocation(@Param("credentialId") Long credentialId, @Param("symbol") String symbol, @Param("tradeId") Long tradeId, @Param("orderId") Long orderId, @Param(
        "strategyId") Long strategyId, @Param("instanceId") Long instanceId, @Param("side") String side, @Param("positionSide") String positionSide, @Param("fillRole") String fillRole,
        @Param("positionCycleKey") String positionCycleKey, @Param("quantity") BigDecimal quantity, @Param("price") BigDecimal price
        , @Param("fee") BigDecimal fee, @Param("feeAsset") String feeAsset, @Param("pnl") BigDecimal pnl, @Param("tradeTime") LocalDateTime tradeTime);

    /**
     * AUDIT ONLY: lifetime executed BUY/SELL quantities are not signed open position
     * quantity. Net open interest cannot be inferred from a one-way BOTH account
     * without immutable open/close role and position-cycle attribution.
     */

    Map<String, Object> summarizeVerifiedFills(@Param("credentialId") Long credentialId, @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId, @Param(
        "symbol") String symbol);

    /** Count hedge allocations whose direction or cycle identity is missing/invalid for this strategy instance and symbol. */
    long countUnattributedHedgeFills(@Param("credentialId") Long credentialId,
        @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId, @Param("symbol") String symbol);

    /** Aggregate immutable fills for one exact hedge position cycle; invalid role facts remain visible to the caller. */
    Map<String, Object> summarizeHedgePositionCycleFills(@Param("credentialId") Long credentialId,
        @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId, @Param("symbol") String symbol,
        @Param("positionSide") String positionSide, @Param("positionCycleKey") String positionCycleKey);

    /** Exact full protection child allocated strictly after the last trade of the specified local close. */
    BigDecimal findOrderedFullProtectionQuantity(@Param("credentialId") Long credentialId,
        @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId, @Param("symbol") String symbol,
        @Param("positionSide") String positionSide, @Param("positionCycleKey") String positionCycleKey,
        @Param("positionId") Long positionId, @Param("exchangeSide") String exchangeSide,
        @Param("localOrderId") Long localOrderId, @Param("localExecuted") BigDecimal localExecuted);

    List<Map<String, Object>> summarizeFeesByAsset(@Param("credentialId") Long credentialId, @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId, @Param(
        "symbol") String symbol);

}
