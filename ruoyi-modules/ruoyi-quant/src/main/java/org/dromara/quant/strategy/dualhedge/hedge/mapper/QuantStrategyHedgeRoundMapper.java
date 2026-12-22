package org.dromara.quant.strategy.dualhedge.hedge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;

import java.time.LocalDateTime;

/**
 * 双向策略开仓轮次持久化 Mapper。
 */
@Mapper
public interface QuantStrategyHedgeRoundMapper extends BaseMapper<QuantStrategyHedgeRound> {
    /** The stream can only select a verification candidate, not establish fill ownership. */
    record ProtectionWakeTarget(Long instanceId, Long roundId, Long positionId, String cycleKey) { }
    java.util.List<ProtectionWakeTarget> findProtectionWakeCandidates(@Param("credentialId") Long credentialId,
        @Param("symbol") String symbol, @Param("leg") String leg, @Param("filledAt") LocalDateTime filledAt);

    /** 在调用方事务内锁定指定轮次，供双腿平仓结算协调使用。 */
    QuantStrategyHedgeRound findByIdForUpdate(@Param("roundId") Long roundId);

    /**
     * 在任何一条腿派单前，以单条 CAS 同时持久化轮次和两腿的派发状态。
     * 只有两腿执行身份完整、彼此独立且均未派发时才允许推进。
     */
    int beginOpeningDispatch(@Param("id") Long id, @Param("expectedVersion") Integer expectedVersion,
                             @Param("updatedAt") LocalDateTime updatedAt);

    /** 按执行幂等身份锁定所属轮次；调用方必须在事务内进一步核验完整身份。 */
    java.util.List<QuantStrategyHedgeRound> findByExecutionIdentityForUpdate(
        @Param("credentialId") Long credentialId, @Param("idempotencyKey") String idempotencyKey);

    /** 查询指定实例、交易对尚未结束的唯一轮次；匹配数据库活动范围唯一键。 */
    QuantStrategyHedgeRound findActiveByScope(@Param("instanceId") Long instanceId, @Param("symbol") String symbol);

    /** 查询指定实例尚未结束的轮次；只读，不推进轮次或订单状态。 */
    java.util.List<QuantStrategyHedgeRound> findUnfinishedByInstance(@Param("instanceId") Long instanceId);

    /** 查询仍有未完成双腿轮次的实例；供Runtime进程重启后重新发现持仓管理责任。 */
    java.util.Set<Long> findUnresolvedInstanceIds();

    /** 统计指定策略仍需恢复的非终态轮次，不依赖实例表记录。 */
    long countUnresolvedByStrategy(@Param("strategyId") Long strategyId);

    /** 仅终止尚未派发且不存在订单或持仓身份的过期入场信号。 */
    int abortSignalReady(@Param("id") Long id, @Param("expectedVersion") Integer expectedVersion,
                         @Param("updatedAt") LocalDateTime updatedAt);

    /** 只有双腿均确定未发送且没有交易所订单/持仓时才允许结束失败轮次。 */
    int abortFailedOpening(@Param("id") Long id, @Param("expectedVersion") Integer expectedVersion,
                           @Param("updatedAt") LocalDateTime updatedAt);

    int abortExpiredSignalReady(@Param("id") Long id, @Param("cutoffUtc") LocalDateTime cutoffUtc,
            @Param("observedUtc") LocalDateTime observedUtc, @Param("updatedAt") LocalDateTime updatedAt);

    int stampExpiredUnsentPair(@Param("r") QuantStrategyHedgeRound round, @Param("reason") String reason,
            @Param("observedUtc") LocalDateTime observedUtc);

    boolean verifiesUnsentExpiry(@Param("r") QuantStrategyHedgeRound round, @Param("reason") String reason);

    int attachLongExecutionOrder(@Param("id") Long id, @Param("orderId") Long orderId,
                                 @Param("idempotencyKey") String idempotencyKey,
                                 @Param("clientOrderId") String clientOrderId,
                                 @Param("expectedVersion") Integer expectedVersion,
                                 @Param("updatedAt") LocalDateTime updatedAt);

    int attachShortExecutionOrder(@Param("id") Long id, @Param("orderId") Long orderId,
                                  @Param("idempotencyKey") String idempotencyKey,
                                  @Param("clientOrderId") String clientOrderId,
                                  @Param("expectedVersion") Integer expectedVersion,
                                  @Param("updatedAt") LocalDateTime updatedAt);


    int attachLongPosition(@Param("id") Long id, @Param("positionId") Long positionId,
                           @Param("orderId") Long orderId, @Param("expectedVersion") Integer expectedVersion,
                           @Param("updatedAt") LocalDateTime updatedAt);

    int attachShortPosition(@Param("id") Long id, @Param("positionId") Long positionId,
                            @Param("orderId") Long orderId, @Param("expectedVersion") Integer expectedVersion,
                            @Param("updatedAt") LocalDateTime updatedAt);

