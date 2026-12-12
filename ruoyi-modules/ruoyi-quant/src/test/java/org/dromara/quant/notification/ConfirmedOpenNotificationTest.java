package org.dromara.quant.notification;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.ConfirmedOpenExecution;
import org.dromara.quant.notification.domain.QuantNotification;
import org.dromara.quant.notification.mapper.QuantNotificationMapper;
import org.dromara.quant.notification.mapper.QuantTradeNotificationQueryMapper;
import org.dromara.quant.risk.mapper.QuantRiskConfigMapper;
import org.dromara.system.api.MessageService;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskExecutor;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ConfirmedOpenNotificationTest {
    private static final Instant CONFIRMED_AT = Instant.parse("2026-12-05T09:00:00Z");

    @Test
    void exchangeConfirmedOpenUsesExistingFillVerificationOutbox() {
        TableInfoHelper.initTableInfo(
            new MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "confirmed-open-notification-exchange"),
            QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), gateway, mock(TaskExecutor.class));
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            invocation.getArgument(0, QuantNotification.class).setId(46L);
            return 1;
        });
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setRunMode("TESTNET");
        var execution = new ConfirmedOpenExecution(
            10L, 20L, 30L, 40L, "OPEN:2", "BTCUSDT", "LONG", "TESTNET",
            new BigDecimal("0.02"), null, new BigDecimal("0.02"), new BigDecimal("91000"),
            CONFIRMED_AT, 102L, "client-order-102", ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER);

        service.notifyOpen(execution, null, credential, 5, new BigDecimal("0.1"), "confirmed");

        var row = org.mockito.ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(row.capture());
        assertEquals("FACT_PENDING", row.getValue().getChannel());
        assertEquals("OPEN:102", row.getValue().getRecipient());
        assertEquals("OPEN:2", row.getValue().getEventKey());
        verifyNoInteractions(gateway);
    }

    @Test
    void terminalPartialExchangeOpenUsesExistingFillVerificationOutbox() {
        TableInfoHelper.initTableInfo(
            new MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "confirmed-open-notification-terminal-partial"),
            QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), mock(TaskExecutor.class));
        when(mapper.insert(any(QuantNotification.class))).thenReturn(1);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setRunMode("TESTNET");
        var execution = new ConfirmedOpenExecution(
            10L, 20L, 30L, 40L, "OPEN:2C", "BTCUSDT", "LONG", "TESTNET",
            new BigDecimal("0.01"), null, new BigDecimal("0.01"), new BigDecimal("91000"),
            CONFIRMED_AT, 103L, "client-order-103", ConfirmedOpenExecution.Source.EXCHANGE_TERMINAL_PARTIAL_ORDER);

        service.notifyOpen(execution, null, credential, 5, new BigDecimal("0.1"), "terminal partial confirmed");

        var row = org.mockito.ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(row.capture());
        assertEquals("FACT_PENDING", row.getValue().getChannel());
        assertEquals("OPEN:103", row.getValue().getRecipient());
        assertEquals("OPEN:2C", row.getValue().getEventKey());
    }

    @Test
    void paperDuplicateConfirmedOpenIsIgnoredByOutboxUniqueKey() {
        TableInfoHelper.initTableInfo(
            new MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "confirmed-open-notification-paper-duplicate"),
            QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), mock(TaskExecutor.class));
        when(mapper.insert(any(QuantNotification.class))).thenThrow(new org.springframework.dao.DuplicateKeyException("duplicate event"));

        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setRunMode("PAPER");
        var execution = new ConfirmedOpenExecution(
            10L, 20L, 30L, 40L, "OPEN:1", "BTCUSDT", "SHORT", "PAPER",
            null, null, new BigDecimal("0.02"), new BigDecimal("91000"),
            CONFIRMED_AT, null, null, ConfirmedOpenExecution.Source.PAPER_SETTLEMENT);

        service.notifyOpen(execution, null, credential, 5, new BigDecimal("0.1"), "paper confirmed");
        service.notifyOpen(execution, null, credential, 5, new BigDecimal("0.1"), "paper confirmed");

        verify(mapper, times(2)).insert(any(QuantNotification.class));
    }

    @Test
    void paperConfirmedOpenUsesImmediateExistingNotificationPath() {
        TableInfoHelper.initTableInfo(
            new MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "confirmed-open-notification-paper"),
            QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), gateway, mock(TaskExecutor.class));
        when(mapper.insert(any(QuantNotification.class))).thenReturn(1);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setRunMode("PAPER");
        var execution = new ConfirmedOpenExecution(
            10L, 20L, 30L, 40L, "OPEN:1", "BTCUSDT", "SHORT", "PAPER",
            null, null, new BigDecimal("0.02"), new BigDecimal("91000"),
            CONFIRMED_AT, null, null, ConfirmedOpenExecution.Source.PAPER_SETTLEMENT);

        service.notifyOpen(execution, null, credential, 5, new BigDecimal("0.1"), "paper confirmed");

        var row = org.mockito.ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(row.capture());
        assertEquals("OPEN:1", row.getValue().getEventKey());
        assertEquals("SYSTEM", row.getValue().getChannel());
        verifyNoInteractions(gateway);
    }
}
