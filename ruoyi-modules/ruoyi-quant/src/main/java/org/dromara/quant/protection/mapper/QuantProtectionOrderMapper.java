package org.dromara.quant.protection.mapper;

import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.apache.ibatis.annotations.Param;
import java.util.List;
import java.util.Map;

/**
 * QuantProtectionOrderMapper，负责对应实体的 MyBatis-Plus 持久化操作。
 */
public interface QuantProtectionOrderMapper extends BaseMapperPlus<QuantProtectionOrder, QuantProtectionOrder> {
    /** 仅允许当前精确持仓周期提供保护意图的策略来源。 */

    List<Map<String, Object>> cycleOwners(@Param("credentialId") Long credentialId, @Param("positionId") Long positionId,
                                         @Param("cycleKey") String cycleKey, @Param("symbol") String symbol, @Param("direction") String direction);

    int bindCycleOwner(@Param("id") Long id, @Param("credentialId") Long credentialId, @Param("cycleKey") String cycleKey,
                       @Param("strategyId") Long strategyId, @Param("instanceId") Long instanceId);

    List<QuantProtectionOrder> findRetiredNativeWholeLegStops(@Param("afterId") long afterId);

    Long testnetCredentialVersion(@Param("credentialId") Long credentialId);

    int markVerifiedAbsentNativeWholeLegStop(@Param("p") QuantProtectionOrder protection,
        @Param("credentialVersion") Long credentialVersion);

    String ownerPlugin(@Param("id") Long id);

    int countOpenDualHedgeOwner(@Param("id") Long id);

    int countOpenWholeLegHardStopOwner(@Param("id") Long id);
    int countSealedNeverSentWholeLegHardStop(@Param("credentialId") Long credentialId, @Param("positionId") Long positionId,
        @Param("cycleKey") String cycleKey, @Param("symbol") String symbol, @Param("side") String side);

    /** A fully filled and allocated native FIRST_TP child, by exact current parent identity. */
    int verifiedSettledFirstProfit(@Param("p") QuantProtectionOrder parent);

    java.math.BigDecimal verifiedPriorNativeReduction(@Param("parent") QuantProtectionOrder parent,
        @Param("createdAt") java.time.LocalDateTime createdAt, @Param("cutoff") java.time.LocalDateTime cutoff);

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
