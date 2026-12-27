package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

/**
 * LONG/SHORT 独立保护清理恢复；不复用要求整个交易对空仓的 SINGLE 恢复流程。
 */
@Service
@RequiredArgsConstructor
public class HedgeProtectionCleanupRecoveryService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(HedgeProtectionCleanupRecoveryService.class);
    private final StrategyPositionStateService stateService;
    private final QuantStrategyInstanceMapper instanceMapper;
    private final QuantStrategyMapper strategyMapper;
    private final QuantStrategySymbolMapper strategySymbolMapper;
    private final QuantSymbolMapper symbolMapper;
    private final StrategyRuntimeExecutionCapability executionService;
    private final StrategyProtectionCapability protectionOrderService;

    /**
     * 每轮按腿扫描。重复执行由保护目标租约和状态 CAS 收敛。
     */
    public void recoverPending() {
        recoverLeg("LONG");
        recoverLeg("SHORT");
        protectionOrderService.recoverRetiredNativeWholeLegStops();
    }

    private void recoverLeg(String legKey) {
        for (QuantStrategyPositionState candidate : stateService.findClosedProtectionCleanupPending(legKey)) {
            try {
                recoverOne(candidate, legKey);
            } catch (RuntimeException ex) {
                log.warn("双腿保护清理恢复暂缓 instanceId={} legKey={} positionId={} reason={}",
                    candidate == null ? null : candidate.getInstanceId(), legKey,
                    candidate == null ? null : candidate.getPositionId(), ex.getMessage());
            }
        }
    }

    private void recoverOne(QuantStrategyPositionState candidate, String legKey) {
        if (candidate == null || candidate.getInstanceId() == null || !legKey.equals(candidate.getLegKey())) {
            return;
        }
        QuantStrategyPositionState latest = stateService.findByInstance(candidate.getInstanceId(), legKey);
        if (!sameClosedCycle(candidate, latest) || !hasProtectionRecovery(latest)) {
            return;
        }

        QuantStrategyInstance instance = instanceMapper.selectById(latest.getInstanceId());
        if (instance == null || instance.getStrategyId() == null || instance.getCredentialId() == null || instance.getStrategySymbolId() == null) {
            return;
        }
        QuantStrategy strategy = strategyMapper.selectById(instance.getStrategyId());
        if (strategy == null || !"dual_hedge_slope".equals(strategy.getPluginCode())) {
            return;
        }
        RuntimeCredentialSnapshot credential = executionService.requireRuntimeCredential(instance.getCredentialId());
        QuantStrategySymbol binding = strategySymbolMapper.selectById(instance.getStrategySymbolId());
        QuantSymbol symbol = binding == null ? null : symbolMapper.selectById(binding.getSymbolId());
        if (credential == null || credential.credentialId() == null || credential.runMode() == null
            || symbol == null || symbol.getSymbol() == null || symbol.getSymbol().isBlank()) {
            return;
        }

        boolean paper = "PAPER".equalsIgnoreCase(credential.runMode());
        if (!paper && !isLegFlat(credential.credentialId(), symbol.getSymbol(), legKey)) {
            return;
        }
        if (!protectionOrderService.cancelActiveProtectionOrders(
            credential.credentialId(), latest.getPositionId(), latest.getPositionCycleKey(), !paper)) {
            return;
        }
        if (!paper && protectionOrderService.hasActiveProtectionOrdersForPositionSide(
            credential.credentialId(), symbol.getSymbol(), legKey)) {
            return;
        }

        QuantStrategyPositionState confirmed = stateService.findByInstance(latest.getInstanceId(), legKey);
        if (!sameClosedCycle(latest, confirmed) || !hasProtectionRecovery(confirmed)
            || !Objects.equals(latest.getProtectionRecoveryRevision(), confirmed.getProtectionRecoveryRevision())) {
            return;
        }
        if (!stateService.clearProtectionRecoveryStateIfUnchanged(confirmed)) {
            log.debug("双腿保护清理状态已被并发更新，保留本轮结果 instanceId={} legKey={} positionId={}",
                latest.getInstanceId(), legKey, latest.getPositionId());
        }
    }

    private boolean isLegFlat(Long credentialId, String symbol, String legKey) {
        List<ExchangeGateway.PositionSnapshot> snapshots = executionService.queryPositionsForRuntime(credentialId);
        if (snapshots == null) return false;
        for (ExchangeGateway.PositionSnapshot snapshot : snapshots) {
            if (snapshot == null || snapshot.symbol() == null) return false;
            if (!symbol.equalsIgnoreCase(snapshot.symbol())) continue;
            if (snapshot.side() == null || snapshot.quantity() == null) return false;
            String exchangeSide = snapshot.side().toUpperCase(java.util.Locale.ROOT);
            if (!"LONG".equals(exchangeSide) && !"SHORT".equals(exchangeSide)) return false;
            if (legKey.equals(exchangeSide) && snapshot.quantity().signum() != 0) return false;
        }
        return true;
    }

    private static boolean sameClosedCycle(QuantStrategyPositionState expected, QuantStrategyPositionState actual) {
        return expected.getPositionId() != null
            && expected.getPositionCycleKey() != null && !expected.getPositionCycleKey().isBlank()
            && actual != null && Objects.equals(expected.getId(), actual.getId())
            && "CLOSED".equals(actual.getStatus())
            && actual.getPositionQty() != null && actual.getPositionQty().signum() == 0
            && actual.getPendingAction() == null
            && Objects.equals(expected.getPositionId(), actual.getPositionId())
            && Objects.equals(expected.getPositionCycleKey(), actual.getPositionCycleKey());
    }

    private static boolean hasProtectionRecovery(QuantStrategyPositionState state) {
        return Boolean.TRUE.equals(state.getProtectionRecoveryRequired())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery());
    }
}
