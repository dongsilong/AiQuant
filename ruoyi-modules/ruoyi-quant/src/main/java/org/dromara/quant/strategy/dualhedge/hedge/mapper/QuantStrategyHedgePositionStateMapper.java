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

    int recordDeferredFullExit(@Param("id") Long id, @Param("positionId") Long positionId,
        @Param("cycleKey") String cycleKey, @Param("version") Integer version, @Param("params") String params,
        @Param("peak") BigDecimal peak);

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

    int completeRoundedNativeFirstTakeProfit(@Param("id") Long id, @Param("instanceId") Long instanceId,
        @Param("legKey") String legKey, @Param("positionId") Long positionId,
        @Param("cycleKey") String cycleKey, @Param("version") Integer version, @Param("quantity") BigDecimal quantity,
        @Param("frozenTarget") BigDecimal frozenTarget, @Param("accounted") BigDecimal accounted,
        @Param("now") LocalDateTime now);

    /** 只在保护子单成交量与账户剩余持仓精确匹配后，恢复 OPEN/CLOSED/未派发 EXIT_PENDING 状态。 */
    int reconcileProtectionTriggeredClose(@Param("id") Long id, @Param("instanceId") Long instanceId,
                                     @Param("legKey") String legKey, @Param("positionId") Long positionId,
                                     @Param("cycleKey") String cycleKey, @Param("version") Integer version,
                                     @Param("expectedStatus") String expectedStatus,
                                     @Param("expectedPositionQty") BigDecimal expectedPositionQty,
                                     @Param("pendingAction") String pendingAction,
                                     @Param("pendingIdempotencyKey") String pendingIdempotencyKey,
                                     @Param("pendingClientOrderId") String pendingClientOrderId,
                                     @Param("remainingQuantity") BigDecimal remainingQuantity,
                                     @Param("firstTakeProfitExecutedQty") BigDecimal firstTakeProfitExecutedQty,
                                     @Param("firstTakeProfitTriggered") boolean firstTakeProfitTriggered,
                                     @Param("now") LocalDateTime now);
}
