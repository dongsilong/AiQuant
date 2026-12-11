package org.dromara.quant.runtime.mapper;

import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.apache.ibatis.annotations.Param;
import java.math.BigDecimal;

/**
 * QuantStrategyPositionStateMapper，负责对应实体的 MyBatis-Plus 持久化操作。
 */
public interface QuantStrategyPositionStateMapper extends BaseMapperPlus<QuantStrategyPositionState, QuantStrategyPositionState> {

    int updateMaximumReturnRate(@Param("instanceId") Long instanceId, @Param("legKey") String legKey,
                                @Param("positionId") Long positionId, @Param("cycleKey") String cycleKey,
                                @Param("rate") BigDecimal rate);

    int freezeStopLossPrice(@Param("instanceId") Long instanceId, @Param("legKey") String legKey,
                            @Param("positionId") Long positionId, @Param("cycleKey") String cycleKey,
                            @Param("price") BigDecimal price);

    int updateConfirmedProtectionStep(@Param("instanceId") Long instanceId, @Param("legKey") String legKey,
                                      @Param("positionId") Long positionId, @Param("cycleKey") String cycleKey,
                                      @Param("step") Integer step);

    int markProtectionCleanupPending(@Param("instanceId") Long instanceId, @Param("legKey") String legKey,
                                     @Param("positionId") Long positionId, @Param("cycleKey") String cycleKey);

    int closeProtectionCleanupCycle(@Param("instanceId") Long instanceId, @Param("legKey") String legKey,
                                    @Param("positionId") Long positionId, @Param("cycleKey") String cycleKey,
                                    @Param("cleaned") boolean cleaned);

    int updateLegacyRecoveryRequired(@Param("instanceId") Long instanceId, @Param("legKey") String legKey,
                                     @Param("cycleKey") String cycleKey, @Param("required") boolean required);

    int updateRecoveryRequired(@Param("instanceId") Long instanceId, @Param("legKey") String legKey,
                               @Param("positionId") Long positionId, @Param("cycleKey") String cycleKey,
                               @Param("required") boolean required);

    int updateExtrema(@Param("instanceId") Long instanceId, @Param("legKey") String legKey,
                      @Param("positionId") Long positionId, @Param("cycleKey") String cycleKey,
                      @Param("highestPrice") BigDecimal highestPrice, @Param("lowestPrice") BigDecimal lowestPrice,
                      @Param("highestStep") Integer highestStep);

    int updateFillProjection(@Param("instanceId") Long instanceId, @Param("legKey") String legKey,
                             @Param("cycleKey") String cycleKey, @Param("quantity") BigDecimal quantity,
                             @Param("entryPrice") BigDecimal entryPrice, @Param("realizedPnl") BigDecimal realizedPnl,
                             @Param("version") Integer version);

    int resetClosedMaximumReturnRate(@Param("instanceId") Long instanceId);

    int deleteClosedForNewCycle(@Param("id") Long id, @Param("version") Integer version);

    int closeUnexecutedOpenPending(@Param("id") Long id, @Param("instanceId") Long instanceId, @Param("version") Integer version,
                                   @Param("key") String key, @Param("clientOrderId") String clientOrderId,
                                   @Param("cycleKey") String cycleKey, @Param("now") java.time.LocalDateTime now);
}
