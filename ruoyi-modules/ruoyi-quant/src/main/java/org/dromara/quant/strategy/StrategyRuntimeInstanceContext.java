package org.dromara.quant.strategy;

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
