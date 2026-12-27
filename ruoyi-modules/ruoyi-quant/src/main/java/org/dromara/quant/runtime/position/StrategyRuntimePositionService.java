package org.dromara.quant.runtime.position;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.reconcile.TradingReconciliationService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.execution.StrategyRuntimeExecutionState;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.StrategyRuntimeCallbacks;
import org.dromara.quant.runtime.market.StrategyRuntimeContextService;
import org.dromara.quant.runtime.service.StrategyPositionStateRecoveryService;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.runtime.service.StrategyPositionStateSnapshotMerger;
import org.dromara.quant.strategy.*;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/** 读取与同步策略持仓事实，维护持仓周期状态。 */
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyRuntimePositionService {
    private final QuantStrategyInstanceMapper instanceMapper;
    private final QuantPositionMapper positionMapper;
    private final TradingReconciliationService reconciliationService;
    private final StrategyPositionStateService stateService;
    private final StrategyPositionStateRecoveryService positionStateRecoveryService;
    private final StrategyPositionPerformanceService positionPerformanceService;
    private final StrategyRuntimeContextService contextService;

    /** 更新普通恢复来源，并在内存中同步聚合门禁，避免 PAPER 恢复覆盖保护恢复状态。 */
    public void updateOtherRecoveryState(QuantStrategyPositionState state, boolean recoveryRequired, boolean unsafeRecovery) {
        state.setOtherRecoveryRequired(recoveryRequired);
        state.setOtherUnsafeRecovery(unsafeRecovery);
        state.setRecoveryRequired(recoveryRequired || Boolean.TRUE.equals(state.getProtectionRecoveryRequired()));
        state.setUnsafeRecovery(unsafeRecovery || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery()));
        stateService.updateOtherRecoveryState(state.getId(), recoveryRequired, unsafeRecovery);
    }

    /** 互斥只用于阻止新开仓，不能把同交易对的人工仓或其他策略仓接管为本轮持仓。 */
    public static boolean isExternalPosition(ActiveRuntime runtime, QuantPosition position) {
        if (!(runtime.plugin instanceof ExclusiveSymbolStrategy) || position == null) {
            return false;
        }
        var state = runtime.state;
        return state == null || "CLOSED".equals(state.getStatus()) || state.getPositionCycleKey() == null
            || state.getPositionId() == null || !state.getPositionId().equals(position.getId())
            || !Objects.equals(state.getDirection(), position.getPositionSide())
            || position.getProtectionCycleKey() != null && !state.getPositionCycleKey().equals(position.getProtectionCycleKey())
            || !"OPEN".equals(state.getPendingAction()) && state.getPositionQty() != null
                && position.getQuantity().compareTo(state.getPositionQty()) > 0;
    }

    public boolean hasStateVersionChanged(QuantStrategyPositionState expected, QuantStrategyPositionState latest) {
        if (expected == null) {
            return expected != latest;
        }
        if (latest == null) {
            return false;
        }
        return !Objects.equals(expected.getVersion(), latest.getVersion());
    }

    /**
     * 读取当前凭证和交易对的本地持仓事实。
     */
    public QuantPosition loadPosition(QuantCredential credential, String symbol, ExchangeGateway.Credential exchangeCredential) {
        if ("PAPER".equalsIgnoreCase(credential.getRunMode())) {
            return loadPosition(credential, symbol, exchangeCredential, null);
        }
        List<ExchangeGateway.PositionSnapshot> snapshots = reconciliationService.refreshSymbolPosition(credential, symbol, exchangeCredential);
        return loadPosition(credential, symbol, exchangeCredential, snapshots);
    }

    public QuantPosition loadPosition(QuantCredential credential, String symbol, ExchangeGateway.Credential exchangeCredential, List<ExchangeGateway.PositionSnapshot> snapshots) {
        if ("PAPER".equalsIgnoreCase(credential.getRunMode())) {
            List<QuantPosition> positions =
            positionMapper.selectList(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, credential.getId()).eq(QuantPosition::getSymbol, symbol).gt(QuantPosition::getQuantity, BigDecimal.ZERO));
            if (positions.size() > 1) {
                throw new IllegalStateException("PAPER 账户同一交易对存在多个非零方向持仓，拒绝自动接管: " + symbol);
            }
            return positions.isEmpty() ? null : positions.get(0);
        }
        if (snapshots == null) {
            throw new IllegalStateException("缺少 Binance 交易对持仓快照");
        }
        List<QuantPosition> localOpen =
