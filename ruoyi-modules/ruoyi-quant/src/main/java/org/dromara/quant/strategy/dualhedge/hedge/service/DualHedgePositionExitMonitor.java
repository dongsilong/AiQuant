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
 * 双向策略独立持仓退出监督。只消费独立的新鲜MARK快照，不依赖开仓计算租约。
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
    @org.springframework.beans.factory.annotation.Autowired
    private DualHedgePositionStateService hedgePositionStateService;

    private record FirstProfitObservation(Long instanceId, String leg, Long positionId, String cycleKey, boolean trailing, int ladderStep) {}
    // A sustained threshold is one request for exact verification, not one per incoming tick.
    private final java.util.concurrent.ConcurrentMap<FirstProfitObservation,Long> firstProfitChecks = new java.util.concurrent.ConcurrentHashMap<>();

    private Long claimProtectionWake(FirstProfitObservation key) {
        long now = System.nanoTime();
        long interval = java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        if (firstProfitChecks.size() >= 256) {
            firstProfitChecks.entrySet().removeIf(e -> now - e.getValue() >= interval);
            if (!firstProfitChecks.containsKey(key) && firstProfitChecks.size() >= 256) return null;
        }
        Long old = firstProfitChecks.putIfAbsent(key, now);
        return old == null || now-old >= interval && firstProfitChecks.replace(key,old,now) ? now : null;
    }

    private void wakeThresholdProtection(FirstProfitObservation key, Long strategyId, Long credentialId, String symbol,
                                         int previousStep, java.time.Instant markEventTime) {
        Long claimed = claimProtectionWake(key);
        // Preserve the original immediate new-step wake even when the bounded retry map is full.
        if (claimed == null && !(key.ladderStep() > 0 && key.ladderStep() > previousStep && !firstProfitChecks.containsKey(key))) return;
        QuantStrategyHedgeRound exact = null;
        try {
            exact = findOpenRound(key.instanceId(), strategyId, credentialId, symbol, key.leg(), key.positionId());
        } finally {
            // No event was sent: don't suppress the next fresh MARK's exact-round lookup.
            if (exact == null && claimed != null) firstProfitChecks.remove(key, claimed);
        }
        if (exact != null) {
            if (key.ladderStep() > 0) {
                log.info("双向阶梯升级即时核验 instanceId={} roundId={} legKey={} positionId={} previousStep={} highestStep={} markEventTime={} decisionAt={}",
                    key.instanceId(), exact.getId(), key.leg(), key.positionId(), previousStep, key.ladderStep(), markEventTime, java.time.Instant.now());
            }
            protectionEvents.publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(
                key.instanceId(), exact.getId(), key.leg()));
        }
    }

    public boolean hasOpenPositions(Long instanceId) {
        if (instanceId == null) {
            return false;
        }
        LegRows rows = readLegs(instanceId);
        return isMonitored(rows.longLeg()) || isMonitored(rows.shortLeg());
    }

    /** True only when the same read proves both legs fully closed. */
    public boolean onMarketSnapshot(Long instanceId, Long strategyId, Long credentialId, String symbol,
                                 DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot) {
        if (instanceId == null || strategyId == null || credentialId == null || symbol == null || symbol.isBlank()
            || snapshot == null || !symbol.equalsIgnoreCase(snapshot.symbol()) || snapshot.markPrice() == null
            || snapshot.markPrice().signum() <= 0 || snapshot.markEventTime() == null
            || snapshot.markReceivedAt() == null || snapshot.stale() || snapshot.replay()) {
            return false;
        }
        // One coherent read for both legs, then hard stops before either ordinary ladder update.
        LegRows rows = readLegs(instanceId);
        if (rows.coherent() && closed(rows.longLeg()) && closed(rows.shortLeg())) return true;
        LegEvaluation longLeg = inspectLeg(instanceId, strategyId, credentialId, symbol, "LONG", snapshot, rows.longLeg());
        LegEvaluation shortLeg = inspectLeg(instanceId, strategyId, credentialId, symbol, "SHORT", snapshot, rows.shortLeg());
        evaluateLadder(instanceId, strategyId, credentialId, symbol, snapshot, longLeg);
        evaluateLadder(instanceId, strategyId, credentialId, symbol, snapshot, shortLeg);
        return false;
    }

    private static boolean closed(QuantStrategyPositionState state) {
        return state != null && "CLOSED".equals(state.getStatus()) && state.getPositionQty() != null
            && state.getPositionQty().signum() == 0 && state.getPendingAction() == null
            && state.getPendingIdempotencyKey() == null && state.getPendingClientOrderId() == null && state.getPendingOrderId() == null
            && Boolean.FALSE.equals(state.getRecoveryRequired()) && Boolean.FALSE.equals(state.getUnsafeRecovery())
            && Boolean.FALSE.equals(state.getProtectionRecoveryRequired()) && Boolean.FALSE.equals(state.getProtectionUnsafeRecovery())
            && Boolean.FALSE.equals(state.getOtherRecoveryRequired()) && Boolean.FALSE.equals(state.getOtherUnsafeRecovery());
    }

    private record LegRows(QuantStrategyPositionState longLeg, QuantStrategyPositionState shortLeg, boolean coherent) { }

    private LegRows readLegs(Long instanceId) {
        try {
            QuantStrategyPositionState longLeg = null, shortLeg = null;
            boolean longDuplicate = false, shortDuplicate = false;
            for (var state : positionStateService.findHedgeLegs(instanceId)) {
                if (state == null || !instanceId.equals(state.getInstanceId())) continue;
                if ("LONG".equals(state.getLegKey())) {
                    if (longLeg != null) longDuplicate = true;
                    else longLeg = state;
                } else if ("SHORT".equals(state.getLegKey())) {
                    if (shortLeg != null) shortDuplicate = true;
                    else shortLeg = state;
                }
            }
            if (longDuplicate || shortDuplicate) {
                log.warn("Duplicate hedge state rows; only unambiguous legs will be monitored, instanceId={}", instanceId);
            }
            return new LegRows(longDuplicate ? null : longLeg, shortDuplicate ? null : shortLeg, true);
        } catch (RuntimeException ex) {
            // Preserve the old per-leg failure isolation only when the usual batch read itself fails.
            log.warn("Hedge batch state read failed; retrying each leg independently, instanceId={}", instanceId, ex);
            return new LegRows(readLegSafely(instanceId, "LONG"), readLegSafely(instanceId, "SHORT"), false);
        }
    }

    private QuantStrategyPositionState readLegSafely(Long instanceId, String leg) {
        try { return positionStateService.findByInstance(instanceId, leg); }
        catch (RuntimeException ex) {
            log.warn("Hedge state read failed, instanceId={} legKey={}", instanceId, leg, ex);
            return null;
        }
    }

    private record LegEvaluation(String legKey, QuantStrategyPositionState state, BigDecimal roi) {}

    private LegEvaluation inspectLeg(Long instanceId, Long strategyId, Long credentialId, String symbol,
                                     String legKey, DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot, QuantStrategyPositionState state) {
        try {
            return inspectAndReserveHardStop(instanceId, strategyId, credentialId, symbol, legKey, snapshot, state);
        } catch (RuntimeException ex) {
            log.warn("双向策略硬止损评估失败，继续监督另一腿 instanceId={} symbol={} legKey={}", instanceId, symbol, legKey, ex);
            return null;
        }
    }

    private LegEvaluation inspectAndReserveHardStop(Long instanceId, Long strategyId, Long credentialId, String symbol,
                                                    String legKey, DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot,
                                                    QuantStrategyPositionState state) {
        BigDecimal markPrice = snapshot.markPrice();
        if (!isMonitored(state) || !legKey.equals(state.getLegKey())
            || !legKey.equalsIgnoreCase(state.getDirection()) || state.getPositionId() == null
            || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || state.getEntryPrice() == null
            || state.getPositionQty() == null || state.getFrozenLeverage() == null
            || state.getPendingAction() != null && !isPendingFirstProfit(state)
            || Boolean.TRUE.equals(state.getOtherRecoveryRequired()) || Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(state.getUnsafeRecovery()) || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            || Boolean.TRUE.equals(state.getRecoveryRequired()) && !Boolean.TRUE.equals(state.getProtectionRecoveryRequired())
            || state.getOpenedAt() != null && snapshot.markEventTime().isBefore(state.getOpenedAt().toInstant(java.time.ZoneOffset.UTC))) {
            return null;
        }
        BigDecimal roi = StrategyPositionReturnRate.calculate(
            legKey, state.getPositionQty(), state.getEntryPrice(), markPrice, state.getFrozenLeverage());
        if (roi == null) {
            return null;
        }
        if (isPendingFirstProfit(state)) {
            // A partial close may already be at the exchange. Record an exit but never dispatch a competing reduction.
            BigDecimal peak = state.getMaximumReturnRate() == null ? roi : state.getMaximumReturnRate().max(roi);
            boolean hardStop = exitEvaluator.hardStopTriggered(roi);
            BigDecimal trailing = exitEvaluator.protectionRoi(peak, true);
            if (hardStop || trailing != null && roi.compareTo(trailing) <= 0) {
                if (hedgePositionStateService != null) {
                    boolean recorded = hedgePositionStateService.recordDeferredFullExit(instanceId, legKey, state.getPositionId(),
                        state.getPositionCycleKey(), snapshot.markEventTime(), hardStop, peak,
                        org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(state, markPrice, snapshot.markEventTime(), "REALTIME_MARK"));
                    if (recorded && protectionEvents != null) {
                        var exact = findRound(instanceId, strategyId, credentialId, symbol, legKey, state.getPositionId(), true);
                        if (exact != null) protectionEvents.publishEvent(
                            new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(instanceId, exact.getId(), legKey));
                    }
                }
            } else if (state.getMaximumReturnRate() == null || peak.compareTo(state.getMaximumReturnRate()) > 0) {
                positionStateService.updateMaximumReturnRate(instanceId, legKey, state.getPositionId(), state.getPositionCycleKey(), peak);
            }
            return null;
        }
        // Hard stop is a mandatory exit, not a ladder update. Do not wait for extrema/step CAS or skip it
        // just because a previous trailing protection order was confirmed.
        if (exitEvaluator.hardStopTriggered(roi)) {
            reserveClose(instanceId, strategyId, credentialId, symbol, legKey, state, snapshot, state.getPositionQty(), roi, true,
                org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(state, markPrice, snapshot.markEventTime(), "REALTIME_MARK"));
            return null;
        }
        return new LegEvaluation(legKey, state, roi);
    }

    private void evaluateLadder(Long instanceId, Long strategyId, Long credentialId, String symbol,
                                DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot, LegEvaluation leg) {
        if (leg == null) return;
        try {
            evaluateLegLadder(instanceId, strategyId, credentialId, symbol, snapshot, leg);
        } catch (RuntimeException ex) {
            log.warn("双向策略阶梯评估失败，继续监督另一腿 instanceId={} symbol={} legKey={}",
                instanceId, symbol, leg.legKey(), ex);
        }
    }

    private void evaluateLegLadder(Long instanceId, Long strategyId, Long credentialId, String symbol,
                                   DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot, LegEvaluation leg) {
        String legKey = leg.legKey();
        QuantStrategyPositionState state = leg.state();
        BigDecimal roi = leg.roi();
        BigDecimal markPrice = snapshot.markPrice();
        Long positionId = state.getPositionId();
        String positionCycleKey = state.getPositionCycleKey();
        int previousStep = state.getHighestStep() == null ? 0 : state.getHighestStep();
        BigDecimal maximum = maximum(state, roi);
        int highestStep = exitEvaluator.highestStep(maximum);
        boolean protectionOnly = Boolean.TRUE.equals(state.getRecoveryRequired()) || Boolean.TRUE.equals(state.getProtectionRecoveryRequired());
        if (protectionOnly && !canObserveProtectionOnly(state)) return;

        if (hasNewLadderFacts(state, markPrice, maximum, highestStep)) {
            // One atomic monotone UPDATE handles the peak/extremum/step, replacing two writes and
            // their intermediate read. It is guarded by exact cycle and OPEN/no-pending ownership.
            positionStateService.updateHedgeLadderState(state, markPrice, maximum, highestStep);
            state = positionStateService.findByInstance(instanceId, legKey);
            if (!sameCycle(state, leg.state())) return;
            if (isPendingFirstProfit(state)) {
                // A first-profit reservation may have won the race with our UPDATE. Preserve this
                // mark's hard-stop/retracement intent through the already durable pending path.
                inspectLeg(instanceId, strategyId, credentialId, symbol, legKey, snapshot, state);
                return;
            }
            if (!canObserveOpen(state)) return;
            maximum = maximum(state, roi);
            highestStep = exitEvaluator.highestStep(maximum);
            if (hasNewLadderFacts(state, markPrice, maximum, highestStep)) {
                // A concurrent writer may have changed the state while the first UPDATE ran.
                // Make one bounded retry against the refreshed exact cycle; never use uncommitted peaks.
                positionStateService.updateHedgeLadderState(state, markPrice, maximum, highestStep);
                state = positionStateService.findByInstance(instanceId, legKey);
                if (!sameCycle(state, leg.state())) return;
                if (isPendingFirstProfit(state)) {
                    inspectLeg(instanceId, strategyId, credentialId, symbol, legKey, snapshot, state);
                    return;
                }
                if (!canObserveOpen(state)) return;
                maximum = maximum(state, roi);
                highestStep = exitEvaluator.highestStep(maximum);
                if (hasNewLadderFacts(state, markPrice, maximum, highestStep)) return;
            }
        }
        // No changed facts: use the already read position and still evaluate every exit threshold.
        // Existing close reservation and exchange dispatch re-check the exact cycle and execution facts.
        if (!canObserveOpen(state)) return;
        int committedStep = state.getHighestStep() == null ? 0 : state.getHighestStep();
        boolean advanced = committedStep > previousStep;
        if (advanced) {
            String timingMode=org.dromara.quant.execution.TradeTimingTelemetry.scopedMode(credentialId);
            if (org.dromara.quant.execution.TradeTimingTelemetry.enabled(timingMode)) {
                org.dromara.quant.execution.TradeTimingTelemetry.stage(timingMode,"LADDER_STEP_VERIFIED", instanceId, null, legKey,
                    positionId, positionCycleKey, committedStep, null, null, "DUAL_HEDGE_STEP_SL");
            }
            DualHedgeLadderTelemetry.publish(performanceHub, credentialId, symbol, state);
        }
        boolean ladderEligible = DualHedgeFirstProfitPolicy.ladderEligible(state);
        BigDecimal committedThreshold = exitEvaluator.protectionRoi(maximum, ladderEligible);
        // A committed but unconfirmed target needs another wake if the first exact lookup failed.
        // Each step has its own throttle; retracement still uses the existing full-exit path below.
        if (committedStep > 0 && ladderEligible && (state.getConfirmedProtectionStep() == null
                || state.getConfirmedProtectionStep() < committedStep) && protectionEvents != null
            && (advanced || committedThreshold != null && roi.compareTo(committedThreshold) > 0)) {
            try {
                wakeThresholdProtection(new FirstProfitObservation(instanceId, legKey, positionId, positionCycleKey, false, committedStep),
                    strategyId, credentialId, symbol, previousStep, snapshot.markEventTime());
            } catch (RuntimeException ex) {
                log.warn("双向阶梯保护唤醒暂缓，继续评估退出 instanceId={} legKey={} positionId={}", instanceId, legKey, positionId, ex);
            }
        }
        if (Boolean.TRUE.equals(state.getRecoveryRequired()) || Boolean.TRUE.equals(state.getProtectionRecoveryRequired())) {
            // A first-profit crossing also wakes the exact recovery owner even when native protection failed.
            if (roi.compareTo(DualHedgeExitEvaluator.FIRST_TAKE_PROFIT_ROI) >= 0
                && DualHedgeIndependentFirstProfitIntent.remaining(state) != null && protectionEvents != null) {
                wakeThresholdProtection(new FirstProfitObservation(instanceId, legKey, positionId, positionCycleKey, false, 0),
                    strategyId, credentialId, symbol, previousStep, snapshot.markEventTime());
            }
            // A not-yet-confirmed staircase must not lose its retracement trigger while protection is reconciled.
            // Persist the exact-cycle intent; the existing recovery consumer still verifies and quiesces venue orders.
            if (committedThreshold != null && roi.compareTo(committedThreshold) <= 0
                && (state.getConfirmedProtectionStep() == null || state.getConfirmedProtectionStep() < highestStep)
                && hedgePositionStateService != null && DualHedgePositionStateService.deferredExit(state) == null) {
                var exact = findOpenRound(instanceId, strategyId, credentialId, symbol, legKey, positionId);
                if (exact != null && hedgePositionStateService.recordDeferredFullExit(instanceId, legKey, positionId,
                    positionCycleKey, snapshot.markEventTime(), false, maximum,
                    org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(state, markPrice, snapshot.markEventTime(), "REALTIME_MARK"))
                    && protectionEvents != null) {
                    protectionEvents.publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(instanceId, exact.getId(), legKey));
                }
            }
            return;
        }
        boolean firstTakeProfitTriggered = Boolean.TRUE.equals(state.getFirstTakeProfitTriggered());
        BigDecimal remainingFirstTakeProfitQty = state.getFirstTakeProfitTargetQty();
        if (!firstTakeProfitTriggered && remainingFirstTakeProfitQty != null) {
            BigDecimal executed = state.getFirstTakeProfitExecutedQty() == null
                ? BigDecimal.ZERO : state.getFirstTakeProfitExecutedQty();
            remainingFirstTakeProfitQty = remainingFirstTakeProfitQty.subtract(executed);
        }
        DualHedgeExitEvaluator.Decision decision = exitEvaluator.evaluate(
            roi, maximum, ladderEligible, state.getPositionQty(), remainingFirstTakeProfitQty);
        // A local threshold crossing asks the existing verified owner to check the native order.
        // WORKING/unknown is not permission to create another close; only the exact rejection path can do so.
        if (decision.action() == DualHedgeExitEvaluator.Action.CLOSE_HALF && protectionEvents != null) {
            wakeThresholdProtection(new FirstProfitObservation(instanceId, legKey, positionId, positionCycleKey, false, 0),
                strategyId, credentialId, symbol, previousStep, snapshot.markEventTime());
        }
        if (decision.action() != DualHedgeExitEvaluator.Action.CLOSE_ALL) {
            return;
        }
        if (committedThreshold != null && roi.compareTo(committedThreshold) <= 0
            && state.getConfirmedProtectionStep() != null
            && state.getConfirmedProtectionStep() >= highestStep) {
            // A formerly confirmed native stop may be terminal or missing now. Wake exact verification,
            // not a second close command. Exchange/position ownership and order identity still gate any fallback.
            if (protectionEvents != null) {
                wakeThresholdProtection(new FirstProfitObservation(instanceId, legKey, positionId, positionCycleKey, true, 0),
                    strategyId, credentialId, symbol, previousStep, snapshot.markEventTime());
            }
            return;
        }
        reserveClose(instanceId, strategyId, credentialId, symbol, legKey, state, snapshot, decision.quantity(), roi, false,
            org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(leg.state(), markPrice, snapshot.markEventTime(), "REALTIME_MARK"));
    }

    private static BigDecimal maximum(QuantStrategyPositionState state, BigDecimal roi) {
        return (state.getMaximumReturnRate() == null ? BigDecimal.ZERO : state.getMaximumReturnRate()).max(roi).max(BigDecimal.ZERO);
    }

    private static boolean hasNewLadderFacts(QuantStrategyPositionState state, BigDecimal mark, BigDecimal peak, int step) {
        if (state.getMaximumReturnRate() == null || peak.compareTo(state.getMaximumReturnRate()) > 0
            || state.getHighestStep() == null || step > state.getHighestStep()) return true;
        // DB extrema are DECIMAL(20,8); compare the persisted precision to avoid repeatedly treating
        // a rounded-away sub-unit change as an uncommitted value. ROI still uses the full MARK input.
        BigDecimal persistedMark = mark.setScale(8, java.math.RoundingMode.HALF_UP);
        if ("LONG".equals(state.getDirection())) {
            return state.getHighestPriceSinceEntry() == null || persistedMark.compareTo(state.getHighestPriceSinceEntry()) > 0;
        }
        return state.getLowestPriceSinceEntry() == null || persistedMark.compareTo(state.getLowestPriceSinceEntry()) < 0;
    }

    private static boolean sameCycle(QuantStrategyPositionState state, QuantStrategyPositionState previous) {
        return state != null && java.util.Objects.equals(previous.getInstanceId(), state.getInstanceId())
            && java.util.Objects.equals(previous.getLegKey(), state.getLegKey())
            && java.util.Objects.equals(previous.getPositionId(), state.getPositionId())
            && java.util.Objects.equals(previous.getPositionCycleKey(), state.getPositionCycleKey())
            && java.util.Objects.equals(previous.getDirection(), state.getDirection());
    }

    private static boolean canObserveProtectionOnly(QuantStrategyPositionState state) {
        return Boolean.TRUE.equals(state.getProtectionRecoveryRequired())
            && Boolean.FALSE.equals(state.getOtherRecoveryRequired()) && Boolean.FALSE.equals(state.getOtherUnsafeRecovery())
            && Boolean.FALSE.equals(state.getProtectionUnsafeRecovery());
    }

    private static boolean canObserveOpen(QuantStrategyPositionState state) {
        // Match the existing SQL gate even when no UPDATE is necessary; null ownership flags are not a permit.
        return isOpen(state) && state.getPendingAction() == null && state.getPositionQty() != null
            && state.getPositionQty().signum() > 0 && Boolean.FALSE.equals(state.getOtherRecoveryRequired())
            && Boolean.FALSE.equals(state.getOtherUnsafeRecovery()) && Boolean.FALSE.equals(state.getUnsafeRecovery())
            && Boolean.FALSE.equals(state.getProtectionUnsafeRecovery())
            && (Boolean.FALSE.equals(state.getRecoveryRequired()) || canObserveProtectionOnly(state));
    }

    private void reserveClose(Long instanceId, Long strategyId, Long credentialId, String symbol, String legKey,
                              QuantStrategyPositionState state, DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot,
                              BigDecimal quantity, BigDecimal roi, boolean hardStop, org.dromara.quant.runtime.telemetry.CloseTriggerFacts trigger) {
        BigDecimal markPrice = snapshot.markPrice();
        DualHedgeSlopeSignalEvaluator.DisplayEvaluation slope = DualHedgeSlopeSignalEvaluator.evaluateDisplay(
            markPrice, snapshot.klineOpenPrice(), java.util.Map.of()).orElse(null);
        log.info("双向策略实时平仓信号 instanceId={} symbol={} legKey={} price={} slopePercent={} degrees={} action={} roi={} hardStop={} markEventTime={} markReceivedAt={} decisionAt={}",
            instanceId, symbol, legKey, markPrice, slope == null ? null : slope.slopePercent(),
            slope == null ? null : slope.angleDegrees(), DualHedgeExitEvaluator.Action.CLOSE_ALL,
            roi, hardStop, snapshot.markEventTime(), snapshot.markReceivedAt(), java.time.Instant.now());
        QuantStrategyHedgeRound round = findOpenRound(
            instanceId, strategyId, credentialId, symbol, legKey, state.getPositionId());
        if (round == null) {
            // A first-profit reservation can win between the snapshot and the exact round lookup.
            var pendingRound = findRound(instanceId, strategyId, credentialId, symbol, legKey, state.getPositionId(), true);
            if (pendingRound != null) preservePendingRace(instanceId, strategyId, credentialId, symbol, legKey, state, snapshot);
            return;
        }
        String action = "CLOSE";
        String identity = "dh-exit:" + UUID.randomUUID();
        try {
            long started = System.nanoTime();
            closeService.beginLegClose(round.getId(), legKey, state.getPositionId(),
                state.getPositionCycleKey(), quantity, identity, UUID.randomUUID().toString(), action, trigger);
            if (hardStop) {
                log.info("双向本地硬止损预留完成 instanceId={} roundId={} legKey={} quantity={} reserveMs={}",
                    instanceId, round.getId(), legKey, quantity,
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            }
        } catch (IllegalStateException ex) {
            preservePendingRace(instanceId, strategyId, credentialId, symbol, legKey, state, snapshot);
            log.debug("双向策略退出意图未能提交，保留持仓等待下一行情 instanceId={} legKey={}", instanceId, legKey, ex);
        }
    }

    private void preservePendingRace(Long instanceId, Long strategyId, Long credentialId, String symbol, String legKey,
            QuantStrategyPositionState previous, DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot) {
        var current = readLegSafely(instanceId, legKey);
        if (sameCycle(current, previous) && isPendingFirstProfit(current)) {
            inspectLeg(instanceId, strategyId, credentialId, symbol, legKey, snapshot, current);
        }
    }

    private QuantStrategyHedgeRound findOpenRound(Long instanceId, Long strategyId, Long credentialId,
                                                   String symbol, String legKey, Long positionId) {
        return findRound(instanceId, strategyId, credentialId, symbol, legKey, positionId, false);
    }

    private QuantStrategyHedgeRound findRound(Long instanceId, Long strategyId, Long credentialId,
            String symbol, String legKey, Long positionId, boolean allowClosing) {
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
            if (positionId.equals(linkedPositionId) && ("OPEN".equals(legStatus) || allowClosing && "CLOSING".equals(legStatus))) {
                if (match != null) {
                    return null;
                }
                match = round;
            }
        }
        return match;
    }

    private static boolean isPendingFirstProfit(QuantStrategyPositionState state) {
        return state != null && "EXIT_PENDING".equals(state.getStatus()) && "FIRST_TAKE_PROFIT".equals(state.getPendingAction());
    }

    private static boolean isMonitored(QuantStrategyPositionState state) {
        return isOpen(state) || isPendingFirstProfit(state);
    }

    private static boolean isOpen(QuantStrategyPositionState state) {
        return state != null && "OPEN".equals(state.getStatus())
            && (state.getLegKey() == null || "LONG".equals(state.getLegKey()) || "SHORT".equals(state.getLegKey()));
    }
}
