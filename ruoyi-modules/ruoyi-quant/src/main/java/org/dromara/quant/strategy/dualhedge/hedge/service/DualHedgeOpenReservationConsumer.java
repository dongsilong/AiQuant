package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.ExecutionResult;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.OpenPositionCommand;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.market.AccountBalanceCache;
import org.dromara.quant.market.AccountPositionCache;
import org.dromara.quant.risk.OpenCapacityService;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.DualHedgeSlopeSignalEvaluator;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 双向策略 OPEN RESERVED 消费者。
 *
 * <p>只消费已持久化的轮次和冻结参数快照；交易所执行统一通过公共策略 SPI 提交。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DualHedgeOpenReservationConsumer implements org.springframework.context.ApplicationEventPublisherAware {

    record FilledHedgeOpen(Long instanceId, Long roundId, boolean perLeg, String legKey, String timingMode) {
        FilledHedgeOpen(Long instanceId, Long roundId, boolean perLeg, String legKey) {
            this(instanceId,roundId,perLeg,legKey,null);
        }
        // Preserve event identity; the mode is observation-only.
        @Override public boolean equals(Object o) {
            return this==o || o instanceof FilledHedgeOpen other
                && java.util.Objects.equals(instanceId,other.instanceId) && java.util.Objects.equals(roundId,other.roundId)
                && perLeg==other.perLeg && java.util.Objects.equals(legKey,other.legKey);
        }
        @Override public int hashCode() {
            int h=java.util.Objects.hashCode(instanceId);
            h=31*h+java.util.Objects.hashCode(roundId);h=31*h+Boolean.hashCode(perLeg);
            return 31*h+java.util.Objects.hashCode(legKey);
        }
        FilledHedgeOpen(Long instanceId, Long roundId, boolean perLeg) {
            this(instanceId, roundId, perLeg, null);
        }
        FilledHedgeOpen(Long instanceId, Long roundId) {
            this(instanceId, roundId, false);
        }
    }
    private org.springframework.core.task.TaskExecutor testnetLegExecutor;

    @org.springframework.beans.factory.annotation.Autowired
    void setTestnetLegExecutor(
            @org.springframework.beans.factory.annotation.Qualifier("quantTestnetHedgeLegExecutor")
            org.springframework.core.task.TaskExecutor executor) {
        this.testnetLegExecutor = executor;
    }
    private org.springframework.context.ApplicationEventPublisher events;

    @Override
    public void setApplicationEventPublisher(org.springframework.context.ApplicationEventPublisher publisher) {
        this.events = publisher;
    }

    private final QuantStrategyHedgeRoundService roundService;
    private final QuantStrategyHedgeOpeningCoordinator openingCoordinator;
    private final StrategyRuntimeExecutionCapability executionService;
    private final ExecutionRecordService executionRecordService;
    private final AccountBalanceCache balanceCache;
    private final AccountPositionCache positionCache;
    private final StrategyRuntimeLeaseService leaseService;

    /**
     * 先原子预留双腿容量并推进轮次，再在事务外逐腿领取并派发。
     * 重入时只处理仍处于 DISPATCHING 的腿；执行账本不再是 RESERVED 的订单不会被重发。
     */
    public void consume(Long roundId, StrategyRuntimeInstanceContext context,
                        Long expectedCredentialRuntimeVersion,
                        RuntimeTradingPreparationSnapshot preparation) {
        if (roundId == null || context == null || expectedCredentialRuntimeVersion == null
            || expectedCredentialRuntimeVersion <= 0 || preparation == null) {
            throw new IllegalArgumentException("双向开仓消费上下文不完整");
        }

        QuantStrategyHedgeRound round = roundService.findById(roundId);
        if (round == null || round.getId() == null || !Objects.equals(round.getInstanceId(), context.instanceId())
            || !Objects.equals(round.getCredentialId(), context.credentialId())) {
            throw new IllegalStateException("双向开仓轮次与实例上下文不匹配");
        }
        boolean reserve = "SIGNAL_READY".equals(round.getStatus());
        if (!reserve && !Set.of("OPENING", "DEGRADED").contains(round.getStatus())) {
            return;
        }
        if (reserve && (!"NOT_STARTED".equals(round.getLongLegStatus())
            || !"NOT_STARTED".equals(round.getShortLegStatus()))) {
            throw new IllegalStateException("SIGNAL_READY 双向轮次腿状态不一致");
        }

        context.requireCurrentEntryLease();
        long computeEpoch = context.requireCurrentComputeEpoch();
        FrozenExecutionSnapshot frozen = readFrozenSnapshot(round);
        if (discardStaleComputeEpoch(round, frozen, computeEpoch)) {
            return;
        }
        RuntimeCredentialSnapshot credential = requireDispatchCredential(round, expectedCredentialRuntimeVersion);
        if (discardExpiredSignal(round, credential.runMode())) {
            return;
        }
        if (round.getReferencePrice() == null || round.getReferencePrice().signum() <= 0
            || round.getLeverage() == null || round.getLeverage() <= 0
            || round.getSignalEventTime() == null
            || preparation.rule() == null || !frozen.rule().matches(preparation.rule())
            || !DualHedgeFirstProfitPolicy.matchesFrozenLotRule(round.getStrategyParamsSnapshot(), preparation.rule())
            || preparation.positionMode() == null || !preparation.positionMode().hedgeMode()
            || !round.getSymbol().equalsIgnoreCase(preparation.rule().symbol())
            || !"TRADING".equalsIgnoreCase(preparation.rule().status())) {
            throw new IllegalStateException("双向开仓冻结规则、杠杆、价格或 Hedge Mode 已变化，拒绝派发");
        }
        executionService.requireCurrentPreparationForRuntime(round.getCredentialId(), round.getSymbol(), preparation);

        BigDecimal quantity = frozen.quantityPerLeg();
        OpenPositionCommand longCommand = command(round, credential, preparation, frozen, quantity,
            "BUY", "LONG", round.getLongIdempotencyKey(), computeEpoch, expectedCredentialRuntimeVersion);
        OpenPositionCommand shortCommand = command(round, credential, preparation, frozen, quantity,
            "SELL", "SHORT", round.getShortIdempotencyKey(), computeEpoch, expectedCredentialRuntimeVersion);

        if (reserve) {
            AccountBalanceCache.SnapshotView balanceView = balanceCache.requireSnapshotView(round.getCredentialId());
            AccountPositionCache.SnapshotView positionView = positionCache.requireSnapshotView(round.getCredentialId());
            var balance = balanceView.snapshot();
            long now = System.nanoTime();
            long maxSnapshotSkew = balance == null ? 0 : balance.expiresAtNanos() - balanceView.snapshotAtNanos();
            long snapshotSkew = Math.abs(balanceView.snapshotAtNanos() - positionView.snapshotAtNanos());
            if (balance == null || !balance.fresh() || !Objects.equals(balance.credentialId(), round.getCredentialId())
                || balance.equityBalance() == null || balance.equityBalance().signum() <= 0
                || balanceView.snapshotAtNanos() > now || positionView.snapshotAtNanos() > now
                || maxSnapshotSkew <= 0 || snapshotSkew > maxSnapshotSkew) {
                throw new IllegalStateException("双向开仓账户余额或持仓快照不可信，拒绝预留");
            }
            context.requireCurrentEntryLease();
            if (context.requireCurrentComputeEpoch() != computeEpoch) {
                throw new IllegalStateException("双向开仓 COMPUTE epoch 已变化，拒绝预留");
            }
            requireDispatchCredential(round, expectedCredentialRuntimeVersion);
            Instant reserveCutoff = executionService.openSignalExpiryCutoffForRuntime(credential.runMode());
            if (discardExpiredSignalAt(round, reserveCutoff)) return;
            Long initialBudgetMs = reserveCutoff == null ? null : java.time.Duration.between(reserveCutoff,
                round.getSignalEventTime().toInstant(ZoneOffset.UTC)).toMillis();
            long reserveStarted = System.nanoTime();
            boolean reserveCommitted = false;
            try {
                openingCoordinator.reserveAndBeginDispatch(round.getId(), round.getVersion(),
                    longCommand, quantity.multiply(round.getReferencePrice()),
                    shortCommand, quantity.multiply(round.getReferencePrice()),
                    positionView.positions(), balance, preparation);
                reserveCommitted = true;
            } catch (OpenCapacityService.CapacityBlockedException ex) {
                if (!ex.signalInvalid()) {
                    throw ex;
                }
                // 持仓互斥或不可恢复风控拒绝使冻结信号失效；共同预留事务已回滚，只终止确认未派发的轮次。
                if (!roundService.abortSignalReady(round.getId())) {
                    throw ex;
                }
                log.warn("双向策略开仓信号因持仓互斥或不可恢复风控拒绝已终止 instanceId={} roundId={} symbol={} reason={}",
                    round.getInstanceId(), round.getId(), round.getSymbol(), ex.getMessage());
                return;
            } finally {
                long elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reserveStarted);
                if (elapsed >= 250 || (initialBudgetMs != null && elapsed >= initialBudgetMs)) {
                    log.info("双向共同预留耗时 instanceId={} roundId={} committed={} reserveTxMs={} startBudgetMs={} endBudgetEstimateMs={}",
                        round.getInstanceId(), round.getId(), reserveCommitted, elapsed, initialBudgetMs,
                        initialBudgetMs == null ? null : initialBudgetMs - elapsed);
                }
            }
            round = roundService.findById(round.getId());
            if (round == null || !"OPENING".equals(round.getStatus())) {
                throw new IllegalStateException("双向开仓共同预留已提交但轮次未进入 OPENING");
            }
        }

        boolean requiresTradeLease = "LIVE".equalsIgnoreCase(credential.runMode())
            || "TESTNET".equalsIgnoreCase(credential.runMode());
        if (discardExpiredSignal(round, credential.runMode())) {
            return;
        }
        if ("LIVE".equalsIgnoreCase(credential.runMode()) && testnetLegExecutor == null
            && "OPENING".equals(round.getStatus()) && "DISPATCHING".equals(round.getLongLegStatus())
            && "DISPATCHING".equals(round.getShortLegStatus())) {
            log.warn("LIVE 双腿并行派发器未就绪，保留预留等待恢复 roundId={}", round.getId());
            return;
        }
        if (("LIVE".equalsIgnoreCase(credential.runMode()) || "TESTNET".equalsIgnoreCase(credential.runMode())) && testnetLegExecutor != null
            && "OPENING".equals(round.getStatus()) && "DISPATCHING".equals(round.getLongLegStatus())
            && "DISPATCHING".equals(round.getShortLegStatus())
            && dispatchParallelPair(round, context, expectedCredentialRuntimeVersion, computeEpoch, frozen, credential.runMode())) {
            discardExpiredSignal(round, credential.runMode());
            return;
        }
        boolean longFilled = dispatchLeg(round, context, expectedCredentialRuntimeVersion, computeEpoch, frozen, requiresTradeLease,
            "LONG", round.getLongIdempotencyKey(), null);
        if (longFilled) {
            publishFilled(round, "LONG", null);
        }
        if (!discardExpiredSignal(round, credential.runMode())) {
            boolean shortFilled = dispatchLeg(round, context, expectedCredentialRuntimeVersion, computeEpoch, frozen, requiresTradeLease,
                "SHORT", round.getShortIdempotencyKey(), null);
            if (shortFilled) {
                publishFilled(round, "SHORT", null);
            }
            discardExpiredSignal(round, credential.runMode());
        }
    }

    /** Parallel network paths still use separate durable claims, tickets and exchange-order identities. */
    private boolean dispatchParallelPair(QuantStrategyHedgeRound round, StrategyRuntimeInstanceContext context,
            Long runtimeVersion, long epoch, FrozenExecutionSnapshot frozen, String runMode) {
        java.util.concurrent.CompletableFuture<Void> shortLeg;
        try {
            shortLeg = java.util.concurrent.CompletableFuture.runAsync(
                () -> dispatchParallelLeg(round, context, runtimeVersion, epoch, frozen, "SHORT",
                    round.getShortIdempotencyKey(), runMode), testnetLegExecutor);
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            // No auxiliary work has been accepted. Continue through the original sequential path.
            log.debug("双腿派发线程繁忙，尚未发送辅助腿 roundId={}", round.getId());
            // LIVE never silently falls back to asymmetric initial entry on executor saturation.
            return "LIVE".equalsIgnoreCase(runMode);
        }
        try {
            dispatchParallelLeg(round, context, runtimeVersion, epoch, frozen, "LONG", round.getLongIdempotencyKey(), runMode);
        } finally {
            // Keep the instance's in-flight guard until both tasks leave the execution path.
            // A timeout must never be interpreted as definitely unsent or trigger fallback sending.
            shortLeg.join();
        }
        return true;
    }

    private void dispatchParallelLeg(QuantStrategyHedgeRound round, StrategyRuntimeInstanceContext context,
            Long runtimeVersion, long epoch, FrozenExecutionSnapshot frozen, String leg, String key, String runMode) {
        if (dispatchLeg(round, context, runtimeVersion, epoch, frozen, true, leg, key, runMode)) {
            publishFilled(round, leg, runMode);
        }
    }

    private void publishFilled(QuantStrategyHedgeRound round, String legKey, String verifiedMode) {
        if (events == null) return;
        try {
            events.publishEvent(new FilledHedgeOpen(round.getInstanceId(), round.getId(), true, legKey, verifiedMode));
        } catch (RuntimeException ex) {
            log.warn("双向开仓确认唤醒失败，保留定期核验 instanceId={} roundId={}",
                round.getInstanceId(), round.getId(), ex);
        }
    }

    private boolean discardExpiredSignal(QuantStrategyHedgeRound round, String runMode) {
        return discardExpiredSignalAt(round, executionService.openSignalExpiryCutoffForRuntime(runMode));
    }

    private boolean discardExpiredSignalAt(QuantStrategyHedgeRound round, Instant cutoff) {
        if (cutoff == null || round.getSignalEventTime() == null
            || round.getSignalEventTime().toInstant(ZoneOffset.UTC).isAfter(cutoff)) {
            return false;
        }
        if ("SIGNAL_READY".equals(round.getStatus())) {
            if (roundService.abortExpiredSignalReady(round.getId(), cutoff)) {
                log.info("双向开仓信号已过期，未创建预留 instanceId={} roundId={}", round.getInstanceId(), round.getId());
            }
        } else {
            boolean longEnded = openingCoordinator.abandonUnsentOpenForExpiredSignal(round.getId(), "LONG", cutoff);
            boolean shortEnded = openingCoordinator.abandonUnsentOpenForExpiredSignal(round.getId(), "SHORT", cutoff);
            boolean aborted = openingCoordinator.abortFailedOpening(round.getId());
            if (longEnded || shortEnded || aborted) {
                log.info("双向开仓信号已过期，终止可证明未发送的预留 instanceId={} roundId={} longEnded={} shortEnded={} roundAborted={}",
                    round.getInstanceId(), round.getId(), longEnded, shortEnded, aborted);
            }
        }
        return true;
    }

    /**
     * 持仓管理模式也可清理旧 COMPUTE epoch 的未发送信号，不需要交易准备或下单权限。
     */
    public boolean reconcileStaleComputeEpoch(Long roundId, StrategyRuntimeInstanceContext context) {
        if (roundId == null || context == null) {
            throw new IllegalArgumentException("旧 COMPUTE epoch 清理上下文不完整");
        }
        QuantStrategyHedgeRound round = roundService.findById(roundId);
        if (round == null || !Objects.equals(round.getInstanceId(), context.instanceId())
            || !Objects.equals(round.getCredentialId(), context.credentialId())) {
            throw new IllegalStateException("旧 COMPUTE epoch 清理轮次与实例上下文不匹配");
        }
        if (!("SIGNAL_READY".equals(round.getStatus())
            || "OPENING".equals(round.getStatus()) || "DEGRADED".equals(round.getStatus()))) {
            return false;
        }
        context.requireCurrentEntryLease();
        long currentComputeEpoch = context.requireCurrentComputeEpoch();
        return discardStaleComputeEpoch(round, readFrozenSnapshot(round), currentComputeEpoch);
    }

    private boolean discardStaleComputeEpoch(QuantStrategyHedgeRound round,
                                             FrozenExecutionSnapshot frozen, long currentComputeEpoch) {
        if (frozen.computeEpoch() != null && frozen.computeEpoch() == currentComputeEpoch) {
            return false;
        }
        if ("SIGNAL_READY".equals(round.getStatus())) {
            if (!roundService.abortSignalReady(round.getId())) {
                throw new QuantStrategyHedgeRoundService.RoundConflictException(round.getId());
            }
            log.warn("双向开仓信号原始 COMPUTE epoch 已失效，已终止未派发信号 instanceId={} roundId={} frozenEpoch={} currentEpoch={}",
                round.getInstanceId(), round.getId(), frozen.computeEpoch(), currentComputeEpoch);
        } else if ("OPENING".equals(round.getStatus()) || "DEGRADED".equals(round.getStatus())) {
            boolean longAbandoned = openingCoordinator.abandonUnsentOpenForStaleComputeEpoch(
                round.getId(), "LONG", frozen.computeEpoch(), currentComputeEpoch);
            boolean shortAbandoned = openingCoordinator.abandonUnsentOpenForStaleComputeEpoch(
                round.getId(), "SHORT", frozen.computeEpoch(), currentComputeEpoch);
            boolean roundAborted = openingCoordinator.abortFailedOpening(round.getId());
            if (longAbandoned || shortAbandoned || roundAborted) {
                log.warn("双向开仓轮次原始 COMPUTE epoch 已失效，已清理旧开仓状态 instanceId={} roundId={} frozenEpoch={} currentEpoch={} longReservedAbandoned={} shortReservedAbandoned={} roundAborted={}",
                    round.getInstanceId(), round.getId(), frozen.computeEpoch(), currentComputeEpoch,
                    longAbandoned, shortAbandoned, roundAborted);
            }
        } else {
            return false;
        }
        // An old epoch still cannot dispatch, even if no unsent leg was eligible for cleanup.
        return true;
    }

    private boolean dispatchLeg(QuantStrategyHedgeRound round, StrategyRuntimeInstanceContext context,
                             Long expectedCredentialRuntimeVersion, long computeEpoch,
                             FrozenExecutionSnapshot frozen, boolean requiresTradeLease, String positionSide,
                             String idempotencyKey, String requiredRunMode) {
        String legStatus = "LONG".equals(positionSide) ? round.getLongLegStatus() : round.getShortLegStatus();
        if (!"DISPATCHING".equals(legStatus)) {
            return false;
        }
        if (!"OPENING".equals(round.getStatus())) {
            // DEGRADED 轮次只终止可证明尚未发送的预留；其余情况只同步执行事实。
            if ("DEGRADED".equals(round.getStatus())
                && openingCoordinator.abandonUnsentOpenForDegradedRound(round.getId(), positionSide)) {
                log.warn("双向策略降级轮次已终止未发送开仓腿 instanceId={} symbol={} legKey={} idempotencyKey={}",
                    round.getInstanceId(), round.getSymbol(), positionSide, idempotencyKey);
                return false;
            }
            syncLegFromExecutionFact(round, positionSide, idempotencyKey);
            return false;
        }
        boolean knownParallelFill = false;
        try {
            context.requireCurrentEntryLease();
            long currentEpoch = context.requireCurrentComputeEpoch();
            if (currentEpoch != computeEpoch) {
                throw new IllegalStateException("双向开仓 COMPUTE epoch 已变化，拒绝派发");
            }
            if (requiresTradeLease && !leaseService.acquireOrRenew(round.getInstanceId(), round.getCredentialId(),
                round.getSymbol(), expectedCredentialRuntimeVersion)) {
                throw new IllegalStateException("无法取得当前交易租约，保留开仓预留等待恢复");
            }
            var credential = requireDispatchCredential(round, expectedCredentialRuntimeVersion);
            if (requiredRunMode != null && !requiredRunMode.equalsIgnoreCase(credential.runMode())) {
                throw new IllegalStateException("双腿派发期间凭证模式改变，拒绝发送");
            }
            if (discardExpiredSignal(round, credential.runMode())) {
                return false;
            }
            var claimed = openingCoordinator.claimReservedOpenForDispatch(
                round.getCredentialId(), round.getStrategyId(), round.getInstanceId(),
                round.getSymbol(), idempotencyKey, idempotencyKey);
            var reservation = claimed == null ? null : claimed.reservation();
            if (reservation == null || !positionSide.equals(claimed.positionSide())
                || claimed.claimToken() == null || claimed.claimToken().isBlank()
                || !claimed.claimToken().equals(reservation.getClaimToken())
                || !Objects.equals(round.getCredentialId(), reservation.getCredentialId())
                || !Objects.equals(round.getStrategyId(), reservation.getStrategyId())
                || !Objects.equals(round.getInstanceId(), reservation.getStrategyInstanceId())
                || !Objects.equals(round.getSymbol(), reservation.getSymbol())
                || !Objects.equals(idempotencyKey, reservation.getIdempotencyKey())
                || !Objects.equals(idempotencyKey, reservation.getClientOrderId())
                || !"OPEN".equalsIgnoreCase(reservation.getOperationType())
                || !"RESERVED".equalsIgnoreCase(reservation.getExecutionStatus())
                || reservation.getTargetQuantity() == null
                || reservation.getTargetQuantity().compareTo(frozen.quantityPerLeg()) != 0) {
                throw new IllegalStateException("OPEN 预留腿方向、领取令牌或冻结身份不匹配");
            }
            Instant eventTime = round.getSignalEventTime() == null
                ? null : round.getSignalEventTime().toInstant(ZoneOffset.UTC);
            String siblingIdempotencyKey = "LONG".equals(positionSide)
                ? round.getShortIdempotencyKey() : round.getLongIdempotencyKey();
            ExecutionResult result = executionService.openPreapprovedHedgeLegByRuntime(
                reservation, positionSide, claimed.claimToken(), siblingIdempotencyKey, round.getReferencePrice(),
                round.getLeverage(), frozen.marginMode(), expectedCredentialRuntimeVersion,
                computeEpoch, eventTime, frozen.rule());
            if (result == null || !result.accepted()) {
                syncLegFromExecutionFact(round, positionSide, idempotencyKey);
                log.warn("双向策略开仓执行入口未接受命令 instanceId={} symbol={} legKey={} idempotencyKey={} status={}",
                    round.getInstanceId(), round.getSymbol(), positionSide, idempotencyKey,
                    result == null ? "EMPTY_RESULT" : result.status());
                return false;
            }
            if (result.orderId() == null || result.orderId() <= 0
                || !Objects.equals(idempotencyKey, result.clientOrderId())) {
                throw new IllegalStateException("统一开仓执行结果缺少精确交易所订单身份，保留恢复事实");
            }
            knownParallelFill = requiredRunMode != null && "FILLED".equalsIgnoreCase(result.status());
            QuantStrategyHedgeRound current = roundService.findById(round.getId());
            if (current == null || !Set.of("OPENING", "DEGRADED").contains(current.getStatus())) {
                throw new IllegalStateException("统一开仓已接受但轮次不再处于 OPENING，等待事实恢复");
            }
            Long linkedOrderId = "LONG".equals(positionSide) ? current.getLongOrderId() : current.getShortOrderId();
            if (linkedOrderId == null) {
                roundService.attachExecutionOrder(round.getId(), positionSide, result.orderId(),
                    idempotencyKey, idempotencyKey);
                current = roundService.findById(round.getId());
            } else if (!linkedOrderId.equals(result.orderId())) {
                throw new IllegalStateException("统一开仓执行结果与轮次已关联订单 ID 冲突");
            }
            String currentLegStatus = "LONG".equals(positionSide)
                ? current.getLongLegStatus() : current.getShortLegStatus();
            if ("DISPATCHING".equals(currentLegStatus)) {
                roundService.updateLegStatus(round.getId(), positionSide, "ACCEPTED", current.getVersion());
            } else if (!Objects.equals(currentLegStatus, "ACCEPTED")
                && !Objects.equals(currentLegStatus, "PARTIALLY_FILLED")
                && !Objects.equals(currentLegStatus, "OPEN")) {
                throw new IllegalStateException("统一开仓订单已接受但轮次腿状态不允许关联");
            }
            log.info("双向策略开仓订单已关联轮次腿 instanceId={} symbol={} legKey={} orderId={} status={}",
                round.getInstanceId(), round.getSymbol(), positionSide, result.orderId(), result.status());
            return "FILLED".equalsIgnoreCase(result.status());
        } catch (RuntimeException ex) {
            try {
                syncLegFromExecutionFact(round, positionSide, idempotencyKey);
            } catch (RuntimeException syncEx) {
                ex.addSuppressed(syncEx);
            }
            if (ex instanceof QuantStrategyHedgeRoundService.RoundConflictException) {
                // 轮次在读取快照后被其他执行推进属于正常并发结果；禁止基于旧快照重派。
                log.debug("双向策略开仓轮次已推进，跳过过期预留派发 instanceId={} symbol={} legKey={} idempotencyKey={}",
                    round.getInstanceId(), round.getSymbol(), positionSide, idempotencyKey);
                return knownParallelFill;
            }
            if (ex instanceof StrategyRuntimeExecutionCapability.OpenSignalExpiredException) {
                log.debug("双向策略开仓信号派发前已过期 instanceId={} symbol={} legKey={}",
                    round.getInstanceId(), round.getSymbol(), positionSide);
                return false;
            }
            // 仍为 RESERVED 的命令待领取租约过期后重试；FAILED/UNKNOWN/已接受事实推进到对应腿状态。
            log.warn("双向策略单腿开仓预留暂未能派发，保留执行账本事实 instanceId={} symbol={} legKey={} idempotencyKey={}",
                round.getInstanceId(), round.getSymbol(), positionSide, idempotencyKey, ex);
            return knownParallelFill;
        }
    }

    private void syncLegFromExecutionFact(QuantStrategyHedgeRound round, String positionSide,
                                          String idempotencyKey) {
        QuantExecutionRecord execution = executionRecordService.find(round.getCredentialId(), idempotencyKey);
        if (execution == null || !Objects.equals(round.getCredentialId(), execution.getCredentialId())
            || !Objects.equals(round.getStrategyId(), execution.getStrategyId())
            || !Objects.equals(round.getInstanceId(), execution.getStrategyInstanceId())
            || !Objects.equals(round.getSymbol(), execution.getSymbol())
            || !Objects.equals(idempotencyKey, execution.getIdempotencyKey())
            || !Objects.equals(idempotencyKey, execution.getClientOrderId())
            || !"OPEN".equalsIgnoreCase(execution.getOperationType())) {
            return;
        }
        QuantStrategyHedgeRound current = roundService.findById(round.getId());
        if (current == null || !Set.of("OPENING", "DEGRADED").contains(current.getStatus())) {
            return;
        }
        String legStatus = "LONG".equals(positionSide) ? current.getLongLegStatus() : current.getShortLegStatus();
        Long linkedOrderId = "LONG".equals(positionSide) ? current.getLongOrderId() : current.getShortOrderId();
        String executionStatus = execution.getExecutionStatus() == null
            ? "" : execution.getExecutionStatus().toUpperCase(java.util.Locale.ROOT);
        if (("CONFIRMED".equals(executionStatus) || "RECOVERED".equals(executionStatus))
            && execution.getExchangeOrderId() != null) {
            if (linkedOrderId == null) {
                roundService.attachExecutionOrder(round.getId(), positionSide, execution.getExchangeOrderId(),
                    idempotencyKey, idempotencyKey);
                current = roundService.findById(round.getId());
                legStatus = "LONG".equals(positionSide) ? current.getLongLegStatus() : current.getShortLegStatus();
            } else if (!linkedOrderId.equals(execution.getExchangeOrderId())) {
                throw new IllegalStateException("执行账本订单 ID 与轮次关联订单 ID 冲突");
            }
            if ("DISPATCHING".equals(legStatus)) {
                roundService.updateLegStatus(round.getId(), positionSide, "ACCEPTED", current.getVersion());
            }
            return;
        }
        String targetStatus = "FAILED".equals(executionStatus) ? "FAILED"
            : "UNKNOWN".equals(executionStatus) ? "UNKNOWN" : null;
        if ("FAILED".equals(targetStatus)) {
            openingCoordinator.reconcileTerminalOpenFacts(round.getId());
            return;
        }
        if (targetStatus != null && Set.of("DISPATCHING", "ACCEPTED", "PARTIALLY_FILLED").contains(legStatus)) {
            roundService.updateLegStatus(round.getId(), positionSide, targetStatus, current.getVersion());
        }
    }

    private RuntimeCredentialSnapshot requireDispatchCredential(QuantStrategyHedgeRound round, Long expectedVersion) {
        RuntimeCredentialSnapshot credential = executionService.requireRuntimeCredential(round.getCredentialId());
        if (!Objects.equals(credential.credentialRuntimeVersion(), expectedVersion)
            || !("LIVE".equalsIgnoreCase(credential.runMode()) || "TESTNET".equalsIgnoreCase(credential.runMode()))
            || !"0".equals(credential.status())) {
            throw new IllegalStateException("双向策略凭证运行版本、状态或运行模式已变化，拒绝开仓");
        }
        return credential;
    }

    private OpenPositionCommand command(QuantStrategyHedgeRound round, RuntimeCredentialSnapshot credential,
                                        RuntimeTradingPreparationSnapshot preparation,
                                        FrozenExecutionSnapshot frozen, BigDecimal quantity,
                                        String side, String positionSide, String idempotencyKey,
                                        long computeEpoch, Long credentialRuntimeVersion) {
        if (idempotencyKey == null || idempotencyKey.isBlank()
            || quantity.compareTo(frozen.quantityPerLeg()) != 0) {
            throw new IllegalStateException("双向开仓腿数量或幂等身份无效");
        }
        return executionService.buildOpenReservedCommand(credential.credentialId(), round.getStrategyId(),
            round.getInstanceId(), round.getSymbol(), side, positionSide, quantity, round.getReferencePrice(),
            round.getLeverage(), frozen.marginMode(), idempotencyKey, preparation.rule(),
            credentialRuntimeVersion, computeEpoch,
            round.getSignalEventTime() == null ? null : round.getSignalEventTime().toInstant(ZoneOffset.UTC),
            frozen.rule());
    }

    private FrozenExecutionSnapshot readFrozenSnapshot(QuantStrategyHedgeRound round) {
        try {
            Map<String, Object> params = QuantJsonMapper.readMap(round.getStrategyParamsSnapshot());
            Object raw = params.get("_executionSnapshot");
            if (!(raw instanceof Map<?, ?> snapshot)) {
                throw new IllegalStateException("双向开仓缺少冻结执行规则快照");
            }
            String marginMode = Objects.toString(snapshot.get("marginMode"), "");
            BigDecimal quantity = decimal(snapshot.get("quantityPerLeg"));
            Long computeEpoch = snapshot.get("computeEpoch") == null
                ? null : decimal(snapshot.get("computeEpoch")).longValueExact();
            OpenPositionCommand.ExecutionRuleSnapshot rule = new OpenPositionCommand.ExecutionRuleSnapshot(
                decimal(snapshot.get("marketQuantityStep")), decimal(snapshot.get("marketMinQuantity")),
                decimal(snapshot.get("marketMaxQuantity")), decimal(snapshot.get("minNotional")));
            if (marginMode.isBlank() || quantity.signum() <= 0
                || rule.marketQuantityStep() == null || rule.marketQuantityStep().signum() <= 0
                || rule.minNotional() == null || rule.minNotional().signum() <= 0) {
                throw new IllegalStateException("双向开仓冻结执行规则或数量无效");
            }
            if (computeEpoch != null && computeEpoch <= 0) {
                throw new IllegalStateException("双向开仓冻结 COMPUTE epoch 无效");
            }
            return new FrozenExecutionSnapshot(marginMode, quantity, rule, computeEpoch);
        } catch (Exception ex) {
            throw new IllegalStateException("双向开仓参数快照读取失败", ex);
        }
    }

    private static BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number || value instanceof String) {
            return new BigDecimal(value.toString());
        }
        throw new IllegalStateException("双向开仓冻结数值字段缺失或格式错误");
    }


    private record FrozenExecutionSnapshot(String marginMode, BigDecimal quantityPerLeg,
                                           OpenPositionCommand.ExecutionRuleSnapshot rule, Long computeEpoch) {
    }
}
