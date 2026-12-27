package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Set;

/**
 * 双向策略单腿平仓意图协调。持仓腿意图和轮次状态在同一事务内推进。
 */
@Service
@RequiredArgsConstructor
public class QuantStrategyHedgeCloseService implements org.springframework.context.ApplicationEventPublisherAware {
    record HedgeCloseReserved(Long instanceId, Long roundId) { }

    private org.springframework.context.ApplicationEventPublisher events;

    @Override
    public void setApplicationEventPublisher(org.springframework.context.ApplicationEventPublisher publisher) {
        this.events = publisher;
    }

    private final QuantStrategyHedgeRoundMapper roundMapper;
    private final DualHedgePositionStateService hedgePositionStateService;
    private final ExecutionRecordService executionRecordService;
    private final StrategyPositionStateService positionStateService;

    /** 保护单拒绝时，只认领同一腿、同一周期已存在的全平事实，不重发已有命令。 */
    @Transactional(readOnly = true)
    public boolean hasExistingFullClose(Long roundId, String legKey, Long positionId, String cycleKey) {
        return hasExistingFullClose(roundId, legKey, positionId, cycleKey, false);
    }

    @Transactional(readOnly = true)
    public boolean hasExistingReservedFullClose(Long roundId, String legKey, Long positionId, String cycleKey) {
        return hasExistingFullClose(roundId, legKey, positionId, cycleKey, true);
    }

    private boolean hasExistingFullClose(Long roundId, String legKey, Long positionId, String cycleKey, boolean reservedOnly) {
        var round = roundMapper.selectById(roundId);
        boolean longLeg = "LONG".equals(legKey);
        if (round == null || positionId == null || cycleKey == null || !"CLOSING".equals(round.getStatus())
            || !"CLOSING".equals(longLeg ? round.getLongLegStatus() : round.getShortLegStatus())
            || !positionId.equals(longLeg ? round.getLongPositionId() : round.getShortPositionId())) {
            return false;
        }
        var state = positionStateService.findByInstance(round.getInstanceId(), legKey);
        if (state == null || !legKey.equals(state.getLegKey()) || !legKey.equals(state.getDirection())
            || !positionId.equals(state.getPositionId()) || !cycleKey.equals(state.getPositionCycleKey())
            || state.getPendingIdempotencyKey() == null) {
            return false;
        }
        var existing = executionRecordService.find(round.getCredentialId(), state.getPendingIdempotencyKey());
        return (reservedOnly ? DualHedgeStopCloseIntent.matchesReservation(state, existing)
            : DualHedgeStopCloseIntent.matchesFullClose(state, existing))
            && Objects.equals(round.getCredentialId(), existing.getCredentialId())
            && Objects.equals(round.getStrategyId(), existing.getStrategyId())
            && Objects.equals(round.getSymbol(), existing.getSymbol())
            && existing.getExecutionStatus() != null
            && Set.of("RESERVED", "PENDING", "UNKNOWN", "CONFIRMED", "RECOVERED").contains(existing.getExecutionStatus());
    }

