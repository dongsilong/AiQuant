package org.dromara.quant.notification.spi;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.execution.CloseNotificationEvent;
import org.dromara.quant.execution.ConfirmedOpenExecution;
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

    void notifyLiveBlocked(QuantCredential credential, String symbol, String reason);

    void notifyOpen(ConfirmedOpenExecution execution, QuantStrategy strategy, QuantCredential credential,
                    int leverage, BigDecimal openRatio, String reason);

    void notifyPositionReconciliation(QuantStrategy strategy, QuantCredential credential, Long strategyInstanceId,
                                     Long positionId, String positionCycleKey, String symbol, String direction,
                                     BigDecimal requestedQuantity, BigDecimal closedQuantity, BigDecimal remainingQuantity,
                                     BigDecimal entryPrice, String quoteAsset, BigDecimal maximumReturnRate,
                                     Instant openTime, String eventKey, String reason);

    void notifyCloseByStrategyOrder(QuantStrategy strategy, QuantCredential credential, Long strategyInstanceId,
                                    String positionCycleKey, String symbol, String direction,
                                    BigDecimal requestedQuantity, BigDecimal entryPrice, String quoteAsset,
                                    BigDecimal maximumReturnRate, Instant openTime, BigDecimal triggerReturnRate,
                                    String closeType, String reason, String eventKey);

    void notifyCloseByProtectionOrders(QuantStrategy strategy, QuantCredential credential, Long strategyInstanceId,
                                       String positionCycleKey, String symbol, String direction,
                                       BigDecimal requestedQuantity, BigDecimal entryPrice, List<Long> exchangeOrderIds,
                                       String quoteAsset, BigDecimal maximumReturnRate, Instant openTime,
                                       BigDecimal triggerReturnRate, String closeType, String reason, String eventKey);

    void notifyCloseByOrder(QuantStrategy strategy, QuantCredential credential, String symbol, String direction,
                            BigDecimal requestedQuantity, BigDecimal entryPrice, Long orderId, String quoteAsset,
                            BigDecimal maximumReturnRate, Instant openTime, BigDecimal triggerReturnRate,
                            String closeType, String reason, String eventKey);

    void notifyClosePaper(QuantStrategy strategy, QuantCredential credential, String symbol, String direction,
                          BigDecimal quantity, BigDecimal entryPrice, BigDecimal closePrice, BigDecimal realizedPnl,
                          String quoteAsset, BigDecimal walletBalance, BigDecimal availableBalance, BigDecimal unrealizedPnl,
                          BigDecimal maximumReturnRate, Instant openTime, Instant closeTime,
                          BigDecimal triggerReturnRate, String closeType, String reason, String eventKey);
}
