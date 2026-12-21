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

    public void updateMaximumReturnRate(ActiveRuntime runtime, BigDecimal markPrice) {
        QuantStrategyPositionState state = runtime.state;
        QuantPosition position = runtime.position;
        if (state == null || position == null || state.getPositionId() == null || state.getPositionCycleKey() == null) {
            return;
        }
        Integer leverage = state.getFrozenLeverage() != null ? state.getFrozenLeverage() : position.getLeverage();
        BigDecimal rate;
        if (runtime.market.crossover() != null) {
            // 冻结成本与阶梯判断一致。百分比保留精度，避免临界点四舍五入提前升阶。
            if ("OPEN".equals(state.getPendingAction()) || state.getEntryPrice() == null || leverage == null) {
                return;
            }
            rate = StrategyPositionPerformancePolicy.resolve(runtime.plugin)
                .positionPerformanceReturnRate(state.getDirection(), markPrice, state.getEntryPrice(), leverage).movePointRight(2);
        } else {
            rate = StrategyPositionReturnRate.calculate(position.getPositionSide(), position.getQuantity(), position.getEntryPrice(), markPrice, leverage);
        }
        if (rate == null) {
            return;
        }
        BigDecimal peak = state.getMaximumReturnRate() == null ? BigDecimal.ZERO.max(rate) : state.getMaximumReturnRate().max(rate);
        boolean newPeak = state.getMaximumReturnRate() == null || peak.compareTo(state.getMaximumReturnRate()) > 0;
        if (!newPeak && !runtime.maximumReturnRatePersistencePending) {
            return;
        }
        state.setMaximumReturnRate(peak);
        try {
            int updated = stateService.updateMaximumReturnRate(state.getInstanceId(), state.getPositionId(), state.getPositionCycleKey(), peak);
            if (updated != 1) {
                runtime.maximumReturnRatePersistencePending = true;
                log.warn("持仓最大回报率未写入当前持仓周期，等待后续标记价重试 instanceId={} positionId={} symbol={}", runtime.instance.getId(), state.getPositionId(), runtime.symbol.getSymbol());
                return;
            }
            runtime.maximumReturnRatePersistencePending = false;
            publish(runtime);
        } catch (RuntimeException ex) {
            runtime.maximumReturnRatePersistencePending = true;
            log.warn("持仓最大回报率持久化失败，保留内存峰值并等待新标记价重试 instanceId={} positionId={} errorType={}",
                runtime.instance.getId(), state.getPositionId(), ex.getClass().getSimpleName());
        }
    }

    public void publish(ActiveRuntime runtime) {
        if (positionPerformanceHub == null || runtime.state == null || runtime.credential == null || runtime.symbol == null) {
            return;
        }
        QuantStrategyPositionState state = runtime.state;
        BigDecimal favorablePrice = "SHORT".equalsIgnoreCase(state.getDirection())
            ? state.getLowestPriceSinceEntry() : state.getHighestPriceSinceEntry();
        BigDecimal ladderMaximumReturnRate = null;
        if (StrategyPositionPerformancePolicy.resolve(runtime.plugin).usesMarkPricePeak()) {
            ladderMaximumReturnRate = state.getMaximumReturnRate();
        } else if (state.getEntryPrice() != null && state.getEntryPrice().signum() > 0 && favorablePrice != null
            && state.getFrozenLeverage() != null && state.getFrozenLeverage() > 0) {
            BigDecimal performanceReturnRate = StrategyPositionPerformancePolicy.resolve(runtime.plugin).positionPerformanceReturnRate(
                state.getDirection(), favorablePrice, state.getEntryPrice(), state.getFrozenLeverage());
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
            state.getHighestStep(),                    // 14 highestStep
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
