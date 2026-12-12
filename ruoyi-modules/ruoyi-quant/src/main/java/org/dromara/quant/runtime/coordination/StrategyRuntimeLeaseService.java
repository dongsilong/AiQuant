package org.dromara.quant.runtime.coordination;

import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLeaseMapper;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 基于 MySQL 的分布式策略运行租约。
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyRuntimeLeaseService {
    @NonNull private final StrategyRuntimeLeaseMapper mapper;
    private final QuantProperties properties;
    private final String ownerTokenPrefix = UUID.randomUUID().toString();

    public enum LeaseType {
        TRADE(0L), COMPUTE(null);

        private final Long defaultScope;

        LeaseType(Long defaultScope) {
            this.defaultScope = defaultScope;
        }

        private Long scope(Long strategyId) {
            if (this == TRADE) {
                return defaultScope;
            }
            if (strategyId == null || strategyId <= 0) {
                throw new IllegalArgumentException("计算租约必须提供有效策略 ID");
            }
            return strategyId;
        }
    }

    /** 普通策略默认使用账户交易租约，保持既有调用语义。 */
    public boolean acquireOrRenew(Long instanceId, Long credentialId, String symbol, Long credentialRuntimeVersion) {
        return acquireOrRenew(instanceId, credentialId, symbol, credentialRuntimeVersion, LeaseType.TRADE, null);
    }

    /** 双开策略行情计算使用策略隔离租约，不授予交易权限。 */
    public boolean acquireOrRenewCompute(Long instanceId, Long strategyId, Long credentialId, String symbol, Long credentialRuntimeVersion) {
        return acquireOrRenew(instanceId, credentialId, symbol, credentialRuntimeVersion, LeaseType.COMPUTE, strategyId);
    }

    private boolean acquireOrRenew(Long instanceId, Long credentialId, String symbol, Long credentialRuntimeVersion,
                                   LeaseType type, Long strategyId) {
        if (instanceId == null || credentialId == null || symbol == null || symbol.isBlank() || credentialRuntimeVersion == null) {
            return false;
        }
        Long scope = type.scope(strategyId);
        String normalized = symbol.toUpperCase(Locale.ROOT);
        int leaseSeconds = Math.max(15, properties.getRuntime().getLeaseSeconds());
        String ownerToken = ownerToken(instanceId);
        try {
            mapper.ensureRow(instanceId, credentialId, normalized, type.name(), scope, ownerToken, leaseSeconds);
            return mapper.acquireOrRenew(instanceId, credentialId, normalized, type.name(), scope, ownerToken,
                leaseSeconds, credentialRuntimeVersion) == 1;
        } catch (Exception ex) {
            log.error("策略运行租约 SQL 执行失败 instanceId={} credentialId={} symbol={} leaseType={} scopeStrategyId={}",
                instanceId, credentialId, normalized, type, scope, ex);
            return false;
        }
    }

    public LeaseSnapshot acquireOrRenewSnapshot(Long instanceId, Long credentialId, String symbol, Long credentialRuntimeVersion) {
        return acquireOrRenewSnapshot(instanceId, null, credentialId, symbol, credentialRuntimeVersion, LeaseType.TRADE);
    }

    public LeaseSnapshot acquireOrRenewComputeSnapshot(Long instanceId, Long strategyId, Long credentialId, String symbol,
                                                        Long credentialRuntimeVersion) {
        return acquireOrRenewSnapshot(instanceId, strategyId, credentialId, symbol, credentialRuntimeVersion, LeaseType.COMPUTE);
    }

    private LeaseSnapshot acquireOrRenewSnapshot(Long instanceId, Long strategyId, Long credentialId, String symbol,
                                                  Long credentialRuntimeVersion, LeaseType type) {
        long startedAtNanos = System.nanoTime();
        if (!acquireOrRenew(instanceId, credentialId, symbol, credentialRuntimeVersion, type, strategyId)) {
            return null;
        }
        try {
            long epoch = requireCurrentEpoch(instanceId, credentialId, symbol, credentialRuntimeVersion, type, strategyId);
            long leaseNanos = java.util.concurrent.TimeUnit.SECONDS.toNanos(
                Math.max(1, Math.max(15, properties.getRuntime().getLeaseSeconds()) - 2));
            return new LeaseSnapshot(epoch, startedAtNanos + leaseNanos);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 仅在 TRADE 租约申请失败后诊断 SQL 安全门禁；不改变租约授予结果。
     */
    public String inspectTradeLeaseAcquireBlockers(Long instanceId, Long credentialId, String symbol,
                                                    Long credentialRuntimeVersion) {
        if (instanceId == null || credentialId == null || symbol == null || symbol.isBlank()
            || credentialRuntimeVersion == null) {
            return "INVALID_LEASE_CONTEXT";
        }
        try {
            String blockers = mapper.findTradeLeaseAcquireBlockers(instanceId, credentialId,
                symbol.toUpperCase(Locale.ROOT), ownerToken(instanceId), credentialRuntimeVersion);
            return blockers == null || blockers.isBlank()
                ? "NO_SQL_BLOCKER_MATCHED_OR_LEASE_CHANGED_DURING_DIAGNOSTIC" : blockers;
        } catch (RuntimeException ex) {
            log.warn("交易租约阻断原因诊断查询失败 instanceId={} credentialId={} symbol={}",
                instanceId, credentialId, symbol, ex);
            return "DIAGNOSTIC_QUERY_FAILED";
        }
    }

    public Map<String, Object> inspectActiveLeaseOwner(Long credentialId, String symbol, Long instanceId) {
        return inspectActiveLeaseOwner(credentialId, symbol, instanceId, LeaseType.TRADE, null);
    }

    public Map<String, Object> inspectActiveComputeLeaseOwner(Long credentialId, String symbol, Long instanceId, Long strategyId) {
        return inspectActiveLeaseOwner(credentialId, symbol, instanceId, LeaseType.COMPUTE, strategyId);
    }

    private Map<String, Object> inspectActiveLeaseOwner(Long credentialId, String symbol, Long instanceId, LeaseType type, Long strategyId) {
        if (credentialId == null || symbol == null || symbol.isBlank() || instanceId == null) {
            return null;
        }
        Long scope = type.scope(strategyId);
        try {
            return mapper.findActiveLeaseOwner(credentialId, symbol.toUpperCase(Locale.ROOT), type.name(), scope, ownerToken(instanceId));
        } catch (RuntimeException ex) {
            log.warn("策略运行租约归属诊断查询失败 instanceId={} credentialId={} symbol={} leaseType={} scopeStrategyId={}",
                instanceId, credentialId, symbol, type, scope, ex);
            return null;
        }
    }

    public record LeaseSnapshot(long epoch, long validUntilNanos) {
    }

    /** 最终交易边界只检查 TRADE 租约。 */
    public void requireCurrentOwner(Long instanceId, Long credentialId, String symbol, Long credentialRuntimeVersion) {
        requireCurrentEpoch(instanceId, credentialId, symbol, credentialRuntimeVersion);
    }

    public void requireCurrentComputeOwner(Long instanceId, Long strategyId, Long credentialId, String symbol,
                                           Long credentialRuntimeVersion) {
        requireCurrentEpoch(instanceId, credentialId, symbol, credentialRuntimeVersion, LeaseType.COMPUTE, strategyId);
    }

    /** 在调用方事务中锁定当前 COMPUTE 租约行，直到派发授权记录提交或回滚。 */
    public long lockCurrentComputeEpoch(Long instanceId, Long strategyId, Long credentialId, String symbol,
                                        Long credentialRuntimeVersion) {
        if (instanceId == null || credentialId == null || symbol == null || symbol.isBlank()
            || credentialRuntimeVersion == null) {
            throw new IllegalStateException("策略运行缺少计算租约授权上下文");
        }
        Long epoch = mapper.lockCurrentComputeEpoch(instanceId, credentialId, symbol.toUpperCase(Locale.ROOT),
            LeaseType.COMPUTE.scope(strategyId), ownerToken(instanceId), credentialRuntimeVersion);
        if (epoch == null || epoch <= 0) {
            throw new IllegalStateException("策略计算租约已失效或转移，拒绝授予派发权限");
        }
        return epoch;
    }

    public long requireCurrentEpoch(Long instanceId, Long credentialId, String symbol, Long credentialRuntimeVersion) {
        return requireCurrentEpoch(instanceId, credentialId, symbol, credentialRuntimeVersion, LeaseType.TRADE, null);
    }

    private long requireCurrentEpoch(Long instanceId, Long credentialId, String symbol, Long credentialRuntimeVersion,
                                     LeaseType type, Long strategyId) {
        if (instanceId == null || credentialId == null || symbol == null || symbol.isBlank() || credentialRuntimeVersion == null) {
            throw new IllegalStateException("策略运行缺少租约所有权上下文");
        }
        Long scope = type.scope(strategyId);
        try {
            Long epoch = mapper.currentEpoch(instanceId, credentialId, symbol.toUpperCase(Locale.ROOT), type.name(), scope,
                ownerToken(instanceId), credentialRuntimeVersion);
            if (epoch == null || epoch <= 0) {
                throw new IllegalStateException("策略运行租约已失效或转移，拒绝继续执行");
            }
            return epoch;
        } catch (RuntimeException ex) {
            throw new IllegalStateException("无法证明策略租约所有权代次，拒绝继续执行", ex);
        }
    }

    public void release(Long instanceId, Long credentialId, String symbol) {
        release(instanceId, credentialId, symbol, LeaseType.TRADE, null);
    }

    public void releaseCompute(Long instanceId, Long strategyId, Long credentialId, String symbol) {
        release(instanceId, credentialId, symbol, LeaseType.COMPUTE, strategyId);
    }

    private void release(Long instanceId, Long credentialId, String symbol, LeaseType type, Long strategyId) {
        if (instanceId == null || credentialId == null || symbol == null || symbol.isBlank()) {
            return;
        }
        mapper.release(credentialId, symbol.toUpperCase(Locale.ROOT), type.name(), type.scope(strategyId), ownerToken(instanceId));
    }

    private String ownerToken(Long instanceId) {
        return ownerTokenPrefix + ":" + instanceId;
    }
}