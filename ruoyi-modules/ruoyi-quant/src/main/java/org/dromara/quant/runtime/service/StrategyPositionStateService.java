package org.dromara.quant.runtime.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 策略持仓运行状态持久化服务。
 */
@RequiredArgsConstructor
@Service
public class StrategyPositionStateService {
    /** 状态已被其他写入者推进，调用方必须重新核实，不得重发旧状态。 */
    public static final class StateConflictException extends IllegalStateException {
        public StateConflictException(Long instanceId) {
            super("策略持仓状态乐观锁冲突，拒绝覆盖最新运行状态: instanceId=" + instanceId);
        }
    }

    /**
     * 当前领域 Mapper。
     */
    private final QuantStrategyPositionStateMapper mapper;
    /**
     * 按实例维护的进程内更新锁。
     * FIXED: 不再在 finally 中移除锁对象，避免 A、B、C 三线程并发时互相穿越临界区。
     * 实例数量有限，长期持有锁对象的代价可以接受。
     */
    private final Map<PositionStateKey, Object> locks = new ConcurrentHashMap<>();

    private record PositionStateKey(Long instanceId, String legKey) {
    }

    private static String normalizeLegKey(String legKey) {
        String value = legKey == null ? "SINGLE" : legKey;
        if (!"SINGLE".equals(value) && !"LONG".equals(value) && !"SHORT".equals(value)) {
            throw new IllegalArgumentException("不支持的持仓腿身份: " + value);
        }
        return value;
    }

    /**
     * 查询策略实例对应的运行状态。
     */
    public QuantStrategyPositionState findByInstance(Long instanceId) {
        return findByInstance(instanceId, "SINGLE");
    }

    /** 按实例和明确的持仓腿查询运行状态。 */
    public QuantStrategyPositionState findByInstance(Long instanceId, String legKey) {
        if (instanceId == null) {
            return null;
        }
        String normalizedLegKey = normalizeLegKey(legKey);
        return mapper.selectOne(new LambdaQueryWrapper<QuantStrategyPositionState>()
            .eq(QuantStrategyPositionState::getInstanceId, instanceId)
            .eq(QuantStrategyPositionState::getLegKey, normalizedLegKey));
    }

    /** 在当前事务中锁定明确的实例持仓腿，供跨表身份绑定使用。 */
    public QuantStrategyPositionState findByInstanceForUpdate(Long instanceId, String legKey) {
        if (instanceId == null) {
            return null;
        }
        String normalizedLegKey = normalizeLegKey(legKey);
        return mapper.selectOne(new LambdaQueryWrapper<QuantStrategyPositionState>()
            .eq(QuantStrategyPositionState::getInstanceId, instanceId)
            .eq(QuantStrategyPositionState::getLegKey, normalizedLegKey)
            .last("FOR UPDATE"));
    }

    /** Update the cycle's return-rate peak atomically without advancing the strategy-state optimistic-lock version. */
    @Transactional(rollbackFor = Exception.class)
    public int updateMaximumReturnRate(Long instanceId, Long positionId, String cycleKey, BigDecimal rate) {
        return updateMaximumReturnRate(instanceId, "SINGLE", positionId, cycleKey, rate);
    }

    @Transactional(rollbackFor = Exception.class)
    public int updateMaximumReturnRate(Long instanceId, String legKey, Long positionId, String cycleKey, BigDecimal rate) {
        if (instanceId == null || positionId == null || cycleKey == null || rate == null) {
            return 0;
        }
        return mapper.updateMaximumReturnRateByLeg(instanceId, normalizeLegKey(legKey), positionId, cycleKey, rate);
    }

    /**
     * 仅在交易所账户持仓快照和完整开仓成交分配已核实后，将双腿开仓状态绑定为真实持仓。
     * 调用方必须在同一事务中完成轮次订单/持仓关联；乐观锁版本阻止并发覆盖。
     */
    @Transactional(rollbackFor = Exception.class)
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

