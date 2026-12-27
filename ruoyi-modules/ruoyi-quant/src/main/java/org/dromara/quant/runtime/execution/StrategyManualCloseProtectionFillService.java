package org.dromara.quant.runtime.execution;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.ProtectionOrderJournalService;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.StrategyRuntimeCalculations;
import org.dromara.quant.runtime.position.StrategyRuntimePositionSettlementService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 核验并处理人工平仓期间，同一持仓周期内独立成交的保护单事实。
 */
@RequiredArgsConstructor
@Service
public class StrategyManualCloseProtectionFillService {
    private final StrategyProtectionCapability protectionOrderService;
    private final StrategyRuntimePositionSettlementService positionSettlementService;
    private final StrategyRuntimeNotificationService runtimeNotificationService;

    public ProtectionOrderJournalService.ConfirmedProtectionFill confirmedManualCloseProtectionFill(
            ActiveRuntime runtime, QuantExecutionRecord execution, BigDecimal expectedAdditionalQuantity) {
        if (runtime == null || runtime.state == null || execution == null || execution.getCreatedAt() == null
            || expectedAdditionalQuantity == null || expectedAdditionalQuantity.signum() <= 0
            || runtime.state.getPositionId() == null || runtime.state.getPositionCycleKey() == null
            || runtime.state.getPositionCycleKey().isBlank() || runtime.state.getDirection() == null) {
            return null;
        }
        QuantPosition positionIdentity = new QuantPosition();
        positionIdentity.setId(runtime.state.getPositionId());
        positionIdentity.setProtectionCycleKey(runtime.state.getPositionCycleKey());
        positionIdentity.setSymbol(runtime.symbol.getSymbol());
        positionIdentity.setPositionSide(runtime.state.getDirection());
        return protectionOrderService.confirmedFillSince(runtime.credential.getId(), positionIdentity,
            execution.getCreatedAt(), expectedAdditionalQuantity);
    }

    public void notifyConcurrentProtectionFillSafely(ActiveRuntime runtime,
            ProtectionOrderJournalService.ConfirmedProtectionFill fill) {
        if (runtime == null || runtime.state == null || fill == null || fill.orderIds() == null || fill.orderIds().isEmpty()) {
            return;
        }
        Instant closeKlineOpenTime = StrategyRuntimeCalculations.klineOpenAt(
            fill.eventTime(), runtime.strategySymbol.getIntervalCode());
        positionSettlementService.blockCloseCandle(runtime, closeKlineOpenTime);
        BigDecimal entryPrice = runtime.state.getEntryPrice();
        BigDecimal closePrice = fill.averagePrice();
        BigDecimal profitAmount = StrategyRuntimeCalculations.calculateProfitAmount(
            runtime.state.getDirection(), closePrice, entryPrice, fill.quantity());
        BigDecimal profitRate = closePrice == null || entryPrice == null ? null
            : StrategyRuntimeCalculations.leveragedReturnRate(runtime, runtime.state.getDirection(), closePrice, entryPrice);
        runtimeNotificationService.notifyClose(runtime, runtime.state.getDirection(), fill.quantity(), entryPrice, closePrice,
            profitAmount, profitRate, "EXCHANGE_PROTECTION",
            "人工平仓执行期间同一持仓周期的保护子订单独立成交", fill.orderIds());
    }
}
