package org.dromara.quant.runtime.execution;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.paper.PaperTradingService;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.notification.StrategyOpenNotification;
import org.dromara.quant.execution.ConfirmedOpenExecution;
import org.dromara.quant.strategy.ProtectionSignal;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

/** Adapts confirmed runtime facts to the shared trade notification capability. */
@RequiredArgsConstructor
@Slf4j
@Service
public class StrategyRuntimeNotificationService {
    private final PaperTradingService paperTradingService;
    private final StrategyTradeNotificationCapability notificationService;
    private final StrategyPositionStateService stateService;

    public StrategyOpenNotification createOpenNotificationSnapshot(ConfirmedOpenExecution execution, ActiveRuntime runtime,
            int leverage, BigDecimal openRatio, String reason, List<ProtectionSignal> signals) {
        String targets = signals == null || signals.isEmpty() ? "保护目标同步中"
            : signals.stream().map(signal -> signal.type() + "=" + (signal.triggerPrice() == null ? "N/A"
                : signal.triggerPrice().stripTrailingZeros().toPlainString())
                + (signal.stepIndex() > 0 ? "(第" + signal.stepIndex() + "阶)" : ""))
                .collect(java.util.stream.Collectors.joining(", "));
        String protectionStatus = Boolean.TRUE.equals(runtime.state.getProtectionUnsafeRecovery())
            ? "UNKNOWN，保护状态待核验"
            : Boolean.TRUE.equals(runtime.state.getProtectionRecoveryRequired())
                ? "待交易所确认" : "交易所已确认";
        return new StrategyOpenNotification(execution, runtime.strategy.getStrategyName(), leverage, openRatio,
            reason, runtime.state.getStopLossPrice(), runtime.state.getHighestStep(),
            runtime.state.getConfirmedProtectionStep(), runtime.state.getFirstTakeProfitTriggered(),
            runtime.state.getFirstTakeProfitTargetQty(), protectionStatus, targets);
    }

    public void appendOpenNotificationSnapshot(QuantStrategyPositionState state, StrategyOpenNotification notification) {
        try {
            List<StrategyOpenNotification> notifications = parseOpenNotifications(state.getOpenNotificationSnapshot());
            boolean exists = notifications.stream().anyMatch(existing -> java.util.Objects.equals(
                existing.execution().idempotencyKey(), notification.execution().idempotencyKey()));
            if (!exists) {
                notifications = new java.util.ArrayList<>(notifications);
                notifications.add(notification);
            }
            state.setOpenNotificationSnapshot(QuantJsonMapper.writeMap(StrategyOpenNotification.toSnapshotMap(notifications)));
        } catch (Exception ex) {
            throw new IllegalStateException("开仓通知事实快照追加失败", ex);
        }
    }

