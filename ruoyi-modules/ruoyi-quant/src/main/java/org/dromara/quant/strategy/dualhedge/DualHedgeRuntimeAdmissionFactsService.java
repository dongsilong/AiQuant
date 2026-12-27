package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeIndependentFirstProfitIntent;

import org.dromara.quant.runtime.service.StrategyPositionStateService;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeRoundService;
import org.dromara.quant.strategy.spi.StrategyRuntimeExtension;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 双向策略 Runtime 接管前的持仓、轮次和执行事实只读检查。
 *
 * <p>该服务只给出接管风险分类，不授予交易权限，也不推进任何恢复状态。</p>
 */
@RequiredArgsConstructor
@Service
public class DualHedgeRuntimeAdmissionFactsService {
    public enum Classification {
        CLEAR,
        POSITION_MANAGEMENT_REQUIRED,
        RECOVERY_REQUIRED,
        CONFLICT
    }

    public record Inspection(
        Long instanceId,
        Classification classification,
        QuantStrategyPositionState longPosition,
        QuantStrategyPositionState shortPosition,
        List<QuantStrategyHedgeRound> unfinishedRounds,
        List<QuantExecutionRecord> unresolvedExecutions
    ) {
        public boolean mayStartSignalCalculation() {
            return classification == Classification.CLEAR;
        }

        /** 将只读事实分类转换为最小Runtime权限；恢复和冲突状态不产生准入。 */
        public Optional<StrategyRuntimeExtension.RuntimeAdmission> runtimeAdmission(boolean tradingAllowed) {
            return switch (classification) {
                case CLEAR -> tradingAllowed
                    ? Optional.of(new StrategyRuntimeExtension.RuntimeAdmission(true, true))
                    : Optional.empty();
                case POSITION_MANAGEMENT_REQUIRED ->
                    Optional.of(new StrategyRuntimeExtension.RuntimeAdmission(false, true));
                case RECOVERY_REQUIRED, CONFLICT -> Optional.empty();
            };
        }
    }

    private final StrategyPositionStateService positionStateService;
    private final QuantStrategyHedgeRoundService hedgeRoundService;
    private final ExecutionRecordService executionRecordService;

    public Inspection inspect(Long instanceId) {
        if (instanceId == null) {
            throw new IllegalArgumentException("双向策略实例 ID 不能为空");
        }

        QuantStrategyPositionState longPosition = positionStateService.findByInstance(instanceId, "LONG");
        QuantStrategyPositionState shortPosition = positionStateService.findByInstance(instanceId, "SHORT");
        List<QuantStrategyHedgeRound> rounds = hedgeRoundService.findUnfinishedByInstance(instanceId);
        List<QuantExecutionRecord> executions = executionRecordService.findUnresolvedByStrategyInstance(instanceId);

        boolean conflict = hasPositionConflict(longPosition) || hasPositionConflict(shortPosition)
            || hasRoundPositionConflict(rounds, longPosition, shortPosition)
            || hasOpenRoundLegConflict(rounds)
            || hasExecutionIdentityConflict(rounds, executions);
        Classification classification;
        if (conflict) {
            classification = Classification.CONFLICT;
        } else if (hasOpenPosition(longPosition) || hasOpenPosition(shortPosition)
            || hasReservedStopClose(longPosition, "LONG", rounds, executions)
            || hasReservedStopClose(shortPosition, "SHORT", rounds, executions)) {
            // 已确认持仓和身份完整的紧急平仓预留需要持仓管理，才能在重启后继续处理。
            classification = Classification.POSITION_MANAGEMENT_REQUIRED;
        } else if (requiresRecovery(longPosition) || requiresRecovery(shortPosition)
            || !executions.isEmpty() || hasUnresolvedRound(rounds)) {
            classification = Classification.RECOVERY_REQUIRED;
        } else if (!rounds.isEmpty()) {
            classification = Classification.POSITION_MANAGEMENT_REQUIRED;
        } else {
            classification = Classification.CLEAR;
        }

        return new Inspection(instanceId, classification, longPosition, shortPosition,
            List.copyOf(rounds), List.copyOf(executions));
    }

    private boolean hasPositionConflict(QuantStrategyPositionState state) {
        if (state == null) {
            return false;
        }
        BigDecimal quantity = state.getPositionQty();
        boolean positiveQuantity = quantity != null && quantity.signum() > 0;
        if ("CLOSED".equals(state.getStatus())) {
            return positiveQuantity;
        }
        if ("OPEN".equals(state.getStatus())) {
            return !positiveQuantity;
        }
        return !"OPEN_PENDING".equals(state.getStatus()) && !"EXIT_PENDING".equals(state.getStatus())
            && !"PROTECTION_CLEANUP".equals(state.getStatus());
    }

