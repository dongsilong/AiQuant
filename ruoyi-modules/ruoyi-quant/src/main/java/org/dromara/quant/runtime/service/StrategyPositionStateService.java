package org.dromara.quant.runtime.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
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
    private final Map<Long, Object> locks = new ConcurrentHashMap<>();

    /**
     * 查询策略实例对应的运行状态。
     */
    public QuantStrategyPositionState findByInstance(Long instanceId) {
        if (instanceId == null) {
            return null;
        }
        return findByInstanceAndLeg(instanceId, "SINGLE");
    }

    /**
     * 按策略实例和持仓腿查询运行状态。
     */
    public QuantStrategyPositionState findByInstanceAndLeg(Long instanceId, String legKey) {
        if (instanceId == null || legKey == null) {
            return null;
        }
        return mapper.selectOne(new LambdaQueryWrapper<QuantStrategyPositionState>()
            .eq(QuantStrategyPositionState::getInstanceId, instanceId)
            .eq(QuantStrategyPositionState::getLegKey, legKey));
    }

    /** Update the cycle's return-rate peak atomically without advancing the strategy-state optimistic-lock version. */
    @Transactional(rollbackFor = Exception.class)
    public int updateMaximumReturnRate(Long instanceId, String legKey, Long positionId, String cycleKey, BigDecimal rate) {
        if (instanceId == null || legKey == null || legKey.isBlank() || positionId == null || cycleKey == null || rate == null) {
            return 0;
        }
        return mapper.updateMaximumReturnRate(instanceId, legKey, positionId, cycleKey, rate);
    }

    /** Freeze a hard-stop price once for the exact open-position cycle without holding the Runtime monitor. */
    @Transactional(rollbackFor = Exception.class)
    public BigDecimal freezeStopLossPrice(Long instanceId, String legKey, Long positionId, String cycleKey, BigDecimal price) {
        if (instanceId == null || positionId == null || cycleKey == null || price == null || price.signum() <= 0) {
            throw new IllegalArgumentException("冻结硬止损价格缺少有效持仓周期或价格");
        }
        String resolvedLegKey = legKey == null || legKey.isBlank() ? "SINGLE" : legKey;
        mapper.freezeStopLossPrice(instanceId, resolvedLegKey, positionId, cycleKey, price);
        QuantStrategyPositionState persisted = findByInstanceAndLeg(instanceId, resolvedLegKey);
        if (persisted == null || !java.util.Objects.equals(persisted.getPositionId(), positionId)
            || !java.util.Objects.equals(persisted.getPositionCycleKey(), cycleKey)
            || persisted.getStopLossPrice() == null || persisted.getStopLossPrice().signum() <= 0
            || "CLOSED".equals(persisted.getStatus())) {
            throw new StateConflictException(instanceId);
        }
        return persisted.getStopLossPrice();
    }

    /** Persist monotonic protection progress for the exact open-position cycle. */
    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState updateConfirmedProtectionStep(Long instanceId, String legKey, Long positionId,
                                                                    String cycleKey, int step) {
        if (instanceId == null || positionId == null || cycleKey == null || step < 0) {
            throw new IllegalArgumentException("保护阶梯进度缺少有效持仓周期或阶梯值");
        }
        String resolvedLegKey = legKey == null || legKey.isBlank() ? "SINGLE" : legKey;
        mapper.updateConfirmedProtectionStep(instanceId, resolvedLegKey, positionId, cycleKey, step);
        QuantStrategyPositionState persisted = findByInstanceAndLeg(instanceId, resolvedLegKey);
        if (!isSameOpenPositionCycle(persisted, positionId, cycleKey)) {
            throw new StateConflictException(instanceId);
        }
        return persisted;
    }

    /** Mark the exact stale position cycle as pending protection cleanup. */
    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState markProtectionCleanupPending(Long instanceId, String legKey, Long positionId, String cycleKey) {
        if (instanceId == null || positionId == null || cycleKey == null) {
            throw new IllegalArgumentException("保护清理标记缺少有效持仓周期");
        }
        String resolvedLegKey = legKey == null || legKey.isBlank() ? "SINGLE" : legKey;
        mapper.markProtectionCleanupPending(instanceId, resolvedLegKey, positionId, cycleKey);
        QuantStrategyPositionState persisted = findByInstanceAndLeg(instanceId, resolvedLegKey);
        if (persisted == null || !java.util.Objects.equals(persisted.getPositionId(), positionId)
            || !java.util.Objects.equals(persisted.getPositionCycleKey(), cycleKey)
            || !"PROTECTION_CLEANUP".equals(persisted.getStatus()) || persisted.getPendingAction() != null) {
            throw new StateConflictException(instanceId);
        }
        return persisted;
    }

    /** Close the exact cleanup cycle only after the caller has confirmed exchange flatness. */
    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState closeProtectionCleanupCycle(Long instanceId, String legKey, Long positionId,
                                                                  String cycleKey, boolean cleaned) {
        if (instanceId == null || positionId == null || cycleKey == null) {
            throw new IllegalArgumentException("保护清理关闭缺少有效持仓周期");
        }
        String resolvedLegKey = legKey == null || legKey.isBlank() ? "SINGLE" : legKey;
        int updated = mapper.closeProtectionCleanupCycle(instanceId, resolvedLegKey, positionId, cycleKey, cleaned);
        QuantStrategyPositionState persisted = findByInstanceAndLeg(instanceId, resolvedLegKey);
        if (updated != 1 || persisted == null || !java.util.Objects.equals(persisted.getPositionId(), positionId)
            || !java.util.Objects.equals(persisted.getPositionCycleKey(), cycleKey)
            || !"CLOSED".equals(persisted.getStatus()) || persisted.getPositionQty() == null
            || persisted.getPositionQty().signum() != 0
            || Boolean.TRUE.equals(persisted.getRecoveryRequired()) != !cleaned
            || Boolean.TRUE.equals(persisted.getUnsafeRecovery()) != !cleaned) {
            throw new StateConflictException(instanceId);
        }
        return persisted;
    }

    /** Update the legacy recovery gate when the position identifier has not been recorded yet. */
    @Transactional(rollbackFor = Exception.class)
    public int updateLegacyRecoveryRequired(Long instanceId, String legKey, String cycleKey, boolean required) {
        if (instanceId == null) {
            throw new IllegalArgumentException("旧持仓恢复标记缺少策略实例");
        }
        String resolvedLegKey = legKey == null || legKey.isBlank() ? "SINGLE" : legKey;
        return mapper.updateLegacyRecoveryRequired(instanceId, resolvedLegKey, cycleKey, required);
    }

    /** Update the recovery gate without rewriting the rest of the mutable position-state entity. */
    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState updateRecoveryRequired(Long instanceId, String legKey, Long positionId,
                                                             String cycleKey, boolean required) {
        if (instanceId == null || positionId == null || cycleKey == null) {
            throw new IllegalArgumentException("保护恢复标记缺少有效持仓周期");
        }
        String resolvedLegKey = legKey == null || legKey.isBlank() ? "SINGLE" : legKey;
        mapper.updateRecoveryRequired(instanceId, resolvedLegKey, positionId, cycleKey, required);
        QuantStrategyPositionState persisted = findByInstanceAndLeg(instanceId, resolvedLegKey);
        if (!isSameOpenPositionCycle(persisted, positionId, cycleKey)) {
            throw new StateConflictException(instanceId);
        }
        return persisted;
    }

    private boolean isSameOpenPositionCycle(QuantStrategyPositionState state, Long positionId, String cycleKey) {
        return state != null && ! "CLOSED".equals(state.getStatus())
            && java.util.Objects.equals(state.getPositionId(), positionId)
            && java.util.Objects.equals(state.getPositionCycleKey(), cycleKey);
    }

    /** Merge favorable price extrema and protection step without rewriting unrelated state fields. */
    @Transactional(rollbackFor = Exception.class)
    public int updateExtrema(Long instanceId, String legKey, Long positionId, String cycleKey,
                             BigDecimal highestPrice, BigDecimal lowestPrice, Integer highestStep) {
        if (instanceId == null || legKey == null || legKey.isBlank() || positionId == null || cycleKey == null
            || highestPrice == null && lowestPrice == null && highestStep == null) {
            return 0;
        }
        return mapper.updateExtrema(instanceId, legKey, positionId, cycleKey, highestPrice, lowestPrice, highestStep);
    }

    @Transactional(rollbackFor = Exception.class)
    public void resetClosedMaximumReturnRate(Long instanceId) {
        if (instanceId != null) {
            mapper.resetClosedMaximumReturnRate(instanceId);
        }
    }

    /**
     * 返回已关闭但保护单清理尚未完成的周期，供独立恢复任务处理。
     */
    public java.util.List<QuantStrategyPositionState> findClosedProtectionCleanupPending() {
        return findClosedProtectionCleanupPendingByLegKeys(java.util.List.of("SINGLE"));
    }

    /**
     * 返回所有持仓腿已关闭但保护单清理尚未完成的周期。
     */
    public java.util.List<QuantStrategyPositionState> findClosedProtectionCleanupPendingAllLegs() {
        return findClosedProtectionCleanupPendingByLegKeys(java.util.List.of("SINGLE", "LONG", "SHORT"));
    }

    private java.util.List<QuantStrategyPositionState> findClosedProtectionCleanupPendingByLegKeys(java.util.List<String> legKeys) {
        return mapper.selectList(new LambdaQueryWrapper<QuantStrategyPositionState>()
            .in(QuantStrategyPositionState::getLegKey, legKeys)
            .eq(QuantStrategyPositionState::getStatus, "CLOSED")
            .eq(QuantStrategyPositionState::getPositionQty, BigDecimal.ZERO)
            .isNotNull(QuantStrategyPositionState::getPositionId)
            .isNotNull(QuantStrategyPositionState::getPositionCycleKey)
            .isNull(QuantStrategyPositionState::getPendingAction)
            .and(query -> query.eq(QuantStrategyPositionState::getRecoveryRequired, true)
                .or().eq(QuantStrategyPositionState::getUnsafeRecovery, true)));
    }

    /**
     * 返回普通单持仓策略仍需监管的持仓或待确认执行。
     */
    public java.util.List<QuantStrategyPositionState> findUnclosedSingle() {
        return findUnclosedByLegKeys(java.util.List.of("SINGLE"));
    }

    /**
     * 返回双开策略 LONG/SHORT 两条腿仍需监管的持仓或待确认执行。
     */
    public java.util.List<QuantStrategyPositionState> findUnclosedDualLegs() {
        return findUnclosedByLegKeys(java.util.List.of("LONG", "SHORT"));
    }

    /**
     * 返回所有策略持仓腿仍需监管的持仓或待确认执行。
     */
    public java.util.List<QuantStrategyPositionState> findUnclosedAllLegs() {
        return findUnclosedByLegKeys(java.util.List.of("SINGLE", "LONG", "SHORT"));
    }

    private java.util.List<QuantStrategyPositionState> findUnclosedByLegKeys(java.util.List<String> legKeys) {
        return mapper.selectList(new LambdaQueryWrapper<QuantStrategyPositionState>()
            .in(QuantStrategyPositionState::getLegKey, legKeys)
            .ne(QuantStrategyPositionState::getStatus, "CLOSED")
            .and(query -> query.gt(QuantStrategyPositionState::getPositionQty, BigDecimal.ZERO)
                .or().isNotNull(QuantStrategyPositionState::getPendingAction)
                .or().eq(QuantStrategyPositionState::getStatus, "PROTECTION_CLEANUP")));
    }

    /**
     * 仅在旧持仓已确认关闭且保护清理完成后，原子替换该实例/持仓腿的状态行。
     * 通过主键和乐观锁版本删除旧行，避免两个恢复节点同时认领新周期。
     */
    @Transactional(rollbackFor = Exception.class)
    public void replaceClosedForNewCycle(QuantStrategyPositionState previous,
                                         QuantStrategyPositionState replacement) {
        if (previous == null || previous.getId() == null || previous.getVersion() == null
            || replacement == null || !java.util.Objects.equals(previous.getInstanceId(), replacement.getInstanceId())
            || !java.util.Objects.equals(previous.getLegKey(), replacement.getLegKey())) {
            throw new IllegalArgumentException("替换持仓周期状态缺少有效的旧状态或新周期身份");
        }
        if (!"CLOSED".equals(previous.getStatus()) || previous.getPositionQty() == null
            || previous.getPositionQty().signum() != 0 || previous.getPendingAction() != null
            || Boolean.TRUE.equals(previous.getRecoveryRequired()) || Boolean.TRUE.equals(previous.getUnsafeRecovery())) {
            throw new IllegalStateException("旧持仓周期尚未完成保护清理或恢复封锁");
        }
        Object lock = locks.computeIfAbsent(previous.getInstanceId(), ignored -> new Object());
        synchronized (lock) {
            if (mapper.deleteClosedForNewCycle(previous.getId(), previous.getVersion()) != 1) {
                throw new StateConflictException(previous.getInstanceId());
            }
            replacement.setId(null);
            replacement.setVersion(null);
            save(replacement);
        }
    }

    /**
     * 仅插入全新策略持仓状态；若其他节点已创建该实例/持仓腿状态，拒绝转为更新。
     */
    @Transactional(rollbackFor = Exception.class)
    public void insertNew(QuantStrategyPositionState state) {
        if (state == null || state.getInstanceId() == null || state.getId() != null) {
            throw new IllegalArgumentException("新增策略持仓状态缺少有效实例身份或已包含主键");
        }
        if (state.getLegKey() == null || state.getLegKey().isBlank()) {
            state.setLegKey("SINGLE");
        }
        Object lock = locks.computeIfAbsent(state.getInstanceId(), ignored -> new Object());
        synchronized (lock) {
            state.setUpdatedAt(LocalDateTime.now(ZoneId.of("Asia/Shanghai")));
            state.setVersion(0);
            if (state.getHighestStep() == null) state.setHighestStep(0);
            if (state.getConfirmedProtectionStep() == null) state.setConfirmedProtectionStep(0);
            if (state.getFirstTakeProfitTriggered() == null) state.setFirstTakeProfitTriggered(false);
            if (state.getExchangeProtectionReady() == null) state.setExchangeProtectionReady(false);
            if (state.getPendingNotFoundConfirmations() == null) state.setPendingNotFoundConfirmations(0);
            if (state.getRecoveryRequired() == null) state.setRecoveryRequired(false);
            if (state.getUnsafeRecovery() == null) state.setUnsafeRecovery(false);
            try {
                if (mapper.insert(state) != 1) {
                    throw new StateConflictException(state.getInstanceId());
                }
            } catch (DuplicateKeyException ex) {
                throw new StateConflictException(state.getInstanceId());
            }
        }
    }

    /**
     * 清除已完成执行的公共待处理订单事实。
     * 双开策略的 pendingTargetQuantity 属于腿级执行目标，由策略侧单独清除。
     */
    public void clearPendingOrderFacts(QuantStrategyPositionState state) {
        if (state == null) {
            return;
        }
        state.setPendingAction(null);
        state.setPendingClientOrderId(null);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(null);
        state.setPendingIdempotencyKey(null);
        state.setPendingNotFoundConfirmations(0);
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
        if (state.getLegKey() == null || state.getLegKey().isBlank()) {
            state.setLegKey("SINGLE");
        }
        Object lock = locks.computeIfAbsent(state.getInstanceId(), ignored -> new Object());
        synchronized (lock) {
            // updated_at 在数据库中是 NOT NULL 且没有默认值，插入和更新都由服务统一维护。
            state.setUpdatedAt(LocalDateTime.now(ZoneId.of("Asia/Shanghai")));
            if (state.getId() != null && state.getVersion() == null) {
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
            if (state.getExchangeProtectionReady() == null) {
                state.setExchangeProtectionReady(false);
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
            if (state.getId() == null) {
                QuantStrategyPositionState existing = findByInstanceAndLeg(state.getInstanceId(), state.getLegKey());
                if (existing == null) {
                    if (state.getVersion() == null) {
                        state.setVersion(0);
                    }
                    mapper.insert(state);
                } else {
                    throw new StateConflictException(state.getInstanceId());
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
        state.setPendingNotFoundConfirmations(0);
        state.setPendingTargetQuantity(null);
        state.setRecoveryRequired(false);
        state.setUnsafeRecovery(false);
        save(state);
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
        clearPendingOrderFacts(state);
        state.setRecoveryRequired(true);
        state.setUnsafeRecovery(true);
        save(state);
    }

    /**
     * 持仓已确认关闭且保护单清理流程已结束后，统一落库最终恢复门禁状态。
     * pendingTargetQuantity 属于策略专属字段，由调用方在进入本方法前处理。
     */
    @Transactional(rollbackFor = Exception.class)
    public void updateClosedProtectionCleanup(QuantStrategyPositionState state, boolean cleaned) {
        if (state == null) {
            return;
        }
        if (!"CLOSED".equals(state.getStatus()) || state.getPositionQty() == null
            || state.getPositionQty().signum() != 0) {
            throw new IllegalStateException("保护清理结果只能应用于已归零的关闭持仓状态");
        }
        clearPendingOrderFacts(state);
        state.setRecoveryRequired(!cleaned);
        state.setUnsafeRecovery(!cleaned);
        save(state);
    }

    /**
     * 快照确认空仓后先归零关联策略状态，但保留恢复位等待运行时封锁平仓 K 线并清理保护单。
     */
    @Transactional(rollbackFor = Exception.class)
    public void markClosedByPositionId(Long positionId) {
        if (positionId == null) {
            return;
        }
        mapper.selectList(new LambdaQueryWrapper<QuantStrategyPositionState>().eq(QuantStrategyPositionState::getPositionId, positionId).ne(QuantStrategyPositionState::getStatus
            , "CLOSED")).stream().filter(this::isClosableFromFlatPositionSnapshot).forEach(this::markClosedAwaitingCandleFence);
    }

    private boolean isClosableFromFlatPositionSnapshot(QuantStrategyPositionState state) {
        return "OPEN".equals(state.getStatus()) && state.getPendingAction() == null && !Boolean.TRUE.equals(state.getRecoveryRequired())
            && !Boolean.TRUE.equals(state.getUnsafeRecovery());
    }
}
