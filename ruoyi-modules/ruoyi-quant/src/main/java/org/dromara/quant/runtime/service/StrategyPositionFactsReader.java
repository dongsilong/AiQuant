package org.dromara.quant.runtime.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;

/**
 * 读取策略运行时对账所需的持仓事实快照。
 */
@RequiredArgsConstructor
@Service
public class StrategyPositionFactsReader {
    private final QuantPositionMapper positionMapper;

    public List<QuantPosition> loadBaseline(Long credentialId, String symbol) {
        return positionMapper.selectList(new LambdaQueryWrapper<QuantPosition>()
            .eq(QuantPosition::getCredentialId, credentialId)
            .eq(QuantPosition::getSymbol, symbol)).stream().map(position -> {
                QuantPosition copy = new QuantPosition();
                BeanUtils.copyProperties(position, copy);
                return copy;
            }).toList();
    }

    public QuantPosition loadReconciledPosition(String runMode, Long credentialId, String symbol,
                                                List<QuantPosition> baseline) {
        if ("PAPER".equalsIgnoreCase(runMode)) {
            List<QuantPosition> open = baseline.stream()
                .filter(position -> position.getQuantity() != null && position.getQuantity().signum() > 0)
                .toList();
            if (open.size() > 1) {
                throw new IllegalStateException("PAPER账户存在多个非零方向持仓，拒绝接管");
            }
            return open.isEmpty() ? null : open.get(0);
        }
        List<QuantPosition> open = positionMapper.selectList(new LambdaQueryWrapper<QuantPosition>()
            .eq(QuantPosition::getCredentialId, credentialId)
            .eq(QuantPosition::getSymbol, symbol)
            .gt(QuantPosition::getQuantity, BigDecimal.ZERO));
        if (open.size() > 1) {
            throw new IllegalStateException("同一凭证同一交易对存在多个非零持仓方向，拒绝接管");
        }
        return open.isEmpty() ? null : open.get(0);
    }
}
