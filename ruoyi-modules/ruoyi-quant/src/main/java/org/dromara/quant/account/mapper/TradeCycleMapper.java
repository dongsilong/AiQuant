package org.dromara.quant.account.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.dromara.quant.account.domain.vo.TradeCycleFillRecord;
import org.dromara.quant.account.domain.vo.TradeCycleRecord;
import org.dromara.quant.account.domain.vo.TradeCycleSourceFill;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Database access for the durable account-wide position-cycle projection. */
@Mapper
public interface TradeCycleMapper {
    int markDirty(@Param("credentialId") Long credentialId, @Param("symbol") String symbol);

    List<Map<String, Object>> selectPendingScopes(@Param("limit") int limit);

    List<Map<String, Object>> selectScopesWithInactiveGenerations(@Param("limit") int limit);

    int deleteInactiveCycleFillsBatch(@Param("credentialId") Long credentialId,
                                      @Param("symbol") String symbol, @Param("limit") int limit);

    int deleteInactiveCyclesBatch(@Param("credentialId") Long credentialId,
                                  @Param("symbol") String symbol, @Param("limit") int limit);

    Map<String, Object> lockScope(@Param("credentialId") Long credentialId, @Param("symbol") String symbol);

    int claimProjectionBuild(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                             @Param("buildToken") String buildToken, @Param("leaseSeconds") int leaseSeconds);

    int renewProjectionBuild(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                             @Param("generation") long generation, @Param("dirtyVersion") long dirtyVersion,
                             @Param("buildToken") String buildToken, @Param("leaseSeconds") int leaseSeconds);

    int completeGenerationProjection(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                                     @Param("generation") long generation, @Param("dirtyVersion") long dirtyVersion,
                                     @Param("buildToken") String buildToken, @Param("incompleteCount") int incompleteCount,
                                     @Param("inferredCount") int inferredCount);

    int releaseProjectionBuild(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                              @Param("generation") long generation, @Param("buildToken") String buildToken,
                              @Param("reason") String reason);

    long countSourceFills(@Param("credentialId") Long credentialId, @Param("symbol") String symbol);

    Long selectFirstInconsistentOrderFillId(@Param("credentialId") Long credentialId, @Param("symbol") String symbol);

    List<TradeCycleSourceFill> selectSourceFills(@Param("credentialId") Long credentialId, @Param("symbol") String symbol);

    List<TradeCycleSourceFill> selectSourceFillsPage(@Param("credentialId") Long credentialId,
                                                     @Param("symbol") String symbol,
                                                     @Param("lastTradeTime") LocalDateTime lastTradeTime,
                                                     @Param("lastExchangeTradeId") Long lastExchangeTradeId,
                                                     @Param("lastId") Long lastId,
                                                     @Param("limit") int limit);

    int deleteCycleFills(@Param("credentialId") Long credentialId, @Param("symbol") String symbol);

    int deleteCycles(@Param("credentialId") Long credentialId, @Param("symbol") String symbol);

    int insertCycle(TradeCycleRecord cycle);

    int insertCycleFill(TradeCycleFillRecord fill);

    int upsertGenerationCycle(@Param("cycle") TradeCycleRecord cycle,
                              @Param("generation") long generation);

    int upsertGenerationCycleFill(@Param("fill") TradeCycleFillRecord fill,
                                  @Param("generation") long generation);

    int upsertGenerationCyclesBatch(@Param("cycles") List<TradeCycleRecord> cycles,
                                    @Param("generation") long generation);

    int upsertGenerationCycleFillsBatch(@Param("fills") List<TradeCycleFillRecord> fills,
                                        @Param("generation") long generation);


    int completeProjection(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                           @Param("version") long version, @Param("incompleteCount") int incompleteCount,
                           @Param("inferredCount") int inferredCount);

    int markFailed(@Param("credentialId") Long credentialId, @Param("symbol") String symbol, @Param("reason") String reason);

    long countCycles(@Param("ids") List<Long> ids, @Param("symbol") String symbol,
                     @Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    List<Map<String, Object>> selectCycles(@Param("ids") List<Long> ids, @Param("symbol") String symbol,
                                           @Param("from") LocalDateTime from, @Param("to") LocalDateTime to,
                                           @Param("sortField") String sortField, @Param("sortOrder") String sortOrder,
                                           @Param("offset") long offset, @Param("pageSize") int pageSize);

    int countIncompleteScopes(@Param("ids") List<Long> ids, @Param("symbol") String symbol);

    int countInferredCycles(@Param("ids") List<Long> ids, @Param("symbol") String symbol,
                            @Param("from") LocalDateTime from, @Param("to") LocalDateTime to);
}
