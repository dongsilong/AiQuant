package org.dromara.quant.runtime;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.StrategyPositionRuntimeProjection;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * 将已核验的成交投影结果写入策略运行态持仓视图。
 */
@Component
@RequiredArgsConstructor
public class RuntimeStrategyPositionProjectionAdapter implements StrategyPositionRuntimeProjection {
    private final QuantStrategyPositionStateMapper mapper;

    @Override
    public boolean updateFillProjection(long instanceId, String legKey, String cycleKey,
                                        BigDecimal quantity, BigDecimal entryPrice, BigDecimal realizedPnl) {
        QuantStrategyPositionState state = mapper.selectOne(new LambdaQueryWrapper<QuantStrategyPositionState>()
            .eq(QuantStrategyPositionState::getInstanceId, instanceId)
            .eq(QuantStrategyPositionState::getLegKey, legKey));
        if (state == null || state.getVersion() == null) {
            return false;
        }
        return mapper.updateFillProjection(instanceId, legKey, cycleKey, quantity, entryPrice, realizedPnl,
            state.getVersion()) == 1;
    }

    @Override
    public String currentCycleKey(long instanceId, String legKey, BigDecimal expectedQuantity, BigDecimal expectedEntryPrice) {
        QuantStrategyPositionState state = mapper.selectOne(new LambdaQueryWrapper<QuantStrategyPositionState>()
            .eq(QuantStrategyPositionState::getInstanceId, instanceId)
            .eq(QuantStrategyPositionState::getLegKey, legKey));
        if (state == null || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || state.getPositionQty() == null || state.getStatus() == null || expectedQuantity == null) {
            return null;
        }
        if (expectedQuantity.signum() == 0) {
            return null;
        }
        if (!java.util.Set.of("OPEN", "OPEN_PENDING", "EXIT_PENDING").contains(state.getStatus().toUpperCase(java.util.Locale.ROOT))
            || state.getPositionQty().compareTo(expectedQuantity.setScale(16, java.math.RoundingMode.HALF_UP)) != 0
            || state.getEntryPrice() == null || expectedEntryPrice == null
            || state.getEntryPrice().subtract(expectedEntryPrice).abs().compareTo(new BigDecimal("0.00000001")) > 0) {
            return null;
        }
        return state.getPositionCycleKey();
    }

    @Override
    public boolean isFlat(long instanceId, String legKey) {
        QuantStrategyPositionState state = mapper.selectOne(new LambdaQueryWrapper<QuantStrategyPositionState>()
            .eq(QuantStrategyPositionState::getInstanceId, instanceId)
            .eq(QuantStrategyPositionState::getLegKey, legKey));
        return state != null && "CLOSED".equalsIgnoreCase(state.getStatus())
            && state.getPositionQty() != null && state.getPositionQty().signum() == 0;
    }
}
