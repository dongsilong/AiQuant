package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * 双向策略持仓腿的状态转换。
 *
 * <p>通用持仓状态查询和持久化仍由 StrategyPositionStateService 提供；
 * 双腿开仓确认、平仓预留和结算规则只属于双向策略。</p>
 */
@RequiredArgsConstructor
@Service
public class DualHedgePositionStateService {
    private final StrategyPositionStateService positionStateService;
    private final QuantStrategyPositionStateMapper mapper;

    private static String normalizeLegKey(String legKey) {
        if (!"LONG".equals(legKey) && !"SHORT".equals(legKey)) {
            throw new IllegalArgumentException("不支持的双腿持仓身份: " + legKey);
        }
        return legKey;
    }

    public QuantStrategyPositionState confirmHedgeLegOpen(QuantStrategyPositionState state,
            String legKey, String idempotencyKey, String clientOrderId, Long exchangeOrderId,
            Long positionId, BigDecimal actualQuantity, BigDecimal entryPrice) {
        String normalizedLegKey = normalizeLegKey(legKey);
        if (state == null || state.getId() == null || state.getInstanceId() == null
            || !("LONG".equals(normalizedLegKey) || "SHORT".equals(normalizedLegKey))
            || !normalizedLegKey.equals(state.getLegKey()) || !normalizedLegKey.equals(state.getDirection())
            || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()
            || exchangeOrderId == null || exchangeOrderId <= 0
            || positionId == null || positionId <= 0
            || actualQuantity == null || actualQuantity.signum() <= 0
            || entryPrice == null || entryPrice.signum() <= 0) {
            throw new IllegalArgumentException("双腿开仓成交确认缺少有效的持仓、周期或订单事实");
        }

        if ("OPEN".equals(state.getStatus())) {
            if (positionId.equals(state.getPositionId()) && state.getPendingAction() == null
                && state.getPositionQty() != null && state.getPositionQty().compareTo(actualQuantity) == 0
                && state.getEntryPrice() != null && state.getEntryPrice().compareTo(entryPrice) == 0) {
                return state;
            }
            throw new IllegalStateException("双腿开仓状态已确认但持仓身份或成交数量不一致");
        }
        if (!"OPEN_PENDING".equals(state.getStatus()) || !"OPEN".equals(state.getPendingAction())
            || state.getPositionId() != null
            || !idempotencyKey.equals(state.getPendingIdempotencyKey())
            || !clientOrderId.equals(state.getPendingClientOrderId())
            || (state.getPendingOrderId() != null && !exchangeOrderId.equals(state.getPendingOrderId()))
            || state.getVersion() == null) {
            throw new IllegalStateException("双腿开仓待确认状态与订单幂等身份不匹配");
        }

        state.setPositionId(positionId);
        state.setStatus("OPEN");
        state.setEntryPrice(entryPrice);
        state.setPositionQty(actualQuantity);
        state.setInitialPositionQty(actualQuantity);
        state.setHighestPriceSinceEntry(entryPrice);
        state.setLowestPriceSinceEntry(entryPrice);
        state.setPendingAction(null);
        state.setPendingIdempotencyKey(null);
        state.setPendingClientOrderId(null);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(null);
        state.setOpenedAt(LocalDateTime.now(ZoneOffset.UTC));
        save(state);
        return state;
    }

    public QuantStrategyPositionState reserveHedgeLegClose(Long instanceId, String legKey, Long positionId, String cycleKey,
                                                           BigDecimal targetQuantity, String idempotencyKey, String clientOrderId) {
        return reserveHedgeLegClose(instanceId, legKey, positionId, cycleKey, targetQuantity, idempotencyKey,
            clientOrderId, "CLOSE");
    }

    public QuantStrategyPositionState settleConfirmedHedgeLegClose(Long instanceId, String legKey, Long positionId,
            String cycleKey, String idempotencyKey, String clientOrderId, BigDecimal remainingQuantity) {
        return settleConfirmedHedgeLegClose(instanceId, legKey, positionId, cycleKey, idempotencyKey,
            clientOrderId, remainingQuantity, "CLOSE", BigDecimal.ZERO);
    }
}
