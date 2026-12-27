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

    /** Load both hedge legs in one local query; SINGLE state is deliberately excluded. */
    public java.util.List<QuantStrategyPositionState> findHedgeLegs(Long instanceId) {
        if (instanceId == null) return java.util.List.of();
        return mapper.selectList(new LambdaQueryWrapper<QuantStrategyPositionState>()
            .eq(QuantStrategyPositionState::getInstanceId, instanceId)
            .in(QuantStrategyPositionState::getLegKey, java.util.List.of("LONG", "SHORT")));
    }

    /**
     * One immediate durable update for an owned SINGLE mark peak. Bump the full-state version
     * so a concurrently loaded full-state writer cannot regress these facts.
     */
    public int updateSingleMarkPeak(QuantStrategyPositionState state, BigDecimal markPrice, BigDecimal rate, int step) {
        if (state == null || state.getId() == null || state.getInstanceId() == null
            || state.getPositionId() == null || state.getPositionCycleKey() == null
            || !"SINGLE".equals(normalizeLegKey(state.getLegKey())) || state.getVersion() == null
            || !("LONG".equals(state.getDirection()) || "SHORT".equals(state.getDirection()))
            || markPrice == null || markPrice.signum() <= 0 || rate == null || step < 0) return 0;
        Object lock = locks.computeIfAbsent(new PositionStateKey(state.getInstanceId(), "SINGLE"), ignored -> new Object());
        synchronized (lock) {
            Integer expectedVersion = state.getVersion();
            LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
            int updated = mapper.updateSingleMarkPeak(state.getId(), state.getInstanceId(), state.getPositionId(),
                state.getPositionCycleKey(), state.getDirection(), expectedVersion, markPrice, rate, step, now);
            if (updated == 1) {
                state.setVersion(Math.addExact(expectedVersion, 1));
                state.setUpdatedAt(now);
            }
            return updated;
        }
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

    public int updateHedgeLadderState(QuantStrategyPositionState state, BigDecimal markPrice,
                                      BigDecimal maximumReturnRate, int highestStep) {
        if (state == null || state.getId() == null || state.getPositionId() == null
            || state.getPositionCycleKey() == null || markPrice == null || maximumReturnRate == null) {
            return 0;
        }
        return mapper.updateHedgeLadderState(state.getId(), state.getPositionId(), state.getPositionCycleKey(),
            markPrice, maximumReturnRate, highestStep);
    }

    public int confirmHedgeProtectionStep(QuantStrategyPositionState state, int step, BigDecimal triggerPrice) {
        if (state == null || state.getId() == null || state.getPositionId() == null
            || state.getPositionCycleKey() == null || step < 0 || triggerPrice == null) {
            return 0;
        }
        return mapper.confirmHedgeProtectionStep(state.getId(), state.getPositionId(), state.getPositionCycleKey(),
            step, triggerPrice);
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
    public boolean updateHedgeProtectionRecoveryByCycle(Long stateId, Long positionId, String cycleKey, boolean required) {
        return stateId != null && positionId != null && cycleKey != null && !cycleKey.isBlank()
            && mapper.updateHedgeProtectionRecoveryByCycle(stateId, positionId, cycleKey, required) == 1;
    }

    /** Clear only the exact, still closed cycle that was checked. */
    public boolean clearProtectionRecoveryStateIfUnchanged(QuantStrategyPositionState state) {
        return state != null && state.getId() != null && state.getPositionId() != null
            && state.getPositionCycleKey() != null && state.getUpdatedAt() != null
            && state.getProtectionRecoveryRevision() != null
            && mapper.clearProtectionRecoveryStateIfUnchanged(state.getId(), state.getPositionId(),
                state.getPositionCycleKey(), state.getUpdatedAt(), state.getProtectionRecoveryRevision()) == 1;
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
        return mapper.selectList(unclosedQuery(legKey));
    }

    /** Supervisor discovery needs only the instance identity, not persisted protection snapshots. */
    public java.util.List<Long> findUnclosedInstanceIds() {
        return mapper.selectList(unclosedQuery("SINGLE").select(QuantStrategyPositionState::getInstanceId))
            .stream().map(QuantStrategyPositionState::getInstanceId).toList();
    }

    private LambdaQueryWrapper<QuantStrategyPositionState> unclosedQuery(String legKey) {
        return new LambdaQueryWrapper<QuantStrategyPositionState>()
            .eq(QuantStrategyPositionState::getLegKey, normalizeLegKey(legKey))
            .ne(QuantStrategyPositionState::getStatus, "CLOSED")
            .and(query -> query.gt(QuantStrategyPositionState::getPositionQty, BigDecimal.ZERO)
                .or().isNotNull(QuantStrategyPositionState::getPendingAction)
                .or().eq(QuantStrategyPositionState::getStatus, "PROTECTION_CLEANUP"));
    }

    /** Keyset pagination prevents permanently failing early rows from starving later notification facts. */
    public java.util.List<QuantStrategyPositionState> findPendingOpenNotificationsAfter(Long afterId) {
        LambdaQueryWrapper<QuantStrategyPositionState> query = new LambdaQueryWrapper<QuantStrategyPositionState>()
            .eq(QuantStrategyPositionState::getLegKey, "SINGLE")
            .isNotNull(QuantStrategyPositionState::getOpenNotificationSnapshot);
        if (afterId != null) {
            query.gt(QuantStrategyPositionState::getId, afterId);
        }
        return mapper.selectList(query
            .orderByAsc(QuantStrategyPositionState::getId)
            .last("LIMIT 50"));
    }

    /** Clear only the snapshot that was successfully converted to a durable notification fact. */
    @Transactional(rollbackFor = Exception.class)
    public boolean clearOpenNotificationSnapshot(QuantStrategyPositionState state, String snapshot) {
        return state != null && state.getId() != null && state.getPositionId() != null
            && state.getPositionCycleKey() != null && snapshot != null
            && mapper.clearOpenNotificationSnapshot(state.getId(), state.getPositionId(),
                state.getPositionCycleKey(), snapshot) == 1;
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
        org.dromara.quant.runtime.telemetry.SingleOpenCommitTelemetry.observeSavedState(state);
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
     * 双向腿快照确认空仓后保留保护单清理责任，不创建普通策略的平仓K线封锁恢复源。
     */
    @Transactional(rollbackFor = Exception.class)
    public void markClosedAwaitingProtectionCleanup(QuantStrategyPositionState state) {
        if (state == null) {
            return;
        }
        if (!("LONG".equals(state.getLegKey()) || "SHORT".equals(state.getLegKey()))
            || state.getPositionId() == null || state.getPositionId() <= 0
            || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            || Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            || Boolean.TRUE.equals(state.getUnsafeRecovery())) {
            throw new IllegalStateException("双向持仓空仓收敛缺少明确周期身份或仍有非保护恢复风险");
        }
        state.setStatus("CLOSED");
        state.setPositionQty(BigDecimal.ZERO);
        state.setPendingAction(null);
        state.setPendingIdempotencyKey(null);
        state.setPendingClientOrderId(null);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(null);
        state.setRecoveryRequired(true);
        state.setUnsafeRecovery(false);
        state.setProtectionRecoveryRequired(true);
        state.setProtectionUnsafeRecovery(false);
        save(state);
        updateProtectionRecoveryState(state.getId(), true, false);
    }

    /**
     * 快照确认空仓后先归零关联策略状态，但保留恢复位等待运行时封锁平仓 K 线并清理保护单。
     */
    @Transactional(rollbackFor = Exception.class)
    public void markClosedByPositionId(Long positionId) {
        markClosedByPositionId(positionId, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public void markClosedByPositionId(Long positionId, String legKey) {
        if (positionId == null) {
            return;
        }
        var query = new LambdaQueryWrapper<QuantStrategyPositionState>()
            .eq(QuantStrategyPositionState::getPositionId, positionId)
            .ne(QuantStrategyPositionState::getStatus, "CLOSED");
        if (legKey != null) {
            query.eq(QuantStrategyPositionState::getLegKey, normalizeLegKey(legKey));
        }
        mapper.selectList(query).stream()
            .filter(this::isClosableFromFlatPositionSnapshot)
            .forEach(state -> {
                if ("SINGLE".equals(state.getLegKey())) {
                    markClosedAwaitingCandleFence(state);
                } else {
                    markClosedAwaitingProtectionCleanup(state);
                }
            });
    }

    private boolean isClosableFromFlatPositionSnapshot(QuantStrategyPositionState state) {
        return state != null && "OPEN".equals(state.getStatus()) && state.getPendingAction() == null
            && !Boolean.TRUE.equals(state.getUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            && !Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            && (!Boolean.TRUE.equals(state.getRecoveryRequired())
                || Boolean.TRUE.equals(state.getProtectionRecoveryRequired()))
            && (("SINGLE".equals(state.getLegKey()))
                || (("LONG".equals(state.getLegKey()) || "SHORT".equals(state.getLegKey()))
                    && state.getPositionId() != null && state.getPositionId() > 0
                    && state.getPositionCycleKey() != null && !state.getPositionCycleKey().isBlank()));
    }
}
