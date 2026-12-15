package org.dromara.quant.strategy.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 策略交易对绑定的原子持久化。
 */
@Service
@RequiredArgsConstructor
public class StrategySymbolBindingPersistenceService {
    private final QuantStrategySymbolMapper symbolMapper;

    @Transactional(rollbackFor = Exception.class)
    public Set<Long> replace(Long strategyId, List<QuantStrategySymbol> items) {
        List<QuantStrategySymbol> existing = symbolMapper.selectList(new LambdaQueryWrapper<QuantStrategySymbol>()
            .eq(QuantStrategySymbol::getStrategyId, strategyId));
        Set<Long> incomingIds = items.stream().map(QuantStrategySymbol::getSymbolId).collect(Collectors.toSet());
        for (QuantStrategySymbol old : existing) {
            if (!incomingIds.contains(old.getSymbolId())) {
                symbolMapper.deleteById(old.getId());
            }
        }

        Set<Long> changedTradingSymbols = new HashSet<>();
        for (QuantStrategySymbol item : items) {
            QuantStrategySymbol old = existing.stream()
                .filter(existingItem -> Objects.equals(existingItem.getSymbolId(), item.getSymbolId()))
                .findFirst().orElse(null);
            if ("0".equals(item.getStatus()) && !Boolean.FALSE.equals(item.getRuntimeEnabled())
                && (old == null || !Objects.equals(old.getLeverage(), item.getLeverage())
                    || !Objects.equals(old.getMarginMode(), item.getMarginMode()))) {
                changedTradingSymbols.add(item.getSymbolId());
            }
            if (old == null) {
                item.setId(null);
                symbolMapper.insert(item);
            } else {
                item.setId(old.getId());
                symbolMapper.updateById(item);
            }
        }
        return Set.copyOf(changedTradingSymbols);
    }
}