positionMapper.selectList(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, credential.getId()).eq(QuantPosition::getSymbol, symbol).gt(QuantPosition::getQuantity, BigDecimal.ZERO));
        if (localOpen.size() > 1) {
            throw new IllegalStateException("同一凭证同一交易对存在多个非零持仓方向，当前运行时模型拒绝自动接管: " + symbol);
        }
        return localOpen.isEmpty() ? null : localOpen.get(0);
    }

    /**
     * 用当前持仓事实校准策略运行状态。
     */
    public void syncRuntimeStateWithPosition(ActiveRuntime runtime) {
        // 首止盈的交易所查询由后台对账完成；此入口只提交已有事实。
        syncRuntimeStateWithPosition(runtime, false);
    }

    /**
     * 将运行时策略状态与已核验的账户持仓事实对齐。
     */
    public void syncRuntimeStateWithPosition(ActiveRuntime runtime, boolean firstTpFilled) {
        if (runtime.position == null) {
            return;
        }
        if (runtime.state == null) {
            runtime.state = recoverState(runtime);
        }
        if (runtime.state.getPositionId() == null || !runtime.position.getId().equals(runtime.state.getPositionId())) {
            runtime.state.setPositionId(runtime.position.getId());
        }
        runtime.state.setPositionQty(runtime.position.getQuantity());
        if (firstTpFilled) {
            runtime.state.setFirstTakeProfitTriggered(true);
        }
        runtime.state.setStatus("OPEN");
        StrategyRuntimeExecutionState.clearPending(runtime.state);
        stateService.save(runtime.state);
    }

    /**
     * 根据持仓事实恢复策略运行状态。
     */
    public QuantStrategyPositionState recoverState(ActiveRuntime runtime) {
        log.error("历史持仓缺少冻结参数和首次止盈事实，保留已有保护并暂停自动接管 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
        return positionStateRecoveryService.recover(runtime.instance.getId(), runtime.position,
            contextService.resolveHardStopRatio(runtime),
            StrategyRuntimeContextService.writeParams(StrategyRuntimeContextService.positionLifecyclePolicy(runtime.plugin).legacyPositionParams(runtime.params)));
    }

    /**
     * 更新开仓后的最高/最低价格。
     */
    public boolean updateRuntimeExtrema(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, BigDecimal price) {
        if (runtime.state == null || runtime.position == null || price == null || price.signum() <= 0) {
            return !runtime.isStateRefreshRequired();
        }
        boolean changed = false;
        boolean priceExtremaChanged = false;
        if ("SHORT".equalsIgnoreCase(runtime.position.getPositionSide())) {
            if (runtime.state.getLowestPriceSinceEntry() == null || price.compareTo(runtime.state.getLowestPriceSinceEntry()) < 0) {
                runtime.state.setLowestPriceSinceEntry(price);
                changed = true;
                priceExtremaChanged = true;
            }
        } else if (runtime.state.getHighestPriceSinceEntry() == null || price.compareTo(runtime.state.getHighestPriceSinceEntry()) > 0) {
            runtime.state.setHighestPriceSinceEntry(price);
            changed = true;
            priceExtremaChanged = true;
        }
        var policy = StrategyRuntimeContextService.protectionPolicy(runtime.plugin);
        var frozen = contextService.hasFrozenProtectionFacts(runtime) ? contextService.frozenParams(runtime) : null;
        if (frozen != null && policy.supportsStepProtection(frozen)) {
            var event = new ExchangeGateway.MarketEvent("EXTREMA", runtime.symbol.getSymbol(),
                runtime.strategySymbol.getIntervalCode(), price, null, Instant.now());
            int reached = policy.reachedProtectionStep(contextService.buildPositionContext(runtime, price, event, frozen), frozen);
            if (runtime.state.getHighestStep() == null || reached > runtime.state.getHighestStep()) {
                runtime.state.setHighestStep(reached);
                runtime.extremaPriceEventPending |= contextService.usesMarkPricePeak(runtime, frozen);
                changed = true;
            }
        }
        if (changed) {
            runtime.extremaPersistencePending = true;
        }
        runtime.extremaPriceEventPending |= priceExtremaChanged;
        if (runtime.isStateRefreshRequired()) {
            return false;
        }
        if (runtime.extremaPersistencePending) {
            try {
                stateService.save(runtime.state);
            } catch (org.dromara.quant.runtime.service.StrategyPositionStateService.StateConflictException ex) {
                // 状态竞争不属于行情传输故障：保留本周期极值，暂停决策并由已有恢复线程重新取证。
                runtime.requireStateRefresh();
                runtime.invalidatePositionFacts();
                runtime.clearReconciliationBackoff();
                log.warn("持仓极值保存遇到状态版本冲突，保留行情连接并等待持仓重核 instanceId={} symbol={} version={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.state.getVersion());
                callbacks.reconcile(runtime);
                return false;
            }
            runtime.extremaPersistencePending = false;
            if (runtime.extremaPriceEventPending) {
                positionPerformanceService.publish(runtime);
                runtime.extremaPriceEventPending = false;
            }
        }
        return true;
    }

    /** 重载完整状态时保留同一持仓周期内尚未落库的极值，不覆盖持久化的新数量、待执行动作和恢复位。 */
    public void replaceRuntimeStatePreservingExtrema(ActiveRuntime runtime, QuantStrategyPositionState latest) {
        StrategyPositionStateSnapshotMerger.MergeResult merged = StrategyPositionStateSnapshotMerger.merge(
            runtime.instance.getId(), runtime.state, latest,
            runtime.extremaPersistencePending, runtime.extremaPriceEventPending,
            runtime.maximumReturnRatePersistencePending);
        runtime.state = merged.state();
        runtime.extremaPersistencePending = merged.extremaPersistencePending();
        runtime.extremaPriceEventPending = merged.extremaPriceEventPending();
        runtime.maximumReturnRatePersistencePending = merged.maximumReturnRatePersistencePending();
        runtime.protection.setPartialOpenVerified(false);
    }

    /**
     * 记录策略实例最近一次运行错误。
     */
    public void recordError(QuantStrategyInstance instance, RuntimeException ex) {
        String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        instance.setLastError(message);
        instanceMapper.updateById(instance);
        if (ex instanceof org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException) {
            log.warn("策略对账因本地REST拥堵延后 instanceId={}: {}", instance.getId(), message);
        } else {
            log.error("策略运行时执行失败 instanceId={}: {}", instance.getId(), message, ex);
        }
    }
}
