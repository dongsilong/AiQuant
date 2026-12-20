package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 双向策略 CLOSE RESERVED 专属消费者。
 * 不复用依赖 SINGLE ActiveRuntime 的人工平仓消费者；只派发已绑定轮次、持仓腿和周期的命令。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DualHedgeCloseReservationConsumer {

    private static final Set<String> CLOSE_ACTIONS = Set.of("CLOSE", "FIRST_TAKE_PROFIT");

    private final ExecutionRecordService executionRecordService;
    private final QuantStrategyHedgeRoundService roundService;
    private final StrategyPositionStateService positionStateService;
    private final StrategyRuntimeLeaseService leaseService;
    private final StrategyRuntimeExecutionCapability executionService;
    private final StrategyProtectionCapability protectionService;

    /**
     * 在事务内锁定轮次、持仓腿和执行账本，再原子领取符合精确身份的 RESERVED。
     * 外部交易所请求必须在事务提交后执行。
     */
    @Transactional(rollbackFor = Exception.class)
    public List<ClaimedClose> claimReservedCloses(Long instanceId) {
        if (instanceId == null) {
            return List.of();
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        List<QuantExecutionRecord> candidates =
            executionRecordService.findReservedManualCloses(List.of(instanceId), now, 100);
        if (candidates.isEmpty()) {
            return List.of();
        }
        List<QuantStrategyHedgeRound> rounds = roundService.findUnfinishedByInstance(instanceId);
        List<ClaimedClose> claimed = new ArrayList<>();
        for (QuantExecutionRecord candidate : candidates) {
            RoundLeg match = findRoundLeg(rounds, candidate);
            if (match == null) {
                continue;
            }
            QuantStrategyHedgeRound round = roundService.findByIdForUpdate(match.round().getId());
            if (!matchesRound(round, candidate, match.legKey())) {
                continue;
            }
            // 与 beginLegClose 保持 round -> execution -> position-state 的锁顺序。
            QuantExecutionRecord execution = executionRecordService.findForUpdate(
                candidate.getCredentialId(), candidate.getIdempotencyKey());
            if (!matchesExecution(execution, candidate, round, match.legKey())) {
                continue;
            }
            QuantStrategyPositionState state = positionStateService.findByInstanceForUpdate(instanceId, match.legKey());
            if (!matchesPositionState(state, execution, match.legKey())) {
                continue;
            }

            if (DualHedgeStopCloseIntent.matchesReservation(state, execution)
                && "CLOSE".equals(state.getPendingAction())
                && DualHedgeStopCloseIntent.hasLegacyIdentity(execution.getPositionId(), execution.getPositionCycleKey(),
                    execution.getIdempotencyKey(), execution.getClientOrderId())) {
                String clientId = DualHedgeStopCloseIntent.clientOrderId(execution.getPositionId(), execution.getPositionCycleKey());
                if (executionRecordService.rebindUnsentLegacyStopClose(execution, match.legKey(), clientId, now)) {
                    log.info("双向止损旧客户端订单号被上一持仓周期占用，已重绑定未发送预留 instanceId={} legKey={} executionRecordId={}",
                        execution.getStrategyInstanceId(), match.legKey(), execution.getId());
                }
            }

            String claimToken = UUID.randomUUID().toString();
            LocalDateTime claimUntil = now.plusMinutes(2);
            if (executionRecordService.claimReservedManualClose(execution, claimToken, now, claimUntil)) {
                claimed.add(new ClaimedClose(execution, match.legKey(), claimToken, state.getPositionQty(),
                    DualHedgeStopCloseIntent.isProtectionRecovery(state)));
            }
        }
        return List.copyOf(claimed);
    }

    /**
     * 在领取事务提交后，重新核对当前可信交易所持仓快照和 TRADE 租约，再进入统一执行入口。
     * 快照缺失或数量不一致时保留 RESERVED，等待租约过期后重新核验；绝不盲目派发。
     */
    public void dispatch(List<ClaimedClose> reservations) {
        if (reservations == null || reservations.isEmpty()) {
            return;
        }
        for (ClaimedClose claimed : reservations) {
            QuantExecutionRecord record = claimed.record();
            try {
                RuntimeCredentialSnapshot credential = executionService.requireRuntimeCredential(record.getCredentialId());
                if (credential == null || credential.credentialRuntimeVersion() == null
                    || !("LIVE".equalsIgnoreCase(credential.runMode())
                        || "TESTNET".equalsIgnoreCase(credential.runMode()))) {
                    continue;
                }
                if (!leaseService.acquireOrRenew(record.getStrategyInstanceId(), record.getCredentialId(),
                    record.getSymbol(), credential.credentialRuntimeVersion())) {
                    continue;
                }
                boolean stopClose = DualHedgeStopCloseIntent.hasIdentity(record.getPositionId(), record.getPositionCycleKey(),
                    record.getIdempotencyKey(), record.getClientOrderId());
                boolean protectionRecovery = stopClose || claimed.protectionRecovery();
                if (protectionRecovery && ((!stopClose && !protectionService.hasRejectedHardStop(
                    credential.credentialId(), record.getPositionId(), record.getPositionCycleKey()))
                    || protectionService.hasActiveProtectionOrdersForPositionSide(
                        credential.credentialId(), record.getSymbol(), claimed.legKey()))) {
                    log.warn("双向策略止损平仓暂未证实保护已拒绝且无活动委托，保留平仓预留 instanceId={} legKey={} executionRecordId={}",
                        record.getStrategyInstanceId(), claimed.legKey(), record.getId());
                    continue;
                }
                List<org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot> positions =
                    executionService.queryPositionsForRuntime(credential.credentialId());
                List<org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot> matches = positions.stream()
                    .filter(position -> record.getSymbol().equalsIgnoreCase(position.symbol())
                        && claimed.legKey().equalsIgnoreCase(position.side())
                        && position.quantity() != null && position.quantity().signum() != 0)
                    .toList();
                if (matches.size() != 1
                    || matches.get(0).quantity().abs().compareTo(claimed.positionQuantity()) != 0
                    || record.getTargetQuantity().compareTo(matches.get(0).quantity().abs()) > 0) {
                    log.warn("双向策略平仓派发前交易所持仓与持仓腿状态不一致，保留预留命令 instanceId={} symbol={} legKey={} executionRecordId={}",
                        record.getStrategyInstanceId(), record.getSymbol(), claimed.legKey(), record.getId());
                    continue;
                }
                if (protectionRecovery) {
                    var state = positionStateService.findByInstance(record.getStrategyInstanceId(), claimed.legKey());
                    if (!matchesPositionState(state, record, claimed.legKey())
                        || state.getPendingOrderId() != null || !"CLOSE".equals(state.getPendingAction())
                        || record.getTargetQuantity().compareTo(state.getPositionQty()) != 0
                        || executionRecordService.findUnresolvedByStrategyInstance(record.getStrategyInstanceId()).stream()
                            .anyMatch(other -> !Objects.equals(record.getId(), other.getId())
                                && "CLOSE".equals(other.getOperationType())
                                && Objects.equals(record.getPositionId(), other.getPositionId())
                                && Objects.equals(record.getPositionCycleKey(), other.getPositionCycleKey()))) {
                        log.warn("双向策略止损平仓持仓事实已变化，保留平仓预留 instanceId={} legKey={} executionRecordId={}",
                            record.getStrategyInstanceId(), claimed.legKey(), record.getId());
                        continue;
                    }
                }
                executionService.closeReservedByRuntime(record, claimed.legKey(), claimed.claimToken(),
                    credential.credentialRuntimeVersion(), null);
                log.info("双向策略平仓预留已提交统一执行入口 instanceId={} symbol={} legKey={} executionRecordId={}",
                    record.getStrategyInstanceId(), record.getSymbol(), claimed.legKey(), record.getId());
            } catch (RuntimeException ex) {
                // RESERVED 在升级前失败可在领取租约过期后重试；PENDING/UNKNOWN 不会再次出现在 RESERVED 扫描中。
                log.warn("双向策略平仓预留暂未能派发，保留账本状态等待恢复 instanceId={} legKey={} executionRecordId={}",
                    record.getStrategyInstanceId(), claimed.legKey(), record.getId(), ex);
            }
        }
    }

    private static RoundLeg findRoundLeg(List<QuantStrategyHedgeRound> rounds, QuantExecutionRecord record) {
        if (rounds == null || record == null || record.getPositionId() == null) {
            return null;
        }
        RoundLeg match = null;
        for (QuantStrategyHedgeRound round : rounds) {
            if (round == null || !Objects.equals(round.getCredentialId(), record.getCredentialId())
                || !Objects.equals(round.getStrategyId(), record.getStrategyId())
                || !Objects.equals(round.getInstanceId(), record.getStrategyInstanceId())
                || !Objects.equals(round.getSymbol(), record.getSymbol())) {
                continue;
            }
            if (Objects.equals(round.getLongPositionId(), record.getPositionId())
                && "CLOSING".equals(round.getLongLegStatus())) {
                if (match != null) {
                    return null;
                }
                match = new RoundLeg(round, "LONG");
            }
            if (Objects.equals(round.getShortPositionId(), record.getPositionId())
                && "CLOSING".equals(round.getShortLegStatus())) {
                if (match != null) {
                    return null;
                }
                match = new RoundLeg(round, "SHORT");
            }
        }
        return match;
    }

    private static boolean matchesRound(QuantStrategyHedgeRound round, QuantExecutionRecord record, String legKey) {
        if (round == null || record == null || !"CLOSING".equals(round.getStatus())
            || !Objects.equals(round.getCredentialId(), record.getCredentialId())
            || !Objects.equals(round.getStrategyId(), record.getStrategyId())
            || !Objects.equals(round.getInstanceId(), record.getStrategyInstanceId())
            || !Objects.equals(round.getSymbol(), record.getSymbol())) {
            return false;
        }
        return "LONG".equals(legKey)
            ? "CLOSING".equals(round.getLongLegStatus()) && Objects.equals(round.getLongPositionId(), record.getPositionId())
            : "SHORT".equals(legKey) && "CLOSING".equals(round.getShortLegStatus())
                && Objects.equals(round.getShortPositionId(), record.getPositionId());
    }

    private static boolean matchesPositionState(QuantStrategyPositionState state, QuantExecutionRecord record,
                                                 String legKey) {
        return state != null && "EXIT_PENDING".equals(state.getStatus())
            && legKey.equals(state.getLegKey()) && legKey.equals(state.getDirection())
            && Objects.equals(state.getPositionId(), record.getPositionId())
            && Objects.equals(state.getPositionCycleKey(), record.getPositionCycleKey())
            && Objects.equals(state.getPendingIdempotencyKey(), record.getIdempotencyKey())
            && Objects.equals(state.getPendingClientOrderId(), record.getClientOrderId())
            && CLOSE_ACTIONS.contains(state.getPendingAction())
            && state.getPositionQty() != null && state.getPositionQty().signum() > 0
            && record.getTargetQuantity() != null && record.getTargetQuantity().signum() > 0
            && record.getTargetQuantity().compareTo(state.getPositionQty()) <= 0
            && !Boolean.TRUE.equals(state.getUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            && (!Boolean.TRUE.equals(state.getRecoveryRequired())
                || DualHedgeStopCloseIntent.matchesReservation(state, record));
    }

    private static boolean matchesExecution(QuantExecutionRecord execution, QuantExecutionRecord candidate,
                                            QuantStrategyHedgeRound round, String legKey) {
        return execution != null && Objects.equals(execution.getId(), candidate.getId())
            && Objects.equals(execution.getCredentialId(), round.getCredentialId())
            && Objects.equals(execution.getStrategyId(), round.getStrategyId())
            && Objects.equals(execution.getStrategyInstanceId(), round.getInstanceId())
            && Objects.equals(execution.getSymbol(), round.getSymbol())
            && "CLOSE".equalsIgnoreCase(execution.getOperationType())
            && "RESERVED".equalsIgnoreCase(execution.getExecutionStatus())
            && execution.getExchangeOrderId() == null
            && (execution.getExchangeOrderStatus() == null || execution.getExchangeOrderStatus().isBlank())
            && Objects.equals(execution.getPositionId(), "LONG".equals(legKey)
                ? round.getLongPositionId() : round.getShortPositionId())
            && Objects.equals(execution.getPositionCycleKey(), candidate.getPositionCycleKey())
            && Objects.equals(execution.getTargetQuantity(), candidate.getTargetQuantity())
            && Objects.equals(execution.getIdempotencyKey(), candidate.getIdempotencyKey())
            && Objects.equals(execution.getClientOrderId(), candidate.getClientOrderId());
    }

    public record ClaimedClose(QuantExecutionRecord record, String legKey, String claimToken,
                               BigDecimal positionQuantity, boolean protectionRecovery) {
        public ClaimedClose(QuantExecutionRecord record, String legKey, String claimToken, BigDecimal positionQuantity) {
            this(record, legKey, claimToken, positionQuantity, false);
        }
    }

    private record RoundLeg(QuantStrategyHedgeRound round, String legKey) {
    }
}
