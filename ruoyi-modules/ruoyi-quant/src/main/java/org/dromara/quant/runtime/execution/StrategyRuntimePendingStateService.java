package org.dromara.quant.runtime.execution;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.protection.PositionProtectionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.spi.StrategyPositionLifecyclePolicy;
import org.dromara.quant.runtime.market.StrategyRuntimeContextService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Map;
import java.util.function.Supplier;

/** Persists pending open and exit intents before execution dispatch. */
@RequiredArgsConstructor
@Service
public class StrategyRuntimePendingStateService {
    private final StrategyPositionStateService stateService;

    public QuantStrategyPositionState prepareOpen(ActiveRuntime runtime, String direction, BigDecimal quantity,
                                             BigDecimal price, Instant klineOpenTime, String idempotencyKey,
                                             Supplier<BigDecimal> hardStopRatio) {
        QuantStrategyPositionState state = runtime.state == null ? new QuantStrategyPositionState() : runtime.state;
        state.setInstanceId(runtime.instance.getId());
        runtime.protection.invalidateEntryCleanup();
        state.setPositionId(null);
        StrategyPositionLifecyclePolicy lifecyclePolicy = StrategyPositionLifecyclePolicy.resolve(runtime.plugin);
        int leverage = runtime.strategySymbol.getLeverage() == null
            ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        PositionProtectionState.startCycle(state, leverage, runtime.strategySymbol.getStopLossRatio(), price);
        stateService.resetClosedMaximumReturnRate(runtime.instance.getId());
        runtime.protection.clearTarget();
        runtime.protection.setPartialOpenVerified(false);
        state.setStatus("OPEN_PENDING");
        state.setDirection(direction);
        state.setEntryPrice(price);
        state.setPositionQty(quantity);
        state.setInitialPositionQty(quantity);
        state.setMaximumReturnRate(BigDecimal.ZERO);
        runtime.maximumReturnRatePersistencePending = false;
        state.setInitialMargin(price.multiply(quantity).divide(BigDecimal.valueOf(Math.max(1, leverage)), 16, RoundingMode.HALF_UP));
        Map<String, Object> snapshotParams = lifecyclePolicy.snapshotPositionParams(runtime.params,
            runtime.strategySymbol.getStopLossRatio(), runtime.strategy.getDefaultStopLossRatio());
        state.setStrategyParamsSnapshot(StrategyRuntimeContextService.writeParams(snapshotParams));
        BigDecimal frozenStopLossRatio = lifecyclePolicy.frozenStopLossRatio(snapshotParams);
        state.setFrozenStopLossRatio(frozenStopLossRatio == null ? hardStopRatio.get() : frozenStopLossRatio);
        state.setPendingAction("OPEN");
        state.setPendingIdempotencyKey(idempotencyKey);
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setPendingNotFoundConfirmations(0);
        state.setRecoveryRequired(Boolean.TRUE.equals(state.getProtectionRecoveryRequired()));
        state.setUnsafeRecovery(Boolean.TRUE.equals(state.getProtectionUnsafeRecovery()));
        stateService.save(state);
        stateService.updateOtherRecoveryState(state.getId(), false, false);
        return state;
    }

    QuantStrategyPositionState prepareExit(ActiveRuntime runtime, String type, BigDecimal quantity,
                                            Instant klineOpenTime, String idempotencyKey) {
        QuantStrategyPositionState state = runtime.state == null ? new QuantStrategyPositionState() : runtime.state;
        state.setInstanceId(runtime.instance.getId());
        state.setStatus("EXIT_PENDING");
        state.setPositionId(runtime.position.getId());
        state.setDirection(runtime.position.getPositionSide());
        state.setPositionQty(runtime.position.getQuantity());
        state.setPendingAction(type);
        state.setPendingIdempotencyKey(idempotencyKey);
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setPendingNotFoundConfirmations(0);
        stateService.save(state);
        return state;
    }
}
