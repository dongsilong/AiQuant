package org.dromara.quant.runtime.coordination;

import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLeaseMapper;
import org.springframework.stereotype.Service;

import java.util.Locale;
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

    /** 普通策略使用账户交易租约，保持既有调用语义。 */
    public boolean acquireOrRenew(Long instanceId, Long credentialId, String symbol, Long credentialRuntimeVersion) {
        return acquireOrRenew(instanceId, credentialId, symbol, credentialRuntimeVersion, LeaseType.TRADE, null);
    }

    /** 独立策略使用策略隔离的计算租约；该租约不授予交易权限。 */
    public boolean acquireOrRenewCompute(Long instanceId, Long strategyId, Long credentialId, String symbol,
                                         Long credentialRuntimeVersion) {
        return acquireOrRenew(instanceId, credentialId, symbol, credentialRuntimeVersion, LeaseType.COMPUTE, strategyId);
    }

    private boolean acquireOrRenew(Long instanceId, Long credentialId, String symbol, Long credentialRuntimeVersion,
                                   LeaseType type, Long strategyId) {
        if (instanceId == null || credentialId == null || symbol == null || symbol.isBlank()
            || credentialRuntimeVersion == null) {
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

    public LeaseSnapshot acquireOrRenewSnapshot(Long instanceId, Long credentialId, String symbol,
                                                 Long credentialRuntimeVersion) {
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

    /** 创建绑定到单个实例上下文的 COMPUTE 租约；失败时不返回可用句柄。 */
    public ComputeLease acquireComputeLease(Long instanceId, Long strategyId, Long credentialId,
                                            String symbol, Long credentialRuntimeVersion) {
        LeaseSnapshot snapshot = acquireOrRenewComputeSnapshot(instanceId, strategyId, credentialId,
            symbol, credentialRuntimeVersion);
        return snapshot == null ? null : new ComputeLease(instanceId, strategyId, credentialId,
            symbol.toUpperCase(Locale.ROOT), credentialRuntimeVersion, snapshot);
    }

    public final class ComputeLease implements org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext.EntryLease {
        private final Long instanceId;
        private final Long strategyId;
        private final Long credentialId;
        private final String symbol;
        private final Long credentialRuntimeVersion;
        private LeaseSnapshot snapshot;
        private boolean lost;
        private boolean closed;

        private ComputeLease(Long instanceId, Long strategyId, Long credentialId, String symbol,
                             Long credentialRuntimeVersion, LeaseSnapshot snapshot) {
            this.instanceId = instanceId;
            this.strategyId = strategyId;
            this.credentialId = credentialId;
            this.symbol = symbol;
            this.credentialRuntimeVersion = credentialRuntimeVersion;
            this.snapshot = snapshot;
        }

        @Override
        public synchronized boolean renew() {
            if (closed || lost) {
                return false;
            }
            LeaseSnapshot renewed = acquireOrRenewComputeSnapshot(instanceId, strategyId, credentialId,
                symbol, credentialRuntimeVersion);
            if (renewed == null || renewed.epoch() != snapshot.epoch()) {
                lost = true;
                return false;
            }
            snapshot = renewed;
            return true;
        }

        @Override
        public synchronized boolean isValid() {
            return !closed && !lost && snapshot.validUntilNanos() > System.nanoTime();
        }

        @Override
        public synchronized void requireCurrent() {
            if (!isValid()) {
                throw new IllegalStateException("策略计算租约已失效，禁止继续计算或开仓 instanceId=" + instanceId);
            }
            try {
                long currentEpoch = requireCurrentComputeEpoch(instanceId, strategyId, credentialId, symbol, credentialRuntimeVersion);
                if (currentEpoch != snapshot.epoch()) {
                    throw new IllegalStateException("策略计算租约代次已变化，禁止旧任务继续派发 instanceId=" + instanceId);
                }
            } catch (RuntimeException ex) {
                lost = true;
                throw ex;
            }
        }

        @Override
        public synchronized long epoch() {
            if (!isValid()) {
                throw new IllegalStateException("策略计算租约已失效，无法读取 COMPUTE epoch instanceId=" + instanceId);
            }
            return snapshot.epoch();
        }

        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            releaseCompute(instanceId, strategyId, credentialId, symbol);
        }
    }

    public record LeaseSnapshot(long epoch, long validUntilNanos) {
        public boolean isValid() {
            return epoch > 0L && System.nanoTime() - validUntilNanos < 0L;
        }
    }

    /** 新开仓专用状态栅栏；不用于平仓、保护单或恢复路径。 */
    public void requireEntryEnabled(Long instanceId, Long strategyId, Long credentialId) {
        Long running = instanceId == null || strategyId == null || credentialId == null
            ? null : mapper.countRunningInstance(instanceId, strategyId, credentialId);
        if (running == null || running != 1L) {
            throw new IllegalStateException("策略实例已停止或身份不匹配，拒绝新开仓 instanceId=" + instanceId);
        }
    }

    public void requireCurrentOwner(Long instanceId, Long credentialId, String symbol, Long credentialRuntimeVersion) {
        requireCurrentEpoch(instanceId, credentialId, symbol, credentialRuntimeVersion, LeaseType.TRADE, null);
    }

    public void requireCurrentComputeOwner(Long instanceId, Long strategyId, Long credentialId, String symbol,
                                           Long credentialRuntimeVersion) {
        requireCurrentEpoch(instanceId, credentialId, symbol, credentialRuntimeVersion, LeaseType.COMPUTE, strategyId);
    }

    /** 返回当前实例的 COMPUTE 租约代次，供派发边界与准备阶段代次进行 fencing 比较。 */
    public long requireCurrentComputeEpoch(Long instanceId, Long strategyId, Long credentialId, String symbol,
                                          Long credentialRuntimeVersion) {
        return requireCurrentEpoch(instanceId, credentialId, symbol, credentialRuntimeVersion, LeaseType.COMPUTE, strategyId);
    }

    public long requireCurrentEpoch(Long instanceId, Long credentialId, String symbol, Long credentialRuntimeVersion) {
        return requireCurrentEpoch(instanceId, credentialId, symbol, credentialRuntimeVersion, LeaseType.TRADE, null);
    }

    private long requireCurrentEpoch(Long instanceId, Long credentialId, String symbol, Long credentialRuntimeVersion,
                                     LeaseType type, Long strategyId) {
        if (instanceId == null || credentialId == null || symbol == null || symbol.isBlank()
            || credentialRuntimeVersion == null) {
            throw new IllegalStateException("策略运行缺少租约所有权上下文");
        }
        Long scope = type.scope(strategyId);
        try {
            Long epoch = mapper.currentEpoch(instanceId, credentialId, symbol.toUpperCase(Locale.ROOT),
                type.name(), scope, ownerToken(instanceId), credentialRuntimeVersion);
            if (epoch == null || epoch <= 0) {
                throw new IllegalStateException("策略运行租约已失效或转移，拒绝继续执行");
            }
            return epoch;
        } catch (RuntimeException ex) {
            throw new IllegalStateException("无法证明策略租约所有权代次，拒绝继续执行", ex);
        }
    }

    /** A rejected startup never published a runtime or started any exchange task. */
    public boolean releaseUnstartedTrade(Long instanceId, Long credentialId, String symbol, LeaseSnapshot snapshot) {
        if (instanceId == null || credentialId == null || symbol == null || symbol.isBlank()
            || snapshot == null || !snapshot.isValid()) {
            return false;
        }
        return mapper.releaseUnstartedTrade(instanceId, credentialId, symbol.toUpperCase(Locale.ROOT),
            ownerToken(instanceId), snapshot.epoch()) == 1;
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
