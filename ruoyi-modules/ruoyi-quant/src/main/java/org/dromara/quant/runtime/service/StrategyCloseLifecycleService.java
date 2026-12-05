package org.dromara.quant.runtime.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.decision.TradeDecisionLogService;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.notification.QuantTradeNotificationService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * 已确认平仓成交后的公共生命周期动作。
 *
 * <p>只负责将已核实的平仓事实转换为通知；持仓状态机、保护单清理及策略轮次
 * 仍由各策略自己的生命周期服务负责。</p>
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyCloseLifecycleService {
    private final QuantStrategyMapper strategyMapper;
    private final QuantSymbolMapper symbolMapper;
    private final QuantTradeNotificationService notificationService;
    private final TradeDecisionLogService decisionLogs;

    public void recordOrderFact(Long credentialId, ExchangeGateway.OrderSnapshot order) {
        if (credentialId != null && order != null) {
            decisionLogs.order(credentialId, order);
        }
    }

    public void recordOrderFact(Long credentialId, ExchangeGateway.OrderSnapshot order,
                                java.util.Map<String, Object> strategyContext) {
        if (credentialId != null && order != null) {
            decisionLogs.order(credentialId, order, strategyContext);
        }
    }

    public void notifyCloseByOrder(QuantStrategyPositionState state, QuantCredential credential,
                                   Long strategyId, String symbolName, ExchangeGateway.OrderSnapshot order, String reason) {
        if (credential != null) {
            recordOrderFact(credential.getId(), order);
        }
        enqueueCloseByOrder(state, credential, strategyId, symbolName, order, reason);
    }

    /**
     * 恢复流程已单独记录订单事实时使用，避免重复写入订单决策日志。
     */
    public void notifyRecoveredCloseByOrder(QuantStrategyPositionState state, QuantCredential credential,
                                            Long strategyId, String symbolName,
                                            ExchangeGateway.OrderSnapshot order, String reason) {
        enqueueCloseByOrder(state, credential, strategyId, symbolName, order, reason);
    }

    private void enqueueCloseByOrder(QuantStrategyPositionState state, QuantCredential credential,
                                     Long strategyId, String symbolName,
                                     ExchangeGateway.OrderSnapshot order, String reason) {
        if (state == null || credential == null || order == null || order.orderId() == null
            || order.executedQuantity() == null || order.executedQuantity().signum() <= 0
            || state.getEntryPrice() == null || state.getEntryPrice().signum() <= 0) {
            return;
        }
        try {
            QuantStrategy strategy = strategyMapper.selectById(strategyId);
            QuantSymbol symbol = symbolMapper.selectOne(new LambdaQueryWrapper<QuantSymbol>()
                .eq(QuantSymbol::getSymbol, symbolName));
            notificationService.notifyCloseByOrder(strategy, credential, symbolName, state.getDirection(),
                order.executedQuantity(), state.getEntryPrice(), order.orderId(),
                symbol == null ? null : symbol.getQuoteAsset(), state.getMaximumReturnRate(),
                openTime(state), state.getTrailingStopRoi(), state.getPendingAction(), reason);
        } catch (RuntimeException ex) {
            log.error("平仓成交已核实，但订单平仓通知未能入队 instanceId={} leg={} cycle={} orderId={}",
                state.getInstanceId(), state.getLegKey(), state.getPositionCycleKey(), order.orderId(), ex);
        }
    }

    public void notifyPaperClose(QuantStrategy strategy, QuantCredential credential, String symbol,
                                 String direction, BigDecimal quantity, BigDecimal entryPrice,
                                 BigDecimal closePrice, BigDecimal realizedPnl, String quoteAsset,
                                 BigDecimal walletBalance, BigDecimal availableBalance, BigDecimal unrealizedPnl,
                                 BigDecimal maximumReturnRate, Instant openTime, Instant closeTime,
                                 BigDecimal triggerReturnRate, String closeType, String reason, String executionKey) {
        try {
            notificationService.notifyClosePaper(strategy, credential, symbol, direction, quantity, entryPrice,
                closePrice, realizedPnl, quoteAsset, walletBalance, availableBalance, unrealizedPnl,
                maximumReturnRate, openTime, closeTime, triggerReturnRate, closeType, reason, executionKey);
        } catch (RuntimeException ex) {
            log.error("PAPER 平仓事实已结算，但通知任务未能持久化 credentialId={} symbol={} executionKey={}",
                credential == null ? null : credential.getId(), symbol, executionKey, ex);
        }
    }

    public void notifyLiveClose(QuantStrategy strategy, QuantCredential credential, Long instanceId,
                                String positionCycleKey, String symbolName, String direction,
                                BigDecimal quantity, BigDecimal entryPrice, Long orderId,
                                String quoteAsset, BigDecimal maximumReturnRate, Instant openTime,
                                BigDecimal profitRate, String closeType, String reason) {
        if (quantity == null || quantity.signum() <= 0 || entryPrice == null || entryPrice.signum() <= 0) {
            return;
        }
        try {
            if (orderId != null) {
                notificationService.notifyCloseByOrder(strategy, credential, symbolName, direction, quantity,
                    entryPrice, orderId, quoteAsset, maximumReturnRate, openTime, profitRate, closeType, reason);
            } else {
                notificationService.notifyCloseByStrategyOrder(strategy, credential, instanceId, positionCycleKey,
                    symbolName, direction, quantity, entryPrice, quoteAsset, maximumReturnRate, openTime,
                    profitRate, closeType, reason);
            }
        } catch (RuntimeException ex) {
            log.error("平仓成交已确认，但 LIVE 平仓通知未能入队 instanceId={} symbol={} closeType={}",
                instanceId, symbolName, closeType, ex);
        }
    }

    public void notifyStrategyOrderClose(QuantStrategyPositionState state, QuantCredential credential,
                                         Long strategyId, Long instanceId, String symbolName,
                                         BigDecimal closedQuantity, String closeType, String reason) {
        if (closedQuantity == null || closedQuantity.signum() <= 0
            || state.getEntryPrice() == null || state.getEntryPrice().signum() <= 0) {
            return;
        }
        try {
            QuantStrategy strategy = strategyMapper.selectById(strategyId);
            QuantSymbol symbol = symbolMapper.selectOne(new LambdaQueryWrapper<QuantSymbol>()
                .eq(QuantSymbol::getSymbol, symbolName));
            notificationService.notifyCloseByStrategyOrder(strategy, credential, instanceId,
                state.getPositionCycleKey(), symbolName, state.getDirection(), closedQuantity,
                state.getEntryPrice(), symbol == null ? null : symbol.getQuoteAsset(),
                state.getMaximumReturnRate(), openTime(state), state.getTrailingStopRoi(), closeType, reason);
        } catch (RuntimeException ex) {
            log.error("平仓成交已核实，但策略持仓平仓通知未能入队 instanceId={} leg={} cycle={} closedQuantity={}",
                state.getInstanceId(), state.getLegKey(), state.getPositionCycleKey(), closedQuantity, ex);
        }
    }

    private static Instant openTime(QuantStrategyPositionState state) {
        return state.getOpenedAt() == null ? null : state.getOpenedAt().toInstant(ZoneOffset.UTC);
    }
}
