package org.dromara.quant.strategy.hedge.service;

import lombok.RequiredArgsConstructor;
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
    private final StrategyPositionStateService positionStateService;
    private final QuantStrategyHedgeRoundService roundService;

    /**
     * 核验终态订单及完整成交归属后，在同一事务内推进持仓腿和轮次腿。
     */
    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts settle(Long roundId, String legKey) {
        QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts facts = verifier.verify(roundId, legKey);
        String legStatus = facts.remainingQuantity().signum() == 0 ? "CLOSED" : "OPEN";

        positionStateService.settleConfirmedHedgeLegClose(
            facts.instanceId(), facts.legKey(), facts.positionId(), facts.positionCycleKey(),
            facts.pendingIdempotencyKey(), facts.pendingClientOrderId(), facts.remainingQuantity(),
            facts.pendingAction(), facts.executedQuantity());
        roundService.settleLegClose(
            facts.roundId(), facts.legKey(), facts.positionId(), legStatus, facts.roundVersion());
        return facts;
    }
}