    private void ensureExecutionReservation(QuantStrategyHedgeRound round, Long positionId,
                                            String positionCycleKey, BigDecimal targetQuantity,
                                            String idempotencyKey, String clientOrderId,
                                            org.dromara.quant.runtime.telemetry.CloseTriggerFacts trigger) {
        QuantExecutionRecord reservation = trigger == null
            ? executionRecordService.tryCreateReservedHedgeClose(
            round.getCredentialId(), round.getStrategyId(), round.getInstanceId(), round.getSymbol(),
            targetQuantity, idempotencyKey, clientOrderId, positionId, positionCycleKey)
            : executionRecordService.tryCreateReservedHedgeClose(round.getCredentialId(), round.getStrategyId(),
                round.getInstanceId(), round.getSymbol(), targetQuantity, idempotencyKey, clientOrderId, positionId, positionCycleKey, trigger);
        if (reservation == null) {
            reservation = executionRecordService.findForUpdate(round.getCredentialId(), idempotencyKey);
        }
        if (reservation == null
            || !round.getStrategyId().equals(reservation.getStrategyId())
            || !round.getInstanceId().equals(reservation.getStrategyInstanceId())
            || !round.getSymbol().equalsIgnoreCase(reservation.getSymbol())
            || !"CLOSE".equalsIgnoreCase(reservation.getOperationType())
            || !positionId.equals(reservation.getPositionId())
            || !positionCycleKey.equals(reservation.getPositionCycleKey())
            || targetQuantity.compareTo(reservation.getTargetQuantity()) != 0
            || !clientOrderId.equals(reservation.getClientOrderId())
            || !idempotencyKey.equals(reservation.getIdempotencyKey())
            || !"RESERVED".equalsIgnoreCase(reservation.getExecutionStatus())
            || reservation.getExchangeOrderId() != null
            || reservation.getExchangeOrderStatus() != null && !reservation.getExchangeOrderStatus().isBlank()
            || reservation.getClaimToken() != null
            || reservation.getClaimUntil() != null) {
            throw new IllegalStateException("双向平仓执行账本与持仓腿意图不匹配");
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyHedgeRound beginLegClose(Long roundId, String legKey, Long positionId, String positionCycleKey,
                                                  BigDecimal targetQuantity, String idempotencyKey, String clientOrderId) {
        return beginLegClose(roundId, legKey, positionId, positionCycleKey, targetQuantity, idempotencyKey,
            clientOrderId, "CLOSE");
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyHedgeRound beginLegClose(Long roundId, String legKey, Long positionId, String positionCycleKey,
                                                  BigDecimal targetQuantity, String idempotencyKey, String clientOrderId,
                                                  String pendingAction) {
        return beginLegClose(roundId, legKey, positionId, positionCycleKey, targetQuantity, idempotencyKey, clientOrderId, pendingAction, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyHedgeRound beginLegClose(Long roundId, String legKey, Long positionId, String positionCycleKey,
            BigDecimal targetQuantity, String idempotencyKey, String clientOrderId, String pendingAction,
            org.dromara.quant.runtime.telemetry.CloseTriggerFacts trigger) {
        if (!("CLOSE".equals(pendingAction) || "FIRST_TAKE_PROFIT".equals(pendingAction))) {
            throw new IllegalArgumentException("双向策略平仓动作类型无效");
        }
        if (roundId == null || positionId == null || positionId <= 0
            || !("LONG".equals(legKey) || "SHORT".equals(legKey))
            || positionCycleKey == null || positionCycleKey.isBlank() || positionCycleKey.length() > 36
            || targetQuantity == null || targetQuantity.signum() <= 0
            || idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128
            || clientOrderId == null || clientOrderId.isBlank() || clientOrderId.length() > 36) {
            throw new IllegalArgumentException("双向策略单腿平仓缺少有效身份、数量或幂等信息");
        }

        QuantStrategyHedgeRound round = roundMapper.findByIdForUpdate(roundId);
        if (round == null || round.getVersion() == null || round.getInstanceId() == null
            || round.getCredentialId() == null || round.getStrategyId() == null || round.getSymbol() == null
            || !("OPEN".equals(round.getStatus()) || "CLOSING".equals(round.getStatus())
                || "DEGRADED".equals(round.getStatus()))) {
            throw new QuantStrategyHedgeRoundService.RoundConflictException(roundId);
        }

        boolean isLong = "LONG".equals(legKey);
        Long linkedPositionId = isLong ? round.getLongPositionId() : round.getShortPositionId();
        String legStatus = isLong ? round.getLongLegStatus() : round.getShortLegStatus();
        if (!positionId.equals(linkedPositionId)) {
            throw new IllegalStateException("平仓持仓ID与轮次对应持仓腿不匹配");
        }

        if ("CLOSING".equals(legStatus)) {
            if (!"CLOSING".equals(round.getStatus())) {
                throw new QuantStrategyHedgeRoundService.RoundConflictException(roundId);
            }
            ensureExecutionReservation(round, positionId, positionCycleKey, targetQuantity, idempotencyKey, clientOrderId, trigger);
            hedgePositionStateService.reserveHedgeLegClose(round.getInstanceId(), legKey, positionId, positionCycleKey,
                targetQuantity, idempotencyKey, clientOrderId, pendingAction);
            return round;
        }
        if (!"OPEN".equals(legStatus)) {
            throw new IllegalStateException("当前持仓腿状态不允许发起平仓: " + legStatus);
        }
        ensureExecutionReservation(round, positionId, positionCycleKey, targetQuantity, idempotencyKey, clientOrderId, trigger);
        hedgePositionStateService.reserveHedgeLegClose(round.getInstanceId(), legKey, positionId, positionCycleKey,
            targetQuantity, idempotencyKey, clientOrderId, pendingAction);

        LocalDateTime now = LocalDateTime.now();
        int updated = isLong
            ? roundMapper.beginLongLegClose(roundId, positionId, round.getVersion(), now)
            : roundMapper.beginShortLegClose(roundId, positionId, round.getVersion(), now);
        if (updated != 1) {
            throw new QuantStrategyHedgeRoundService.RoundConflictException(roundId);
        }
        QuantStrategyHedgeRound closing = roundMapper.selectById(roundId);
        if (closing == null || !"CLOSING".equals(closing.getStatus())
            || !("CLOSING".equals(isLong ? closing.getLongLegStatus() : closing.getShortLegStatus()))) {
            throw new QuantStrategyHedgeRoundService.RoundConflictException(roundId);
        }
        if (events != null) {
            events.publishEvent(new HedgeCloseReserved(closing.getInstanceId(), closing.getId()));
        }
        return closing;
    }
}
