package org.dromara.quant.strategy.dualhedge.hedge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;

import java.time.LocalDateTime;

/**
 * 双向策略开仓轮次持久化 Mapper。
 */
@Mapper
public interface QuantStrategyHedgeRoundMapper extends BaseMapper<QuantStrategyHedgeRound> {
    /** 在调用方事务内锁定指定轮次，供双腿平仓结算协调使用。 */
    @Select("""
        SELECT * FROM quant_strategy_hedge_round
        WHERE id = #{roundId}
        FOR UPDATE
        """)
    QuantStrategyHedgeRound findByIdForUpdate(@Param("roundId") Long roundId);

    /**
     * 在任何一条腿派单前，以单条 CAS 同时持久化轮次和两腿的派发状态。
     * 只有两腿执行身份完整、彼此独立且均未派发时才允许推进。
     */
    @Update("""
        UPDATE quant_strategy_hedge_round
        SET status = 'OPENING',
            long_leg_status = 'DISPATCHING',
            short_leg_status = 'DISPATCHING',
            version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND version = #{expectedVersion}
          AND status = 'SIGNAL_READY'
          AND long_leg_status = 'NOT_STARTED'
          AND short_leg_status = 'NOT_STARTED'
          AND long_idempotency_key IS NOT NULL AND TRIM(long_idempotency_key) <> ''
          AND short_idempotency_key IS NOT NULL AND TRIM(short_idempotency_key) <> ''
          AND long_idempotency_key <> short_idempotency_key
          AND long_client_order_id IS NOT NULL AND TRIM(long_client_order_id) <> ''
          AND short_client_order_id IS NOT NULL AND TRIM(short_client_order_id) <> ''
          AND long_client_order_id <> short_client_order_id
          AND long_order_id IS NULL AND short_order_id IS NULL
          AND long_position_id IS NULL AND short_position_id IS NULL
        """)
    int beginOpeningDispatch(@Param("id") Long id, @Param("expectedVersion") Integer expectedVersion,
                             @Param("updatedAt") LocalDateTime updatedAt);

    /** 按执行幂等身份锁定所属轮次；调用方必须在事务内进一步核验完整身份。 */
    @Select("""
        SELECT * FROM quant_strategy_hedge_round
        WHERE credential_id = #{credentialId}
          AND (long_idempotency_key = #{idempotencyKey}
               OR short_idempotency_key = #{idempotencyKey})
        ORDER BY id
        FOR UPDATE
        """)
    java.util.List<QuantStrategyHedgeRound> findByExecutionIdentityForUpdate(
        @Param("credentialId") Long credentialId, @Param("idempotencyKey") String idempotencyKey);

    /** 查询指定实例尚未结束的轮次；只读，不推进轮次或订单状态。 */
    @Select("""
        SELECT * FROM quant_strategy_hedge_round
        WHERE instance_id = #{instanceId}
          AND status IN ('SIGNAL_READY', 'OPENING', 'DEGRADED', 'OPEN', 'CLOSING')
        ORDER BY created_at ASC, id ASC
        """)
    java.util.List<QuantStrategyHedgeRound> findUnfinishedByInstance(@Param("instanceId") Long instanceId);

    /** 查询仍有未完成双腿轮次的实例；供Runtime进程重启后重新发现持仓管理责任。 */
    @Select("""
        SELECT DISTINCT instance_id FROM quant_strategy_hedge_round
        WHERE status IN ('SIGNAL_READY', 'OPENING', 'DEGRADED', 'OPEN', 'CLOSING')
          AND instance_id IS NOT NULL
        """)
    java.util.Set<Long> findUnresolvedInstanceIds();

    /** 只有双腿均确定未发送且没有交易所订单/持仓时才允许结束失败轮次。 */
    @Update("""
        UPDATE quant_strategy_hedge_round
        SET status='ABORTED', version=version+1, updated_at=#{updatedAt}
        WHERE id=#{id} AND version=#{expectedVersion}
          AND status='DEGRADED'
          AND long_leg_status='FAILED' AND short_leg_status='FAILED'
          AND long_order_id IS NULL AND short_order_id IS NULL
          AND long_position_id IS NULL AND short_position_id IS NULL
        """)
    int abortFailedOpening(@Param("id") Long id, @Param("expectedVersion") Integer expectedVersion,
                           @Param("updatedAt") LocalDateTime updatedAt);

