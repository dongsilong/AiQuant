package org.dromara.quant.runtime.protection;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.protection.ProtectionExecutionPendingException;
import org.dromara.quant.protection.ProtectionTargetCoordinator;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.springframework.stereotype.Service;

/**
 * 维护活动 Runtime 的保护降级状态及保护恢复后的实例错误清理。
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyRuntimeProtectionStatusService {
    private final StrategyPositionStateService stateService;
    private final QuantStrategyInstanceMapper instanceMapper;

    public void markProtectionDegraded(ActiveRuntime runtime, String reason, RuntimeException ex) {
        if (runtime.state != null) {
            // 保护恢复只更新保护来源，不覆盖订单/持仓归属恢复状态。
            runtime.state.setProtectionRecoveryRequired(true);
            runtime.state.setRecoveryRequired(true);
            stateService.save(runtime.state);
            stateService.updateProtectionRecoveryState(runtime.state.getId(), true,
                Boolean.TRUE.equals(runtime.state.getProtectionUnsafeRecovery()));
        }
        // 保留运行时监管和本地退出能力，仅阻止下一次开仓。
        runtime.protection.setDegraded(true);
        if (isProtectionStatePending(ex)) {
            log.warn("{}：保护事实尚待交易所核实，保持开仓阻断 instanceId={} symbol={} detail={}", reason, runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
            return;
        }
        runtime.instance.setLastError(reason + "，保留本地止损并等待恢复: " + ex.getMessage());
        instanceMapper.updateById(runtime.instance);
        log.error("{} instanceId={} symbol={}", reason, runtime.instance.getId(), runtime.symbol.getSymbol(), ex);
    }

    /** 只有持仓已确认关闭且恢复/保护清理均结束后，才解除 Runtime 保护降级标记。 */
    public void clearProtectionDegradedAfterConfirmedFlat(ActiveRuntime runtime) {
        QuantStrategyPositionState state = runtime.state;
        if (runtime.position == null && state != null && "CLOSED".equals(state.getStatus()) && !runtime.hasPendingAction()
            && !Boolean.TRUE.equals(state.getRecoveryRequired()) && !Boolean.TRUE.equals(state.getUnsafeRecovery())
            && !runtime.protection.isCleanupPending() && !runtime.protection.protectionSyncing.get()) {
            runtime.protection.setDegraded(false);
        }
    }

    /** 仅在整轮保护同步已确认成功后清除本功能写入的旧错误，避免覆盖其他运行错误。 */
    public void clearProtectionErrorAfterConfirmedSync(ActiveRuntime runtime) {
        String lastError = runtime.instance.getLastError();
        if (lastError == null || !lastError.startsWith("交易所保护创建/同步失败")) {
            return;
        }
        runtime.instance.setLastError("");
        if (instanceMapper.updateById(runtime.instance) != 1) {
            runtime.instance.setLastError(lastError);
            log.warn("保护状态已恢复，但策略实例旧错误未能清除 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
        }
    }
    boolean isProtectionStatePending(RuntimeException ex) {
        return ex instanceof ProtectionExecutionPendingException || ex instanceof ProtectionTargetCoordinator.PendingTargetException;
    }
}
