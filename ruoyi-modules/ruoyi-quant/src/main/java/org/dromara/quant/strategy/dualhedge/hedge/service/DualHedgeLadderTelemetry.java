package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.telemetry.StrategyPositionPerformanceEvent;
import org.dromara.quant.runtime.telemetry.StrategyPositionPerformanceHub;

/** Publish only already persisted ladder facts. No order or account access. */
final class DualHedgeLadderTelemetry {
    private DualHedgeLadderTelemetry() {}

    static void publish(StrategyPositionPerformanceHub hub, Long credentialId, String symbol,
                        QuantStrategyPositionState state) {
        if (hub == null || state == null) return;
        hub.publish(StrategyPositionPerformanceEvent.builder()
            .credentialId(credentialId).instanceId(state.getInstanceId()).positionId(state.getPositionId())
            .positionCycleKey(state.getPositionCycleKey()).symbol(symbol).pluginCode("dual_hedge_slope")
            .direction(state.getDirection()).entryPrice(state.getEntryPrice()).initialPositionQty(state.getInitialPositionQty())
            .initialMargin(state.getInitialMargin()).highestPriceSinceEntry(state.getHighestPriceSinceEntry())
            .lowestPriceSinceEntry(state.getLowestPriceSinceEntry()).maximumReturnRate(state.getMaximumReturnRate())
            .ladderMaximumReturnRate(state.getMaximumReturnRate()).highestStep(state.getHighestStep())
            .confirmedProtectionStep(state.getConfirmedProtectionStep()).frozenLeverage(state.getFrozenLeverage())
            .updatedAt(state.getUpdatedAt()).build());
    }
}
