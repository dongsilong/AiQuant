package org.dromara.quant.execution.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.execution.domain.QuantExecutionRecord;

import java.time.LocalDateTime;

/**
 * 幂等执行账本：状态迁移必须使用单条条件 UPDATE，而不是先读后无条件 updateById。
 * 交易事实 RECOVERED/CONFIRMED 不允许被迟到的 timeout/失败覆盖。
 */
@Mapper
public interface QuantExecutionRecordMapper extends BaseMapperPlus<QuantExecutionRecord, QuantExecutionRecord> {

    /** Exact read for recovery decisions that require the opt-in close trigger facts. */
    QuantExecutionRecord findWithCloseTriggerFacts(@Param("credentialId") Long credentialId,
                                                    @Param("idempotencyKey") String idempotencyKey);

    /** 在调用方事务内锁定精确执行意图，供策略恢复核验使用。 */
    QuantExecutionRecord findForUpdate(@Param("credentialId") Long credentialId,
                                       @Param("idempotencyKey") String idempotencyKey);

    /** 查询指定策略实例尚未完成确认的执行意图；UNKNOWN 不得被当作失败重发。 */
    java.util.List<QuantExecutionRecord> findUnresolvedByStrategyInstance(@Param("instanceId") Long instanceId);

    /** 查询指定策略尚未完成确认的执行意图，包含 strategy_instance_id 为空的历史记录。 */
    java.util.List<QuantExecutionRecord> findUnresolvedByStrategy(@Param("strategyId") Long strategyId);

    int claimReservedOpen(@Param("id") Long id, @Param("credentialId") Long credentialId,
                          @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId,
                          @Param("symbol") String symbol, @Param("targetQuantity") java.math.BigDecimal targetQuantity,
                          @Param("idempotencyKey") String idempotencyKey, @Param("clientOrderId") String clientOrderId,
                          @Param("claimToken") String claimToken, @Param("now") LocalDateTime now,
                          @Param("claimUntil") LocalDateTime claimUntil);

    int releaseReservedOpenClaim(@Param("id") Long id, @Param("credentialId") Long credentialId,
                                 @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId,
                                 @Param("symbol") String symbol, @Param("targetQuantity") java.math.BigDecimal targetQuantity,
                                 @Param("idempotencyKey") String idempotencyKey, @Param("clientOrderId") String clientOrderId,
                                 @Param("claimToken") String claimToken, @Param("now") LocalDateTime now);

    int promoteReservedOpen(@Param("id") Long id, @Param("credentialId") Long credentialId,
                            @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId,
                            @Param("symbol") String symbol, @Param("targetQuantity") java.math.BigDecimal targetQuantity,
                            @Param("idempotencyKey") String idempotencyKey, @Param("clientOrderId") String clientOrderId,
                            @Param("claimToken") String claimToken, @Param("now") LocalDateTime now);

    int failReservedOpen(@Param("id") Long id, @Param("credentialId") Long credentialId,
                         @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId,
                         @Param("symbol") String symbol, @Param("targetQuantity") java.math.BigDecimal targetQuantity,
                         @Param("idempotencyKey") String idempotencyKey, @Param("clientOrderId") String clientOrderId,
                         @Param("claimToken") String claimToken, @Param("message") String message,
                         @Param("now") LocalDateTime now);

    int claimReservedManualClose(@Param("id") Long id, @Param("credentialId") Long credentialId, @Param("strategyId") Long strategyId,
                                 @Param("instanceId") Long instanceId, @Param("symbol") String symbol,
                                 @Param("positionId") Long positionId, @Param("positionCycleKey") String positionCycleKey,
                                 @Param("targetQuantity") java.math.BigDecimal targetQuantity,
                                 @Param("idempotencyKey") String idempotencyKey, @Param("clientOrderId") String clientOrderId,
                                 @Param("claimToken") String claimToken, @Param("now") LocalDateTime now,
                                 @Param("claimUntil") LocalDateTime claimUntil);

