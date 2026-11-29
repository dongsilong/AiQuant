package org.dromara.quant.strategy.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 插件版本退役前的数据库引用审计。
 * 只审计策略定义和仍需监管的持仓周期，不把已完成且保护清理完成的历史记录当作运行依赖。
 */
@RequiredArgsConstructor
@Service
public class StrategyPluginVersionAuditService {
    private final QuantStrategyMapper strategyMapper;
    private final QuantStrategyInstanceMapper instanceMapper;
    private final StrategyPositionStateService positionStateService;

    /**
     * 返回阻止指定插件版本退役的数据库引用。
     */
    public List<String> findRetirementBlockers(String pluginCode, String pluginVersion) {
        List<String> blockers = new ArrayList<>();
        List<QuantStrategy> strategies = strategyMapper.selectList(
            new LambdaQueryWrapper<QuantStrategy>().eq(QuantStrategy::getPluginCode, pluginCode));
        Map<Long, QuantStrategy> strategiesById = new HashMap<>();
        for (QuantStrategy strategy : strategies) {
            strategiesById.put(strategy.getId(), strategy);
            if (pluginVersion.equals(strategy.getPluginVersion())) {
                blockers.add("策略定义仍绑定该版本: strategyId=" + strategy.getId());
            } else if (strategy.getPluginVersion() == null || strategy.getPluginVersion().isBlank()) {
                blockers.add("策略定义版本未确认: strategyId=" + strategy.getId());
            }
        }

        List<QuantStrategyPositionState> states = new ArrayList<>(positionStateService.findUnclosed());
        states.addAll(positionStateService.findClosedProtectionCleanupPending());
        Set<Long> instanceIds = states.stream().map(QuantStrategyPositionState::getInstanceId)
            .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        Map<Long, Long> strategyIdByInstanceId = new HashMap<>();
        if (!instanceIds.isEmpty()) {
            for (QuantStrategyInstance instance : instanceMapper.selectBatchIds(instanceIds)) {
                strategyIdByInstanceId.put(instance.getId(), instance.getStrategyId());
            }
        }
        Set<String> reportedCycles = new HashSet<>();
        for (QuantStrategyPositionState state : states) {
            Long strategyId = strategyIdByInstanceId.get(state.getInstanceId());
            QuantStrategy strategy = strategyId == null ? null : strategiesById.get(strategyId);
            String strategyPluginCode = strategy == null ? null : strategy.getPluginCode();
            SnapshotReference reference = snapshotReference(
                state.getStrategyParamsSnapshot(), strategyPluginCode, pluginCode, pluginVersion);
            if (reference != SnapshotReference.NO_REFERENCE) {
                String cycle = String.valueOf(state.getInstanceId()) + ":" + String.valueOf(state.getPositionCycleKey());
                if (reportedCycles.add(cycle)) {
                    String reason = switch (reference) {
                        case EXACT_REFERENCE -> "未完成持仓快照仍引用该插件版本";
                        case UNKNOWN_VERSION -> "未完成持仓快照插件版本无法确认";
                        case LEGACY_UNKNOWN -> "未完成持仓为旧格式快照，无法确认插件版本";
                        case NO_REFERENCE -> throw new IllegalStateException("unreachable");
                    };
                    blockers.add(reason + ": instanceId=" + state.getInstanceId()
                        + ", cycleKey=" + state.getPositionCycleKey());
                }
            }
        }
        return List.copyOf(blockers);
    }

    /**
     * 退役流程必须先调用此方法；存在任何引用或无法确认的历史快照时 fail-closed。
     */
    public void assertCanRetire(String pluginCode, String pluginVersion) {
        List<String> blockers = findRetirementBlockers(pluginCode, pluginVersion);
        if (!blockers.isEmpty()) {
            throw new ServiceException("插件版本仍被策略或未完成持仓引用，禁止退役: "
                + pluginCode + "@" + pluginVersion + "；" + String.join("；", blockers));
        }
    }

    static SnapshotReference snapshotReference(String snapshotJson, String strategyPluginCode,
                                               String pluginCode, String pluginVersion) {
        if (snapshotJson == null || snapshotJson.isBlank()) {
            return pluginCode.equals(strategyPluginCode)
                ? SnapshotReference.LEGACY_UNKNOWN : SnapshotReference.NO_REFERENCE;
        }
        try {
            Map<String, Object> snapshot = QuantJsonMapper.readMap(snapshotJson);
            Object snapshotCode = snapshot.get("_quantPluginCode");
            Object snapshotVersion = snapshot.get("_quantPluginVersion");
            if (snapshotCode == null && snapshotVersion == null) {
                return pluginCode.equals(strategyPluginCode)
                    ? SnapshotReference.LEGACY_UNKNOWN : SnapshotReference.NO_REFERENCE;
            }
            if (snapshotCode == null || snapshotVersion == null) {
                return pluginCode.equals(String.valueOf(snapshotCode)) || snapshotCode == null
                    && pluginCode.equals(strategyPluginCode)
                    ? SnapshotReference.UNKNOWN_VERSION : SnapshotReference.NO_REFERENCE;
            }
            if (!pluginCode.equals(String.valueOf(snapshotCode))) {
                return SnapshotReference.NO_REFERENCE;
            }
            return pluginVersion.equals(String.valueOf(snapshotVersion))
                ? SnapshotReference.EXACT_REFERENCE : SnapshotReference.NO_REFERENCE;
        } catch (Exception ex) {
            return pluginCode.equals(strategyPluginCode)
                ? SnapshotReference.LEGACY_UNKNOWN : SnapshotReference.NO_REFERENCE;
        }
    }

    enum SnapshotReference {
        EXACT_REFERENCE,
        UNKNOWN_VERSION,
        LEGACY_UNKNOWN,
        NO_REFERENCE
    }
}
