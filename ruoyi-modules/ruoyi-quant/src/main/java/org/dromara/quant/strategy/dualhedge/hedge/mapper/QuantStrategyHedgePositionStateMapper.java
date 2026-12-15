package org.dromara.quant.strategy.dualhedge.hedge.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 双向策略持仓腿状态转换持久化 Mapper。
 */
@Mapper
public interface QuantStrategyHedgePositionStateMapper {

    int reserveHedgeLegClose(@Param("id") Long id, @Param("instanceId") Long instanceId,
                             @Param("legKey") String legKey, @Param("positionId") Long positionId,
                             @Param("cycleKey") String cycleKey, @Param("version") Integer version,
                             @Param("key") String key, @Param("clientOrderId") String clientOrderId,
                             @Param("targetQuantity") BigDecimal targetQuantity,
                             @Param("pendingAction") String pendingAction, @Param("now") LocalDateTime now);

    int settleConfirmedHedgeLegClose(@Param("id") Long id, @Param("instanceId") Long instanceId,
                                     @Param("legKey") String legKey, @Param("positionId") Long positionId,
                                     @Param("cycleKey") String cycleKey, @Param("version") Integer version,
                                     @Param("idempotencyKey") String idempotencyKey,
                                     @Param("clientOrderId") String clientOrderId,
                                     @Param("remainingQuantity") BigDecimal remainingQuantity,
                                     @Param("pendingAction") String pendingAction,
                                     @Param("firstTakeProfitExecutedQty") BigDecimal firstTakeProfitExecutedQty,
                                     @Param("firstTakeProfitTriggered") boolean firstTakeProfitTriggered,
                                     @Param("now") LocalDateTime now);
}
