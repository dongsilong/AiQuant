package org.dromara.quant.notification.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 已确认交易通知事件事实；独立于通知投递 Outbox 保存事件内容和事件时收件人快照。
 */
@Data
@TableName("quant_notification_event")
public class QuantNotificationEvent {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long credentialId;
    private String eventKey;
    private String eventType;
    private String eventSource;
    private Long strategyId;
    private Long strategyInstanceId;
    private Long positionId;
    private String positionCycleKey;
    private String symbol;
    private String direction;
    private String runMode;
    private String subject;
    private String content;
    /** JSON array of terminal user IDs captured when the trade event is confirmed. */
    private String systemRecipients;
    /** JSON array of email addresses captured when the trade event is confirmed. */
    private String emailRecipients;
    /** JSON object containing immutable confirmed trade facts and associated exchange order IDs. */
    private String eventPayload;
    private String status;
    private Integer retryCount;
    private LocalDateTime nextRetryAt;
    private String ownerToken;
    private LocalDateTime leaseUntil;
    private String lastError;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
