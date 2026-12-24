package org.dromara.quant.runtime.protection;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.exchange.ExchangeCredentialFactory;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;

/**
 * 清理活动 Runtime 对应持仓周期的过期保护单，并在事实不完整时保留恢复门禁。
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyRuntimeProtectionCleanupService {
    private final ExchangeGateway gateway;
    private final StrategyProtectionCapability protectionOrderService;
    private final StrategyPositionStateService stateService;
    private final QuantStrategyInstanceMapper instanceMapper;

    public boolean cancelStaleProtection(ActiveRuntime runtime) {
        if (runtime == null) {
            return false;
        }
        QuantStrategyPositionState state = runtime.state;
        boolean live = !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        Long positionId = state == null ? null : state.getPositionId();
        boolean success;

        if (positionId != null) {
            success = protectionOrderService.cancelActiveProtectionOrders(runtime.credential.getId(), positionId, live);
        } else {
            // 旧状态缺少 positionId 时，不能直接当作“没有保护单”放行。
            // LIVE/TESTNET 必须先确认交易所该交易对空仓，再按交易对清理所有活动保护单。
            if (live) {
                List<ExchangeGateway.PositionSnapshot> snapshots;
                try {
                    snapshots = gateway.queryPositions(ExchangeCredentialFactory.from(runtime.credential), runtime.symbol.getSymbol());
                } catch (RuntimeException ex) {
                    markProtectionCleanupUnresolved(runtime, state, "缺少 positionId 且无法核实交易所持仓");
                    log.warn("缺少 positionId，无法确认交易所空仓，保留开仓阻断 instanceId={} symbol={} errorType={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName());
                    return false;
                }
                boolean exchangeFlat = snapshots != null && snapshots.stream()
                    .allMatch(snapshot -> snapshot.quantity() != null && snapshot.quantity().signum() == 0);
                if (!exchangeFlat) {
                    markProtectionCleanupUnresolved(runtime, state, "缺少 positionId 且交易所持仓非空或未知");
                    log.warn("缺少 positionId，交易所持仓非空或结果不完整，保留开仓阻断 instanceId={} symbol={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol());
                    return false;
                }
            }
            success = protectionOrderService.cancelActiveProtectionOrdersForSymbol(
                runtime.credential.getId(), runtime.symbol.getSymbol(), live);
        }

        if (success && live) {
            try {
                List<ExchangeGateway.ProtectionOrderSnapshot> remaining = gateway.queryProtectionOrders(
                    ExchangeCredentialFactory.from(runtime.credential), runtime.symbol.getSymbol());
                success = remaining != null && remaining.isEmpty();
                if (!success) {
                    log.warn("本地保护单撤销后交易所仍有活动保护单或查询结果不完整，保留恢复阻断 instanceId={} positionId={} symbol={} remainingCount={}",
                        runtime.instance.getId(), positionId, runtime.symbol.getSymbol(), remaining == null ? null : remaining.size());
                }
            } catch (RuntimeException ex) {
                success = false;
                log.warn("本地保护单撤销后无法核实交易所活动保护单，保留恢复阻断 instanceId={} positionId={} symbol={} errorType={}",
                    runtime.instance.getId(), positionId, runtime.symbol.getSymbol(), ex.getClass().getSimpleName());
            }
        }

        runtime.protection.setCleanupPending(!success);
        if (state != null) {
            // 只有保护单清理已确认成功才清除恢复标志；失败时继续 fail-closed。
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            state.setPendingAction(null);
            state.setPendingClientOrderId(null);
            state.setPendingOrderId(null);
            state.setPendingOrderTime(null);
            state.setPendingIdempotencyKey(null);
            state.setProtectionRecoveryRequired(!success);
            state.setProtectionUnsafeRecovery(!success);
            state.setRecoveryRequired(!success || Boolean.TRUE.equals(state.getOtherRecoveryRequired()));
            state.setUnsafeRecovery(!success || Boolean.TRUE.equals(state.getOtherUnsafeRecovery()));
            stateService.save(state);
            stateService.updateProtectionRecoveryState(state.getId(), !success, !success);
        }
        if (!success) {
            log.warn("持仓保护单清理未确认，已保留恢复阻断 instanceId={} positionId={} symbol={}",
                runtime.instance.getId(), positionId, runtime.symbol.getSymbol());
            return false;
        }
        log.info("持仓保护单已确认清理 instanceId={} positionId={} symbol={} live={}",
            runtime.instance.getId(), positionId, runtime.symbol.getSymbol(), live);
        return true;
    }

    private void markProtectionCleanupUnresolved(ActiveRuntime runtime, QuantStrategyPositionState state, String reason) {
        runtime.protection.setCleanupPending(true);
        if (state != null) {
            // 只记录“需恢复”，不能在交易所事实未知时伪造 CLOSED 或清除待执行身份。
            state.setProtectionRecoveryRequired(true);
            state.setProtectionUnsafeRecovery(true);
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            stateService.save(state);
            stateService.updateProtectionRecoveryState(state.getId(), true, true);
        }
        runtime.instance.setLastError(reason + "，已暂停新开仓并等待再次核实");
        instanceMapper.updateById(runtime.instance);
    }

    /**
     * 只有交易所持仓确认归零后才清理该周期保护记录。
     */
    ProtectionCleanupResult cleanupProtectionIfExchangeFlat(ActiveRuntime runtime, Long positionId, String cycleKey, boolean live, String reason) {
        List<ExchangeGateway.PositionSnapshot> snapshots;
        try {
            snapshots = gateway.queryPositions(ExchangeCredentialFactory.from(runtime.credential), runtime.symbol.getSymbol());
        } catch (RuntimeException ex) {
            log.warn("{}时无法确认交易所持仓，保留所有保护单 instanceId={} positionId={} symbol={} error={}", reason, runtime.instance.getId(), positionId, runtime.symbol.getSymbol(),
                ex.getClass().getSimpleName());
            return new ProtectionCleanupResult(false, false);
        }
        boolean exchangeFlat = snapshots != null && snapshots.stream()
            .allMatch(snapshot -> snapshot.quantity() != null && snapshot.quantity().signum() == 0);
        if (!exchangeFlat) {
            log.warn("{}时交易所仍有持仓或持仓结果不完整，保留所有保护单 instanceId={} positionId={} symbol={}", reason, runtime.instance.getId(), positionId, runtime.symbol.getSymbol());
            return new ProtectionCleanupResult(false, false);
        }
        boolean cleaned = protectionOrderService.cancelActiveProtectionOrders(runtime.credential.getId(), positionId, cycleKey, live);
        if (cleaned && live) {
            // Local journal cleanup alone cannot prove that no unmatched exchange-side algo order remains.
            List<ExchangeGateway.ProtectionOrderSnapshot> remaining = gateway.queryProtectionOrders(
                ExchangeCredentialFactory.from(runtime.credential), runtime.symbol.getSymbol());
            cleaned = remaining != null && remaining.isEmpty();
        }
        return new ProtectionCleanupResult(true, cleaned);
    }

    record ProtectionCleanupResult(boolean exchangeFlat, boolean cleaned) {
    }
}
