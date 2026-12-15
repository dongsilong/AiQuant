package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 双向策略单腿平仓意图协调。持仓腿意图和轮次状态在同一事务内推进。
 */
@Service
@RequiredArgsConstructor
public class QuantStrategyHedgeCloseService {

    private final QuantStrategyHedgeRoundMapper roundMapper;
    private final StrategyPositionStateService positionStateService;
    private final DualHedgePositionStateService hedgePositionStateService;
    private final ExecutionRecordService executionRecordService;

    private void ensureExecutionReservation(QuantStrategyHedgeRound round, Long positionId,
                                            String positionCycleKey, BigDecimal targetQuantity,
                                            String idempotencyKey, String clientOrderId) {
        QuantExecutionRecord reservation = executionRecordService.tryCreateReservedHedgeClose(
            round.getCredentialId(), round.getStrategyId(), round.getInstanceId(), round.getSymbol(),
            targetQuantity, idempotencyKey, clientOrderId, positionId, positionCycleKey);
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
            ensureExecutionReservation(round, positionId, positionCycleKey, targetQuantity, idempotencyKey, clientOrderId);
            hedgePositionStateService.reserveHedgeLegClose(round.getInstanceId(), legKey, positionId, positionCycleKey,
                targetQuantity, idempotencyKey, clientOrderId, pendingAction);
            return round;
        }
        if (!"OPEN".equals(legStatus)) {
            throw new IllegalStateException("当前持仓腿状态不允许发起平仓: " + legStatus);
        }
        ensureExecutionReservation(round, positionId, positionCycleKey, targetQuantity, idempotencyKey, clientOrderId);
        positionStateService.reserveHedgeLegClose(round.getInstanceId(), legKey, positionId, positionCycleKey,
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
        return closing;
    }
}
