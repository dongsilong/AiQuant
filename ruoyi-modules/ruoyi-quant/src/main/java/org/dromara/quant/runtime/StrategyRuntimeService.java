package org.dromara.quant.runtime;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeCredentialFactory;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.market.UserDataStreamHub;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.reconcile.TradingReconciliationService;
import org.dromara.quant.runtime.coordination.StrategyCredentialLifecycleEventService;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseRenewalService;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.execution.StrategyRuntimeExecutionService;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.MarketRuntime;
import org.dromara.quant.runtime.internal.StrategyRuntimeCalculations;
import org.dromara.quant.runtime.internal.StrategyRuntimeCallbacks;
import org.dromara.quant.runtime.lifecycle.StrategyRuntimeCredentialVersionRefreshService;
import org.dromara.quant.runtime.lifecycle.StrategyRuntimeDeletionGuardService;
import org.dromara.quant.runtime.lifecycle.StrategyRuntimeShutdownService;
import org.dromara.quant.runtime.lifecycle.StrategySymbolRuntimeToggleService;
import org.dromara.quant.runtime.market.StrategyEntryMarketDataService;
import org.dromara.quant.runtime.market.StrategyRuntimeContextService;
import org.dromara.quant.runtime.market.StrategyRuntimeDecisionService;
import org.dromara.quant.runtime.position.StrategyRuntimePositionService;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionService;
import org.dromara.quant.runtime.recovery.StrategyClosedProtectionCleanupRecoveryService;
import org.dromara.quant.runtime.recovery.StrategyManualCloseReservationRecoveryService;
import org.dromara.quant.runtime.recovery.StrategyRuntimeExecutionRecoveryService;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.runtime.telemetry.StrategyRuntimeTelemetryService;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetryHub;
import org.dromara.quant.strategy.*;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.strategy.spi.RealtimeCrossoverPolicy;
import org.dromara.quant.strategy.spi.StrategyRuntimeDefinitionSnapshot;
import org.dromara.quant.strategy.spi.StrategyRuntimeExtension;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceSnapshot;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 事件驱动策略运行时。
 * <p>运行时通过 MarketStreamHub 接收实时行情；仅在行情流不健康或成交价过期时，定时任务才低频查询最新成交价执行本地持仓保护。
 */
@Slf4j
@RequiredArgsConstructor
@Component
public class StrategyRuntimeService {
    private final StrategyRuntimeExecutionRecoveryService recoveryService;
    private final StrategyRuntimeProtectionService protectionService;
    private final StrategyRuntimeDecisionService decisionService;
    private final StrategyRuntimeExecutionService executionServiceCoordinator;
    private final StrategyRuntimePositionService positionService;
    private final StrategyRuntimeContextService contextService;
    /**
     * 量化模块配置。
     */
    private final QuantProperties properties;
    /** 用于跨节点串行化交易对暂停操作与开仓派单。 */
    /** 凭证身份变化的跨节点即时失效通知；数据库版本轮询作为消息丢失兜底。 */
    private final Set<Long> credentialLifecyclePending = ConcurrentHashMap.newKeySet();
    /**
     * 策略实例 Mapper。
     */
    private final QuantStrategyInstanceMapper instanceMapper;
    /**
     * 策略定义 Mapper。
     */
    private final QuantStrategyMapper strategyMapper;
    /**
     * 策略交易对 Mapper。
     */
    private final QuantStrategySymbolMapper strategySymbolMapper;
    /**
     * 交易凭证 Mapper。
     */
    private final QuantCredentialMapper credentialMapper;
    /**
     * 交易对 Mapper。
     */
    private final QuantSymbolMapper symbolMapper;
    /**
     * 持仓 Mapper。
     */
    /**
     * 策略插件注册表。
     */
    private final StrategyPluginRegistry pluginRegistry;
    private final StrategyRuntimeExtensionCoordinator runtimeExtensionCoordinator;
    private final StrategyRuntimeDeletionGuardService runtimeDeletionGuardService;
    private final StrategySymbolRuntimeToggleService strategySymbolRuntimeToggleService;
    /**
     * 交易所统一网关。
     */
    private final ExchangeGateway gateway;
    /** 同环境、同交易对共享的交易规则缓存；缓存失效不改变开仓风控判定。 */
    private final org.dromara.quant.exchange.ExchangeTradingRuleCache tradingRuleCache;
    /**
     * 公共行情流中心。
     */
    private final MarketStreamHub marketStreamHub;
    private final UserDataStreamHub userDataStreamHub;
    private final TradingReconciliationService reconciliationService;
    private final ExecutorService recoveryExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final StrategyRuntimeCallbacks callbacks = new StrategyRuntimeCallbacks(recoveryExecutor,
        this::requestRuntimeReconciliation, this::evaluateRecoveryExit);
    /**
     * 策略斜率结果 SSE 事件中心。
     */
    private final StrategySlopeTelemetryHub slopeTelemetryHub;
    /**
     * 策略运行租约服务。
     */
    private final StrategyRuntimeLeaseService leaseService;
    private final StrategyRuntimeShutdownService runtimeShutdownService;
    private final StrategyManualCloseReservationRecoveryService manualCloseReservationRecoveryService;
    private final StrategyCredentialLifecycleEventService credentialLifecycleEventService;
    private final StrategyClosedProtectionCleanupRecoveryService closedProtectionCleanupRecoveryService;
    private final StrategyRuntimeCredentialVersionRefreshService credentialVersionRefreshService;
    private final StrategyRuntimeLeaseRenewalService leaseRenewalService;
    /**
     * 同 K 线开仓保护服务。
     */
    /**
     * 策略持仓状态服务。
     */
    private final StrategyPositionStateService stateService;
    private final StrategyRuntimeTelemetryService runtimeTelemetryService;
    private final StrategyEntryMarketDataService entryMarketDataService;
    /**
     * 交易执行应用服务。
     */
    private final StrategyRuntimeExecutionCapability executionService;
    /**
     * 保护单服务。
     */
    private final StrategyProtectionCapability protectionOrderService;
    /**
     * PAPER 模拟交易服务。
     */
    /**
     * 执行记录服务。
     */
    /**
     * 交易通知服务。
     */
    /**
     * 用于执行需要数据库原子语义的 SQL 操作。
     */
    /**
     * 当前 JVM 节点正在运行的策略实例上下文。
     */
    private final Map<Long, ActiveRuntime> activeRuntimes = new ConcurrentHashMap<>();
    /** 同一凭证/交易对的 REST 本地保护价格查询单飞门禁。 */
    /** 同一策略交易对的实例初始化与运行开关更新使用同一把锁。 */
    private final ConcurrentHashMap<Long, Object> strategySymbolLocks = new ConcurrentHashMap<>();
    /**
     * Limit repeated blocked LIVE startup diagnostics to one per strategy per minute.
     */
    private final Map<Long, Long> nextLiveStreamOwnershipLogAt = new ConcurrentHashMap<>();

