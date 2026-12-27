package org.dromara.quant.runtime.recovery;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeCredentialFactory;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * 恢复已关闭持仓周期遗留的交易所保护单清理任务。
 */
@Slf4j
@RequiredArgsConstructor
@Component
public class StrategyClosedProtectionCleanupRecoveryService {
    private final StrategyPositionStateService stateService;
    private final QuantStrategyInstanceMapper instanceMapper;
    private final QuantCredentialMapper credentialMapper;
    private final QuantStrategySymbolMapper strategySymbolMapper;
    private final QuantSymbolMapper symbolMapper;
    private final ExchangeGateway gateway;
    private final StrategyProtectionCapability protectionOrderService;
    private final Set<Long> recoveries = ConcurrentHashMap.newKeySet();

    public static boolean hasProtectionRecoverySource(QuantStrategyPositionState state) {
        return state != null && (Boolean.TRUE.equals(state.getProtectionRecoveryRequired())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery()));
    }

    public void recover(Executor executor, java.util.function.Predicate<Long> isRuntimeActive) {
        for (QuantStrategyPositionState state : stateService.findClosedProtectionCleanupPending()) {
            Long instanceId = state.getInstanceId();
            if (instanceId == null || isRuntimeActive.test(instanceId) || !recoveries.add(instanceId)) {
                continue;
            }
            try {
                executor.execute(() -> {
                    try {
                        QuantStrategyPositionState latest = stateService.findByInstance(instanceId);
                        if (latest == null || !Objects.equals(latest.getId(), state.getId())
                            || !"CLOSED".equals(latest.getStatus())
                            || latest.getPositionQty() == null || latest.getPositionQty().signum() != 0
                            || latest.getPositionId() == null || latest.getPositionCycleKey() == null
                            || latest.getPendingAction() != null
                            || !hasProtectionRecoverySource(latest)) {
                            return;
                        }

                        QuantStrategyInstance instance = instanceMapper.selectById(instanceId);
                        if (instance == null || !"STOPPED".equals(instance.getStatus())) {
                            return;
                        }
                        QuantCredential credential = credentialMapper.selectById(instance.getCredentialId());
                        QuantStrategySymbol binding = strategySymbolMapper.selectById(instance.getStrategySymbolId());
                        QuantSymbol symbol = binding == null ? null : symbolMapper.selectById(binding.getSymbolId());
                        if (credential == null || symbol == null || credential.getId() == null) {
                            return;
                        }

                        boolean live = !"PAPER".equalsIgnoreCase(credential.getRunMode());
                        if (live) {
                            List<ExchangeGateway.PositionSnapshot> snapshots =
                                gateway.queryPositions(ExchangeCredentialFactory.from(credential), symbol.getSymbol());
                            if (snapshots == null || snapshots.stream().anyMatch(snapshot ->
                                snapshot == null || !symbol.getSymbol().equalsIgnoreCase(snapshot.symbol())
                                    || snapshot.quantity() == null || snapshot.quantity().signum() != 0)) {
                                log.warn("已关闭周期保护清理暂缓：交易所空仓未得到完整确认 instanceId={} positionId={} symbol={}",
                                    instanceId, latest.getPositionId(), symbol.getSymbol());
                                return;
                            }
                        }

                        boolean cleaned = protectionOrderService.cancelActiveProtectionOrders(
                            credential.getId(), latest.getPositionId(), latest.getPositionCycleKey(), live);
                        if (!cleaned) {
                            log.warn("已关闭周期保护单撤销未全部确认，保留恢复标记 instanceId={} positionId={} cycle={}",
                                instanceId, latest.getPositionId(), latest.getPositionCycleKey());
                            return;
                        }

                        QuantStrategyPositionState confirmed = stateService.findByInstance(instanceId);
                        if (confirmed == null || !Objects.equals(confirmed.getId(), latest.getId())
                            || !Objects.equals(confirmed.getPositionId(), latest.getPositionId())
                            || !Objects.equals(confirmed.getPositionCycleKey(), latest.getPositionCycleKey())
                            || !Objects.equals(confirmed.getProtectionRecoveryRevision(), latest.getProtectionRecoveryRevision())
                            || !"CLOSED".equals(confirmed.getStatus())
                            || confirmed.getPositionQty() == null || confirmed.getPositionQty().signum() != 0
                            || confirmed.getPendingAction() != null) {
                            return;
                        }
                        if (!stateService.clearProtectionRecoveryStateIfUnchanged(confirmed)) {
                            log.warn("已关闭周期保护清理后状态发生变化，保留恢复标记并等待下一轮核验 instanceId={} positionId={} cycle={}",
                                instanceId, confirmed.getPositionId(), confirmed.getPositionCycleKey());
                            return;
                        }
                        log.info("已关闭周期保护单清理恢复完成 instanceId={} positionId={} cycle={}",
                            instanceId, confirmed.getPositionId(), confirmed.getPositionCycleKey());
                    } catch (RuntimeException ex) {
                        log.warn("已关闭周期保护单清理恢复失败，保留恢复标记 instanceId={} errorType={}",
                            instanceId, ex.getClass().getSimpleName());
                    } finally {
                        recoveries.remove(instanceId);
                    }
                });
            } catch (RuntimeException ex) {
                recoveries.remove(instanceId);
                throw ex;
            }
        }
    }

}
