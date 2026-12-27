package org.dromara.quant.notification;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.notification.domain.QuantNotificationEvent;
import org.dromara.quant.notification.mapper.QuantNotificationEventMapper;
import org.dromara.quant.notification.mapper.QuantTradeNotificationQueryMapper;
import org.dromara.quant.risk.domain.QuantRiskConfig;
import org.dromara.quant.risk.mapper.QuantRiskConfigMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 持久化已确认交易的通知内容和事件发生时的收件人快照。
 */
@RequiredArgsConstructor
@Service
public class QuantNotificationEventRecorder implements org.springframework.context.ApplicationEventPublisherAware {
    record Recorded(Long id) { }
    private org.springframework.context.ApplicationEventPublisher events;

    @Override
    public void setApplicationEventPublisher(org.springframework.context.ApplicationEventPublisher publisher) {
        this.events = publisher;
    }
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private final QuantNotificationEventMapper eventMapper;
    private final QuantTradeNotificationQueryMapper queryMapper;
    private final QuantRiskConfigMapper riskConfigMapper;
    private final QuantProperties properties;

    @Transactional
    public void record(PaperTradeNotificationSnapshot snapshot) {
        QuantNotificationEvent existing = find(snapshot);
        if (existing != null) {
            verifySameFacts(existing, snapshot);
            return;
        }

        List<Long> systemRecipients = systemRecipients(snapshot.credentialId());
        List<String> emailRecipients = emailRecipients(snapshot.credentialId());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        QuantNotificationEvent event = new QuantNotificationEvent();
        event.setCredentialId(snapshot.credentialId());
        event.setEventKey(snapshot.eventKey());
        event.setEventType(snapshot.eventType());
        event.setEventSource(snapshot.eventSource());
        event.setStrategyId(snapshot.strategyId());
        event.setStrategyInstanceId(snapshot.strategyInstanceId());
        event.setPositionId(snapshot.positionId());
        event.setPositionCycleKey(snapshot.positionCycleKey());
        event.setSymbol(snapshot.symbol());
        event.setDirection(snapshot.direction());
        event.setRunMode(snapshot.runMode());
        event.setSubject(snapshot.subject());
        event.setContent(snapshot.content());
        event.setSystemRecipients(writeJson(systemRecipients));
        event.setEmailRecipients(writeJson(emailRecipients));
        event.setEventPayload(writeJson(snapshot.eventPayload()));
        event.setStatus("PENDING");
        event.setRetryCount(0);
        event.setNextRetryAt(now);
        event.setCreatedAt(now);
        event.setUpdatedAt(now);

        try {
            if (eventMapper.insert(event) != 1) {
                throw new IllegalStateException("交易通知事件事实写入失败");
            }
            if (events != null && event.getId() != null) {
                events.publishEvent(new Recorded(event.getId()));
            }
        } catch (DuplicateKeyException duplicate) {
            QuantNotificationEvent duplicateEvent = find(snapshot);
            try {
                verifySameFacts(duplicateEvent, snapshot);
            } catch (IllegalStateException conflict) {
                throw new IllegalStateException("交易通知事件幂等键对应不同事实: " + snapshot.eventKey(), duplicate);
            }
        }
    }

    private List<Long> systemRecipients(Long credentialId) {
        LinkedHashSet<Long> recipients = new LinkedHashSet<>();
        Long ownerId = queryMapper.selectCredentialOwnerId(credentialId);
        if (ownerId != null) {
            recipients.add(ownerId);
        }
        List<Long> admins = queryMapper.selectActiveAdminUserIds();
        if (admins != null) {
            recipients.addAll(admins);
        }
        return List.copyOf(recipients);
    }

    private List<String> emailRecipients(Long credentialId) {
        QuantRiskConfig risk = riskConfigMapper.selectOne(new LambdaQueryWrapper<QuantRiskConfig>()
            .eq(QuantRiskConfig::getCredentialId, credentialId));
        String raw = risk == null ? null : risk.getNotificationEmails();
        if ((raw == null || raw.isBlank()) && properties.getNotification() != null) {
            raw = properties.getNotification().getDefaultEmails();
        }
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split("[,;\\s]+"))
            .map(String::trim).filter(value -> !value.isBlank()).distinct().toList();
    }

    private String writeJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("量化交易通知事件快照序列化失败", ex);
        }
    }

    private QuantNotificationEvent find(PaperTradeNotificationSnapshot snapshot) {
        return eventMapper.selectOne(new LambdaQueryWrapper<QuantNotificationEvent>()
            .eq(QuantNotificationEvent::getCredentialId, snapshot.credentialId())
            .eq(QuantNotificationEvent::getEventKey, snapshot.eventKey()));
    }

    private void verifySameFacts(QuantNotificationEvent existing, PaperTradeNotificationSnapshot snapshot) {
        boolean same = existing != null
            && java.util.Objects.equals(existing.getEventType(), snapshot.eventType())
            && java.util.Objects.equals(existing.getEventSource(), snapshot.eventSource())
            && java.util.Objects.equals(existing.getStrategyId(), snapshot.strategyId())
            && java.util.Objects.equals(existing.getStrategyInstanceId(), snapshot.strategyInstanceId())
            && java.util.Objects.equals(existing.getPositionId(), snapshot.positionId())
            && java.util.Objects.equals(existing.getPositionCycleKey(), snapshot.positionCycleKey())
            && java.util.Objects.equals(existing.getSymbol(), snapshot.symbol())
            && java.util.Objects.equals(existing.getDirection(), snapshot.direction())
            && java.util.Objects.equals(existing.getRunMode(), snapshot.runMode())
            && java.util.Objects.equals(existing.getSubject(), snapshot.subject())
            && java.util.Objects.equals(existing.getContent(), snapshot.content());
        if (same) {
            try {
                same = JSON.readTree(existing.getEventPayload()).equals(JSON.valueToTree(snapshot.eventPayload()));
            } catch (JsonProcessingException ex) {
                throw new IllegalStateException("量化交易通知事件事实比较失败", ex);
            }
        }
        if (!same) {
            throw new IllegalStateException("PAPER 交易通知事件幂等键对应不同交易事实: " + snapshot.eventKey());
        }
    }
}
