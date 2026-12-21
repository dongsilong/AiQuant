package org.dromara.quant.runtime.lifecycle;

import org.dromara.quant.runtime.coordination.StrategyRuntimeKeys;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.quant.strategy.StrategyRuntimeExtensionCoordinator;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.Objects;

/** Updates strategy-symbol admission state across nodes and local runtimes. */
@RequiredArgsConstructor
@Service
public class StrategySymbolRuntimeToggleService {
    private final RedissonClient redissonClient;
    private final QuantStrategySymbolMapper strategySymbolMapper;
    private final StrategyRuntimeExtensionCoordinator runtimeExtensionCoordinator;

    public void setRuntimeEnabled(Long strategySymbolId, boolean enabled, Collection<ActiveRuntime> activeRuntimes) {
        if (strategySymbolId == null) {
            throw new ServiceException("策略交易对绑定标识不能为空");
        }
        RLock distributedLock = redissonClient.getLock(StrategyRuntimeKeys.strategySymbolLock(strategySymbolId));
        distributedLock.lock();
        try {
            QuantStrategySymbol binding = strategySymbolMapper.selectById(strategySymbolId);
            if (binding == null) {
                throw new ServiceException("策略交易对绑定不存在");
            }
            boolean stateChanged = !Objects.equals(binding.getRuntimeEnabled(), enabled);
            binding.setRuntimeEnabled(enabled);
            if (stateChanged && strategySymbolMapper.updateById(binding) != 1) {
                throw new ServiceException("保存策略交易对运行状态失败");
            }
            runtimeExtensionCoordinator.setStrategySymbolRuntimeEnabled(strategySymbolId, enabled);
            activeRuntimes.stream()
                .filter(runtime -> runtime.strategySymbol != null && strategySymbolId.equals(runtime.strategySymbol.getId()))
                .forEach(runtime -> {
                    synchronized (runtime.entryDispatchLock) {
                        runtime.setRuntimeEnabled(enabled);
                        runtime.strategySymbol.setRuntimeEnabled(enabled);
                    }
                });
        } finally {
            if (distributedLock.isHeldByCurrentThread()) {
                distributedLock.unlock();
            }
        }
    }
}
