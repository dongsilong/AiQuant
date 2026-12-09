package org.dromara.quant.strategy;

import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 独立策略运行时扩展协调器。
 *
 * <p>集中管理扩展插件的生命周期广播和实例接管，公共交易 Runtime 不直接编排扩展实现。</p>
 */
@Slf4j
@Component
public class StrategyRuntimeExtensionCoordinator {
    private final StrategyPluginRegistry pluginRegistry;

    public StrategyRuntimeExtensionCoordinator(StrategyPluginRegistry pluginRegistry) {
        this.pluginRegistry = pluginRegistry;
    }

    public boolean isRuntimeExtension(StrategyPlugin plugin) {
        return plugin instanceof StrategyRuntimeExtension;
    }

    public void validateRuntimeExtension(StrategyPlugin plugin, Map<String, Object> params) {
        requireExtension(plugin);
        plugin.validateConfig(params);
    }

    public boolean ensureRuntime(StrategyPlugin plugin, QuantStrategyInstance instance,
                                 QuantStrategy strategy, Map<String, Object> params) {
        return requireExtension(plugin).ensureRuntime(instance, strategy, params);
    }

    public boolean ensureRuntime(StrategyPlugin plugin, QuantStrategyInstance instance,
                                 QuantStrategy strategy, Map<String, Object> params,
                                 StrategyRuntimeExtension.RuntimeAdmission admission) {
        return requireExtension(plugin).ensureRuntime(instance, strategy, params, admission);
    }

    public Set<Long> unresolvedInstanceIds() {
        Set<Long> instanceIds = new java.util.HashSet<>();
        for (StrategyRuntimeExtension extension : pluginRegistry.runtimeExtensions()) {
            // 未完成事实发现失败时必须中止监督周期，不能使用不完整集合清理其他实例。
            instanceIds.addAll(extension.unresolvedInstanceIds());
        }
        return Set.copyOf(instanceIds);
    }

    public boolean stopOtherExtensions(Long instanceId, StrategyPlugin owner) {
        return forEach(extension -> {
            if (extension != owner) {
                extension.stopInstance(instanceId);
            }
        });
    }

    public boolean stopInstance(Long instanceId) {
        return forEach(extension -> extension.stopInstance(instanceId));
    }

    public void setStrategySymbolRuntimeEnabled(Long strategySymbolId, boolean enabled) {
        forEach(extension -> extension.setStrategySymbolRuntimeEnabled(strategySymbolId, enabled));
    }

    public void refreshCredentialVersions() {
        forEach(StrategyRuntimeExtension::refreshCredentialVersions);
    }

    public void retainOnly(Set<Long> discoveredInstanceIds) {
        forEach(extension -> extension.retainOnly(discoveredInstanceIds));
    }

    public void invalidateCredential(Long credentialId) {
        forEach(extension -> extension.invalidateCredential(credentialId));
    }

    public void disableCredential(Long credentialId) {
        forEach(extension -> extension.disableCredential(credentialId));
    }

    public void renewActiveRuntimeLeases() {
        forEach(StrategyRuntimeExtension::renewActiveRuntimeLeases);
    }

    public void stopAll() {
        forEach(StrategyRuntimeExtension::stopAll);
    }

    private StrategyRuntimeExtension requireExtension(StrategyPlugin plugin) {
        if (plugin instanceof StrategyRuntimeExtension extension) {
            return extension;
        }
        throw new IllegalArgumentException("策略插件未实现独立运行时扩展: "
            + (plugin == null ? "null" : plugin.descriptor()));
    }

    /** 单个扩展故障不能中断其他策略的生命周期处理。 */
    private boolean forEach(Consumer<StrategyRuntimeExtension> action) {
        boolean successful = true;
        for (StrategyRuntimeExtension extension : pluginRegistry.runtimeExtensions()) {
            try {
                action.accept(extension);
            } catch (RuntimeException ex) {
                successful = false;
                log.error("策略运行时扩展生命周期执行失败 pluginCode={} pluginVersion={}",
                    extension.descriptor().code(), extension.descriptor().version(), ex);
            }
        }
        return successful;
    }
}