    int rebindUnsentLegacyStopClose(@Param("id") Long id, @Param("oldClientId") String oldClientId,
                                   @Param("newClientId") String newClientId, @Param("legKey") String legKey,
                                   @Param("now") LocalDateTime now);

    int promoteReservedManualClose(@Param("id") Long id, @Param("credentialId") Long credentialId, @Param("strategyId") Long strategyId,
                                   @Param("instanceId") Long instanceId, @Param("symbol") String symbol,
                                   @Param("positionId") Long positionId, @Param("positionCycleKey") String positionCycleKey,
                                   @Param("targetQuantity") java.math.BigDecimal targetQuantity,
                                   @Param("idempotencyKey") String idempotencyKey, @Param("clientOrderId") String clientOrderId,
                                   @Param("claimToken") String claimToken, @Param("now") LocalDateTime now);

    /** Release the exact unsent, still-owned claim, not the reservation. */
    Long countProvenUnsentClose(@Param("record") QuantExecutionRecord record, @Param("claimToken") String claimToken,
        @Param("now") LocalDateTime now);

    int releaseReservedManualCloseClaim(@Param("id") Long id, @Param("credentialId") Long credentialId,
                                @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId,
                                @Param("symbol") String symbol, @Param("positionId") Long positionId,
                                @Param("positionCycleKey") String positionCycleKey,
                                @Param("targetQuantity") java.math.BigDecimal targetQuantity,
                                @Param("idempotencyKey") String idempotencyKey, @Param("clientOrderId") String clientOrderId,
                                @Param("claimToken") String claimToken,
                                @Param("now") LocalDateTime now);

    /** 仅在副作用边界之前，原子终止未派发且仍由当前领取者持有的 RESERVED 命令。 */
    int failReservedManualClose(@Param("id") Long id, @Param("credentialId") Long credentialId,
                                @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId,
                                @Param("symbol") String symbol, @Param("positionId") Long positionId,
                                @Param("positionCycleKey") String positionCycleKey,
                                @Param("targetQuantity") java.math.BigDecimal targetQuantity,
                                @Param("idempotencyKey") String idempotencyKey, @Param("clientOrderId") String clientOrderId,
                                @Param("claimToken") String claimToken, @Param("message") String message,
                                @Param("now") LocalDateTime now);

    /** 仅在保护子单已核实成交且 RESERVED 领取租约未生效或已过期时，终止未发送的平仓预留。 */
    int failReservedManualCloseAfterProtectionFill(@Param("id") Long id, @Param("credentialId") Long credentialId,
                                @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId,
                                @Param("symbol") String symbol, @Param("positionId") Long positionId,
                                @Param("positionCycleKey") String positionCycleKey,
                                @Param("targetQuantity") java.math.BigDecimal targetQuantity,
                                @Param("idempotencyKey") String idempotencyKey, @Param("clientOrderId") String clientOrderId,
                                @Param("message") String message, @Param("now") LocalDateTime now);

    int markPaperCloseAccepted(@Param("id") Long id, @Param("credentialId") Long credentialId,
                               @Param("idempotencyKey") String idempotencyKey, @Param("positionId") Long positionId,
                               @Param("targetQuantity") java.math.BigDecimal targetQuantity, @Param("closePrice") java.math.BigDecimal closePrice,
                               @Param("now") LocalDateTime now);

    int markAccepted(@Param("id") Long id, @Param("orderId") Long orderId, @Param("exchangeStatus") String exchangeStatus, @Param("now") LocalDateTime now);

    int markFailedBeforeSend(@Param("id") Long id, @Param("message") String message, @Param("now") LocalDateTime now);

    int markUnknownIfUnresolved(@Param("id") Long id, @Param("message") String message, @Param("now") LocalDateTime now);

    int markRecoveredAfterFact(@Param("id") Long id, @Param("orderId") Long orderId, @Param("exchangeStatus") String exchangeStatus, @Param("now") LocalDateTime now);

    int recordVerifiedAbsence(@Param("id") Long id, @Param("credentialId") Long credentialId,
                              @Param("symbol") String symbol, @Param("key") String key,
                              @Param("clientOrderId") String clientOrderId,
                              @Param("message") String message, @Param("now") LocalDateTime now);

