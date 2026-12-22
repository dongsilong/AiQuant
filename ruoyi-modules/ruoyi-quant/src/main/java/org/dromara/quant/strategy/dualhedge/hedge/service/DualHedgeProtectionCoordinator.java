package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeTradingAccess;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.ProtectionSignal;
import org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;

/**
 * 双向轮次两条持仓腿的硬止损及双向阶梯保护协调入口。
 * 保护单创建、恢复和核实仍由公共 ProtectionOrderService 负责。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DualHedgeProtectionCoordinator {

    public record ProtectionResult(Long roundId, boolean longProtected, boolean shortProtected) {
        public boolean ready() {
            return longProtected && shortProtected;
        }
    }

    private final DualHedgeProtectionPositionResolver positionResolver;
    private final StrategyProtectionCapability protectionOrderService;
    private final StrategyPositionStateService positionStateService;
    private final StrategyRuntimeTradingAccess executionApplicationService;
    private final StrategyTradeNotificationCapability tradeNotifications;
    private final QuantStrategyHedgeCloseService hedgeCloseService;
    @org.springframework.beans.factory.annotation.Autowired
    private DualHedgePositionStateService hedgePositionStateService;
    @org.springframework.beans.factory.annotation.Autowired
    private org.dromara.quant.runtime.telemetry.StrategyPositionPerformanceHub performanceHub;

    /**
     * 只核实已有交易所硬止损，不创建、不替换、不重发任何订单。
     * 仅在两条腿各自通过交易所确认后，才清除对应保护恢复来源。
     */
    public ProtectionResult reconcileExistingHardStops(Long roundId) {
        if (roundId == null) {
            throw new IllegalArgumentException("双向保护恢复缺少有效轮次");
        }

        boolean longProtected = reconcileExistingHardStop(roundId, "LONG");
        boolean shortProtected = reconcileExistingHardStop(roundId, "SHORT");

        return new ProtectionResult(roundId, longProtected, shortProtected);
    }

    public boolean reconcileExistingHardStop(Long roundId, String legKey) {
        if (roundId == null || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("双向保护恢复缺少有效轮次或持仓腿");
        }
        DualHedgeProtectionPositionResolver.ProtectionPosition facts = null;
        try {
            facts = positionResolver.requireProtectionPositionForRecovery(roundId, legKey);
            QuantPosition position = facts.position();
            RuntimeCredentialSnapshot credential = executionApplicationService.requireRuntimeCredential(position.getCredentialId());
            String runMode = credential == null ? null : credential.runMode();
            boolean confirmed = ("TESTNET".equalsIgnoreCase(runMode) || "LIVE".equalsIgnoreCase(runMode))
                && protectionOrderService.isSingleHardStopWorking(position.getCredentialId(), position);
            if (!positionStateService.updateHedgeProtectionRecoveryByCycle(
                facts.stateId(), position.getId(), position.getProtectionCycleKey(), !confirmed)) return false;
            if (!confirmed && ("TESTNET".equalsIgnoreCase(runMode) || "LIVE".equalsIgnoreCase(runMode))) {
                tradeNotifications.notifyProtectionFailure(position.getCredentialId(), position.getId(),
                    roundId, legKey, position.getSymbol(), "交易所未确认该持仓腿的硬止损保护单");
            }
            return confirmed;
        } catch (RuntimeException ex) {
            if (facts != null) {
                tradeNotifications.notifyProtectionFailure(facts.position().getCredentialId(), facts.position().getId(),
                    roundId, legKey, facts.position().getSymbol(), ex.getMessage());
            } else if (ex instanceof DualHedgeProtectionPositionResolver.PositionConflictException conflict
                && conflict.credentialId() != null && conflict.symbol() != null && !conflict.symbol().isBlank()) {
                tradeNotifications.notifyProtectionFailure(conflict.credentialId(), conflict.positionId(),
                    roundId, legKey, conflict.symbol(), ex.getMessage());
            }
            log.warn("双向策略单腿硬止损恢复核验失败，继续核验另一腿 roundId={} legKey={}", roundId, legKey, ex);
            return false;
        }
    }


    /**
     * 为单条已确认OPEN的持仓腿协调硬止损，供DEGRADED轮次继续管理剩余持仓使用。
     */
    public boolean ensureHardStop(Long roundId, String legKey) {
        return ensureHardStop(roundId, legKey, null);
    }

    boolean ensureHardStop(Long roundId, String legKey,
                           DualHedgeProtectionPositionResolver.RemainingQuantityNotConfirmedException refreshScope) {
        return ensureProtection(roundId, legKey, refreshScope, false);
    }

    boolean ensureEntryHardStopOnly(Long roundId, String legKey) {
        return ensureProtection(roundId, legKey, null, true);
    }

    private boolean ensureProtection(Long roundId, String legKey,
                                     DualHedgeProtectionPositionResolver.RemainingQuantityNotConfirmedException refreshScope,
                                     boolean hardStopOnly) {
        if (roundId == null || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("双向单腿保护缺少有效轮次或持仓腿");
        }

        DualHedgeProtectionPositionResolver.ProtectionPosition facts =
            positionResolver.requireProtectionPositionForRecovery(roundId, legKey);
        QuantPosition position = facts.position();
        if (refreshScope != null && (facts.state() == null
            || !refreshScope.positionId().equals(position.getId())
            || !refreshScope.positionCycleKey().equals(facts.state().getPositionCycleKey())
            || position.getQuantity() == null || refreshScope.expectedQuantity().compareTo(position.getQuantity()) != 0)) {
            throw new DualHedgeProtectionPositionResolver.PositionConflictException(roundId, legKey, "刷新期间持仓周期或剩余数量已变更");
        }
        boolean exchangeProtectionApplicable = false;
        try {
            RuntimeCredentialSnapshot credential = executionApplicationService.requireRuntimeCredential(position.getCredentialId());
            String runMode = credential == null ? null : credential.runMode();
            if (!("TESTNET".equalsIgnoreCase(runMode) || "LIVE".equalsIgnoreCase(runMode))) {
                throw new IllegalArgumentException("双向交易所硬止损协调仅接受 TESTNET/LIVE 交易所模式");
            }
            exchangeProtectionApplicable = true;
            var hardStop = protectionOrderService.ensureMarginHardStop(
                position.getCredentialId(), position, facts.marginLossRatio(), true);
            // For the v3 target this call already verified the exact Binance Algo before returning WORKING.
            if (!samePassConfirmedHardStop(position, hardStop)
                && !protectionOrderService.isHardStopWorking(position.getCredentialId(), position)) {
                throw new IllegalStateException("双向策略 " + legKey + " 腿硬止损尚未确认，持仓保持保护阻断");
            }
            // Other newly filled legs must reach their own hard stop before this leg starts take-profit REST work.
            if (hardStopOnly) {
                return true;
            }
            if ("TESTNET".equalsIgnoreCase(runMode)) {
                facts = reconcileAlreadyAccountedRoundedFirstTakeProfit(roundId, legKey, facts);
            }
            if (armFirstTakeProfitOrReserveFallback(roundId, legKey, facts)) {
                return false;
            }
            ensureStepProtection(position.getCredentialId(), position, facts.state());
            return positionStateService.updateHedgeProtectionRecoveryByCycle(
                facts.stateId(), position.getId(), position.getProtectionCycleKey(), false);
        } catch (RuntimeException ex) {
            boolean crossedBeforeSubmit = ex instanceof org.dromara.quant.protection.ProtectionOrderService.HardStopAlreadyCrossedException;
            if (exchangeProtectionApplicable && (crossedBeforeSubmit
                || ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException rejected
                    && Integer.valueOf(-2021).equals(rejected.code()))) {
                try {
                    // The stop submission is an exchange round trip. Refresh the leg facts
                    // before reserving emergency close so a concurrent position update cannot
                    // make an otherwise valid close use a stale quantity or cycle key.
                    DualHedgeProtectionPositionResolver.ProtectionPosition closeFacts =
                        positionResolver.requireProtectionPositionForRecovery(roundId, legKey);
                    QuantPosition closePosition = closeFacts.position();
                    var originalState = facts.state();
                    var closeState = closeFacts.state();
                    if (originalState == null || originalState.getPositionId() == null
                        || !position.getId().equals(originalState.getPositionId())
                        || originalState.getPositionCycleKey() == null || originalState.getPositionCycleKey().isBlank()
                        || closeState == null || closeState.getPositionId() == null
                        || !position.getId().equals(closeState.getPositionId())
                        || closePosition.getId() == null || !position.getId().equals(closePosition.getId())
                        || closeState.getPositionCycleKey() == null || closeState.getPositionCycleKey().isBlank()
                        || !originalState.getPositionCycleKey().equals(closeState.getPositionCycleKey())
                        || closeState.getPositionQty() == null || closeState.getPositionQty().signum() <= 0
                        || closePosition.getQuantity() == null
                        || closeState.getPositionQty().compareTo(closePosition.getQuantity()) != 0) {
                        throw new IllegalStateException("止损触发后重新核验的持仓生命周期、身份或数量不一致，禁止创建紧急平仓意图");
                    }
                    String positionCycleKey = closeState.getPositionCycleKey();
                    String idempotencyKey = DualHedgeStopCloseIntent.idempotencyKey(closePosition.getId(), positionCycleKey);
                    String clientOrderId = DualHedgeStopCloseIntent.clientOrderId(closePosition.getId(), positionCycleKey);
                    hedgeCloseService.beginLegClose(roundId, legKey, closePosition.getId(), positionCycleKey,
                        closeState.getPositionQty(), idempotencyKey, clientOrderId, "CLOSE");
                    String reason = crossedBeforeSubmit
                        ? "提交前标记价已越过止损线，未发送条件委托，已转入统一市价平仓执行队列"
                        : "止损触发条件已达到，交易所拒绝立即触发的保护单，已转入统一市价平仓执行队列";
                    tradeNotifications.notifyProtectionFailure(closePosition.getCredentialId(), closePosition.getId(),
                        roundId, legKey, closePosition.getSymbol(), reason);
                    log.warn("双向策略已越过硬止损线，统一平仓预留已创建，等待成交确认 roundId={} legKey={} positionId={} clientOrderId={} quantity={} crossedBeforeSubmit={}",
                        roundId, legKey, closePosition.getId(), clientOrderId, closeState.getPositionQty(), crossedBeforeSubmit);
                    return false;
                } catch (RuntimeException closeFailure) {
                    var originalState = facts.state();
                    if (originalState != null && hedgeCloseService.hasExistingFullClose(
                        roundId, legKey, position.getId(), originalState.getPositionCycleKey())) {
                        log.info("双向策略保护拒单前已有同周期全量平仓，等待原命令确认 roundId={} legKey={} positionId={}",
                            roundId, legKey, position.getId());
                        return false;
                    }
                    log.error("双向策略止损触发后紧急平仓预留失败，原始保护单拒绝仍保持阻断 roundId={} legKey={} positionId={} symbol={} closeErrorType={} closeErrorMessage={}",
                        roundId, legKey, position.getId(), position.getSymbol(),
                        closeFailure.getClass().getSimpleName(), closeFailure.getMessage(), closeFailure);
                    ex.addSuppressed(closeFailure);
                }
            }
            boolean sameOpenCycle = positionStateService.updateHedgeProtectionRecoveryByCycle(
                facts.stateId(), position.getId(), position.getProtectionCycleKey(), true);
            if (sameOpenCycle && exchangeProtectionApplicable) {
                tradeNotifications.notifyProtectionFailure(position.getCredentialId(), position.getId(),
                    roundId, legKey, position.getSymbol(), ex.getMessage());
            }
            throw ex;
        }
    }

    static boolean samePassConfirmedHardStop(QuantPosition position,
            org.dromara.quant.protection.domain.QuantProtectionOrder order) {
        return Integer.valueOf(3).equals(position.getProtectionPolicyVersion()) && order != null
            && "WORKING".equals(order.getStatus()) && "HARD_STOP".equals(order.getProtectionType())
            && "STOP_MARKET".equals(order.getOrderType()) && "MARK_PRICE".equals(order.getWorkingType())
            && order.getExchangeOrderId() != null && order.getExchangeOrderId() > 0
            && order.getClientOrderId() != null && !order.getClientOrderId().isBlank()
            && position.getProtectionCycleKey() != null && !position.getProtectionCycleKey().isBlank()
            && position.getProtectionCycleKey().equals(order.getPositionCycleKey())
            && java.util.Objects.equals(position.getCredentialId(), order.getCredentialId())
            && java.util.Objects.equals(position.getId(), order.getPositionId())
            && position.getSymbol().equalsIgnoreCase(order.getSymbol())
            && position.getPositionSide().equalsIgnoreCase(order.getPositionSide())
            && order.getQuantity() != null && order.getQuantity().compareTo(position.getQuantity()) == 0
            && order.getStopPrice() != null && order.getStopPrice().signum() > 0;
    }

    private DualHedgeProtectionPositionResolver.ProtectionPosition reconcileAlreadyAccountedRoundedFirstTakeProfit(
            Long roundId, String leg, DualHedgeProtectionPositionResolver.ProtectionPosition facts) {
        var state = facts.state();
        var position = facts.position();
        if (state == null || hedgePositionStateService == null || Boolean.TRUE.equals(state.getFirstTakeProfitTriggered())
            || state.getFirstTakeProfitLocalExecutedQty() == null || state.getFirstTakeProfitLocalExecutedQty().signum() != 0
            || state.getFirstTakeProfitExecutedQty() == null || state.getFirstTakeProfitExecutedQty().signum() <= 0
            || state.getFirstTakeProfitTargetQty() == null
            || state.getFirstTakeProfitTargetQty().compareTo(state.getFirstTakeProfitExecutedQty()) <= 0
            || state.getOpenedAt() == null || state.getPositionCycleKey() == null
            || !state.getPositionCycleKey().equals(position.getProtectionCycleKey())) {
            return facts;
        }
        if (!protectionOrderService.provesRoundedNativeHedgeFirstTakeProfit(position.getCredentialId(), position,
            state.getOpenedAt(), state.getInitialPositionQty(), state.getFirstTakeProfitTargetQty(),
            state.getFirstTakeProfitExecutedQty())) {
            return facts;
        }
        if (!hedgePositionStateService.completeRoundedNativeFirstTakeProfit(state)) {
            throw new org.dromara.quant.protection.ProtectionExecutionPendingException(
                "首档止盈已精确证明，但持仓状态并发变化，等待重新核验");
        }
        var refreshed = positionResolver.requireProtectionPositionForRecovery(roundId, leg);
        if (refreshed.state() == null || !Boolean.TRUE.equals(refreshed.state().getFirstTakeProfitTriggered())
            || !position.getId().equals(refreshed.position().getId())
            || !state.getPositionCycleKey().equals(refreshed.state().getPositionCycleKey())
            || position.getQuantity().compareTo(refreshed.position().getQuantity()) != 0) {
            throw new org.dromara.quant.protection.ProtectionExecutionPendingException(
                "首档止盈结算后当前持仓身份或数量变化，等待重新核验");
        }
        log.info("双向首档止盈按交易所步长确认完成 roundId={} legKey={} positionId={} frozenTarget={} accounted={} remaining={}",
            roundId, leg, position.getId(), state.getFirstTakeProfitTargetQty(),
            state.getFirstTakeProfitExecutedQty(), position.getQuantity());
        return refreshed;
    }

    private boolean armFirstTakeProfitOrReserveFallback(Long roundId, String leg,
            DualHedgeProtectionPositionResolver.ProtectionPosition facts) {
        var state = facts.state();
        if (state == null || Boolean.TRUE.equals(state.getFirstTakeProfitTriggered())
            || state.getFirstTakeProfitTargetQty() == null || state.getFirstTakeProfitTargetQty().signum() <= 0) {
            return false;
        }
        var combined = state.getFirstTakeProfitExecutedQty() == null ? BigDecimal.ZERO : state.getFirstTakeProfitExecutedQty();
        var left = state.getFirstTakeProfitTargetQty().subtract(combined);
        if (left.signum() <= 0) {
            return false;
        }
        QuantPosition position = facts.position();
        var evaluator = new DualHedgeExitEvaluator();
        var trigger = evaluator.protectionPrice(leg, state.getEntryPrice(), state.getFrozenLeverage(),
            DualHedgeExitEvaluator.FIRST_TAKE_PROFIT_ROI);
        BigDecimal localExecuted = state.getFirstTakeProfitLocalExecutedQty() == null
            ? combined : state.getFirstTakeProfitLocalExecutedQty();
        try {
            protectionOrderService.syncStrategyProtections(position.getCredentialId(), position, state.getInitialPositionQty(),
                List.of(new ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"),
                    ProtectionSignal.QuantityBase.INITIAL, trigger, "双向策略首次止盈")), left, localExecuted, true);
            if (!protectionOrderService.isStrategyProtectionWorking(position.getCredentialId(), position, "FIRST_TP", true)) {
                throw new IllegalStateException("双向首次止盈尚未获交易所精确确认，保留原保护待复核");
            }
            return false;
        } catch (org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException ex) {
            if (!Integer.valueOf(-2021).equals(ex.code())) {
                throw ex;
            }
            // This exchange rejection proves the new Algo was not accepted. Recheck the leg
            // before staging a local fallback; the close dispatcher still quiesces FIRST_TP.
            var current = positionResolver.requireProtectionPositionForRecovery(roundId, leg);
            if (current.state() == null || !position.getId().equals(current.position().getId())
                || !state.getPositionCycleKey().equals(current.state().getPositionCycleKey())
                || !java.util.Objects.equals(state.getVersion(), current.state().getVersion())
                || position.getQuantity().compareTo(current.position().getQuantity()) != 0
                || left.compareTo(current.position().getQuantity()) > 0
                || protectionOrderService.firstTakeProfitExecutedQuantity(position.getCredentialId(), position)
                    .compareTo(combined.subtract(localExecuted)) != 0) {
                throw new IllegalStateException("首次止盈拒单后持仓或已成交数量变化，等待原成交对账", ex);
            }
            hedgeCloseService.beginLegClose(roundId, leg, position.getId(), state.getPositionCycleKey(), left,
                "dh-first-tp:" + java.util.UUID.randomUUID(), java.util.UUID.randomUUID().toString(), "FIRST_TAKE_PROFIT");
            log.info("双向策略首止盈已达到触发价，交易所拒绝立即触发委托，已预留本地首止盈 roundId={} legKey={} quantity={}",
                roundId, leg, left);
            return true;
        }
    }

    private void ensureStepProtection(Long credentialId, QuantPosition position,
                                      org.dromara.quant.runtime.domain.QuantStrategyPositionState state) {
        if (state == null || !Boolean.TRUE.equals(state.getFirstTakeProfitTriggered())
            || state.getMaximumReturnRate() == null) {
            return;
        }
        DualHedgeExitEvaluator evaluator = new DualHedgeExitEvaluator();
        BigDecimal triggerRoi = evaluator.protectionRoi(state.getMaximumReturnRate(), true);
        if (triggerRoi == null) {
            return;
        }
        int step = evaluator.highestStep(state.getMaximumReturnRate());
        BigDecimal triggerPrice = evaluator.protectionPrice(state.getDirection(), state.getEntryPrice(),
            state.getFrozenLeverage(), triggerRoi);
        protectionOrderService.syncStrategyProtections(credentialId, position, state.getInitialPositionQty(),
            List.of(new ProtectionSignal("DUAL_HEDGE_STEP_SL", "STOP_MARKET", BigDecimal.ONE,
                ProtectionSignal.QuantityBase.CURRENT, triggerPrice, "双向策略阶梯回撤保护", step)), true);
        int confirmedStep = protectionOrderService.confirmedProtectionStep(credentialId, position, "DUAL_HEDGE_STEP_SL");
        if (confirmedStep < step || positionStateService.confirmHedgeProtectionStep(state, step, triggerPrice) != 1) {
            throw new IllegalStateException("双向策略阶梯止损尚未得到持久化确认");
        }
        if (performanceHub != null && (state.getConfirmedProtectionStep() == null || state.getConfirmedProtectionStep() < step)) {
            var verified = positionStateService.findByInstance(state.getInstanceId(), state.getLegKey());
            if (verified != null && java.util.Objects.equals(state.getPositionId(), verified.getPositionId())
                && java.util.Objects.equals(state.getPositionCycleKey(), verified.getPositionCycleKey())
                && verified.getConfirmedProtectionStep() != null && verified.getConfirmedProtectionStep() >= step) {
                DualHedgeLadderTelemetry.publish(performanceHub, credentialId, position.getSymbol(), verified);
            }
        }
    }

    public ProtectionResult ensureBothHardStops(Long roundId, boolean live) {
        if (roundId == null) {
            throw new IllegalArgumentException("双向保护缺少有效轮次");
        }
        if (!live) {
            throw new IllegalArgumentException("双向交易所硬止损协调仅接受 TESTNET/LIVE 交易所模式");
        }

        DualHedgeProtectionPositionResolver.ProtectionPosition longFacts = positionResolver.requireProtectionPosition(roundId, "LONG");
        QuantPosition longPosition = longFacts.position();
        try {
            protectionOrderService.ensureMarginHardStop(longPosition.getCredentialId(), longPosition, longFacts.marginLossRatio(), true);
            if (!protectionOrderService.isHardStopWorking(longPosition.getCredentialId(), longPosition)) {
                throw new IllegalStateException("双向策略 LONG 腿硬止损尚未确认，轮次保持保护阻断");
            }
        } catch (RuntimeException ex) {
            tradeNotifications.notifyProtectionFailure(longPosition.getCredentialId(), longPosition.getId(),
                roundId, "LONG", longPosition.getSymbol(), ex.getMessage());
            positionStateService.updateHedgeProtectionRecoveryByCycle(longFacts.stateId(), longPosition.getId(), longPosition.getProtectionCycleKey(), true);
            throw ex;
        }

        DualHedgeProtectionPositionResolver.ProtectionPosition shortFacts;
        try {
            shortFacts = positionResolver.requireProtectionPosition(roundId, "SHORT");
        } catch (RuntimeException ex) {
            tradeNotifications.notifyProtectionFailure(longPosition.getCredentialId(), longPosition.getId(),
                roundId, "SHORT", longPosition.getSymbol(), "SHORT 腿持仓无法解析: " + ex.getMessage());
            positionStateService.updateHedgeProtectionRecoveryByCycle(longFacts.stateId(), longPosition.getId(), longPosition.getProtectionCycleKey(), true);
            throw ex;
        }
        QuantPosition shortPosition = shortFacts.position();
        try {
            protectionOrderService.ensureMarginHardStop(shortPosition.getCredentialId(), shortPosition, shortFacts.marginLossRatio(), true);
            if (!protectionOrderService.isHardStopWorking(shortPosition.getCredentialId(), shortPosition)) {
                throw new IllegalStateException("双向策略 SHORT 腿硬止损尚未确认，轮次保持保护阻断");
            }
        } catch (RuntimeException ex) {
            tradeNotifications.notifyProtectionFailure(shortPosition.getCredentialId(), shortPosition.getId(),
                roundId, "SHORT", shortPosition.getSymbol(), ex.getMessage());
            positionStateService.updateHedgeProtectionRecoveryByCycle(shortFacts.stateId(), shortPosition.getId(), shortPosition.getProtectionCycleKey(), true);
            throw ex;
        }

        return new ProtectionResult(roundId, true, true);
    }
}
