package org.dromara.quant.runtime.coordination.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Map;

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

    Long lockCurrentComputeEpoch(@Param("instanceId") Long instanceId, @Param("credentialId") Long credentialId,
                                 @Param("symbol") String symbol, @Param("scopeStrategyId") Long scopeStrategyId,
                                 @Param("ownerToken") String ownerToken,
                                 @Param("credentialRuntimeVersion") Long credentialRuntimeVersion);

    Long currentEpoch(@Param("instanceId") Long instanceId, @Param("credentialId") Long credentialId,
                      @Param("symbol") String symbol, @Param("leaseType") String leaseType,
                      @Param("scopeStrategyId") Long scopeStrategyId, @Param("ownerToken") String ownerToken,
                      @Param("credentialRuntimeVersion") Long credentialRuntimeVersion);

    String findTradeLeaseAcquireBlockers(@Param("instanceId") Long instanceId, @Param("credentialId") Long credentialId,
                                             @Param("symbol") String symbol, @Param("ownerToken") String ownerToken,
                                             @Param("credentialRuntimeVersion") Long credentialRuntimeVersion);

    Map<String, Object> findActiveLeaseOwner(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                                             @Param("leaseType") String leaseType, @Param("scopeStrategyId") Long scopeStrategyId,
                                             @Param("ownerToken") String ownerToken);

    /** 兼容旧调用：只统计当前账户交易租约，不把计算租约当作交易授权。 */
    Long countCurrentOwner(@Param("instanceId") Long instanceId, @Param("credentialId") Long credentialId,
                           @Param("symbol") String symbol, @Param("ownerToken") String ownerToken,
                           @Param("credentialRuntimeVersion") Long credentialRuntimeVersion);

    Long countActiveInstance(@Param("instanceId") Long instanceId);

    int release(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                @Param("leaseType") String leaseType, @Param("scopeStrategyId") Long scopeStrategyId,
                @Param("ownerToken") String ownerToken);
}