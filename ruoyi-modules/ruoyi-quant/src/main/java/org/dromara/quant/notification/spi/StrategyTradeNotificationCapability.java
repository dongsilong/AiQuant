package org.dromara.quant.notification.spi;

import org.dromara.quant.execution.ConfirmedOpenExecution;
import org.dromara.quant.execution.ConfirmedOpenPosition;
import org.dromara.quant.execution.ConfirmedTradeFill;
import org.dromara.quant.notification.StrategyOpenNotification;
import org.dromara.quant.strategy.domain.QuantStrategy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * 策略交易生命周期的公共通知能力。
 *
 * <p>只接收已确认的交易事实或明确的恢复状态；实际通知 Outbox、去重、成交核验和重试
 * 仍由公共通知服务统一负责。</p>
 */
public interface StrategyTradeNotificationCapability {

    void notifyDecisionLogLoss(long count);

    void notifyLiveBlocked(Long credentialId, String symbol, String reason);

    void notifyProtectionFailure(Long credentialId, Long positionId, Long roundId, String legKey, String symbol, String reason);

    void notifyOpen(ConfirmedOpenExecution execution, QuantStrategy strategy, Long credentialId,
                    int leverage, BigDecimal openRatio, String reason);

    /** Persist a recoverable confirmed open-notification fact; false means the caller must retain its snapshot. */
    boolean enqueueOpen(StrategyOpenNotification notification);

    void notifyOpen(ConfirmedOpenPosition execution, QuantStrategy strategy, Long credentialId,
                    int leverage, BigDecimal openRatio, String reason);

    /** 成交明细仅用于账务与决策日志，不按成交逐笔发送交易通知。 */
    default void notifyFill(ConfirmedTradeFill fill) {
        // 交易通知以一次开仓或一次逻辑平仓为单位。
    }

    void notifyPositionReconciliation(QuantStrategy strategy, Long credentialId, Long strategyInstanceId,
                                     Long positionId, String positionCycleKey, String symbol, String direction,
                                     BigDecimal requestedQuantity, BigDecimal closedQuantity, BigDecimal remainingQuantity,
                                     BigDecimal entryPrice, String quoteAsset, BigDecimal maximumReturnRate,
                                     Instant openTime, String eventKey, String reason);

    void notifyCloseByStrategyOrder(QuantStrategy strategy, Long credentialId, Long strategyInstanceId,
                                    String positionCycleKey, String symbol, String direction,
                                    BigDecimal requestedQuantity, BigDecimal entryPrice, String quoteAsset,
                                    BigDecimal maximumReturnRate, Instant openTime, BigDecimal triggerReturnRate,
                                    String closeType, String reason, String eventKey);

    void notifyCloseByProtectionOrders(QuantStrategy strategy, Long credentialId, Long strategyInstanceId,
                                       String positionCycleKey, String symbol, String direction,
                                       BigDecimal requestedQuantity, BigDecimal entryPrice, List<Long> exchangeOrderIds,
                                       String quoteAsset, BigDecimal maximumReturnRate, Instant openTime,
                                       BigDecimal triggerReturnRate, String closeType, String reason, String eventKey);

    void notifyCloseByOrder(QuantStrategy strategy, Long credentialId, String symbol, String direction,
                            BigDecimal requestedQuantity, BigDecimal entryPrice, Long orderId, String quoteAsset,
                            BigDecimal maximumReturnRate, Instant openTime, BigDecimal triggerReturnRate,
                            String closeType, String reason, String eventKey);

    default void notifyCloseByOrder(QuantStrategy strategy, Long credentialId, String symbol, String direction,
                            BigDecimal requestedQuantity, BigDecimal entryPrice, Long orderId, String quoteAsset,
                            BigDecimal maximumReturnRate, Instant openTime, BigDecimal triggerReturnRate,
                            String closeType, String reason, String eventKey, Integer leverage) {
        notifyCloseByOrder(strategy, credentialId, symbol, direction, requestedQuantity, entryPrice, orderId, quoteAsset,
            maximumReturnRate, openTime, triggerReturnRate, closeType, reason, eventKey);
    }

    /** 先持久化待核验任务，事务提交后异步核验成交，不能阻塞持仓结算事务。 */
    void notifyCloseByOrderDeferred(QuantStrategy strategy, Long credentialId, String symbol, String direction,
                                    BigDecimal requestedQuantity, BigDecimal entryPrice, Long orderId, String quoteAsset,
                                    BigDecimal maximumReturnRate, Instant openTime, BigDecimal triggerReturnRate,
                                    String closeType, String reason, String eventKey);

    void notifyClosePaper(QuantStrategy strategy, Long credentialId, String symbol, String direction,
                          BigDecimal quantity, BigDecimal entryPrice, BigDecimal closePrice, BigDecimal realizedPnl,
                          String quoteAsset, BigDecimal walletBalance, BigDecimal availableBalance, BigDecimal unrealizedPnl,
                          BigDecimal maximumReturnRate, Instant openTime, Instant closeTime,
                          BigDecimal triggerReturnRate, String closeType, String reason, String eventKey);

    default void notifyClosePaper(QuantStrategy strategy, Long credentialId, String symbol, String direction,
                          BigDecimal quantity, BigDecimal entryPrice, BigDecimal closePrice, BigDecimal realizedPnl,
                          String quoteAsset, BigDecimal walletBalance, BigDecimal availableBalance, BigDecimal unrealizedPnl,
                          BigDecimal maximumReturnRate, Instant openTime, Instant closeTime,
                          BigDecimal triggerReturnRate, String closeType, String reason, String eventKey, Integer leverage) {
        notifyClosePaper(strategy, credentialId, symbol, direction, quantity, entryPrice, closePrice, realizedPnl, quoteAsset,
            walletBalance, availableBalance, unrealizedPnl, maximumReturnRate, openTime, closeTime, triggerReturnRate, closeType, reason, eventKey);
    }
}
