package org.dromara.quant.runtime.mapper;

import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.apache.ibatis.annotations.Param;
import java.math.BigDecimal;

/**
 * QuantStrategyPositionStateMapper，负责对应实体的 MyBatis-Plus 持久化操作。
 */
public interface QuantStrategyPositionStateMapper extends BaseMapperPlus<QuantStrategyPositionState, QuantStrategyPositionState> {

    int updateMaximumReturnRate(@Param("instanceId") Long instanceId, @Param("positionId") Long positionId, @Param("cycleKey") String cycleKey,
                                @Param("rate") BigDecimal rate);

    int updateMaximumReturnRateByLeg(@Param("instanceId") Long instanceId, @Param("legKey") String legKey,
                                     @Param("positionId") Long positionId, @Param("cycleKey") String cycleKey,
                                     @Param("rate") BigDecimal rate);

    int resetClosedMaximumReturnRate(@Param("instanceId") Long instanceId);

    int resetClosedMaximumReturnRateByLeg(@Param("instanceId") Long instanceId, @Param("legKey") String legKey);

    int updateOtherRecoveryState(@Param("id") Long id, @Param("recoveryRequired") boolean recoveryRequired,
                                 @Param("unsafeRecovery") boolean unsafeRecovery);

    int updateProtectionRecoveryState(@Param("id") Long id, @Param("recoveryRequired") boolean recoveryRequired,
                                      @Param("unsafeRecovery") boolean unsafeRecovery);

    int clearProtectionRecoveryStateIfUnchanged(@Param("id") Long id, @Param("positionId") Long positionId,
                                                @Param("cycleKey") String cycleKey,
                                                @Param("updatedAt") java.time.LocalDateTime updatedAt);

    int reserveHedgeLegClose(@Param("id") Long id, @Param("instanceId") Long instanceId, @Param("legKey") String legKey,
                             @Param("positionId") Long positionId, @Param("cycleKey") String cycleKey,
                             @Param("version") Integer version, @Param("key") String key,
                             @Param("clientOrderId") String clientOrderId, @Param("targetQuantity") BigDecimal targetQuantity, @Param("pendingAction") String pendingAction,
                             @Param("now") java.time.LocalDateTime now);

    int settleConfirmedHedgeLegClose(@Param("id") Long id, @Param("instanceId") Long instanceId,
                                     @Param("legKey") String legKey, @Param("positionId") Long positionId,
                                     @Param("cycleKey") String cycleKey, @Param("version") Integer version,
                                     @Param("idempotencyKey") String idempotencyKey,
                                     @Param("clientOrderId") String clientOrderId,
                                     @Param("remainingQuantity") BigDecimal remainingQuantity, @Param("pendingAction") String pendingAction,
                                     @Param("firstTakeProfitExecutedQty") BigDecimal firstTakeProfitExecutedQty,
                                     @Param("firstTakeProfitTriggered") boolean firstTakeProfitTriggered,
                                     @Param("now") java.time.LocalDateTime now);

    int reserveManualClose(@Param("instanceId") Long instanceId, @Param("positionId") Long positionId,
                           @Param("cycleKey") String cycleKey, @Param("version") Integer version,
                           @Param("key") String key, @Param("clientOrderId") String clientOrderId,
                           @Param("targetQuantity") BigDecimal targetQuantity,
                           @Param("now") java.time.LocalDateTime now);

    int closeUnexecutedOpenPending(@Param("id") Long id, @Param("instanceId") Long instanceId, @Param("version") Integer version,
                                   @Param("key") String key, @Param("clientOrderId") String clientOrderId,
                                   @Param("cycleKey") String cycleKey, @Param("now") java.time.LocalDateTime now);
}
