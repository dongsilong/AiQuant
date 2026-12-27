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
import java.util.Objects;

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
            position.setNativeWholeLegHardStop(facts.state() != null
                && DualHedgeWholeLegHardStopPolicy.frozen(facts.state().getStrategyParamsSnapshot(), runMode));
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
        boolean hardStopConfirmed = false;
        boolean evaluatingStepProtection = false;
        String runMode = null;
        try {
            RuntimeCredentialSnapshot credential = executionApplicationService.requireRuntimeCredential(position.getCredentialId());
            runMode = credential == null ? null : credential.runMode();
            if (!("TESTNET".equalsIgnoreCase(runMode) || "LIVE".equalsIgnoreCase(runMode))) {
                throw new IllegalArgumentException("双向交易所硬止损协调仅接受 TESTNET/LIVE 交易所模式");
            }
            exchangeProtectionApplicable = true;
            position.setNativeWholeLegHardStop(facts.state() != null
                && DualHedgeWholeLegHardStopPolicy.frozen(facts.state().getStrategyParamsSnapshot(), runMode));
            // The local MARK monitor can commit a full close after the resolver captured OPEN.
            // No native creation is needed once that exact reservation owns the exit.
            if (position.isNativeWholeLegHardStop() && hasExactReservedClose(roundId, legKey, position)) {
                log.info("双向本地全平预留已接管，跳过原生硬止损挂载 roundId={} legKey={} positionId={}",
                    roundId, legKey, position.getId());
                return false;
            }
            var deferred = DualHedgePositionStateService.deferredExit(facts.state());
            if (deferred != null && (deferred.hardStop() || DualHedgeFirstProfitPolicy.ladderEligible(facts.state()))) {
                var state = facts.state();
                beginCloseWithTrigger(roundId, legKey, position.getId(), state.getPositionCycleKey(),
                    state.getPositionQty(), DualHedgeStopCloseIntent.idempotencyKey(position.getId(), state.getPositionCycleKey()),
                    DualHedgeStopCloseIntent.clientOrderId(position.getId(), state.getPositionCycleKey()), "CLOSE", deferred.trigger());
                return false;
            }
            var hardStop = protectionOrderService.ensureMarginHardStop(
                position.getCredentialId(), position, facts.marginLossRatio(), true);
            // For the v3 target this call already verified the exact Binance Algo before returning WORKING.
            if (!samePassConfirmedHardStop(position, hardStop)
                && (position.isNativeWholeLegHardStop() || !protectionOrderService.isHardStopWorking(position.getCredentialId(), position))) {
                throw new IllegalStateException("双向策略 " + legKey + " 腿硬止损尚未确认，持仓保持保护阻断");
            }
            hardStopConfirmed = true;
            // Other newly filled legs must reach their own hard stop before this leg starts take-profit REST work.
            if (hardStopOnly) {
                return true;
            }
            if ("TESTNET".equalsIgnoreCase(runMode)) {
                facts = reconcileAlreadyAccountedRoundedFirstTakeProfit(roundId, legKey, facts);
            }
            if (armFirstTakeProfitOrReserveFallback(roundId, legKey, facts, runMode)) {
                return false;
            }
            evaluatingStepProtection = true;
            ensureStepProtection(position.getCredentialId(), position, facts.state());
            return positionStateService.updateHedgeProtectionRecoveryByCycle(
                facts.stateId(), position.getId(), position.getProtectionCycleKey(), false);
        } catch (RuntimeException ex) {
            boolean crossedBeforeSubmit = ex instanceof org.dromara.quant.protection.ProtectionOrderService.HardStopAlreadyCrossedException;
            if (exchangeProtectionApplicable && (crossedBeforeSubmit
                || ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException rejected
                    && Integer.valueOf(-2021).equals(rejected.code()))) {
                // Capture the original crossing MARK or a fresh local decision sample immediately at rejection.
                var observedTrigger = crossedBeforeSubmit
                    ? org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(facts.state(),
                        ((org.dromara.quant.protection.ProtectionOrderService.HardStopAlreadyCrossedException) ex).mark(),
                        ((org.dromara.quant.protection.ProtectionOrderService.HardStopAlreadyCrossedException) ex).observedAt(), "PRECHECK_MARK")
                    : rejectionTrigger(facts.state(), runMode, position.getSymbol());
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
                    beginCloseWithTrigger(roundId, legKey, closePosition.getId(), positionCycleKey,
                        closeState.getPositionQty(), idempotencyKey, clientOrderId, "CLOSE", observedTrigger);
                    String protectionLabel = evaluatingStepProtection ? "阶梯回撤止盈" : "止损";
                    String reason = crossedBeforeSubmit
                        ? "提交前标记价已越过" + protectionLabel + "线，未发送条件委托，已转入统一市价平仓执行队列"
                        : protectionLabel + "触发条件已达到，交易所拒绝立即触发的保护单，已转入统一市价平仓执行队列";
                    tradeNotifications.notifyProtectionFailure(closePosition.getCredentialId(), closePosition.getId(),
                        roundId, legKey, closePosition.getSymbol(), reason);
                    log.warn("双向策略已越过{}线，统一平仓预留已创建，等待成交确认 roundId={} legKey={} positionId={} clientOrderId={} quantity={} crossedBeforeSubmit={}",
                        evaluatingStepProtection ? "阶梯回撤止盈" : "硬止损", roundId, legKey, closePosition.getId(), clientOrderId, closeState.getPositionQty(), crossedBeforeSubmit);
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
            // The existing SQL fence proved no exchange request was sent. Only the exact still
            // RESERVED full-close record can explain this race; failed ticket finalization and
            // UNKNOWN/PENDING remain on the original error and reconciliation paths.
            if (!hardStopConfirmed && ex instanceof org.dromara.quant.protection.ProtectionOrderService.WholeLegHardStopOwnerNotVerifiedException
                && ex.getSuppressed().length == 0 && position.isNativeWholeLegHardStop()
                && hasExactReservedClose(roundId, legKey, position)) {
                log.info("双向本地全平预留已接管，原生硬止损未发送，等待原命令成交确认 roundId={} legKey={} positionId={}",
                    roundId, legKey, position.getId());
                return false;
            }
            // No-position rejection is not a close fill. Reconcile native child facts immediately.
            boolean nativeNoOpenPosition = !hardStopConfirmed && position.isNativeWholeLegHardStop()
                && "TESTNET".equalsIgnoreCase(runMode) && ex.getSuppressed().length == 0
                && ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException rejected
                && Integer.valueOf(-4509).equals(rejected.code());
            if (!nativeNoOpenPosition && !hardStopOnly && !evaluatingStepProtection && !crossedBeforeSubmit
                && !(ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException rejected
                    && Integer.valueOf(-2021).equals(rejected.code()))
                && position.isNativeWholeLegHardStop() && sameOpenCycle && ex.getSuppressed().length == 0) {
                try {
                    if (reserveIndependentFirstProfit(roundId, legKey, facts, runMode)) {
                        if (!hardStopConfirmed) {
                            tradeNotifications.notifyProtectionFailure(position.getCredentialId(), position.getId(), roundId, legKey,
                                position.getSymbol(), "硬止损仍未确认；独立本地首盈已预留，剩余仓位继续恢复保护");
                        }
                        return false;
                    }
                } catch (RuntimeException recoveryPending) {
                    ex.addSuppressed(recoveryPending);
                }
            }
            if (sameOpenCycle && exchangeProtectionApplicable) {
                String reason = hardStopConfirmed
                    ? "硬止损已确认，其他保护待核验：" + ex.getMessage() : ex.getMessage();
                // Do not suppress a persistent TP/ladder problem; report the confirmed
                // hard stop separately from pending protection/reduction facts.
                if (ex instanceof org.dromara.quant.protection.ProtectionOrderService.ConfirmedFullProtectionSettlementPendingException settled
                    && settled.isRecent(System.currentTimeMillis())) {
                    log.info("双向保护全量成交已核实，等待持仓及成交对账 roundId={} legKey={} positionId={}",
                        roundId, legKey, position.getId());
                } else if (hardStopConfirmed && ex instanceof org.dromara.quant.protection.ProtectionExecutionPendingException pending
                    && pending.isRecentConfirmedFirstProfit(System.currentTimeMillis())) {
                    log.info("双向首盈已成交待结算，硬止损已确认，保留恢复门禁 roundId={} legKey={} positionId={}",
                        roundId, legKey, position.getId());
                } else {
                    tradeNotifications.notifyProtectionFailure(position.getCredentialId(), position.getId(),
                        roundId, legKey, position.getSymbol(), reason);
                }
            }
            if (nativeNoOpenPosition) {
                var pending = new org.dromara.quant.protection.ProtectionExecutionPendingException("Native hard-stop rejected for absent position; verify exact close facts");
                pending.initCause(ex);
                throw pending;
            }
            throw ex;
        }
    }

    private boolean hasExactReservedClose(Long roundId, String legKey, QuantPosition position) {
        try {
            return hedgeCloseService.hasExistingReservedFullClose(roundId, legKey, position.getId(), position.getProtectionCycleKey());
        } catch (RuntimeException unavailable) {
            // A read failure is not proof of a close; retain the authoritative dispatch gate.
            log.warn("双向本地平仓预留暂无法精确核查 roundId={} legKey={}", roundId, legKey, unavailable);
            return false;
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
            && position.isNativeWholeLegHardStop() == Boolean.TRUE.equals(order.getClosePosition())
            && order.getQuantity() != null && (position.isNativeWholeLegHardStop()
                ? order.getQuantity().compareTo(position.getQuantity()) >= 0 : order.getQuantity().compareTo(position.getQuantity()) == 0)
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
            DualHedgeProtectionPositionResolver.ProtectionPosition facts, String runMode) {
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
        boolean enforceExecutableSplit = DualHedgeFirstProfitPolicy.enforcesExecutableSplit(state.getStrategyParamsSnapshot());
        try {
            boolean confirmed = protectionOrderService.syncStrategyProtections(position.getCredentialId(), position, state.getInitialPositionQty(),
                List.of(new ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"),
                    ProtectionSignal.QuantityBase.INITIAL, trigger, "双向策略首次止盈")), left, localExecuted, true, enforceExecutableSplit);
            // Skip the second query only when this pass verified the target; a rounded residual may retain an older working order.
            if (!confirmed && !protectionOrderService.isStrategyProtectionWorking(position.getCredentialId(), position, "FIRST_TP", true)) {
                throw new IllegalStateException("双向首次止盈尚未获交易所精确确认，保留原保护待复核");
            }
            return false;
        } catch (org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException ex) {
            if (!Integer.valueOf(-2021).equals(ex.code())) {
                throw ex;
            }
            if (position.isNativeWholeLegHardStop() && Boolean.TRUE.equals(state.getRecoveryRequired())) {
                // A recovery-gated partial reservation needs its own strict identity and proof at dispatch.
                if (reserveIndependentFirstProfit(roundId, leg, facts, runMode)) return true;
                throw new org.dromara.quant.protection.ProtectionExecutionPendingException(
                    "首盈越线，但本地独立减仓证据尚未完整；等待精确核验");
            }
            var observedTrigger = rejectionTrigger(state, runMode, position.getSymbol());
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
            BigDecimal fallbackQuantity = left;
            if (enforceExecutableSplit) {
                try {
                    fallbackQuantity = protectionOrderService.executableFirstProfitFallbackQuantity(
                        position.getCredentialId(), current.position(), state.getInitialPositionQty(), combined, left);
                } catch (RuntimeException unavailable) {
                    // Do not let a first-profit rule lookup error escape as a hard-stop rejection.
                    throw new IllegalStateException("Cannot verify executable first-profit fallback quantity", unavailable);
                }
                if (fallbackQuantity == null || fallbackQuantity.signum() <= 0 || fallbackQuantity.compareTo(left) > 0) {
                    throw new IllegalStateException("No independently executable first-profit remainder; keep the hard stop and recover exact facts", ex);
                }
            }
            beginCloseWithTrigger(roundId, leg, position.getId(), state.getPositionCycleKey(), fallbackQuantity,
                "dh-first-tp:" + java.util.UUID.randomUUID(), java.util.UUID.randomUUID().toString(), "FIRST_TAKE_PROFIT", observedTrigger);
            log.info("双向策略首止盈已达到触发价，交易所拒绝立即触发委托，已预留本地首止盈 roundId={} legKey={} quantity={}",
                roundId, leg, fallbackQuantity);
            return true;
        }
    }

    private boolean reserveIndependentFirstProfit(Long roundId, String leg,
            DualHedgeProtectionPositionResolver.ProtectionPosition original, String runMode) {
        if (!"TESTNET".equalsIgnoreCase(runMode)
            || DualHedgeIndependentFirstProfitIntent.remaining(original.state()) == null) return false;
        var mark = protectionOrderService.freshHedgeRecoveryMark(runMode, original.position().getSymbol());
        if (mark == null) return false;
        var current = positionResolver.requireProtectionPositionForRecovery(roundId, leg);
        var state = current.state();
        var position = current.position();
        BigDecimal left = DualHedgeIndependentFirstProfitIntent.remaining(state);
        if (left == null || !Objects.equals(original.position().getId(), position.getId())
            || !Objects.equals(original.state().getPositionCycleKey(), state.getPositionCycleKey())
            || original.position().getQuantity().compareTo(position.getQuantity()) != 0
            || state.getPositionQty().compareTo(position.getQuantity()) != 0) return false;
        var trigger = org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(state, mark.price(), mark.observedAt(), "PRECHECK_MARK");
        if (trigger == null || trigger.returnRate().compareTo(new BigDecimal("0.05")) < 0) return false;
        if (!protectionOrderService.provesIndependentFirstProfitSafe(position.getCredentialId(), state.getInstanceId(), position.getId(),
            state.getPositionCycleKey(), position.getSymbol(), leg, state.getPositionQty())) return false;
        var combined = state.getFirstTakeProfitExecutedQty() == null ? BigDecimal.ZERO : state.getFirstTakeProfitExecutedQty();
        BigDecimal quantity = protectionOrderService.executableFirstProfitFallbackQuantity(position.getCredentialId(),
            position, state.getInitialPositionQty(), combined, left);
        if (quantity == null || quantity.signum() <= 0 || quantity.compareTo(left) > 0) return false;
        String key = DualHedgeIndependentFirstProfitIntent.key();
        beginCloseWithTrigger(roundId, leg, position.getId(), state.getPositionCycleKey(), quantity, key,
            DualHedgeIndependentFirstProfitIntent.client(key), "FIRST_TAKE_PROFIT", trigger);
        log.info("双向独立本地首盈预留，保留有效整腿止损且不重复减仓 roundId={} legKey={} quantity={}", roundId, leg, quantity);
        return true;
    }

    private org.dromara.quant.runtime.telemetry.CloseTriggerFacts rejectionTrigger(
            org.dromara.quant.runtime.domain.QuantStrategyPositionState state, String runMode, String symbol) {
        try {
            var mark = protectionOrderService.recentCloseDecisionMark(runMode, symbol);
            return mark == null ? null : org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(
                state, mark.price(), mark.observedAt(), "REJECTION_MARK");
        } catch (RuntimeException unavailable) { return null; }
    }

    private void beginCloseWithTrigger(Long roundId, String leg, Long positionId, String cycle, BigDecimal quantity,
            String key, String clientId, String action, org.dromara.quant.runtime.telemetry.CloseTriggerFacts trigger) {
        if (trigger == null) hedgeCloseService.beginLegClose(roundId, leg, positionId, cycle, quantity, key, clientId, action);
        else hedgeCloseService.beginLegClose(roundId, leg, positionId, cycle, quantity, key, clientId, action, trigger);
    }

    private void ensureStepProtection(Long credentialId, QuantPosition position,
                                      org.dromara.quant.runtime.domain.QuantStrategyPositionState state) {
        if (!DualHedgeFirstProfitPolicy.ladderEligible(state)) return;
        DualHedgeExitEvaluator evaluator = new DualHedgeExitEvaluator();
        int previouslyConfirmed = state.getConfirmedProtectionStep() == null ? 0 : state.getConfirmedProtectionStep();
        int step = Math.max(evaluator.highestStep(state.getMaximumReturnRate()),
            Math.max(previouslyConfirmed, state.getHighestStep() == null ? 0 : state.getHighestStep()));
        if (step <= 0) return;
        BigDecimal triggerRoi = step == 1 ? DualHedgeExitEvaluator.FIRST_TAKE_PROFIT_ROI : BigDecimal.valueOf((step - 1L) * 10);
        BigDecimal triggerPrice = evaluator.protectionPrice(state.getDirection(), state.getEntryPrice(),
            state.getFrozenLeverage(), triggerRoi);
        if (previouslyConfirmed > 0 && state.getStopLossPrice() != null && state.getStopLossPrice().signum() > 0) {
            triggerPrice = step == previouslyConfirmed ? state.getStopLossPrice() : "SHORT".equals(state.getDirection())
                ? triggerPrice.min(state.getStopLossPrice()) : triggerPrice.max(state.getStopLossPrice());
        }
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
            if (longFacts.state() != null && DualHedgeWholeLegHardStopPolicy.frozen(longFacts.state().getStrategyParamsSnapshot(), "TESTNET")) {
                var credential = executionApplicationService.requireRuntimeCredential(longPosition.getCredentialId());
                longPosition.setNativeWholeLegHardStop(credential != null && "TESTNET".equalsIgnoreCase(credential.runMode()));
            }
            var stop = protectionOrderService.ensureMarginHardStop(longPosition.getCredentialId(), longPosition, longFacts.marginLossRatio(), true);
            if (longPosition.isNativeWholeLegHardStop() ? !samePassConfirmedHardStop(longPosition, stop)
                : !protectionOrderService.isHardStopWorking(longPosition.getCredentialId(), longPosition)) {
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
            if (shortFacts.state() != null && DualHedgeWholeLegHardStopPolicy.frozen(shortFacts.state().getStrategyParamsSnapshot(), "TESTNET")) {
                var credential = executionApplicationService.requireRuntimeCredential(shortPosition.getCredentialId());
                shortPosition.setNativeWholeLegHardStop(credential != null && "TESTNET".equalsIgnoreCase(credential.runMode()));
            }
            var stop = protectionOrderService.ensureMarginHardStop(shortPosition.getCredentialId(), shortPosition, shortFacts.marginLossRatio(), true);
            if (shortPosition.isNativeWholeLegHardStop() ? !samePassConfirmedHardStop(shortPosition, stop)
                : !protectionOrderService.isHardStopWorking(shortPosition.getCredentialId(), shortPosition)) {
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