    public void notifyOpenSafely(StrategyOpenNotification notification, ActiveRuntime runtime) {
        if (notification != null && notification.execution().source() == ConfirmedOpenExecution.Source.PAPER_SETTLEMENT) {
            return;
        }
        String snapshot = runtime.state.getOpenNotificationSnapshot();
        try {
            List<StrategyOpenNotification> notifications = snapshot == null
                ? notification == null ? List.of() : List.of(notification)
                : parseOpenNotifications(snapshot);
            for (StrategyOpenNotification pending : notifications) {
                if (!notificationService.enqueueOpen(pending)) {
                    log.error("开仓通知事实未能持久化，保留开仓快照供后台恢复 instanceId={} symbol={} positionId={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.state.getPositionId());
                    return;
                }
            }
            if (snapshot != null && !stateService.clearOpenNotificationSnapshot(runtime.state, snapshot)) {
                log.warn("开仓通知事实已持久化，但清理快照时状态已变化，将由恢复任务再次核验 instanceId={} positionId={}",
                    runtime.instance.getId(), runtime.state.getPositionId());
            } else {
                runtime.state.setOpenNotificationSnapshot(null);
            }
        } catch (Exception ex) {
            log.error("开仓成交已确认，但通知事实未能持久化；继续止盈止损并保留快照 instanceId={} symbol={} positionId={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.state.getPositionId(), ex);
        }
    }

    private List<StrategyOpenNotification> parseOpenNotifications(String snapshot) throws Exception {
        if (snapshot == null || snapshot.isBlank()) {
            return List.of();
        }
        List<StrategyOpenNotification> notifications = StrategyOpenNotification.fromSnapshotMap(QuantJsonMapper.readMap(snapshot));
        if (notifications.isEmpty()) {
            throw new IllegalArgumentException("开仓通知事实快照无效");
        }
        return notifications;
    }

    public void notifyClose(ActiveRuntime runtime, String direction, BigDecimal quantity, BigDecimal entryPrice,
                            BigDecimal closePrice, String closeType, String reason) {
        notifyClose(runtime, direction, quantity, entryPrice, closePrice, null, null, closeType, reason, null);
    }

    public void notifyClose(ActiveRuntime runtime, String direction, BigDecimal quantity, BigDecimal entryPrice,
                            BigDecimal closePrice, BigDecimal profitAmount, BigDecimal profitRate,
                            String closeType, String reason) {
        notifyClose(runtime, direction, quantity, entryPrice, closePrice, profitAmount, profitRate, closeType, reason, null);
    }

    public void notifyPositionReconciliation(ActiveRuntime runtime, QuantPosition previousPosition,
                                             BigDecimal closedQuantity, BigDecimal remainingQuantity, String reason) {
        if (runtime.state == null || previousPosition.getId() == null
            || runtime.state.getPositionCycleKey() == null || runtime.state.getPositionCycleKey().isBlank()
            || previousPosition.getEntryPrice() == null || previousPosition.getEntryPrice().signum() <= 0) {
            log.warn("持仓变化已确认，但缺少周期或开仓参考价，暂不能生成待核实通知 instanceId={} positionId={} symbol={}",
                runtime.instance.getId(), previousPosition.getId(), runtime.symbol.getSymbol());
            return;
        }
        String eventKey = "POSITION_RECONCILIATION:" + runtime.credential.getId() + ":" + previousPosition.getId()
            + ":" + remainingQuantity.stripTrailingZeros().toPlainString();
        Instant openTime = runtime.state.getOpenedAt() == null ? null
            : runtime.state.getOpenedAt().atZone(ZoneId.of("Asia/Shanghai")).toInstant();
        try {
            notificationService.notifyPositionReconciliation(runtime.strategy, runtime.credential.getId(), runtime.instance.getId(),
                previousPosition.getId(), runtime.state.getPositionCycleKey(), runtime.symbol.getSymbol(),
                previousPosition.getPositionSide(), previousPosition.getQuantity(), closedQuantity, remainingQuantity,
                previousPosition.getEntryPrice(), runtime.symbol.getQuoteAsset(), runtime.state.getMaximumReturnRate(),
                openTime, eventKey, reason);
        } catch (RuntimeException ex) {
            log.error("持仓变化待核实通知处理失败 instanceId={} positionId={} symbol={}",
                runtime.instance.getId(), previousPosition.getId(), runtime.symbol.getSymbol(), ex);
            throw ex;
        }
    }

    public void notifyClose(ActiveRuntime runtime, String direction, BigDecimal quantity, BigDecimal entryPrice,
                            BigDecimal closePrice, BigDecimal profitAmount, BigDecimal profitRate,
                            String closeType, String reason, List<Long> confirmedProtectionOrderIds) {
        if ("PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
            return;
        }
        try {
            BigDecimal maximumReturnRate = runtime.state == null ? null : runtime.state.getMaximumReturnRate();
            String eventKey = runtime.state == null ? null : runtime.state.getPendingIdempotencyKey();
            if ((eventKey == null || eventKey.isBlank()) && runtime.state != null && runtime.state.getPositionId() != null) {
                BigDecimal remaining = runtime.position == null ? BigDecimal.ZERO : runtime.position.getQuantity();
                eventKey = "POSITION:" + runtime.credential.getId() + ":" + runtime.state.getPositionId() + ":"
                    + (remaining == null ? "0" : remaining.stripTrailingZeros().toPlainString());
            }
            Instant openTime = runtime.state == null || runtime.state.getOpenedAt() == null ? null
                : runtime.state.getOpenedAt().atZone(ZoneId.of("Asia/Shanghai")).toInstant();
            if ("PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                var account = paperTradingService.find(runtime.credential.getId());
                notificationService.notifyClosePaper(runtime.strategy, runtime.credential.getId(), runtime.symbol.getSymbol(), direction, quantity, entryPrice,
                    closePrice, profitAmount, runtime.symbol.getQuoteAsset(), account == null ? null : account.getBalance(),
                    account == null ? null : account.getAvailableBalance(), account == null ? null : account.getUnrealizedPnl(), maximumReturnRate,
                    openTime, Instant.now(), profitRate, closeType, reason, eventKey,
                    runtime.state == null ? null : runtime.state.getFrozenLeverage());
            } else {
                Long orderId = runtime.state == null ? null : runtime.state.getPendingOrderId();
                if (confirmedProtectionOrderIds != null && !confirmedProtectionOrderIds.isEmpty()) {
                    notificationService.notifyCloseByProtectionOrders(runtime.strategy, runtime.credential.getId(), runtime.instance.getId(),
                        runtime.state == null ? null : runtime.state.getPositionCycleKey(), runtime.symbol.getSymbol(), direction, quantity,
                        entryPrice, confirmedProtectionOrderIds, runtime.symbol.getQuoteAsset(), maximumReturnRate, openTime, profitRate,
                        closeType, reason, eventKey);
                } else if (orderId != null) {
                    notificationService.notifyCloseByOrder(runtime.strategy, runtime.credential.getId(), runtime.symbol.getSymbol(), direction, quantity,
                        entryPrice, orderId, runtime.symbol.getQuoteAsset(), maximumReturnRate, openTime, profitRate, closeType, reason, eventKey);
                } else {
                    notificationService.notifyCloseByStrategyOrder(runtime.strategy, runtime.credential.getId(), runtime.instance.getId(),
                        runtime.state == null ? null : runtime.state.getPositionCycleKey(), runtime.symbol.getSymbol(), direction, quantity,
                        entryPrice, runtime.symbol.getQuoteAsset(), maximumReturnRate, openTime, profitRate, closeType, reason, eventKey);
                }
            }
        } catch (RuntimeException ex) {
            // 平仓事实已确认；通知失败不能阻断持仓状态结算或后续保护清理。
            // Outbox 已成功入队的通知仍由后台任务重试，入队失败则保留完整错误日志供恢复处理。
            log.error("已确认平仓通知处理失败，不阻断平仓状态结算 instanceId={} symbol={} closeType={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), closeType, ex);
        }
    }
}
