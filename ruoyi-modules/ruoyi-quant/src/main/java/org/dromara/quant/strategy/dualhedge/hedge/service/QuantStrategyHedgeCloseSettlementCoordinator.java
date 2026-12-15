package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 双向策略平仓事实核验与持仓、轮次状态结算协调器。
 */
@Service
@RequiredArgsConstructor
public class QuantStrategyHedgeCloseSettlementCoordinator {

    private final QuantStrategyHedgeCloseFactVerifier verifier;
    private final ExecutionRecordService executionRecordService;
    private final StrategyPositionStateService positionStateService;
    private final DualHedgePositionStateService hedgePositionStateService;
    private final QuantStrategyHedgeRoundService roundService;

    /**
     * 仅释放统一执行服务已标记为 FAILED 的未发送 CLOSE。
     * 锁顺序固定为轮次、执行记录、持仓腿；UNKNOWN 和任何带交易所订单事实的记录均不释放。
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean recoverDefinitelyFailed(Long roundId, String legKey) {
        if (roundId == null || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            return false;
        }
        var round = roundService.findByIdForUpdate(roundId);
        if (round == null || !"CLOSING".equals(round.getStatus())
            || !roundId.equals(round.getId()) || round.getCredentialId() == null
            || round.getStrategyId() == null || round.getInstanceId() == null
            || round.getSymbol() == null || round.getVersion() == null) {
            return false;
        }
        String legStatus = "LONG".equals(legKey) ? round.getLongLegStatus() : round.getShortLegStatus();
        Long positionId = "LONG".equals(legKey) ? round.getLongPositionId() : round.getShortPositionId();
        String idempotencyKey = "LONG".equals(legKey)
            ? round.getLongIdempotencyKey() : round.getShortIdempotencyKey();
        String clientOrderId = "LONG".equals(legKey)
            ? round.getLongClientOrderId() : round.getShortClientOrderId();
        if (!"CLOSING".equals(legStatus) || positionId == null
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()) {
            return false;
        }

        QuantExecutionRecord execution = executionRecordService.findForUpdate(
            round.getCredentialId(), idempotencyKey);
        if (!matchesDefinitelyFailedClose(execution, round, positionId, idempotencyKey, clientOrderId)) {
            return false;
        }

        var state = positionStateService.findByInstanceForUpdate(round.getInstanceId(), legKey);
        if (state == null || !legKey.equals(state.getLegKey()) || !legKey.equals(state.getDirection())
            || !positionId.equals(state.getPositionId()) || state.getPositionCycleKey() == null
            || !state.getPositionCycleKey().equals(execution.getPositionCycleKey())
            || !"EXIT_PENDING".equals(state.getStatus())
            || !execution.getIdempotencyKey().equals(state.getPendingIdempotencyKey())
            || !execution.getClientOrderId().equals(state.getPendingClientOrderId())
            || !("CLOSE".equals(state.getPendingAction()) || "FIRST_TAKE_PROFIT".equals(state.getPendingAction()))
            || state.getPendingOrderId() != null || state.getPositionQty() == null
            || state.getPositionQty().signum() <= 0
            || Boolean.TRUE.equals(state.getRecoveryRequired()) || Boolean.TRUE.equals(state.getUnsafeRecovery())
            || execution.getTargetQuantity().compareTo(state.getPositionQty()) > 0) {
            return false;
        }

        hedgePositionStateService.settleConfirmedHedgeLegClose(
            round.getInstanceId(), legKey, positionId, state.getPositionCycleKey(),
            idempotencyKey, clientOrderId, state.getPositionQty(), state.getPendingAction(), java.math.BigDecimal.ZERO);
        roundService.settleLegClose(roundId, legKey, positionId, "OPEN", round.getVersion());
        return true;
    }

    private boolean matchesDefinitelyFailedClose(QuantExecutionRecord execution,
            org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound round,
            Long positionId, String idempotencyKey, String clientOrderId) {
        return execution != null && execution.getId() != null
            && "CLOSE".equalsIgnoreCase(execution.getOperationType())
            && "FAILED".equalsIgnoreCase(execution.getExecutionStatus())
            && java.util.Objects.equals(round.getCredentialId(), execution.getCredentialId())
            && java.util.Objects.equals(round.getStrategyId(), execution.getStrategyId())
            && java.util.Objects.equals(round.getInstanceId(), execution.getStrategyInstanceId())
            && java.util.Objects.equals(round.getSymbol(), execution.getSymbol())
            && java.util.Objects.equals(positionId, execution.getPositionId())
            && execution.getPositionCycleKey() != null && !execution.getPositionCycleKey().isBlank()
            && java.util.Objects.equals(idempotencyKey, execution.getIdempotencyKey())
            && java.util.Objects.equals(clientOrderId, execution.getClientOrderId())
            && execution.getTargetQuantity() != null && execution.getTargetQuantity().signum() > 0
            && execution.getExchangeOrderId() == null
            && (execution.getExchangeOrderStatus() == null || execution.getExchangeOrderStatus().isBlank())
            && execution.getClaimToken() == null && execution.getClaimUntil() == null
            && !Boolean.TRUE.equals(execution.getPaperSettled())
            && (execution.getPaperClosedQuantity() == null || execution.getPaperClosedQuantity().signum() == 0);
    }

    /**
     * 核验终态订单及完整成交归属后，在同一事务内推进持仓腿和轮次腿。
     */
    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts settle(Long roundId, String legKey) {
        QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts facts = verifier.verify(roundId, legKey);
        String legStatus = facts.remainingQuantity().signum() == 0 ? "CLOSED" : "OPEN";

        hedgePositionStateService.settleConfirmedHedgeLegClose(
            facts.instanceId(), facts.legKey(), facts.positionId(), facts.positionCycleKey(),
            facts.pendingIdempotencyKey(), facts.pendingClientOrderId(), facts.remainingQuantity(),
            facts.pendingAction(), facts.executedQuantity());
        roundService.settleLegClose(
            facts.roundId(), facts.legKey(), facts.positionId(), legStatus, facts.roundVersion());
        return facts;
    }
}
