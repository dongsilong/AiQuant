package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.strategy.dualhedge.DualHedgeSlopeSignalEvaluator;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.runtime.telemetry.StrategyPositionReturnRate;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * 双向策略独立持仓退出监督。只消费同一份15m MARK快照，不依赖开仓计算租约。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DualHedgePositionExitMonitor {
    private final StrategyPositionStateService positionStateService;
    private final QuantStrategyHedgeRoundService roundService;
    private final QuantStrategyHedgeCloseService closeService;
    private final DualHedgeExitEvaluator exitEvaluator = new DualHedgeExitEvaluator();
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher protectionEvents;
    @org.springframework.beans.factory.annotation.Autowired
    private org.dromara.quant.runtime.telemetry.StrategyPositionPerformanceHub performanceHub;

    private record FirstProfitObservation(Long instanceId, String leg, Long positionId, String cycleKey) {}
    // A sustained threshold is one request for exact verification, not one per incoming tick.
    private final java.util.concurrent.ConcurrentMap<FirstProfitObservation,Long> firstProfitChecks = new java.util.concurrent.ConcurrentHashMap<>();

    private boolean shouldCheckFirstProfit(FirstProfitObservation key) {
        long now = System.nanoTime();
        long interval = java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        if (firstProfitChecks.size() >= 256) {
            firstProfitChecks.entrySet().removeIf(e -> now - e.getValue() >= interval);
            if (!firstProfitChecks.containsKey(key) && firstProfitChecks.size() >= 256) return false;
        }
        Long old = firstProfitChecks.putIfAbsent(key, now);
        return old == null || now-old >= interval && firstProfitChecks.replace(key,old,now);
    }

    public boolean hasOpenPositions(Long instanceId) {
        if (instanceId == null) {
            return false;
        }
        return isOpen(positionStateService.findByInstance(instanceId, "LONG"))
            || isOpen(positionStateService.findByInstance(instanceId, "SHORT"));
    }

    public void onMarketSnapshot(Long instanceId, Long strategyId, Long credentialId, String symbol,
                                 DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot) {
        if (instanceId == null || strategyId == null || credentialId == null || symbol == null || symbol.isBlank()
            || snapshot == null || !symbol.equalsIgnoreCase(snapshot.symbol()) || snapshot.markPrice() == null
            || snapshot.markPrice().signum() <= 0 || snapshot.stale() || snapshot.replay()) {
            return;
        }
        try {
            evaluateLeg(instanceId, strategyId, credentialId, symbol, "LONG", snapshot);
        } catch (RuntimeException ex) {
            log.warn("双向策略 LONG 腿退出评估失败，继续监督 SHORT 腿 instanceId={} symbol={}", instanceId, symbol, ex);
        }
        try {
            evaluateLeg(instanceId, strategyId, credentialId, symbol, "SHORT", snapshot);
        } catch (RuntimeException ex) {
            log.warn("双向策略 SHORT 腿退出评估失败，保留原持仓事实 instanceId={} symbol={}", instanceId, symbol, ex);
        }
    }

    private void evaluateLeg(Long instanceId, Long strategyId, Long credentialId, String symbol,
                             String legKey, DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot) {
        BigDecimal markPrice = snapshot.markPrice();
        QuantStrategyPositionState state = positionStateService.findByInstance(instanceId, legKey);
        if (!isOpen(state) || !legKey.equals(state.getLegKey())
            || !legKey.equalsIgnoreCase(state.getDirection()) || state.getPositionId() == null
            || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || state.getEntryPrice() == null
            || state.getPositionQty() == null || state.getFrozenLeverage() == null
            || state.getPendingAction() != null || Boolean.TRUE.equals(state.getUnsafeRecovery())
            || Boolean.TRUE.equals(state.getOtherRecoveryRequired()) || Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())) {
            return;
        }
        BigDecimal roi = StrategyPositionReturnRate.calculate(
            legKey, state.getPositionQty(), state.getEntryPrice(), markPrice, state.getFrozenLeverage());
        if (roi == null) {
            return;
        }
        if (Boolean.TRUE.equals(state.getRecoveryRequired()) || Boolean.TRUE.equals(state.getProtectionRecoveryRequired())) {
            // A known cycle waiting solely for exchange protection can observe MARKs but cannot dispatch an exit.
            if (Boolean.TRUE.equals(state.getProtectionRecoveryRequired())
                && Boolean.FALSE.equals(state.getOtherRecoveryRequired()) && Boolean.FALSE.equals(state.getOtherUnsafeRecovery())
                && Boolean.FALSE.equals(state.getProtectionUnsafeRecovery())) {
                BigDecimal peak = state.getMaximumReturnRate() == null ? roi : state.getMaximumReturnRate().max(roi);
                int step = exitEvaluator.highestStep(peak);
                if (positionStateService.updateHedgeLadderState(state, markPrice, peak, step) == 1
                    && step > (state.getHighestStep() == null ? 0 : state.getHighestStep())) {
                    var observed = positionStateService.findByInstance(instanceId, legKey);
                    if (isOpen(observed) && state.getPositionId().equals(observed.getPositionId())
                        && state.getPositionCycleKey().equals(observed.getPositionCycleKey())) {
                        DualHedgeLadderTelemetry.publish(performanceHub, credentialId, symbol, observed);
                    }
                }
            }
            return;
        }
        Long positionId = state.getPositionId();
        String positionCycleKey = state.getPositionCycleKey();
        BigDecimal maximum = state.getMaximumReturnRate();
        if (maximum == null || roi.compareTo(maximum) > 0) {
            if (positionStateService.updateMaximumReturnRate(
                instanceId, legKey, state.getPositionId(), state.getPositionCycleKey(), roi) != 1) {
                return;
            }
            state = positionStateService.findByInstance(instanceId, legKey);
            if (!isOpen(state) || !positionId.equals(state.getPositionId())
                || !positionCycleKey.equals(state.getPositionCycleKey())
                || state.getPendingAction() != null) {
                return;
            }
            maximum = state.getMaximumReturnRate();
        }
        boolean firstTakeProfitTriggered = Boolean.TRUE.equals(state.getFirstTakeProfitTriggered());
        int highestStep = exitEvaluator.highestStep(maximum);
        int previousStep = state.getHighestStep() == null ? 0 : state.getHighestStep();
        if (positionStateService.updateHedgeLadderState(state, markPrice, maximum, highestStep) != 1) {
            return;
        }
        state = positionStateService.findByInstance(instanceId, legKey);
        if (!isOpen(state) || !positionId.equals(state.getPositionId())
            || !positionCycleKey.equals(state.getPositionCycleKey()) || state.getPendingAction() != null
            || Boolean.TRUE.equals(state.getRecoveryRequired()) || Boolean.TRUE.equals(state.getUnsafeRecovery())) {
            return;
        }
        if (highestStep > previousStep && state.getHighestStep() != null && state.getHighestStep() >= highestStep) {
            DualHedgeLadderTelemetry.publish(performanceHub, credentialId, symbol, state);
            if (firstTakeProfitTriggered && (state.getConfirmedProtectionStep() == null
                    || state.getConfirmedProtectionStep() < highestStep) && protectionEvents != null) {
                QuantStrategyHedgeRound exact = findOpenRound(instanceId, strategyId, credentialId, symbol, legKey, positionId);
                if (exact != null) {
                    protectionEvents.publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(instanceId, exact.getId()));
                }
            }
        }
        BigDecimal remainingFirstTakeProfitQty = state.getFirstTakeProfitTargetQty();
        if (!firstTakeProfitTriggered && remainingFirstTakeProfitQty != null) {
            BigDecimal executed = state.getFirstTakeProfitExecutedQty() == null
                ? BigDecimal.ZERO : state.getFirstTakeProfitExecutedQty();
            remainingFirstTakeProfitQty = remainingFirstTakeProfitQty.subtract(executed);
        }
        DualHedgeExitEvaluator.Decision decision = exitEvaluator.evaluate(
            roi, maximum, firstTakeProfitTriggered, state.getPositionQty(), remainingFirstTakeProfitQty);
        // A local threshold crossing asks the existing verified owner to check the native order.
        // WORKING/unknown is not permission to create another close; only the exact rejection path can do so.
        if (decision.action() == DualHedgeExitEvaluator.Action.CLOSE_HALF && protectionEvents != null
            && shouldCheckFirstProfit(new FirstProfitObservation(instanceId, legKey, positionId, positionCycleKey))) {
            var exact = findOpenRound(instanceId, strategyId, credentialId, symbol, legKey, positionId);
            if (exact != null) {
                protectionEvents.publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(instanceId, exact.getId()));
            }
        }
        if (decision.action() != DualHedgeExitEvaluator.Action.CLOSE_ALL) {
            return;
        }
        BigDecimal trailingProtectionRoi = exitEvaluator.protectionRoi(maximum, firstTakeProfitTriggered);
        if (decision.action() == DualHedgeExitEvaluator.Action.CLOSE_ALL
            && trailingProtectionRoi != null && roi.compareTo(trailingProtectionRoi) <= 0
            && state.getConfirmedProtectionStep() != null
            && state.getConfirmedProtectionStep() >= highestStep) {
            // 已确认的交易所阶梯止损负责触发该回撤退出，避免再派发一笔重复市价平仓。
            return;
        }
        DualHedgeSlopeSignalEvaluator.DisplayEvaluation slope = DualHedgeSlopeSignalEvaluator.evaluateDisplay(
            markPrice, snapshot.klineOpenPrice(), java.util.Map.of()).orElse(null);
        log.info("双向策略实时平仓信号 instanceId={} symbol={} legKey={} price={} slopePercent={} degrees={} action={}",
            instanceId, symbol, legKey, markPrice, slope == null ? null : slope.slopePercent(),
            slope == null ? null : slope.angleDegrees(), decision.action());
        QuantStrategyHedgeRound round = findOpenRound(
            instanceId, strategyId, credentialId, symbol, legKey, state.getPositionId());
        if (round == null) {
            return;
        }
        String action = "CLOSE";
        String identity = "dh-exit:" + UUID.randomUUID();
        try {
            closeService.beginLegClose(round.getId(), legKey, state.getPositionId(),
                state.getPositionCycleKey(), decision.quantity(), identity, UUID.randomUUID().toString(), action);
        } catch (IllegalStateException ex) {
            log.debug("双向策略退出意图未能提交，保留持仓等待下一行情 instanceId={} legKey={}", instanceId, legKey, ex);
        }
    }

    private QuantStrategyHedgeRound findOpenRound(Long instanceId, Long strategyId, Long credentialId,
                                                   String symbol, String legKey, Long positionId) {
        QuantStrategyHedgeRound match = null;
        for (QuantStrategyHedgeRound round : roundService.findUnfinishedByInstance(instanceId)) {
            if (round == null || !instanceId.equals(round.getInstanceId())
                || !strategyId.equals(round.getStrategyId()) || !credentialId.equals(round.getCredentialId())
                || !symbol.equalsIgnoreCase(round.getSymbol())
                || !("OPEN".equals(round.getStatus()) || "CLOSING".equals(round.getStatus())
                || "DEGRADED".equals(round.getStatus()))) {
                continue;
            }
            Long linkedPositionId = "LONG".equals(legKey) ? round.getLongPositionId() : round.getShortPositionId();
            String legStatus = "LONG".equals(legKey) ? round.getLongLegStatus() : round.getShortLegStatus();
            if (positionId.equals(linkedPositionId) && "OPEN".equals(legStatus)) {
                if (match != null) {
                    return null;
                }
                match = round;
            }
        }
        return match;
    }

    private static boolean isOpen(QuantStrategyPositionState state) {
        return state != null && "OPEN".equals(state.getStatus())
            && (state.getLegKey() == null || "LONG".equals(state.getLegKey()) || "SHORT".equals(state.getLegKey()));
    }
}
