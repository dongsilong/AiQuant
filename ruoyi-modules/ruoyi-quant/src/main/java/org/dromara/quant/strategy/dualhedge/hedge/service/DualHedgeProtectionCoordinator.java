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
            positionStateService.updateProtectionRecoveryState(facts.stateId(), !confirmed, false);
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
        if (roundId == null || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("双向单腿保护缺少有效轮次或持仓腿");
        }

        DualHedgeProtectionPositionResolver.ProtectionPosition facts =
            positionResolver.requireProtectionPositionForRecovery(roundId, legKey);
        QuantPosition position = facts.position();
        boolean exchangeProtectionApplicable = false;
        try {
            RuntimeCredentialSnapshot credential = executionApplicationService.requireRuntimeCredential(position.getCredentialId());
            String runMode = credential == null ? null : credential.runMode();
            if (!("TESTNET".equalsIgnoreCase(runMode) || "LIVE".equalsIgnoreCase(runMode))) {
                throw new IllegalArgumentException("双向交易所硬止损协调仅接受 TESTNET/LIVE 交易所模式");
            }
            exchangeProtectionApplicable = true;
            protectionOrderService.ensureMarginHardStop(
                position.getCredentialId(), position, facts.marginLossRatio(), true);
            if (!protectionOrderService.isHardStopWorking(position.getCredentialId(), position)) {
                throw new IllegalStateException("双向策略 " + legKey + " 腿硬止损尚未确认，持仓保持保护阻断");
            }
            ensureStepProtection(position.getCredentialId(), position, facts.state());
            positionStateService.updateProtectionRecoveryState(facts.stateId(), false, false);
            return true;
        } catch (RuntimeException ex) {
            if (exchangeProtectionApplicable && ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException rejected
                && Integer.valueOf(-2021).equals(rejected.code())) {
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
                    String reason = "止损触发条件已达到，交易所拒绝立即触发的保护单，已转入统一市价平仓执行队列";
                    tradeNotifications.notifyProtectionFailure(closePosition.getCredentialId(), closePosition.getId(),
                        roundId, legKey, closePosition.getSymbol(), reason);
                    log.error("双向策略止损条件已触发，保护单无法再挂入，已创建统一平仓预留 roundId={} legKey={} positionId={} clientOrderId={} quantity={}",
                        roundId, legKey, closePosition.getId(), clientOrderId, closeState.getPositionQty(), ex);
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
            if (exchangeProtectionApplicable) {
                tradeNotifications.notifyProtectionFailure(position.getCredentialId(), position.getId(),
                    roundId, legKey, position.getSymbol(), ex.getMessage());
            }
            positionStateService.updateProtectionRecoveryState(facts.stateId(), true, false);
            throw ex;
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
            positionStateService.updateProtectionRecoveryState(longFacts.stateId(), true, false);
            throw ex;
        }

        DualHedgeProtectionPositionResolver.ProtectionPosition shortFacts;
        try {
            shortFacts = positionResolver.requireProtectionPosition(roundId, "SHORT");
        } catch (RuntimeException ex) {
            tradeNotifications.notifyProtectionFailure(longPosition.getCredentialId(), longPosition.getId(),
                roundId, "SHORT", longPosition.getSymbol(), "SHORT 腿持仓无法解析: " + ex.getMessage());
            positionStateService.updateProtectionRecoveryState(longFacts.stateId(), true, false);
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
            positionStateService.updateProtectionRecoveryState(shortFacts.stateId(), true, false);
            throw ex;
        }

        return new ProtectionResult(roundId, true, true);
    }
}
