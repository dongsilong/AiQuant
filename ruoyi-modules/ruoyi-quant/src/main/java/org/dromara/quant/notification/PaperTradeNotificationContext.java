package org.dromara.quant.notification;

/**
 * PAPER 交易通知所需的策略身份上下文；成交事实由 PAPER 结算记录读取。
 */
public record PaperTradeNotificationContext(
    Long strategyId,
    Long strategyInstanceId,
    String positionCycleKey,
    String symbol,
    String direction,
    String runMode
) {
    public PaperTradeNotificationContext {
        if (symbol == null || symbol.isBlank() || direction == null || runMode == null) {
            throw new IllegalArgumentException("PAPER 交易通知上下文缺少必要字段");
        }
    }
}
