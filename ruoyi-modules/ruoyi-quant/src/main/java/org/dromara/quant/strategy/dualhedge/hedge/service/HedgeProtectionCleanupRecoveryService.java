package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.protection.ProtectionOrderService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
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
import java.util.Set;

/**
 * LONG/SHORT 独立保护清理恢复；不复用要求整个交易对空仓的 SINGLE 恢复流程。
 */
@Service
@RequiredArgsConstructor
public class HedgeProtectionCleanupRecoveryService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(HedgeProtectionCleanupRecoveryService.class);
    private static final Set<String> TERMINAL_PROTECTION_STATUSES = Set.of("CANCELED", "EXPIRED", "REJECTED", "FINISHED");
    private static final Set<String> LEGACY_PROTECTION_ORDER_TYPES =
        Set.of("STOP", "STOP_MARKET", "TAKE_PROFIT", "TAKE_PROFIT_MARKET", "TRAILING_STOP_MARKET");

    private final StrategyPositionStateService stateService;
    private final QuantStrategyInstanceMapper instanceMapper;
    private final QuantStrategyMapper strategyMapper;
    private final QuantCredentialMapper credentialMapper;
    private final QuantStrategySymbolMapper strategySymbolMapper;
    private final QuantSymbolMapper symbolMapper;
    private final TradeExecutionApplicationService executionService;
    private final ExchangeGateway gateway;
    private final ProtectionOrderService protectionOrderService;

    /**
     * 每轮按腿扫描。重复执行由保护目标租约和状态 CAS 收敛。
     */
    public void recoverPending() {
        recoverLeg("LONG");
        recoverLeg("SHORT");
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
        QuantCredential credential = credentialMapper.selectById(instance.getCredentialId());
        QuantStrategySymbol binding = strategySymbolMapper.selectById(instance.getStrategySymbolId());
        QuantSymbol symbol = binding == null ? null : symbolMapper.selectById(binding.getSymbolId());
        if (credential == null || symbol == null || symbol.getSymbol() == null || symbol.getSymbol().isBlank()) {
            return;
        }

        boolean paper = "PAPER".equalsIgnoreCase(credential.getRunMode());
        if (!paper && !isLegFlat(credential, symbol.getSymbol(), legKey)) {
            return;
        }
        if (!protectionOrderService.cancelActiveProtectionOrders(
            credential.getId(), latest.getPositionId(), latest.getPositionCycleKey(), !paper)) {
            return;
        }
        if (!paper && hasExchangeProtectionForLeg(credential, symbol.getSymbol(), legKey)) {
            return;
        }

        QuantStrategyPositionState confirmed = stateService.findByInstance(latest.getInstanceId(), legKey);
        if (!sameClosedCycle(latest, confirmed) || !hasProtectionRecovery(confirmed)) {
            return;
        }
        if (!stateService.clearProtectionRecoveryStateIfUnchanged(confirmed)) {
            log.debug("双腿保护清理状态已被并发更新，保留本轮结果 instanceId={} legKey={} positionId={}",
                latest.getInstanceId(), legKey, latest.getPositionId());
        }
    }

    private boolean isLegFlat(QuantCredential credential, String symbol, String legKey) {
        List<ExchangeGateway.PositionSnapshot> snapshots =
            gateway.queryPositions(executionService.toCredential(credential), symbol);
        if (snapshots == null) {
            return false;
        }
        for (ExchangeGateway.PositionSnapshot snapshot : snapshots) {
            if (snapshot == null || snapshot.symbol() == null || !symbol.equalsIgnoreCase(snapshot.symbol())
                || snapshot.side() == null || snapshot.quantity() == null) {
                return false;
            }
            String exchangeSide = snapshot.side().toUpperCase(java.util.Locale.ROOT);
            if (!"LONG".equals(exchangeSide) && !"SHORT".equals(exchangeSide)) {
                return false;
            }
            if (legKey.equals(exchangeSide) && snapshot.quantity().signum() != 0) {
                return false;
            }
        }
        // BinanceGatewayAdapter 只返回非零仓位；成功查询且目标方向缺席即证明该腿归零。
        return true;
    }

    private boolean hasExchangeProtectionForLeg(QuantCredential credential, String symbol, String legKey) {
        List<ExchangeGateway.ProtectionOrderSnapshot> orders =
            gateway.queryProtectionOrders(executionService.toCredential(credential), symbol);
        if (orders == null) {
            return true;
        }
        for (ExchangeGateway.ProtectionOrderSnapshot order : orders) {
            if (order == null || order.symbol() == null) {
                return true;
            }
            if (!symbol.equalsIgnoreCase(order.symbol())) {
                continue;
            }
            if (order.positionSide() == null) {
                return true;
            }
            String side = order.positionSide().toUpperCase(java.util.Locale.ROOT);
            if (!"LONG".equals(side) && !"SHORT".equals(side)) {
                return true;
            }
            if (legKey.equals(side) && !TERMINAL_PROTECTION_STATUSES.contains(
                order.status() == null ? "" : order.status().toUpperCase(java.util.Locale.ROOT))) {
                return true;
            }
        }

        // 兼容迁移前通过普通 openOrders 创建的 STOP/TAKE_PROFIT 条件单。
        List<ExchangeGateway.OrderSnapshot> legacyOrders = gateway.queryOrders(
            executionService.toCredential(credential), symbol);
        if (legacyOrders == null) {
            return true;
        }
        for (ExchangeGateway.OrderSnapshot order : legacyOrders) {
            if (order == null || order.symbol() == null) {
                return true;
            }
            if (!symbol.equalsIgnoreCase(order.symbol())
                || !LEGACY_PROTECTION_ORDER_TYPES.contains(
                    order.type() == null ? "" : order.type().toUpperCase(java.util.Locale.ROOT))) {
                continue;
            }
            if (order.positionSide() == null) {
                return true;
            }
            String side = order.positionSide().toUpperCase(java.util.Locale.ROOT);
            if (!"LONG".equals(side) && !"SHORT".equals(side)) {
                return true;
            }
            if (legKey.equals(side) && !TERMINAL_PROTECTION_STATUSES.contains(
                order.status() == null ? "" : order.status().toUpperCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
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
