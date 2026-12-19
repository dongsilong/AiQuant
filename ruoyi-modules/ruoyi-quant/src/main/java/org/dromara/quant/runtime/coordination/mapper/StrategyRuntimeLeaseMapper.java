package org.dromara.quant.runtime.coordination.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * MySQL 原子策略租约。TRADE 按账户+交易对互斥，COMPUTE 按账户+策略+交易对互斥。
 */
@Mapper
public interface StrategyRuntimeLeaseMapper {

    int ensureRow(@Param("instanceId") Long instanceId, @Param("credentialId") Long credentialId,
                  @Param("symbol") String symbol, @Param("leaseType") String leaseType,
                  @Param("scopeStrategyId") Long scopeStrategyId, @Param("ownerToken") String ownerToken,
                  @Param("leaseSeconds") int leaseSeconds);

    int acquireOrRenew(@Param("instanceId") Long instanceId, @Param("credentialId") Long credentialId,
                       @Param("symbol") String symbol, @Param("leaseType") String leaseType,
                       @Param("scopeStrategyId") Long scopeStrategyId, @Param("ownerToken") String ownerToken,
                       @Param("leaseSeconds") int leaseSeconds, @Param("credentialRuntimeVersion") Long credentialRuntimeVersion);

    Long currentEpoch(@Param("instanceId") Long instanceId, @Param("credentialId") Long credentialId,
                      @Param("symbol") String symbol, @Param("leaseType") String leaseType,
                      @Param("scopeStrategyId") Long scopeStrategyId, @Param("ownerToken") String ownerToken,
                      @Param("credentialRuntimeVersion") Long credentialRuntimeVersion);

    Long countCurrentOwner(@Param("instanceId") Long instanceId, @Param("credentialId") Long credentialId,
                           @Param("symbol") String symbol, @Param("ownerToken") String ownerToken,
                           @Param("credentialRuntimeVersion") Long credentialRuntimeVersion);

    Long countActiveInstance(@Param("instanceId") Long instanceId);

    Long countRunningInstance(@Param("instanceId") Long instanceId, @Param("strategyId") Long strategyId,
                              @Param("credentialId") Long credentialId);

    int release(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                @Param("leaseType") String leaseType, @Param("scopeStrategyId") Long scopeStrategyId,
                @Param("ownerToken") String ownerToken);
}
