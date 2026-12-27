package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.StrategyOrderIntentMapper;
import org.dromara.quant.reconcile.StrategyFillSyncCursorService;
import org.dromara.quant.execution.StrategyFillJournalService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 双向策略平仓结算前的只读事实核验。任何事实不完整或互相冲突时均拒绝返回可结算数量。
 */
@Service
@RequiredArgsConstructor
public class QuantStrategyHedgeCloseFactVerifier {

    private static final Set<String> TERMINAL_ORDER_STATUSES =
        Set.of("FILLED", "CANCELED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED");

    private final QuantStrategyHedgeRoundMapper roundMapper;
    private final StrategyPositionStateService positionStateService;
    private final ExecutionRecordService executionRecordService;
    private final QuantOrderMapper orderMapper;
    private final StrategyOrderIntentMapper orderIntentMapper;
    private final StrategyFillAllocationMapper fillAllocationMapper;
    private final StrategyFillJournalService fillJournal;
    private final StrategyFillSyncCursorService fillSyncCursorService;

    @Transactional(rollbackFor = Exception.class)
    public VerifiedCloseFacts verify(Long roundId, String legKey) {
        return verify(roundId, legKey, false);
    }

    record ExactCloseRule(Long credentialId, Long exchangeOrderId, org.dromara.quant.exchange.ExchangeGateway.SymbolRule rule) {}

    /** exactOrderFillReconciled 仅由已完成指定订单生命周期精确补采的结算入口传入。 */
    @Transactional(rollbackFor = Exception.class)
    VerifiedCloseFacts verify(Long roundId, String legKey, boolean exactOrderFillReconciled) {
        return verify(roundId, legKey, exactOrderFillReconciled, null);
    }

