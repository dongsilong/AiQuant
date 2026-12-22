package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.StrategyOrderIntentMapper;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.reconcile.TradingReconciliationService.OrderFillFactsPendingException;
import org.dromara.quant.reconcile.TradingReconciliationService.SnapshotSupersededException;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.strategy.dualhedge.DualHedgeRuntimeAdmissionFactsService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 双向策略 Runtime 准入前的恢复协调。
 *
 * <p>只消费公共执行恢复已经确认的事实；平仓结算前可通过公共执行 SPI 精确补采指定订单成交，不发送交易请求。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DualHedgeRuntimeRecoveryCoordinator {
    private static final Set<String> RECOVERABLE_LEG_STATUSES =
        Set.of("UNKNOWN", "DISPATCHING", "ACCEPTED", "PARTIALLY_FILLED", "OPEN");
    private static final Set<String> TERMINAL_ORDER_STATUSES =
        Set.of("FILLED", "CANCELED", "EXPIRED");

    private final ExecutionRecordService executionRecordService;
    private final StrategyPositionStateService positionStateService;
    private final QuantOrderMapper orderMapper;
    private final QuantStrategyHedgeRoundService roundService;
    private final QuantStrategyHedgeRecoveryService recoveryService;
    private final QuantStrategyHedgePositionLinkService positionLinkService;
    private final QuantStrategyHedgeCloseSettlementCoordinator closeSettlementCoordinator;
    private final DualHedgeProtectionCoordinator protectionCoordinator;
    private final DualHedgeCloseReservationConsumer closeReservationConsumer;
    private final DualHedgeProtectionCloseRecoveryService protectionCloseRecoveryService;
    private final QuantStrategyHedgeOpeningCoordinator openingCoordinator;
    private final DualHedgeRuntimeAdmissionFactsService admissionFactsService;
    @Autowired
    private StrategyRuntimeExecutionCapability executionCapability;

    @Autowired
    private StrategyOrderIntentMapper closeIntents;
    @Autowired
    private org.dromara.quant.execution.spi.VerifiedNativeCloseAllocations nativeCloseAllocations;
    private final java.util.concurrent.ConcurrentMap<CloseEvidenceKey, java.time.Instant> closeEvidenceRetry =
        new java.util.concurrent.ConcurrentHashMap<>();

    private final java.util.concurrent.ConcurrentMap<CloseEvidenceKey, BlockedCloseProof> blockedCloseProofs =
        new java.util.concurrent.ConcurrentHashMap<>();

    private record ExactOrderFact(Long orderId, String clientId, String status, java.math.BigDecimal original,
                                  java.math.BigDecimal executed, java.time.LocalDateTime updatedAt) { }
    private record BlockedCloseProof(ExactOrderFact exact, long exactAtNanos, Long childId, long retryChildAfterNanos) { }
    private static final long CLOSE_PROOF_WINDOW_NANOS = java.util.concurrent.TimeUnit.MINUTES.toNanos(10);
    private static final long CLOSE_CHILD_BACKOFF_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(30);

    private final Set<Long> reconcilingInstances = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final long FILL_WAKE_WINDOW_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
    private final java.util.concurrent.ConcurrentMap<Long, FillWake> pendingFillWakes =
        new java.util.concurrent.ConcurrentHashMap<>();
    private org.springframework.core.task.TaskExecutor fillReconciliationExecutor;

    private record WaitingProtection(Long credentialId, String symbol, Long instanceId, Long roundId) { }
    private final java.util.concurrent.ConcurrentMap<WaitingProtection, Long> waitingForSlot =
        new java.util.concurrent.ConcurrentHashMap<>();

    @org.springframework.context.event.EventListener
    public void onProtectionSlotReleased(org.dromara.quant.execution.LiveOrderDispatcher.SlotReleased released) {
        if (released == null || released.credentialId() == null || released.symbol() == null) return;
        waitingForSlot.forEach((waiting, since) -> {
            if (released.credentialId().equals(waiting.credentialId()) && released.symbol().equalsIgnoreCase(waiting.symbol())
                && waitingForSlot.remove(waiting, since)) {
                onProtectionRefreshRequested(new ProtectionRefreshRequested(waiting.instanceId(), waiting.roundId()));
            }
        });
    }

    private void retainBlockedProtection(QuantStrategyHedgeRound round, RuntimeException failure) {
        if (round.getId() == null || round.getInstanceId() == null || round.getCredentialId() == null || round.getSymbol() == null) return;
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
            if (cause instanceof org.dromara.quant.execution.LiveOrderDispatcher.DispatchFailureException blocked
                && blocked.reason() == org.dromara.quant.execution.LiveOrderDispatcher.DispatchFailureReason.DISPATCH_SLOT_OCCUPIED) {
                if (waitingForSlot.size() < 256) waitingForSlot.put(
                    new WaitingProtection(round.getCredentialId(), round.getSymbol(), round.getInstanceId(), round.getId()), System.nanoTime());
                // Also cover a release that races the waiter registration, without refreshing a live retry window.
                retainFillWake(round.getInstanceId(), round.getId());
                return;
            }
        }
    }

    private record FillWake(Long roundId, long acceptedAtNanos, boolean dispatchClose) { }

    @Autowired
    public void setFillReconciliationExecutor(
        @org.springframework.beans.factory.annotation.Qualifier("quantHedgeProtectionExecutor") org.springframework.core.task.TaskExecutor executor) {
        this.fillReconciliationExecutor = executor;
    }

    @org.springframework.transaction.event.TransactionalEventListener(fallbackExecution = true)
    public void onFilledHedgeOpen(DualHedgeOpenReservationConsumer.FilledHedgeOpen event) {
        if (event.instanceId() != null && event.roundId() != null) {
            FillWake wake = event.perLeg()
                ? pendingFillWakes.compute(event.instanceId(), (id, previous) ->
                    new FillWake(event.roundId(), System.nanoTime(), previous != null
                        && previous.roundId().equals(event.roundId()) && previous.dispatchClose()))
                : retainFillWake(event.instanceId(), event.roundId());
            // A second TESTNET fill arriving during an in-flight check must survive that check's removal.
            submitFillWake(event.instanceId(), wake);
        }
    }

    @org.springframework.transaction.event.TransactionalEventListener
    public void onHedgeCloseReserved(QuantStrategyHedgeCloseService.HedgeCloseReserved event) {
        if (event.instanceId() != null && event.roundId() != null) {
            submitFillWake(event.instanceId(), retainFillWake(event.instanceId(), event.roundId(), true));
        }
    }

    /** Only committed position facts may enqueue this bounded, exact-round protection refresh. */
    public record ProtectionRefreshRequested(Long instanceId, Long roundId) {}

    @org.springframework.transaction.event.TransactionalEventListener(fallbackExecution = true)
    public void onProtectionRefreshRequested(ProtectionRefreshRequested event) {
        if (event.instanceId() == null || event.roundId() == null) return;
        // The market and reconciliation threads only enqueue. The existing one-second retry task
        // performs all REST and retains the original dispatch and position-ownership guards.
        pendingFillWakes.compute(event.instanceId(), (id, previous) ->
            new FillWake(event.roundId(), System.nanoTime(), previous != null
                && previous.roundId().equals(event.roundId()) && previous.dispatchClose()));
    }

    private FillWake retainFillWake(Long instanceId, Long roundId) {
        return retainFillWake(instanceId, roundId, false);
    }

    private FillWake retainFillWake(Long instanceId, Long roundId, boolean dispatchClose) {
        return pendingFillWakes.compute(instanceId, (id, previous) -> {
            if (previous != null && previous.roundId().equals(roundId) && !dispatchClose) {
                return previous;
            }
            return new FillWake(roundId, System.nanoTime(), dispatchClose);
        });
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 1000, initialDelay = 1000)
    public void retryPendingFillWakes() {
        long now = System.nanoTime();
        blockedCloseProofs.entrySet().removeIf(e -> now - e.getValue().exactAtNanos() >= CLOSE_PROOF_WINDOW_NANOS);
        waitingForSlot.entrySet().removeIf(e -> now - e.getValue() > java.util.concurrent.TimeUnit.MINUTES.toNanos(5));
        pendingFillWakes.forEach(this::submitFillWake);
    }

    private void submitFillWake(Long instanceId, FillWake wake) {
        if (pendingFillWakes.get(instanceId) != wake || !reconcilingInstances.add(instanceId)) {
            return;
        }
        if (System.nanoTime() - wake.acceptedAtNanos() >= FILL_WAKE_WINDOW_NANOS) {
            if (pendingFillWakes.remove(instanceId, wake)) {
                log.warn("双向策略成交即时核验窗口结束，交由周期恢复 instanceId={} roundId={}", instanceId, wake.roundId());
            }
            reconcilingInstances.remove(instanceId);
            return;
        }
        try {
            fillReconciliationExecutor.execute(() -> {
                try {
                    if (reconcilePositionRounds(instanceId, wake.roundId(), wake.dispatchClose())) {
                        pendingFillWakes.remove(instanceId, wake);
                    }
                } catch (RuntimeException ex) {
                    log.debug("双向策略成交即时核验未完成，下轮继续 instanceId={} roundId={}", instanceId, wake.roundId(), ex);
                } finally {
                    reconcilingInstances.remove(instanceId);
                }
            });
        } catch (org.springframework.core.task.TaskRejectedException ex) {
            reconcilingInstances.remove(instanceId);
            // A busy executor is not a lost fill; the next tick retries the same round.
        } catch (RuntimeException ex) {
            reconcilingInstances.remove(instanceId);
            throw ex;
        }
    }

    private record CloseEvidenceKey(Long credentialId, Long roundId, String legKey, String cycleKey) {}

    public void setExecutionCapability(StrategyRuntimeExecutionCapability capability) {
        this.executionCapability = java.util.Objects.requireNonNull(capability);
    }

    /**
     * 恢复精确确认的开仓腿、核验已有硬止损，最后重新读取准入事实。
     * UNKNOWN 或其他未解决执行记录不会被重发，也不会被推断为已成交。
     */
    public DualHedgeRuntimeAdmissionFactsService.Inspection recoverBeforeAdmission(Long instanceId) {
        if (instanceId == null) {
            throw new IllegalArgumentException("双向策略恢复必须提供有效实例 ID");
        }

        try {
            protectionCloseRecoveryService.reconcile(instanceId);
        } catch (RuntimeException ex) {
            log.warn("双向策略启动准入前保护成交恢复暂不可用，保留原轮次阻断 instanceId={}", instanceId, ex);
        }

        List<QuantStrategyHedgeRound> rounds = roundService.findUnfinishedByInstance(instanceId);
        UnlinkedOpenLegSnapshotContext positionSnapshot = queryPositionsForUnlinkedOpenLegs(instanceId, rounds);
        for (QuantStrategyHedgeRound round : rounds) {
            if (round == null || round.getId() == null || !instanceId.equals(round.getInstanceId())) {
                continue;
            }
            QuantStrategyHedgeRound current = round;
            ConfirmedOpenLegRecoveryDecision longDecision =
                shouldRecoverConfirmedOpenLeg(current, "LONG", positionSnapshot);
            if (longDecision.roundChanged()) {
                current = latestRound(current);
            }
            if (longDecision.shouldRecover()) {
                boolean mayChangeRound = mayChangeLegDuringRecovery(current, "LONG");
                recoverLegBeforeAdmission(current, "LONG");
                if (mayChangeRound) {
                    current = latestRound(current);
                }
            }
            ConfirmedOpenLegRecoveryDecision shortDecision =
                shouldRecoverConfirmedOpenLeg(current, "SHORT", positionSnapshot);
            if (shortDecision.roundChanged()) {
                current = latestRound(current);
            }
            if (shortDecision.shouldRecover()) {
                boolean mayChangeRound = mayChangeLegDuringRecovery(current, "SHORT");
                recoverLegBeforeAdmission(current, "SHORT");
                if (mayChangeRound) {
                    current = latestRound(current);
                }
            }
            settleCloseIfConfirmed(current, "LONG");
            settleCloseIfConfirmed(current, "SHORT");
            reconcileTerminalOpenFacts(current);
        }

        for (QuantStrategyHedgeRound round : roundService.findUnfinishedByInstance(instanceId)) {
            if (round == null || round.getId() == null || !instanceId.equals(round.getInstanceId())) {
                continue;
            }
            QuantStrategyHedgeRound current = roundService.findById(round.getId());
            if (current == null || !instanceId.equals(current.getInstanceId())) {
                continue;
            }
            if ("OPEN".equals(current.getLongLegStatus())
                && current.getLongPositionId() != null && current.getLongPositionId() > 0) {
                protectionCoordinator.reconcileExistingHardStop(current.getId(), "LONG");
            }
            if ("OPEN".equals(current.getShortLegStatus())
                && current.getShortPositionId() != null && current.getShortPositionId() > 0) {
                protectionCoordinator.reconcileExistingHardStop(current.getId(), "SHORT");
            }
        }
        DualHedgeRuntimeAdmissionFactsService.Inspection beforeOrphanRecovery =
            admissionFactsService.inspect(instanceId);
        recoverFailedUnsentOpenPending(instanceId, "LONG", beforeOrphanRecovery.longPosition());
        recoverFailedUnsentOpenPending(instanceId, "SHORT", beforeOrphanRecovery.shortPosition());
        return admissionFactsService.inspect(instanceId);
    }

    /**
     * 修复轮次已结束但持仓腿仍残留的 OPEN_PENDING；仅依据精确匹配的 FAILED 执行账本收敛。
     */
    private void recoverFailedUnsentOpenPending(Long instanceId, String legKey, QuantStrategyPositionState state) {
        if (state == null || !"OPEN_PENDING".equals(state.getStatus())
            || !"OPEN".equals(state.getPendingAction())
            || !legKey.equals(state.getLegKey()) || !legKey.equals(state.getDirection())
            || state.getPendingOrderId() != null || state.getPositionId() != null
            || state.getPendingIdempotencyKey() == null || state.getPendingIdempotencyKey().isBlank()
            || state.getPendingClientOrderId() == null || state.getPendingClientOrderId().isBlank()) {
            return;
        }
        String idempotencyKey = state.getPendingIdempotencyKey();
        QuantExecutionRecord execution = executionRecordService.findByStrategyInstanceAndIdempotencyKey(
            instanceId, idempotencyKey);
        if (execution == null
            || !Objects.equals(state.getPendingClientOrderId(), execution.getClientOrderId())
            || !Objects.equals(idempotencyKey, execution.getIdempotencyKey())
            || !Objects.equals(instanceId, execution.getStrategyInstanceId())
            || !"OPEN".equalsIgnoreCase(execution.getOperationType())
            || !"FAILED".equalsIgnoreCase(execution.getExecutionStatus())
            || execution.getExchangeOrderId() != null
            || execution.getExchangeOrderStatus() != null && !execution.getExchangeOrderStatus().isBlank()) {
            return;
        }
        try {
            var active = roundService.findActiveByScope(instanceId, execution.getSymbol());
            if (active != null) {
                // While any round is active never clear its position independently of the execution/round projection.
                String expectedKey = "LONG".equals(legKey) ? active.getLongIdempotencyKey() : active.getShortIdempotencyKey();
                if (idempotencyKey.equals(expectedKey)) openingCoordinator.reconcileTerminalOpenFacts(active.getId());
                return;
            }
            if (openingCoordinator.clearFailedUnsentOpenPending(instanceId, legKey, execution)) {
                log.info("双向策略已按FAILED执行事实清理遗留OPEN_PENDING instanceId={} legKey={} idempotencyKey={}",
                    instanceId, legKey, idempotencyKey);
            }
        } catch (RuntimeException ex) {
            log.warn("双向策略遗留OPEN_PENDING未能安全清理，继续阻断Runtime准入 instanceId={} legKey={} idempotencyKey={}",
                instanceId, legKey, idempotencyKey, ex);
        }
    }


    /**
     * 返回仍有未完成轮次的实例，供公共 Runtime 在进程重启后重新发现保护责任。
     */
    public Set<Long> unresolvedInstanceIds() {
        return roundService.findUnresolvedInstanceIds();
    }

    /** 策略实例记录缺失后，仍按轮次持久化的 strategy_id 检查恢复责任。 */
    public boolean hasUnresolvedRoundsForStrategy(Long strategyId) {
        return roundService.hasUnresolvedRoundsForStrategy(strategyId);
    }

    /**
     * 持仓监督周期入口：只管理已确认OPEN的腿，不依赖COMPUTE租约，也不创建新开仓。
     * 平仓结算后重新读取轮次，避免使用过期的腿状态。
     */
    public void reconcileManagedPositions(Long instanceId) {
        reconcileManagedPositions(instanceId, null);
    }

    private void reconcileManagedPositions(Long instanceId, Long triggeredRoundId) {
        if (instanceId == null) {
            throw new IllegalArgumentException("双向策略持仓管理必须提供有效实例 ID");
        }
        if (!reconcilingInstances.add(instanceId)) {
            return;
        }
        try {
            reconcilePositionRounds(instanceId, triggeredRoundId, false);
        } finally {
            reconcilingInstances.remove(instanceId);
        }
    }

    boolean tryVerifyPrivateChild(org.dromara.quant.execution.PrivateReductionFillHint hint,
            org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper.ProtectionWakeTarget target) {
        if (!reconcilingInstances.add(target.instanceId())) return false;
        try {
            return protectionCloseRecoveryService.reconcilePrivateChild(hint, target);
        } finally {
            reconcilingInstances.remove(target.instanceId());
        }
    }

    private void dispatchReservedCloses(Long instanceId, Long roundId) {
        var reservations = roundId == null ? closeReservationConsumer.claimReservedCloses(instanceId)
            : closeReservationConsumer.claimReservedCloses(instanceId, roundId);
        if (closeReservationConsumer.dispatch(reservations)) {
            if (roundId == null) {
                protectionCloseRecoveryService.reconcile(instanceId);
            } else {
                protectionCloseRecoveryService.reconcile(instanceId, roundId);
            }
        }
    }

    private boolean reconcilePositionRounds(Long instanceId, Long triggeredRoundId, boolean dispatchClose) {
        List<QuantStrategyHedgeRound> selected;
        if (triggeredRoundId == null) {
            try {
                protectionCloseRecoveryService.reconcile(instanceId);
            } catch (RuntimeException ex) {
                log.warn("双向策略保护成交恢复暂不可用，保留原保护和轮次状态 instanceId={}", instanceId, ex);
            }
            try {
                dispatchReservedCloses(instanceId, null);
            } catch (RuntimeException ex) {
                log.warn("双向策略平仓预留消费暂不可用，继续执行持仓恢复和保护监督 instanceId={}", instanceId, ex);
            }
            selected = roundService.findUnfinishedByInstance(instanceId);
        } else {
            var exact = roundService.findById(triggeredRoundId);
            if (exact == null || !Objects.equals(instanceId, exact.getInstanceId())
                || !Set.of("OPENING", "DEGRADED", "OPEN", "CLOSING").contains(exact.getStatus())) {
                return true;
            }
            if (dispatchClose && "CLOSING".equals(exact.getStatus())) {
                dispatchReservedCloses(instanceId, triggeredRoundId);
                exact = latestRound(exact);
            }
            selected = List.of(exact);
        }

        UnlinkedOpenLegSnapshotContext positionSnapshot = queryPositionsForUnlinkedOpenLegs(instanceId, selected);
        for (QuantStrategyHedgeRound round : selected) {
            if (round == null || round.getId() == null || !instanceId.equals(round.getInstanceId())) {
                continue;
            }
            String statusBeforeEarlyProtection = round.getStatus();
            QuantStrategyHedgeRound current = recoverManagedOpenLeg(round, "LONG", positionSnapshot, triggeredRoundId != null);
            Long newlyLinkedLongId = newlyLinkedPositionId(round, current, "LONG");
            boolean deferLongTakeProfit = newlyLinkedLongId != null && mayChangeLegDuringRecovery(current, "SHORT");
            boolean earlyLongProtected = false;
            if (newlyLinkedLongId != null) {
                if (deferLongTakeProfit) {
                    try {
                        protectionCoordinator.ensureEntryHardStopOnly(current.getId(), "LONG");
                    } catch (RuntimeException ex) {
                        log.warn("双向策略新开多腿硬止损暂未确认，继续核验空腿 roundId={}", current.getId(), ex);
                    }
                } else {
                    earlyLongProtected = ensureOpenLegProtection(current, "LONG");
                }
            }
            if (newlyLinkedLongId != null) {
                current = latestRound(current);
                if (deferLongTakeProfit && "CLOSING".equals(current.getLongLegStatus())
                    && newlyLinkedLongId.equals(current.getLongPositionId())) {
                    try {
                        var credential = executionCapability.requireRuntimeCredential(current.getCredentialId());
                        if (credential != null && "TESTNET".equalsIgnoreCase(credential.runMode())) {
                            // A committed hard-stop exit must not wait for the other leg's fill and protection REST work.
                            dispatchReservedCloses(instanceId, current.getId());
                            current = latestRound(current);
                        }
                    } catch (RuntimeException ex) {
                        log.warn("新开多腿止损预留未能提前派发，保留正常调度重试 roundId={}", current.getId(), ex);
                    }
                }
            }

            QuantStrategyHedgeRound beforeShort = current;
            current = recoverManagedOpenLeg(current, "SHORT", positionSnapshot, triggeredRoundId != null);
            Long newlyLinkedShortId = newlyLinkedPositionId(beforeShort, current, "SHORT");
            boolean earlyShortProtected = newlyLinkedShortId != null && ensureOpenLegProtection(current, "SHORT");
            if (newlyLinkedShortId != null) {
                current = latestRound(current);
            }
            boolean longWasClosing = "CLOSING".equals(current.getLongLegStatus());
            boolean shortWasClosing = "CLOSING".equals(current.getShortLegStatus());
            boolean longClosePending = settleCloseIfConfirmed(current, "LONG");
            boolean shortClosePending = settleCloseIfConfirmed(current, "SHORT");

            current = roundService.findById(round.getId());
            if (current != null && !instanceId.equals(current.getInstanceId())) {
                current = null;
            }
            if (current == null) {
                continue;
            }
            String statusBeforeProtection = current.getStatus();
            boolean earlyProtectionBeganBeforeClosing = (newlyLinkedLongId != null || newlyLinkedShortId != null)
                && !"CLOSING".equals(statusBeforeEarlyProtection);
            // A partial close settled in this pass can change the size even though the position ID is unchanged.
            boolean longProtected = !deferLongTakeProfit && !longWasClosing
                    && "OPEN".equals(current.getLongLegStatus()) && newlyLinkedLongId != null
                    && newlyLinkedLongId.equals(current.getLongPositionId())
                ? earlyLongProtected : ensureOpenLegProtection(current, "LONG");
            boolean shortProtected = !shortWasClosing && "OPEN".equals(current.getShortLegStatus()) && newlyLinkedShortId != null
                    && newlyLinkedShortId.equals(current.getShortPositionId())
                ? earlyShortProtected : ensureOpenLegProtection(current, "SHORT");
            // Protection coordination can atomically create a close reservation on -2021.
            // Re-read the round before applying OPEN/DEGRADED transitions to avoid stale status writes.
            current = roundService.findById(current.getId());
            if (current == null || !instanceId.equals(current.getInstanceId())) {
                continue;
            }
            if ((!"CLOSING".equals(statusBeforeProtection) || earlyProtectionBeganBeforeClosing)
                && "CLOSING".equals(current.getStatus())) {
                try {
                    dispatchReservedCloses(instanceId, triggeredRoundId);
                } catch (RuntimeException ex) {
                    log.warn("止损触发平仓预留本周期派发失败，保留任务等待下一监督周期 instanceId={} roundId={}",
                        instanceId, current.getId(), ex);
                }
            }
            boolean bothLegsOpen = "OPEN".equals(current.getLongLegStatus())
                && "OPEN".equals(current.getShortLegStatus());
            if (bothLegsOpen && current.getVersion() != null) {
                if (longProtected && shortProtected && "DEGRADED".equals(current.getStatus())) {
                    try {
                        roundService.transition(current.getId(), "DEGRADED", "OPEN", current.getVersion());
                    } catch (RuntimeException ex) {
                        log.warn("双向策略两腿保护已确认但轮次OPEN状态推进冲突，等待下一监督周期重试 roundId={}",
                            current.getId(), ex);
                    }
                } else if ((!longProtected || !shortProtected) && "OPEN".equals(current.getStatus())) {
                    try {
                        roundService.transition(current.getId(), "OPEN", "DEGRADED", current.getVersion());
                    } catch (RuntimeException ex) {
                        log.warn("双向策略保护未就绪但轮次降级状态推进冲突，保留保护阻断 roundId={}",
                            current.getId(), ex);
                    }
                }
            }
            reconcileTerminalOpenFacts(current);
            if (triggeredRoundId != null) {
                // RESULT may be visible before all user trades, or may still be non-terminal.
                // Keep this bounded wake until the exact round has settled, without re-sending claimed orders.
                if (dispatchClose && ("CLOSING".equals(current.getLongLegStatus())
                    || "CLOSING".equals(current.getShortLegStatus()))) {
                    return false;
                }
                return !(longClosePending && "CLOSING".equals(current.getLongLegStatus()))
                    && !(shortClosePending && "CLOSING".equals(current.getShortLegStatus()))
                    && !unprotectedEntryLeg(current.getLongLegStatus(), longProtected)
                    && !unprotectedEntryLeg(current.getShortLegStatus(), shortProtected);
            }
        }
        return true;
    }

    private void reconcileTerminalOpenFacts(QuantStrategyHedgeRound r) {
        if (r == null || !(mayHaveFailedOpen(r.getLongLegStatus()) || mayHaveFailedOpen(r.getShortLegStatus()))) return;
        try { openingCoordinator.reconcileTerminalOpenFacts(r.getId()); }
        catch (RuntimeException ex) { log.warn("双向开仓终态核验失败，保留轮次等待恢复 roundId={}", r.getId(), ex); }
    }

    private static boolean mayHaveFailedOpen(String leg) {
        return "FAILED".equals(leg) || "DISPATCHING".equals(leg) || "UNKNOWN".equals(leg);
    }

    private QuantStrategyHedgeRound recoverManagedOpenLeg(QuantStrategyHedgeRound round, String leg,
            UnlinkedOpenLegSnapshotContext snapshot, boolean exactFillWake) {
        if (exactFillWake && mayChangeLegDuringRecovery(round, leg)) {
            boolean isLong = "LONG".equals(leg);
            recheckFilledLeg(round, leg, isLong ? round.getLongIdempotencyKey() : round.getShortIdempotencyKey(),
                isLong ? round.getLongOrderId() : round.getShortOrderId());
        }
        ConfirmedOpenLegRecoveryDecision decision = shouldRecoverConfirmedOpenLeg(round, leg, snapshot);
        QuantStrategyHedgeRound current = decision.roundChanged() ? latestRound(round) : round;
        if (!decision.shouldRecover()) {
            return current;
        }
        boolean mayChangeRound = mayChangeLegDuringRecovery(current, leg);
        try {
            recoverLegIfConfirmed(current, leg);
        } catch (RuntimeException ex) {
            log.warn("双向策略单腿成交恢复尚未满足条件，保留原执行身份并继续管理另一腿 roundId={} legKey={}",
                current.getId(), leg, ex);
        }
        return mayChangeRound ? latestRound(current) : current;
    }

    private static Long newlyLinkedPositionId(QuantStrategyHedgeRound before, QuantStrategyHedgeRound after, String leg) {
        boolean isLong = "LONG".equals(leg);
        Long beforeId = isLong ? before.getLongPositionId() : before.getShortPositionId();
        Long afterId = isLong ? after.getLongPositionId() : after.getShortPositionId();
        String state = isLong ? after.getLongLegStatus() : after.getShortLegStatus();
        String previousState = isLong ? before.getLongLegStatus() : before.getShortLegStatus();
        return afterId != null && "OPEN".equals(state) && (!"OPEN".equals(previousState) || !afterId.equals(beforeId))
            ? afterId : null;
    }

    private static boolean unprotectedEntryLeg(String status, boolean protectedOnExchange) {
        return status != null && RECOVERABLE_LEG_STATUSES.contains(status) && !protectedOnExchange;
    }

    private void recheckFilledLeg(QuantStrategyHedgeRound round, String leg, String key, Long orderId) {
        if (key == null || orderId == null) {
            return;
        }
        try {
            executionCapability.recheckFilledHedgeOpenForRuntime(round.getCredentialId(), round.getInstanceId(),
                round.getSymbol(), leg, key, orderId);
        } catch (RuntimeException ex) {
            log.debug("双向开仓单腿即时复查暂未完成，等待周期核验 roundId={} legKey={} orderId={}",
                round.getId(), leg, orderId, ex);
        }
    }

    private record UnlinkedOpenLegSnapshotContext(boolean exchangeSnapshotRequired,
                                                    List<ExchangeGateway.PositionSnapshot> snapshots) {
    }

    private UnlinkedOpenLegSnapshotContext queryPositionsForUnlinkedOpenLegs(
            Long instanceId, List<QuantStrategyHedgeRound> rounds) {
        Long credentialId = null;
        for (QuantStrategyHedgeRound round : rounds) {
            if (round == null || !instanceId.equals(round.getInstanceId())
                || round.getCredentialId() == null) {
                continue;
            }
            boolean unlinkedOpenLong = "OPEN".equals(round.getLongLegStatus()) && round.getLongPositionId() == null;
            boolean unlinkedOpenShort = "OPEN".equals(round.getShortLegStatus()) && round.getShortPositionId() == null;
            if (!unlinkedOpenLong && !unlinkedOpenShort) {
                continue;
            }
            if (credentialId != null && !credentialId.equals(round.getCredentialId())) {
                log.error("双向策略同一实例的未关联空仓腿指向多个交易凭证，拒绝空仓恢复 instanceId={}", instanceId);
                return new UnlinkedOpenLegSnapshotContext(true, null);
            }
            credentialId = round.getCredentialId();
        }
        if (credentialId == null) {
            return new UnlinkedOpenLegSnapshotContext(false, null);
        }
        try {
            var credential = executionCapability.requireRuntimeCredential(credentialId);
            if (credential == null || credential.runMode() == null) {
                throw new IllegalStateException("交易凭证缺少运行模式，无法核验账户持仓快照");
            }
            if ("PAPER".equalsIgnoreCase(credential.runMode())) {
                return new UnlinkedOpenLegSnapshotContext(false, null);
            }
            if (!Set.of("LIVE", "TESTNET").contains(credential.runMode().toUpperCase(java.util.Locale.ROOT))) {
                throw new IllegalStateException("不支持当前运行模式的账户空仓恢复: " + credential.runMode());
            }
            List<ExchangeGateway.PositionSnapshot> snapshots =
                executionCapability.reconcilePositionsForOpenRecovery(credentialId);
            if (snapshots == null) {
                throw new IllegalStateException("公共执行服务未返回完整账户持仓快照");
            }
            return new UnlinkedOpenLegSnapshotContext(true, List.copyOf(snapshots));
        } catch (SnapshotSupersededException ex) {
            log.info("双向策略未关联腿的快照已被更新的私有流事件取代，本轮不使用旧快照 instanceId={} credentialId={}",
                instanceId, credentialId);
            return new UnlinkedOpenLegSnapshotContext(true, null);
        } catch (RuntimeException ex) {
            log.warn("双向策略未关联开仓腿无法取得完整账户持仓事实，保留恢复阻断 instanceId={} credentialId={}",
                instanceId, credentialId, ex);
            return new UnlinkedOpenLegSnapshotContext(true, null);
        }
    }

    private record ConfirmedOpenLegRecoveryDecision(boolean shouldRecover, boolean roundChanged) {
    }

    /**
     * 对 LIVE/TESTNET 未关联 OPEN 腿，必须先用完整账户快照证明其仍有仓或已空仓收敛；
     * 快照缺失/身份冲突时跳过普通持仓关联，不能退回使用可能过期的本地持仓行。
     */
    private ConfirmedOpenLegRecoveryDecision shouldRecoverConfirmedOpenLeg(QuantStrategyHedgeRound round, String legKey,
            UnlinkedOpenLegSnapshotContext context) {
        if (round == null || round.getVersion() == null
            || !("LONG".equals(legKey) ? "OPEN".equals(round.getLongLegStatus())
                && round.getLongPositionId() == null
                : "OPEN".equals(round.getShortLegStatus()) && round.getShortPositionId() == null)) {
            return new ConfirmedOpenLegRecoveryDecision(true, false);
        }
        if (!context.exchangeSnapshotRequired()) {
            return new ConfirmedOpenLegRecoveryDecision(true, false);
        }
        if (context.snapshots() == null) {
            return new ConfirmedOpenLegRecoveryDecision(false, false);
        }
        try {
            boolean flatRecovered = positionLinkService.reconcileConfirmedFlatOpenPosition(
                round.getId(), legKey, round.getVersion(), context.snapshots());
            if (flatRecovered) {
                log.info("双向策略未关联开仓腿已按完整账户空仓快照恢复为CLOSED roundId={} legKey={}",
                    round.getId(), legKey);
            }
            return new ConfirmedOpenLegRecoveryDecision(!flatRecovered, flatRecovered);
        } catch (RuntimeException ex) {
            log.warn("双向策略未关联开仓腿空仓恢复未能通过订单、成交分配及持仓身份核验，保留原恢复门禁 roundId={} legKey={}",
                round.getId(), legKey, ex);
            return new ConfirmedOpenLegRecoveryDecision(false, false);
        }
    }

    private boolean mayChangeLegDuringRecovery(QuantStrategyHedgeRound round, String legKey) {
        if (round == null || round.getCredentialId() == null) {
            return false;
        }
        boolean isLong = "LONG".equals(legKey);
        String status = isLong ? round.getLongLegStatus() : round.getShortLegStatus();
        Long positionId = isLong ? round.getLongPositionId() : round.getShortPositionId();
        String idempotencyKey = isLong ? round.getLongIdempotencyKey() : round.getShortIdempotencyKey();
        return RECOVERABLE_LEG_STATUSES.contains(status)
            && !("OPEN".equals(status) && positionId != null)
            && idempotencyKey != null && !idempotencyKey.isBlank();
    }

    private QuantStrategyHedgeRound latestRound(QuantStrategyHedgeRound fallback) {
        if (fallback == null || fallback.getId() == null) {
            return fallback;
        }
        QuantStrategyHedgeRound latest = roundService.findById(fallback.getId());
        return latest == null ? fallback : latest;
    }

    private boolean ensureOpenLegProtection(QuantStrategyHedgeRound round, String legKey) {
        boolean isLong = "LONG".equals(legKey);
        String legStatus = isLong ? round.getLongLegStatus() : round.getShortLegStatus();
        Long positionId = isLong ? round.getLongPositionId() : round.getShortPositionId();
        if (!"OPEN".equals(legStatus) || positionId == null || positionId <= 0) {
            return false;
        }
        try {
            try {
                return protectionCoordinator.ensureHardStop(round.getId(), legKey);
            } catch (DualHedgeProtectionPositionResolver.RemainingQuantityNotConfirmedException pending) {
                return refreshAndResumeRemainingProtection(round, legKey, positionId, pending);
            }
        } catch (RuntimeException ex) {
            retainBlockedProtection(round, ex);
            log.warn("双向策略持仓监督未能确认单腿硬止损，保留保护阻断并继续管理另一腿 roundId={} legKey={}",
                round.getId(), legKey, ex);
            return false;
        }
    }

    private boolean refreshAndResumeRemainingProtection(QuantStrategyHedgeRound round, String leg, Long positionId,
            DualHedgeProtectionPositionResolver.RemainingQuantityNotConfirmedException pending) {
        if (round.getCredentialId() == null || !Objects.equals(round.getCredentialId(), pending.credentialId())
            || !positionId.equals(pending.positionId()) || !Objects.equals(round.getSymbol(), pending.symbol())) {
            throw pending;
        }
        try {
            var matching = executionCapability.reconcilePositionsForOpenRecovery(round.getCredentialId()).stream()
                .filter(item -> round.getSymbol().equalsIgnoreCase(item.symbol()) && leg.equalsIgnoreCase(item.side()))
                .toList();
            if (matching.size() == 1 && matching.getFirst().quantity() != null
                && pending.expectedQuantity().compareTo(matching.getFirst().quantity()) == 0) {
                // Resolver rechecks exact credentials, cycle state and quantity against committed rows again.
                return protectionCoordinator.ensureHardStop(round.getId(), leg, pending);
            }
        } catch (SnapshotSupersededException | DualHedgeProtectionPositionResolver.RemainingQuantityNotConfirmedException ex) {
            // New private-stream facts superseded the refresh, or the committed row is not yet usable.
        } catch (RuntimeException ex) {
            retainFillWake(round.getInstanceId(), round.getId());
            throw ex;
        }
        retainFillWake(round.getInstanceId(), round.getId());
        log.debug("双向首次止盈剩余数量待交易所快照确认，保留同轮次复查 roundId={} legKey={} expectedQuantity={}",
            round.getId(), leg, pending.expectedQuantity());
        return false;
    }

    /**
     * 只尝试结算已进入 CLOSING 的腿；成交事实、归属和剩余数量由结算核验器完整证明。
     * 未达到核验条件时保留原状态，不能影响另一条已确认持仓腿的保护核验。
     * @return 是否因交易所成交事实暂不可查而需要短窗口复查
     */
    private boolean settleCloseIfConfirmed(QuantStrategyHedgeRound round, String legKey) {
        if (round == null || round.getId() == null || !"CLOSING".equals(round.getStatus())) {
            return false;
        }
        String legStatus = "LONG".equals(legKey) ? round.getLongLegStatus() : round.getShortLegStatus();
        if (!"CLOSING".equals(legStatus)) {
            return false;
        }
        CloseEvidenceKey proofKey = null;
        ExactOrderFact exactFact = null;
        long verifiedAt = 0;
        try {
            if (closeSettlementCoordinator.recoverDefinitelyFailed(round.getId(), legKey)) {
                return false;
            }
            boolean exactOrderFillReconciled = false;
            QuantStrategyHedgeCloseFactVerifier.ExactCloseRule closeRule = null;
            QuantStrategyPositionState position = positionStateService.findByInstance(round.getInstanceId(), legKey);
            if (position != null && position.getPendingIdempotencyKey() != null
                && round.getCredentialId() != null) {
                QuantExecutionRecord execution = executionRecordService.find(
                    round.getCredentialId(), position.getPendingIdempotencyKey());
                if (ExecutionRecordService.requiresProtectionRecheck(execution)) {
                    var remaining = DualHedgeCloseReservationConsumer.exchangeLegQuantity(
                        executionCapability.queryClosePositionsForRuntime(round.getCredentialId(), round.getSymbol()),
                        round.getSymbol(), legKey);
                    closeSettlementCoordinator.recoverDefinitelyFailed(round.getId(), legKey, execution.getId(), remaining);
                    return false;
                }
                if (execution != null && "CLOSE".equals(execution.getOperationType())
                    && Objects.equals(round.getCredentialId(), execution.getCredentialId())
                    && Objects.equals(round.getStrategyId(), execution.getStrategyId())
                    && Objects.equals(round.getInstanceId(), execution.getStrategyInstanceId())
                    && Objects.equals(round.getSymbol(), execution.getSymbol())
                    && position.getPositionId() != null && Objects.equals(position.getPositionId(), execution.getPositionId())
                    && Objects.equals(position.getPositionId(),
                        "LONG".equals(legKey) ? round.getLongPositionId() : round.getShortPositionId())
                    && position.getPositionCycleKey() != null
                    && Objects.equals(position.getPositionCycleKey(), execution.getPositionCycleKey())
                    && Objects.equals(position.getPendingClientOrderId(), execution.getClientOrderId())
                    && Set.of("RESERVED", "PENDING", "UNKNOWN").contains(
                        execution.getExecutionStatus() == null ? "" : execution.getExecutionStatus())) {
                    if ("UNKNOWN".equals(execution.getExecutionStatus()) && execution.getExchangeOrderId() == null
                        && (execution.getExchangeOrderStatus() == null || execution.getExchangeOrderStatus().isBlank())
                        && "EXIT_PENDING".equals(position.getStatus()) && "CLOSE".equals(position.getPendingAction())
                        && Objects.equals(position.getPendingIdempotencyKey(), execution.getIdempotencyKey())
                        && Objects.equals(position.getInstanceId(), round.getInstanceId()) && legKey.equals(position.getLegKey())
                        && position.getPendingClientOrderId() != null && !position.getPendingClientOrderId().isBlank()
                        && position.getOpenedAt() != null && position.getPositionQty() != null && position.getPositionQty().signum() > 0
                        && position.getInitialPositionQty() != null && position.getPositionQty().compareTo(position.getInitialPositionQty()) == 0) {
                        replayIndependentNativeClose(round,legKey,position);
                    }
                    // A native child's accounting never settles this independent in-flight command; no resend.
                    return false;
                }
                if (execution != null && "CLOSE".equalsIgnoreCase(execution.getOperationType())
                    && Set.of("CONFIRMED", "RECOVERED").contains(
                        execution.getExecutionStatus() == null ? "" : execution.getExecutionStatus().toUpperCase(java.util.Locale.ROOT))
                    && Set.of("FILLED", "CANCELED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED").contains(
                        execution.getExchangeOrderStatus() == null ? "" : execution.getExchangeOrderStatus().toUpperCase(java.util.Locale.ROOT))
                    && execution.getExchangeOrderId() != null) {
                    QuantOrder order = orderMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QuantOrder>()
                        .eq(QuantOrder::getCredentialId, round.getCredentialId())
                        .eq(QuantOrder::getSymbol, round.getSymbol())
                        .eq(QuantOrder::getExchangeOrderId, execution.getExchangeOrderId()));
                    if (order != null && order.getExecutedQuantity() != null
                        && order.getExecutedQuantity().signum() > 0) {
                        proofKey = new CloseEvidenceKey(round.getCredentialId(), round.getId(), legKey, position.getPositionCycleKey());
                        exactFact = new ExactOrderFact(execution.getExchangeOrderId(), order.getClientOrderId(), order.getStatus(),
                            order.getOriginalQuantity(), order.getExecutedQuantity(), order.getUpdatedAt());
                        var remembered = blockedCloseProofs.get(proofKey);
                        if (remembered != null && exactFact.equals(remembered.exact())
                            && System.nanoTime() - remembered.exactAtNanos() < CLOSE_PROOF_WINDOW_NANOS) {
                            verifiedAt = remembered.exactAtNanos();
                        } else {
                            int fillCount = executionCapability.reconcileOrderFillsForRuntime(
                                round.getCredentialId(), round.getSymbol(), execution.getExchangeOrderId());
                            verifiedAt = System.nanoTime();
                            log.info("双向策略平仓订单成交补采完成，等待归属和结算核验 roundId={} legKey={} orderId={} exchangeFillCount={}",
                                round.getId(), legKey, execution.getExchangeOrderId(), fillCount);
                        }
                        exactOrderFillReconciled = true;
                        if ("FIRST_TAKE_PROFIT".equals(position.getPendingAction())
                            && "MARKET".equalsIgnoreCase(order.getOrderType()) && "FILLED".equalsIgnoreCase(order.getStatus())
                            && order.getOriginalQuantity() != null && execution.getTargetQuantity() != null
                            && order.getOriginalQuantity().compareTo(execution.getTargetQuantity()) < 0) {
                            closeRule = new QuantStrategyHedgeCloseFactVerifier.ExactCloseRule(
                                round.getCredentialId(), execution.getExchangeOrderId(),
                                executionCapability.queryCloseQuantityRuleForRuntime(round.getCredentialId(), round.getSymbol()));
                        }
                    }
                }
            }
            if (closeRule != null) {
                closeSettlementCoordinator.settleAfterExactOrderFillReconciliation(round.getId(), legKey, closeRule);
            } else if (exactOrderFillReconciled) {
                closeSettlementCoordinator.settleAfterExactOrderFillReconciliation(round.getId(), legKey);
            } else {
                closeSettlementCoordinator.settle(round.getId(), legKey);
            }
            if (proofKey != null) {
                blockedCloseProofs.remove(proofKey);
            }
        } catch (QuantStrategyHedgeCloseFactVerifier.PendingHedgeAttributionException pending) {
            if (proofKey != null && exactFact != null && exactFact.orderId().equals(pending.closeOrderId)
                && Objects.equals(proofKey.cycleKey(), pending.cycleKey)) {
                long now = System.nanoTime();
                var previous = blockedCloseProofs.get(proofKey);
                boolean report = previous == null || !exactFact.equals(previous.exact())
                    || !Objects.equals(pending.provenChildOrderId, previous.childId());
                boolean recheckChild = pending.provenChildOrderId != null
                    && (report || now - previous.retryChildAfterNanos() >= 0);
                blockedCloseProofs.put(proofKey, new BlockedCloseProof(exactFact, verifiedAt, pending.provenChildOrderId,
                    recheckChild ? now + CLOSE_CHILD_BACKOFF_NANOS : report ? now : previous.retryChildAfterNanos()));
                if (report) {
                    log.warn("双向平仓已取得成交但等待归属 roundId={} legKey={} {}", round.getId(), legKey, pending.getMessage());
                }
                if (recheckChild) {
                    try {
                        int count = executionCapability.reconcileOrderFillsForRuntime(
                            round.getCredentialId(), round.getSymbol(), pending.provenChildOrderId);
                        log.info("双向策略已补采保护子单成交，按原持仓周期核验 roundId={} legKey={} childOrderId={} exchangeFillCount={}",
                            round.getId(), legKey, pending.provenChildOrderId, count);
                        retainFillWake(round.getInstanceId(), round.getId());
                        return true;
                    } catch (RuntimeException unavailable) {
                        log.debug("已核实的保护子单成交归属补采暂不可用 roundId={} orderId={}",
                            round.getId(), pending.provenChildOrderId, unavailable);
                    }
                }
            }
            return false;
        } catch (OrderFillFactsPendingException pending) {
            if (proofKey != null) {
                blockedCloseProofs.remove(proofKey);
            }
            retainFillWake(round.getInstanceId(), round.getId());
            log.debug("双向策略平仓成交事实暂不可查，保留同轮次限时复查 roundId={} legKey={} reason={}",
                round.getId(), legKey, pending.getMessage());
            return true;
        } catch (RuntimeException ex) {
            log.warn("双向策略平仓事实尚未满足自动结算条件，保留待恢复状态 roundId={} legKey={}",
                round.getId(), legKey, ex);
        }
        return false;
    }

    private void replayIndependentNativeClose(QuantStrategyHedgeRound round, String leg, QuantStrategyPositionState p) {
        var key = new CloseEvidenceKey(round.getCredentialId(),round.getId(),"NATIVE:" + leg,p.getPositionCycleKey());
        if (!claimCloseEvidenceRetry(key,30)) return;
        var result = nativeCloseAllocations.replay(new org.dromara.quant.execution.spi.VerifiedNativeCloseAllocations.Scope(
            round.getCredentialId(),round.getStrategyId(),round.getInstanceId(),round.getSymbol(),leg,p.getPositionId(),
            p.getPositionCycleKey(),p.getPositionQty(),p.getOpenedAt(),p.getPendingClientOrderId()));
        if (result.needsExactOrderFills() != null) {
            // Outside the short allocation transaction: query ONLY the canonical native child. Never the UNKNOWN command.
            executionCapability.reconcileOrderFillsForRuntime(round.getCredentialId(),round.getSymbol(),result.needsExactOrderFills());
        } else if (result.allocated() > 0) {
            log.info("已对原生保护子单成交独立分账，原平仓命令仍待核验 roundId={} legKey={} fillCount={}",round.getId(),leg,result.allocated());
        }
    }

    private boolean claimCloseEvidenceRetry(CloseEvidenceKey key, int seconds) {
        var now = java.time.Instant.now();
        closeEvidenceRetry.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
        return closeEvidenceRetry.size() < 512 && closeEvidenceRetry.putIfAbsent(key,now.plusSeconds(seconds)) == null;
    }

    private void recoverLegBeforeAdmission(QuantStrategyHedgeRound round, String legKey) {
        try {
            recoverLegIfConfirmed(round, legKey);
        } catch (QuantStrategyHedgePositionLinkService.PositionLinkConflictException ex) {
            // 归属冲突仍留在原腿，后续准入继续按持久化事实判定。不要跳过另一腿的恢复和保护核验。
            log.warn("双向策略启动前持仓归属未确认，保留相应腿的阻断并继续核验另一腿 roundId={} legKey={} reason={}",
                round.getId(), legKey, ex.getMessage());
        }
    }

    private void recoverLegIfConfirmed(QuantStrategyHedgeRound round, String legKey) {
        if (round == null || round.getId() == null || round.getCredentialId() == null) {
            return;
        }
        boolean isLong = "LONG".equals(legKey);
        String legStatus = isLong ? round.getLongLegStatus() : round.getShortLegStatus();
        String idempotencyKey = isLong ? round.getLongIdempotencyKey() : round.getShortIdempotencyKey();
        Long linkedPositionId = isLong ? round.getLongPositionId() : round.getShortPositionId();
        if ("OPEN".equals(legStatus) && linkedPositionId != null) {
            reconcileClosedLinkedLeg(round, legKey, linkedPositionId);
            return;
        }
        if (!RECOVERABLE_LEG_STATUSES.contains(legStatus)
            || idempotencyKey == null || idempotencyKey.isBlank()) {
            return;
        }

        QuantExecutionRecord execution = executionRecordService.find(round.getCredentialId(), idempotencyKey);
        if (execution == null || !"RECOVERED".equalsIgnoreCase(execution.getExecutionStatus())
            || execution.getExchangeOrderId() == null
            || !TERMINAL_ORDER_STATUSES.contains(execution.getExchangeOrderStatus() == null
                ? "" : execution.getExchangeOrderStatus().toUpperCase(java.util.Locale.ROOT))) {
            return;
        }
        try {
            int exchangeFillCount = executionCapability.reconcileOrderFillsForRuntime(
                round.getCredentialId(), round.getSymbol(), execution.getExchangeOrderId());
            log.info("双向策略订单成交明细同步完成（不代表策略成交分配成功） roundId={} legKey={} orderId={} exchangeFillCount={}",
                round.getId(), legKey, execution.getExchangeOrderId(), exchangeFillCount);
        } catch (RuntimeException ex) {
            log.warn("双向策略订单成交事实尚未完整，暂缓持仓关联和保护恢复 roundId={} legKey={} orderId={}",
                round.getId(), legKey, execution.getExchangeOrderId(), ex);
            return;
        }
        final List<ExchangeGateway.PositionSnapshot> snapshots;
        try {
            snapshots = java.util.Objects.requireNonNull(
                executionCapability.reconcilePositionsForOpenRecovery(round.getCredentialId()),
                "公共执行服务未返回已提交的账户持仓快照");
        } catch (SnapshotSupersededException ex) {
            log.info("双向策略开仓恢复快照已被更新的私有流事件取代，本轮不使用旧快照 roundId={} legKey={} orderId={}",
                round.getId(), legKey, execution.getExchangeOrderId());
            return;
        } catch (RuntimeException ex) {
            log.warn("双向策略账户持仓快照查询或提交失败，保持开仓腿恢复阻断 roundId={} legKey={} orderId={}",
                round.getId(), legKey, execution.getExchangeOrderId(), ex);
            return;
        }
        try {
            if (recoveryService.recoverConfirmedOpenLegAfterFlatSnapshot(round.getId(), legKey, snapshots)) {
                log.info("双向策略按账户空仓快照收敛未关联的已结束开仓周期 roundId={} legKey={} orderId={}",
                    round.getId(), legKey, execution.getExchangeOrderId());
                return;
            }
        } catch (RuntimeException ex) {
            log.warn("双向策略已取得账户持仓快照，但开仓腿状态或成交归属未通过恢复校验 roundId={} legKey={} orderId={}",
                round.getId(), legKey, execution.getExchangeOrderId(), ex);
            return;
        }
        try {
            recoveryService.recoverConfirmedOpenLeg(round.getId(), legKey);
        } catch (QuantStrategyHedgePositionLinkService.PositionLinkConflictException ex) {
            if (!reconcileMissingCloseEvidence(round, legKey, ex.missingCloseFill())) {
                throw ex;
            }
            recoveryService.recoverConfirmedOpenLeg(round.getId(), legKey);
        }
    }

    private boolean reconcileMissingCloseEvidence(QuantStrategyHedgeRound round, String legKey,
            QuantStrategyHedgePositionLinkService.MissingCloseFill missing) {
        if (missing == null || closeIntents == null) {
            return false;
        }
        var key = new CloseEvidenceKey(round.getCredentialId(), round.getId(), legKey, missing.cycleKey());
        if (!claimCloseEvidenceRetry(key,120)) {
            return false;
        }
        Long orderId = null;
        try {
            String side = "LONG".equals(legKey) ? "SELL" : "BUY";
            List<Long> candidates = closeIntents.findCloseOrderIdsByCycle(round.getCredentialId(), round.getSymbol(),
                round.getInstanceId(), missing.cycleKey(), legKey, side, missing.quantity());
            if (candidates == null || candidates.size() != 1 || candidates.getFirst() == null) {
                log.warn("双向策略缺少唯一可补采的同周期减仓订单，保留归属阻断 roundId={} legKey={} cycleKey={} missingCloseQty={} candidateCount={}",
                    round.getId(), legKey, missing.cycleKey(), missing.quantity(), candidates == null ? 0 : candidates.size());
                return false;
            }
            orderId = candidates.getFirst();
            var order = orderMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, round.getCredentialId())
                .eq(QuantOrder::getSymbol, round.getSymbol())
                .eq(QuantOrder::getExchangeOrderId, orderId));
            if (order == null || !orderId.equals(order.getExchangeOrderId())
                || !round.getCredentialId().equals(order.getCredentialId()) || !round.getSymbol().equals(order.getSymbol())
                || order.getStrategyId() != null && !Objects.equals(round.getStrategyId(), order.getStrategyId())
                || order.getStrategyInstanceId() != null && !Objects.equals(round.getInstanceId(), order.getStrategyInstanceId())
                || !side.equals(order.getSide()) || !legKey.equals(order.getPositionSide())
                || order.getExecutedQuantity() == null || order.getExecutedQuantity().compareTo(missing.quantity()) != 0) {
                return false;
            }
            int count = executionCapability.reconcileOrderFillsForRuntime(round.getCredentialId(), round.getSymbol(), orderId);
            if (count <= 0) {
                return false;
            }
            // REST receipt alone is insufficient. Retry original allocation and account-quantity checks on a fresh snapshot.
            return executionCapability.reconcilePositionsForOpenRecovery(round.getCredentialId()) != null;
        } catch (RuntimeException e) {
            log.warn("双向策略同周期减仓订单补采未完成，保留原归属阻断 roundId={} legKey={} orderId={}",
                round.getId(), legKey, orderId, e);
            return false;
        }
    }

    private void reconcileClosedLinkedLeg(QuantStrategyHedgeRound round, String legKey, Long positionId) {
        QuantStrategyPositionState state = positionStateService.findByInstance(round.getInstanceId(), legKey);
        if (state == null || !Objects.equals(positionId, state.getPositionId())
            || !"CLOSED".equals(state.getStatus()) || state.getPositionQty() == null
            || state.getPositionQty().signum() != 0 || state.getPendingAction() != null
            || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || !Boolean.TRUE.equals(state.getProtectionRecoveryRequired())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            || Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            || Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(state.getUnsafeRecovery())) {
            return;
        }
        QuantStrategyHedgeRound current = roundService.findById(round.getId());
        if (current == null || !Objects.equals(current.getInstanceId(), round.getInstanceId())) {
            return;
        }
        Long orderId = "LONG".equals(legKey) ? current.getLongOrderId() : current.getShortOrderId();
        String currentIdempotencyKey = "LONG".equals(legKey)
            ? current.getLongIdempotencyKey() : current.getShortIdempotencyKey();
        String clientOrderId = "LONG".equals(legKey)
            ? current.getLongClientOrderId() : current.getShortClientOrderId();
        if (current.getVersion() == null || orderId == null
            || currentIdempotencyKey == null || clientOrderId == null) {
            return;
        }
        try {
            roundService.reconcileFlatPositionLeg(current.getId(), legKey, positionId, orderId,
                currentIdempotencyKey, clientOrderId, current.getVersion());
        } catch (RuntimeException ex) {
            log.warn("双向策略已关闭持仓腿尚未同步轮次状态，等待下一次恢复 roundId={} legKey={} positionId={}",
                current.getId(), legKey, positionId, ex);
        }
    }
}
