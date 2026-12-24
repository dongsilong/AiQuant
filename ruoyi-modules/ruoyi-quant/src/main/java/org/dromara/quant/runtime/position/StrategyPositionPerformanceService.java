package org.dromara.quant.runtime.position;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.runtime.telemetry.StrategyPositionPerformanceEvent;
import org.dromara.quant.runtime.telemetry.StrategyPositionPerformanceHub;
import org.dromara.quant.runtime.telemetry.StrategyPositionReturnRate;
import org.dromara.quant.strategy.spi.StrategyPositionPerformancePolicy;
import org.dromara.quant.strategy.spi.StrategyProtectionPolicy;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * 持仓峰值收益率持久化及终端性能快照发布。
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyPositionPerformanceService {
    private final StrategyPositionStateService stateService;
    private final StrategyPositionPerformanceHub positionPerformanceHub;

    /** Returns true only when a new MARK-based rung was durably persisted by the combined update. */
    public boolean updateMaximumReturnRate(ActiveRuntime runtime, BigDecimal markPrice) {
        QuantStrategyPositionState state = runtime.state;
        QuantPosition position = runtime.position;
        if (state == null || position == null || state.getPositionId() == null || state.getPositionCycleKey() == null) {
            return false;
        }
        Integer leverage = state.getFrozenLeverage() != null ? state.getFrozenLeverage() : position.getLeverage();
        BigDecimal rate;
        var policy = StrategyPositionPerformancePolicy.resolve(runtime.plugin);
        var params = org.dromara.quant.util.QuantJsonMapper.readMapOrThrow(state.getStrategyParamsSnapshot());
        boolean markPeak = runtime.market.crossover() != null || policy.usesMarkPricePeak(params);
        if (markPeak) {
            // 冻结成本与阶梯判断一致。百分比保留精度，避免临界点四舍五入提前升阶。
            if ("OPEN".equals(state.getPendingAction()) || state.getEntryPrice() == null || leverage == null) {
                return false;
            }
            BigDecimal value = policy.positionPerformanceReturnRate(state.getDirection(), markPrice, state.getEntryPrice(), leverage, params);
            rate = value == null ? null : value.movePointRight(2);
        } else {
            rate = StrategyPositionReturnRate.calculate(position.getPositionSide(), position.getQuantity(), position.getEntryPrice(), markPrice, leverage);
        }
        if (rate == null) return false;
        BigDecimal peak = state.getMaximumReturnRate() == null ? BigDecimal.ZERO.max(rate) : state.getMaximumReturnRate().max(rate);
        boolean newPeak = state.getMaximumReturnRate() == null || peak.compareTo(state.getMaximumReturnRate()) > 0;
        var protection = org.dromara.quant.strategy.spi.StrategyProtectionPolicy.resolve(runtime.plugin);
        // This path is deliberately restricted to a completely identified, stable, active SINGLE cycle.
        // Pending actions and older CONTRACT_PRICE ladder versions retain their separate existing handling.
        if (markPeak && protection.supportsStepProtection(params) && state.getId() != null && state.getVersion() != null
            && ("SINGLE".equals(state.getLegKey()) || state.getLegKey() == null)
            && "OPEN".equals(state.getStatus()) && state.getPendingAction() == null
            && !runtime.isExitCoordinating() && !runtime.isStateRefreshRequired() && runtime.isPositionFactsReady()
            && !runtime.isPositionReconciling() && !StrategyRuntimePositionService.isExternalPosition(runtime, position)
            && !Boolean.TRUE.equals(state.getOtherRecoveryRequired()) && !Boolean.TRUE.equals(state.getUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            && markPrice != null && markPrice.signum() > 0) {
            boolean shortPosition = "SHORT".equals(state.getDirection());
            BigDecimal previousPrice = shortPosition ? state.getLowestPriceSinceEntry() : state.getHighestPriceSinceEntry();
            boolean newPrice = previousPrice == null || (shortPosition ? markPrice.compareTo(previousPrice) < 0 : markPrice.compareTo(previousPrice) > 0);
            int previousStep = state.getHighestStep() == null ? 0 : state.getHighestStep();
            int step = Math.max(previousStep, protection.stepFromMarkPeak(peak, params));
            if (!newPeak && !newPrice && step == previousStep
                && !runtime.maximumReturnRatePersistencePending && !runtime.extremaPersistencePending) return false;
            state.setMaximumReturnRate(peak);
            state.setHighestStep(step);
            if (newPrice) {
                if (shortPosition) state.setLowestPriceSinceEntry(markPrice);
                else state.setHighestPriceSinceEntry(markPrice);
            }
            runtime.maximumReturnRatePersistencePending = true;
            runtime.extremaPersistencePending = true;
            runtime.extremaPriceEventPending = true;
            // A prior failed write may have left a more favorable in-memory price than the current tick.
            BigDecimal favorable = shortPosition ? state.getLowestPriceSinceEntry() : state.getHighestPriceSinceEntry();
            try {
                if (stateService.updateSingleMarkPeak(state, favorable, peak, step) != 1) {
                    throw new StrategyPositionStateService.StateConflictException(state.getInstanceId());
                }
                runtime.maximumReturnRatePersistencePending = false;
                runtime.extremaPersistencePending = false;
                runtime.extremaPriceEventPending = false;
                publish(runtime, params);
                return step > previousStep;
            } catch (RuntimeException ex) {
                // The CAS may have failed against a newer position or its outcome may be unknown.
                // Preserve this cycle's in-memory extrema; do not dispatch a newly calculated protection until reconciled.
                runtime.requireStateRefresh();
                runtime.invalidatePositionFacts();
                runtime.clearReconciliationBackoff();
                log.warn("Single mark peak update requires state reconciliation instanceId={} positionId={} errorType={}",
                    runtime.instance.getId(), state.getPositionId(), ex.getClass().getSimpleName());
                return false;
            }
        }
        if (!newPeak && !runtime.maximumReturnRatePersistencePending) return false;
        state.setMaximumReturnRate(peak);
        try {
            int updated = stateService.updateMaximumReturnRate(state.getInstanceId(), state.getPositionId(), state.getPositionCycleKey(), peak);
            if (updated != 1) {
                runtime.maximumReturnRatePersistencePending = true;
                log.warn("持仓最大回报率未写入当前持仓周期，等待后续标记价重试 instanceId={} positionId={} symbol={}", runtime.instance.getId(), state.getPositionId(), runtime.symbol.getSymbol());
                return false;
            }
            runtime.maximumReturnRatePersistencePending = false;
            publish(runtime, params);
        } catch (RuntimeException ex) {
            runtime.maximumReturnRatePersistencePending = true;
            log.warn("持仓最大回报率持久化失败，保留内存峰值并等待新标记价重试 instanceId={} positionId={} errorType={}",
                runtime.instance.getId(), state.getPositionId(), ex.getClass().getSimpleName());
        }
        return false;
    }

    public void publish(ActiveRuntime runtime) {
        if (runtime.state == null) return;
        publish(runtime, org.dromara.quant.util.QuantJsonMapper.readMapOrThrow(runtime.state.getStrategyParamsSnapshot()));
    }

    private void publish(ActiveRuntime runtime, java.util.Map<String, Object> params) {
        if (positionPerformanceHub == null || runtime.state == null || runtime.credential == null || runtime.symbol == null) {
            return;
        }
        QuantStrategyPositionState state = runtime.state;
        BigDecimal favorablePrice = "SHORT".equalsIgnoreCase(state.getDirection())
            ? state.getLowestPriceSinceEntry() : state.getHighestPriceSinceEntry();
        BigDecimal ladderMaximumReturnRate = null;
        Integer displayedHighestStep = state.getHighestStep();
        var policy = StrategyPositionPerformancePolicy.resolve(runtime.plugin);
        if (policy.usesMarkPricePeak(params)) {
            ladderMaximumReturnRate = state.getMaximumReturnRate();
            var protection = StrategyProtectionPolicy.resolve(runtime.plugin);
            if (ladderMaximumReturnRate != null && !runtime.maximumReturnRatePersistencePending
                && !runtime.isStateRefreshRequired() && protection.supportsStepProtection(params)) {
                // Match the REST projection using a durable peak; do not mutate the execution state.
                try {
                    displayedHighestStep = Math.max(displayedHighestStep == null ? 0 : displayedHighestStep,
                        protection.stepFromMarkPeak(ladderMaximumReturnRate, params));
                } catch (IllegalArgumentException invalid) {
                    // A bad frozen ratio cannot turn a successful peak write into a persistence failure.
                }
            }
        } else if (state.getEntryPrice() != null && state.getEntryPrice().signum() > 0 && favorablePrice != null
            && state.getFrozenLeverage() != null && state.getFrozenLeverage() > 0) {
            BigDecimal performanceReturnRate = policy.positionPerformanceReturnRate(
                state.getDirection(), favorablePrice, state.getEntryPrice(), state.getFrozenLeverage(), params);
            ladderMaximumReturnRate = performanceReturnRate == null ? null
                : performanceReturnRate.max(BigDecimal.ZERO).multiply(BigDecimal.valueOf(100));
        }
        positionPerformanceHub.publish(new StrategyPositionPerformanceEvent(
            runtime.credential.getId(),
            runtime.instance.getId(),
            state.getPositionId(),
            state.getPositionCycleKey(),
            runtime.symbol.getSymbol(),
            runtime.strategy.getPluginCode(),
            state.getDirection(),
            state.getEntryPrice(),
            state.getInitialPositionQty(),
            state.getInitialMargin(),
            state.getHighestPriceSinceEntry(),
            state.getLowestPriceSinceEntry(),
            state.getMaximumReturnRate(),
            displayedHighestStep,                    // 14 highestStep
            state.getConfirmedProtectionStep(),        // 15 confirmedProtectionStep
            state.getFrozenLeverage(),                 // 16 frozenLeverage
            ladderMaximumReturnRate, // 17 ladderMaximumReturnRate
            state.getUpdatedAt()                       // 18 updatedAt
        ));
    //        positionPerformanceHub.publish(new StrategyPositionPerformanceEvent(runtime.credential.getId(), runtime.instance.getId(), state.getPositionId(), state.getPositionCycleKey(),
    //            runtime.symbol.getSymbol(), runtime.strategy.getPluginCode(), state.getDirection(), state.getEntryPrice(), state.getInitialPositionQty(), state.getInitialMargin(), state.getHighestPriceSinceEntry(),
    //            state.getLowestPriceSinceEntry(), state.getMaximumReturnRate()));
    }
}