    /**
     * 读取正整数配置，非法时使用默认值。
     */
    private static int positiveInt(Object value, int fallback) {
        if (value instanceof Number number && number.intValue() > 0) {
            return number.intValue();
        }
        if (value != null) {
            try {
                int parsed = Integer.parseInt(String.valueOf(value));
                if (parsed > 0) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    /**
     * 在策略启动时校验保护参数范围，阻止非法比例进入下单链路。
     */
    private static void validateProtectionRatios(QuantStrategy strategy, QuantStrategySymbol symbol) {
        for (BigDecimal ratio : Arrays.asList(strategy.getDefaultStopLossRatio(), symbol.getStopLossRatio())) {
            if (ratio != null && (ratio.signum() <= 0 || ratio.compareTo(BigDecimal.ONE) >= 0)) {
                throw new IllegalArgumentException("默认/绑定止损比例必须 > 0 且 < 1");
            }
        }
    }

    /**
     * 确保指定策略实例拥有有效运行上下文和租约。
     */

    /**
     * 更新指定策略交易对的独立运行开关。等待当前开仓决策/派单临界区结束后再返回。
     */
    public void setStrategySymbolRuntimeEnabled(Long strategySymbolId, boolean enabled) {
        strategySymbolRuntimeToggleService.setRuntimeEnabled(strategySymbolId, enabled, activeRuntimes.values());
    }

    @PostConstruct
    public void subscribeCredentialLifecycleEvents() {
        credentialLifecycleEventService.start(this::scheduleCredentialLifecycleAction);
        manualCloseReservationRecoveryService.start(recoveryExecutor,
            () -> List.copyOf(activeRuntimes.keySet()), this::dispatchReservedManualClose);
    }

    /**
     * 只有预留事务提交后才广播命令，避免其他节点读取到尚未提交的执行记录。
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void publishManualCloseReservation( org.dromara.quant.execution.StrategyManualCloseReservedEvent event) {
        if (event == null || event.executionRecordId() == null) {
            return;
        }
        manualCloseReservationRecoveryService.publishAndConsumeLocally(event.executionRecordId());
    }

    /** 在凭证变更事务提交后广播给所有 JVM，并立即处理当前节点。 */
    public void invalidateCredentialAcrossNodes(Long credentialId) {
        if (credentialId == null) {
            return;
        }
        credentialLifecycleEventService.publishInvalidation(credentialId);
        scheduleCredentialLifecycleAction(credentialId, false);
    }

    /** 禁用凭证时广播保护模式切换，避免其他 JVM 继续使用旧凭证。 */
    public void disableCredentialAcrossNodes(Long credentialId) {
        if (credentialId == null) {
            return;
        }
        credentialLifecycleEventService.publishDisable(credentialId);
        scheduleCredentialLifecycleAction(credentialId, true);
    }

    private void scheduleCredentialLifecycleAction(Long credentialId, boolean disabled) {
        if (credentialId == null || !credentialLifecyclePending.add(credentialId)) {
            return;
        }
        try {
            recoveryExecutor.execute(() -> {
                try {
                    if (disabled) {
                        disableCredential(credentialId);
                    } else {
                        invalidateCredential(credentialId);
                    }
                } finally {
                    credentialLifecyclePending.remove(credentialId);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            credentialLifecyclePending.remove(credentialId);
            log.warn("凭证生命周期失效任务未能提交 credentialId={} executorShutdown={}", credentialId, recoveryExecutor.isShutdown());
        }
    }

    /**
     * Redis Pub/Sub 消息可能在节点断连期间丢失；每秒按凭证 Runtime 版本核对本地 Runtime。
     * 只查询 ID、Runtime 版本和状态，不读取或加载 API Key/Secret。
     */
    public void refreshActiveRuntimeCredentialVersions() {
        credentialVersionRefreshService.refresh(activeRuntimes.values(), this::scheduleCredentialLifecycleAction);
    }

    /**
     * 按配置周期发现/停止实例，并同步一次真实持仓；实时价格不在这里轮询。
     */
    public void supervise() {
        log.debug("策略运行时监督任务开始 runtimeEnabled={}", properties.getRuntime().isEnabled());
        if (!properties.getRuntime().isEnabled()) {
            stopAll();
            runtimeExtensionCoordinator.stopAll();
            recoverClosedProtectionCleanup();
            return;
        }
        List<QuantStrategyInstance> instances = new ArrayList<>(
            instanceMapper.selectList(new LambdaQueryWrapper<QuantStrategyInstance>().eq(QuantStrategyInstance::getStatus, "RUNNING")));
        // 停止开仓不等于停止已有持仓的保护，重启后仍恢复未平仓实例。
        Set<Long> discovered = new HashSet<>();
        instances.forEach(instance -> discovered.add(instance.getId()));
        appendDiscoveredInstances(instances, discovered,
            stateService.findUnclosed().stream().map(QuantStrategyPositionState::getInstanceId).toList(), true);
        // 独立策略使用自己的持仓/执行事实，不一定在公共 PositionState 中留下记录。
        appendDiscoveredInstances(instances, discovered, runtimeExtensionCoordinator.unresolvedInstanceIds(), false);
        log.debug("策略运行时监督任务发现运行/持仓保护实例数量={}", instances.size());
        Set<Long> activeIds = new HashSet<>();
        for (QuantStrategyInstance instance : instances) {
            try {
                if (ensureRuntime(instance)) {
                    activeIds.add(instance.getId());
                }
            } catch (TradingReconciliationService.SnapshotSupersededException ex) {
                // 快照被更新的私有流事实作废时，协调服务已安排只读重试；这不是策略执行故障。
                // 已存在的 Runtime 保持运行，尚未创建的 Runtime 留待下一轮监督重新初始化。
                if (activeRuntimes.containsKey(instance.getId())) {
                    activeIds.add(instance.getId());
                }
                log.warn("账户持仓快照已被更新事件覆盖，等待只读重试 instanceId={} credentialId={} message={}",
                    instance.getId(), instance.getCredentialId(), ex.getMessage());
            } catch (RuntimeException ex) {
                positionService.recordError(instance, ex);
            }
        }
        activeRuntimes.keySet().removeIf(id -> {
            if (!activeIds.contains(id)) {
                ActiveRuntime runtime = activeRuntimes.remove(id);
                runtimeShutdownService.closeRuntime(runtime);
                return true;
            }
            return false;
        });
        // 扩展 Runtime 仅清理本轮数据库发现集合之外的实例；初始化暂时失败不代表实例已失效。
        runtimeExtensionCoordinator.retainOnly(discovered);
        recoverClosedProtectionCleanup();
    }

    private void appendDiscoveredInstances(List<QuantStrategyInstance> instances, Set<Long> discovered,
                                           Collection<Long> instanceIds, boolean stoppedOnly) {
        List<Long> newIds = instanceIds.stream().filter(discovered::add).toList();
        if (newIds.isEmpty()) {
            return;
        }
        Map<Long, QuantStrategyInstance> byId = new HashMap<>();
        for (QuantStrategyInstance instance : instanceMapper.selectByIds(newIds)) {
            byId.put(instance.getId(), instance);
        }
        // 保持两类恢复来源原有的优先顺序及状态条件，即使实例记录已缺失也保留发现事实。
        for (Long instanceId : newIds) {
            QuantStrategyInstance instance = byId.get(instanceId);
            if (instance != null && (!stoppedOnly || "STOPPED".equals(instance.getStatus()))) {
                instances.add(instance);
            }
        }
    }

    /**
     * 凭证被删除或交易身份发生变化后，立即关闭本节点引用旧凭证的 Runtime。
     * 关闭流程会等待已提交的保护/平仓任务，不会取消可能已发送的交易请求。
     */
    public void invalidateCredential(Long credentialId) {
        if (credentialId == null) {
            return;
        }
        runtimeExtensionCoordinator.invalidateCredential(credentialId);
        for (Map.Entry<Long, ActiveRuntime> entry : activeRuntimes.entrySet()) {
            ActiveRuntime runtime = entry.getValue();
            if (runtime != null && Objects.equals(runtime.credential.getId(), credentialId)
                && activeRuntimes.remove(entry.getKey(), runtime)) {
                if (runtime.position != null || runtime.hasPendingAction()) {
                    log.error("交易凭证已变更/删除，旧 Runtime 停止继续访问交易所；现有持仓需由新凭证核实 instanceId={} credentialId={} symbol={}",
                        runtime.instance.getId(), credentialId, runtime.symbol.getSymbol());
                }
                runtimeShutdownService.closeRuntime(runtime);
            }
        }
    }

    /**
     * 凭证被禁用时停止开仓，但不丢弃仍有持仓或未决动作的本地保护上下文。
     */
    public void disableCredential(Long credentialId) {
        if (credentialId == null) {
            return;
        }
        runtimeExtensionCoordinator.disableCredential(credentialId);
        QuantCredential latestCredential = credentialMapper.selectById(credentialId);
        for (Map.Entry<Long, ActiveRuntime> entry : activeRuntimes.entrySet()) {
            ActiveRuntime runtime = entry.getValue();
            if (runtime == null || !Objects.equals(runtime.credential.getId(), credentialId)) {
                continue;
            }
            boolean retainForRecovery;
            synchronized (runtime) {
                if (latestCredential != null) {
                    runtime.credential = latestCredential;
                }
                runtime.runtimeEnabled = false;
                runtime.protectionOnly = true;
                retainForRecovery = runtime.position != null || runtime.hasPendingAction()
                    || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired())
                        || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery())
                        || "PROTECTION_CLEANUP".equals(runtime.state.getStatus()));
            }
            if (!retainForRecovery && activeRuntimes.remove(entry.getKey(), runtime)) {
                runtimeShutdownService.closeRuntime(runtime);
            }
        }
    }

    /**
     * 策略定义删除前检查实例是否仍有持仓、待确认执行或独立扩展恢复事实。
     * 扩展事实查询失败时向上抛出，调用方必须拒绝删除，不能丢失持仓管理责任。
     */
    public boolean hasUnresolvedPositionFacts(Set<Long> instanceIds) {
        if (instanceIds == null || instanceIds.isEmpty()) {
            return false;
        }
        return runtimeDeletionGuardService.hasUnresolvedPositionFacts(instanceIds,
            runtimeExtensionCoordinator.unresolvedInstanceIds(), activeRuntimes);
    }

    public boolean hasUnresolvedPositionFacts(Set<Long> instanceIds, String pluginCode) {
        return runtimeDeletionGuardService.hasUnresolvedPositionFacts(instanceIds, pluginCode, activeRuntimes);
    }

    /** 删除策略定义前同时按策略身份检查历史执行与保护事实，避免实例 ID 缺失时漏检。 */
    public boolean hasUnresolvedPositionFacts(Set<Long> instanceIds, String pluginCode, Long strategyId) {
        return runtimeDeletionGuardService.hasUnresolvedPositionFacts(instanceIds, pluginCode, strategyId, activeRuntimes);
    }

    /**
     * 策略实例停止或绑定失效时立即禁止新开仓；已有持仓和未决动作继续保留保护 Runtime。
     */
    public void invalidateInstance(Long instanceId) {
        if (instanceId == null) {
            return;
        }
        runtimeExtensionCoordinator.stopInstance(instanceId);
        QuantStrategyInstance instance = instanceMapper.selectById(instanceId);
        if (instance == null || instance.getStrategySymbolId() == null) {
            invalidateInstanceRuntime(instanceId);
            return;
        }
        Object symbolLock = strategySymbolLocks.computeIfAbsent(instance.getStrategySymbolId(), ignored -> new Object());
        synchronized (symbolLock) {
            invalidateInstanceRuntime(instanceId);
        }
    }

    private void invalidateInstanceRuntime(Long instanceId) {
        ActiveRuntime runtime = activeRuntimes.get(instanceId);
        if (runtime == null) {
            return;
        }
        boolean retainForRecovery;
        synchronized (runtime.entryDispatchLock) {
            synchronized (runtime) {
                runtime.runtimeEnabled = false;
                runtime.protectionOnly = true;
                retainForRecovery = runtime.position != null || runtime.hasPendingAction()
                    || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired())
                        || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery())
                        || "PROTECTION_CLEANUP".equals(runtime.state.getStatus()));
            }
        }
        if (!retainForRecovery && activeRuntimes.remove(instanceId, runtime)) {
            runtimeShutdownService.closeRuntime(runtime);
        }
    }
    /**
     * 已关闭周期的保护单清理不能依赖 ActiveRuntime；STOPPED 实例也必须能够从持久化状态恢复。
     */
    private void recoverClosedProtectionCleanup() {
        closedProtectionCleanupRecoveryService.recover(recoveryExecutor, activeRuntimes::containsKey);
    }

