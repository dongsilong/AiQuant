package org.dromara.quant.strategy;

import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import org.dromara.quant.strategy.spi.StrategyRuntimeExtension;
import org.dromara.quant.strategy.spi.StrategyRuntimeDefinitionSnapshot;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceSnapshot;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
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
    private final Map<RuntimeKey, StrategyRuntimeInstanceContext> instanceContexts = new ConcurrentHashMap<>();

    public StrategyRuntimeExtensionCoordinator(StrategyPluginRegistry pluginRegistry) {
        this.pluginRegistry = pluginRegistry;
    }

    public boolean isRuntimeExtension(StrategyPlugin plugin) {
        return plugin instanceof StrategyRuntimeExtension;
    }

    /** 判断指定扩展实例是否已经拥有上下文；已接管实例不能被启动前事实门禁误停。 */
    public boolean hasRuntimeContext(StrategyPlugin plugin, Long instanceId) {
        return plugin instanceof StrategyRuntimeExtension extension && instanceId != null
            && instanceContexts.containsKey(new RuntimeKey(extension, instanceId));
    }

    public void validateRuntimeExtension(StrategyPlugin plugin, Map<String, Object> params) {
        requireExtension(plugin);
        plugin.validateConfig(params);
    }

    /** 在只读准入检查前委托策略扩展恢复持久化事实；默认扩展实现为空操作。 */
    public void recoverBeforeAdmission(StrategyPlugin plugin, StrategyRuntimeInstanceSnapshot instance,
                                       StrategyRuntimeDefinitionSnapshot strategy, Map<String, Object> params) {
        StrategyRuntimeExtension extension = requireExtension(plugin);
        if (instance == null || instance.id() == null) {
            throw new IllegalArgumentException("策略恢复必须提供有效实例 ID");
        }
        extension.recoverBeforeAdmission(instance, strategy, params);
    }

    /**
     * 独立 Runtime 必须经过显式准入校验；禁止使用不带 RuntimeAdmission 的旧入口。
     */
    @Deprecated
    public boolean ensureRuntime(StrategyPlugin plugin, StrategyRuntimeInstanceSnapshot instance,
                                 StrategyRuntimeDefinitionSnapshot strategy, Map<String, Object> params) {
        throw new IllegalStateException("独立策略 Runtime 必须通过带 RuntimeAdmission 的入口接管实例");
    }

    public boolean ensureRuntime(StrategyPlugin plugin, StrategyRuntimeInstanceSnapshot instance,
                                 StrategyRuntimeDefinitionSnapshot strategy, Map<String, Object> params,
                                 StrategyRuntimeExtension.RuntimeAdmission admission) {
        return ensureRuntime(plugin, instance, strategy, params, admission, null);
    }

    public boolean ensureRuntime(StrategyPlugin plugin, StrategyRuntimeInstanceSnapshot instance,
                                 StrategyRuntimeDefinitionSnapshot strategy, Map<String, Object> params,
                                 StrategyRuntimeExtension.RuntimeAdmission admission,
                                 java.util.function.Supplier<? extends AutoCloseable> runtimeResourceFactory) {
        StrategyRuntimeExtension extension = requireExtension(plugin);
        validateRuntimeAdmission(extension, admission);
        if (instance == null || instance.id() == null) {
            throw new IllegalArgumentException("独立策略 Runtime 必须提供有效实例 ID");
        }
        RuntimeKey key = new RuntimeKey(extension, instance.id());
        StrategyRuntimeInstanceContext existing = instanceContexts.get(key);
        if (existing != null
            && (!java.util.Objects.equals(existing.credentialId(), instance.credentialId())
                || !java.util.Objects.equals(existing.strategySymbolId(), instance.strategySymbolId()))) {
            extension.stopInstance(instance.id());
            Set<Long> unresolved;
            try {
                unresolved = extension.unresolvedInstanceIds();
            } catch (RuntimeException ex) {
                throw new IllegalStateException("无法确认旧身份是否仍有未完成持仓事实，拒绝替换 Runtime 上下文 instanceId="
                    + instance.id() + " pluginCode=" + extension.descriptor().code(), ex);
            }
            if (unresolved.contains(instance.id())) {
                throw new IllegalStateException("独立策略实例身份发生变化，但旧身份仍有未完成持仓事实；拒绝替换 Runtime 上下文 instanceId="
                    + instance.id() + " pluginCode=" + extension.descriptor().code());
            }
            closeContext(key, existing);
        }
        boolean existingContext = instanceContexts.containsKey(key);
        StrategyRuntimeInstanceContext context = instanceContexts.computeIfAbsent(key,
            ignored -> new StrategyRuntimeInstanceContext(instance.id(), instance.credentialId(), instance.strategySymbolId()));
        try {
            if (runtimeResourceFactory != null) {
                context.register(runtimeResourceFactory.get());
            }
            boolean accepted = extension.ensureRuntime(instance, strategy, params, admission, context);
            if (accepted && admission.allowNewEntries() && !context.canOpenEntries()) {
                boolean deferredEntry = extension.supportsDeferredEntryLease();
                if (!existingContext && !deferredEntry) {
                    throw new IllegalStateException("独立策略扩展首次接管开仓实例时必须注册有效的 COMPUTE 租约 instanceId="
                        + instance.id());
                }
                if (deferredEntry && !context.hasEntryLease()) {
                    // 尚未取得租约不等于丢失租约。保留持仓管理和行情，由下次监督重试申请。
                    if (!existingContext) {
                        log.info("独立策略首次接管时 COMPUTE 租约尚未取得，保留持仓管理并禁止新开仓 instanceId={} pluginCode={}",
                            instance.id(), extension.descriptor().code());
                    }
                } else if (context.markComputeLeaseLossNotified()) {
                    // 已有上下文可能仍持有未平仓腿或保护资源，不能因租约失效清理这些资源。
                    try {
                        extension.onComputeLeaseLost(instance.id());
                    } catch (RuntimeException ex) {
                        log.error("通知独立策略进入禁止新开仓模式失败 instanceId={} pluginCode={}",
                            instance.id(), extension.descriptor().code(), ex);
                    }
                    log.warn("独立策略Runtime缺少有效COMPUTE租约，保留持仓管理上下文并禁止新开仓 instanceId={} pluginCode={}",
                        instance.id(), extension.descriptor().code());
                }
            }
            if (!accepted) {
                cleanupRejectedStart(extension, instance.id(), key, context, null);
            }
            return accepted;
        } catch (RuntimeException ex) {
            cleanupRejectedStart(extension, instance.id(), key, context, ex);
            throw ex;
        }
    }

    private void validateRuntimeAdmission(StrategyRuntimeExtension extension,
                                          StrategyRuntimeExtension.RuntimeAdmission admission) {
        if (admission == null) {
            throw new IllegalArgumentException("独立策略 Runtime 必须提供准入信息");
        }
        if (admission.allowNewEntries() && !admission.allowPositionManagement()) {
            throw new IllegalStateException("独立策略 Runtime 不允许在未获持仓管理准入时开放新开仓");
        }
        if (!admission.allowPositionManagement()) {
            throw new IllegalStateException("独立策略 Runtime 未获持仓管理准入，拒绝接管实例");
        }
        if (!extension.supportsPositionManagement()) {
            throw new IllegalStateException("独立策略扩展未声明完整持仓管理能力，拒绝接管实例 pluginCode="
                + extension.descriptor().code());
        }
    }

    public Set<Long> unresolvedInstanceIds() {
        Set<Long> instanceIds = new java.util.HashSet<>();
        for (StrategyRuntimeExtension extension : pluginRegistry.runtimeExtensions()) {
            // 未完成事实发现失败时必须中止监督周期，不能使用不完整集合清理其他实例。
            instanceIds.addAll(extension.unresolvedInstanceIds());
        }
        return Set.copyOf(instanceIds);
    }

    /** 仅查询指定策略插件的未完成事实，避免其他策略的恢复查询故障阻断本策略删除。 */
    public Set<Long> unresolvedInstanceIds(String pluginCode) {
        if (pluginCode == null || pluginCode.isBlank()) {
            throw new IllegalArgumentException("策略插件编码不能为空");
        }
        StrategyPlugin plugin = pluginRegistry.find(pluginCode)
            .orElseThrow(() -> new IllegalStateException("策略插件未注册，无法确认策略恢复事实 pluginCode=" + pluginCode));
        if (!(plugin instanceof StrategyRuntimeExtension extension)) {
            return Set.of();
        }
        return Set.copyOf(extension.unresolvedInstanceIds());
    }

    /** 按策略定义身份检查扩展持久化事实，覆盖实例记录缺失后的孤立恢复责任。 */
    public boolean hasUnresolvedFactsForStrategy(String pluginCode, Long strategyId) {
        if (pluginCode == null || pluginCode.isBlank() || strategyId == null) {
            throw new IllegalArgumentException("策略恢复事实检查必须提供插件编码和策略 ID");
        }
        StrategyPlugin plugin = pluginRegistry.find(pluginCode)
            .orElseThrow(() -> new IllegalStateException("策略插件未注册，无法确认策略恢复事实 pluginCode=" + pluginCode));
        return plugin instanceof StrategyRuntimeExtension extension
            && extension.hasUnresolvedFactsForStrategy(strategyId);
    }

    public boolean stopOtherExtensions(Long instanceId, StrategyPlugin owner) {
        return forEach(extension -> {
            if (extension != owner) {
                extension.stopInstance(instanceId);
                closeStoppedContextIfResolved(extension, instanceId);
            }
        });
    }

    public boolean stopInstance(Long instanceId) {
        return forEach(extension -> {
            extension.stopInstance(instanceId);
            closeStoppedContextIfResolved(extension, instanceId);
        });
    }

    /**
     * 停止开仓/计算后，只有持久化未完成事实已清空才能释放实例上下文。
     * 发现查询异常时保留上下文，避免误释放仍需保护的持仓责任。
     */
    private void closeStoppedContextIfResolved(StrategyRuntimeExtension extension, Long instanceId) {
        try {
            if (extension.unresolvedInstanceIds().contains(instanceId)) {
                return;
            }
        } catch (RuntimeException ex) {
            log.error("无法确认独立策略实例是否仍有未完成持仓事实，保留Runtime上下文 instanceId={} pluginCode={}",
                instanceId, extension.descriptor().code(), ex);
            return;
        }
        closeContexts((key, context) -> key.extension() == extension && key.instanceId().equals(instanceId));
    }

    public void setStrategySymbolRuntimeEnabled(Long strategySymbolId, boolean enabled) {
        // 关闭开仓开关时保留实例资源，扩展仍需管理已有持仓和保护单。
        forEach(extension -> extension.setStrategySymbolRuntimeEnabled(strategySymbolId, enabled));
    }

    public void refreshCredentialVersions() {
        forEach(StrategyRuntimeExtension::refreshCredentialVersions);
    }

    public void retainOnly(Set<Long> discoveredInstanceIds) {
        forEach(extension -> {
            extension.retainOnly(discoveredInstanceIds);
            Set<Long> unresolved;
            try {
                unresolved = extension.unresolvedInstanceIds();
            } catch (RuntimeException ex) {
                log.error("无法确认独立策略实例是否仍有未完成持仓事实，保留未发现实例的Runtime上下文 pluginCode={}",
                    extension.descriptor().code(), ex);
                return;
            }
            closeContexts((key, context) -> key.extension() == extension
                && !discoveredInstanceIds.contains(key.instanceId())
                && !unresolved.contains(key.instanceId()));
        });
    }

    public void invalidateCredential(Long credentialId) {
        forEach(extension -> {
            extension.invalidateCredential(credentialId);
            Set<Long> unresolved;
            try {
                unresolved = extension.unresolvedInstanceIds();
            } catch (RuntimeException ex) {
                log.error("无法确认凭证失效后是否仍有未完成持仓事实，保留Runtime上下文 credentialId={} pluginCode={}",
                    credentialId, extension.descriptor().code(), ex);
                return;
            }
            closeContexts((key, context) -> key.extension() == extension
                && java.util.Objects.equals(context.credentialId(), credentialId)
                && !unresolved.contains(key.instanceId()));
        });
    }

    public void disableCredential(Long credentialId) {
        // 凭证禁用不等于可以丢弃持仓保护资源；由扩展切换为禁止开仓的管理模式。
        forEach(extension -> extension.disableCredential(credentialId));
    }

    /**
     * 按已接管的实例上下文逐个委托持仓监督；不依赖 COMPUTE 租约是否仍有效。
     * 单个实例失败不影响同一插件的其他实例或其他策略。
     */
    public void reconcileManagedPositions() {
        for (Map.Entry<RuntimeKey, StrategyRuntimeInstanceContext> entry : instanceContexts.entrySet()) {
            RuntimeKey key = entry.getKey();
            if (entry.getValue().isClosed()) {
                continue;
            }
            try {
                key.extension().reconcileManagedPositions(key.instanceId());
            } catch (RuntimeException ex) {
                log.error("独立策略实例持仓监督失败 instanceId={} pluginCode={}",
                    key.instanceId(), key.extension().descriptor().code(), ex);
            }
        }
    }

    /** 将已关闭持仓周期的保护清理恢复委托给各策略；单个扩展失败不阻断其他策略。 */
    public boolean recoverClosedProtectionCleanup() {
        return forEach(StrategyRuntimeExtension::recoverClosedProtectionCleanup);
    }

    public void renewActiveRuntimeLeases() {
        forEach(extension -> {
            try {
                extension.renewActiveRuntimeLeases();
            } finally {
                renewEntryLeaseContexts(extension);
            }
        });
    }

    private void renewEntryLeaseContexts(StrategyRuntimeExtension extension) {
        for (Map.Entry<RuntimeKey, StrategyRuntimeInstanceContext> entry : instanceContexts.entrySet()) {
            if (entry.getKey().extension() == extension && !entry.getValue().renewEntryLeases()
                && entry.getValue().markComputeLeaseLossNotified()) {
                log.error("独立策略 COMPUTE 租约续期失败或已失效，实例必须停止新信号计算 instanceId={} pluginCode={}",
                    entry.getKey().instanceId(), extension.descriptor().code());
                try {
                    extension.onComputeLeaseLost(entry.getKey().instanceId());
                } catch (RuntimeException ex) {
                    log.error("通知策略扩展进入禁止新信号模式失败 instanceId={} pluginCode={}",
                        entry.getKey().instanceId(), extension.descriptor().code(), ex);
                }
            }
        }
    }

    public void stopAll() {
        forEach(extension -> {
            extension.stopAll();
            closeResolvedContexts(extension);
        });
    }

    private void closeResolvedContexts(StrategyRuntimeExtension extension) {
        Set<Long> unresolved;
        try {
            unresolved = extension.unresolvedInstanceIds();
        } catch (RuntimeException ex) {
            log.error("无法确认独立策略是否仍有未完成持仓事实，保留该扩展全部Runtime上下文 pluginCode={}",
                extension.descriptor().code(), ex);
            return;
        }
        closeContexts((key, context) -> key.extension() == extension
            && !unresolved.contains(key.instanceId()));
    }

    private void cleanupRejectedStart(StrategyRuntimeExtension extension, Long instanceId,
                                      RuntimeKey key, StrategyRuntimeInstanceContext context,
                                      RuntimeException originalFailure) {
        RuntimeException cleanupFailure = null;
        boolean stopped = false;
        try {
            extension.stopInstance(instanceId);
            stopped = true;
        } catch (RuntimeException ex) {
            cleanupFailure = ex;
        }
        if (stopped) {
            try {
                if (extension.unresolvedInstanceIds().contains(instanceId)) {
                    log.warn("独立策略 Runtime 启动未接管但仍有未完成持仓事实，保留实例上下文 instanceId={} pluginCode={}",
                        instanceId, extension.descriptor().code());
                } else {
                    closeContext(key, context);
                }
            } catch (RuntimeException ex) {
                log.error("无法确认独立策略启动失败后的持仓责任，保留实例上下文 instanceId={} pluginCode={}",
                    instanceId, extension.descriptor().code(), ex);
            }
        }
        if (cleanupFailure != null) {
            if (originalFailure != null) {
                originalFailure.addSuppressed(cleanupFailure);
            } else {
                throw new IllegalStateException("独立策略 Runtime 启动未接管，清理失败 instanceId=" + instanceId,
                    cleanupFailure);
            }
        }
    }

    private void closeContext(RuntimeKey key, StrategyRuntimeInstanceContext context) {
        if (instanceContexts.remove(key, context)) {
            context.close();
        }
    }

    private void closeContexts(BiPredicate<RuntimeKey, StrategyRuntimeInstanceContext> predicate) {
        RuntimeException failure = null;
        for (Map.Entry<RuntimeKey, StrategyRuntimeInstanceContext> entry : instanceContexts.entrySet()) {
            if (!predicate.test(entry.getKey(), entry.getValue())) {
                continue;
            }
            try {
                closeContext(entry.getKey(), entry.getValue());
            } catch (RuntimeException ex) {
                if (failure == null) {
                    failure = ex;
                } else {
                    failure.addSuppressed(ex);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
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

    private record RuntimeKey(StrategyRuntimeExtension extension, Long instanceId) {
    }
}
