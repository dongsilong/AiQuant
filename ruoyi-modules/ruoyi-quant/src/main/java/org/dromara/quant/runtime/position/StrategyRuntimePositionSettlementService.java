package org.dromara.quant.runtime.position;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.decision.spi.StrategyDecisionLogCapability;
import org.dromara.quant.exchange.ExchangeCredentialFactory;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.ExecutionResult;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.runtime.coordination.StrategyEntryGuardService;
import org.dromara.quant.runtime.execution.StrategyRuntimeExecutionState;
import org.dromara.quant.runtime.execution.StrategyRuntimeNotificationService;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.StrategyRuntimeCalculations;
import org.dromara.quant.runtime.protection.PositionProtectionState;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionCleanupService;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.*;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/** Applies locally confirmed close facts to notifications, candle admission, and position state. */
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyRuntimePositionSettlementService {
    private final StrategyRuntimeNotificationService runtimeNotificationService;
    private final StrategyRuntimeProtectionCleanupService protectionCleanupService;
    private final StrategyPositionStateService stateService;
    private final StrategyEntryGuardService entryGuardService;
    private final ExchangeGateway gateway;
    private final StrategyDecisionLogCapability decisionLogs;

    public boolean completeConfirmedClose(ActiveRuntime runtime, Instant klineOpenTime, String direction, BigDecimal closedQuantity,
                                   BigDecimal entryPrice, BigDecimal closePrice, BigDecimal profitAmount, BigDecimal profitRate,
                                   String closeType, String reason, boolean markFirstTakeProfitTriggered,
                                   BigDecimal firstTakeProfitQuantity) {
        return completeConfirmedClose(runtime, klineOpenTime, direction, closedQuantity, entryPrice, closePrice,
            profitAmount, profitRate, closeType, reason, markFirstTakeProfitTriggered, firstTakeProfitQuantity, null);
    }

    public boolean completeConfirmedClose(ActiveRuntime runtime, Instant klineOpenTime, String direction, BigDecimal closedQuantity,
                                   BigDecimal entryPrice, BigDecimal closePrice, BigDecimal profitAmount, BigDecimal profitRate,
                                   String closeType, String reason, boolean markFirstTakeProfitTriggered,
                                   BigDecimal firstTakeProfitQuantity, List<Long> confirmedProtectionOrderIds) {
        if (closedQuantity != null && closedQuantity.signum() > 0) {
            runtimeNotificationService.notifyClose(runtime, direction, closedQuantity, entryPrice, closePrice, profitAmount,
                profitRate, closeType, reason, confirmedProtectionOrderIds);
        }
        blockCloseCandle(runtime, klineOpenTime);
        if (runtime.position == null) {
            if (!protectionCleanupService.cancelStaleProtection(runtime)) {
                return false;
            }
            stateService.markClosed(runtime.state);
            runtime.state = stateService.findByInstance(runtime.instance.getId());
            return true;
        }
        runtime.state.setPositionQty(runtime.position.getQuantity());
        runtime.state.setStatus("OPEN");
        if (markFirstTakeProfitTriggered) {
            PositionProtectionState.confirmLocalFirstProfit(runtime.state, firstTakeProfitQuantity);
        }
        StrategyRuntimeExecutionState.clearPending(runtime.state);
        runtime.state.setOtherRecoveryRequired(false);
        runtime.state.setOtherUnsafeRecovery(false);
        runtime.state.setRecoveryRequired(Boolean.TRUE.equals(runtime.state.getProtectionRecoveryRequired()));
        runtime.state.setUnsafeRecovery(Boolean.TRUE.equals(runtime.state.getProtectionUnsafeRecovery()));
        stateService.save(runtime.state);
        stateService.updateOtherRecoveryState(runtime.state.getId(), false, false);
        return true;
    }

    /**
     * 记录经成交事实确认的持仓减少，不用估值变化推断平仓。
     */
    public void recordPositionDecrease(ActiveRuntime runtime, QuantPosition before, BigDecimal closedQuantity, String reason) {
        if (before == null || closedQuantity == null || closedQuantity.signum() <= 0) {
            return;
        }
        blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime());
        if (decisionLogs == null) {
            return;
        }
        try {
            BigDecimal remaining = runtime.position == null ? BigDecimal.ZERO : runtime.position.getQuantity();
            decisionLogs.record(org.dromara.quant.decision.DecisionLogEvent.builder().eventKey("P:" + runtime.credential.getId() + ":" + before.getId() + ":" + remaining).recordType("POSITION_CHANGE").credentialId(runtime.credential.getId()).accountName(runtime.credential.getAccountName()).runMode(runtime.credential.getRunMode()).strategyName("外部交易／策略未确认").symbol(runtime.symbol.getSymbol()).operation("CLOSE").direction(before.getPositionSide()).quantity(closedQuantity).status("POSITION_CONFIRMED").reasonCode("EXCHANGE_POSITION_CHANGE").reason(reason + "；持仓变化已确认，实际成交价格和操作来源以订单成交记录为准").eventTime(Instant.now()).build());
        } catch (RuntimeException ignored) {
        }
    }

    /** 持仓减少已由交易所事实确认后，持久化封锁发生减少的账户/交易对 K 线。 */
    public void blockCloseCandle(ActiveRuntime runtime, Instant klineOpenTime) {
        Instant candle = klineOpenTime == null ? runtime.lastEvaluatedKlineOpenTime() : klineOpenTime;
        if (candle == null) {
            throw new IllegalStateException("无法确认平仓所属 K 线，禁止解除账户交易对开仓封锁");
        }
        entryGuardService.blockClosedCandle(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), candle);
    }

    public void blockCloseCandleAtExchangeTime(ActiveRuntime runtime, Instant exchangeTime) {
        Instant candleOpen = StrategyRuntimeCalculations.klineOpenAt(exchangeTime, runtime.strategySymbol.getIntervalCode());
        if (candleOpen == null) {
            blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime());
            log.warn("成交时间或策略K线周期无法映射到所属K线，已封锁最近已观察K线 instanceId={} symbol={} exchangeTime={} interval={}", runtime.instance.getId(), runtime.symbol.getSymbol(),
                exchangeTime, runtime.strategySymbol.getIntervalCode());
            return;
        }
        blockCloseCandle(runtime, candleOpen);
    }

    public void blockCloseCandleForExecution(ActiveRuntime runtime, ExecutionResult result, Instant fallbackKlineOpen) {
        if (result != null && (result.orderId() != null || result.clientOrderId() != null && !result.clientOrderId().isBlank())) {
            try {
                ExchangeGateway.OrderSnapshot order = gateway.queryOrder(ExchangeCredentialFactory.from(runtime.credential), runtime.symbol.getSymbol(), result.orderId(),
                    result.clientOrderId());
                if (order != null && "FILLED".equalsIgnoreCase(order.status()) && order.executedQuantity() != null && order.executedQuantity().signum() > 0
                    && order.updateTime() != null) {
                    blockCloseCandleAtExchangeTime(runtime, order.updateTime());
                    return;
                }
            } catch (RuntimeException ex) {
                log.warn("平仓已确认但无法读取交易所成交时间，保留信号K线封锁并封锁最近已观察K线 instanceId={} symbol={} orderId={} errorType={}", runtime.instance.getId(),
                    runtime.symbol.getSymbol(), result.orderId(), ex.getClass().getSimpleName());
            }
        }
        blockCloseCandle(runtime, fallbackKlineOpen);
        if (!Objects.equals(fallbackKlineOpen, runtime.lastEvaluatedKlineOpenTime())) {
            blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime());
        }
    }
}
