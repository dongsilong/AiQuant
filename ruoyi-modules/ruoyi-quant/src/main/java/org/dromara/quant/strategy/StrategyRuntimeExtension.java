package org.dromara.quant.strategy;

import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;

import java.util.Map;
import java.util.Set;

/**
 * 策略专属运行时扩展。实现类拥有自己的运行状态和资源，不进入公共单持仓 Runtime。
 *
 * <p>公共运行时只通过该通用接口分发生命周期事件，不依赖具体策略编码或实现类型。
 */
public interface StrategyRuntimeExtension extends StrategyPlugin {
    /**
     * 初始化或刷新该策略自己的运行时；返回 true 表示该实例由扩展运行时接管。
     */
    boolean ensureRuntime(QuantStrategyInstance instance, QuantStrategy strategy, Map<String, Object> params);

    /**
     * 停止指定实例。非本扩展拥有的实例必须安全忽略。
     */
    default void stopInstance(Long instanceId) {
    }

    /**
     * 关闭该扩展持有的全部运行时。
     */
    default void stopAll() {
    }

    /**
     * 凭证身份变更或删除时，关闭引用旧凭证的运行时。
     */
    default void invalidateCredential(Long credentialId) {
    }

    /**
     * 凭证禁用时，按策略自身语义停止或转入保护模式。
     */
    default void disableCredential(Long credentialId) {
    }

    /**
     * 交易对运行开关关闭时停止该扩展对应的实例。
     */
    default void setStrategySymbolRuntimeEnabled(Long strategySymbolId, boolean enabled) {
    }

    /**
     * 监督周期结束后清理本轮不再有效的实例运行时。
     */
    default void retainOnly(Set<Long> activeInstanceIds) {
    }

    /**
     * 判断该策略是否仍有必须由本插件负责恢复的未完成持久化事实。
     * 策略删除或插件版本切换前必须确认该结果为 false。
     */
    default boolean hasUnresolvedRuntimeState(Long strategyId) {
        return false;
    }

    /**
     * 核对运行中凭证的生命周期版本。
     */
    default void refreshCredentialVersions() {
    }

    /**
     * 续期扩展运行时持有的租约。
     */
    default void renewActiveRuntimeLeases() {
    }
}
