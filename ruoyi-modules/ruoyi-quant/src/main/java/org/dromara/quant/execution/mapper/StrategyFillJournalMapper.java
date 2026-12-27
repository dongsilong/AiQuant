package org.dromara.quant.execution.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.dromara.quant.execution.StrategyFillJournalRecord;

import java.time.LocalDateTime;
import java.util.List;

/** 持久化不可变交易所成交事实及其策略归属处理状态。 */
@Mapper
public interface StrategyFillJournalMapper {

    List<StrategyFillJournalRecord> selectByTradeIds(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                                                      @Param("tradeIds") java.util.Collection<Long> tradeIds);

    StrategyFillJournalRecord selectByKey(@Param("credentialId") Long credentialId, @Param("symbol") String symbol, @Param("tradeId") Long tradeId);

    /** Current/locking read for duplicate-key recovery under MySQL REPEATABLE READ. */
    StrategyFillJournalRecord selectByKeyForUpdate(@Param("credentialId") Long credentialId, @Param("symbol") String symbol, @Param("tradeId") Long tradeId);

    int insertRaw(StrategyFillJournalRecord record);

    /** Fill previously unknown fields only when all known facts still match. */
    int enrichMissingFacts(StrategyFillJournalRecord record);

    int updateStatus(@Param("id") Long id, @Param("status") String status, @Param("reason") String reason);

    List<StrategyFillJournalRecord> selectPending(@Param("credentialId") Long credentialId, @Param("limit") int limit);

    List<StrategyFillJournalRecord> selectUnresolved(@Param("credentialId") Long credentialId, @Param("symbol") String symbol, @Param("limit") int limit);

    long countUnresolved(@Param("credentialId") Long credentialId);

    long countUnresolvedBySymbol(@Param("credentialId") Long credentialId, @Param("symbol") String symbol);

    List<Long> findPendingPriorProtectionChildren(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
        @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId, @Param("positionId") Long positionId,
        @Param("cycle") String cycle, @Param("leg") String leg, @Param("side") String side,
        @Param("cycleStart") LocalDateTime cycleStart, @Param("closeOrderId") Long closeOrderId,
        @Param("closeCreatedAt") LocalDateTime closeCreatedAt, @Param("currentRoundId") Long currentRoundId,
        @Param("currentSignalAt") LocalDateTime currentSignalAt);

    StrategyFillJournalRecord findFirstUnresolvedForHedgeClose(@Param("credentialId") Long credentialId,
        @Param("symbol") String symbol, @Param("legKey") String legKey,
        @Param("cycleNotBefore") LocalDateTime cycleNotBefore, @Param("orderId") Long orderId);

    long countUnresolvedForHedgeClose(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                                     @Param("legKey") String legKey, @Param("cycleNotBefore") LocalDateTime cycleNotBefore,
                                     @Param("orderId") Long orderId);
}
