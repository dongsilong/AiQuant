package org.dromara.quant.execution.mapper;

import org.apache.ibatis.annotations.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 读写成交归属及策略持仓投影，并以事务约束防止重复分配。
 */
@Mapper
public interface StrategyFillAllocationMapper {

    Map<String, Object> getAllocation(@Param("credentialId") Long credentialId, @Param("symbol") String symbol, @Param("tradeId") Long tradeId);
    @Select("""
        SELECT strategy_id,strategy_instance_id,position_side,fill_role,exchange_side,client_order_id
        FROM quant_strategy_order_intent
        WHERE credential_id=#{credentialId} AND symbol=#{symbol}
          AND exchange_order_id=#{orderId}
        """)
    Map<String, Object> verifiedIntent(@Param("credentialId") Long credentialId, @Param("symbol") String symbol, @Param("orderId") Long orderId);


    int insertAllocation(@Param("credentialId") Long credentialId, @Param("symbol") String symbol, @Param("tradeId") Long tradeId, @Param("orderId") Long orderId, @Param(
        "strategyId") Long strategyId, @Param("instanceId") Long instanceId, @Param("side") String side, @Param("quantity") BigDecimal quantity, @Param("price") BigDecimal price
        , @Param("fee") BigDecimal fee, @Param("feeAsset") String feeAsset, @Param("pnl") BigDecimal pnl, @Param("tradeTime") LocalDateTime tradeTime);

    /**
     * AUDIT ONLY: lifetime executed BUY/SELL quantities are not signed open position
     * quantity. Net open interest cannot be inferred from a one-way BOTH account
     * without immutable open/close role and position-cycle attribution.
     */

    Map<String, Object> summarizeVerifiedFills(@Param("credentialId") Long credentialId, @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId, @Param(
        "symbol") String symbol);

    List<Map<String, Object>> summarizeFeesByAsset(@Param("credentialId") Long credentialId, @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId, @Param(
        "symbol") String symbol);

    /** First-page upper identity for a repeatable bounded audit traversal. */
    Map<String, Object> selectAuditUpperBound(@Param("credentialId") Long credentialId, @Param("symbol") String symbol);

    /** READ ONLY: compare grouped exchange facts and immutable attribution by stable identity cursor. */
    List<Map<String, Object>> reconcileLedgersPage(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                                                    @Param("cursorSymbol") String cursorSymbol, @Param("cursorTradeId") Long cursorTradeId,
                                                    @Param("snapshotSymbol") String snapshotSymbol, @Param("snapshotTradeId") Long snapshotTradeId,
                                                    @Param("limitPlusOne") int limitPlusOne);

    /** Number of optional projection tables currently installed (0..3). */
    int countPositionProjectionTables();

    /** Count missing raw/projection identities and inconsistent instance projection cursors. */
    int countUnprojectedStrategyFills(@Param("instanceId") Long instanceId);

    String selectFillProjectionStatus(@Param("instanceId") Long instanceId);

    int blockStaleProjection(@Param("instanceId") Long instanceId);

    /** Mark a repairable missing-fill projection for automatic full-history replay. */
    int markProjectionReplayPending(@Param("instanceId") Long instanceId);

    /** Fixed upper bound including optional position projection identities. */
    Map<String, Object> selectProjectionAuditUpperBound(@Param("credentialId") Long credentialId, @Param("symbol") String symbol);

    /** Read-only identity and immutable-cycle cross-check across all four ledgers. */
    List<Map<String, Object>> reconcilePositionProjectionPage(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                                                               @Param("cursorSymbol") String cursorSymbol, @Param("cursorTradeId") Long cursorTradeId,
                                                               @Param("snapshotSymbol") String snapshotSymbol, @Param("snapshotTradeId") Long snapshotTradeId,
                                                               @Param("limitPlusOne") int limitPlusOne);

    /** Ordered immutable events for replaying one current inventory cycle; audit only. */
    @Select("""
        SELECT exchange_trade_id,trade_time,fill_role,position_side,exchange_side,quantity,fill_price,
               commission,commission_asset,realized_pnl
        FROM quant_strategy_position_fill_event
        WHERE credential_id=#{credentialId} AND symbol=#{symbol}
          AND strategy_instance_id=#{instanceId} AND position_side=#{positionSide}
          AND cycle_id=#{cycleId}
        ORDER BY trade_time ASC,exchange_trade_id ASC
        """)
    List<Map<String, Object>> selectInventoryCycleFillEvents(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                                                              @Param("instanceId") Long instanceId, @Param("positionSide") String positionSide,
                                                              @Param("cycleId") Long cycleId);

    /** Snapshot-bounded projection coverage; projection is optional and absence is not an error. */
    Map<String, Object> summarizePositionProjectionCoverage(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                                                            @Param("snapshotSymbol") String snapshotSymbol, @Param("snapshotTradeId") Long snapshotTradeId);

    /** Snapshot-bounded identity counts and duplicate/missing coverage; independent of the current page. */
    Map<String, Object> summarizeLedgerCoverage(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                                                @Param("snapshotSymbol") String snapshotSymbol, @Param("snapshotTradeId") Long snapshotTradeId);

}
