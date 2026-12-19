package org.dromara.quant.runtime.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * 根据已核验的账户持仓事实恢复策略持仓运行状态。
 */
@RequiredArgsConstructor
@Service
public class StrategyPositionStateRecoveryService {
    private final StrategyPositionStateService stateService;

    public QuantStrategyPositionState recover(Long instanceId, QuantPosition position,
                                               BigDecimal frozenStopLossRatio, String strategyParamsSnapshot) {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(instanceId);
        state.setPositionId(position.getId());
        state.setStatus("OPEN");
        state.setDirection(position.getPositionSide());
        state.setEntryPrice(position.getEntryPrice());
        state.setPositionQty(position.getQuantity());
        state.setInitialPositionQty(position.getQuantity());
        state.setInitialMargin(position.getMargin());
        state.setFrozenStopLossRatio(frozenStopLossRatio);
        state.setStrategyParamsSnapshot(strategyParamsSnapshot);
        state.setOtherRecoveryRequired(true);
        state.setOtherUnsafeRecovery(true);
        state.setRecoveryRequired(true);
        state.setUnsafeRecovery(true);
        state.setOpenedAt(null);
        stateService.save(state);
        stateService.updateOtherRecoveryState(state.getId(), true, true);
        return stateService.findByInstance(instanceId);
    }
}
