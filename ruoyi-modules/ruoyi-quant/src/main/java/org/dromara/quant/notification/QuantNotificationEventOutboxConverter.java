package org.dromara.quant.notification;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.notification.domain.QuantNotification;
import org.dromara.quant.notification.domain.QuantNotificationEvent;
import org.dromara.quant.notification.mapper.QuantNotificationEventMapper;
import org.dromara.quant.notification.mapper.QuantNotificationMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

/**
 * 将已提交的交易通知事件转换为按收件人拆分的通知 Outbox。
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class QuantNotificationEventOutboxConverter implements org.springframework.context.ApplicationEventPublisherAware {
    record OutboxReady(Long id, String channel) { }
    private org.springframework.context.ApplicationEventPublisher events;

    @Override
    public void setApplicationEventPublisher(org.springframework.context.ApplicationEventPublisher publisher) {
        this.events = publisher;
    }
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final TypeReference<List<Long>> USER_IDS = new TypeReference<>() { };
    private static final TypeReference<List<String>> EMAILS = new TypeReference<>() { };

    private final QuantNotificationEventMapper eventMapper;
    private final QuantNotificationMapper notificationMapper;

    @Transactional
    public void convert(Long eventId, String ownerToken) {
        QuantNotificationEvent event = eventMapper.selectById(eventId);
        if (event == null || !"PROCESSING".equals(event.getStatus())
            || !Objects.equals(ownerToken, event.getOwnerToken())) {
            return;
        }

        List<Long> systemRecipients = read(event.getSystemRecipients(), USER_IDS);
        List<String> emailRecipients = read(event.getEmailRecipients(), EMAILS);
        for (Long userId : systemRecipients) {
            if (userId != null) {
                enqueue(event, "SYSTEM", String.valueOf(userId));
            }
        }
        for (String email : emailRecipients) {
            if (email != null && !email.isBlank()) {
                enqueue(event, "EMAIL", email);
            }
        }
        if (systemRecipients.isEmpty() && emailRecipients.isEmpty()) {
            log.warn("交易通知事件没有收件人，事件将完成转换但不会产生投递记录 eventId={} eventKey={}",
                eventId, event.getEventKey());
        }

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (eventMapper.markOutboxed(eventId, ownerToken, now) != 1) {
            throw new IllegalStateException("交易通知事件租约已失效，不能标记为 OUTBOXED eventId=" + eventId);
        }
    }

    private void enqueue(QuantNotificationEvent event, String channel, String recipient) {
        QuantNotification existing = notificationMapper.selectOne(new LambdaQueryWrapper<QuantNotification>()
            .eq(QuantNotification::getCredentialId, event.getCredentialId())
            .eq(QuantNotification::getChannel, channel)
            .eq(QuantNotification::getRecipient, recipient)
            .eq(QuantNotification::getEventKey, event.getEventKey()));
        if (existing != null) {
            verifySameNotification(existing, event);
            return;
        }

        QuantNotification notification = new QuantNotification();
        notification.setCredentialId(event.getCredentialId());
        notification.setChannel(channel);
        notification.setRecipient(recipient);
        notification.setEventKey(event.getEventKey());
        notification.setSubject(event.getSubject());
        notification.setContent(event.getContent());
        notification.setStatus("PENDING");
        notification.setRetryCount(0);
        // The event outbox is UTC; the existing delivery table and claim clock use system-local time.
        notification.setNextRetryAt(LocalDateTime.now());
        notification.setCreatedAt(event.getCreatedAt() == null ? null : event.getCreatedAt()
            .atOffset(ZoneOffset.UTC).atZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime());
        try {
            if (notificationMapper.insert(notification) != 1) {
                throw new IllegalStateException("交易通知 Outbox 写入失败 eventKey=" + event.getEventKey());
            }
            if (events != null && notification.getId() != null) {
                events.publishEvent(new OutboxReady(notification.getId(), notification.getChannel()));
            }
        } catch (DuplicateKeyException duplicate) {
            QuantNotification duplicateNotification = notificationMapper.selectOne(new LambdaQueryWrapper<QuantNotification>()
                .eq(QuantNotification::getCredentialId, event.getCredentialId())
                .eq(QuantNotification::getChannel, channel)
                .eq(QuantNotification::getRecipient, recipient)
                .eq(QuantNotification::getEventKey, event.getEventKey()));
            verifySameNotification(duplicateNotification, event);
        }
    }

    private void verifySameNotification(QuantNotification existing, QuantNotificationEvent event) {
        if (existing == null || !Objects.equals(existing.getSubject(), event.getSubject())
            || !Objects.equals(existing.getContent(), event.getContent())) {
            throw new IllegalStateException("通知 Outbox 幂等键对应不同通知内容 eventKey=" + event.getEventKey());
        }
    }

    private <T> T read(String json, TypeReference<T> type) {
        try {
            return JSON.readValue(json, type);
        } catch (Exception ex) {
            throw new IllegalStateException("交易通知收件人快照解析失败", ex);
        }
    }
}
