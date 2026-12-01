package org.dromara.quant.runtime;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.StrategyPositionRuntimeProjection;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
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
        return mapper.updateFillProjection(instanceId, legKey, cycleKey, quantity, entryPrice, realizedPnl) == 1;
    }
}
