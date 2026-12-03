package org.dromara.quant.strategy.dualhedge.runtime.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * 原子持久化双开单腿的整仓平仓结果。
 */
@RequiredArgsConstructor
@Service
public class DualHedgeLegClosePersistenceService {
    private final QuantPositionMapper positionMapper;
    private final StrategyHedgeRoundService roundService;
    private final StrategyPositionStateService stateService;

    @Transactional(rollbackFor = Exception.class)
    public void persistClosed(QuantStrategyPositionState state, QuantPosition position) {
        if (state == null || position == null || state.getPositionId() == null
            || !state.getPositionId().equals(position.getId())
            || state.getInstanceId() == null || state.getStrategyCycleKey() == null
            || state.getStrategyCycleKey().isBlank()
            || !("LONG".equals(state.getLegKey()) || "SHORT".equals(state.getLegKey()))
            || !DualHedgePositionCycleKey.of(state.getStrategyCycleKey(), state.getLegKey())
                .equals(state.getPositionCycleKey())
            || position.getCredentialId() == null || position.getCredentialId() <= 0
            || position.getSymbol() == null || position.getSymbol().isBlank()
            || state.getDirection() == null || !state.getDirection().equalsIgnoreCase(position.getPositionSide())
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || position.getQuantity() == null || position.getQuantity().signum() <= 0
            || state.getPositionQty().compareTo(position.getQuantity()) != 0
            || !("OPEN".equalsIgnoreCase(state.getStatus()) || "CLOSING".equalsIgnoreCase(state.getStatus())
                || "EXIT_PENDING".equalsIgnoreCase(state.getStatus())
                    && state.getPendingAction() != null && state.getPendingIdempotencyKey() != null
                    && !state.getPendingIdempotencyKey().isBlank()
                    && state.getPendingOrderTime() != null
                    && state.getPendingTargetQuantity() != null
                    && state.getPendingTargetQuantity().compareTo(state.getPositionQty()) == 0)) {
            throw new IllegalStateException("双开腿整仓平仓持仓身份或周期不一致，拒绝提交关闭状态");
        }
        var round = roundService.findByRoundKey(state.getStrategyCycleKey());
        if (round == null || !state.getInstanceId().equals(round.getInstanceId())
            || !position.getCredentialId().equals(round.getCredentialId())
            || !position.getSymbol().equalsIgnoreCase(round.getSymbol())) {
            throw new IllegalStateException("双开腿整仓平仓轮次归属与本地持仓不一致，拒绝提交关闭状态");
        }
        position.setQuantity(BigDecimal.ZERO);
        position.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        if (positionMapper.updateById(position) != 1) {
            throw new IllegalStateException("双开腿本地持仓归零失败，拒绝推进轮次关闭状态");
        }
        roundService.markLegClosed(state.getStrategyCycleKey(), state.getLegKey());
        stateService.markClosed(state);
    }
}