    /**
     * 按配置间隔恢复运行实例的持仓事实；同一凭证的实例共享账户级快照。
     */
    public void reconcileRunningPositions() {
        runtimeExtensionCoordinator.reconcileManagedPositions();
        activeRuntimes.values().forEach(runtime -> recoveryService.requestReconciliation(callbacks, runtime));
    }
    public void checkStaleMarketProtectionPrices() {
        decisionService.checkStaleMarketProtectionPrices(callbacks, activeRuntimes.values());
    }

    public void renewActiveRuntimeLeases() {
        leaseRenewalService.renew(activeRuntimes.values());
    }

    /**
     * 确保指定策略实例拥有有效运行上下文和租约。
     * FIXED: 策略/凭证/交易对被停用但存在未平仓持仓时，进入保护模式而不是完全停止。
     */
    private boolean configureEntryMaMarket(ActiveRuntime runtime) {
        try {
            entryMarketDataService.configure(runtime, runtimeToEvaluate -> decisionService.scheduleEntryMaRecoveryEvaluation(callbacks, runtimeToEvaluate));
            return true;
        } catch (RuntimeException ex) {
            retainPositionManagementAfterEntryFailure(runtime, ex);
            return false;
        }
    }

    private void onEntryMaMarketEvent(ActiveRuntime runtime, ExchangeGateway.MarketEvent event) {
        entryMarketDataService.onEntryMaMarketEvent(runtime, event, runtimeToEvaluate -> decisionService.scheduleEntryMaRecoveryEvaluation(callbacks, runtimeToEvaluate));
    }

