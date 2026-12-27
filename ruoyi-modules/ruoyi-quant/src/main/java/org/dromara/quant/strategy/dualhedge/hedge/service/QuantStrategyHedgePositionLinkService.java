package org.dromara.quant.strategy.dualhedge.hedge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.ConfirmedOpenExecution;
import org.dromara.quant.execution.ConfirmedOpenPosition;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.exchange.ExchangeGateway;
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

    record MissingCloseFill(String cycleKey, BigDecimal quantity) {}

    public static final class PositionLinkConflictException extends IllegalStateException {
        private final MissingCloseFill missingCloseFill;

        public PositionLinkConflictException(Long roundId, String legKey, String reason) {
            this(roundId, legKey, reason, null);
        }

        PositionLinkConflictException(Long roundId, String legKey, String reason, MissingCloseFill missingCloseFill) {
            super("双向策略持仓腿无法建立精确关联: roundId=" + roundId + ", legKey=" + legKey + ", reason=" + reason);
            this.missingCloseFill = missingCloseFill;
        }

        MissingCloseFill missingCloseFill() {
            return missingCloseFill;
        }
    }

    private final QuantStrategyHedgeRoundMapper roundMapper;
    private final StrategyPositionStateService positionStateService;
    private final DualHedgePositionStateService hedgePositionStateService;
    private final StrategyFillAllocationMapper fillAllocationMapper;
    private final QuantOrderMapper orderMapper;
    private final QuantPositionMapper positionMapper;
    private final QuantSymbolMapper symbolMapper;

    private record VerifiedOpenFill(QuantOrder order, BigDecimal allocatedQuantity, LocalDateTime lastFillAt) {
    }

    @Transactional(rollbackFor = Exception.class)
    public ConfirmedOpenPosition attachConfirmedPosition(Long roundId, String legKey, Integer expectedVersion) {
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

        VerifiedOpenFill verifiedOpenFill = requireVerifiedOpenFill(round, legKey, state, orderId, clientOrderId);
        QuantOrder order = verifiedOpenFill.order();
        BigDecimal allocatedQuantity = verifiedOpenFill.allocatedQuantity();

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
        boolean recoveringReducedPosition = position.getQuantity().compareTo(allocatedQuantity) != 0;
        if (recoveringReducedPosition) {
            requireExactReducedPosition(round, legKey, state, orderId, linkedPositionId,
                openPending, position, allocatedQuantity);
        }
        if (linkedPositionId != null && !linkedPositionId.equals(position.getId())) {
            throw new PositionLinkConflictException(roundId, legKey, "轮次已绑定不同的账户持仓快照ID");
        }

        BigDecimal firstTakeProfitTarget = state.getFirstTakeProfitTargetQty();
        boolean firstTakeProfitTargetInitialized = false;
        if (firstTakeProfitTarget == null) {
            if (DualHedgeFirstProfitPolicy.enabled(round.getStrategyParamsSnapshot())
                != DualHedgeFirstProfitPolicy.enabled(state.getStrategyParamsSnapshot())) {
                throw new PositionLinkConflictException(roundId, legKey, "Frozen first-profit quantity policy does not match the leg");
            }
            firstTakeProfitTarget = DualHedgeFirstProfitPolicy.target(round.getStrategyParamsSnapshot(), round.getSymbol(),
                legKey, allocatedQuantity, position.getEntryPrice(), round.getLeverage());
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
            }
            if (firstTakeProfitTarget.compareTo(allocatedQuantity) > 0) {
                throw new PositionLinkConflictException(roundId, legKey, "初始持仓数量按市价步进规范化后无法形成有效首次止盈数量");
            }
            firstTakeProfitTargetInitialized = true;
        } else if (firstTakeProfitTarget.signum() < 0
            || firstTakeProfitTarget.compareTo(allocatedQuantity) > 0) {
            throw new PositionLinkConflictException(roundId, legKey, "已冻结首次止盈目标数量与初始成交数量冲突");
        }

        if (recoveringReducedPosition) {
            BigDecimal firstExecuted = state.getFirstTakeProfitExecutedQty() == null
                ? BigDecimal.ZERO : state.getFirstTakeProfitExecutedQty();
            if (firstExecuted.signum() < 0 || firstExecuted.compareTo(firstTakeProfitTarget) > 0
                || !Boolean.TRUE.equals(state.getFirstTakeProfitTriggered())
                    && firstTakeProfitTarget.subtract(firstExecuted).compareTo(position.getQuantity()) > 0) {
                throw new PositionLinkConflictException(roundId, legKey,
                    "已核验同周期净持仓，但冻结首次止盈状态不兼容，禁止猜测止盈完成或修改预定数量");
            }
        }

        if (firstTakeProfitTargetInitialized) {
            state.setFirstTakeProfitTargetQty(firstTakeProfitTarget);
            if (firstTakeProfitTarget.signum() == 0 && DualHedgeFirstProfitPolicy.enabled(round.getStrategyParamsSnapshot())) {
                DualHedgeFirstProfitPolicy.freezeWholePositionDecision(state);
            }
        }
        if (openPending) {
            if (verifiedOpenFill.lastFillAt() != null) state.setOpenedAt(verifiedOpenFill.lastFillAt());
            if (recoveringReducedPosition) {
                state = hedgePositionStateService.confirmHedgeLegOpenWithVerifiedRemainder(state, legKey,
                    idempotencyKey, clientOrderId, orderId, position.getId(), allocatedQuantity,
                    position.getQuantity(), position.getEntryPrice());
            } else {
                state = hedgePositionStateService.confirmHedgeLegOpen(state, legKey, idempotencyKey, clientOrderId,
                    orderId, position.getId(), allocatedQuantity, position.getEntryPrice());
            }
        } else if (firstTakeProfitTargetInitialized) {
            positionStateService.save(state);
        }
        if (!openPending && (!position.getId().equals(state.getPositionId())
            || state.getPositionQty().compareTo(position.getQuantity()) != 0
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
        var linked = confirmedOpenExecution(round, legKey, idempotencyKey, order, position);
        String timingMode = org.dromara.quant.execution.TradeTimingTelemetry.scopedMode(round.getCredentialId());
        if (org.dromara.quant.execution.TradeTimingTelemetry.enabled(timingMode) && state != null
            && state.getPositionCycleKey() != null && !state.getPositionCycleKey().isBlank()) {
            Long linkedId = position.getId();
            String committedCycle = state.getPositionCycleKey();
            Long instanceId = round.getInstanceId();
            org.dromara.quant.execution.TradeTimingTelemetry.afterCommit(timingMode,() ->
                org.dromara.quant.execution.TradeTimingTelemetry.stage(timingMode,"OPEN_POSITION_LINK_COMMITTED",
                    instanceId, roundId, legKey, linkedId, committedCycle, null, clientOrderId, orderId, null));
        }
        return linked;
    }


    /**
     * 已归属的减仓可以发生在轮次重新关联之前。只接受原开仓订单构成该周期全部
     * OPEN、且持久化 CLOSE 恰好解释新鲜账户快照差额的情形，不补造任何成交。
     */
    private void requireExactReducedPosition(QuantStrategyHedgeRound round, String legKey,
            QuantStrategyPositionState state, Long orderId, Long linkedPositionId, boolean openPending,
            QuantPosition position, BigDecimal allocatedQuantity) {
        BigDecimal snapshotQuantity = position.getQuantity();
        BigDecimal cycleOpenQuantity = null;
        BigDecimal cycleCloseQuantity = null;
        Number invalidRoleCount = null;
        boolean unlinkedPending = openPending && linkedPositionId == null
            && (state.getPendingOrderId() == null || orderId.equals(state.getPendingOrderId()));
        boolean alreadyConsistent = !openPending && position.getId().equals(state.getPositionId())
            && (linkedPositionId == null || position.getId().equals(linkedPositionId))
            && state.getPositionQty().compareTo(snapshotQuantity) == 0
            && state.getInitialPositionQty() != null
            && state.getInitialPositionQty().compareTo(allocatedQuantity) == 0;
        if (snapshotQuantity.compareTo(allocatedQuantity) < 0 && (unlinkedPending || alreadyConsistent)
            && legKey.equals(state.getLegKey())
            && !Boolean.TRUE.equals(state.getRecoveryRequired()) && !Boolean.TRUE.equals(state.getUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getOtherRecoveryRequired()) && !Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getProtectionRecoveryRequired()) && !Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())) {
            Map<String, Object> cycleFills = fillAllocationMapper.summarizeHedgePositionCycleFills(
                round.getCredentialId(), round.getStrategyId(), round.getInstanceId(),
                round.getSymbol().toUpperCase(Locale.ROOT), legKey, state.getPositionCycleKey());
            if (cycleFills != null) {
                cycleOpenQuantity = cycleQuantity(cycleFills.get("open_qty"));
                cycleCloseQuantity = cycleQuantity(cycleFills.get("close_qty"));
                invalidRoleCount = cycleFills.get("invalid_role_count") instanceof Number count ? count : null;
                if (invalidRoleCount != null && invalidRoleCount.longValue() == 0
                    && cycleOpenQuantity != null && cycleOpenQuantity.compareTo(allocatedQuantity) == 0
                    && cycleCloseQuantity != null && cycleCloseQuantity.signum() > 0
                    && cycleOpenQuantity.subtract(cycleCloseQuantity).compareTo(snapshotQuantity) == 0) {
                    return;
                }
            }
        }
        BigDecimal missing = unlinkedPending && invalidRoleCount != null && invalidRoleCount.longValue() == 0
            && cycleOpenQuantity != null && cycleOpenQuantity.compareTo(allocatedQuantity) == 0
            && cycleCloseQuantity != null
            ? cycleOpenQuantity.subtract(cycleCloseQuantity).subtract(snapshotQuantity) : null;
        throw new PositionLinkConflictException(round.getId(), legKey,
            "账户聚合持仓数量与当前策略腿成交分配数量不一致，且无完整同周期减仓证据，拒绝错误认领"
                + "; symbol=" + round.getSymbol() + "; orderId=" + orderId
                + "; positionId=" + position.getId() + "; cycleKey=" + state.getPositionCycleKey()
                + "; snapshotQty=" + snapshotQuantity.toPlainString()
                + "; allocatedOpenQty=" + allocatedQuantity.toPlainString()
                + "; cycleOpenQty=" + cycleOpenQuantity + "; cycleCloseQty=" + cycleCloseQuantity
                + "; invalidRoleCount=" + invalidRoleCount,
            missing != null && missing.signum() > 0 ? new MissingCloseFill(state.getPositionCycleKey(), missing) : null);
    }

    /**
     * 订单恢复已确认、但当前周期没有绑定持仓ID时，按账户空仓快照收敛已退出的历史开仓腿。
     * 仅使用原开仓身份与成交分配建立历史关联，不生成平仓成交归属。
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean reconcileConfirmedFlatOpenPosition(Long roundId, String legKey, Integer expectedVersion,
            List<ExchangeGateway.PositionSnapshot> snapshots) {
        if (roundId == null || expectedVersion == null
            || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("双向策略空仓开仓腿恢复缺少轮次、版本或持仓方向");
        }
        QuantStrategyHedgeRound round = roundMapper.findByIdForUpdate(roundId);
        if (round == null || round.getVersion() == null || !expectedVersion.equals(round.getVersion())
            || round.getInstanceId() == null || round.getStrategyId() == null
            || round.getCredentialId() == null || round.getSymbol() == null || round.getSymbol().isBlank()) {
            throw new PositionLinkConflictException(roundId, legKey, "轮次身份或版本已变化");
        }
        boolean isLong = "LONG".equals(legKey);
        String legStatus = isLong ? round.getLongLegStatus() : round.getShortLegStatus();
        Long orderId = isLong ? round.getLongOrderId() : round.getShortOrderId();
        Long linkedPositionId = isLong ? round.getLongPositionId() : round.getShortPositionId();
        String idempotencyKey = isLong ? round.getLongIdempotencyKey() : round.getShortIdempotencyKey();
        String clientOrderId = isLong ? round.getLongClientOrderId() : round.getShortClientOrderId();
        if (!"OPEN".equals(legStatus) || orderId == null || orderId <= 0 || linkedPositionId != null
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()) {
            throw new PositionLinkConflictException(roundId, legKey, "该腿不是具有完整身份的未绑定OPEN腿");
        }
        if (!isLegFlatInSnapshot(round.getSymbol(), legKey, snapshots)) {
            return false;
        }

        QuantStrategyPositionState state = positionStateService.findByInstanceForUpdate(round.getInstanceId(), legKey);
        if (state == null || state.getId() == null || state.getVersion() == null
            || !legKey.equals(state.getLegKey()) || !legKey.equals(state.getDirection())
            || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || !"OPEN_PENDING".equals(state.getStatus()) || !"OPEN".equals(state.getPendingAction())
            || state.getPositionId() != null
            || !idempotencyKey.equals(state.getPendingIdempotencyKey())
            || !clientOrderId.equals(state.getPendingClientOrderId())
            || state.getPendingOrderId() != null && !orderId.equals(state.getPendingOrderId())
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || Boolean.TRUE.equals(state.getRecoveryRequired())
            || Boolean.TRUE.equals(state.getUnsafeRecovery())
            || Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            || Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(state.getProtectionRecoveryRequired())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())) {
            throw new PositionLinkConflictException(roundId, legKey, "OPEN_PENDING状态或恢复来源与精确开仓身份不一致");
        }

        VerifiedOpenFill verifiedOpenFill = requireVerifiedOpenFill(round, legKey, state, orderId, clientOrderId);
        QuantOrder order = verifiedOpenFill.order();
        BigDecimal allocatedQuantity = verifiedOpenFill.allocatedQuantity();
        Map<String, Object> cycleFills = fillAllocationMapper.summarizeHedgePositionCycleFills(
            round.getCredentialId(), round.getStrategyId(), round.getInstanceId(), round.getSymbol(),
            legKey, state.getPositionCycleKey());
        Object invalidRoleCount = cycleFills == null ? null : cycleFills.get("invalid_role_count");
        BigDecimal cycleOpenQuantity = cycleFills == null ? null : cycleQuantity(cycleFills.get("open_qty"));
        BigDecimal cycleCloseQuantity = cycleFills == null ? null : cycleQuantity(cycleFills.get("close_qty"));
        if (!(invalidRoleCount instanceof Number invalidRoles) || invalidRoles.longValue() != 0
            || cycleOpenQuantity == null || cycleOpenQuantity.compareTo(allocatedQuantity) != 0
            || cycleCloseQuantity == null || cycleCloseQuantity.compareTo(allocatedQuantity) != 0) {
            throw new PositionLinkConflictException(round.getId(), legKey,
                "账户快照虽为空，但当前持仓周期的开仓/平仓成交归属尚未完整，拒绝把未归属平仓推断为已结算"
                    + "; openQty=" + cycleOpenQuantity + "; expectedQty=" + allocatedQuantity
                    + "; closeQty=" + cycleCloseQuantity + "; invalidRoleCount=" + invalidRoleCount);
        }
        if (order.getAveragePrice() == null || order.getAveragePrice().signum() <= 0) {
            throw new PositionLinkConflictException(roundId, legKey, "已平仓周期的原开仓订单缺少有效成交均价");
        }
        QuantPosition flatPosition = positionMapper.selectOne(new LambdaQueryWrapper<QuantPosition>()
            .eq(QuantPosition::getCredentialId, round.getCredentialId())
            .eq(QuantPosition::getSymbol, round.getSymbol().toUpperCase(Locale.ROOT))
            .eq(QuantPosition::getPositionSide, legKey)
            .last("FOR UPDATE"));
        if (flatPosition == null || flatPosition.getId() == null || flatPosition.getId() <= 0
            || !Objects.equals(flatPosition.getCredentialId(), round.getCredentialId())
            || !round.getSymbol().equalsIgnoreCase(flatPosition.getSymbol())
            || !legKey.equals(flatPosition.getPositionSide())
            || flatPosition.getQuantity() == null || flatPosition.getQuantity().signum() != 0) {
            throw new PositionLinkConflictException(roundId, legKey, "交易所空仓快照与本地零数量持仓行未形成精确匹配");
        }

        state.setPositionId(flatPosition.getId());
        state.setEntryPrice(order.getAveragePrice());
        state.setPositionQty(BigDecimal.ZERO);
        state.setInitialPositionQty(allocatedQuantity);
        state.setHighestPriceSinceEntry(order.getAveragePrice());
        state.setLowestPriceSinceEntry(order.getAveragePrice());
        state.setPendingAction(null);
        state.setPendingIdempotencyKey(null);
        state.setPendingClientOrderId(null);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(null);
        positionStateService.markClosedAwaitingProtectionCleanup(state);

        if (roundMapper.reconcileFlatPositionLeg(roundId, legKey, flatPosition.getId(), orderId,
            idempotencyKey, clientOrderId, expectedVersion, LocalDateTime.now()) != 1) {
            throw new QuantStrategyHedgeRoundService.RoundConflictException(roundId);
        }
        return true;
    }

    private VerifiedOpenFill requireVerifiedOpenFill(QuantStrategyHedgeRound round, String legKey,
            QuantStrategyPositionState state, Long orderId, String clientOrderId) {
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
            throw new PositionLinkConflictException(round.getId(), legKey, "无法锁定具有有效累计成交数量的本地订单");
        }
        List<Map<String, Object>> allocations = fillAllocationMapper.findAllocationsByOrder(
            round.getCredentialId(), round.getSymbol().toUpperCase(Locale.ROOT), orderId);
        if (allocations == null || allocations.isEmpty()) {
            throw new PositionLinkConflictException(round.getId(), legKey, "该订单没有可验证的成交分配事实");
        }
        BigDecimal allocatedQuantity = BigDecimal.ZERO;
        LocalDateTime lastFillAt = null;
        boolean allTimesKnown = true;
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
                throw new PositionLinkConflictException(round.getId(), legKey,
                    "成交分配与凭证、策略、实例、订单、方向、开仓角色、周期键或成交数量冲突");
            }
            allocatedQuantity = allocatedQuantity.add(quantity);
            Object value = allocation.get("trade_time");
            LocalDateTime time = value instanceof LocalDateTime date ? date
                : value instanceof java.sql.Timestamp timestamp ? timestamp.toLocalDateTime() : null;
            if (time == null) allTimesKnown = false;
            else if (lastFillAt == null || time.isAfter(lastFillAt)) lastFillAt = time;
        }
        if (allocatedQuantity.compareTo(order.getExecutedQuantity()) != 0) {
            throw new PositionLinkConflictException(round.getId(), legKey, "订单累计成交数量与已归属成交分配数量不一致");
        }
        return new VerifiedOpenFill(order, allocatedQuantity, allTimesKnown ? lastFillAt : null);
    }

    private static boolean isLegFlatInSnapshot(String symbol, String legKey,
            List<ExchangeGateway.PositionSnapshot> snapshots) {
        if (snapshots == null) {
            throw new IllegalStateException("无法取得完整账户持仓快照，拒绝推断策略腿已平仓");
        }
        int matchingRows = 0;
        boolean matchingLegHasQuantity = false;
        for (ExchangeGateway.PositionSnapshot snapshot : snapshots) {
            if (snapshot == null || snapshot.symbol() == null || snapshot.symbol().isBlank()) {
                throw new IllegalStateException("账户持仓快照包含缺少交易对身份的记录");
            }
            if (!symbol.equalsIgnoreCase(snapshot.symbol())) {
                continue;
            }
            if (snapshot.side() == null || snapshot.quantity() == null) {
                throw new IllegalStateException("目标交易对持仓快照缺少方向或数量");
            }
            String side = snapshot.side().toUpperCase(Locale.ROOT);
            if (!("LONG".equals(side) || "SHORT".equals(side))) {
                throw new IllegalStateException("目标交易对不是双向持仓快照，拒绝推断空仓: " + side);
            }
            if (legKey.equals(side)) {
                matchingRows++;
                matchingLegHasQuantity |= snapshot.quantity().signum() != 0;
            }
        }
        if (matchingRows > 1) {
            throw new IllegalStateException("目标持仓方向在账户快照中重复出现，拒绝推断空仓");
        }
        return !matchingLegHasQuantity;
    }

    private ConfirmedOpenPosition confirmedOpenExecution(QuantStrategyHedgeRound round, String legKey,
                                                            String idempotencyKey, QuantOrder order,
                                                            QuantPosition position) {
        if (order.getClientOrderId() == null || order.getClientOrderId().isBlank()
            || order.getStatus() == null || order.getStatus().isBlank()) {
            throw new PositionLinkConflictException(round.getId(), legKey, "已确认开仓事实缺少终态订单身份");
        }
        ConfirmedOpenExecution.Source source = "FILLED".equalsIgnoreCase(order.getStatus())
            ? ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER
            : ConfirmedOpenExecution.Source.EXCHANGE_TERMINAL_PARTIAL_ORDER;
        return new ConfirmedOpenPosition(round.getCredentialId(), round.getStrategyId(), round.getInstanceId(),
            position.getId(), idempotencyKey, round.getSymbol(), legKey,
            order.getExecutedQuantity(), order.getAveragePrice(), position.getQuantity(), position.getEntryPrice(),
            Instant.now(), order.getExchangeOrderId(), order.getClientOrderId(), source);
    }

    private static BigDecimal cycleQuantity(Object value) {
        return value instanceof BigDecimal quantity && quantity.signum() >= 0 ? quantity : null;
    }

    private static boolean sameLong(Object actual, Long expected) {
        return actual instanceof Number number && Objects.equals(number.longValue(), expected);
    }

    private static String stringValue(Object value) {
        return value == null ? null : value.toString();
    }
}
