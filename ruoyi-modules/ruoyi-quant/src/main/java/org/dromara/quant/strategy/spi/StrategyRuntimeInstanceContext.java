package org.dromara.quant.strategy.spi;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 单个独立策略实例的资源作用域。
 *
 * <p>行情订阅、实例级任务等资源应注册到所属上下文，停止实例时统一释放；
 * 不允许扩展将实例资源放入插件级共享可变状态。</p>
 */
public final class StrategyRuntimeInstanceContext implements AutoCloseable {
    private final Long instanceId;
    private final Long credentialId;
    private final Long strategySymbolId;
    private final Set<AutoCloseable> resources = new LinkedHashSet<>();
    private boolean closed;
    private boolean entryLeaseRequired;
    private boolean computeLeaseLossNotified;

    public StrategyRuntimeInstanceContext(Long instanceId, Long credentialId, Long strategySymbolId) {
        this.instanceId = java.util.Objects.requireNonNull(instanceId, "instanceId");
        this.credentialId = credentialId;
        this.strategySymbolId = strategySymbolId;
    }

    public Long instanceId() {
        return instanceId;
    }

    public Long credentialId() {
        return credentialId;
    }

    public Long strategySymbolId() {
        return strategySymbolId;
    }

    public synchronized <T extends AutoCloseable> T register(T resource) {
        java.util.Objects.requireNonNull(resource, "resource");
        if (closed) {
            throw new IllegalStateException("策略实例上下文已关闭，不能注册新资源 instanceId=" + instanceId);
        }
        resources.add(resource);
        return resource;
    }

    public synchronized <T extends EntryLease> T registerEntryLease(T lease) {
        entryLeaseRequired = true;
        return register(lease);
    }

    public synchronized boolean canOpenEntries() {
        return !closed && entryLeaseRequired
            && resources.stream().filter(EntryLease.class::isInstance).map(EntryLease.class::cast)
                .allMatch(EntryLease::isValid);
    }

    public synchronized boolean hasEntryLease() {
        return entryLeaseRequired && resources.stream().anyMatch(EntryLease.class::isInstance);
    }

    public boolean renewEntryLeases() {
        ArrayList<EntryLease> leases;
        boolean required;
        synchronized (this) {
            required = entryLeaseRequired;
            leases = resources.stream().filter(EntryLease.class::isInstance)
                .map(EntryLease.class::cast).collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        }
        boolean valid = !required || !leases.isEmpty();
        for (EntryLease lease : leases) {
            try {
                valid &= lease.renew();
            } catch (RuntimeException ex) {
                valid = false;
            }
        }
        return valid;
    }

    public void requireCurrentEntryLease() {
        ArrayList<EntryLease> leases;
        synchronized (this) {
            if (closed || !entryLeaseRequired) {
                throw new IllegalStateException("策略实例缺少有效的计算租约 instanceId=" + instanceId);
            }
            leases = resources.stream().filter(EntryLease.class::isInstance)
                .map(EntryLease.class::cast).collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        }
        if (leases.isEmpty()) {
            throw new IllegalStateException("策略实例缺少有效的计算租约 instanceId=" + instanceId);
        }
        for (EntryLease lease : leases) {
            lease.requireCurrent();
        }
    }

    /** 返回该实例上下文最初取得且续期期间不得变化的 COMPUTE epoch。 */
    public long requireCurrentComputeEpoch() {
        ArrayList<EntryLease> leases;
        synchronized (this) {
            if (closed || !entryLeaseRequired) {
                throw new IllegalStateException("策略实例缺少有效的计算租约 instanceId=" + instanceId);
            }
            leases = resources.stream().filter(EntryLease.class::isInstance)
                .map(EntryLease.class::cast).collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        }
        if (leases.size() != 1) {
            throw new IllegalStateException("策略实例必须具有唯一的 COMPUTE 租约 instanceId=" + instanceId);
        }
        EntryLease lease = leases.get(0);
        lease.requireCurrent();
        return lease.epoch();
    }

    public interface EntryLease extends AutoCloseable {
        boolean renew();
        boolean isValid();
        void requireCurrent();

        default long epoch() {
            throw new IllegalStateException("策略计算租约未提供不可变 epoch");
        }
    }

    /** 仅允许一个监督周期处理租约失效的首次通知。 */
    public synchronized boolean markComputeLeaseLossNotified() {
        if (computeLeaseLossNotified) {
            return false;
        }
        computeLeaseLossNotified = true;
        return true;
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    public synchronized int resourceCount() {
        return resources.size();
    }

    @Override
    public void close() {
        ArrayList<AutoCloseable> toClose;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            toClose = new ArrayList<>(resources);
            resources.clear();
        }
        RuntimeException failure = null;
        for (int index = toClose.size() - 1; index >= 0; index--) {
            try {
                toClose.get(index).close();
            } catch (Exception ex) {
                if (failure == null) {
                    failure = new IllegalStateException("释放策略实例资源失败 instanceId=" + instanceId, ex);
                } else {
                    failure.addSuppressed(ex);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
