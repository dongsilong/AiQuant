package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import java.time.ZoneOffset;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 双向策略平仓事实核验与持仓、轮次状态结算协调器。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QuantStrategyHedgeCloseSettlementCoordinator {

    private final QuantStrategyHedgeCloseFactVerifier verifier;
    private final ExecutionRecordService executionRecordService;
    private final StrategyPositionStateService positionStateService;
    private final DualHedgePositionStateService hedgePositionStateService;
    private final QuantStrategyHedgeRoundService roundService;
    private final QuantStrategyMapper strategyMapper;
    private final QuantSymbolMapper symbolMapper;
    private final StrategyTradeNotificationCapability notificationService;

    /**
     * 仅释放统一执行服务已标记为 FAILED 的未发送 CLOSE。
     * 锁顺序固定为轮次、执行记录、持仓腿；UNKNOWN 和任何带交易所订单事实的记录均不释放。
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean recoverDefinitelyFailed(Long roundId, String legKey) {
        return recoverDefinitelyFailed(roundId, legKey, null, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean recoverDefinitelyFailed(Long roundId, String legKey, Long verifiedExecutionId,
                                           java.math.BigDecimal verifiedRemaining) {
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
        if (!"CLOSING".equals(legStatus) || positionId == null) {
            return false;
        }

        // 轮次两腿的幂等键属于开仓。先读取平仓意图，再按原顺序锁执行记录和持仓。
        var pending = positionStateService.findByInstance(round.getInstanceId(), legKey);
        if (pending == null || !positionId.equals(pending.getPositionId())
            || !"EXIT_PENDING".equals(pending.getStatus())
            || pending.getPendingIdempotencyKey() == null || pending.getPendingIdempotencyKey().isBlank()
            || pending.getPendingClientOrderId() == null || pending.getPendingClientOrderId().isBlank()) {
            return false;
        }
        String idempotencyKey = pending.getPendingIdempotencyKey();
        String clientOrderId = pending.getPendingClientOrderId();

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
            || Boolean.TRUE.equals(state.getUnsafeRecovery())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            || Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            || Boolean.TRUE.equals(state.getRecoveryRequired())
                && (!DualHedgeIndependentFirstProfitIntent.matches(state, execution)
                    && (!DualHedgeStopCloseIntent.isProtectionRecovery(state)
                        || execution.getTargetQuantity().compareTo(state.getPositionQty()) != 0))
            || DualHedgeIndependentFirstProfitIntent.pending(state) && !DualHedgeIndependentFirstProfitIntent.matches(state, execution)
            || execution.getTargetQuantity().compareTo(state.getPositionQty()) > 0
            // For a possible competing venue close, never reopen the leg from a failed row alone.
            || ExecutionRecordService.requiresProtectionRecheck(execution)
                && (!execution.getId().equals(verifiedExecutionId) || verifiedRemaining == null
                    || state.getPositionQty().compareTo(verifiedRemaining) != 0)) {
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
        return settleVerified(roundId, legKey, false, null);
    }

    /** 仅供已完成该订单精确成交补采的 Runtime 恢复入口使用。 */
    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts settleAfterExactOrderFillReconciliation(
        Long roundId, String legKey) {
        return settleVerified(roundId, legKey, true, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts settleAfterExactOrderFillReconciliation(
        Long roundId, String legKey, QuantStrategyHedgeCloseFactVerifier.ExactCloseRule closeRule) {
        return settleVerified(roundId, legKey, true, closeRule);
    }

    private QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts settleVerified(
        Long roundId, String legKey, boolean exactOrderFillReconciled,
        QuantStrategyHedgeCloseFactVerifier.ExactCloseRule closeRule) {
        QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts facts = !exactOrderFillReconciled
            ? verifier.verify(roundId, legKey)
            : closeRule == null ? verifier.verify(roundId, legKey, true)
                : verifier.verify(roundId, legKey, true, closeRule);
        String legStatus = facts.remainingQuantity().signum() == 0 ? "CLOSED" : "OPEN";

        if (facts.orderedProtectionQuantity().signum() > 0) {
            hedgePositionStateService.settleOrderedHedgeLegClose(
                facts.instanceId(), facts.legKey(), facts.positionId(), facts.positionCycleKey(),
                facts.pendingIdempotencyKey(), facts.pendingClientOrderId(), facts.remainingQuantity(),
                facts.pendingAction(), facts.executedQuantity(), facts.roundedFirstTakeProfit(),
                facts.orderedProtectionQuantity());
        } else if (facts.roundedFirstTakeProfit()) {
            hedgePositionStateService.settleConfirmedHedgeLegClose(
                facts.instanceId(), facts.legKey(), facts.positionId(), facts.positionCycleKey(),
                facts.pendingIdempotencyKey(), facts.pendingClientOrderId(), facts.remainingQuantity(),
                facts.pendingAction(), facts.executedQuantity(), true);
        } else {
            hedgePositionStateService.settleConfirmedHedgeLegClose(
                facts.instanceId(), facts.legKey(), facts.positionId(), facts.positionCycleKey(),
                facts.pendingIdempotencyKey(), facts.pendingClientOrderId(), facts.remainingQuantity(),
                facts.pendingAction(), facts.executedQuantity());
        }
        roundService.settleLegClose(
            facts.roundId(), facts.legKey(), facts.positionId(), legStatus, facts.roundVersion());
        notifyConfirmedClose(facts);
        return facts;
    }
    private void notifyConfirmedClose(QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts facts) {
        try {
            var round = roundService.findById(facts.roundId());
            if (round == null || round.getCredentialId() == null || round.getStrategyId() == null
                || round.getSymbol() == null || round.getSymbol().isBlank()
                || !facts.instanceId().equals(round.getInstanceId())) {
                log.error("双向策略平仓已结算，但轮次通知身份不完整 roundId={} legKey={} eventKey={}",
                    facts.roundId(), facts.legKey(), facts.pendingIdempotencyKey());
                return;
            }
            QuantStrategyPositionState state = positionStateService.findByInstanceForUpdate(
                facts.instanceId(), facts.legKey());
            QuantExecutionRecord execution = executionRecordService.findForUpdate(
                round.getCredentialId(), facts.pendingIdempotencyKey());
            if (state == null || !facts.positionId().equals(state.getPositionId())
                || !facts.positionCycleKey().equals(state.getPositionCycleKey())
                || execution == null || !facts.exchangeOrderId().equals(execution.getExchangeOrderId())
                || execution.getTargetQuantity() == null || execution.getTargetQuantity().signum() <= 0
                || state.getEntryPrice() == null || state.getEntryPrice().signum() <= 0) {
                log.error("双向策略平仓已结算，但通知事实上下文不完整 roundId={} legKey={} eventKey={}",
                    facts.roundId(), facts.legKey(), facts.pendingIdempotencyKey());
                return;
            }
            QuantStrategy strategy = strategyMapper.selectById(round.getStrategyId());
            QuantSymbol symbol = symbolMapper.selectOne(new LambdaQueryWrapper<QuantSymbol>()
                .eq(QuantSymbol::getSymbol, round.getSymbol().toUpperCase(java.util.Locale.ROOT)));
            if (strategy == null) {
                log.error("双向策略平仓已结算，但策略通知元数据不存在 roundId={} strategyId={}",
                    facts.roundId(), round.getStrategyId());
                return;
            }
            java.time.Instant openTime = state.getOpenedAt() == null ? null
                : state.getOpenedAt().toInstant(ZoneOffset.UTC);
            boolean firstTakeProfit = "FIRST_TAKE_PROFIT".equals(facts.pendingAction());
            var triggerRate = verifiedTriggerRate(execution, facts.positionId(), facts.positionCycleKey());
            notificationService.notifyCloseByOrderDeferred(strategy, round.getCredentialId(), round.getSymbol(),
                facts.legKey(), execution.getTargetQuantity(), state.getEntryPrice(), facts.exchangeOrderId(),
                symbol == null ? null : symbol.getQuoteAsset(), state.getMaximumReturnRate(), openTime, triggerRate,
                firstTakeProfit ? "FIRST_TAKE_PROFIT" : "CLOSE",
                (firstTakeProfit ? "双向策略首次止盈" : "双向策略平仓")
                    + ("REJECTION_MARK".equals(execution.getCloseTriggerSource())
                        && triggerRate != null ? "（拒单时本地MARK决策）" : ""),
                "DUAL_HEDGE_CLOSE:" + facts.pendingIdempotencyKey());
        } catch (RuntimeException ex) {
            log.error("双向策略平仓通知处理失败，不影响已确认持仓结算 roundId={} legKey={} eventKey={}",
                facts.roundId(), facts.legKey(), facts.pendingIdempotencyKey(), ex);
        }
    }
    static java.math.BigDecimal verifiedTriggerRate(QuantExecutionRecord record, Long positionId, String cycleKey) {
        if (!java.util.Objects.equals(positionId, record.getPositionId()) || !java.util.Objects.equals(cycleKey, record.getPositionCycleKey())
            || record.getCloseTriggerAtEpochMs() == null) return null;
        var fact = new org.dromara.quant.runtime.telemetry.CloseTriggerFacts(record.getPositionId(), record.getPositionCycleKey(),
            record.getCloseTriggerMarkPrice(), record.getCloseTriggerAtEpochMs(), record.getCloseTriggerLeverage(),
            record.getCloseTriggerReturnRate(), record.getCloseTriggerSource());
        return fact.validFor(positionId, cycleKey) ? fact.returnRate() : null;
    }

}
