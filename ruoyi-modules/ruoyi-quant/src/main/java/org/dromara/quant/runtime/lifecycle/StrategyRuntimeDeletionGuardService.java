package org.dromara.quant.runtime.lifecycle;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.StrategyRuntimeExtensionCoordinator;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;

/** Keeps strategy deletion blocked while position, execution, or protection facts remain unresolved. */
@RequiredArgsConstructor
@Service
public class StrategyRuntimeDeletionGuardService {
    private final StrategyRuntimeExtensionCoordinator runtimeExtensionCoordinator;
    private final StrategyProtectionCapability protectionOrderService;
    private final StrategyPositionStateService stateService;
    private final ExecutionRecordService executionRecordService;

    public boolean hasUnresolvedPositionFacts(Set<Long> instanceIds, String pluginCode,
                                             Map<Long, ActiveRuntime> activeRuntimes) {
        if (instanceIds == null || instanceIds.isEmpty()) {
            return false;
        }
        return hasUnresolvedPositionFacts(instanceIds, runtimeExtensionCoordinator.unresolvedInstanceIds(pluginCode), activeRuntimes);
    }

    public boolean hasUnresolvedPositionFacts(Set<Long> instanceIds, String pluginCode, Long strategyId,
                                             Map<Long, ActiveRuntime> activeRuntimes) {
        if (strategyId == null) {
            throw new IllegalArgumentException("策略删除事实检查必须提供策略 ID");
        }
        if (instanceIds != null && !instanceIds.isEmpty()
            && hasUnresolvedPositionFacts(instanceIds, pluginCode, activeRuntimes)) {
            return true;
        }
        return !executionRecordService.findUnresolvedByStrategy(strategyId).isEmpty()
            || protectionOrderService.hasUnresolvedOrdersForStrategy(strategyId)
            || runtimeExtensionCoordinator.hasUnresolvedFactsForStrategy(pluginCode, strategyId);
    }

    public boolean hasUnresolvedPositionFacts(Set<Long> instanceIds, Set<Long> unresolvedExtensionInstances,
                                             Map<Long, ActiveRuntime> activeRuntimes) {
        if (unresolvedExtensionInstances.stream().anyMatch(instanceIds::contains)) {
            return true;
        }
        if (protectionOrderService.hasUnresolvedOrdersForInstances(instanceIds)) {
            return true;
        }
        if (stateService.findUnclosed().stream().anyMatch(state -> instanceIds.contains(state.getInstanceId()))) {
            return true;
        }
        for (Long instanceId : instanceIds) {
            if (!executionRecordService.findUnresolvedByStrategyInstance(instanceId).isEmpty()) {
                return true;
            }
            ActiveRuntime runtime = activeRuntimes.get(instanceId);
            if (runtime != null && (runtime.hasPendingAction()
                || runtime.position != null && runtime.position.getQuantity() != null
                    && runtime.position.getQuantity().signum() != 0)) {
                return true;
            }
        }
        return false;
    }
}
