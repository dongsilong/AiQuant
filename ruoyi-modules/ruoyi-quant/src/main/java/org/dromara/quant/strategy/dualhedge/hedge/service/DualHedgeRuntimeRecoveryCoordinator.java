package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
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
    private final QuantStrategyHedgeCloseSettlementCoordinator closeSettlementCoordinator;
    private final DualHedgeProtectionCoordinator protectionCoordinator;
    private final DualHedgeCloseReservationConsumer closeReservationConsumer;
    private final DualHedgeProtectionCloseRecoveryService protectionCloseRecoveryService;
    private final QuantStrategyHedgeOpeningCoordinator openingCoordinator;
    private final DualHedgeRuntimeAdmissionFactsService admissionFactsService;
    @Autowired
    private StrategyRuntimeExecutionCapability executionCapability;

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
        for (QuantStrategyHedgeRound round : rounds) {
            if (round == null || round.getId() == null || !instanceId.equals(round.getInstanceId())) {
                continue;
            }
            recoverLegIfConfirmed(round, "LONG");
            recoverLegIfConfirmed(round, "SHORT");
            settleCloseIfConfirmed(round, "LONG");
            settleCloseIfConfirmed(round, "SHORT");
        }

        for (QuantStrategyHedgeRound round : roundService.findUnfinishedByInstance(instanceId)) {
            if (round == null || round.getId() == null || !instanceId.equals(round.getInstanceId())) {
                continue;
            }
            QuantStrategyHedgeRound current = roundService.findById(round.getId());
            if (current == null || !instanceId.equals(current.getInstanceId())) {
                continue;
            }
            if ("OPEN".equals(current.getLongLegStatus())) {
                protectionCoordinator.reconcileExistingHardStop(current.getId(), "LONG");
            }
            if ("OPEN".equals(current.getShortLegStatus())) {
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
        if (instanceId == null) {
            throw new IllegalArgumentException("双向策略持仓管理必须提供有效实例 ID");
        }

        try {
            protectionCloseRecoveryService.reconcile(instanceId);
        } catch (RuntimeException ex) {
            log.warn("双向策略保护成交恢复暂不可用，保留原保护和轮次状态 instanceId={}", instanceId, ex);
        }

        try {
            closeReservationConsumer.dispatch(closeReservationConsumer.claimReservedCloses(instanceId));
        } catch (RuntimeException ex) {
            log.warn("双向策略平仓预留消费暂不可用，继续执行持仓恢复和保护监督 instanceId={}", instanceId, ex);
        }

        for (QuantStrategyHedgeRound round : roundService.findUnfinishedByInstance(instanceId)) {
            if (round == null || round.getId() == null || !instanceId.equals(round.getInstanceId())) {
                continue;
            }
            try {
                recoverLegIfConfirmed(round, "LONG");
            } catch (RuntimeException ex) {
                log.warn("双向策略 LONG 腿成交恢复尚未满足条件，保留原执行身份并继续管理另一腿 roundId={}",
                    round.getId(), ex);
            }
            try {
                recoverLegIfConfirmed(round, "SHORT");
            } catch (RuntimeException ex) {
                log.warn("双向策略 SHORT 腿成交恢复尚未满足条件，保留原执行身份并继续管理另一腿 roundId={}",
                    round.getId(), ex);
            }
            settleCloseIfConfirmed(round, "LONG");
            settleCloseIfConfirmed(round, "SHORT");

            QuantStrategyHedgeRound current = roundService.findById(round.getId());
            if (current != null && !instanceId.equals(current.getInstanceId())) {
                current = null;
            }
            if (current == null) {
                continue;
            }
            String statusBeforeProtection = current.getStatus();
            boolean longProtected = ensureOpenLegProtection(current, "LONG");
            boolean shortProtected = ensureOpenLegProtection(current, "SHORT");
            // Protection coordination can atomically create a close reservation on -2021.
            // Re-read the round before applying OPEN/DEGRADED transitions to avoid stale status writes.
            current = roundService.findById(current.getId());
            if (current == null || !instanceId.equals(current.getInstanceId())) {
                continue;
            }
            if (!"CLOSING".equals(statusBeforeProtection) && "CLOSING".equals(current.getStatus())) {
                try {
                    closeReservationConsumer.dispatch(closeReservationConsumer.claimReservedCloses(instanceId));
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
        }
    }

    private boolean ensureOpenLegProtection(QuantStrategyHedgeRound round, String legKey) {
        String legStatus = "LONG".equals(legKey) ? round.getLongLegStatus() : round.getShortLegStatus();
        if (!"OPEN".equals(legStatus)) {
            return false;
        }
        try {
            return protectionCoordinator.ensureHardStop(round.getId(), legKey);
        } catch (RuntimeException ex) {
            log.warn("双向策略持仓监督未能确认单腿硬止损，保留保护阻断并继续管理另一腿 roundId={} legKey={}",
                round.getId(), legKey, ex);
            return false;
        }
    }

    /**
     * 只尝试结算已进入 CLOSING 的腿；成交事实、归属和剩余数量由结算核验器完整证明。
     * 未达到核验条件时保留原状态，不能影响另一条已确认持仓腿的保护核验。
     */
    private void settleCloseIfConfirmed(QuantStrategyHedgeRound round, String legKey) {
        if (round == null || round.getId() == null || !"CLOSING".equals(round.getStatus())) {
            return;
        }
        String legStatus = "LONG".equals(legKey) ? round.getLongLegStatus() : round.getShortLegStatus();
        if (!"CLOSING".equals(legStatus)) {
            return;
        }
        try {
            if (closeSettlementCoordinator.recoverDefinitelyFailed(round.getId(), legKey)) {
                return;
            }
            boolean exactOrderFillReconciled = false;
            QuantStrategyPositionState position = positionStateService.findByInstance(round.getInstanceId(), legKey);
            if (position != null && position.getPendingIdempotencyKey() != null
                && round.getCredentialId() != null) {
                QuantExecutionRecord execution = executionRecordService.find(
                    round.getCredentialId(), position.getPendingIdempotencyKey());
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
                        int fillCount = executionCapability.reconcileOrderFillsForRuntime(
                            round.getCredentialId(), round.getSymbol(), execution.getExchangeOrderId());
                        log.info("双向策略平仓前精确补齐订单成交事实 roundId={} legKey={} orderId={} exchangeFillCount={}",
                            round.getId(), legKey, execution.getExchangeOrderId(), fillCount);
                        exactOrderFillReconciled = true;
                    }
                }
            }
            if (exactOrderFillReconciled) {
                closeSettlementCoordinator.settleAfterExactOrderFillReconciliation(round.getId(), legKey);
            } else {
                closeSettlementCoordinator.settle(round.getId(), legKey);
            }
        } catch (RuntimeException ex) {
            log.warn("双向策略平仓事实尚未满足自动结算条件，保留待恢复状态 roundId={} legKey={}",
                round.getId(), legKey, ex);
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
        try {
            List<org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot> snapshots =
                executionCapability.queryPositionsForRuntime(round.getCredentialId());
            if (recoveryService.recoverConfirmedOpenLegAfterFlatSnapshot(round.getId(), legKey, snapshots)) {
                log.info("双向策略按账户空仓快照收敛未关联的已结束开仓周期 roundId={} legKey={} orderId={}",
                    round.getId(), legKey, execution.getExchangeOrderId());
                return;
            }
        } catch (RuntimeException ex) {
            log.warn("双向策略账户持仓快照暂不可用，保持开仓腿恢复阻断 roundId={} legKey={} orderId={}",
                round.getId(), legKey, execution.getExchangeOrderId(), ex);
            return;
        }
        recoveryService.recoverConfirmedOpenLeg(round.getId(), legKey);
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