    private boolean requiresRecovery(QuantStrategyPositionState state) {
        return state != null && (state.getPendingAction() != null
            || Boolean.TRUE.equals(state.getRecoveryRequired())
            || Boolean.TRUE.equals(state.getUnsafeRecovery())
            || Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            || Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(state.getProtectionRecoveryRequired())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            || "OPEN_PENDING".equals(state.getStatus())
            || "EXIT_PENDING".equals(state.getStatus())
            || "PROTECTION_CLEANUP".equals(state.getStatus()));
    }

    private boolean hasOpenPosition(QuantStrategyPositionState state) {
        return state != null && "OPEN".equals(state.getStatus())
            && state.getPositionQty() != null && state.getPositionQty().signum() > 0;
    }

    private boolean hasReservedStopClose(QuantStrategyPositionState state, String legKey,
                                          List<QuantStrategyHedgeRound> rounds, List<QuantExecutionRecord> executions) {
        if (state == null || state.getPositionId() == null
            || !legKey.equals(state.getLegKey()) || !legKey.equals(state.getDirection())) {
            return false;
        }
        boolean emergency = DualHedgeStopCloseIntent.isProtectionRecovery(state)
            || DualHedgeStopCloseIntent.hasIdentity(state.getPositionId(), state.getPositionCycleKey(),
                state.getPendingIdempotencyKey(), state.getPendingClientOrderId());
        return rounds.stream().anyMatch(round -> "CLOSING".equals(round.getStatus())
            && Objects.equals(round.getInstanceId(), state.getInstanceId())
            && ("LONG".equals(legKey)
                ? "CLOSING".equals(round.getLongLegStatus()) && state.getPositionId().equals(round.getLongPositionId())
                : "CLOSING".equals(round.getShortLegStatus()) && state.getPositionId().equals(round.getShortPositionId()))
            && executions.stream().anyMatch(record -> Objects.equals(round.getCredentialId(), record.getCredentialId())
                && Objects.equals(round.getStrategyId(), record.getStrategyId())
                && Objects.equals(round.getSymbol(), record.getSymbol())
                && (emergency && DualHedgeStopCloseIntent.matchesReservation(state, record)
                    || DualHedgeIndependentFirstProfitIntent.reserved(state, record)
                    || round.getId() != null && round.getCredentialId() != null && round.getStrategyId() != null
                        && round.getSymbol() != null && state.getInstanceId() != null
                        && DualHedgeStopCloseIntent.ordinaryReservation(state, record))));
    }

    private boolean hasUnresolvedRound(List<QuantStrategyHedgeRound> rounds) {
        return rounds.stream().anyMatch(round -> !"OPEN".equals(round.getStatus()));
    }

    private boolean hasOpenRoundLegConflict(List<QuantStrategyHedgeRound> rounds) {
        return rounds.stream().anyMatch(round -> "OPEN".equals(round.getStatus())
            && (!"OPEN".equals(round.getLongLegStatus()) || !"OPEN".equals(round.getShortLegStatus())));
    }

    private boolean hasRoundPositionConflict(List<QuantStrategyHedgeRound> rounds,
                                             QuantStrategyPositionState longPosition,
                                             QuantStrategyPositionState shortPosition) {
        for (QuantStrategyHedgeRound round : rounds) {
            if ("OPEN".equals(round.getLongLegStatus())
                && !matchesPosition(round.getLongPositionId(), longPosition)) {
                return true;
            }
            if ("OPEN".equals(round.getShortLegStatus())
                && !matchesPosition(round.getShortPositionId(), shortPosition)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesPosition(Long roundPositionId, QuantStrategyPositionState state) {
        return roundPositionId != null && state != null
            && roundPositionId.equals(state.getPositionId())
            && hasOpenPosition(state);
    }

    private boolean hasExecutionIdentityConflict(List<QuantStrategyHedgeRound> rounds,
                                                 List<QuantExecutionRecord> executions) {
        for (QuantStrategyHedgeRound round : rounds) {
            if (hasMismatchedExecution(round.getLongIdempotencyKey(), round.getLongClientOrderId(), executions)
                || hasMismatchedExecution(round.getShortIdempotencyKey(), round.getShortClientOrderId(), executions)) {
                return true;
            }
        }
        return false;
    }

    private boolean hasMismatchedExecution(String idempotencyKey, String clientOrderId,
                                           List<QuantExecutionRecord> executions) {
        if (idempotencyKey == null && clientOrderId == null) {
            return false;
        }
        return executions.stream().anyMatch(record ->
            (idempotencyKey != null && idempotencyKey.equals(record.getIdempotencyKey())
                || clientOrderId != null && clientOrderId.equals(record.getClientOrderId()))
                && ((idempotencyKey != null && !idempotencyKey.equals(record.getIdempotencyKey()))
                    || (clientOrderId != null && !clientOrderId.equals(record.getClientOrderId()))));
    }
}
