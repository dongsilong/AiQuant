package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;

import java.util.Map;
import java.util.Set;

/**
 * 双开策略运行时端口。由双开策略插件拥有契约，基础设施运行时提供实现。
 */
public interface DualHedgeRuntimePort {
    boolean ensureRuntime(QuantStrategyInstance instance, QuantStrategy strategy, Map<String, Object> params);

    boolean hasUnresolvedRuntimeState(Long strategyId);

    void stopInstance(Long instanceId);

    void stopAll();

    void invalidateCredential(Long credentialId);

    void disableCredential(Long credentialId);

    void setStrategySymbolRuntimeEnabled(Long strategySymbolId, boolean enabled);

    void retainOnly(Set<Long> activeInstanceIds);

    void refreshCredentialVersions();

    void renewActiveRuntimeLeases();
}
