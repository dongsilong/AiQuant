package org.dromara.quant.notification;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.dromara.quant.notification.domain.QuantNotification;
import org.dromara.quant.notification.domain.QuantNotificationEvent;
import org.dromara.quant.notification.mapper.QuantNotificationEventMapper;
import org.dromara.quant.notification.mapper.QuantNotificationMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class QuantNotificationEventOutboxConverterTest {

    @Test
    void convertsEventIntoOneOutboxRowPerSnapshottedRecipient() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(),
            "notification-event-outbox-test"), QuantNotification.class);
        QuantNotificationEventMapper eventMapper = mock(QuantNotificationEventMapper.class);
        QuantNotificationMapper notificationMapper = mock(QuantNotificationMapper.class);
        QuantNotificationEvent event = new QuantNotificationEvent();
        event.setId(7L);
        event.setCredentialId(9L);
        event.setEventKey("PAPER:OPEN:cycle-1");
        event.setSubject("开仓通知");
        event.setContent("已确认开仓");
        event.setSystemRecipients("[101,102]");
        event.setEmailRecipients("[\"one@example.invalid\",\"two@example.invalid\"]");
        event.setStatus("PROCESSING");
        event.setOwnerToken("worker-token");
        event.setCreatedAt(LocalDateTime.of(2026, 12, 17, 8, 0));
        when(eventMapper.selectById(7L)).thenReturn(event);
        when(notificationMapper.selectOne(any())).thenReturn(null);
        when(notificationMapper.insert(any(QuantNotification.class))).thenReturn(1);
        when(eventMapper.markOutboxed(eq(7L), eq("worker-token"), any())).thenReturn(1);

        new QuantNotificationEventOutboxConverter(eventMapper, notificationMapper).convert(7L, "worker-token");

        ArgumentCaptor<QuantNotification> rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(notificationMapper, times(4)).insert(rows.capture());
        List<QuantNotification> inserted = new ArrayList<>(rows.getAllValues());
        assertEquals(List.of("101", "102", "one@example.invalid", "two@example.invalid"),
            inserted.stream().map(QuantNotification::getRecipient).toList());
        assertEquals(List.of("SYSTEM", "SYSTEM", "EMAIL", "EMAIL"),
            inserted.stream().map(QuantNotification::getChannel).toList());
        assertEquals(1, inserted.stream().map(QuantNotification::getEventKey).distinct().count());
        assertEquals("PAPER:OPEN:cycle-1", inserted.get(0).getEventKey());
        verify(eventMapper).markOutboxed(eq(7L), eq("worker-token"), any());
    }
}
