package org.dromara.quant.strategy.dualhedge.hedge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.ConfirmedOpenExecution;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 将双向轮次的每条持仓腿绑定到可证明的账户持仓快照和成交事实。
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
    private final DualHedgePositionStateService hedgePositionStateService;
    private final StrategyFillAllocationMapper fillAllocationMapper;
    private final QuantOrderMapper orderMapper;
    private final QuantPositionMapper positionMapper;
    private final QuantSymbolMapper symbolMapper;
    private final QuantCredentialMapper credentialMapper;

    @Transactional(rollbackFor = Exception.class)
    public ConfirmedOpenExecution attachConfirmedPosition(Long roundId, String legKey, Integer expectedVersion) {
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
        String idempotencyKey = isLong ? round.getLongIdempotencyKey() : round.getShortIdempotencyKey();
        String clientOrderId = isLong ? round.getLongClientOrderId() : round.getShortClientOrderId();
        if (!"OPEN".equals(legStatus) || orderId == null || orderId <= 0
            || idempotencyKey == null || clientOrderId == null || clientOrderId.isBlank()) {
            throw new PositionLinkConflictException(roundId, legKey, "该腿尚无已确认开仓成交及完整订单身份");
        }

        QuantStrategyPositionState state = positionStateService.findByInstanceForUpdate(round.getInstanceId(), legKey);
        if (state == null || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || !legKey.equals(state.getDirection()) || state.getPositionQty() == null
            || state.getPositionQty().signum() <= 0) {
            throw new PositionLinkConflictException(roundId, legKey, "策略持仓状态缺少匹配的腿、周期键或有效数量");
        }
        boolean openPending = "OPEN_PENDING".equals(state.getStatus())
            && "OPEN".equals(state.getPendingAction()) && state.getPositionId() == null
            && idempotencyKey.equals(state.getPendingIdempotencyKey())
            && clientOrderId.equals(state.getPendingClientOrderId());
        boolean alreadyOpen = "OPEN".equals(state.getStatus()) && state.getPositionId() != null
            && state.getPendingAction() == null;
        if (!openPending && !alreadyOpen) {
            throw new PositionLinkConflictException(roundId, legKey, "策略持仓状态不处于匹配的待确认开仓或已确认状态");
        }

        QuantOrder order = orderMapper.selectOne(new LambdaQueryWrapper<QuantOrder>()
            .eq(QuantOrder::getCredentialId, round.getCredentialId())
            .eq(QuantOrder::getSymbol, round.getSymbol())
            .eq(QuantOrder::getExchangeOrderId, orderId)
            .eq(QuantOrder::getStrategyId, round.getStrategyId())
            .eq(QuantOrder::getStrategyInstanceId, round.getInstanceId())
            .eq(QuantOrder::getPositionSide, legKey)
            .last("FOR UPDATE"));
        if (order == null || !Objects.equals(orderId, order.getExchangeOrderId())
            || !clientOrderId.equals(order.getClientOrderId())
            || !List.of("FILLED", "CANCELED", "EXPIRED").contains(
                order.getStatus() == null ? "" : order.getStatus().toUpperCase(Locale.ROOT))
            || order.getExecutedQuantity() == null || order.getExecutedQuantity().signum() <= 0) {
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

        QuantPosition position = positionMapper.selectOne(new LambdaQueryWrapper<QuantPosition>()
            .eq(QuantPosition::getCredentialId, round.getCredentialId())
            .eq(QuantPosition::getSymbol, round.getSymbol().toUpperCase(Locale.ROOT))
            .eq(QuantPosition::getPositionSide, legKey)
            .last("FOR UPDATE"));
        if (position == null || position.getId() == null || position.getId() <= 0
            || !Objects.equals(position.getCredentialId(), round.getCredentialId())
            || !round.getSymbol().equalsIgnoreCase(position.getSymbol())
            || !legKey.equals(position.getPositionSide())
            || position.getQuantity() == null || position.getQuantity().signum() <= 0
            || position.getEntryPrice() == null || position.getEntryPrice().signum() <= 0) {
            throw new PositionLinkConflictException(roundId, legKey, "账户持仓快照尚未就绪或身份字段不完整，等待后续恢复核实");
        }
        if (position.getQuantity().compareTo(allocatedQuantity) != 0) {
            throw new PositionLinkConflictException(roundId, legKey, "账户聚合持仓数量与当前策略腿成交分配数量不一致，拒绝错误认领");
        }
        if (linkedPositionId != null && !linkedPositionId.equals(position.getId())) {
            throw new PositionLinkConflictException(roundId, legKey, "轮次已绑定不同的账户持仓快照ID");
        }

        BigDecimal firstTakeProfitTarget = state.getFirstTakeProfitTargetQty();
        boolean firstTakeProfitTargetInitialized = false;
        if (firstTakeProfitTarget == null) {
            QuantSymbol symbolRule = symbolMapper.selectOne(new LambdaQueryWrapper<QuantSymbol>()
                .eq(QuantSymbol::getSymbol, round.getSymbol().toUpperCase(Locale.ROOT)));
            BigDecimal marketStep = symbolRule == null ? null : symbolRule.getMarketQuantityStep();
            if (symbolRule == null || !"0".equals(symbolRule.getStatus())
                || !"TRADING".equalsIgnoreCase(symbolRule.getExchangeStatus())
                || marketStep == null || marketStep.signum() <= 0) {
                throw new PositionLinkConflictException(roundId, legKey, "交易对缺少有效市价数量步进，无法初始化首次止盈数量");
            }
            firstTakeProfitTarget = allocatedQuantity.multiply(new BigDecimal("0.5"))
                .divide(marketStep, 0, RoundingMode.DOWN).multiply(marketStep);
            if (firstTakeProfitTarget.compareTo(allocatedQuantity) > 0) {
                throw new PositionLinkConflictException(roundId, legKey, "初始持仓数量按市价步进规范化后无法形成有效首次止盈数量");
            }
            state.setFirstTakeProfitTargetQty(firstTakeProfitTarget);
            firstTakeProfitTargetInitialized = true;
        } else if (firstTakeProfitTarget.signum() < 0
            || firstTakeProfitTarget.compareTo(allocatedQuantity) > 0) {
            throw new PositionLinkConflictException(roundId, legKey, "已冻结首次止盈目标数量与初始成交数量冲突");
        }

        if (openPending) {
            state = hedgePositionStateService.confirmHedgeLegOpen(state, legKey, idempotencyKey, clientOrderId,
                orderId, position.getId(), allocatedQuantity, position.getEntryPrice());
        } else if (firstTakeProfitTargetInitialized) {
            positionStateService.save(state);
        }
        if (!openPending && (!position.getId().equals(state.getPositionId())
            || state.getPositionQty().compareTo(allocatedQuantity) != 0
            || state.getEntryPrice() == null || state.getEntryPrice().compareTo(position.getEntryPrice()) != 0)) {
            throw new PositionLinkConflictException(roundId, legKey, "已确认策略持仓与账户持仓快照不一致");
        }

        if (linkedPositionId != null) {
            return confirmedOpenExecution(round, legKey, idempotencyKey, order, position);
        }
        if (!Objects.equals(round.getVersion(), expectedVersion)) {
            throw new PositionLinkConflictException(roundId, legKey, "轮次版本已变化且该腿尚未绑定持仓");
        }

        LocalDateTime now = LocalDateTime.now();
        int updated = isLong
            ? roundMapper.attachLongPosition(roundId, position.getId(), orderId, expectedVersion, now)
            : roundMapper.attachShortPosition(roundId, position.getId(), orderId, expectedVersion, now);
        if (updated != 1) {
            throw new QuantStrategyHedgeRoundService.RoundConflictException(roundId);
        }
        return confirmedOpenExecution(round, legKey, idempotencyKey, order, position);
    }

    private ConfirmedOpenExecution confirmedOpenExecution(QuantStrategyHedgeRound round, String legKey,
                                                            String idempotencyKey, QuantOrder order,
                                                            QuantPosition position) {
        QuantCredential credential = credentialMapper.selectById(round.getCredentialId());
        if (credential == null || credential.getRunMode() == null || credential.getRunMode().isBlank()
            || order.getClientOrderId() == null || order.getClientOrderId().isBlank()
            || order.getStatus() == null || order.getStatus().isBlank()) {
            throw new PositionLinkConflictException(round.getId(), legKey, "已确认开仓事实缺少凭证运行模式或终态订单身份");
        }
        String runMode = credential.getRunMode().toUpperCase(Locale.ROOT);
        ConfirmedOpenExecution.Source source = "FILLED".equalsIgnoreCase(order.getStatus())
            ? ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER
            : ConfirmedOpenExecution.Source.EXCHANGE_TERMINAL_PARTIAL_ORDER;
        return new ConfirmedOpenExecution(round.getCredentialId(), round.getStrategyId(), round.getInstanceId(),
            position.getId(), idempotencyKey, round.getSymbol(), legKey, runMode,
            order.getExecutedQuantity(), order.getAveragePrice(), position.getQuantity(), position.getEntryPrice(),
            Instant.now(), order.getExchangeOrderId(), order.getClientOrderId(), source);
    }

    private static boolean sameLong(Object actual, Long expected) {
        return actual instanceof Number number && Objects.equals(number.longValue(), expected);
    }

    private static String stringValue(Object value) {
        return value == null ? null : value.toString();
    }
}
