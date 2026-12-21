package org.dromara.quant.notification;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.notification.domain.QuantNotificationEvent;
import org.dromara.quant.notification.mapper.QuantNotificationEventMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * 领取已提交的交易通知事件并转换为通知 Outbox。
 */
@Slf4j
@RequiredArgsConstructor
@Component
public class QuantNotificationEventOutboxWorker {
    private static final int BATCH_SIZE = 50;

    private final QuantNotificationEventMapper eventMapper;
    private final QuantNotificationEventOutboxConverter converter;

    private org.springframework.core.task.TaskExecutor notificationExecutor;

    @org.springframework.beans.factory.annotation.Autowired
    public void setNotificationExecutor(
        @org.springframework.beans.factory.annotation.Qualifier("quantNotificationExecutor") org.springframework.core.task.TaskExecutor executor) {
        this.notificationExecutor = executor;
    }

    @org.springframework.transaction.event.TransactionalEventListener(fallbackExecution = true)
    public void onRecorded(QuantNotificationEventRecorder.Recorded event) {
        try {
            notificationExecutor.execute(() -> {
                try {
                    process(eventMapper.selectById(event.id()));
                } catch (RuntimeException ex) {
                    log.warn("交易通知事件即时转换未完成，保留后台补偿 eventId={}", event.id(), ex);
                }
            });
        } catch (RuntimeException ex) {
            log.warn("无法唤起即时事件转换，保留后台补偿 eventId={}", event.id(), ex);
        }
    }

    @Scheduled(fixedDelay = 5000L, initialDelay = 5000L)
    public void processPendingEvents() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        List<QuantNotificationEvent> events = eventMapper.selectPending(now, BATCH_SIZE);
        for (QuantNotificationEvent event : events) {
            process(event);
        }
    }

    private void process(QuantNotificationEvent event) {
        if (event == null || event.getId() == null) {
            return;
        }
        String ownerToken = UUID.randomUUID().toString();
        LocalDateTime claimedAt = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime leaseUntil = claimedAt.plusMinutes(2);
        if (eventMapper.claim(event.getId(), ownerToken, leaseUntil, claimedAt) != 1) {
            return;
        }
        try {
            converter.convert(event.getId(), ownerToken);
        } catch (RuntimeException ex) {
            int retryCount = (event.getRetryCount() == null ? 0 : event.getRetryCount()) + 1;
            long delaySeconds = Math.min(1800L, 30L * (1L << Math.min(retryCount - 1, 6)));
            String message = ex.getMessage();
            if (message == null || message.isBlank()) {
                message = ex.getClass().getSimpleName();
            }
            if (message.length() > 2000) {
                message = message.substring(0, 2000);
            }
            LocalDateTime failedAt = LocalDateTime.now(ZoneOffset.UTC);
            int updated = eventMapper.markRetry(event.getId(), ownerToken, retryCount,
                failedAt.plusSeconds(delaySeconds), message, failedAt);
            if (updated == 0) {
                log.warn("交易通知事件转换失败，但当前 worker 已失去租约 eventId={}", event.getId(), ex);
            } else {
                log.error("交易通知事件转换失败，已安排重试 eventId={} retry={}", event.getId(), retryCount, ex);
            }
        }
    }
}
