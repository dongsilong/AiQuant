package org.dromara.quant.strategy.hedge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 将双向轮次的每条持仓腿绑定到可证明的持仓周期和成交事实。
 */
@Service
@RequiredArgsConstructor
public class QuantStrategyHedgePositionLinkService {

    public static final class PositionLinkConflictException extends IllegalStateException {
        public PositionLinkConflictException(Long roundId, String legKey, String reason) {
            super("双向策略持仓腿无法建立精确关联: roundId=" + roundId + ", legKey=" + legKey + ", reason=" + reason);
        }
    }

    private final QuantStrategyHedgeRoundMapper roundMapper;
    private final StrategyPositionStateService positionStateService;
    private final StrategyFillAllocationMapper fillAllocationMapper;
    private final QuantOrderMapper orderMapper;

    @Transactional(rollbackFor = Exception.class)
    public void attachConfirmedPosition(Long roundId, String legKey, Integer expectedVersion) {
        if (roundId == null || expectedVersion == null
            || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("双向策略持仓关联缺少轮次、版本或有效持仓腿");
        }

        QuantStrategyHedgeRound round = roundMapper.selectById(roundId);
        if (round == null || round.getInstanceId() == null || round.getStrategyId() == null
            || round.getCredentialId() == null || round.getSymbol() == null || round.getSymbol().isBlank()) {
            throw new PositionLinkConflictException(roundId, legKey, "轮次不存在或身份不完整");
        }

        boolean isLong = "LONG".equals(legKey);
        String legStatus = isLong ? round.getLongLegStatus() : round.getShortLegStatus();
        Long orderId = isLong ? round.getLongOrderId() : round.getShortOrderId();
        Long linkedPositionId = isLong ? round.getLongPositionId() : round.getShortPositionId();
        if (!"OPEN".equals(legStatus) || orderId == null || orderId <= 0) {
            throw new PositionLinkConflictException(roundId, legKey, "该腿尚无已确认开仓成交及订单身份");
        }

        QuantStrategyPositionState state = positionStateService.findByInstanceForUpdate(round.getInstanceId(), legKey);
        if (state == null || state.getPositionId() == null || state.getPositionCycleKey() == null
            || state.getPositionCycleKey().isBlank() || !"OPEN".equals(state.getStatus())
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || !legKey.equals(state.getDirection())) {
            throw new PositionLinkConflictException(roundId, legKey, "持仓状态缺少匹配的腿、周期键、持仓ID或有效持仓数量");
        }

        QuantOrder order = orderMapper.selectOne(new LambdaQueryWrapper<QuantOrder>()
            .eq(QuantOrder::getCredentialId, round.getCredentialId())
            .eq(QuantOrder::getSymbol, round.getSymbol())
            .eq(QuantOrder::getExchangeOrderId, orderId)
            .eq(QuantOrder::getStrategyId, round.getStrategyId())
            .eq(QuantOrder::getStrategyInstanceId, round.getInstanceId())
            .last("FOR UPDATE"));
        if (order == null || order.getExecutedQuantity() == null || order.getExecutedQuantity().signum() <= 0) {
            throw new PositionLinkConflictException(roundId, legKey, "无法锁定具有有效累计成交数量的本地订单");
        }

        List<Map<String, Object>> allocations = fillAllocationMapper.findAllocationsByOrder(
            round.getCredentialId(), round.getSymbol().toUpperCase(Locale.ROOT), orderId);
        if (allocations == null || allocations.isEmpty()) {
            throw new PositionLinkConflictException(roundId, legKey, "该订单没有可验证的成交分配事实");
        }
        BigDecimal allocatedQuantity = BigDecimal.ZERO;
        for (Map<String, Object> allocation : allocations) {
            if (!sameLong(allocation.get("credential_id"), round.getCredentialId())
                || !round.getSymbol().equalsIgnoreCase(stringValue(allocation.get("symbol")))
                || !sameLong(allocation.get("exchange_order_id"), orderId)
                || !sameLong(allocation.get("strategy_id"), round.getStrategyId())
                || !sameLong(allocation.get("strategy_instance_id"), round.getInstanceId())
                || !Objects.equals(allocation.get("position_side"), legKey)
                || !Objects.equals(allocation.get("fill_role"), "OPEN")
                || !Objects.equals(allocation.get("position_cycle_key"), state.getPositionCycleKey())
                || !(allocation.get("allocated_qty") instanceof BigDecimal quantity)
                || quantity.signum() <= 0) {
                throw new PositionLinkConflictException(roundId, legKey, "成交分配与凭证、策略、实例、订单、方向、开仓角色、周期键或成交数量冲突");
            }
            allocatedQuantity = allocatedQuantity.add(quantity);
        }

        if (allocatedQuantity.compareTo(order.getExecutedQuantity()) != 0) {
            throw new PositionLinkConflictException(roundId, legKey, "订单累计成交数量与已归属成交分配数量不一致");
        }

        if (linkedPositionId != null) {
            if (!linkedPositionId.equals(state.getPositionId())) {
                throw new PositionLinkConflictException(roundId, legKey, "轮次已绑定不同的持仓ID");
            }
            return;
        }
        if (!Objects.equals(round.getVersion(), expectedVersion)) {
            throw new PositionLinkConflictException(roundId, legKey, "轮次版本已变化且该腿尚未绑定持仓");
        }

        LocalDateTime now = LocalDateTime.now();
        int updated = isLong
            ? roundMapper.attachLongPosition(roundId, state.getPositionId(), orderId, expectedVersion, now)
            : roundMapper.attachShortPosition(roundId, state.getPositionId(), orderId, expectedVersion, now);
        if (updated != 1) {
            throw new QuantStrategyHedgeRoundService.RoundConflictException(roundId);
        }
    }

    private static boolean sameLong(Object actual, Long expected) {
        return actual instanceof Number number && Objects.equals(number.longValue(), expected);
    }

    private static String stringValue(Object value) {
        return value == null ? null : value.toString();
    }
}
