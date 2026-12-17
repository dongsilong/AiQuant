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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 在交易事实事务内记录通知内容和事件发生时的收件人快照。
 */
@RequiredArgsConstructor
@Service
public class QuantNotificationEventRecorder {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private final QuantNotificationEventMapper eventMapper;
    private final QuantTradeNotificationQueryMapper queryMapper;
    private final QuantRiskConfigMapper riskConfigMapper;
    private final QuantProperties properties;

    @Transactional
    public void record(PaperTradeNotificationSnapshot snapshot) {
        List<Long> systemRecipients = systemRecipients(snapshot.credentialId());
        List<String> emailRecipients = emailRecipients(snapshot.credentialId());
        LocalDateTime now = LocalDateTime.now();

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
                throw new IllegalStateException("PAPER 交易通知事件事实写入失败");
            }
        } catch (DuplicateKeyException duplicate) {
            QuantNotificationEvent existing = eventMapper.selectOne(new LambdaQueryWrapper<QuantNotificationEvent>()
                .eq(QuantNotificationEvent::getCredentialId, snapshot.credentialId())
                .eq(QuantNotificationEvent::getEventKey, snapshot.eventKey()));
            if (!sameFacts(existing, event)) {
                throw new IllegalStateException("PAPER 交易通知事件幂等键对应不同事实: " + snapshot.eventKey(), duplicate);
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
        if (recipients.isEmpty()) {
            throw new IllegalStateException("量化交易通知事件没有可用的站内消息接收人");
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

    private boolean sameFacts(QuantNotificationEvent left, QuantNotificationEvent right) {
        return left != null
            && java.util.Objects.equals(left.getEventType(), right.getEventType())
            && java.util.Objects.equals(left.getEventSource(), right.getEventSource())
            && java.util.Objects.equals(left.getStrategyId(), right.getStrategyId())
            && java.util.Objects.equals(left.getStrategyInstanceId(), right.getStrategyInstanceId())
            && java.util.Objects.equals(left.getPositionId(), right.getPositionId())
            && java.util.Objects.equals(left.getPositionCycleKey(), right.getPositionCycleKey())
            && java.util.Objects.equals(left.getSymbol(), right.getSymbol())
            && java.util.Objects.equals(left.getDirection(), right.getDirection())
            && java.util.Objects.equals(left.getRunMode(), right.getRunMode())
            && java.util.Objects.equals(left.getSubject(), right.getSubject())
            && java.util.Objects.equals(left.getContent(), right.getContent())
            && java.util.Objects.equals(left.getSystemRecipients(), right.getSystemRecipients())
            && java.util.Objects.equals(left.getEmailRecipients(), right.getEmailRecipients())
            && java.util.Objects.equals(left.getEventPayload(), right.getEventPayload());
    }
}
