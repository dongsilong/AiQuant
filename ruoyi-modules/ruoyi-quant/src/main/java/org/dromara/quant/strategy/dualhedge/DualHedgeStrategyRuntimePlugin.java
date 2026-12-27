package org.dromara.quant.strategy.dualhedge;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeTradingAccess;
import org.dromara.quant.market.AccountBalanceCache;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.strategy.StrategyDescriptor;
import org.dromara.quant.strategy.spi.StrategyRuntimeExtension;
import org.dromara.quant.strategy.spi.StrategyRuntimeDefinitionSnapshot;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceSnapshot;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeEntryRoundFactory;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeOpenReservationConsumer;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeRuntimeRecoveryCoordinator;
import org.dromara.quant.strategy.dualhedge.hedge.service.HedgeProtectionCleanupRecoveryService;
import org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeRoundService;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Arrays;
import java.util.List;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 双向实时斜率策略的生产 Runtime 插件。
 *
 * <p>插件只编排实例生命周期和信号快照；开仓必须经双腿轮次、OPEN RESERVED 与统一执行账本。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DualHedgeStrategyRuntimePlugin implements DualHedgeStrategyPlugin {
    private static final StrategyDescriptor DESCRIPTOR = new StrategyDescriptor(
        DualHedgeSlopeSignalEvaluator.CODE, "1.0", "双向实时斜率策略",
        Map.of("entryAngleDegrees", BigDecimal.valueOf(45), "marginRatio", new BigDecimal("0.10")));

    private final StrategyRuntimeLeaseService leaseService;
    private final StrategyRuntimeTradingAccess executionService;
    private final QuantStrategySymbolMapper strategySymbolMapper;
    private final QuantSymbolMapper symbolMapper;
    private final DualHedgeSignalSession signalSession;
    private final DualHedgeEntryRoundFactory entryRoundFactory;
    private final DualHedgeOpenReservationConsumer openReservationConsumer;
    private final DualHedgePositionMonitorSession positionMonitorSession;
    private final QuantStrategyHedgeRoundService roundService;
    private final DualHedgeRuntimeRecoveryCoordinator recoveryCoordinator;
    private final HedgeProtectionCleanupRecoveryService protectionCleanupRecoveryService;
    private final DualHedgeRuntimeAdmissionFactsService admissionFactsService;
    private final Map<Long, RuntimeHandle> runtimes = new ConcurrentHashMap<>();
    private final AdmissionWarningGate admissionWarnings = new AdmissionWarningGate();
    private org.springframework.core.task.TaskExecutor entryExecutor = new org.springframework.core.task.SyncTaskExecutor();

    @org.springframework.beans.factory.annotation.Autowired
    public void setEntryExecutor(
        @org.springframework.beans.factory.annotation.Qualifier("quantHedgeEntryExecutor") org.springframework.core.task.TaskExecutor executor) {
        this.entryExecutor = executor;
    }

    @Override
    public StrategyDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public void validateConfig(Map<String, Object> params) {
        DualHedgeSlopeSignalEvaluator.entryAngleDegrees(params);
        DualHedgeSlopeSignalEvaluator.marginRatio(params);
    }

    @Override
    public Optional<DualHedgeSlopeSignalEvaluator.LiveEvaluation> evaluateDualEntry(
        String interval, Instant klineOpenTime, BigDecimal currentPrice,
        BigDecimal referenceOpenPrice, Map<String, Object> params) {
        return DualHedgeSlopeSignalEvaluator.evaluateLive(
            interval, klineOpenTime, currentPrice, referenceOpenPrice, params);
    }

    @Override
    public Optional<RuntimeAdmission> inspectRuntimeAdmission(Long instanceId, boolean tradingAllowed) {
        boolean recovering = recoveryCoordinator.isRecoveryInProgress(instanceId);
        var facts = admissionFactsService.inspect(instanceId);
        var admission = facts.runtimeAdmission(tradingAllowed);
        if (recovering || recoveryCoordinator.isRecoveryInProgress(instanceId)) {
            // Never grant fresh entry during an overlapping recovery. An independently confirmed
            // position-management admission still permits the local protection monitor to start.
            return admission.filter(candidate -> !candidate.allowNewEntries());
        }
        if (admission.isEmpty() && facts.classification() != DualHedgeRuntimeAdmissionFactsService.Classification.CLEAR) {
            if (!admissionWarnings.shouldLog(instanceId, admissionFingerprint(facts, tradingAllowed), System.nanoTime())) {
                return admission;
            }
            var longPosition = facts.longPosition();
            var shortPosition = facts.shortPosition();
            log.warn("双向策略Runtime启动暂缓 instanceId={} classification={} tradingAllowed={} longState={} shortState={} unfinishedRounds={} unresolvedExecutions={}",
                instanceId, facts.classification(), tradingAllowed,
                longPosition == null ? null : longPosition.getStatus(), shortPosition == null ? null : shortPosition.getStatus(),
                facts.unfinishedRounds().size(), facts.unresolvedExecutions().size());
        } else {
            admissionWarnings.clear(instanceId);
        }
        return admission;
    }

    // Log identity changes immediately. Exclude retry counters and timestamps that
    // advance every scheduler pass without changing the admission decision.
    static Object admissionFingerprint(DualHedgeRuntimeAdmissionFactsService.Inspection facts, boolean tradingAllowed) {
        return Arrays.asList(facts.classification(), tradingAllowed,
            positionWarningIdentity(facts.longPosition()), positionWarningIdentity(facts.shortPosition()),
            facts.unfinishedRounds().stream().map(round -> Arrays.asList(round.getId(), round.getVersion(),
                round.getCredentialId(), round.getStrategyId(), round.getSymbol(), round.getStatus(),
                round.getLongPositionId(), round.getLongLegStatus(), round.getShortPositionId(), round.getShortLegStatus(),
                round.getLongIdempotencyKey(), round.getLongClientOrderId(),
                round.getShortIdempotencyKey(), round.getShortClientOrderId()))
                .collect(java.util.stream.Collectors.toSet()),
            facts.unresolvedExecutions().stream().map(record -> Arrays.asList(record.getId(),
                record.getExecutionStatus(), record.getExchangeOrderStatus(), record.getExchangeOrderId(),
                record.getCredentialId(), record.getStrategyId(), record.getStrategyInstanceId(),
                record.getSymbol(), record.getOperationType(), record.getPositionId(), record.getPositionCycleKey(),
                record.getIdempotencyKey(), record.getClientOrderId(), record.getErrorMessage()))
                .collect(java.util.stream.Collectors.toSet()));
    }

    private static Object positionWarningIdentity(QuantStrategyPositionState state) {
        return state == null ? null : Arrays.asList(state.getPositionId(), state.getPositionCycleKey(),
            state.getStatus(), state.getPositionQty() == null ? null : state.getPositionQty().stripTrailingZeros(),
            state.getPendingAction(), state.getPendingIdempotencyKey(),
            state.getPendingClientOrderId(), state.getPendingOrderId(), state.getRecoveryRequired(),
            state.getUnsafeRecovery(), state.getOtherRecoveryRequired(), state.getOtherUnsafeRecovery(),
            state.getProtectionRecoveryRequired(), state.getProtectionUnsafeRecovery());
    }

    static final class AdmissionWarningGate {
        private static final int MAX_TRACKED_INSTANCES = 4096;
        private static final long REPEAT_NANOS = TimeUnit.SECONDS.toNanos(60);
        private record Warning(Object fingerprint, long loggedAt) {}
        private final Map<Long, Warning> warnings = new LinkedHashMap<>(16, 0.75f, true);

        synchronized boolean shouldLog(Long instanceId, Object fingerprint, long now) {
            Warning previous = warnings.get(instanceId);
            if (previous != null && java.util.Objects.equals(previous.fingerprint(), fingerprint)
                && now - previous.loggedAt() < REPEAT_NANOS) {
                return false;
            }
            if (previous == null && warnings.size() >= MAX_TRACKED_INSTANCES) {
                warnings.remove(warnings.keySet().iterator().next());
            }
            warnings.put(instanceId, new Warning(fingerprint, now));
            return true;
        }

        synchronized void clear(Long instanceId) {
            warnings.remove(instanceId);
        }
    }

    @Override
    public void recoverBeforeAdmission(StrategyRuntimeInstanceSnapshot instance, StrategyRuntimeDefinitionSnapshot strategy,
                                       Map<String, Object> params) {
        if (instance == null || instance.id() == null || strategy == null || strategy.id() == null) {
            throw new IllegalArgumentException("双向策略恢复缺少实例 ID");
        }
        recoveryCoordinator.recoverBeforeAdmission(instance.id(),
            () -> reconcileStaleRoundsBeforeAdmission(instance, strategy));
    }

    private void reconcileStaleRoundsBeforeAdmission(StrategyRuntimeInstanceSnapshot instance, StrategyRuntimeDefinitionSnapshot strategy) {
        RuntimeHandle active = runtimes.get(instance.id());
        if (active != null && active.context.canOpenEntries()) {
            reconcileStaleRounds(active.context, instance.id());
            return;
        }
        RuntimeCredentialSnapshot credential = executionService.requireRuntimeCredential(instance.credentialId());
        Long credentialVersion = credential.credentialRuntimeVersion();
        if (credentialVersion == null || credentialVersion <= 0) {
            return;
        }
        QuantStrategySymbol binding = strategySymbolMapper.selectById(instance.strategySymbolId());
        if (binding == null || !java.util.Objects.equals(binding.getStrategyId(), strategy.id())) {
            return;
        }
        QuantSymbol symbol = symbolMapper.selectById(binding.getSymbolId());
        if (symbol == null || symbol.getSymbol() == null || symbol.getSymbol().isBlank()) {
            return;
        }
        StrategyRuntimeLeaseService.ComputeLease lease = leaseService.acquireComputeLease(
            instance.id(), strategy.id(), credential.credentialId(),
            symbol.getSymbol().toUpperCase(java.util.Locale.ROOT), credentialVersion);
        if (lease == null) {
            return;
        }
        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(
            instance.id(), instance.credentialId(), instance.strategySymbolId());
        context.registerEntryLease(lease);
        try {
            reconcileStaleRounds(context, instance.id());
        } finally {
            context.close();
        }
    }

    private void reconcileStaleRounds(StrategyRuntimeInstanceContext context, Long instanceId) {
        for (QuantStrategyHedgeRound round : roundService.findUnfinishedByInstance(instanceId)) {
            if (round == null || round.getId() == null
                || !("SIGNAL_READY".equals(round.getStatus()) || "OPENING".equals(round.getStatus())
                    || "DEGRADED".equals(round.getStatus()))) {
                continue;
            }
            try {
                openReservationConsumer.reconcileStaleComputeEpoch(round.getId(), context);
            } catch (RuntimeException ex) {
                log.warn("双向策略启动前旧 COMPUTE epoch 轮次尚不能安全清理 instanceId={} roundId={}",
                    instanceId, round.getId(), ex);
            }
        }
    }

    @Override
    public boolean supportsPositionManagement() {
        return true;
    }

    @Override
    public boolean supportsDeferredEntryLease() {
        return true;
    }

    @Override
    public boolean ensureRuntime(StrategyRuntimeInstanceSnapshot instance, StrategyRuntimeDefinitionSnapshot strategy,
                                 Map<String, Object> params) {
        throw new IllegalStateException("双向策略必须通过带 RuntimeAdmission 和实例上下文的入口启动");
    }

    @Override
    public boolean ensureRuntime(StrategyRuntimeInstanceSnapshot instance, StrategyRuntimeDefinitionSnapshot strategy,
                                 Map<String, Object> params, RuntimeAdmission admission,
                                 StrategyRuntimeInstanceContext context) {
        if (instance == null || instance.id() == null || strategy == null || strategy.id() == null
            || !DualHedgeSlopeSignalEvaluator.CODE.equals(strategy.pluginCode())
            || !java.util.Objects.equals(instance.strategyId(), strategy.id())
            || context == null || !instance.id().equals(context.instanceId())
            || !java.util.Objects.equals(instance.credentialId(), context.credentialId())
            || !java.util.Objects.equals(instance.strategySymbolId(), context.strategySymbolId())
            || admission == null || !admission.allowPositionManagement()) {
            throw new IllegalArgumentException("双向策略 Runtime 接管上下文不完整或权限不足");
        }
        RuntimeHandle handle = runtimes.computeIfAbsent(instance.id(), ignored -> registerRuntime(instance, context));
        if (handle.context != context) {
            throw new IllegalStateException("双向策略实例已绑定其他 Runtime 上下文 instanceId=" + instance.id());
        }
        synchronized (handle) {
            handle.instance = instance;
            handle.strategy = strategy;
            // The signal subscription captures its parameters. Do not reuse a management-only
            // subscription built with fallback parameters after configuration is repaired.
            if (handle.sessionStarted && !handle.params.equals(params)) {
                stopSignalSession(handle);
                handle.latestEvaluatedSnapshot = null;
            }
            handle.params = new LinkedHashMap<>(params == null ? Map.of() : params);
            if (!admission.allowNewEntries()) {
                handle.managementOnlyAdmission = true;
            } else if (handle.managementOnlyAdmission && admissionFactsService.inspect(instance.id()).mayStartSignalCalculation()) {
                handle.managementOnlyAdmission = false;
            }
            handle.allowNewEntries = admission.allowNewEntries() && !handle.managementOnlyAdmission;
            try {
                ensurePositionMonitor(handle);
            } catch (RuntimeException ex) {
                log.warn("双向策略实时持仓监督订阅暂不可用，保留持仓恢复和保护单监督 instanceId={}",
                    instance.id(), ex);
            }
            try {
                if (!ensureSignalSession(handle)) {
                    return true;
                }
            } catch (RuntimeException ex) {
                stopSignalSession(handle);
                log.warn("双向策略行情遥测会话启动条件暂不可用 instanceId={}", instance.id(), ex);
                return true;
            }
            if (!handle.allowNewEntries) {
                try {
                    reconcileStaleOpenRounds(handle);
                } catch (RuntimeException ex) {
                    log.warn("双向策略持仓管理模式下旧计算代次清理暂不可用 instanceId={}",
                        instance.id(), ex);
                }
                return true;
            }

            try {
                return ensureEntryRuntime(handle);
            } catch (org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException ex) {
                log.debug("双向策略交易准备暂不可用，保持开仓关闭 instanceId={} reason={}",
                    instance.id(), ex.getMessage());
                return true;
            } catch (RuntimeException ex) {
                log.warn("双向策略开仓Runtime暂不可用，保留实例持仓管理上下文 instanceId={}",
                    instance.id(), ex);
                return true;
            }
        }
    }

    private RuntimeHandle registerRuntime(StrategyRuntimeInstanceSnapshot instance, StrategyRuntimeInstanceContext context) {
        RuntimeHandle handle = new RuntimeHandle(instance, context);
        context.register(() -> {
            stopSignalSession(handle);
            runtimes.remove(instance.id(), handle);
        });
        return handle;
    }

    /**
     * 即使当前准入禁止新开仓，也尝试取得 COMPUTE fencing 后清理旧 epoch 的未发送预留。
     * 该路径不启动行情会话、不请求交易准备，也不派发订单。
     */
    private void reconcileStaleOpenRounds(RuntimeHandle handle) {
        RuntimeCredentialSnapshot credential = executionService.requireRuntimeCredential(handle.instance.credentialId());
        Long credentialVersion = credential.credentialRuntimeVersion();
        if (credentialVersion == null || credentialVersion <= 0) {
            return;
        }
        QuantStrategySymbol binding = strategySymbolMapper.selectById(handle.instance.strategySymbolId());
        if (binding == null || !java.util.Objects.equals(binding.getStrategyId(), handle.strategy.id())) {
            return;
        }
        QuantSymbol symbol = symbolMapper.selectById(binding.getSymbolId());
        if (symbol == null || symbol.getSymbol() == null || symbol.getSymbol().isBlank()) {
            return;
        }
        String normalizedSymbol = symbol.getSymbol().toUpperCase(java.util.Locale.ROOT);
        if (handle.computeLease == null || !handle.computeLease.isValid()
            || !java.util.Objects.equals(handle.credentialRuntimeVersion, credentialVersion)
            || !java.util.Objects.equals(handle.symbol, normalizedSymbol)) {
            if (handle.computeLease != null) {
                handle.computeLease.closeCurrent();
            }
            StrategyRuntimeLeaseService.ComputeLease lease = leaseService.acquireComputeLease(
                handle.instance.id(), handle.strategy.id(), credential.credentialId(),
                normalizedSymbol, credentialVersion);
            if (lease == null) {
                return;
            }
            if (handle.computeLease == null) {
                handle.computeLease = new RenewableComputeLease(lease);
                handle.context.registerEntryLease(handle.computeLease);
            } else {
                handle.computeLease.replace(lease);
            }
            handle.credentialRuntimeVersion = credentialVersion;
            handle.symbol = normalizedSymbol;
        }
        if (!handle.context.canOpenEntries()) {
            return;
        }
        reconcileStaleRounds(handle.context, handle.instance.id());
    }

    /** Start local MARK protection once the exact leg association commits, independently of native order REST. */
    @org.springframework.context.event.EventListener
    public void onPositionLinked(DualHedgeRuntimeRecoveryCoordinator.PositionLinked event) {
        if (event == null || event.instanceId() == null || event.positionId() == null) return;
        RuntimeHandle handle = runtimes.get(event.instanceId());
        if (handle == null || handle.context.isClosed() || handle.instance == null
            || !java.util.Objects.equals(handle.instance.credentialId(), event.credentialId())
            || handle.symbol != null && !handle.symbol.equalsIgnoreCase(event.symbol())
            || !handle.positionMonitorWakeQueued.compareAndSet(false, true)) return;
        // Fresh native protection must not wait for local subscription setup or a runtime handle lock.
        Thread.startVirtualThread(() -> {
            try {
                synchronized (handle) {
                    if (runtimes.get(event.instanceId()) != handle || handle.context.isClosed() || handle.strategy == null) return;
                    if (handle.positionMonitorStarted) {
                        handle.preparedPositionMonitor.activate().getAsBoolean();
                        return;
                    }
                    ensurePositionMonitor(handle);
                    if (handle.positionMonitorStarted) {
                        log.info("双向本地MARK保护即时启动 instanceId={} roundId={} legKey={} positionId={}",
                            event.instanceId(), event.roundId(), event.legKey(), event.positionId());
                    }
                }
            } catch (RuntimeException ex) {
                log.warn("双向本地MARK保护即时启动暂不可用，保留周期监督 instanceId={}", event.instanceId(), ex);
            } finally {
                handle.positionMonitorWakeQueued.set(false);
            }
        });
    }

    private void ensurePositionMonitor(RuntimeHandle handle) {
        if (handle.positionMonitorStarted) {
            return;
        }
        // 每轮 Runtime 监督检查持仓事实；出现新持仓后启动行情订阅，避免无持仓时持续消费 MARK。
        if (!positionMonitorSession.hasOpenPositions(handle.instance.id())) {
            return;
        }
        RuntimeCredentialSnapshot credential = executionService.requireRuntimeCredential(handle.instance.credentialId());
        if (credential.runMode() == null
            || !( "LIVE".equalsIgnoreCase(credential.runMode())
                || "TESTNET".equalsIgnoreCase(credential.runMode()))) {
            return;
        }
        QuantStrategySymbol binding = strategySymbolMapper.selectById(handle.instance.strategySymbolId());
        if (binding == null || !java.util.Objects.equals(binding.getStrategyId(), handle.strategy.id())) {
            return;
        }
        QuantSymbol symbol = symbolMapper.selectById(binding.getSymbolId());
        if (symbol == null || symbol.getSymbol() == null || symbol.getSymbol().isBlank()) {
            return;
        }
        handle.runMode = credential.runMode().toUpperCase(java.util.Locale.ROOT);
        handle.symbol = symbol.getSymbol().toUpperCase(java.util.Locale.ROOT);
        var prepared = handle.preparedPositionMonitor;
        if (prepared != null && prepared.matches(handle.strategy.id(), handle.instance.credentialId(), handle.runMode, handle.symbol)
            && prepared.activate().getAsBoolean()) {
            handle.positionMonitorStarted = true;
            log.info("双向本地MARK预热保护即时激活 instanceId={} symbol={}", handle.instance.id(), handle.symbol);
            return;
        }
        handle.preparedPositionMonitor = positionMonitorSession.start(
            handle.context, handle.strategy.id(), handle.instance.credentialId(),
            handle.runMode, handle.symbol);
        handle.positionMonitorStarted = handle.preparedPositionMonitor != null;
    }

    private boolean ensureSignalSession(RuntimeHandle handle) {
        RuntimeCredentialSnapshot credential = executionService.requireRuntimeCredential(handle.instance.credentialId());
        Long credentialVersion = credential.credentialRuntimeVersion();
        if (credentialVersion == null || credentialVersion <= 0
            || !("LIVE".equalsIgnoreCase(credential.runMode()) || "TESTNET".equalsIgnoreCase(credential.runMode()))
            || !"0".equals(credential.status())) {
            throw new IllegalStateException("双向策略仅允许有效 LIVE/TESTNET 凭证，且凭证运行版本必须有效");
        }
        if (handle.credentialRuntimeVersion != null
            && !handle.credentialRuntimeVersion.equals(credentialVersion)) {
            stopSignalSession(handle);
            return false;
        }

        QuantStrategySymbol binding = strategySymbolMapper.selectById(handle.instance.strategySymbolId());
        if (binding == null || !handle.instance.strategyId().equals(binding.getStrategyId())
            || !"0".equals(binding.getStatus()) || !"15m".equalsIgnoreCase(binding.getIntervalCode())) {
            throw new IllegalStateException("双向策略交易对绑定不存在、已停用或不是 15m 周期");
        }
        QuantSymbol symbol = symbolMapper.selectById(binding.getSymbolId());
        if (symbol == null || !"0".equals(symbol.getStatus())
            || !"TRADING".equalsIgnoreCase(symbol.getExchangeStatus())
            || symbol.getSymbol() == null || symbol.getSymbol().isBlank()) {
            throw new IllegalStateException("双向策略交易对元数据不可交易");
        }
        int leverage = binding.getLeverage() == null ? strategyLeverage(handle.strategy) : binding.getLeverage();
        if (leverage <= 0) {
            throw new IllegalStateException("双向策略杠杆配置无效");
        }
        String marginMode = binding.getMarginMode() == null || binding.getMarginMode().isBlank()
            ? normalizeMarginMode(handle.strategy.defaultMarginMode())
            : normalizeMarginMode(binding.getMarginMode());

        handle.credentialRuntimeVersion = credentialVersion;
        handle.strategySymbol = binding;
        handle.symbol = symbol.getSymbol().toUpperCase(java.util.Locale.ROOT);
        handle.runMode = credential.runMode().toUpperCase(java.util.Locale.ROOT);
        handle.leverage = leverage;
        handle.marginMode = marginMode;
        if (!handle.sessionStarted) {
            signalSession.start(this, handle.context, handle.strategy.id(), handle.runMode, handle.symbol,
                handle.params, evaluated -> onEvaluatedSnapshot(handle, evaluated),
                healthy -> handle.marketHealthy = healthy);
            handle.sessionStarted = true;
        }
        return true;
    }

    private boolean ensureEntryRuntime(RuntimeHandle handle) {
        RuntimeCredentialSnapshot credential = executionService.requireRuntimeCredential(handle.instance.credentialId());
        Long credentialVersion = credential.credentialRuntimeVersion();
        if (handle.computeLease == null) {
            StrategyRuntimeLeaseService.ComputeLease lease = leaseService.acquireComputeLease(
                handle.instance.id(), handle.strategy.id(), credential.credentialId(), handle.symbol, credentialVersion);
            if (lease == null) {
                return true;
            }
            handle.computeLease = new RenewableComputeLease(lease);
            handle.context.registerEntryLease(handle.computeLease);
        } else if (!handle.computeLease.isValid()) {
            tryReplaceLostComputeLease(handle);
        }
        if (!handle.context.canOpenEntries()) {
            return true;
        }

        long now = System.nanoTime();
        if (now >= handle.nextPreparationRequestAtNanos) {
            handle.nextPreparationRequestAtNanos = now + TimeUnit.SECONDS.toNanos(5);
            executionService.prepareOpenForRuntime(credential.credentialId(), handle.symbol, handle.leverage, handle.marginMode);
        }
        RuntimeTradingPreparationSnapshot prepared =
            executionService.requireReadyForRuntime(credential.credentialId(), handle.symbol, handle.leverage, handle.marginMode);
        executionService.requireCurrentPreparationForRuntime(credential.credentialId(), handle.symbol, prepared);

        requestProtectionPrewarm(handle);
        dispatchPendingOpenRounds(handle, prepared);
        processLatestEvaluatedSnapshot(handle, prepared);
        return true;
    }

    /** Only prepare a public feed. Entry submission and native protection never wait for it. */
    private void requestProtectionPrewarm(RuntimeHandle handle) {
        if (!"TESTNET".equals(handle.runMode) || handle.positionMonitorStarted || handle.preparedPositionMonitor != null
            || !handle.positionMonitorPrewarmQueued.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                synchronized (handle) {
                    if (runtimes.get(handle.instance.id()) != handle || handle.context.isClosed()
                        || !handle.allowNewEntries || !handle.context.canOpenEntries() || !"TESTNET".equals(handle.runMode)
                        || handle.positionMonitorStarted || handle.preparedPositionMonitor != null) return;
                    handle.preparedPositionMonitor = positionMonitorSession.prepare(handle.context, handle.strategy.id(),
                        handle.instance.credentialId(), handle.runMode, handle.symbol);
                    if (handle.preparedPositionMonitor != null) {
                        log.info("双向本地MARK保护已预热 instanceId={} symbol={}", handle.instance.id(), handle.symbol);
                    }
                }
            } catch (RuntimeException unavailable) {
                log.warn("双向本地MARK保护预热暂不可用，保留原成交后启动路径 instanceId={}", handle.instance.id(), unavailable);
            } finally {
                handle.positionMonitorPrewarmQueued.set(false);
            }
        });
    }

    private void dispatchPendingOpenRounds(RuntimeHandle handle, RuntimeTradingPreparationSnapshot prepared) {
        handle.context.requireCurrentEntryLease();
        handle.context.requireCurrentComputeEpoch();
        Set<Long> signalReadyRoundIds = new java.util.HashSet<>();
        for (QuantStrategyHedgeRound round : roundService.findUnfinishedByInstance(handle.instance.id())) {
            if (round == null || round.getId() == null
                || !("SIGNAL_READY".equals(round.getStatus()) || "OPENING".equals(round.getStatus())
                    || "DEGRADED".equals(round.getStatus()))) {
                continue;
            }
            if ("SIGNAL_READY".equals(round.getStatus())) {
                signalReadyRoundIds.add(round.getId());
            }
            scheduleRoundDispatch(handle, round, prepared);
        }
        handle.signalReadyRetryGates.keySet().retainAll(signalReadyRoundIds);
    }

    private void scheduleRoundDispatch(RuntimeHandle handle, QuantStrategyHedgeRound round,
                                       RuntimeTradingPreparationSnapshot prepared) {
        if (!handle.allowNewEntries || !handle.dispatchInFlight.compareAndSet(false, true)) {
            return;
        }
        long submittedAt = System.nanoTime();
        try {
            entryExecutor.execute(() -> {
                try {
                    if (handle.allowNewEntries && !handle.context.isClosed()) {
                        long queueMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - submittedAt);
                        if (queueMs >= 10) log.info("双向开仓派发任务等待 instanceId={} roundId={} executorQueueMs={}",
                            handle.instance.id(), round.getId(), queueMs);
                        consumeRound(handle, round, prepared);
                    }
                } finally {
                    handle.dispatchInFlight.set(false);
                }
            });
        } catch (RuntimeException ex) {
            handle.dispatchInFlight.set(false);
            log.debug("双向策略派发线程繁忙，保留已记录信号供监督核验 instanceId={} roundId={}",
                handle.instance.id(), round.getId());
        }
    }

    private void consumeRound(RuntimeHandle handle, QuantStrategyHedgeRound round,
                              RuntimeTradingPreparationSnapshot prepared) {
        boolean signalReady = "SIGNAL_READY".equals(round.getStatus());
        SignalReadyRetryGate retryGate = signalReady
            ? handle.signalReadyRetryGates.computeIfAbsent(round.getId(), ignored -> new SignalReadyRetryGate())
            : null;
        long now = System.currentTimeMillis();
        if (retryGate != null && !retryGate.due(now)) {
            return;
        }

        try {
            openReservationConsumer.consume(round.getId(), handle.context,
                handle.credentialRuntimeVersion, prepared);
            if (retryGate != null) {
                // consume 正常返回意味着 SIGNAL_READY 已进入 OPENING，或已被安全终止。
                handle.signalReadyRetryGates.remove(round.getId());
            }
        } catch (org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException ex) {
            if (retryGate != null && ex.signalInvalid()) {
                if (roundService.abortSignalReady(round.getId())) {
                    handle.signalReadyRetryGates.remove(round.getId());
                    log.info("双向策略入场信号已失效，安全终止未派发轮次并等待新信号 instanceId={} roundId={} reason={}",
                        handle.instance.id(), round.getId(), ex.getMessage());
                } else {
                    var currentRound = roundService.findById(round.getId());
                    if (currentRound == null || !"SIGNAL_READY".equals(currentRound.getStatus())) {
                        handle.signalReadyRetryGates.remove(round.getId());
                    } else {
                        retryGate.failed(System.currentTimeMillis(), false);
                        log.error("双向策略过期信号轮次不满足安全终止条件，保持阻断且不派发 instanceId={} roundId={} reason={}",
                            handle.instance.id(), round.getId(), ex.getMessage());
                    }
                }
            } else if (retryGate != null) {
                retryGate.failed(System.currentTimeMillis(), ex.waitForCapacityChange());
                if (ex.waitForCapacityChange()) {
                    log.debug("双向策略共同容量暂不可用，SIGNAL_READY轮次等待容量变化后重试 instanceId={} roundId={} reason={}",
                        handle.instance.id(), round.getId(), ex.getMessage());
                } else {
                    log.warn("双向策略共同容量预留暂不可用，保留SIGNAL_READY轮次 instanceId={} roundId={} reason={}",
                        handle.instance.id(), round.getId(), ex.getMessage());
                }
            } else {
                log.warn("双向策略执行账本恢复暂不可用，保留轮次执行事实 instanceId={} roundId={}",
                    handle.instance.id(), round.getId(), ex);
            }
        } catch (RuntimeException ex) {
            if (retryGate != null) {
                retryGate.failed(System.currentTimeMillis(), false);
                log.warn("双向策略共同容量预留暂不可用，保留SIGNAL_READY轮次 instanceId={} roundId={}",
                    handle.instance.id(), round.getId(), ex);
            } else {
                log.warn("双向策略执行账本恢复暂不可用，保留轮次执行事实 instanceId={} roundId={}",
                    handle.instance.id(), round.getId(), ex);
            }
        }
    }

    private void onEvaluatedSnapshot(RuntimeHandle handle, DualHedgeSignalSession.EvaluatedSnapshot evaluated) {
        if (evaluated == null || evaluated.snapshot() == null) {
            return;
        }
        synchronized (handle) {
            if (!handle.allowNewEntries || !handle.marketHealthy || !handle.context.canOpenEntries()) {
                handle.latestEvaluatedSnapshot = null;
                return;
            }
            DualHedgeSignalSession.EvaluatedSnapshot latest = handle.latestEvaluatedSnapshot;
            if (latest != null && latest.snapshot() != null
                && latest.snapshot().markEventTime() != null && evaluated.snapshot().markEventTime() != null
                && evaluated.snapshot().markEventTime().isBefore(latest.snapshot().markEventTime())) {
                return;
            }
            // 只保留最新一份计算结果；准备未就绪时不丢信号，也不缓存旧的开仓决定。
            handle.latestEvaluatedSnapshot = evaluated;
            processLatestEvaluatedSnapshot(handle, null);
        }
    }

    private void processLatestEvaluatedSnapshot(RuntimeHandle handle, RuntimeTradingPreparationSnapshot prepared) {
        DualHedgeSignalSession.EvaluatedSnapshot evaluated = handle.latestEvaluatedSnapshot;
        if (!handle.allowNewEntries || !handle.marketHealthy || !handle.context.canOpenEntries()
            || evaluated == null || evaluated.evaluation() == null) {
            handle.latestEvaluatedSnapshot = null;
            return;
        }
        var snapshot = evaluated.snapshot();
        Instant klineOpenTime = snapshot.klineOpenTime();
        boolean rechecking = klineOpenTime != null && klineOpenTime.equals(handle.lastProcessedKline)
            && handle.expiryWatch.originalId != null;
        // The session may have started with earlier parameters. Never reuse that approval for a new attempt.
        if (!(rechecking ? DualHedgeSlopeSignalEvaluator.evaluateLive(snapshot, handle.params)
                .map(DualHedgeSlopeSignalEvaluator.LiveEvaluation::entryApproved).orElse(false)
                : evaluated.evaluation().entryApproved())) {
            handle.latestEvaluatedSnapshot = null;
            return;
        }
        if (klineOpenTime == null || snapshot.markReceivedAt() == null
            || snapshot.markReceivedAt().isBefore(Instant.now().minusSeconds(5))) {
            handle.latestEvaluatedSnapshot = null;
            return;
        }
        Long expiredOriginalId = null;
        if (handle.lastProcessedKline != null && !klineOpenTime.isAfter(handle.lastProcessedKline)) {
            if (klineOpenTime.equals(handle.lastProcessedKline) && !handle.dispatchInFlight.get()) {
                expiredOriginalId = handle.expiryWatch.eligible(snapshot.markEventTime(), System.nanoTime(), roundService::findById);
            }
            if (expiredOriginalId == null) {
                handle.latestEvaluatedSnapshot = null;
                return;
            }
        }

        long decisionStarted = System.nanoTime();
        QuantStrategyHedgeRound round;
        RuntimeTradingPreparationSnapshot currentPreparation;
        try {
            handle.context.requireCurrentEntryLease();
            currentPreparation = prepared == null
                ? executionService.requireReadyForRuntime(handle.instance.credentialId(), handle.symbol, handle.leverage, handle.marginMode)
                : prepared;
            executionService.requireCurrentPreparationForRuntime(handle.instance.credentialId(), handle.symbol, currentPreparation);
            long computeEpoch = handle.context.requireCurrentComputeEpoch();
            var activeRound = roundService.findActiveByScope(handle.instance.id(), snapshot.symbol());
            if (activeRound != null) {
                handle.expiryWatch.observe(activeRound, klineOpenTime);
                handle.lastProcessedKline = klineOpenTime;
                handle.latestEvaluatedSnapshot = null;
                log.info("双向策略同一实例和交易对已有未结束轮次，忽略当前入场信号 instanceId={} symbol={} klineOpenTime={} activeRoundId={} status={}",
                    handle.instance.id(), snapshot.symbol(), klineOpenTime, activeRound.getId(), activeRound.getStatus());
                return;
            }
            round = expiredOriginalId == null
                ? entryRoundFactory.create(handle.runMode, handle.strategy, handle.instance, handle.strategySymbol,
                    currentPreparation, evaluated, computeEpoch, handle.params)
                : entryRoundFactory.create(handle.runMode, handle.strategy, handle.instance, handle.strategySymbol,
                    currentPreparation, evaluated, computeEpoch, handle.params, expiredOriginalId);
            handle.expiryWatch.observe(round,klineOpenTime);
            if (expiredOriginalId != null) {
                log.info("双向策略以新行情完成同K线唯一过期复评 instanceId={} originalRoundId={} newRoundId={} eventTime={}",
                    handle.instance.id(), expiredOriginalId, round.getId(), snapshot.markEventTime());
            }
            handle.lastProcessedKline = klineOpenTime;
            handle.latestEvaluatedSnapshot = null;
            log.info("双向策略新入场信号已记录，等待双腿派发 instanceId={} symbol={} price={} slopePercent={} degrees={} roundId={} decisionRecordMs={} receiveToRecordMs={} signalEventAt={} signalReceivedAt={} decisionRecordedAt={}",
                handle.instance.id(), snapshot.symbol(), evaluated.evaluation().currentPrice(),
                evaluated.evaluation().slopePercent(), evaluated.evaluation().angleDegrees(), round.getId(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - decisionStarted),
                java.time.Duration.between(snapshot.markReceivedAt(), Instant.now()).toMillis(),
                snapshot.markEventTime(), snapshot.markReceivedAt(), Instant.now());
        } catch (QuantStrategyHedgeRoundService.RecheckExpired ex) {
            handle.latestEvaluatedSnapshot = null;
            return; // wait for a newer live event, never consume the old one again
        } catch (QuantStrategyHedgeRoundService.ExistingSignalException ex) {
            if (expiredOriginalId == null) handle.expiryWatch.replay(ex.getRoundId());
            else handle.expiryWatch.clear();
            handle.lastProcessedKline = klineOpenTime;
            handle.latestEvaluatedSnapshot = null;
            log.debug("双向策略当前K线已记录入场信号，忽略重放 instanceId={} symbol={} klineOpenTime={} roundId={} status={}",
                handle.instance.id(), snapshot.symbol(), klineOpenTime, ex.getRoundId(), ex.getStatus());
            return;
        } catch (QuantStrategyHedgeRoundService.ActiveRoundExistsException ex) {
            handle.expiryWatch.clear();
            handle.lastProcessedKline = klineOpenTime;
            handle.latestEvaluatedSnapshot = null;
            log.info("双向策略创建轮次时发现同一实例和交易对已有未结束轮次，忽略当前入场信号 instanceId={} symbol={} klineOpenTime={} activeRoundId={} status={}",
                handle.instance.id(), snapshot.symbol(), klineOpenTime, ex.getRoundId(), ex.getStatus());
            return;
        } catch (DualHedgeEntryRoundFactory.EntryBlocked ex) {
            if (ex.reason() == DualHedgeEntryRoundFactory.EntryBlock.MARKET_STALE) {
                handle.latestEvaluatedSnapshot = null; // stale evidence cannot become fresh on a preparation callback
            }
            // Only suppress repeat diagnostics; later fresh snapshots on this same candle are still evaluated.
            if (handle.entryWarnings.shouldLog(klineOpenTime, ex.reason(), System.nanoTime())) {
                log.warn("双向策略入场条件暂未满足 instanceId={} symbol={} klineOpenTime={} reason={} {}",
                    handle.instance.id(), snapshot.symbol(), klineOpenTime, ex.reason(), ex.getMessage());
            }
            return;
        } catch (AccountBalanceCache.SnapshotUnavailableException | RuntimeTradingPreparationSnapshot.PreparationInProgressException ex) {
            log.debug("双向策略暂停创建开仓轮次，等待后台校准 instanceId={} symbol={} klineOpenTime={} reason={}",
                handle.instance.id(), snapshot.symbol(), klineOpenTime, ex.getMessage());
            return;
        } catch (RuntimeException ex) {
            log.warn("******* 双向策略实时信号暂未创建开仓轮次，保留最新有效快照等待交易准备恢复 instanceId={} symbol={} klineOpenTime={}",
                handle.instance.id(), snapshot.symbol(), klineOpenTime, ex);
            return;
        }
        scheduleRoundDispatch(handle, round, currentPreparation);
    }

    private static int strategyLeverage(StrategyRuntimeDefinitionSnapshot strategy) {
        return strategy.defaultLeverage() == null ? 0 : strategy.defaultLeverage();
    }

    private static String normalizeMarginMode(String value) {
        String normalized = value == null || value.isBlank() ? "ISOLATED" : value.trim().toUpperCase(java.util.Locale.ROOT);
        if (!"ISOLATED".equals(normalized) && !"CROSSED".equals(normalized)) {
            throw new IllegalArgumentException("双向策略保证金模式必须为 ISOLATED 或 CROSSED");
        }
        return normalized;
    }

    private void tryReplaceLostComputeLease(RuntimeHandle handle) {
        if (!handle.allowNewEntries
            || admissionFactsService.inspect(handle.instance.id()).classification()
                != DualHedgeRuntimeAdmissionFactsService.Classification.CLEAR) {
            return;
        }
        RuntimeCredentialSnapshot current = executionService.requireRuntimeCredential(handle.instance.credentialId());
        if (!java.util.Objects.equals(handle.credentialRuntimeVersion, current.credentialRuntimeVersion())) {
            return;
        }
        handle.computeLease.closeCurrent();
        StrategyRuntimeLeaseService.ComputeLease replacement = leaseService.acquireComputeLease(
            handle.instance.id(), handle.strategy.id(), current.credentialId(), handle.symbol,
            current.credentialRuntimeVersion());
        if (replacement != null) {
            handle.computeLease.replace(replacement);
        }
    }

    private void stopSignalSession(RuntimeHandle handle) {
        if (!handle.sessionStarted) {
            return;
        }
        signalSession.stop(handle.context);
        handle.sessionStarted = false;
        handle.marketHealthy = false;
    }

    @Override
    public void recoverClosedProtectionCleanup() {
        protectionCleanupRecoveryService.recoverPending();
    }

    @Override
    public void reconcileManagedPositions(Long instanceId) {
        recoveryCoordinator.reconcileManagedPositions(instanceId);
    }

    @Override
    public Set<Long> unresolvedInstanceIds() {
        return recoveryCoordinator.unresolvedInstanceIds();
    }

    @Override
    public boolean hasUnresolvedFactsForStrategy(Long strategyId) {
        return recoveryCoordinator.hasUnresolvedRoundsForStrategy(strategyId);
    }

    @Override
    public void stopInstance(Long instanceId) {
        RuntimeHandle handle = runtimes.get(instanceId);
        if (handle != null) {
            synchronized (handle) {
                stopSignalSession(handle);
            }
        }
    }

    @Override
    public void stopAll() {
        runtimes.values().forEach(handle -> {
            synchronized (handle) {
                stopSignalSession(handle);
            }
        });
    }

    @Override
    public void disableCredential(Long credentialId) {
        runtimes.values().stream().filter(handle -> credentialId.equals(handle.instance.credentialId()))
            .forEach(handle -> {
                synchronized (handle) {
                    handle.allowNewEntries = false;
                    stopSignalSession(handle);
                }
            });
    }

    @Override
    public void invalidateCredential(Long credentialId) {
        disableCredential(credentialId);
    }

    @Override
    public void setStrategySymbolRuntimeEnabled(Long strategySymbolId, boolean enabled) {
        if (!enabled) {
            runtimes.values().stream().filter(handle -> strategySymbolId.equals(handle.instance.strategySymbolId()))
                .forEach(handle -> {
                    synchronized (handle) {
                        handle.allowNewEntries = false;
                        stopSignalSession(handle);
                    }
                });
        }
    }

    @Override
    public void retainOnly(Set<Long> discoveredInstanceIds) {
        runtimes.values().stream().filter(handle -> !discoveredInstanceIds.contains(handle.instance.id()))
            .forEach(handle -> {
                synchronized (handle) {
                    stopSignalSession(handle);
                }
            });
    }

    @Override
    public void refreshCredentialVersions() {
        runtimes.values().forEach(handle -> {
            try {
                RuntimeCredentialSnapshot credential = executionService.requireRuntimeCredential(handle.instance.credentialId());
                if (handle.credentialRuntimeVersion != null
                    && !handle.credentialRuntimeVersion.equals(credential.credentialRuntimeVersion())) {
                    synchronized (handle) {
                        handle.allowNewEntries = false;
                        stopSignalSession(handle);
                    }
                }
            } catch (RuntimeException ex) {
                synchronized (handle) {
                    handle.allowNewEntries = false;
                    stopSignalSession(handle);
                }
                log.warn("双向策略无法验证凭证运行版本，已停止新信号 instanceId={}", handle.instance.id(), ex);
            }
        });
    }

    @Override
    public void onComputeLeaseLost(Long instanceId) {
        RuntimeHandle handle = runtimes.get(instanceId);
        if (handle != null) {
            handle.allowNewEntries = false;
            handle.marketHealthy = false;
        }
    }

    @Override
    public void renewActiveRuntimeLeases() {
        runtimes.values().forEach(handle -> {
            synchronized (handle) {
                if (handle.computeLease != null && !handle.computeLease.isValid()) {
                    try {
                        tryReplaceLostComputeLease(handle);
                    } catch (RuntimeException ex) {
                        handle.allowNewEntries = false;
                        handle.marketHealthy = false;
                        log.warn("双向策略COMPUTE租约恢复失败，继续保留行情遥测和持仓管理上下文 instanceId={}",
                            handle.instance.id(), ex);
                    }
                }
            }
        });
    }

    static final class CandleExpiryWatch {
        private Long originalId;
        private long nextProbe;

        void observe(QuantStrategyHedgeRound r, Instant candle) {
            originalId = r != null && r.getId() != null && r.getEntryKlineOpenTime() != null
                && r.getEntryKlineOpenTime().toInstant(java.time.ZoneOffset.UTC).equals(candle)
                && !Integer.valueOf(1).equals(r.getSignalAttempt()) && mayStillExpire(r)
                ? r.getId() : null;
            nextProbe = 0;
        }

        void replay(Long id) { originalId = id; nextProbe = 0; }
        void clear() { originalId = null; }

        Long eligible(Instant event, long now, java.util.function.Function<Long,QuantStrategyHedgeRound> read) {
            if (originalId == null || event == null || (nextProbe != 0 && now - nextProbe < 0)) return null;
            nextProbe = now + TimeUnit.SECONDS.toNanos(1);
            var r = read.apply(originalId);
            if (r == null || !Integer.valueOf(0).equals(r.getSignalAttempt()) || !mayStillExpire(r)) {
                clear();
                return null;
            }
            return "ABORTED".equals(r.getStatus()) && r.getExpiryRecheckAfterUtc()!=null
                && event.isAfter(r.getExpiryRecheckAfterUtc().toInstant(java.time.ZoneOffset.UTC)) ? originalId : null;
        }

        private static boolean mayStillExpire(QuantStrategyHedgeRound r) {
            if ("ABORTED".equals(r.getStatus())) return r.getExpiryRecheckAfterUtc() != null;
            if (!("SIGNAL_READY".equals(r.getStatus()) || "OPENING".equals(r.getStatus()) || "DEGRADED".equals(r.getStatus()))) return false;
            var possible = Set.of("NOT_STARTED", "DISPATCHING", "FAILED");
            return r.getLongLegStatus()!=null && r.getShortLegStatus()!=null && possible.contains(r.getLongLegStatus())
                && possible.contains(r.getShortLegStatus()) && r.getLongOrderId()==null && r.getShortOrderId()==null
                && r.getLongPositionId()==null && r.getShortPositionId()==null;
        }
    }

    static final class EntryWarningGate {
        private Instant kline;
        private final java.util.EnumMap<DualHedgeEntryRoundFactory.EntryBlock, Long> last =
            new java.util.EnumMap<>(DualHedgeEntryRoundFactory.EntryBlock.class);
        synchronized boolean shouldLog(Instant current, DualHedgeEntryRoundFactory.EntryBlock reason, long now) {
            if (!java.util.Objects.equals(current, kline)) { last.clear(); kline = current; }
            Long previous = last.get(reason);
            if (previous != null && now - previous < java.util.concurrent.TimeUnit.SECONDS.toNanos(30)) return false;
            last.put(reason, now);
            return true;
        }
    }

    private static final class RuntimeHandle {
        private final CandleExpiryWatch expiryWatch = new CandleExpiryWatch();
        private final EntryWarningGate entryWarnings = new EntryWarningGate();
        private final StrategyRuntimeInstanceContext context;
        private volatile StrategyRuntimeInstanceSnapshot instance;
        private volatile StrategyRuntimeDefinitionSnapshot strategy;
        private volatile QuantStrategySymbol strategySymbol;
        private volatile Map<String, Object> params = Map.of();
        private volatile String symbol;
        private volatile String runMode;
        private volatile int leverage;
        private volatile String marginMode;
        private volatile Long credentialRuntimeVersion;
        private volatile Instant lastProcessedKline;
        private volatile DualHedgeSignalSession.EvaluatedSnapshot latestEvaluatedSnapshot;
        private volatile boolean allowNewEntries;
        private boolean managementOnlyAdmission;
        private volatile boolean marketHealthy;
        private volatile boolean sessionStarted;
        private volatile boolean positionMonitorStarted;
        private volatile DualHedgePositionMonitorSession.PreparedMonitor preparedPositionMonitor;
        private final java.util.concurrent.atomic.AtomicBoolean positionMonitorPrewarmQueued = new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicBoolean positionMonitorWakeQueued = new java.util.concurrent.atomic.AtomicBoolean();
        private volatile long nextPreparationRequestAtNanos;
        private volatile RenewableComputeLease computeLease;
        private final Map<Long, SignalReadyRetryGate> signalReadyRetryGates = new ConcurrentHashMap<>();
        private final java.util.concurrent.atomic.AtomicBoolean dispatchInFlight = new java.util.concurrent.atomic.AtomicBoolean();

        private RuntimeHandle(StrategyRuntimeInstanceSnapshot instance, StrategyRuntimeInstanceContext context) {
            this.instance = instance;
            this.context = context;
        }
    }

    static final class SignalReadyRetryGate {
        private static final long[] BACKOFF_MILLIS = {1000, 2000, 5000, 10000, 30000};
        private long nextAttemptAt;
        private int failures;

        boolean due(long now) {
            return now >= nextAttemptAt;
        }

        void failed(long now, boolean waitForCapacityChange) {
            long delay = waitForCapacityChange
                ? 5000 : BACKOFF_MILLIS[Math.min(failures, BACKOFF_MILLIS.length - 1)];
            failures = Math.min(failures + 1, BACKOFF_MILLIS.length);
            nextAttemptAt = now + delay;
        }
    }

    private static final class RenewableComputeLease implements StrategyRuntimeInstanceContext.EntryLease {
        private StrategyRuntimeLeaseService.ComputeLease current;

        private RenewableComputeLease(StrategyRuntimeLeaseService.ComputeLease current) {
            this.current = current;
        }

        @Override
        public synchronized boolean renew() {
            return current != null && current.renew();
        }

        @Override
        public synchronized boolean isValid() {
            return current != null && current.isValid();
        }

        @Override
        public synchronized void requireCurrent() {
            if (current == null) {
                throw new IllegalStateException("双向策略缺少有效COMPUTE租约");
            }
            current.requireCurrent();
        }

        @Override
        public synchronized long epoch() {
            if (current == null) {
                throw new IllegalStateException("双向策略缺少COMPUTE epoch");
            }
            return current.epoch();
        }

        private synchronized void closeCurrent() {
            if (current != null) {
                current.close();
                current = null;
            }
        }

        private synchronized void replace(StrategyRuntimeLeaseService.ComputeLease replacement) {
            if (current != null) {
                current.close();
            }
            current = replacement;
        }

        @Override
        public synchronized void close() {
            closeCurrent();
        }
    }
}