    @Update("""
        UPDATE quant_strategy_hedge_round
        SET long_order_id = #{orderId}, version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND version = #{expectedVersion}
          AND long_idempotency_key = #{idempotencyKey}
          AND long_client_order_id = #{clientOrderId}
          AND long_order_id IS NULL
          AND long_leg_status IN ('DISPATCHING', 'ACCEPTED', 'PARTIALLY_FILLED', 'OPEN', 'UNKNOWN')
        """)
    int attachLongExecutionOrder(@Param("id") Long id, @Param("orderId") Long orderId,
                                 @Param("idempotencyKey") String idempotencyKey,
                                 @Param("clientOrderId") String clientOrderId,
                                 @Param("expectedVersion") Integer expectedVersion,
                                 @Param("updatedAt") LocalDateTime updatedAt);

    @Update("""
        UPDATE quant_strategy_hedge_round
        SET short_order_id = #{orderId}, version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND version = #{expectedVersion}
          AND short_idempotency_key = #{idempotencyKey}
          AND short_client_order_id = #{clientOrderId}
          AND short_order_id IS NULL
          AND short_leg_status IN ('DISPATCHING', 'ACCEPTED', 'PARTIALLY_FILLED', 'OPEN', 'UNKNOWN')
        """)
    int attachShortExecutionOrder(@Param("id") Long id, @Param("orderId") Long orderId,
                                  @Param("idempotencyKey") String idempotencyKey,
                                  @Param("clientOrderId") String clientOrderId,
                                  @Param("expectedVersion") Integer expectedVersion,
                                  @Param("updatedAt") LocalDateTime updatedAt);


    @Update("""
        UPDATE quant_strategy_hedge_round
        SET long_position_id = #{positionId}, version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND version = #{expectedVersion}
          AND long_order_id = #{orderId} AND long_leg_status = 'OPEN'
          AND long_position_id IS NULL
        """)
    int attachLongPosition(@Param("id") Long id, @Param("positionId") Long positionId,
                           @Param("orderId") Long orderId, @Param("expectedVersion") Integer expectedVersion,
                           @Param("updatedAt") LocalDateTime updatedAt);

    @Update("""
        UPDATE quant_strategy_hedge_round
        SET short_position_id = #{positionId}, version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND version = #{expectedVersion}
          AND short_order_id = #{orderId} AND short_leg_status = 'OPEN'
          AND short_position_id IS NULL
        """)
    int attachShortPosition(@Param("id") Long id, @Param("positionId") Long positionId,
                            @Param("orderId") Long orderId, @Param("expectedVersion") Integer expectedVersion,
                            @Param("updatedAt") LocalDateTime updatedAt);

    /** 仅供已核实的交易所恢复事实将 UNKNOWN LONG 腿推进为 OPEN。 */
    @Update("""
        UPDATE quant_strategy_hedge_round
        SET long_leg_status = 'OPEN',
            status = 'DEGRADED',
            version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND version = #{expectedVersion}
          AND status IN ('OPENING', 'DEGRADED')
          AND long_leg_status = 'UNKNOWN'
          AND long_order_id = #{orderId}
        """)
    int recoverLongLegOpen(@Param("id") Long id, @Param("orderId") Long orderId,
                           @Param("expectedVersion") Integer expectedVersion,
                           @Param("updatedAt") LocalDateTime updatedAt);

    /** 仅供已核实的交易所恢复事实将 UNKNOWN SHORT 腿推进为 OPEN。 */
    @Update("""
        UPDATE quant_strategy_hedge_round
        SET short_leg_status = 'OPEN',
            status = 'DEGRADED',
            version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND version = #{expectedVersion}
          AND status IN ('OPENING', 'DEGRADED')
          AND short_leg_status = 'UNKNOWN'
          AND short_order_id = #{orderId}
        """)
    int recoverShortLegOpen(@Param("id") Long id, @Param("orderId") Long orderId,
                            @Param("expectedVersion") Integer expectedVersion,
                            @Param("updatedAt") LocalDateTime updatedAt);