    /** 仅供已核实的交易所恢复事实将待确认的 LONG 腿推进为 OPEN。 */
    int recoverLongLegOpen(@Param("id") Long id, @Param("orderId") Long orderId,
                           @Param("expectedVersion") Integer expectedVersion,
                           @Param("updatedAt") LocalDateTime updatedAt);

    /** 仅供已核实的交易所恢复事实将待确认的 SHORT 腿推进为 OPEN。 */
    int recoverShortLegOpen(@Param("id") Long id, @Param("orderId") Long orderId,
                            @Param("expectedVersion") Integer expectedVersion,
                            @Param("updatedAt") LocalDateTime updatedAt);

    QuantStrategyHedgeRound selectByHedgeRoundKey(@Param("hedgeRoundKey") String hedgeRoundKey);

    QuantStrategyHedgeRound selectByHedgeRoundKeyForUpdate(@Param("hedgeRoundKey") String hedgeRoundKey);

    QuantStrategyHedgeRound findActiveByScopeForUpdate(@Param("instanceId") Long instanceId, @Param("symbol") String symbol);


    int transitionStatus(@Param("id") Long id, @Param("expectedStatus") String expectedStatus,
                         @Param("newStatus") String newStatus, @Param("expectedVersion") Integer expectedVersion,
                         @Param("updatedAt") LocalDateTime updatedAt);

    /** 将已确认持仓的 LONG 腿原子推进为 CLOSING，并把轮次置为 CLOSING。 */
    int beginLongLegClose(@Param("id") Long id, @Param("positionId") Long positionId,
                          @Param("expectedVersion") Integer expectedVersion, @Param("updatedAt") LocalDateTime updatedAt);

    /** 将已确认持仓的 SHORT 腿原子推进为 CLOSING，并把轮次置为 CLOSING。 */
    int beginShortLegClose(@Param("id") Long id, @Param("positionId") Long positionId,
                           @Param("expectedVersion") Integer expectedVersion, @Param("updatedAt") LocalDateTime updatedAt);

    /** 保护子订单成交已核实后，同步指定腿的 OPEN/CLOSED 状态，不依赖本地 MARKET CLOSE 执行记录。 */
    int reconcileProtectionTriggeredLeg(@Param("id") Long id, @Param("legKey") String legKey,
                                        @Param("positionId") Long positionId, @Param("legStatus") String legStatus,
                                        @Param("expectedVersion") Integer expectedVersion,
                                        @Param("updatedAt") LocalDateTime updatedAt);

    /** 账户快照及原始开仓身份已核实为空仓后，关联历史持仓ID并关闭指定腿。 */
    int reconcileFlatPositionLeg(@Param("id") Long id, @Param("legKey") String legKey,
                                 @Param("positionId") Long positionId, @Param("orderId") Long orderId,
                                 @Param("idempotencyKey") String idempotencyKey,
                                 @Param("clientOrderId") String clientOrderId,
                                 @Param("expectedVersion") Integer expectedVersion,
                                 @Param("updatedAt") LocalDateTime updatedAt);

    /** 仅在精确平仓执行和成交已核实后，推进 LONG 腿；剩余数量大于零时回到 OPEN。 */
    int settleLongLegClose(@Param("id") Long id, @Param("positionId") Long positionId,
                           @Param("legStatus") String legStatus, @Param("expectedVersion") Integer expectedVersion,
                           @Param("updatedAt") LocalDateTime updatedAt);

    /** 仅在精确平仓执行和成交已核实后，推进 SHORT 腿；剩余数量大于零时回到 OPEN。 */
    int settleShortLegClose(@Param("id") Long id, @Param("positionId") Long positionId,
                            @Param("legStatus") String legStatus, @Param("expectedVersion") Integer expectedVersion,
                            @Param("updatedAt") LocalDateTime updatedAt);

    int updateLongLegStatus(@Param("id") Long id, @Param("legStatus") String legStatus,
                            @Param("expectedVersion") Integer expectedVersion, @Param("updatedAt") LocalDateTime updatedAt);

    int updateShortLegStatus(@Param("id") Long id, @Param("legStatus") String legStatus,
                             @Param("expectedVersion") Integer expectedVersion, @Param("updatedAt") LocalDateTime updatedAt);

    boolean exactZeroFillProof(@Param("r") QuantStrategyHedgeRound round, @Param("leg") String leg,
            @Param("key") String key, @Param("cycle") String cycle, @Param("verifiedAbsent") boolean verifiedAbsent,
            @Param("neverDispatched") boolean neverDispatched);

    int projectFailedOpenLeg(@Param("id") Long id, @Param("version") Integer version, @Param("leg") String leg,
            @Param("updatedAt") LocalDateTime updatedAt);

    boolean exactSettledCycle(@Param("r") QuantStrategyHedgeRound round, @Param("leg") String leg,
            @Param("orderId") Long orderId, @Param("posId") Long positionId, @Param("key") String key);

    int finishVerifiedTerminal(@Param("r") QuantStrategyHedgeRound round, @Param("target") String target, @Param("updatedAt") LocalDateTime updatedAt);
}