    private boolean ensureRuntime(QuantStrategyInstance instance) {
        Long strategySymbolId = instance.getStrategySymbolId();
        if (strategySymbolId == null) return ensureRuntimeLocked(instance);
        Object symbolLock = strategySymbolLocks.computeIfAbsent(strategySymbolId, ignored -> new Object());
        synchronized (symbolLock) {
            return ensureRuntimeLocked(instance);
        }
    }

    private boolean ensureRuntimeLocked(QuantStrategyInstance instance) {
        QuantStrategy strategy = strategyMapper.selectById(instance.getStrategyId());
        QuantStrategySymbol strategySymbol = strategySymbolMapper.selectById(instance.getStrategySymbolId());
        QuantCredential credential = credentialMapper.selectById(instance.getCredentialId());
        if (strategy == null || strategySymbol == null || credential == null) {
            stopInactiveRuntime(instance.getId());
            return false;
        }
        QuantSymbol symbol = symbolMapper.selectById(strategySymbol.getSymbolId());
        if (symbol == null) {
            stopInactiveRuntime(instance.getId());
            return false;
        }

        StrategyPlugin plugin = pluginRegistry.require(strategy.getPluginCode());
        boolean tradingAllowed =
            "RUNNING".equals(instance.getStatus()) && "1".equals(strategy.getStatus())
                && "0".equals(strategySymbol.getStatus()) && !Boolean.FALSE.equals(strategySymbol.getRuntimeEnabled())
                && "0".equals(credential.getStatus()) && "0".equals(symbol.getStatus())
                && (!"PAPER".equalsIgnoreCase(credential.getRunMode()) || properties.getPaper().isEnabled());

        if (runtimeExtensionCoordinator.isRuntimeExtension(plugin)) {
            Map<String, Object> params = mergedParams(strategy, strategySymbol);
            StrategyRuntimeInstanceSnapshot instanceSnapshot = new StrategyRuntimeInstanceSnapshot(
                instance.getId(), instance.getStrategyId(), instance.getStrategySymbolId(), instance.getCredentialId());
            StrategyRuntimeDefinitionSnapshot strategySnapshot = new StrategyRuntimeDefinitionSnapshot(
                strategy.getId(), strategy.getPluginCode(), strategy.getDefaultLeverage(), strategy.getDefaultMarginMode());
            runtimeExtensionCoordinator.validateRuntimeExtension(plugin, params);
            StrategyRuntimeExtension.RuntimeAdmission admission =
                new StrategyRuntimeExtension.RuntimeAdmission(tradingAllowed, true);
            if (!runtimeExtensionCoordinator.hasRuntimeContext(plugin, instance.getId())) {
                runtimeExtensionCoordinator.recoverBeforeAdmission(plugin, instanceSnapshot, strategySnapshot, params);
                Optional<StrategyRuntimeExtension.RuntimeAdmission> inspectedAdmission =
                    ((StrategyRuntimeExtension) plugin).inspectRuntimeAdmission(instance.getId(), tradingAllowed);
                if (inspectedAdmission.isEmpty()) {
                    log.debug("策略扩展实例事实不满足Runtime启动准入，拒绝创建上下文 instanceId={} pluginCode={}",
                        instance.getId(), plugin.descriptor().code());
                    return false;
                }
                admission = inspectedAdmission.get();
            }
            java.util.function.Supplier<? extends AutoCloseable> accountStreamFactory = null;
            if (!"PAPER".equalsIgnoreCase(credential.getRunMode()) && !userDataStreamHub.hasLocalStream(credential.getId())) {
                if ("LIVE".equalsIgnoreCase(credential.getRunMode())
                    && !userDataStreamHub.hasLiveStreamOwnership(credential.getId())) {
                    return false;
                }
                // 独立 Runtime 不经过下方公共 Runtime 的订阅分支，必须由公共协调器托管账户私有流，
                // 否则余额/持仓缓存不会初始化，交易准备将持续停留在 BALANCE_SNAPSHOT。
                accountStreamFactory = () -> userDataStreamHub.subscribe(credential, event -> { });
            }
            return runtimeExtensionCoordinator.ensureRuntime(plugin, instanceSnapshot, strategySnapshot, params, admission, accountStreamFactory);
        }

        QuantStrategyPositionState existingState = stateService.findByInstance(instance.getId());
        boolean hasOpenPosition = hasPositionManagementFacts(existingState);

        if (!hasOpenPosition && !tradingAllowed) {
            stopInactiveRuntime(instance.getId());
            return false;
        }
        boolean protectionOnly = !tradingAllowed && hasOpenPosition;

        // The account-level private-stream lease is established independently by the LIVE
        // supervisor. A strategy on a non-owner node must not start or hold a position lease.
        // During startup the owner may not exist yet; retry at the next supervision tick.
        if ("LIVE".equalsIgnoreCase(credential.getRunMode()) && !userDataStreamHub.hasLiveStreamOwnership(credential.getId())) {
            long now = System.currentTimeMillis();
            Long nextLogAt = nextLiveStreamOwnershipLogAt.get(instance.getId());
            if (nextLogAt == null || now >= nextLogAt) {
                nextLiveStreamOwnershipLogAt.put(instance.getId(), now + 60_000L);
                log.warn("LIVE策略尚未建立本节点私有数据流租约，暂不启动行情订阅 instanceId={} credentialId={} symbol={}：请检查LivePositionStreamTriggers租约与私有WS连接", instance.getId(), credential.getId(),
                 symbol.getSymbol());
            }
            return false;
        }
        nextLiveStreamOwnershipLogAt.remove(instance.getId());

        ActiveRuntime existingRuntime = activeRuntimes.get(instance.getId());
        boolean runtimeAlreadyActive = existingRuntime != null && existingRuntime.matches(strategy.getPluginCode(), symbol.getSymbol(), strategySymbol.getIntervalCode(), credential.getId());
        // Check only before creating a runtime. Existing runtimes must remain alive to recover pending exchange actions.
        if (!runtimeAlreadyActive && !"PAPER".equalsIgnoreCase(credential.getRunMode())
            && !protectionOrderService.recoverDispatchBeforeStrategyStart(credential.getId(), symbol.getSymbol())) {
            return false;
        }

        StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot = leaseService.acquireOrRenewSnapshot(
            instance.getId(), credential.getId(), symbol.getSymbol(), credential.getCredentialRuntimeVersion());
        if (leaseSnapshot == null) {
            log.warn("策略运行时获取租约失败 instanceId={} credentialId={} symbol={}", instance.getId(), credential.getId(), symbol.getSymbol());
            stopInactiveRuntime(instance.getId());
            return false;
        }

        ActiveRuntime current = activeRuntimes.get(instance.getId());
        if (current != null && current.matches(strategy.getPluginCode(), symbol.getSymbol(), strategySymbol.getIntervalCode(), credential.getId())) {
            synchronized (current) {
                Map<String, Object> refreshed = mergedParams(strategy, strategySymbol);
                current.plugin.validateConfig(refreshed);
                validateProtectionRatios(strategy, strategySymbol);
                current.instance = instance;
                current.strategy = strategy;
                current.strategySymbol = strategySymbol;
                current.runtimeEnabled = !Boolean.FALSE.equals(strategySymbol.getRuntimeEnabled());
                current.credential = credential;
                current.params = refreshed;
                current.protectionOnly = protectionOnly;
                    current.updateLeaseSnapshot(leaseSnapshot);
            }
            if (configureEntryMaMarket(current)) {
                prepareTrading(current);
            }
            resumeRecoveryIfNeeded(current);
            return true;
        }
        if (current != null) {
            runtimeShutdownService.closeRuntime(current);
            activeRuntimes.remove(instance.getId(), current);
            leaseSnapshot = leaseService.acquireOrRenewSnapshot(instance.getId(), credential.getId(), symbol.getSymbol(), credential.getCredentialRuntimeVersion());
            if (leaseSnapshot == null) return false;
        }

        Map<String, Object> params = mergedParams(strategy, strategySymbol);
        plugin.validateConfig(params);
        validateProtectionRatios(strategy, strategySymbol);
        MarketRuntime initialMarket = loadInitialMarket(credential.getRunMode(), symbol.getSymbol(), strategySymbol.getIntervalCode(), params,
            StrategyRuntimeContextService.referenceKlineLookbackBars(plugin, params),
            plugin instanceof RealtimeCrossoverPolicy policy ? policy : null);
        ActiveRuntime runtime = new ActiveRuntime(instance, strategy, strategySymbol, credential, symbol, plugin, params,
            initialMarket);
        runtime.protectionOnly = protectionOnly;
        runtime.updateLeaseSnapshot(leaseSnapshot);
        runtime.protectionRule = "PAPER".equalsIgnoreCase(credential.getRunMode()) ? null :
            tradingRuleCache.get(credential.getRunMode(), ExchangeCredentialFactory.from(credential), symbol.getSymbol());
        if (!"PAPER".equalsIgnoreCase(credential.getRunMode()) && runtime.protectionRule == null) {
            throw new IllegalStateException("交易规则未就绪，拒绝启动策略");
        }
        runtime.state = stateService.findByInstance(instance.getId());
        List<ExchangeGateway.PositionSnapshot> startupPositionSnapshot = "PAPER".equalsIgnoreCase(credential.getRunMode()) ? null :
            reconciliationService.runtimePositionSnapshot(credential).stream()
                .filter(snapshot -> snapshot != null && symbol.getSymbol().equalsIgnoreCase(snapshot.symbol())).toList();
        runtime.position = positionService.loadPosition(credential, symbol.getSymbol(), ExchangeCredentialFactory.from(credential), startupPositionSnapshot);
        if (StrategyRuntimePositionService.isExternalPosition(runtime, runtime.position)) {
            if (!runtime.hasPendingAction()) {
                log.info("交易对存在非本轮持仓，暂缓启动 instanceId={} symbol={}", instance.getId(), symbol.getSymbol());
                return false;
            }
            // 未确认的开仓只能由原订单的成交证据恢复归属。
            runtime.position = null;
        }
        runtime.markPositionFactsVerified();
        recoveryService.schedulePositionFactsRefresh(callbacks, runtime, runtime.positionFactsVerifiedAt());
        if (runtime.position == null && runtime.state != null && !runtime.hasPendingAction()
            && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery())
                || "PROTECTION_CLEANUP".equals(runtime.state.getStatus()))) {
            // protectionCleanupPending 是内存字段；从持久化状态重建，防止重启后丢失保护单清理重试。
            runtime.protectionCleanupPending = true;
        }
        if (runtime.position != null && runtime.state == null) {
            runtime.state = positionService.recoverState(runtime);
        }
        if (runtime.position != null && !contextService.hasFrozenProtectionFacts(runtime)) {
            runtime.state.setProtectionRecoveryRequired(true);
            runtime.state.setProtectionUnsafeRecovery(true);
            runtime.state.setRecoveryRequired(true);
            runtime.state.setUnsafeRecovery(true);
            stateService.save(runtime.state);
            stateService.updateProtectionRecoveryState(runtime.state.getId(), true, true);
            runtime.instance.setLastError("既有持仓冻结参数/首次止盈事实不完整，保留现有委托，需人工核查");
            instanceMapper.updateById(runtime.instance);
            log.error("既有持仓保护事实不完整，保留现有委托，需人工核查 instanceId={}", instance.getId());
        }
        try {
            boolean entryMarketConfigured;
            synchronized (runtime) {
                executionService.retainPreparationForRuntime(runtime.credential.getId(), runtime.symbol.getSymbol(), runtime);
                activeRuntimes.put(instance.getId(), runtime);
                if (runtimeTelemetryService.supports(runtime.plugin)) {
                    slopeTelemetryHub.registerRuntime(runtime.strategy.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                        runtime.strategySymbol.getIntervalCode(), runtime.instance.getId());
                }
                if (runtime.position != null) {
                    protectionService.ensureHardStop(callbacks, runtime);
                }
                runtime.subscription = marketStreamHub.subscribe(credential.getRunMode(), symbol.getSymbol(), strategySymbol.getIntervalCode(), event -> decisionService.onMarketEvent(callbacks, runtime,
            event), ready -> {
                runtime.marketStreamReady = ready;
                if (!ready && "CONNECTED".equals(runtime.marketStreamStatus)) {
                    runtime.marketStreamStatus = "CONNECTING";
                }
            });
                entryMarketConfigured = configureEntryMaMarket(runtime);
                if (!"PAPER".equalsIgnoreCase(credential.getRunMode())) {
                    runtime.userSubscription = userDataStreamHub.subscribe(credential, event -> {
                        if (event != null && recoveryService.affectsRuntimePositionFacts(runtime, event)) {
                            runtime.invalidatePositionFacts();
                            protectionService.invalidateEntryProtectionCleanup(runtime);
                            reconciliationService.invalidateRuntimePositionSnapshot(credential.getId());
                            recoveryService.requestReconciliation(callbacks, runtime, "ORDER_TRADE_UPDATE".equalsIgnoreCase(event.eventType()));
                        }
                    });
                }
            }
            if (entryMarketConfigured) {
                prepareTrading(runtime);
            }
        } catch (RuntimeException ex) {
            // 必需的行情、账户订阅等初始化失败时，不保留半初始化的 Runtime。
            activeRuntimes.remove(instance.getId(), runtime);
            try {
                runtimeShutdownService.closeRuntime(runtime);
            } catch (RuntimeException cleanupError) {
                ex.addSuppressed(cleanupError);
            }
            throw ex;
        }
        resumeRecoveryIfNeeded(runtime);
        protectionService.warmEntryProtectionCleanupIfReady(callbacks, runtime);
        log.info("策略运行时已启动 instanceId={} strategy={} plugin={} symbol={} interval={} mode={} protectionOnly={}", instance.getId(), strategy.getStrategyName(),
                strategy.getPluginCode(), symbol.getSymbol(), strategySymbol.getIntervalCode(), credential.getRunMode(), protectionOnly);
        return true;
    }

    /**
     * 对持久化的恢复阻断立即触发账户事实对账，不能只等待后续行情事件。
     * 空仓时恢复内存中的保护单清理重试标志；真正解除阻断仍须通过交易所核实。
     */
    private void resumeRecoveryIfNeeded(ActiveRuntime runtime) {
        boolean recoveryNeeded;
        synchronized (runtime) {
            if (runtime.closed || runtime.state == null) {
                return;
            }
            // Runtime 重建后从持久化来源恢复保护降级标志，确保保护同步成功时能够清除本来源门禁。
            runtime.protectionDegraded = runtime.protectionDegraded
                || Boolean.TRUE.equals(runtime.state.getProtectionRecoveryRequired())
                || Boolean.TRUE.equals(runtime.state.getProtectionUnsafeRecovery());
            recoveryNeeded = runtime.hasPendingAction()
                || Boolean.TRUE.equals(runtime.state.getRecoveryRequired())
                || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery())
                || "PROTECTION_CLEANUP".equals(runtime.state.getStatus());
            if (recoveryNeeded && runtime.position == null && !runtime.hasPendingAction()) {
                runtime.protectionCleanupPending = true;
            }
        }
        if (recoveryNeeded) {
            recoveryService.requestReconciliation(callbacks, runtime);
        }
    }

    /**
     * 在首次决策前确认账户模式、杠杆和交易对规则均已准备完成。
     */
    private void prepareTrading(ActiveRuntime runtime) {
        // FIXED: 保护模式不准备新交易设置。
        if (runtime.protectionOnly) {
            return;
        }
        if (!"PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
            try {
                int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
                executionService.prepareOpenForRuntime(runtime.credential.getId(), runtime.symbol.getSymbol(), leverage, StrategyRuntimeCalculations.effectiveMarginMode(runtime));
            } catch (RuntimeException ex) {
                retainPositionManagementAfterEntryFailure(runtime, ex);
                return;
            }
        }
        runtime.entrySetupBlocked = false;
    }

    private static boolean hasPositionManagementFacts(QuantStrategyPositionState state) {
        return state != null && !"CLOSED".equals(state.getStatus())
            && (state.getPositionQty() != null && state.getPositionQty().signum() > 0
                || state.getPendingAction() != null || "PROTECTION_CLEANUP".equals(state.getStatus()));
    }

    private void retainPositionManagementAfterEntryFailure(ActiveRuntime runtime, RuntimeException failure) {
        synchronized (runtime) {
            if (runtime.position == null && !hasPositionManagementFacts(runtime.state)) {
                throw failure;
            }
            runtime.entrySetupBlocked = true;
        }
        log.warn("开仓准备暂不可用，保留持仓保护和恢复，等待下一轮监督 instanceId={} credentialId={} symbol={} errorType={}",
            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), failure.getClass().getSimpleName());
    }

    /**
     * 停止禁用、失效或失去租约的策略 Runtime。
     */
    private void stopInactiveRuntime(Long instanceId) {
        ActiveRuntime runtime = activeRuntimes.remove(instanceId);
        if (runtime != null) {
            runtimeShutdownService.closeRuntime(runtime);
        }
    }

    /**
     * 为策略遥测持续采集插件声明的市场数据；是否参与开仓过滤由插件市场数据能力决定。
     */

    /** 只更新 1 分钟均线行情，不驱动策略开平仓。 */

    /** Runtime订阅者消费事件后的低频诊断；不参与行情状态或开仓门禁判定。 */

    public boolean dispatchReservedManualClose(Long instanceId, Long executionRecordId) {
        return executionServiceCoordinator.dispatchReservedManualClose(callbacks, instanceId, executionRecordId,
            activeRuntimes.get(instanceId));
    }

    /**
     * 加载 Runtime 启动所需的初始 K 线和价格快照。
     */
    private MarketRuntime loadInitialMarket(String runMode, String symbol, String interval, Map<String, Object> params, int referenceKlineLookbackBars) {
        return loadInitialMarket(runMode, symbol, interval, params, referenceKlineLookbackBars, null);
    }

    private MarketRuntime loadInitialMarket(String runMode, String symbol, String interval, Map<String, Object> params,
                                            int referenceKlineLookbackBars, RealtimeCrossoverPolicy policy) {
        var window = policy == null ? null : policy.newWindow(interval);
        boolean requireSlopeReference = referenceKlineLookbackBars > 0;
        int minimumHistoryBars = requireSlopeReference && "1m".equalsIgnoreCase(interval) ? 8 : referenceKlineLookbackBars + 1;
        if (policy != null) {
            minimumHistoryBars = policy.requiredCloses() + 1;
        }
        int limit = Math.max(minimumHistoryBars, positiveInt(params.get("historyLimit"), 50));
        List<ExchangeGateway.Kline> history = "TESTNET".equalsIgnoreCase(runMode) ? gateway.queryKlines(runMode, symbol, interval, limit) : gateway.queryKlines(symbol, interval,
            limit);
        if (requireSlopeReference && (history == null || history.size() < referenceKlineLookbackBars + 1)) {
            throw new IllegalStateException("策略参考K线不足，等待历史预热: symbol=" + symbol + " interval=" + interval);
        }
        history = history.stream().sorted(java.util.Comparator.comparing(ExchangeGateway.Kline::openTime)).toList();
        MarketRuntime runtime = MarketRuntime.fromHistory(history, window);
        if (requireSlopeReference) {
            BigDecimal reference = runtime.previousKlineOpenPrice(referenceKlineLookbackBars);
            if (reference == null || reference.signum() <= 0) {
                throw new IllegalStateException("策略参考K线价格无效，等待历史预热: symbol=" + symbol);
            }
            for (int i = history.size() - referenceKlineLookbackBars; i < history.size(); i++) {
                if (!history.get(i - 1).closeTime().plusMillis(1).equals(history.get(i).openTime())) {
                    throw new IllegalStateException("策略参考K线不连续，等待历史补偿: symbol=" + symbol);
                }
            }
        }
        return runtime;
    }

    /** Persist the peak from the same fresh mark-price return-rate samples shown in the terminal. */

    /** 仅在极值状态成功持久化后推送，避免终端显示未落库的峰值。 */

    /**
     * 合并策略默认参数与交易对级参数覆盖。
     */
    private Map<String, Object> mergedParams(QuantStrategy strategy, QuantStrategySymbol symbol) {
        Map<String, Object> result = new HashMap<>(contextService.parseParams(strategy.getParamsJson()));
        result.putAll(contextService.parseParams(symbol.getParamsJson()));
        return result;
    }

    /**
     * 停止当前节点的全部策略 Runtime。
     */
    @PreDestroy
    public void destroy() {
        credentialLifecycleEventService.close();
        manualCloseReservationRecoveryService.close();
        stopAll();
        runtimeExtensionCoordinator.stopAll();
        recoveryExecutor.shutdownNow();
        leaseRenewalService.close();
    }

    /**
     * 关闭运行实例并释放订阅、租约和调度资源。
     */
    private void stopAll() {
        activeRuntimes.values().forEach(runtimeShutdownService::closeRuntime);
        activeRuntimes.clear();
    }

    private void requestRuntimeReconciliation(ActiveRuntime runtime) {
        recoveryService.requestReconciliation(callbacks, runtime);
    }

    private void evaluateRecoveryExit(ActiveRuntime runtime, StrategyContext context, boolean forceHardStop) {
        executionServiceCoordinator.evaluateExit(callbacks, runtime, context, forceHardStop);
    }
}
