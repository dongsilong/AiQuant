package org.dromara.quant.protection.mapper;

import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.apache.ibatis.annotations.Param;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * QuantProtectionOrderMapper，负责对应实体的 MyBatis-Plus 持久化操作。
 */
public interface QuantProtectionOrderMapper extends BaseMapperPlus<QuantProtectionOrder, QuantProtectionOrder> {
    /** 仅允许当前精确持仓周期提供保护意图的策略来源。 */

    List<Map<String, Object>> cycleOwners(@Param("credentialId") Long credentialId, @Param("positionId") Long positionId,
                                         @Param("cycleKey") String cycleKey, @Param("symbol") String symbol, @Param("direction") String direction);

    /** 已归属到同腿、同持仓周期的精确本地减仓成交，时间来自交易所原始流水。 */
    BigDecimal sumVerifiedLocalCloseBetween(@Param("parent") QuantProtectionOrder parent,
        @Param("side") String side, @Param("createdAt") LocalDateTime createdAt,
        @Param("triggerAt") LocalDateTime triggerAt);

    int bindCycleOwner(@Param("id") Long id, @Param("credentialId") Long credentialId, @Param("cycleKey") String cycleKey,
                       @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId);

    /** 按精确持仓周期追溯尚未绑定来源的历史保护单，不使用交易对猜测归属。 */
    long countUnresolvedLegacyOrdersForInstances(@Param("instanceIds") java.util.Set<Long> instanceIds,
                                                  @Param("statuses") List<String> statuses);

    /** 阻断凭证下无法通过完整持仓周期追溯归属的活动历史保护单。 */
    long countUnattributedLegacyOrdersForInstances(@Param("instanceIds") java.util.Set<Long> instanceIds,
                                                     @Param("statuses") List<String> statuses);

    /** 策略实例记录缺失时，按策略绑定账户识别未归属或悬空实例的活动历史保护单。 */
    long countUnattributedLegacyOrdersForStrategy(@Param("strategyId") Long strategyId,
                                                   @Param("statuses") List<String> statuses);
}
