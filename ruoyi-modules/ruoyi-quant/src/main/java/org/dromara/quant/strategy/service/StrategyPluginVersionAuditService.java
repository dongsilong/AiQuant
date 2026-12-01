package org.dromara.quant.strategy.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.stereotype.Service;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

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
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyPluginVersionAuditService {
    private final QuantStrategyMapper strategyMapper;
    private final QuantStrategyInstanceMapper instanceMapper;
    private final StrategyPositionStateService positionStateService;
    private final StrategyPluginRegistry pluginRegistry;

    /**
     * 应用启动完成后执行一次只读诊断；单条插件缺失不会影响其他策略或应用启动。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void diagnosePluginVersionsOnStartup() {
        try {
            for (String diagnostic : auditMissingPluginVersions()) {
                log.warn("策略插件版本启动诊断: {}", diagnostic);
            }
        } catch (RuntimeException ex) {
            log.error("策略插件版本启动诊断执行失败；不影响应用启动", ex);
        }
    }

    /**
     * 返回阻止指定插件版本退役的数据库引用。
     */
    public List<String> findRetirementBlockers(String pluginCode, String pluginVersion) {
        List<String> blockers = new ArrayList<>();
        List<QuantStrategy> strategies = strategyMapper.selectList(new LambdaQueryWrapper<>());
        Map<Long, QuantStrategy> strategiesById = new HashMap<>();
        for (QuantStrategy strategy : strategies) {
            strategiesById.put(strategy.getId(), strategy);
            if (!pluginCode.equals(strategy.getPluginCode())) {
                continue;
            }
            if (pluginVersion.equals(strategy.getPluginVersion())) {
                blockers.add("策略定义仍绑定该版本: strategyId=" + strategy.getId());
            } else if (strategy.getPluginVersion() == null || strategy.getPluginVersion().isBlank()) {
                blockers.add("策略定义版本未确认: strategyId=" + strategy.getId());
            }
        }

        List<QuantStrategyPositionState> states = new ArrayList<>(positionStateService.findUnclosedAllLegs());
        states.addAll(positionStateService.findClosedProtectionCleanupPendingAllLegs());
        Set<Long> instanceIds = states.stream().map(QuantStrategyPositionState::getInstanceId)
            .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        Map<Long, Long> strategyIdByInstanceId = new HashMap<>();
        if (!instanceIds.isEmpty()) {
            for (QuantStrategyInstance instance : instanceMapper.selectList(new LambdaQueryWrapper<QuantStrategyInstance>().in(QuantStrategyInstance::getId, instanceIds))) {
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
     * 扫描策略定义和未完成持仓，报告当前部署缺失的精确插件版本。
     * 旧快照无法确认版本时只报告诊断，不擅自绑定当前最新版本。
     */
    public List<String> auditMissingPluginVersions() {
        List<String> diagnostics = new ArrayList<>();
        List<QuantStrategy> strategies = strategyMapper.selectList(new LambdaQueryWrapper<>());
        for (QuantStrategy strategy : strategies) {
            if (strategy.getPluginCode() == null || strategy.getPluginCode().isBlank()
                || strategy.getPluginVersion() == null || strategy.getPluginVersion().isBlank()) {
                diagnostics.add("策略定义插件身份不完整: strategyId=" + strategy.getId()
                    + ", pluginCode=" + strategy.getPluginCode()
                    + ", pluginVersion=" + strategy.getPluginVersion());
            } else if (!pluginRegistry.isRegistered(strategy.getPluginCode(), strategy.getPluginVersion())) {
                diagnostics.add("策略定义引用的插件版本未部署: strategyId=" + strategy.getId()
                    + ", pluginCode=" + strategy.getPluginCode()
                    + ", pluginVersion=" + strategy.getPluginVersion());
            }
        }

        List<QuantStrategyPositionState> states = new ArrayList<>(positionStateService.findUnclosedAllLegs());
        states.addAll(positionStateService.findClosedProtectionCleanupPendingAllLegs());
        Set<Long> instanceIds = states.stream().map(QuantStrategyPositionState::getInstanceId)
            .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        Map<Long, Long> strategyIdByInstanceId = new HashMap<>();
        if (!instanceIds.isEmpty()) {
            for (QuantStrategyInstance instance : instanceMapper.selectList(new LambdaQueryWrapper<QuantStrategyInstance>().in(QuantStrategyInstance::getId, instanceIds))) {
                strategyIdByInstanceId.put(instance.getId(), instance.getStrategyId());
            }
        }
        Set<String> reportedCycles = new HashSet<>();
        for (QuantStrategyPositionState state : states) {
            String cycle = String.valueOf(state.getInstanceId()) + ":" + String.valueOf(state.getPositionCycleKey());
            if (!reportedCycles.add(cycle)) {
                continue;
            }
            Long strategyId = strategyIdByInstanceId.get(state.getInstanceId());
            String location = "strategyId=" + strategyId + ", instanceId=" + state.getInstanceId()
                + ", positionId=" + state.getPositionId() + ", cycleKey=" + state.getPositionCycleKey();
            String snapshotJson = state.getStrategyParamsSnapshot();
            if (snapshotJson == null || snapshotJson.isBlank()) {
                diagnostics.add("未完成持仓快照缺失插件身份，历史版本无法确认: " + location);
                continue;
            }
            try {
                Map<String, Object> snapshot = QuantJsonMapper.readMap(snapshotJson);
                Object code = snapshot.get("_quantPluginCode");
                Object version = snapshot.get("_quantPluginVersion");
                if (code == null && version == null) {
                    diagnostics.add("未完成持仓为旧格式快照，历史插件版本无法确认: " + location);
                } else if (code == null || version == null) {
                    diagnostics.add("未完成持仓快照插件身份不完整: " + location
                        + ", pluginCode=" + code + ", pluginVersion=" + version);
                } else if (!pluginRegistry.isRegistered(String.valueOf(code), String.valueOf(version))) {
                    diagnostics.add("未完成持仓快照引用的插件版本未部署: " + location
                        + ", pluginCode=" + code + ", pluginVersion=" + version);
                }
            } catch (Exception ex) {
                diagnostics.add("未完成持仓快照无法解析，插件版本无法确认: " + location);
            }
        }
        return List.copyOf(diagnostics);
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
            return strategyPluginCode == null || pluginCode.equals(strategyPluginCode)
                ? SnapshotReference.LEGACY_UNKNOWN : SnapshotReference.NO_REFERENCE;
        }
        try {
            Map<String, Object> snapshot = QuantJsonMapper.readMap(snapshotJson);
            Object snapshotCode = snapshot.get("_quantPluginCode");
            Object snapshotVersion = snapshot.get("_quantPluginVersion");
            if (snapshotCode == null && snapshotVersion == null) {
                return strategyPluginCode == null || pluginCode.equals(strategyPluginCode)
                    ? SnapshotReference.LEGACY_UNKNOWN : SnapshotReference.NO_REFERENCE;
            }
            if (snapshotCode == null) {
                return SnapshotReference.UNKNOWN_VERSION;
            }
            if (snapshotVersion == null) {
                return pluginCode.equals(String.valueOf(snapshotCode))
                    ? SnapshotReference.UNKNOWN_VERSION : SnapshotReference.NO_REFERENCE;
            }
            if (!pluginCode.equals(String.valueOf(snapshotCode))) {
                return SnapshotReference.NO_REFERENCE;
            }
            return pluginVersion.equals(String.valueOf(snapshotVersion))
                ? SnapshotReference.EXACT_REFERENCE : SnapshotReference.NO_REFERENCE;
        } catch (Exception ex) {
            return SnapshotReference.LEGACY_UNKNOWN;
        }
    }

    enum SnapshotReference {
        EXACT_REFERENCE,
        UNKNOWN_VERSION,
        LEGACY_UNKNOWN,
        NO_REFERENCE
    }
}
