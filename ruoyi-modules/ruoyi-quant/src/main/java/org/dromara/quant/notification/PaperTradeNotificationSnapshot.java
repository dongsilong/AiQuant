package org.dromara.quant.notification;

import java.util.Map;

/**
 * 已确认交易生成的不可变通知事件事实快照。
 */
public record PaperTradeNotificationSnapshot(
    Long credentialId,
    String eventKey,
    String eventType,
    String eventSource,
    Long strategyId,
    Long strategyInstanceId,
    Long positionId,
    String positionCycleKey,
    String symbol,
    String direction,
    String runMode,
    String subject,
    String content,
    Map<String, Object> eventPayload
) {
    public PaperTradeNotificationSnapshot {
        if (credentialId == null || eventKey == null || eventKey.isBlank()
            || eventType == null || eventSource == null || symbol == null || symbol.isBlank()
            || direction == null || runMode == null || subject == null || content == null) {
            throw new IllegalArgumentException("交易通知事实快照缺少必要字段");
        }
        eventPayload = eventPayload == null ? Map.of() : Map.copyOf(eventPayload);
    }
}
