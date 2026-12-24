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
    void recordedEventWakesOnlyThatEventAndRequiresTheSameClaimAsTheScheduledWorker() {
        var eventMapper = mock(QuantNotificationEventMapper.class);
        var converter = mock(QuantNotificationEventOutboxConverter.class);
        var worker = new QuantNotificationEventOutboxWorker(eventMapper, converter);
        worker.setNotificationExecutor(new org.springframework.core.task.SyncTaskExecutor());
        var event = new QuantNotificationEvent();
        event.setId(7L);
        when(eventMapper.selectById(7L)).thenReturn(event);
        when(eventMapper.claim(eq(7L), anyString(), any(), any())).thenReturn(1, 0);

        worker.onRecorded(new QuantNotificationEventRecorder.Recorded(7L));
        worker.onRecorded(new QuantNotificationEventRecorder.Recorded(7L));

        verify(converter, times(1)).convert(eq(7L), anyString());
        verify(eventMapper, never()).selectPending(any(), anyInt());
    }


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
        var nextId = new java.util.concurrent.atomic.AtomicLong(100);
        when(notificationMapper.insert(any(QuantNotification.class))).thenAnswer(call -> {
            ((QuantNotification) call.getArgument(0)).setId(nextId.incrementAndGet());
            return 1;
        });
        when(eventMapper.markOutboxed(eq(7L), eq("worker-token"), any())).thenReturn(1);

        var events = mock(org.springframework.context.ApplicationEventPublisher.class);
        var converter = new QuantNotificationEventOutboxConverter(eventMapper, notificationMapper);
        converter.setApplicationEventPublisher(events);
        var previousZone = java.util.TimeZone.getDefault();
        LocalDateTime before;
        LocalDateTime after;
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"));
            before = LocalDateTime.now();
            converter.convert(7L, "worker-token");
            after = LocalDateTime.now();
        } finally {
            java.util.TimeZone.setDefault(previousZone);
        }

        ArgumentCaptor<QuantNotification> rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(notificationMapper, times(4)).insert(rows.capture());
        List<QuantNotification> inserted = new ArrayList<>(rows.getAllValues());
        assertEquals(List.of("101", "102", "one@example.invalid", "two@example.invalid"),
            inserted.stream().map(QuantNotification::getRecipient).toList());
        assertEquals(List.of("SYSTEM", "SYSTEM", "EMAIL", "EMAIL"),
            inserted.stream().map(QuantNotification::getChannel).toList());
        assertEquals(1, inserted.stream().map(QuantNotification::getEventKey).distinct().count());
        assertEquals("PAPER:OPEN:cycle-1", inserted.get(0).getEventKey());
        // The event uses UTC, while the existing notification delivery scheduler uses local time.
        for (QuantNotification row : inserted) {
            assertEquals(LocalDateTime.of(2026, 12, 17, 16, 0), row.getCreatedAt());
            org.junit.jupiter.api.Assertions.assertFalse(row.getNextRetryAt().isBefore(before));
            org.junit.jupiter.api.Assertions.assertFalse(row.getNextRetryAt().isAfter(after));
        }
        verify(eventMapper).markOutboxed(eq(7L), eq("worker-token"), any());
        for (Long id : List.of(101L, 102L, 103L, 104L)) {
            verify(events).publishEvent(new QuantNotificationEventOutboxConverter.OutboxReady(id, id <= 102L ? "SYSTEM" : "EMAIL"));
        }
    }
}