    int recordVerifiedCloseAbsence(@Param("id") Long id, @Param("credentialId") Long credentialId,
                                   @Param("strategyInstanceId") Long strategyInstanceId, @Param("symbol") String symbol,
                                   @Param("key") String key, @Param("clientOrderId") String clientOrderId,
                                   @Param("message") String message, @Param("now") LocalDateTime now);

    int markCloseNotExecutedAfterVerifiedAbsence(@Param("id") Long id, @Param("credentialId") Long credentialId,
                                                 @Param("strategyInstanceId") Long strategyInstanceId, @Param("symbol") String symbol,
                                                 @Param("key") String key, @Param("clientOrderId") String clientOrderId,
                                                 @Param("message") String message, @Param("now") LocalDateTime now);

    int markNotExecutedAfterVerifiedAbsence(@Param("id") Long id, @Param("credentialId") Long credentialId,
                                            @Param("symbol") String symbol, @Param("key") String key,
                                            @Param("clientOrderId") String clientOrderId,
                                            @Param("message") String message, @Param("now") LocalDateTime now);

    /** 查询尚未领取或领取租约已过期的策略人工平仓预留命令。 */
    java.util.List<QuantExecutionRecord> findReservedManualCloses(@Param("instanceIds") java.util.List<Long> instanceIds, @Param("now") LocalDateTime now, @Param("limit") int limit);

    /**
     * A CANCEL may race with a fill. Annotate only the exact recovered exchange fact;
     * never update a stale entity with updateById after another recovery worker ran.
     */

    int annotateRecoveredCancelFill(@Param("id") Long id, @Param("orderId") Long orderId, @Param("exchangeStatus") String exchangeStatus, @Param("message") String message,
                                    @Param("now") LocalDateTime now);

    /**
     * Crash-recovery gap: the execution record may already be RECOVERED while
     * its durable account-symbol dispatch guard remains held. This query only
     * selects exact matching active tickets, NOT all historical recovered orders.
     */
    java.util.List<QuantExecutionRecord> strandedRecoveredDispatches();

    /** UNKNOWN TESTNET OPEN only: both immutable intents and complete order ledger already agree. */
    java.util.List<QuantExecutionRecord> strandedRecoveredTestnetOpenTickets();

    /** Refresh the terminal venue proof, then recheck the same persisted facts atomically. */
    int recoverUnknownTestnetOpenTicket(@Param("record") QuantExecutionRecord record,
        @Param("runtimeVersion") Long runtimeVersion, @Param("side") String side,
        @Param("positionSide") String positionSide, @Param("orderType") String orderType,
        @Param("quantity") java.math.BigDecimal quantity, @Param("averagePrice") java.math.BigDecimal averagePrice);

    /** UNKNOWN TESTNET CLOSE only: fully attributed, exact-cycle market close. */
    java.util.List<QuantExecutionRecord> strandedRecoveredTestnetCloseTickets();

    /** The fresh FILLED venue window also bounds the journal-conflict check. */
    int recoverUnknownTestnetCloseTicket(@Param("record") QuantExecutionRecord record,
        @Param("runtimeVersion") Long runtimeVersion, @Param("side") String side,
        @Param("positionSide") String positionSide, @Param("quantity") java.math.BigDecimal quantity,
        @Param("averagePrice") java.math.BigDecimal averagePrice, @Param("exchangeCreatedAt") LocalDateTime exchangeCreatedAt,
        @Param("exchangeUpdatedAt") LocalDateTime exchangeUpdatedAt);



    /** Exact completed OPEN absence proof with a still-held dispatch ticket. */
    java.util.List<QuantExecutionRecord> strandedVerifiedOpenAbsences(@Param("reason") String reason);

    int recordRecoveryAttempt(@Param("id") Long id, @Param("now") LocalDateTime now);

    int claimPaperCloseRecovery(@Param("id") Long id, @Param("now") LocalDateTime now,
                                @Param("staleBefore") LocalDateTime staleBefore);
}