    @Transactional(rollbackFor = Exception.class)
    VerifiedCloseFacts verify(Long roundId, String legKey, boolean exactOrderFillReconciled, ExactCloseRule closeRule) {
        if (roundId == null || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("双向策略平仓事实核验参数无效");
        }

        QuantStrategyHedgeRound round = roundMapper.findByIdForUpdate(roundId);
        if (round == null || !"CLOSING".equals(round.getStatus()) || round.getVersion() == null) {
            throw conflict("轮次不存在或未处于平仓状态");
        }

        boolean isLong = "LONG".equals(legKey);
        Long positionId = isLong ? round.getLongPositionId() : round.getShortPositionId();
        String legStatus = isLong ? round.getLongLegStatus() : round.getShortLegStatus();
        if (!"CLOSING".equals(legStatus) || positionId == null) {
            throw conflict("轮次持仓腿缺少有效平仓身份");
        }

        QuantStrategyPositionState position = positionStateService.findByInstanceForUpdate(round.getInstanceId(), legKey);
        if (position == null) {
            throw conflict("找不到轮次对应的策略持仓腿");
        }
        if (!Objects.equals(positionId, position.getPositionId()) || position.getPositionCycleKey() == null) {
            throw conflict("持仓腿身份或持仓周期不匹配：roundPositionId=" + positionId
                + ", statePositionId=" + position.getPositionId());
        }
        boolean stopCloseRecovery = DualHedgeStopCloseIntent.isProtectionRecovery(position);
        boolean independentFirstProfit = DualHedgeIndependentFirstProfitIntent.pending(position);
        if (!"EXIT_PENDING".equals(position.getStatus())
            || position.getPendingAction() == null
            || !Set.of("CLOSE", "FIRST_TAKE_PROFIT").contains(position.getPendingAction())
            || position.getPendingIdempotencyKey() == null || position.getPendingIdempotencyKey().isBlank()
            || position.getPendingClientOrderId() == null || position.getPendingClientOrderId().isBlank()
            || position.getPositionQty() == null || position.getPositionQty().signum() <= 0
            || Boolean.TRUE.equals(position.getRecoveryRequired()) && !stopCloseRecovery && !independentFirstProfit
            || Boolean.TRUE.equals(position.getUnsafeRecovery())
            || Boolean.TRUE.equals(position.getProtectionUnsafeRecovery())
            || Boolean.TRUE.equals(position.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(position.getOtherRecoveryRequired())) {
            throw conflict("持仓腿缺少可结算的平仓意图或仍需恢复：state=" + position.getStatus()
                + ", action=" + position.getPendingAction() + ", quantity=" + position.getPositionQty()
                + ", recoveryRequired=" + position.getRecoveryRequired() + ", unsafeRecovery=" + position.getUnsafeRecovery());
        }

        String idempotencyKey = position.getPendingIdempotencyKey();
        String clientOrderId = position.getPendingClientOrderId();
        QuantExecutionRecord execution = executionRecordService.findForUpdate(round.getCredentialId(), idempotencyKey);
        if (execution == null
            || !Objects.equals(execution.getCredentialId(), round.getCredentialId())
            || !Objects.equals(execution.getStrategyId(), round.getStrategyId())
            || !Objects.equals(execution.getStrategyInstanceId(), round.getInstanceId())
            || !Objects.equals(execution.getSymbol(), round.getSymbol())
            || !"CLOSE".equalsIgnoreCase(execution.getOperationType())
            || !Objects.equals(execution.getPositionId(), positionId)
            || !Objects.equals(execution.getPositionCycleKey(), position.getPositionCycleKey())
            || !Objects.equals(execution.getIdempotencyKey(), idempotencyKey)
            || !Objects.equals(execution.getClientOrderId(), clientOrderId)
            || !Set.of("CONFIRMED", "RECOVERED").contains(upper(execution.getExecutionStatus()))
            || !TERMINAL_ORDER_STATUSES.contains(upper(execution.getExchangeOrderStatus()))
            || execution.getExchangeOrderId() == null || execution.getExchangeOrderId() <= 0
            || independentFirstProfit && !DualHedgeIndependentFirstProfitIntent.matches(position, execution)) {
            throw conflict("执行账本尚未终结或与持仓周期身份不一致");
        }

        Long exchangeOrderId = execution.getExchangeOrderId();
        QuantOrder order = orderMapper.findByExchangeOrderForUpdate(
            round.getCredentialId(), round.getSymbol(), exchangeOrderId);
        String expectedExchangeSide = isLong ? "SELL" : "BUY";
        if (order == null
            || !Objects.equals(order.getCredentialId(), round.getCredentialId())
            || !Objects.equals(order.getSymbol(), round.getSymbol())
            || !Objects.equals(order.getExchangeOrderId(), exchangeOrderId)
            || !Objects.equals(order.getStrategyId(), round.getStrategyId())
            || !Objects.equals(order.getStrategyInstanceId(), round.getInstanceId())
            || !Objects.equals(order.getClientOrderId(), clientOrderId)
            || !expectedExchangeSide.equals(upper(order.getSide()))
            || !legKey.equals(upper(order.getPositionSide()))
            || Boolean.TRUE.equals(order.getClosePosition())
            || !upper(execution.getExchangeOrderStatus()).equals(upper(order.getStatus()))
            || execution.getTargetQuantity() == null || execution.getTargetQuantity().signum() <= 0
            || order.getOriginalQuantity() == null || order.getOriginalQuantity().signum() <= 0
            || order.getOriginalQuantity().compareTo(execution.getTargetQuantity()) > 0
            || stopCloseRecovery && execution.getTargetQuantity().compareTo(position.getPositionQty()) != 0
            || order.getOriginalQuantity().compareTo(position.getPositionQty()) > 0
            || order.getExecutedQuantity() == null || order.getExecutedQuantity().signum() < 0
            || order.getExecutedQuantity().compareTo(order.getOriginalQuantity()) > 0
            || order.getExecutedQuantity().compareTo(position.getPositionQty()) > 0) {
            throw conflict(order == null ? "找不到精确平仓订单 orderId=" + exchangeOrderId
                : "本地订单事实与执行账本、持仓腿不一致"
                    + "; orderId=" + exchangeOrderId
                    + "; accountMatches=" + Objects.equals(order.getCredentialId(), round.getCredentialId())
                    + "; symbolMatches=" + Objects.equals(order.getSymbol(), round.getSymbol())
                    + "; exchangeOrderMatches=" + Objects.equals(order.getExchangeOrderId(), exchangeOrderId)
                    + "; strategyMatches=" + Objects.equals(order.getStrategyId(), round.getStrategyId())
                    + "; instanceMatches=" + Objects.equals(order.getStrategyInstanceId(), round.getInstanceId())
                    + "; clientOrderMatches=" + Objects.equals(order.getClientOrderId(), clientOrderId)
                    + "; expectedSide=" + expectedExchangeSide + "/" + legKey
                    + "; localSide=" + order.getSide() + "/" + order.getPositionSide()
                    + "; closePosition=" + order.getClosePosition()
                    + "; localStatus=" + order.getStatus() + "; ledgerStatus=" + execution.getExchangeOrderStatus()
                    + "; originalQty=" + order.getOriginalQuantity() + "; targetQty=" + execution.getTargetQuantity()
                    + "; executedQty=" + order.getExecutedQuantity() + "; positionQty=" + position.getPositionQty()
                    + "; protectionRecovery=" + stopCloseRecovery);
        }

        Map<String, Object> intent = orderIntentMapper.find(round.getCredentialId(), round.getSymbol(), exchangeOrderId);
        if (intent == null
            || !sameId(intent.get("strategy_id"), round.getStrategyId())
            || !sameId(intent.get("strategy_instance_id"), round.getInstanceId())
            || !legKey.equals(intent.get("position_side"))
            || !"CLOSE".equals(intent.get("fill_role"))
            || !position.getPositionCycleKey().equals(intent.get("position_cycle_key"))
            || !expectedExchangeSide.equals(intent.get("exchange_side"))
            || !clientOrderId.equals(intent.get("client_order_id"))) {
            throw conflict("不可变订单意图无法证明该订单属于当前持仓腿和周期");
        }

        boolean roundedFirstTakeProfit = order.getOriginalQuantity().compareTo(execution.getTargetQuantity()) != 0;
        if (roundedFirstTakeProfit) {
            BigDecimal firstExecuted = position.getFirstTakeProfitExecutedQty() == null
                ? BigDecimal.ZERO : position.getFirstTakeProfitExecutedQty();
            BigDecimal firstTarget = position.getFirstTakeProfitTargetQty();
            String unprovenReason = null;
            if (!"FIRST_TAKE_PROFIT".equals(position.getPendingAction()) || stopCloseRecovery) {
                unprovenReason = "NOT_LOCAL_FIRST_TAKE_PROFIT";
            } else if (firstTarget == null || firstExecuted.signum() < 0
                || firstTarget.subtract(firstExecuted).compareTo(execution.getTargetQuantity()) != 0) {
                unprovenReason = "FROZEN_FIRST_TAKE_PROFIT_REMAINDER_MISMATCH";
            } else if (!exactOrderFillReconciled || closeRule == null || closeRule.rule() == null
                || !round.getCredentialId().equals(closeRule.credentialId())
                || !exchangeOrderId.equals(closeRule.exchangeOrderId())) {
                unprovenReason = "EXACT_ORDER_ENVIRONMENT_RULE_REQUIRED";
            } else if (!org.dromara.quant.exchange.QuantityNormalizer.matchesFilledMarketClose(round.getSymbol(),
                order.getOrderType(), order.getStatus(), execution.getTargetQuantity(), order.getOriginalQuantity(),
                order.getExecutedQuantity(), closeRule.rule())) {
                unprovenReason = "FILLED_MARKET_STEP_PROOF_NOT_FOUND";
            }
            if (unprovenReason != null) {
                throw conflict("平仓目标与原始订单数量不同，且无法证明已全成的首次止盈只是按步长下调"
                    + "; proofFailure=" + unprovenReason + "; orderId=" + exchangeOrderId
                    + "; symbol=" + round.getSymbol() + "; pendingAction=" + position.getPendingAction()
                    + "; firstTakeProfitTargetQty=" + firstTarget + "; firstTakeProfitExecutedQty=" + firstExecuted
                    + "; orderType=" + order.getOrderType() + "; orderStatus=" + order.getStatus()
                    + "; executionStatus=" + execution.getExecutionStatus()
                    + "; originalQty=" + order.getOriginalQuantity() + "; targetQty=" + execution.getTargetQuantity()
                    + "; executedQty=" + order.getExecutedQuantity()
                    + (closeRule == null || closeRule.rule() == null ? "" :
                        "; lotStep=" + closeRule.rule().stepSize() + "; marketStep=" + closeRule.rule().marketStepSize()
                        + "; lotMinQty=" + closeRule.rule().minQuantity()
                        + "; marketMinQty=" + closeRule.rule().marketMinQuantity()));
            }
        }

        if (!exactOrderFillReconciled && (order.getUpdatedAt() == null || !fillSyncCursorService.isCompleteThrough(
            round.getCredentialId(), round.getSymbol(), order.getUpdatedAt()))) {
            throw conflict("成交历史完整采集游标尚未覆盖平仓订单最后更新时间");
        }

        // UTC K 线开盘早于信号和开仓成交，可作为保守的周期下界。
        long unresolved = fillJournal.countUnresolvedForHedgeClose(round.getCredentialId(), round.getSymbol(),
            legKey, round.getEntryKlineOpenTime(), exchangeOrderId);
        if (unresolved > 0) {
            Long provenChild = unresolved == 1 ? fillJournal.findPendingPriorProtectionChild(round.getCredentialId(),
                round.getSymbol(), round.getStrategyId(), round.getInstanceId(), positionId, position.getPositionCycleKey(),
                legKey, round.getEntryKlineOpenTime(), exchangeOrderId, order.getExchangeCreatedAt(),
                roundId, round.getSignalEventTime()) : null;
            var first = unresolved == 1 ? fillJournal.firstUnresolvedForHedgeClose(round.getCredentialId(), round.getSymbol(),
                legKey, round.getEntryKlineOpenTime(), exchangeOrderId) : null;
            throw new PendingHedgeAttributionException(position.getPositionCycleKey(), exchangeOrderId, provenChild, unresolved,
                first == null ? null : first.getExchangeOrderId(), first == null ? null : first.getExchangeTradeId(),
                first == null ? null : first.getAttributionStatus());
        }

        List<Map<String, Object>> allocations = fillAllocationMapper.findAllocationsByOrder(
            round.getCredentialId(), round.getSymbol(), exchangeOrderId);
        BigDecimal allocatedQuantity = BigDecimal.ZERO;
        for (Map<String, Object> allocation : allocations) {
            if (!sameId(allocation.get("strategy_id"), round.getStrategyId())
                || !sameId(allocation.get("strategy_instance_id"), round.getInstanceId())
                || !Objects.equals(allocation.get("exchange_order_id"), exchangeOrderId)
                || !legKey.equals(allocation.get("position_side"))
                || !"CLOSE".equals(allocation.get("fill_role"))
                || !position.getPositionCycleKey().equals(allocation.get("position_cycle_key"))
                || !(allocation.get("allocated_qty") instanceof BigDecimal quantity)
                || quantity.signum() <= 0) {
                throw conflict("订单成交分配存在身份冲突或非法数量");
            }
            allocatedQuantity = allocatedQuantity.add((BigDecimal) allocation.get("allocated_qty"));
        }
        if (allocatedQuantity.compareTo(order.getExecutedQuantity()) != 0) {
            throw conflict("订单累计成交量与不可变成交分配数量不一致");
        }

        Map<String, Object> cycle = fillAllocationMapper.summarizeHedgePositionCycleFills(
            round.getCredentialId(), round.getStrategyId(), round.getInstanceId(), round.getSymbol(),
            legKey, position.getPositionCycleKey());
        if (cycle == null || number(cycle.get("invalid_role_count")) != 0
            || !(cycle.get("open_qty") instanceof BigDecimal openQuantity)
            || !(cycle.get("close_qty") instanceof BigDecimal closeQuantity)) {
            throw conflict("持仓周期成交汇总缺失或包含非法开平仓角色");
        }
        BigDecimal remainingQuantity = openQuantity.subtract(closeQuantity);
        BigDecimal expectedRemaining = position.getPositionQty().subtract(order.getExecutedQuantity());
        BigDecimal orderedProtectionQuantity = BigDecimal.ZERO;
        if (remainingQuantity.signum() == 0 && expectedRemaining.signum() > 0
            && exactOrderFillReconciled && "FIRST_TAKE_PROFIT".equals(position.getPendingAction())
            && "FILLED".equals(upper(order.getStatus())) && !stopCloseRecovery
            && allocatedQuantity.signum() > 0) {
            BigDecimal proof = fillAllocationMapper.findOrderedFullProtectionQuantity(
                round.getCredentialId(), round.getStrategyId(), round.getInstanceId(), round.getSymbol(),
                legKey, position.getPositionCycleKey(), positionId, expectedExchangeSide, exchangeOrderId, allocatedQuantity);
            if (proof != null && proof.compareTo(expectedRemaining) == 0) {
                orderedProtectionQuantity = proof;
            }
        }
        if (remainingQuantity.signum() < 0 || expectedRemaining.signum() < 0
            || remainingQuantity.add(orderedProtectionQuantity).compareTo(expectedRemaining) != 0) {
            throw conflict("持仓周期成交净数量与当前持仓及本次平仓成交不一致");
        }

        return new VerifiedCloseFacts(roundId, round.getInstanceId(), legKey, positionId,
            position.getPositionCycleKey(), idempotencyKey, clientOrderId, round.getVersion(),
            exchangeOrderId, order.getExecutedQuantity(), remainingQuantity, position.getPendingAction(),
            roundedFirstTakeProfit, orderedProtectionQuantity);
    }

    private static String upper(String value) {
        return value == null ? "" : value.toUpperCase(Locale.ROOT);
    }

    private static boolean sameId(Object value, Long expected) {
        return value instanceof Number number && Objects.equals(number.longValue(), expected);
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : -1;
    }

    static final class PendingHedgeAttributionException extends IllegalStateException {
        final String cycleKey;
        final Long closeOrderId;
        final Long provenChildOrderId;
        PendingHedgeAttributionException(String cycleKey, Long closeOrderId, Long provenChildOrderId, long unresolvedCount,
                                        Long unresolvedOrderId, Long unresolvedTradeId, String status) {
            super("待归属成交: closeOrderId=" + closeOrderId + ", unresolved=" + unresolvedCount
                + ", rawOrderId=" + unresolvedOrderId + ", rawTradeId=" + unresolvedTradeId + ", status=" + status
                + ", provenPriorProtectionChild=" + provenChildOrderId);
            this.cycleKey = cycleKey;
            this.closeOrderId = closeOrderId;
            this.provenChildOrderId = provenChildOrderId;
        }
    }

    private static IllegalStateException conflict(String message) {
        return new IllegalStateException("双向策略平仓事实核验失败，禁止结算：" + message);
    }

    public record VerifiedCloseFacts(Long roundId, Long instanceId, String legKey, Long positionId,
                                     String positionCycleKey, String pendingIdempotencyKey,
                                     String pendingClientOrderId, Integer roundVersion,
                                     Long exchangeOrderId, BigDecimal executedQuantity,
                                     BigDecimal remainingQuantity, String pendingAction,
                                     boolean roundedFirstTakeProfit, BigDecimal orderedProtectionQuantity) {
        public VerifiedCloseFacts(Long roundId, Long instanceId, String legKey, Long positionId,
                                  String positionCycleKey, String pendingIdempotencyKey, String pendingClientOrderId,
                                  Integer roundVersion, Long exchangeOrderId, BigDecimal executedQuantity,
                                  BigDecimal remainingQuantity, String pendingAction, boolean roundedFirstTakeProfit) {
            this(roundId, instanceId, legKey, positionId, positionCycleKey, pendingIdempotencyKey, pendingClientOrderId,
                roundVersion, exchangeOrderId, executedQuantity, remainingQuantity, pendingAction,
                roundedFirstTakeProfit, BigDecimal.ZERO);
        }

        public VerifiedCloseFacts(Long roundId, Long instanceId, String legKey, Long positionId,
                                  String positionCycleKey, String pendingIdempotencyKey, String pendingClientOrderId,
                                  Integer roundVersion, Long exchangeOrderId, BigDecimal executedQuantity,
                                  BigDecimal remainingQuantity, String pendingAction) {
            this(roundId, instanceId, legKey, positionId, positionCycleKey, pendingIdempotencyKey,
                pendingClientOrderId, roundVersion, exchangeOrderId, executedQuantity, remainingQuantity, pendingAction, false);
        }

        public VerifiedCloseFacts(Long roundId, Long instanceId, String legKey, Long positionId,
                                  String positionCycleKey, String pendingIdempotencyKey,
                                  String pendingClientOrderId, Integer roundVersion,
                                  Long exchangeOrderId, BigDecimal executedQuantity,
                                  BigDecimal remainingQuantity) {
            this(roundId, instanceId, legKey, positionId, positionCycleKey, pendingIdempotencyKey,
                pendingClientOrderId, roundVersion, exchangeOrderId, executedQuantity, remainingQuantity, "CLOSE");
        }
    }
}