    @Select("""
        SELECT * FROM quant_strategy_hedge_round WHERE hedge_round_key = #{hedgeRoundKey}
        """)
    QuantStrategyHedgeRound selectByHedgeRoundKey(@Param("hedgeRoundKey") String hedgeRoundKey);


    @Update("""
        UPDATE quant_strategy_hedge_round
        SET status = #{newStatus}, version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND status = #{expectedStatus} AND version = #{expectedVersion}
        """)
    int transitionStatus(@Param("id") Long id, @Param("expectedStatus") String expectedStatus,
                         @Param("newStatus") String newStatus, @Param("expectedVersion") Integer expectedVersion,
                         @Param("updatedAt") LocalDateTime updatedAt);

    /** 将已确认持仓的 LONG 腿原子推进为 CLOSING，并把轮次置为 CLOSING。 */
    @Update("""
        UPDATE quant_strategy_hedge_round
        SET long_leg_status = 'CLOSING', status = 'CLOSING',
            version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND version = #{expectedVersion}
          AND status IN ('OPEN', 'CLOSING', 'DEGRADED')
          AND long_leg_status = 'OPEN' AND long_position_id = #{positionId}
        """)
    int beginLongLegClose(@Param("id") Long id, @Param("positionId") Long positionId,
                          @Param("expectedVersion") Integer expectedVersion, @Param("updatedAt") LocalDateTime updatedAt);

    /** 将已确认持仓的 SHORT 腿原子推进为 CLOSING，并把轮次置为 CLOSING。 */
    @Update("""
        UPDATE quant_strategy_hedge_round
        SET short_leg_status = 'CLOSING', status = 'CLOSING',
            version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND version = #{expectedVersion}
          AND status IN ('OPEN', 'CLOSING', 'DEGRADED')
          AND short_leg_status = 'OPEN' AND short_position_id = #{positionId}
        """)
    int beginShortLegClose(@Param("id") Long id, @Param("positionId") Long positionId,
                           @Param("expectedVersion") Integer expectedVersion, @Param("updatedAt") LocalDateTime updatedAt);

    /** 仅在精确平仓执行和成交已核实后，推进 LONG 腿；剩余数量大于零时回到 OPEN。 */
    @Update("""
        UPDATE quant_strategy_hedge_round
        SET long_leg_status = #{legStatus},
            status = CASE
                WHEN #{legStatus} = 'CLOSED' AND short_leg_status = 'CLOSED' THEN 'CLOSED'
                WHEN #{legStatus} = 'OPEN' AND short_leg_status = 'OPEN' THEN 'OPEN'
                WHEN #{legStatus} = 'CLOSED' AND short_leg_status = 'OPEN' THEN 'DEGRADED'
                WHEN #{legStatus} = 'OPEN' AND short_leg_status = 'CLOSED' THEN 'DEGRADED'
                ELSE 'CLOSING'
            END,
            version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND version = #{expectedVersion}
          AND status = 'CLOSING' AND long_leg_status = 'CLOSING'
          AND long_position_id = #{positionId}
          AND #{legStatus} IN ('OPEN', 'CLOSED')
        """)
    int settleLongLegClose(@Param("id") Long id, @Param("positionId") Long positionId,
                           @Param("legStatus") String legStatus, @Param("expectedVersion") Integer expectedVersion,
                           @Param("updatedAt") LocalDateTime updatedAt);