    /** 为双腿中的单条持仓腿原子预留平仓意图；相同幂等键重试只复用既有意图，不重新预留。 */
    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState reserveHedgeLegClose(Long instanceId, String legKey, Long positionId, String cycleKey,
                                                           BigDecimal targetQuantity, String idempotencyKey, String clientOrderId) {
        return reserveHedgeLegClose(instanceId, legKey, positionId, cycleKey, targetQuantity, idempotencyKey,
            clientOrderId, "CLOSE");
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState reserveHedgeLegClose(Long instanceId, String legKey, Long positionId, String cycleKey,
                                                           BigDecimal targetQuantity, String idempotencyKey,
                                                           String clientOrderId, String pendingAction) {
        if (!("CLOSE".equals(pendingAction) || "FIRST_TAKE_PROFIT".equals(pendingAction))) {
            throw new IllegalArgumentException("双腿平仓动作类型无效");
        }
        String normalizedLegKey = normalizeLegKey(legKey);
        if (instanceId == null || !("LONG".equals(normalizedLegKey) || "SHORT".equals(normalizedLegKey))
            || positionId == null || positionId <= 0 || cycleKey == null || cycleKey.isBlank() || cycleKey.length() > 36
            || targetQuantity == null || targetQuantity.signum() <= 0
            || idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128
            || clientOrderId == null || clientOrderId.isBlank() || clientOrderId.length() > 128) {
            throw new IllegalArgumentException("双腿平仓预留缺少有效的持仓身份、数量或订单幂等信息");
        }
        QuantStrategyPositionState state = findByInstanceForUpdate(instanceId, normalizedLegKey);
        if (state == null || !positionId.equals(state.getPositionId()) || !cycleKey.equals(state.getPositionCycleKey())) {
            throw new IllegalStateException("双腿平仓持仓身份与当前持仓状态不匹配");
        }
        if ("EXIT_PENDING".equals(state.getStatus()) && pendingAction.equals(state.getPendingAction())
            && idempotencyKey.equals(state.getPendingIdempotencyKey()) && clientOrderId.equals(state.getPendingClientOrderId())) {
            return state;
        }
        if (!"OPEN".equals(state.getStatus()) || state.getPositionQty() == null
            || state.getPositionQty().compareTo(targetQuantity) < 0 || state.getPendingAction() != null
            || Boolean.TRUE.equals(state.getRecoveryRequired()) || Boolean.TRUE.equals(state.getUnsafeRecovery())) {
            throw new IllegalStateException("双腿持仓当前状态不允许发起新的平仓意图");
        }
        Integer version = state.getVersion();
        if (version == null || mapper.reserveHedgeLegClose(state.getId(), instanceId, normalizedLegKey, positionId, cycleKey,
            version, idempotencyKey, clientOrderId, targetQuantity, pendingAction,
            LocalDateTime.now(ZoneId.of("Asia/Shanghai"))) != 1) {
            throw new StateConflictException(instanceId);
        }
        state.setStatus("EXIT_PENDING");
        state.setPendingAction(pendingAction);
        state.setPendingIdempotencyKey(idempotencyKey);
        state.setPendingClientOrderId(clientOrderId);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setVersion(version + 1);
        return state;
    }

    /**
     * 应在调用方事务中先核实执行账本已终结且成交事实完整后调用。
     * 只按绝对剩余数量推进当前持仓腿，并通过版本及平仓幂等身份防止覆盖并发状态。
     */
    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState settleConfirmedHedgeLegClose(Long instanceId, String legKey, Long positionId,
            String cycleKey, String idempotencyKey, String clientOrderId, BigDecimal remainingQuantity) {
        return settleConfirmedHedgeLegClose(instanceId, legKey, positionId, cycleKey, idempotencyKey,
            clientOrderId, remainingQuantity, "CLOSE", null);
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState settleConfirmedHedgeLegClose(Long instanceId, String legKey, Long positionId,
            String cycleKey, String idempotencyKey, String clientOrderId, BigDecimal remainingQuantity,
            String pendingAction, BigDecimal executedQuantity) {
        if (!("CLOSE".equals(pendingAction) || "FIRST_TAKE_PROFIT".equals(pendingAction))
            || (executedQuantity != null && executedQuantity.signum() < 0)
            || ("FIRST_TAKE_PROFIT".equals(pendingAction) && executedQuantity == null)) {
            throw new IllegalArgumentException("已确认双腿平仓动作或成交数量无效");
        }
        String normalizedLegKey = normalizeLegKey(legKey);
        if (instanceId == null || !("LONG".equals(normalizedLegKey) || "SHORT".equals(normalizedLegKey))
            || positionId == null || cycleKey == null || cycleKey.isBlank() || cycleKey.length() > 36
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()
            || remainingQuantity == null || remainingQuantity.signum() < 0) {
            throw new IllegalArgumentException("已确认双腿平仓结算参数无效");
        }
        QuantStrategyPositionState state = findByInstanceForUpdate(instanceId, normalizedLegKey);
        if (state == null || !positionId.equals(state.getPositionId())
            || !cycleKey.equals(state.getPositionCycleKey())
            || !"EXIT_PENDING".equals(state.getStatus()) || !pendingAction.equals(state.getPendingAction())
            || !idempotencyKey.equals(state.getPendingIdempotencyKey())
            || !clientOrderId.equals(state.getPendingClientOrderId())
            || state.getPositionQty() == null || remainingQuantity.compareTo(state.getPositionQty()) > 0) {
            throw new IllegalStateException("平仓结算事实与当前持仓腿或待执行意图不匹配");
        }
        BigDecimal actualExecutedQuantity = state.getPositionQty().subtract(remainingQuantity);
        if (executedQuantity != null && executedQuantity.compareTo(actualExecutedQuantity) != 0) {
            throw new IllegalStateException("平仓成交数量与持仓剩余数量变化不一致");
        }
        BigDecimal firstTakeProfitExecuted = state.getFirstTakeProfitExecutedQty() == null
            ? BigDecimal.ZERO : state.getFirstTakeProfitExecutedQty();
        if ("FIRST_TAKE_PROFIT".equals(pendingAction)) {
            firstTakeProfitExecuted = firstTakeProfitExecuted.add(executedQuantity);
        }
        boolean firstTakeProfitTriggered = Boolean.TRUE.equals(state.getFirstTakeProfitTriggered())
            || state.getFirstTakeProfitTargetQty() != null
                && firstTakeProfitExecuted.compareTo(state.getFirstTakeProfitTargetQty()) >= 0;
        Integer version = state.getVersion();
        if (version == null || mapper.settleConfirmedHedgeLegClose(state.getId(), instanceId, normalizedLegKey,
            positionId, cycleKey, version, idempotencyKey, clientOrderId, remainingQuantity, pendingAction,
            firstTakeProfitExecuted, firstTakeProfitTriggered,
            LocalDateTime.now(ZoneId.of("Asia/Shanghai"))) != 1) {
            throw new StateConflictException(instanceId);
        }
        boolean fullyClosed = remainingQuantity.signum() == 0;
        state.setStatus(fullyClosed ? "CLOSED" : "OPEN");
        state.setPositionQty(remainingQuantity);
        state.setFirstTakeProfitExecutedQty(firstTakeProfitExecuted);
        state.setFirstTakeProfitTriggered(firstTakeProfitTriggered);
        if (fullyClosed) {
            state.setProtectionRecoveryRequired(true);
            state.setProtectionUnsafeRecovery(Boolean.TRUE.equals(state.getProtectionUnsafeRecovery()));
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
                || state.getProtectionUnsafeRecovery());
        }
        state.setPendingAction(null);
        state.setPendingIdempotencyKey(null);
        state.setPendingClientOrderId(null);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(null);
        state.setVersion(version + 1);
        return state;
    }

    /** 更新非保护类恢复来源，并由数据库原子重算聚合门禁字段。 */
    @Transactional(rollbackFor = Exception.class)
    public void updateOtherRecoveryState(Long stateId, boolean recoveryRequired, boolean unsafeRecovery) {
        if (stateId != null && mapper.updateOtherRecoveryState(stateId, recoveryRequired, unsafeRecovery) != 1) {
            throw new IllegalStateException("更新非保护恢复来源失败，持仓状态可能已不存在: stateId=" + stateId);
        }
    }

    /** 更新保护单恢复来源，不得清除订单或持仓归属恢复门禁。 */
    @Transactional(rollbackFor = Exception.class)
    public void updateProtectionRecoveryState(Long stateId, boolean recoveryRequired, boolean unsafeRecovery) {
        if (stateId != null && mapper.updateProtectionRecoveryState(stateId, recoveryRequired, unsafeRecovery) != 1) {
            throw new IllegalStateException("更新保护恢复来源失败，持仓状态可能已不存在: stateId=" + stateId);
        }
    }

    /**
     * 仅当已关闭周期的持仓身份和更新时间均未变化时，清除保护恢复来源。
     */
    public boolean clearProtectionRecoveryStateIfUnchanged(QuantStrategyPositionState state) {
        return state != null && state.getId() != null && state.getPositionId() != null
            && state.getPositionCycleKey() != null && state.getUpdatedAt() != null
            && mapper.clearProtectionRecoveryStateIfUnchanged(state.getId(), state.getPositionId(),
                state.getPositionCycleKey(), state.getUpdatedAt()) == 1;
    }

    @Transactional(rollbackFor = Exception.class)
    public void resetClosedMaximumReturnRate(Long instanceId) {
        resetClosedMaximumReturnRate(instanceId, "SINGLE");
    }

    @Transactional(rollbackFor = Exception.class)
    public void resetClosedMaximumReturnRate(Long instanceId, String legKey) {
        if (instanceId != null) {
            mapper.resetClosedMaximumReturnRateByLeg(instanceId, normalizeLegKey(legKey));
        }
    }

    /**
     * 返回已关闭但保护单清理尚未完成的周期，供独立恢复任务处理。
     */
    public java.util.List<QuantStrategyPositionState> findClosedProtectionCleanupPending() {
        return findClosedProtectionCleanupPending("SINGLE");
    }

    public java.util.List<QuantStrategyPositionState> findClosedProtectionCleanupPending(String legKey) {
        String normalizedLegKey = normalizeLegKey(legKey);
        return mapper.selectList(new LambdaQueryWrapper<QuantStrategyPositionState>()
            .eq(QuantStrategyPositionState::getLegKey, normalizedLegKey)
            .eq(QuantStrategyPositionState::getStatus, "CLOSED")
            .eq(QuantStrategyPositionState::getPositionQty, BigDecimal.ZERO)
            .isNotNull(QuantStrategyPositionState::getPositionId)
            .isNotNull(QuantStrategyPositionState::getPositionCycleKey)
            .isNull(QuantStrategyPositionState::getPendingAction)
            .and(query -> query.eq(QuantStrategyPositionState::getProtectionRecoveryRequired, true)
                .or().eq(QuantStrategyPositionState::getProtectionUnsafeRecovery, true)));
    }

    /**
     * 返回仍需监管的持仓或待确认执行，支持应用重启恢复。
     */
    public java.util.List<QuantStrategyPositionState> findUnclosed() {
        return findUnclosed("SINGLE");
    }

    public java.util.List<QuantStrategyPositionState> findUnclosed(String legKey) {
        String normalizedLegKey = normalizeLegKey(legKey);
        return mapper.selectList(new LambdaQueryWrapper<QuantStrategyPositionState>()
            .eq(QuantStrategyPositionState::getLegKey, normalizedLegKey)
            .ne(QuantStrategyPositionState::getStatus, "CLOSED")
            .and(query -> query.gt(QuantStrategyPositionState::getPositionQty, BigDecimal.ZERO)
                .or().isNotNull(QuantStrategyPositionState::getPendingAction)
                .or().eq(QuantStrategyPositionState::getStatus, "PROTECTION_CLEANUP")));
    }

    /** 在双腿共同派发事务中，为指定持仓腿建立不可变开仓周期身份。 */
    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState prepareHedgeLegOpen(Long instanceId, String legKey,
            String idempotencyKey, String clientOrderId, BigDecimal quantity, BigDecimal entryPrice,
            Integer leverage, BigDecimal initialMargin, String strategyParamsSnapshot) {
        String normalizedLegKey = normalizeLegKey(legKey);
        if (instanceId == null || !("LONG".equals(normalizedLegKey) || "SHORT".equals(normalizedLegKey))
            || idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128
            || clientOrderId == null || clientOrderId.isBlank() || clientOrderId.length() > 128
            || quantity == null || quantity.signum() <= 0
            || entryPrice == null || entryPrice.signum() <= 0
            || leverage == null || leverage <= 0
            || initialMargin == null || initialMargin.signum() <= 0
            || strategyParamsSnapshot == null || strategyParamsSnapshot.isBlank()) {
            throw new IllegalArgumentException("双腿开仓状态缺少有效的实例、订单身份或冻结参数");
        }

        QuantStrategyPositionState state = findByInstanceForUpdate(instanceId, normalizedLegKey);
        if (state != null && "OPEN_PENDING".equals(state.getStatus()) && "OPEN".equals(state.getPendingAction())
            && idempotencyKey.equals(state.getPendingIdempotencyKey())
            && clientOrderId.equals(state.getPendingClientOrderId())
            && state.getPositionCycleKey() != null && !state.getPositionCycleKey().isBlank()
            && state.getPositionId() == null) {
            if (!normalizedLegKey.equals(state.getDirection()) || state.getPositionQty() == null
                || state.getPositionQty().compareTo(quantity) != 0 || state.getEntryPrice() == null
                || state.getEntryPrice().compareTo(entryPrice) != 0 || !leverage.equals(state.getFrozenLeverage())
                || state.getInitialMargin() == null || state.getInitialMargin().compareTo(initialMargin) != 0
                || !strategyParamsSnapshot.equals(state.getStrategyParamsSnapshot())) {
                throw new IllegalStateException("双腿相同开仓幂等身份对应的冻结事实发生变化，拒绝复用持仓周期");
            }
            return state;
        }
        if (state != null && (!"CLOSED".equals(state.getStatus())
            || state.getPositionQty() == null || state.getPositionQty().signum() != 0
            || state.getPendingAction() != null
            || !Boolean.FALSE.equals(state.getRecoveryRequired())
            || !Boolean.FALSE.equals(state.getUnsafeRecovery())
            || !Boolean.FALSE.equals(state.getOtherRecoveryRequired())
            || !Boolean.FALSE.equals(state.getOtherUnsafeRecovery())
            || !Boolean.FALSE.equals(state.getProtectionRecoveryRequired())
            || !Boolean.FALSE.equals(state.getProtectionUnsafeRecovery()))) {
            throw new IllegalStateException("双腿旧持仓周期尚未完成关闭或恢复清理，拒绝覆盖");
        }

        if (state == null) {
            state = new QuantStrategyPositionState();
            state.setInstanceId(instanceId);
            state.setLegKey(normalizedLegKey);
        } else {
            resetClosedMaximumReturnRate(instanceId, normalizedLegKey);
        }
        state.setPositionId(null);
        state.setPositionCycleKey(java.util.UUID.randomUUID().toString());
        state.setFrozenLeverage(leverage);
        state.setFrozenSymbolStopLossRatio(null);
        state.setFirstTakeProfitTargetQty(null);
        state.setFirstTakeProfitExecutedQty(BigDecimal.ZERO);
        state.setFirstTakeProfitLocalExecutedQty(BigDecimal.ZERO);
        state.setStatus("OPEN_PENDING");
        state.setDirection(normalizedLegKey);
        state.setEntryPrice(entryPrice);
        state.setEntryAtr(null);
        state.setPositionQty(quantity);
        state.setInitialPositionQty(BigDecimal.ZERO);
        state.setInitialMargin(initialMargin);
        state.setFrozenStopLossRatio(null);
        state.setStrategyParamsSnapshot(strategyParamsSnapshot);
        state.setHighestPriceSinceEntry(entryPrice);
        state.setLowestPriceSinceEntry(entryPrice);
        state.setHighestStep(0);
        state.setConfirmedProtectionStep(0);
        state.setFirstTakeProfitTriggered(false);
        state.setStopLossPrice(null);
        state.setPendingAction("OPEN");
        state.setPendingIdempotencyKey(idempotencyKey);
        state.setPendingClientOrderId(clientOrderId);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setRecoveryRequired(false);
        state.setUnsafeRecovery(false);
        state.setOtherRecoveryRequired(false);
        state.setOtherUnsafeRecovery(false);
        state.setProtectionRecoveryRequired(false);
        state.setProtectionUnsafeRecovery(false);
        state.setPendingNotFoundConfirmations(0);
        state.setOpenedAt(null);
        save(state);
        return state;
    }

    /**
     * 只在公共执行账本已原子转为 FAILED 后，清理双腿开仓未发送时建立的 OPEN_PENDING。
     * 必须匹配腿、幂等键、客户端订单号和未生成交易所持仓的完整状态。
     */
    @Transactional(rollbackFor = Exception.class)
    public void failUnexecutedHedgeLegOpen(Long instanceId, String legKey,
                                           String idempotencyKey, String clientOrderId) {
        String normalizedLegKey = normalizeLegKey(legKey);
        if (instanceId == null || !("LONG".equals(normalizedLegKey) || "SHORT".equals(normalizedLegKey))
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()) {
            throw new IllegalArgumentException("双腿未发送开仓清理身份无效");
        }
        QuantStrategyPositionState state = findByInstanceForUpdate(instanceId, normalizedLegKey);
        if (state == null || !"OPEN_PENDING".equals(state.getStatus())
            || !"OPEN".equals(state.getPendingAction())
            || !idempotencyKey.equals(state.getPendingIdempotencyKey())
            || !clientOrderId.equals(state.getPendingClientOrderId())
            || state.getPositionId() != null || state.getPendingOrderId() != null
            || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0) {
            throw new IllegalStateException("双腿待确认持仓不再是精确的未发送 OPEN_PENDING，拒绝清理");
        }
        markClosedClearingOtherRecovery(state);
    }

    /**
     * 保存或更新策略运行状态。
     */
    @Transactional(rollbackFor = Exception.class)
    public void save(QuantStrategyPositionState state) {
        if (state == null || state.getInstanceId() == null) {
            return;
        }
        // FIXED: 锁对象仅创建不删除，防止多线程下锁被替换后并发穿越。
        state.setLegKey(normalizeLegKey(state.getLegKey()));
        PositionStateKey key = new PositionStateKey(state.getInstanceId(), state.getLegKey());
        Object lock = locks.computeIfAbsent(key, ignored -> new Object());
        synchronized (lock) {
            // updated_at 在数据库中是 NOT NULL 且没有默认值，插入和更新都由服务统一维护。
            state.setUpdatedAt(LocalDateTime.now(ZoneId.of("Asia/Shanghai")));
            if (state.getVersion() == null) {
                state.setVersion(0);
            }
            if (state.getHighestStep() == null) {
                state.setHighestStep(0);
            }
            if (state.getConfirmedProtectionStep() == null) {
                state.setConfirmedProtectionStep(0);
            }
            if (state.getFirstTakeProfitTriggered() == null) {
                state.setFirstTakeProfitTriggered(false);
            }
            if (state.getPendingNotFoundConfirmations() == null) {
                state.setPendingNotFoundConfirmations(0);
            }
            if (state.getRecoveryRequired() == null) {
                state.setRecoveryRequired(false);
            }
            if (state.getUnsafeRecovery() == null) {
                state.setUnsafeRecovery(false);
            }
            if (state.getOtherRecoveryRequired() == null) {
                state.setOtherRecoveryRequired(false);
            }
            if (state.getOtherUnsafeRecovery() == null) {
                state.setOtherUnsafeRecovery(false);
            }
            if (state.getProtectionRecoveryRequired() == null) {
                state.setProtectionRecoveryRequired(false);
            }
            if (state.getProtectionUnsafeRecovery() == null) {
                state.setProtectionUnsafeRecovery(false);
            }
            if (state.getId() == null) {
                QuantStrategyPositionState existing = findByInstance(state.getInstanceId(), state.getLegKey());
                if (existing == null) {
                    mapper.insert(state);
                } else {
                    state.setId(existing.getId());
                    state.setVersion(existing.getVersion());
                    updateExisting(state);
                }
            } else {
                updateExisting(state);
            }
        }
    }

    private void updateExisting(QuantStrategyPositionState state) {
        Integer expectedVersion = state.getVersion();
        try {
            if (mapper.updateById(state) != 1) {
                throw new StateConflictException(state.getInstanceId());
            }
        } catch (RuntimeException ex) {
            // 乐观锁插件在 SQL 执行前修改实体版本；失败时不能把这个未提交版本留给后续状态比较。
            state.setVersion(expectedVersion);
            throw ex;
        }
    }

    /**
     * 把策略运行状态标记为已平仓。
     */
    @Transactional(rollbackFor = Exception.class)
    public void markClosed(QuantStrategyPositionState state) {
        markClosed(state, true);
    }

    /**
     * 平仓/开仓失败事实已确认时，只清除普通恢复来源，保留独立的保护恢复门禁。
     */
    @Transactional(rollbackFor = Exception.class)
    public void markClosedClearingOtherRecovery(QuantStrategyPositionState state) {
        if (state == null) {
            return;
        }
        markClosed(state, false);
        if (state.getId() != null) {
            updateOtherRecoveryState(state.getId(), false, false);
        }
        state.setOtherRecoveryRequired(false);
        state.setOtherUnsafeRecovery(false);
        state.setRecoveryRequired(Boolean.TRUE.equals(state.getProtectionRecoveryRequired()));
        state.setUnsafeRecovery(Boolean.TRUE.equals(state.getProtectionUnsafeRecovery()));
    }

    /**
     * 标记持仓已关闭，但保留已有恢复标记，供保护单清理尚未完成的路径使用。
     */
    @Transactional(rollbackFor = Exception.class)
    public void markClosedPreservingRecovery(QuantStrategyPositionState state) {
        markClosed(state, false);
    }

    private void markClosed(QuantStrategyPositionState state, boolean clearRecovery) {
        if (state == null) {
            return;
        }
        state.setStatus("CLOSED");
        state.setPositionQty(BigDecimal.ZERO);
        state.setPendingAction(null);
        state.setPendingClientOrderId(null);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(null);
        state.setPendingIdempotencyKey(null);
        if (clearRecovery) {
            state.setRecoveryRequired(false);
            state.setUnsafeRecovery(false);
        }
        save(state);
        if (clearRecovery && state.getId() != null) {
            updateOtherRecoveryState(state.getId(), false, false);
            updateProtectionRecoveryState(state.getId(), false, false);
            state.setOtherRecoveryRequired(false);
            state.setOtherUnsafeRecovery(false);
            state.setProtectionRecoveryRequired(false);
            state.setProtectionUnsafeRecovery(false);
        }
    }

    /**
     * 快照确认空仓时先关闭数量事实，但保留恢复阻断，直到运行时持久化平仓 K 线封锁并核实保护单。
     */
    @Transactional(rollbackFor = Exception.class)
    public void markClosedAwaitingCandleFence(QuantStrategyPositionState state) {
        if (state == null) {
            return;
        }
        state.setStatus("CLOSED");
        state.setPositionQty(BigDecimal.ZERO);
        state.setOtherRecoveryRequired(true);
        state.setOtherUnsafeRecovery(true);
        state.setRecoveryRequired(true);
        state.setUnsafeRecovery(true);
        save(state);
        updateOtherRecoveryState(state.getId(), true, true);
    }

    /**
     * 快照确认空仓后先归零关联策略状态，但保留恢复位等待运行时封锁平仓 K 线并清理保护单。
     */
    @Transactional(rollbackFor = Exception.class)
    public void markClosedByPositionId(Long positionId) {
        markClosedByPositionId(positionId, "SINGLE");
    }

    @Transactional(rollbackFor = Exception.class)
    public void markClosedByPositionId(Long positionId, String legKey) {
        if (positionId == null) {
            return;
        }
        mapper.selectList(new LambdaQueryWrapper<QuantStrategyPositionState>()
            .eq(QuantStrategyPositionState::getLegKey, normalizeLegKey(legKey))
            .eq(QuantStrategyPositionState::getPositionId, positionId)
            .ne(QuantStrategyPositionState::getStatus, "CLOSED"))
            .stream().filter(this::isClosableFromFlatPositionSnapshot).forEach(this::markClosedAwaitingCandleFence);
    }

    private boolean isClosableFromFlatPositionSnapshot(QuantStrategyPositionState state) {
        return "OPEN".equals(state.getStatus()) && state.getPendingAction() == null && !Boolean.TRUE.equals(state.getRecoveryRequired())
            && !Boolean.TRUE.equals(state.getUnsafeRecovery());
    }
}