    /** 仅在精确平仓执行和成交已核实后，推进 SHORT 腿；剩余数量大于零时回到 OPEN。 */
    @Update("""
        UPDATE quant_strategy_hedge_round
        SET short_leg_status = #{legStatus},
            status = CASE
                WHEN #{legStatus} = 'CLOSED' AND long_leg_status = 'CLOSED' THEN 'CLOSED'
                WHEN #{legStatus} = 'OPEN' AND long_leg_status = 'OPEN' THEN 'OPEN'
                WHEN #{legStatus} = 'CLOSED' AND long_leg_status = 'OPEN' THEN 'DEGRADED'
                WHEN #{legStatus} = 'OPEN' AND long_leg_status = 'CLOSED' THEN 'DEGRADED'
                ELSE 'CLOSING'
            END,
            version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND version = #{expectedVersion}
          AND status = 'CLOSING' AND short_leg_status = 'CLOSING'
          AND short_position_id = #{positionId}
          AND #{legStatus} IN ('OPEN', 'CLOSED')
        """)
    int settleShortLegClose(@Param("id") Long id, @Param("positionId") Long positionId,
                            @Param("legStatus") String legStatus, @Param("expectedVersion") Integer expectedVersion,
                            @Param("updatedAt") LocalDateTime updatedAt);

    @Update("""
        UPDATE quant_strategy_hedge_round
        SET long_leg_status = #{legStatus},
            status = CASE
                WHEN #{legStatus} = 'OPEN' AND short_leg_status = 'OPEN' THEN 'DEGRADED'
                WHEN status = 'DEGRADED'
                    OR #{legStatus} IN ('OPEN', 'FAILED', 'UNKNOWN')
                    OR short_leg_status IN ('OPEN', 'FAILED', 'UNKNOWN') THEN 'DEGRADED'
                ELSE 'OPENING'
            END,
            version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND version = #{expectedVersion} AND status IN ('OPENING', 'DEGRADED')
          AND (
              (long_leg_status = 'NOT_STARTED' AND #{legStatus} = 'DISPATCHING')
              OR (long_leg_status = 'DISPATCHING' AND #{legStatus} IN ('ACCEPTED', 'PARTIALLY_FILLED', 'OPEN', 'FAILED', 'UNKNOWN'))
              OR (long_leg_status = 'ACCEPTED' AND #{legStatus} IN ('PARTIALLY_FILLED', 'OPEN', 'FAILED', 'UNKNOWN'))
              OR (long_leg_status = 'PARTIALLY_FILLED' AND #{legStatus} IN ('OPEN', 'FAILED', 'UNKNOWN'))
          )
        """)
    int updateLongLegStatus(@Param("id") Long id, @Param("legStatus") String legStatus,
                            @Param("expectedVersion") Integer expectedVersion, @Param("updatedAt") LocalDateTime updatedAt);

    @Update("""
        UPDATE quant_strategy_hedge_round
        SET short_leg_status = #{legStatus},
            status = CASE
                WHEN #{legStatus} = 'OPEN' AND long_leg_status = 'OPEN' THEN 'DEGRADED'
                WHEN status = 'DEGRADED'
                    OR #{legStatus} IN ('OPEN', 'FAILED', 'UNKNOWN')
                    OR long_leg_status IN ('OPEN', 'FAILED', 'UNKNOWN') THEN 'DEGRADED'
                ELSE 'OPENING'
            END,
            version = version + 1, updated_at = #{updatedAt}
        WHERE id = #{id} AND version = #{expectedVersion} AND status IN ('OPENING', 'DEGRADED')
          AND (
              (short_leg_status = 'NOT_STARTED' AND #{legStatus} = 'DISPATCHING')
              OR (short_leg_status = 'DISPATCHING' AND #{legStatus} IN ('ACCEPTED', 'PARTIALLY_FILLED', 'OPEN', 'FAILED', 'UNKNOWN'))
              OR (short_leg_status = 'ACCEPTED' AND #{legStatus} IN ('PARTIALLY_FILLED', 'OPEN', 'FAILED', 'UNKNOWN'))
              OR (short_leg_status = 'PARTIALLY_FILLED' AND #{legStatus} IN ('OPEN', 'FAILED', 'UNKNOWN'))
          )
        """)
    int updateShortLegStatus(@Param("id") Long id, @Param("legStatus") String legStatus,
                             @Param("expectedVersion") Integer expectedVersion, @Param("updatedAt") LocalDateTime updatedAt);
}
