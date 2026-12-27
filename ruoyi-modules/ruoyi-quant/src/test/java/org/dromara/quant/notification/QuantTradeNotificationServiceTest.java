package org.dromara.quant.notification;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.notification.domain.QuantNotification;
import org.dromara.quant.notification.mapper.QuantNotificationMapper;
import org.dromara.quant.notification.mapper.QuantTradeNotificationQueryMapper;
import org.dromara.quant.risk.mapper.QuantRiskConfigMapper;
import org.dromara.system.api.MessageService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.core.task.TaskExecutor;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class QuantTradeNotificationServiceTest {
    @Test
    void realizedCloseRateUsesActualQuantityAndFrozenLeverage() {
        assertEquals("-15.00%", QuantTradeNotificationService.realizedCloseReturnRate(new BigDecimal("-3"), new BigDecimal("100"), new BigDecimal("2"), 10));
        assertEquals("15.00%", QuantTradeNotificationService.realizedCloseReturnRate(new BigDecimal("3"), new BigDecimal("100"), new BigDecimal("2"), 10));
        assertEquals("0.00%", QuantTradeNotificationService.realizedCloseReturnRate(BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ONE, 5));
        assertEquals("待核实", QuantTradeNotificationService.realizedCloseReturnRate(BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ONE, null));
        assertEquals("待核实", QuantTradeNotificationService.realizedCloseReturnRate(BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE, 10));
    }

    @Test
    void blockedEntryNoticeUsesActualAccountMode() {
        var messages = mock(MessageService.class);
        var query = mock(QuantTradeNotificationQueryMapper.class);
        when(query.selectActiveAdminUserIds()).thenReturn(List.of(1L));
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class),
            mock(QuantNotificationMapper.class), new QuantProperties(), messages, query,
            mock(ExchangeGateway.class), mock(TaskExecutor.class));
        var credential = new QuantCredential();
        credential.setId(1L);
        credential.setRunMode("TESTNET");
        service.notifyLiveBlocked(credential, "BTCUSDT", "loss limit");
        credential.setId(2L);
        credential.setRunMode("LIVE");
        service.notifyLiveBlocked(credential, "BTCUSDT", "loss limit");
        credential.setId(3L);
        credential.setRunMode("PAPER");
        service.notifyLiveBlocked(credential, "BTCUSDT", "loss limit");
        service.notifyLiveBlocked((QuantCredential) null, "BTCUSDT", "loss limit");
        var notices = ArgumentCaptor.forClass(org.dromara.system.api.domain.PushPayloadDTO.class);
        verify(messages, times(4)).publishMessage(eq(List.of(1L)), notices.capture());
        assertTrue(notices.getAllValues().get(0).getMessage().startsWith("模拟盘开仓已阻止\n账户模式: TESTNET"));
        assertTrue(notices.getAllValues().get(1).getMessage().startsWith("实盘开仓已阻止\n账户模式: LIVE"));
        assertTrue(notices.getAllValues().get(2).getMessage().startsWith("本地模拟开仓已阻止\n账户模式: PAPER"));
        assertTrue(notices.getAllValues().get(3).getMessage().startsWith("开仓已阻止\n账户模式:"));
    }

    @Test
    void emailBacklogDoesNotQueueSystemDeliveryAndDuplicateWakeDoesNotEnqueueAgain() {
        var mapper = mock(QuantNotificationMapper.class);
        var system = mock(TaskExecutor.class);
        var mail = mock(TaskExecutor.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), system);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "mailExecutor", mail);
        var email = new QuantNotificationEventOutboxConverter.OutboxReady(101L, "EMAIL");
        service.onOutboxReady(email);
        service.onOutboxReady(email);
        verify(mail).execute(any(Runnable.class));
        verifyNoInteractions(system);
        service.onOutboxReady(new QuantNotificationEventOutboxConverter.OutboxReady(102L, "SYSTEM"));
        verify(system).execute(any(Runnable.class));
        verifyNoInteractions(mapper);
    }

    @Test
    void strategyCloseFactTaskReusesStableExecutionEventKeyOnReplay() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-close-idempotency-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), mock(TaskExecutor.class));
        var credential = new QuantCredential();
        credential.setId(10L);
        var persisted = new java.util.concurrent.atomic.AtomicReference<QuantNotification>();
        when(mapper.selectOne(any())).thenAnswer(invocation -> persisted.get());
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            var row = (QuantNotification) invocation.getArgument(0);
            row.setId(88L);
            persisted.set(row);
            return 1;
        });

        service.notifyCloseByStrategyOrder(null, credential, 20L, "cycle-1", "BTCUSDT", "LONG", BigDecimal.ONE,
            BigDecimal.TEN, "USDT", null, Instant.parse("2026-12-05T00:00:00Z"), null, "STOP", "test", "exit-attempt-1");
        service.notifyCloseByStrategyOrder(null, credential, 20L, "cycle-1", "BTCUSDT", "LONG", BigDecimal.ONE,
            BigDecimal.TEN, "USDT", null, Instant.parse("2026-12-05T00:00:00Z"), null, "STOP", "test", "exit-attempt-1");

        assertNotNull(persisted.get());
        assertEquals("exit-attempt-1", persisted.get().getEventKey());
        assertEquals("STRATEGY:20:cycle-1:exit-attempt-1", persisted.get().getRecipient());
        verify(mapper, times(1)).insert(any(QuantNotification.class));
    }

    @Test
    void paperCloseNotificationPersistsEventKeyForOutboxIdempotency() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-paper-idempotency-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var properties = new QuantProperties();
        properties.getNotification().setDefaultEmails("test@example.invalid");
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, properties,
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), mock(TaskExecutor.class));
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(89L);
            return 1;
        });

        service.notifyClosePaper(null, (QuantCredential) null, "BTCUSDT", "LONG", BigDecimal.ONE, BigDecimal.TEN, BigDecimal.valueOf(11),
            BigDecimal.ONE, "USDT", BigDecimal.valueOf(101), BigDecimal.valueOf(90), BigDecimal.ZERO, BigDecimal.valueOf(8),
            null, Instant.parse("2026-12-05T00:00:00Z"), null, "STOP", "test", "paper-exit-1");

        var rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, times(2)).insert(rows.capture());
        assertEquals(2, rows.getAllValues().size());
        assertTrue(rows.getAllValues().stream().allMatch(row -> "paper-exit-1".equals(row.getEventKey())));
        assertEquals(List.of("SYSTEM", "EMAIL"), rows.getAllValues().stream().map(QuantNotification::getChannel).toList());
        rows.getAllValues().forEach(row -> assertTrue(row.getContent().matches("(?s).*\\n时间: \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}$"), row.getContent()));
    }

    @Test
    void tradingCallerQueuesEmailAndBackgroundWorkerClaimsIt() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var properties = new QuantProperties();
        properties.getNotification().setDefaultEmails("test@example.invalid");
        var executor = mock(TaskExecutor.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            Runnable task = invocation.getArgument(0);
            task.run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, properties,
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), executor);
        var insertedNotifications = new java.util.HashMap<Long, QuantNotification>();
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            QuantNotification notification = invocation.getArgument(0);
            notification.setId((long) notification.getChannel().hashCode());
            insertedNotifications.put(notification.getId(), notification);
            return 1;
        });
        when(mapper.selectById(anyLong())).thenAnswer(invocation -> insertedNotifications.get(invocation.getArgument(0)));
        when(mapper.claim(anyLong(), anyString(), any())).thenReturn(1);
        when(mapper.claim(eq((long) "EMAIL".hashCode()), anyString(), any())).thenReturn(0);

        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            service.notifyOpen(null, null, "BTCUSDT", "LONG", BigDecimal.ONE, BigDecimal.TEN, 5, BigDecimal.ONE, "test");
            verify(mapper, times(2)).insert(any(QuantNotification.class));
            verifyNoInteractions(executor);
            org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()
                .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }

        var rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, times(2)).insert(rows.capture());
        var mail = rows.getAllValues().stream().filter(row -> "EMAIL".equals(row.getChannel())).findFirst().orElseThrow();
        assertEquals("PENDING", mail.getStatus());
        assertNotNull(mail.getNextRetryAt());
        verify(mapper).claim(eq((long) "SYSTEM".hashCode()), any(), any());

        mail.setId((long) "EMAIL".hashCode());
        when(mapper.selectList(any())).thenReturn(List.of(mail));
        // 未抢占成功时不发送邮件；验证调度器仍消费持久化 Outbox。
        service.retryPendingNotifications();
        verify(mapper, times(2)).claim(eq((long) "EMAIL".hashCode()), any(), any());
    }

    @Test
    void liveOpenNotificationQueuesExchangeFillTimeVerificationWithoutBlockingCaller() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-open-pending-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), gateway, mock(TaskExecutor.class));
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(46L);
            return 1;
        });
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("TESTNET");

        service.notifyOpen(null, credential, "BTCUSDT", "LONG", BigDecimal.ONE, BigDecimal.TEN, 5,
            new BigDecimal("0.1"), Instant.now(), 102L, "test open");

        var rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(rows.capture());
        assertEquals("FACT_PENDING", rows.getValue().getChannel());
        assertEquals("OPEN:102", rows.getValue().getRecipient());
        assertTrue(rows.getValue().getContent().contains("\"taskType\":\"OPEN\""));
        verifyNoInteractions(gateway);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void exactConfirmedOpenUsesCompleteLocalLedgerOrFallsBackToExchange(boolean localComplete) {
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mock(QuantNotificationMapper.class), new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        var credential = new QuantCredential();
        credential.setId(10L); credential.setRunMode("TESTNET"); credential.setApiKey("test-key"); credential.setSecretKey("test-secret"); credential.setSignatureType("HMAC");
        Instant filled = Instant.now().minusSeconds(3).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var execution = new org.dromara.quant.execution.ConfirmedOpenExecution(10L,20L,30L,40L,"OPEN:2","BTCUSDT","LONG","TESTNET",
            BigDecimal.ONE, BigDecimal.valueOf(100), BigDecimal.ONE, BigDecimal.valueOf(100), filled.plusSeconds(1),102L,"client-open",
            org.dromara.quant.execution.ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER);
        var order = new ExchangeGateway.OrderSnapshot("BTCUSDT",102L,"client-open","BUY","MARKET","FILLED",
            BigDecimal.ZERO,BigDecimal.ONE,BigDecimal.ONE,filled.plusSeconds(1),BigDecimal.valueOf(100),"LONG",false,filled,false);
        when(gateway.queryOrder(any(),eq("BTCUSDT"),eq(102L),isNull())).thenReturn(order);
        when(jdbc.selectVerifiedOpenFillTime(10L,20L,30L,"BTCUSDT",102L,"client-open","OPEN:2","LONG","BUY",BigDecimal.ONE))
            .thenReturn(localComplete ? java.time.LocalDateTime.ofInstant(filled,java.time.ZoneOffset.UTC) : null);
        when(gateway.queryTradesByOrder(any(),eq("BTCUSDT"),eq(102L),any(),eq(1000L))).thenReturn(List.of(
            new ExchangeGateway.TradeSnapshot("BTCUSDT",1L,102L,"BUY",BigDecimal.ONE,BigDecimal.valueOf(100),
                BigDecimal.ZERO,BigDecimal.ZERO,filled,"USDT","LONG")));
        Instant result = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"resolveOpenFillTime",credential,"BTCUSDT","LONG",102L,execution);
        assertEquals(filled,result);
        verify(gateway,times(localComplete?0:1)).queryTradesByOrder(any(),eq("BTCUSDT"),eq(102L),any(),eq(1000L));
        verify(jdbc).selectVerifiedOpenFillTime(10L,20L,30L,"BTCUSDT",102L,"client-open","OPEN:2","LONG","BUY",BigDecimal.ONE);
    }

    @Test
    void pendingOpenNotificationUsesEarliestConfirmedExchangeFillTime() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-open-fill-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var messageService = mock(MessageService.class);
        var properties = new QuantProperties();
        properties.getNotification().setDefaultEmails("test@example.invalid");
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, properties,
            messageService, jdbc, gateway, mock(TaskExecutor.class));
        var credentialMapper = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var credentialMapperField = QuantTradeNotificationService.class.getDeclaredField("credentialMapper");
        credentialMapperField.setAccessible(true);
        credentialMapperField.set(service, credentialMapper);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setAccountName("test-account");
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("TESTNET");
        when(credentialMapper.selectById(10L)).thenReturn(credential);

        Instant firstFill = Instant.parse("2026-11-10T02:00:00Z");
        Instant secondFill = Instant.parse("2026-11-10T02:00:03Z");
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(102L), isNull())).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 102L, "client-open", "BUY", "MARKET", "FILLED",
                BigDecimal.ZERO, BigDecimal.valueOf(2), BigDecimal.valueOf(2), secondFill, BigDecimal.valueOf(100)));
        when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), eq(102L), any(), eq(1000L))).thenReturn(List.of(
            new ExchangeGateway.TradeSnapshot("BTCUSDT", 1L, 102L, "BUY", BigDecimal.ONE, BigDecimal.valueOf(99),
                BigDecimal.ZERO, BigDecimal.ZERO, secondFill, "USDT", "LONG"),
            new ExchangeGateway.TradeSnapshot("BTCUSDT", 2L, 102L, "BUY", BigDecimal.ONE, BigDecimal.valueOf(100),
                BigDecimal.ZERO, BigDecimal.ZERO, firstFill, "USDT", "LONG")));
        var task = new QuantNotification();
        task.setId(47L);
        task.setCreatedAt(java.time.LocalDateTime.now());
        task.setChannel("FACT_PENDING");
        task.setRecipient("OPEN:102");
        task.setStatus("PENDING");
        task.setRetryCount(0);
        task.setNextRetryAt(java.time.LocalDateTime.now());
        task.setContent(org.dromara.quant.util.QuantJsonMapper.writeMap(java.util.Map.of(
            "taskType", "OPEN", "credentialId", "10", "symbol", "BTCUSDT", "direction", "LONG",
            "orderId", "102", "quantity", "2", "price", "100", "leverage", "5", "openRatio", "0.1",
            "reason", "test open")));
        when(mapper.selectList(any())).thenReturn(List.of(task));
        when(mapper.claim(eq(47L), any(), any())).thenReturn(1);
        when(mapper.updateClaimedFactPendingTask(eq(47L), anyString(), eq("SENT"), any(), any(), any(), any())).thenReturn(1);
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(48L);
            return 1;
        });
        when(mapper.claim(eq(48L), any(), any())).thenReturn(1);
        when(jdbc.selectCredentialOwnerId(any())).thenReturn(7L);
        when(jdbc.selectActiveAdminUserIds()).thenReturn(List.of(9L));

        service.retryPendingCloseFacts();

        var rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, atLeastOnce()).insert(rows.capture());
        var systemNotices = rows.getAllValues().stream().filter(row -> "SYSTEM".equals(row.getChannel())).toList();
        var emailNotices = rows.getAllValues().stream().filter(row -> "EMAIL".equals(row.getChannel())).toList();
        assertEquals(1, systemNotices.size());
        assertEquals(1, emailNotices.size());
        assertEquals(systemNotices.getFirst().getEventKey(), emailNotices.getFirst().getEventKey());
        assertTrue(systemNotices.getFirst().getContent().contains("开仓时间: 2026-11-10 10:00:00"));
        verify(mapper).updateClaimedFactPendingTask(eq(47L), anyString(), eq("SENT"), any(), any(), any(), any());
        verify(jdbc).clearNotificationLastError(47L);
    }

    @Test
    void pendingOpenNotificationAcceptsTerminalPartialExchangeFill() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-open-terminal-partial-fill-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var messageService = mock(MessageService.class);
        var properties = new QuantProperties();
        properties.getNotification().setDefaultEmails("test@example.invalid");
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, properties,
            messageService, jdbc, gateway, mock(TaskExecutor.class));
        var credentialMapper = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var credentialMapperField = QuantTradeNotificationService.class.getDeclaredField("credentialMapper");
        credentialMapperField.setAccessible(true);
        credentialMapperField.set(service, credentialMapper);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setAccountName("test-account");
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("TESTNET");
        when(credentialMapper.selectById(10L)).thenReturn(credential);

        Instant firstFill = Instant.parse("2026-11-10T02:00:00Z");
        Instant secondFill = Instant.parse("2026-11-10T02:00:03Z");
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(102L), isNull())).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 102L, "client-open", "BUY", "MARKET", "CANCELED",
                BigDecimal.valueOf(99), BigDecimal.valueOf(2), BigDecimal.ONE, secondFill, BigDecimal.valueOf(100)));
        when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), eq(102L), any(), eq(1000L))).thenReturn(List.of(
            new ExchangeGateway.TradeSnapshot("BTCUSDT", 1L, 102L, "BUY", BigDecimal.ONE, BigDecimal.valueOf(99),
                BigDecimal.ZERO, BigDecimal.ZERO, firstFill, "USDT", "LONG")));
        var task = new QuantNotification();
        task.setId(47L);
        task.setCreatedAt(java.time.LocalDateTime.now());
        task.setChannel("FACT_PENDING");
        task.setRecipient("OPEN:102");
        task.setStatus("PENDING");
        task.setRetryCount(0);
        task.setNextRetryAt(java.time.LocalDateTime.now());
        task.setContent(org.dromara.quant.util.QuantJsonMapper.writeMap(java.util.Map.of(
            "taskType", "OPEN", "credentialId", "10", "symbol", "BTCUSDT", "direction", "LONG",
            "orderId", "102", "quantity", "1", "price", "99", "leverage", "5", "openRatio", "0.1",
            "reason", "test open")));
        when(mapper.selectList(any())).thenReturn(List.of(task));
        when(mapper.claim(eq(47L), any(), any())).thenReturn(1);
        when(mapper.updateClaimedFactPendingTask(eq(47L), anyString(), eq("SENT"), any(), any(), any(), any())).thenReturn(1);
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(48L);
            return 1;
        });
        when(mapper.claim(eq(48L), any(), any())).thenReturn(1);
        when(jdbc.selectCredentialOwnerId(any())).thenReturn(7L);
        when(jdbc.selectActiveAdminUserIds()).thenReturn(List.of(9L));

        service.retryPendingCloseFacts();

        var rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, atLeastOnce()).insert(rows.capture());
        var systemNotices = rows.getAllValues().stream().filter(row -> "SYSTEM".equals(row.getChannel())).toList();
        var emailNotices = rows.getAllValues().stream().filter(row -> "EMAIL".equals(row.getChannel())).toList();
        assertEquals(1, systemNotices.size());
        assertEquals(1, emailNotices.size());
        assertEquals(systemNotices.getFirst().getEventKey(), emailNotices.getFirst().getEventKey());
        assertTrue(systemNotices.getFirst().getContent().contains("开仓时间: 2026-11-10 10:00:00"));
        verify(mapper).updateClaimedFactPendingTask(eq(47L), anyString(), eq("SENT"), any(), any(), any(), any());
        verify(jdbc).clearNotificationLastError(47L);
    }

    @Test
    void pendingOpenFactRemainsRetryableWhenNotificationOutboxPersistenceFails() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-open-outbox-failure-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        var credentialMapper = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var credentialMapperField = QuantTradeNotificationService.class.getDeclaredField("credentialMapper");
        credentialMapperField.setAccessible(true);
        credentialMapperField.set(service, credentialMapper);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setAccountName("test-account");
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("TESTNET");
        when(credentialMapper.selectById(10L)).thenReturn(credential);
        when(jdbc.selectCredentialOwnerId(10L)).thenReturn(null);
        when(jdbc.selectActiveAdminUserIds()).thenReturn(List.of());

        Instant fillTime = Instant.parse("2026-11-10T02:00:00Z");
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(102L), isNull())).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 102L, "client-open", "BUY", "MARKET", "FILLED",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, fillTime, BigDecimal.valueOf(100)));
        when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), eq(102L), any(), eq(1000L))).thenReturn(List.of(
            new ExchangeGateway.TradeSnapshot("BTCUSDT", 1L, 102L, "BUY", BigDecimal.ONE, BigDecimal.valueOf(100),
                BigDecimal.ZERO, BigDecimal.ZERO, fillTime, "USDT", "LONG")));

        var task = new QuantNotification();
        task.setId(47L);
        task.setCreatedAt(java.time.LocalDateTime.now());
        task.setChannel("FACT_PENDING");
        task.setRecipient("OPEN:102");
        task.setEventKey("open-execution-102");
        task.setStatus("PENDING");
        task.setRetryCount(0);
        task.setNextRetryAt(java.time.LocalDateTime.now());
        task.setContent(org.dromara.quant.util.QuantJsonMapper.writeMap(java.util.Map.ofEntries(
            java.util.Map.entry("taskType", "OPEN"),
            java.util.Map.entry("credentialId", "10"),
            java.util.Map.entry("symbol", "BTCUSDT"),
            java.util.Map.entry("direction", "LONG"),
            java.util.Map.entry("orderId", "102"),
            java.util.Map.entry("quantity", "1"),
            java.util.Map.entry("price", "100"),
            java.util.Map.entry("leverage", "5"),
            java.util.Map.entry("openRatio", "0.1"),
            java.util.Map.entry("eventKey", "open-execution-102"),
            java.util.Map.entry("reason", "test open"))));
        when(mapper.selectList(any())).thenReturn(List.of(task));
        when(mapper.claim(eq(47L), any(), any())).thenReturn(1);
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            QuantNotification notification = invocation.getArgument(0);
            assertEquals("open-execution-102", notification.getEventKey());
            throw new IllegalStateException("notification outbox unavailable");
        });
        when(mapper.updateClaimedFactPendingTask(eq(47L), anyString(), eq("RETRY"), any(), isNull(), any(), any())).thenReturn(1);

        service.retryPendingCloseFacts();

        verify(mapper).updateClaimedFactPendingTask(eq(47L), anyString(), eq("RETRY"), any(), isNull(), any(), any());
        verify(gateway).queryOrder(any(), eq("BTCUSDT"), eq(102L), isNull());
        verify(gateway).queryTradesByOrder(any(), eq("BTCUSDT"), eq(102L), any(), eq(1000L));
    }

    @Test
    void immediateOpenFactDispatchKeepsStableRetryWhenOutboxInsertFails() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-open-immediate-outbox-failure-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, new org.springframework.core.task.SyncTaskExecutor());
        var credentialMapper = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var credentialMapperField = QuantTradeNotificationService.class.getDeclaredField("credentialMapper");
        credentialMapperField.setAccessible(true);
        credentialMapperField.set(service, credentialMapper);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setAccountName("test-account");
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("TESTNET");
        when(credentialMapper.selectById(10L)).thenReturn(credential);
        when(jdbc.selectCredentialOwnerId(10L)).thenReturn(null);
        when(jdbc.selectActiveAdminUserIds()).thenReturn(List.of());

        Instant fillTime = Instant.parse("2026-11-10T02:00:00Z");
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(102L), isNull())).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 102L, "client-open", "BUY", "MARKET", "FILLED",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, fillTime, BigDecimal.valueOf(100)));
        when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), eq(102L), any(), eq(1000L))).thenReturn(List.of(
            new ExchangeGateway.TradeSnapshot("BTCUSDT", 1L, 102L, "BUY", BigDecimal.ONE, BigDecimal.valueOf(100),
                BigDecimal.ZERO, BigDecimal.ZERO, fillTime, "USDT", "LONG")));
        var pendingTask = new java.util.concurrent.atomic.AtomicReference<QuantNotification>();
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            QuantNotification notification = invocation.getArgument(0);
            if ("FACT_PENDING".equals(notification.getChannel())) {
                notification.setId(47L);
                pendingTask.set(notification);
                return 1;
            }
            assertEquals("OPEN:ORDER:102", notification.getEventKey());
            throw new IllegalStateException("notification outbox unavailable");
        });
        when(mapper.selectById(47L)).thenAnswer(invocation -> pendingTask.get());
        when(mapper.claim(eq(47L), anyString(), any())).thenReturn(1);
        when(mapper.updateClaimedFactPendingTask(eq(47L), anyString(), eq("RETRY"), any(), isNull(), any(), any())).thenReturn(1);

        service.notifyOpen(null, credential, "BTCUSDT", "LONG", BigDecimal.ONE, BigDecimal.valueOf(100), 5,
            new BigDecimal("0.1"), Instant.now(), 102L, "test open");

        assertNotNull(pendingTask.get());
        assertEquals("OPEN:ORDER:102", pendingTask.get().getEventKey());
        verify(mapper).updateClaimedFactPendingTask(eq(47L), anyString(), eq("RETRY"), any(), isNull(), any(), any());
    }

    @Test
    void deliveryResultsUseTheSameFencedSqlAsFactCompletionWithoutOpeningADatabaseConnection() throws Exception {
        var cfg = new org.apache.ibatis.session.Configuration();
        String resource = "mapper/quant/QuantNotificationMapper.xml";
        try (var source = org.apache.ibatis.io.Resources.getResourceAsStream(resource)) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(source, cfg, resource, cfg.getSqlFragments()).parse();
        }
        String prefix = QuantNotificationMapper.class.getName() + ".";
        var delivery = cfg.getMappedStatement(prefix + "completeClaimedDelivery").getBoundSql(null);
        var fact = cfg.getMappedStatement(prefix + "updateClaimedFactPendingTask").getBoundSql(null);
        String sql = delivery.getSql().replaceAll("\\s+", " ").trim();
        assertEquals(fact.getSql(), delivery.getSql());
        assertTrue(sql.contains("WHERE id = ? AND owner_token = ? AND status = 'SENDING' AND lease_until >= NOW()"));
        assertTrue(sql.contains("owner_token = NULL, lease_until = NULL"));
    }

    @Test
    void staleSystemWorkerDoesNotPersistOrAlertAfterClaimLost() {
        var mapper = mock(QuantNotificationMapper.class);
        var message = mock(MessageService.class);
        var row = new QuantNotification();
        row.setId(42L); row.setChannel("SYSTEM"); row.setRetryCount(4); row.setRecipient("7");
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            message, mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), mock(TaskExecutor.class));
        when(mapper.selectById(42L)).thenReturn(row);
        when(mapper.claim(eq(42L), anyString(), any())).thenReturn(1);
        doThrow(new IllegalStateException("failed")).when(message).publishMessage(anyList(), any());
        service.retry(42L);
        var token = ArgumentCaptor.forClass(String.class);
        verify(mapper).claim(eq(42L), token.capture(), any());
        verify(mapper).completeClaimedDelivery(eq(42L), eq(token.getValue()), eq("FAILED"), eq(5), isNull(), isNull(), eq("failed"));
        verify(mapper, never()).updateById(any(QuantNotification.class));
        verify(mapper, never()).insert(any(QuantNotification.class));
    }

    @Test
    void acceptedSystemDeliveryWithUnknownDatabaseOutcomeIsNotMarkedAsFailedDelivery() {
        var mapper = mock(QuantNotificationMapper.class);
        var message = mock(MessageService.class);
        var row = new QuantNotification();
        row.setId(42L); row.setChannel("SYSTEM"); row.setRetryCount(0); row.setRecipient("7");
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            message, mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), mock(TaskExecutor.class));
        when(mapper.selectById(42L)).thenReturn(row);
        when(mapper.claim(eq(42L), anyString(), any())).thenReturn(1);
        when(mapper.completeClaimedDelivery(eq(42L), anyString(), eq("SENT"), eq(0), notNull(), isNull(), isNull()))
            .thenThrow(new IllegalStateException("db result unknown"));
        service.retry(42L);
        var token = ArgumentCaptor.forClass(String.class);
        verify(mapper).claim(eq(42L), token.capture(), any());
        verify(mapper).completeClaimedDelivery(eq(42L), eq(token.getValue()), eq("SENT"), eq(0), notNull(), isNull(), isNull());
        verify(mapper, never()).completeClaimedDelivery(anyLong(), anyString(), eq("RETRY"), any(), any(), any(), any());
        verify(message, times(1)).publishMessage(anyList(), any());
    }

    @Test
    void failedSystemMessageIsPersistedForRetryInsteadOfMarkedSent() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-retry-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var messageService = mock(MessageService.class);
        var properties = new QuantProperties();
        var insertedRow = new java.util.concurrent.atomic.AtomicReference<QuantNotification>();
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, properties,
            messageService, jdbc, mock(ExchangeGateway.class), new org.springframework.core.task.SyncTaskExecutor());
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            QuantNotification row = invocation.getArgument(0);
            row.setId(42L);
            insertedRow.set(row);
            return 1;
        });
        when(mapper.selectById(42L)).thenAnswer(invocation -> insertedRow.get());
        when(mapper.claim(eq(42L), any(), any())).thenReturn(1);
        when(mapper.completeClaimedDelivery(anyLong(), anyString(), anyString(), any(), any(), any(), any())).thenReturn(1);
        when(jdbc.selectCredentialOwnerId(any())).thenReturn(7L);
        when(jdbc.selectActiveAdminUserIds()).thenReturn(List.of(9L));
        doThrow(new IllegalStateException("temporary message bus failure"))
            .when(messageService).publishMessage(anyList(), any());

        assertDoesNotThrow(() -> service.notifyClosePaper(null, (QuantCredential) null, "BTCUSDT", "LONG", BigDecimal.ONE, BigDecimal.TEN,
            BigDecimal.valueOf(11), BigDecimal.ONE, "USDT", BigDecimal.valueOf(101), BigDecimal.valueOf(90), BigDecimal.ZERO,
            new BigDecimal("8"), "STOP", "test"));

        var rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(rows.capture());
        assertEquals("SYSTEM", rows.getValue().getChannel());
        assertTrue(rows.getValue().getContent().contains("最大回报率: 8.00%"));
        var owner = ArgumentCaptor.forClass(String.class);
        verify(mapper).claim(eq(42L), owner.capture(), any());
        verify(mapper).completeClaimedDelivery(eq(42L), eq(owner.getValue()), eq("RETRY"), eq(1),
            isNull(), notNull(), eq("temporary message bus failure"));
        verify(mapper, never()).updateById(any(QuantNotification.class));
    }
    @Test
    void deferredCloseNotificationPersistsBeforeAfterCommitDispatch() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(),
                "notification-deferred-close-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var executor = mock(TaskExecutor.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), gateway, executor);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setRunMode("TESTNET");
        var credentialMapper = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        when(credentialMapper.selectById(10L)).thenReturn(credential);
        var credentialMapperField = QuantTradeNotificationService.class.getDeclaredField("credentialMapper");
        credentialMapperField.setAccessible(true);
        credentialMapperField.set(service, credentialMapper);
        when(mapper.selectOne(any())).thenReturn(null);
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(88L);
            return 1;
        });

        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            service.notifyCloseByOrderDeferred(null, 10L, "BTCUSDT", "LONG", BigDecimal.ONE,
                BigDecimal.TEN, 99L, "USDT", null, Instant.parse("2026-12-16T00:00:00Z"),
                null, "STOP", "test close", "dual-close-99");

            verify(mapper).insert(argThat((QuantNotification row) -> "FACT_PENDING".equals(row.getChannel())
                && "dual-close-99".equals(row.getEventKey())));
            verifyNoInteractions(gateway, executor);

            org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()
                .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);

            verify(executor).execute(any(Runnable.class));
            verifyNoInteractions(gateway);

            var alreadySent = new QuantNotification();
            alreadySent.setStatus("SENT");
            when(mapper.selectOne(any())).thenReturn(alreadySent);
            service.notifyCloseByOrderDeferred(null, 10L, "BTCUSDT", "LONG", BigDecimal.ONE,
                BigDecimal.TEN, 99L, "USDT", null, Instant.parse("2026-12-16T00:00:00Z"),
                null, "STOP", "test close", "dual-close-99");

            verify(mapper, times(1)).insert(any(QuantNotification.class));
            assertEquals(1, org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations().size());
            verifyNoMoreInteractions(executor);
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void closeNotificationUsesConfirmedExchangeFillsAndPersistsPostCloseAccountSnapshot() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-fill-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var properties = new QuantProperties();
        properties.getNotification().setDefaultEmails("trades@example.test");
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, properties,
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(42L);
            return 1;
        });
        when(mapper.claim(eq(42L), any(), any())).thenReturn(1);
        when(jdbc.existsVerifiedCloseOrder(any(), any(), any(), any())).thenReturn(1);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setAccountName("test-account");
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("TESTNET");
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(99L), isNull())).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, "client-close", "SELL", "MARKET", "FILLED",
                BigDecimal.ZERO, BigDecimal.valueOf(2), BigDecimal.valueOf(2), Instant.now(), BigDecimal.valueOf(102)));
        when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), eq(99L), any(), eq(1000L))).thenReturn(List.of(
            new ExchangeGateway.TradeSnapshot("BTCUSDT", 1L, 99L, "SELL", BigDecimal.ONE, BigDecimal.valueOf(101),
                new BigDecimal("0.01"), BigDecimal.ONE, Instant.now(), "USDT", "LONG"),
            new ExchangeGateway.TradeSnapshot("BTCUSDT", 2L, 99L, "SELL", BigDecimal.ONE, BigDecimal.valueOf(103),
                new BigDecimal("0.02"), BigDecimal.valueOf(2), Instant.now(), "USDT", "LONG")));
        when(gateway.queryAccountFresh(any())).thenReturn(
            new ExchangeGateway.AccountSnapshot(new BigDecimal("1000"), new BigDecimal("900"), new BigDecimal("1003"), new BigDecimal("3")));
        when(jdbc.updateIncompleteCloseEquity(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(jdbc.existsCompleteCloseEquity(any(), any(), any())).thenReturn(1);

        service.notifyCloseByOrder(null, credential, "BTCUSDT", "LONG", BigDecimal.valueOf(2), BigDecimal.valueOf(100),
            99L, "USDT", new BigDecimal("5.86351456"), null, null, "MANUAL", "test close", "manual-close-99", 10);

        var rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, times(4)).insert(rows.capture());
        var notifications = rows.getAllValues();
        var systemNotice = notifications.stream().filter(row -> "SYSTEM".equals(row.getChannel())).findFirst().orElseThrow();
        var emailNotice = notifications.stream().filter(row -> "EMAIL".equals(row.getChannel())).findFirst().orElseThrow();
        var content = systemNotice.getContent();
        assertEquals("manual-close-99", systemNotice.getEventKey());
        assertEquals(systemNotice.getEventKey(), emailNotice.getEventKey());
        assertEquals(1, notifications.stream().filter(row -> "SYSTEM".equals(row.getChannel())).count());
        assertEquals(1, notifications.stream().filter(row -> "EMAIL".equals(row.getChannel())).count());
        assertTrue(content.contains("平仓数量: 2"));
        var factTask = notifications.stream().filter(row -> "FACT_PENDING".equals(row.getChannel())
            && "99".equals(row.getRecipient())).findFirst().orElseThrow();
        var snapshotTask = notifications.stream().filter(row -> "FACT_PENDING".equals(row.getChannel())
            && "SNAPSHOT:BTCUSDT:99".equals(row.getRecipient())).findFirst().orElseThrow();
        assertEquals("SENT", factTask.getStatus());
        assertEquals("manual-close-99", factTask.getEventKey());
        assertEquals("manual-close-99", notifications.stream().filter(row -> "SYSTEM".equals(row.getChannel())).findFirst().orElseThrow().getEventKey());
        assertEquals("SENT", snapshotTask.getStatus());
        verify(mapper).updateById(argThat((QuantNotification updated) -> "SENT".equals(updated.getStatus()) && "FACT_PENDING".equals(updated.getChannel())));
        verify(jdbc).updateIncompleteCloseEquity(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertTrue(content.contains("实际平仓均价: 102"));
        assertTrue(content.contains("最大回报率: 5.86%"));
        assertTrue(content.contains("平仓成交回报率（未扣手续费）: 15.00%"));
        assertTrue(emailNotice.getContent().contains("平仓成交回报率（未扣手续费）: 15.00%"));
        assertTrue(emailNotice.getContent().matches("(?s).*\\n时间: \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}$"), emailNotice.getContent());
        assertTrue(content.contains("交易所已实现盈亏（未扣手续费）: 3.00 USDT"));
        assertTrue(content.contains("手续费: 0.0300 USDT"));
        assertTrue(content.contains("钱包余额: 1000.00 USDT"));
        verify(gateway, times(1)).queryAccountFresh(any());
        assertTrue(content.contains("账户权益: 1003.00 USDT"));
        assertTrue(content.contains("可用余额: 900.00 USDT"));
    }


    @Test
    void closeNotificationQueriesAccountForEmailWhenAnotherWorkerOwnsSnapshot() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-close-snapshot-owned-elsewhere-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(43L);
            return 1;
        });
        when(mapper.claim(eq(43L), any(), any())).thenReturn(0);
        when(jdbc.existsVerifiedCloseOrder(any(), any(), any(), any())).thenReturn(1);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setAccountName("test-account");
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("TESTNET");
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(99L), isNull())).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, "client-close", "SELL", "MARKET", "FILLED",
                BigDecimal.ZERO, BigDecimal.valueOf(2), BigDecimal.valueOf(2), Instant.now(), BigDecimal.valueOf(102)));
        when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), eq(99L), any(), eq(1000L))).thenReturn(List.of(
            new ExchangeGateway.TradeSnapshot("BTCUSDT", 1L, 99L, "SELL", BigDecimal.ONE, BigDecimal.valueOf(101),
                new BigDecimal("0.01"), BigDecimal.ONE, Instant.now(), "USDT", "LONG"),
            new ExchangeGateway.TradeSnapshot("BTCUSDT", 2L, 99L, "SELL", BigDecimal.ONE, BigDecimal.valueOf(103),
                new BigDecimal("0.02"), BigDecimal.valueOf(2), Instant.now(), "USDT", "LONG")));

        when(gateway.queryAccountFresh(any())).thenReturn(
            new ExchangeGateway.AccountSnapshot(new BigDecimal("1000"), new BigDecimal("900"),
                new BigDecimal("1003"), new BigDecimal("3")));

        service.notifyCloseByOrder(null, credential, "BTCUSDT", "LONG", BigDecimal.valueOf(2), BigDecimal.valueOf(100),
            99L, "USDT", new BigDecimal("5.86351456"), "MANUAL", "test close");

        verify(gateway, times(1)).queryAccountFresh(any());
        verify(jdbc, never()).updateIncompleteCloseEquity(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        var notifications = org.mockito.ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, atLeastOnce()).insert(notifications.capture());
        String content = notifications.getAllValues().stream()
            .filter(row -> "SYSTEM".equals(row.getChannel()))
            .map(QuantNotification::getContent).findFirst().orElseThrow();
        assertTrue(content.contains("钱包余额: 1000.00 USDT"), content);
        assertTrue(content.contains("账户权益: 1003.00 USDT"), content);
        assertTrue(content.contains("可用余额: 900.00 USDT"), content);
    }

    @Test
    void canceledStrategyCloseWithPartialFillUsesConfirmedFillFacts() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-partial-close-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), gateway, mock(TaskExecutor.class));
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(43L);
            return 1;
        });
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setAccountName("test-account");
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("TESTNET");
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(100L), isNull())).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 100L, "client-close", "SELL", "MARKET", "CANCELED",
                BigDecimal.ZERO, BigDecimal.valueOf(2), BigDecimal.ONE, Instant.now(), BigDecimal.valueOf(102)));
        when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), eq(100L), any(), eq(1000L))).thenReturn(List.of(
            new ExchangeGateway.TradeSnapshot("BTCUSDT", 11L, 100L, "SELL", BigDecimal.ONE, BigDecimal.valueOf(102),
                new BigDecimal("0.01"), BigDecimal.ONE, Instant.now(), "USDT", "LONG")));

        service.notifyCloseByOrder(null, credential, "BTCUSDT", "LONG", BigDecimal.valueOf(2), BigDecimal.valueOf(100),
            100L, "USDT", null, null, null, "STOP", "partial close", "STRATEGY:21:CLOSE:attempt-100");

        var rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, times(3)).insert(rows.capture());
        var notifications = rows.getAllValues();
        var systemNotice = notifications.stream().filter(row -> "SYSTEM".equals(row.getChannel())).findFirst().orElseThrow();
        var factTask = notifications.stream().filter(row -> "FACT_PENDING".equals(row.getChannel())
            && "100".equals(row.getRecipient())).findFirst().orElseThrow();
        var snapshotTask = notifications.stream().filter(row -> "FACT_PENDING".equals(row.getChannel())
            && "SNAPSHOT:BTCUSDT:100".equals(row.getRecipient())).findFirst().orElseThrow();
        assertEquals("SENT", factTask.getStatus());
        assertEquals("STRATEGY:21:CLOSE:attempt-100", factTask.getEventKey());
        assertEquals("PENDING", snapshotTask.getStatus());
        assertTrue(systemNotice.getContent().contains("平仓数量: 1"));
        assertTrue(systemNotice.getContent().contains("实际平仓均价: 102"));
    }

    @Test
    void incompleteCloseFactsArePersistedForBackgroundReconciliation() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-fact-pending-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), gateway, mock(TaskExecutor.class));
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(44L);
            return 1;
        });
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("TESTNET");
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(101L), isNull())).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 101L, "client-close", "SELL", "MARKET", "PARTIALLY_FILLED",
                BigDecimal.ZERO, BigDecimal.valueOf(2), BigDecimal.ONE, Instant.now(), BigDecimal.valueOf(102)));

        service.notifyCloseByOrder(null, credential, "BTCUSDT", "LONG", BigDecimal.valueOf(2), BigDecimal.valueOf(100),
            101L, "USDT", "STOP", "pending close");

        var rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(rows.capture());
        assertEquals("FACT_PENDING", rows.getValue().getChannel());
        assertEquals("PENDING", rows.getValue().getStatus());
        assertNotNull(rows.getValue().getNextRetryAt());
        assertTrue(rows.getValue().getContent().contains("\"orderId\":\"101\""));
        assertFalse(rows.getValue().getContent().contains("test-secret"));
        var callOrder = inOrder(mapper, gateway);
        callOrder.verify(mapper).insert(any(QuantNotification.class));
        callOrder.verify(gateway).queryOrder(any(), eq("BTCUSDT"), eq(101L), isNull());
    }


    @Test
    void protectionCloseWithoutJournaledChildOrderIsPersistedForResolution() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-unresolved-child-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), mock(TaskExecutor.class));
        var intentMapper = mock(org.dromara.quant.execution.StrategyOrderIntentMapper.class);
        var intentMapperField = QuantTradeNotificationService.class.getDeclaredField("strategyOrderIntentMapper");
        intentMapperField.setAccessible(true);
        intentMapperField.set(service, intentMapper);
        when(intentMapper.findCloseOrderIdsByCycle(10L, "BTCUSDT", 21L, "cycle-abc", "LONG", "SELL", BigDecimal.ONE))
            .thenReturn(List.of());
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(45L);
            return 1;
        });
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("TESTNET");

        service.notifyCloseByStrategyOrder(null, credential, 21L, "cycle-abc", "BTCUSDT", "LONG",
            BigDecimal.ONE, BigDecimal.valueOf(100), "USDT", null, null, null,
            "EXCHANGE_PROTECTION_OR_EXTERNAL", "protection close", "protection-close-21-cycle-abc");

        var rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(rows.capture());
        assertEquals("FACT_PENDING", rows.getValue().getChannel());
        assertTrue(rows.getValue().getRecipient().contains("STRATEGY:21:cycle-abc"));
        assertTrue(rows.getValue().getContent().contains("\"strategyInstanceId\":\"21\""));
        assertFalse(rows.getValue().getContent().contains("test-secret"));
    }


    @Test
    void closeOrderStreamEventAloneCapturesRestSnapshotWithoutAccountUpdatePairing() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-close-stream-snapshot-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        var exchangeCredential = new ExchangeGateway.Credential("test-key", "test-secret", "HMAC", "LIVE");
        long closeMillis = System.currentTimeMillis();
        long transactionMillis = closeMillis + 1;
        long eventMillis = closeMillis + 2;
        String payload = "{\"e\":\"ORDER_TRADE_UPDATE\",\"E\":" + eventMillis
            + ",\"T\":" + transactionMillis
            + ",\"o\":{\"s\":\"BTCUSDT\",\"i\":99,\"c\":\"close-99\","
            + "\"ps\":\"LONG\",\"S\":\"SELL\",\"x\":\"TRADE\",\"X\":\"FILLED\",\"z\":\"2\",\"T\":" + closeMillis + "}}";
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(901L);
            return 1;
        });
        when(mapper.claim(eq(901L), any(), any())).thenReturn(1);
        when(jdbc.existsVerifiedCloseOrder(any(), any(), any(), any()))
            .thenReturn(1, 0, 1);
        when(jdbc.updateIncompleteCloseEquity(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(jdbc.existsCompleteCloseEquity(any(), any(), any())).thenReturn(0, 1);
        when(gateway.queryAccountFresh(exchangeCredential)).thenReturn(
            new ExchangeGateway.AccountSnapshot(new BigDecimal("1000"), new BigDecimal("900"),
                new BigDecimal("1003"), new BigDecimal("3")));

        service.captureCloseSnapshotFromUserDataEvent(10L, exchangeCredential,
            new ExchangeGateway.UserDataEvent("ORDER_TRADE_UPDATE", Instant.ofEpochMilli(eventMillis), payload));

        verify(gateway, timeout(3000)).queryAccountFresh(exchangeCredential);
        verify(jdbc, timeout(3000)).updateIncompleteCloseEquity(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        var taskUpdate = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, timeout(3000)).updateClaimedFactPendingTask(eq(901L), anyString(), eq("SENT"), any(), any(), any(), any());
    }

    @Test
    void sameTransactionCloseOrdersCreateIndependentDurableSnapshotTasks() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-close-batch-snapshot-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        var exchangeCredential = new ExchangeGateway.Credential("test-key", "test-secret", "HMAC", "LIVE");
        long transactionMillis = System.currentTimeMillis();
        java.util.concurrent.atomic.AtomicLong ids = new java.util.concurrent.atomic.AtomicLong(910L);
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(ids.getAndIncrement());
            return 1;
        });
        when(mapper.claim(anyLong(), any(), any())).thenReturn(1);
        when(jdbc.existsVerifiedCloseOrder(any(), any(), any(), any())).thenReturn(0);

        for (String[] order : List.<String[]>of(
            new String[]{"BTCUSDT", "99", "close-btc"},
            new String[]{"ETHUSDT", "100", "close-eth"})) {
            String payload = "{\"e\":\"ORDER_TRADE_UPDATE\",\"E\":" + (transactionMillis + 2)
                + ",\"T\":" + transactionMillis + ",\"o\":{\"s\":\"" + order[0]
                + "\",\"i\":" + order[1] + ",\"c\":\"" + order[2]
                + "\",\"x\":\"TRADE\",\"X\":\"FILLED\",\"z\":\"1\",\"T\":"
                + transactionMillis + "}}";
            service.captureCloseSnapshotFromUserDataEvent(10L, exchangeCredential,
                new ExchangeGateway.UserDataEvent("ORDER_TRADE_UPDATE", Instant.ofEpochMilli(transactionMillis + 2), payload));
        }

        var inserted = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, timeout(3000).times(2)).insert(inserted.capture());
        assertEquals(2, inserted.getAllValues().stream()
            .filter(task -> task.getRecipient().startsWith("SNAPSHOT:")).count());
        verify(gateway, never()).queryAccountFresh(any());
        verify(jdbc, never()).updateIncompleteCloseEquity(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void partialRestAccountSnapshotIsPersistedAndRetriedUntilComplete() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-partial-close-snapshot-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        var exchangeCredential = new ExchangeGateway.Credential("test-key", "test-secret", "HMAC", "LIVE");
        long closeMillis = System.currentTimeMillis();
        long transactionMillis = closeMillis + 1;
        String payload = "{\"e\":\"ORDER_TRADE_UPDATE\",\"E\":" + (closeMillis + 2)
            + ",\"T\":" + transactionMillis
            + ",\"o\":{\"s\":\"BTCUSDT\",\"i\":99,\"c\":\"close-99\","
            + "\"x\":\"TRADE\",\"X\":\"FILLED\",\"z\":\"2\",\"T\":" + closeMillis + "}}";
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(920L);
            return 1;
        });
        when(mapper.claim(eq(920L), any(), any())).thenReturn(1);
        when(jdbc.existsVerifiedCloseOrder(any(), any(), any(), any()))
            .thenReturn(1, 0, 0);
        when(jdbc.clearNotificationLastError(any())).thenReturn(0);
        when(gateway.queryAccountFresh(exchangeCredential)).thenReturn(
            new ExchangeGateway.AccountSnapshot(new BigDecimal("900"), new BigDecimal("900"), null, new BigDecimal("3")));

        service.captureCloseSnapshotFromUserDataEvent(10L, exchangeCredential,
            new ExchangeGateway.UserDataEvent("ORDER_TRADE_UPDATE", Instant.ofEpochMilli(closeMillis + 2), payload));

        verify(gateway, timeout(3000)).queryAccountFresh(exchangeCredential);
        verify(jdbc, timeout(3000)).insertCloseEquityIfAbsent(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        var taskUpdate = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, timeout(3000)).updateClaimedFactPendingTask(eq(920L), anyString(), eq("RETRY"), any(), any(), any(), any());
    }

    @Test
    void exchangeVerifiedHedgeCloseCanCaptureSnapshotBeforeLocalFillProjection() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-exchange-verified-close-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        var exchangeCredential = new ExchangeGateway.Credential("test-key", "test-secret", "HMAC", "LIVE");
        long closeMillis = System.currentTimeMillis();
        String payload = "{\"e\":\"ORDER_TRADE_UPDATE\",\"E\":" + (closeMillis + 2)
            + ",\"T\":" + (closeMillis + 1)
            + ",\"o\":{\"s\":\"BTCUSDT\",\"i\":99,\"c\":\"close-99\","
            + "\"x\":\"TRADE\",\"X\":\"FILLED\",\"z\":\"2\",\"T\":" + closeMillis + "}}";
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(931L);
            return 1;
        });
        when(mapper.claim(eq(931L), any(), any())).thenReturn(1);
        when(jdbc.existsVerifiedCloseOrder(any(), any(), any(), any()))
            .thenReturn(0, 0, 1);
        when(jdbc.updateIncompleteCloseEquity(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(jdbc.existsCompleteCloseEquity(any(), any(), any())).thenReturn(0, 1);
        when(gateway.queryOrder(exchangeCredential, "BTCUSDT", 99L, null)).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, "close-99", "SELL", "MARKET", "FILLED",
                BigDecimal.ZERO, BigDecimal.valueOf(2), BigDecimal.valueOf(2), Instant.ofEpochMilli(closeMillis),
                BigDecimal.valueOf(101), "LONG", false, Instant.ofEpochMilli(closeMillis - 1000), false));
        when(gateway.queryAccountFresh(exchangeCredential)).thenReturn(
            new ExchangeGateway.AccountSnapshot(new BigDecimal("1000"), new BigDecimal("900"),
                new BigDecimal("1003"), new BigDecimal("3")));

        service.captureCloseSnapshotFromUserDataEvent(10L, exchangeCredential,
            new ExchangeGateway.UserDataEvent("ORDER_TRADE_UPDATE", Instant.ofEpochMilli(closeMillis + 2), payload));

        verify(gateway, timeout(3000)).queryOrder(exchangeCredential, "BTCUSDT", 99L, null);
        verify(gateway, timeout(3000)).queryAccountFresh(exchangeCredential);
        verify(jdbc, timeout(3000)).updateIncompleteCloseEquity(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        var taskUpdate = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, timeout(3000)).updateClaimedFactPendingTask(eq(931L), anyString(), eq("SENT"), any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"LONG, BUY", "SHORT, SELL"})
    void hedgeOpeningEventDoesNotEnqueueCloseSnapshot(String positionSide, String side) {
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        var credential = new ExchangeGateway.Credential("test-key", "test-secret", "HMAC", "TESTNET");
        var now = Instant.now();
        String payload = """
            {"o":{"s":"BTCUSDT","i":99,"c":"open-99","X":"FILLED","z":"2","T":%d,"ps":"%s","S":"%s"}}
            """.formatted(now.toEpochMilli(), positionSide, side);

        service.captureCloseSnapshotFromUserDataEvent(10L, credential,
            new ExchangeGateway.UserDataEvent("ORDER_TRADE_UPDATE", now, payload));

        verifyNoInteractions(mapper, gateway, jdbc);
    }

    @Test
    void exchangeVerifiedOpeningOrderCannotCaptureCloseSnapshot() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-exchange-opening-order-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        var exchangeCredential = new ExchangeGateway.Credential("test-key", "test-secret", "HMAC", "LIVE");
        long closeMillis = System.currentTimeMillis();
        String payload = "{\"e\":\"ORDER_TRADE_UPDATE\",\"E\":" + (closeMillis + 2)
            + ",\"T\":" + (closeMillis + 1)
            + ",\"o\":{\"s\":\"BTCUSDT\",\"i\":99,\"c\":\"open-99\","
            + "\"x\":\"TRADE\",\"X\":\"FILLED\",\"z\":\"2\",\"T\":" + closeMillis + "}}";
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(932L);
            return 1;
        });
        when(mapper.claim(eq(932L), any(), any())).thenReturn(1);
        when(jdbc.existsVerifiedCloseOrder(any(), any(), any(), any())).thenReturn(0);
        when(gateway.queryOrder(exchangeCredential, "BTCUSDT", 99L, null)).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, "open-99", "BUY", "MARKET", "FILLED",
                BigDecimal.ZERO, BigDecimal.valueOf(2), BigDecimal.valueOf(2), Instant.ofEpochMilli(closeMillis),
                BigDecimal.valueOf(101), "LONG", false, Instant.ofEpochMilli(closeMillis - 1000), false));

        service.captureCloseSnapshotFromUserDataEvent(10L, exchangeCredential,
            new ExchangeGateway.UserDataEvent("ORDER_TRADE_UPDATE", Instant.ofEpochMilli(closeMillis + 2), payload));

        verify(gateway, timeout(3000)).queryOrder(exchangeCredential, "BTCUSDT", 99L, null);
        verify(gateway, never()).queryAccountFresh(any());
        verify(jdbc, never()).updateIncompleteCloseEquity(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        var taskUpdate = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, timeout(3000)).updateClaimedFactPendingTask(eq(932L), anyString(), eq("RETRY"), any(), any(), any(), any());
    }

    @Test
    void unverifiedOrderDoesNotWriteAccountSnapshotButKeepsDurableRetry() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-unverified-close-snapshot-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        var exchangeCredential = new ExchangeGateway.Credential("test-key", "test-secret", "HMAC", "LIVE");
        long closeMillis = System.currentTimeMillis();
        String payload = "{\"e\":\"ORDER_TRADE_UPDATE\",\"E\":" + (closeMillis + 2)
            + ",\"T\":" + (closeMillis + 1)
            + ",\"o\":{\"s\":\"BTCUSDT\",\"i\":99,\"c\":\"unknown-order\","
            + "\"x\":\"TRADE\",\"X\":\"FILLED\",\"z\":\"2\",\"T\":" + closeMillis + "}}";
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(930L);
            return 1;
        });
        when(mapper.claim(eq(930L), any(), any())).thenReturn(1);
        when(jdbc.existsVerifiedCloseOrder(any(), any(), any(), any())).thenReturn(0);

        service.captureCloseSnapshotFromUserDataEvent(10L, exchangeCredential,
            new ExchangeGateway.UserDataEvent("ORDER_TRADE_UPDATE", Instant.ofEpochMilli(closeMillis + 2), payload));

        var taskUpdate = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, timeout(3000)).updateClaimedFactPendingTask(eq(930L), anyString(), eq("RETRY"), any(), any(), any(), any());
        verify(gateway, never()).queryAccountFresh(any());
        verify(jdbc, never()).updateIncompleteCloseEquity(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void persistedCloseSnapshotRetriesAfterRestartWithoutAccountUpdateMetadata() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-close-snapshot-restart-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var credentials = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        var field = QuantTradeNotificationService.class.getDeclaredField("credentialMapper");
        field.setAccessible(true);
        field.set(service, credentials);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("LIVE");
        when(credentials.selectById(10L)).thenReturn(credential);

        Instant closeTime = Instant.now();
        var taskData = new java.util.LinkedHashMap<String, Object>();
        taskData.put("taskType", "SNAPSHOT");
        taskData.put("credentialId", "10");
        taskData.put("symbol", "BTCUSDT");
        taskData.put("orderId", "99");
        taskData.put("clientOrderId", "close-99");
        taskData.put("closeTime", closeTime.toString());
        taskData.put("orderTransactionTime", null);
        taskData.put("accountUpdateTransactionTime", null);
        taskData.put("exchangeEventTime", null);
        taskData.put("streamReceivedAt", null);
        var task = new QuantNotification();
        task.setId(940L);
        task.setCredentialId(10L);
        task.setChannel("FACT_PENDING");
        task.setRecipient("SNAPSHOT:BTCUSDT:99");
        task.setContent(org.dromara.quant.util.QuantJsonMapper.writeMap(taskData));
        task.setStatus("RETRY");
        task.setRetryCount(1);
        task.setCreatedAt(java.time.LocalDateTime.now().minusSeconds(1));
        task.setNextRetryAt(java.time.LocalDateTime.now().minusSeconds(1));
        when(mapper.selectList(any())).thenReturn(List.of(task));
        when(mapper.claim(eq(940L), any(), any())).thenReturn(1);
        when(jdbc.existsVerifiedCloseOrder(any(), any(), any(), any()))
            .thenReturn(1, 0, 1);
        when(jdbc.updateIncompleteCloseEquity(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(jdbc.existsCompleteCloseEquity(any(), any(), any())).thenReturn(0, 1);
        when(mapper.updateClaimedFactPendingTask(any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(gateway.queryAccountFresh(any())).thenReturn(
            new ExchangeGateway.AccountSnapshot(new BigDecimal("1000"), new BigDecimal("900"),
                new BigDecimal("1003"), new BigDecimal("3")));

        service.retryPendingCloseFacts();

        verify(gateway).queryAccountFresh(any());
        verify(jdbc).updateIncompleteCloseEquity(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals("SENT", task.getStatus());
        assertNull(task.getNextRetryAt());
        verify(mapper).updateClaimedFactPendingTask(eq(940L), anyString(), eq("SENT"), eq(1),
            any(), isNull(), isNull());
        verify(mapper, never()).updateById(task);
    }

    @Test
    void strategyCloseResolverUsesExactCycleIntentInsteadOfMatchingQuantityAcrossTheInstance() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-cycle-close-resolver-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), gateway, mock(TaskExecutor.class));
        var intentMapper = mock(org.dromara.quant.execution.StrategyOrderIntentMapper.class);
        var intentMapperField = QuantTradeNotificationService.class.getDeclaredField("strategyOrderIntentMapper");
        intentMapperField.setAccessible(true);
        intentMapperField.set(service, intentMapper);
        when(intentMapper.findCloseOrderIdsByCycle(10L, "BTCUSDT", 21L, "cycle-abc", "LONG", "SELL", BigDecimal.ONE))
            .thenReturn(List.of(99L));
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(46L);
            return 1;
        });
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("LIVE");
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(99L), isNull())).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, "client-close", "SELL", "MARKET", "PARTIALLY_FILLED",
                BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.5"), Instant.now(), BigDecimal.valueOf(100)));

        service.notifyCloseByStrategyOrder(null, credential, 21L, "cycle-abc", "BTCUSDT", "LONG",
            BigDecimal.ONE, BigDecimal.valueOf(100), "USDT", null, "MANUAL", "cycle-keyed close");

        var rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(rows.capture());
        assertEquals("99", rows.getValue().getRecipient());
        assertTrue(rows.getValue().getContent().contains("\"orderId\":\"99\""));
        verify(intentMapper).findCloseOrderIdsByCycle(10L, "BTCUSDT", 21L, "cycle-abc", "LONG", "SELL", BigDecimal.ONE);
    }

    @Test
    void verifiedProtectionChildOrdersShareOneLogicalCloseFactAndNotificationKey() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(),
                "notification-protection-child-close-facts-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), gateway, mock(TaskExecutor.class));
        var nextId = new java.util.concurrent.atomic.AtomicLong(100L);
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(nextId.getAndIncrement());
            return 1;
        });

        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("LIVE");

        service.notifyCloseByProtectionOrders(null, credential, 21L, "cycle-abc", "BTCUSDT", "LONG",
            BigDecimal.ONE, BigDecimal.valueOf(100), List.of(91L, 92L), "USDT", null,
            Instant.parse("2026-12-07T01:00:00Z"), null, "EXCHANGE_PROTECTION", "two verified protection fills",
            "POSITION:10:51:0");

        var rows = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper, times(1)).insert(rows.capture());
        assertEquals("PROTECTION:21:cycle-abc:POSITION:10:51:0", rows.getValue().getRecipient());
        assertEquals("POSITION:10:51:0", rows.getValue().getEventKey());
        assertEquals("FACT_PENDING", rows.getValue().getChannel());
        assertTrue(rows.getValue().getContent().contains("\"taskType\":\"PROTECTION_ORDERS\""));
        assertTrue(rows.getValue().getContent().contains("\"orderIds\":[\"91\",\"92\"]"));
        // 此测试验证逻辑平仓任务持久化全部子订单；成交核验由独立聚合测试覆盖。
    }

    @Test
    void multipleProtectionOrdersAggregatePerLogicalCloseAndDistinctClosesEachNotifyOnce() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(),
                "notification-protection-child-aggregate-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var properties = new org.dromara.quant.config.QuantProperties();
        properties.getNotification().setDefaultEmails("trades@example.test");
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        when(jdbc.selectCloseOpeningLeverage(10L, "BTCUSDT", "LONG", List.of(91L, 92L), 2)).thenReturn(10);
        when(jdbc.selectCloseOpeningLeverage(10L, "BTCUSDT", "LONG", List.of(93L, 94L), 2))
            .thenThrow(new IllegalStateException("optional historical leverage unavailable"));
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, properties,
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        var inserted = new java.util.ArrayList<QuantNotification>();
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            var row = (QuantNotification) invocation.getArgument(0);
            row.setId((long) inserted.size() + 1);
            inserted.add(row);
            return 1;
        });
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setAccountName("test");
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("LIVE");
        var closeTime = Instant.parse("2026-12-07T01:00:00Z");
        when(gateway.queryOrder(any(), eq("BTCUSDT"), anyLong(), isNull())).thenAnswer(invocation -> {
            Long orderId = invocation.getArgument(2);
            return new ExchangeGateway.OrderSnapshot("BTCUSDT", orderId, "client-" + orderId, "SELL",
                "STOP_MARKET", "FILLED", BigDecimal.ZERO, new BigDecimal("0.5"), new BigDecimal("0.5"),
                closeTime, new BigDecimal("100"));
        });
        when(gateway.queryTradesByOrder(any(), eq("BTCUSDT"), anyLong(), any(), eq(1000L))).thenAnswer(invocation -> {
            Long orderId = invocation.getArgument(2);
            return List.of(new ExchangeGateway.TradeSnapshot("BTCUSDT", orderId, orderId, "SELL",
                new BigDecimal("0.5"), new BigDecimal(orderId == 91L ? "100" : "102"),
                new BigDecimal("0.01"), new BigDecimal("1"), closeTime, "USDT"));
        });

        service.notifyCloseByProtectionOrders(null, credential, 21L, "cycle-abc", "BTCUSDT", "LONG",
            BigDecimal.ONE, BigDecimal.valueOf(100), List.of(91L, 92L), "USDT", null,
            Instant.parse("2026-12-07T00:00:00Z"), null, "EXCHANGE_PROTECTION", "two child orders",
            "POSITION:10:51:close-2");
        service.notifyCloseByProtectionOrders(null, credential, 21L, "cycle-abc", "BTCUSDT", "LONG",
            BigDecimal.ONE, BigDecimal.valueOf(100), List.of(93L, 94L), "USDT", null,
            Instant.parse("2026-12-07T00:00:00Z"), null, "EXCHANGE_PROTECTION", "separate logical close",
            "POSITION:10:51:close-3");

        var system = inserted.stream().filter(row -> "SYSTEM".equals(row.getChannel())).toList();
        var email = inserted.stream().filter(row -> "EMAIL".equals(row.getChannel())).toList();
        assertEquals(2, system.size());
        assertEquals(2, email.size());
        assertEquals(2L, system.stream().map(QuantNotification::getEventKey).distinct().count());
        assertEquals(2L, email.stream().map(QuantNotification::getEventKey).distinct().count());
        for (var notification : system) {
            assertEquals(1L, email.stream().filter(row -> row.getEventKey().equals(notification.getEventKey())).count());
        }
        assertTrue(system.stream().anyMatch(row -> "POSITION:10:51:close-2".equals(row.getEventKey())));
        assertTrue(system.stream().anyMatch(row -> "POSITION:10:51:close-3".equals(row.getEventKey())));
        assertTrue(system.getFirst().getContent().contains("平仓订单: 91, 92"));
        assertTrue(system.getFirst().getContent().contains("平仓数量: 1"));
        assertTrue(system.getFirst().getContent().contains("实际平仓均价: 101"));
        assertTrue(system.getFirst().getContent().contains("交易所已实现盈亏（未扣手续费）: 2.00 USDT"));
        assertTrue(email.getFirst().getContent().contains("平仓成交回报率（未扣手续费）: 20.00%"));
        assertTrue(email.getLast().getContent().contains("平仓成交回报率（未扣手续费）: 待核实"));
        email.forEach(row -> assertTrue(row.getContent().matches("(?s).*\\n时间: \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}$"), row.getContent()));
        assertEquals(2L, inserted.stream().filter(row -> "FACT_PENDING".equals(row.getChannel())).count());
    }

    @Test
    void singleProtectionChildCloseUsesLogicalCloseEventKey() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(),
                "notification-single-protection-child-close-fact-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), gateway, mock(TaskExecutor.class));
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(110L);
            return 1;
        });

        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("LIVE");

        service.notifyCloseByProtectionOrders(null, credential, 21L, "cycle-abc", "BTCUSDT", "LONG",
            BigDecimal.ONE, BigDecimal.valueOf(100), List.of(91L), "USDT", null,
            Instant.parse("2026-12-07T01:00:00Z"), null, "EXCHANGE_PROTECTION", "one verified protection fill",
            "POSITION:10:51:0");

        var row = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(row.capture());
        assertEquals("PROTECTION:21:cycle-abc:POSITION:10:51:0", row.getValue().getRecipient());
        assertEquals("POSITION:10:51:0", row.getValue().getEventKey());
        assertEquals("FACT_PENDING", row.getValue().getChannel());
        assertTrue(row.getValue().getContent().contains("\"orderIds\":[\"91\"]"));
        verify(gateway).queryOrder(any(), eq("BTCUSDT"), eq(91L), isNull());
    }

    @Test
    void manualOrderTradeSyncSuccessQueuesOnlyTerminalSystemMessageWithResultCounts() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-manual-sync-success-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var executor = mock(TaskExecutor.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), executor);
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(701L);
            return 1;
        });
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setRunMode("LIVE");

        service.notifyOrderTradeSyncResult(credential, null, 3, 27, 24, org.dromara.quant.reconcile.TradingReconciliationService.ManualTradingHistoryRange.THREE_DAYS);

        var notification = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(notification.capture());
        assertEquals("SYSTEM", notification.getValue().getChannel());
        assertEquals("TERMINAL", notification.getValue().getRecipient());
        assertEquals("PENDING", notification.getValue().getStatus());
        assertEquals("订单与成交同步成功", notification.getValue().getSubject());
        assertTrue(notification.getValue().getContent().contains("涉及交易对：3 个"));
        assertTrue(notification.getValue().getContent().contains("处理订单数：27 笔"));
        assertTrue(notification.getValue().getContent().contains("完整且已核实的成交数：24 笔"));
        verify(executor).execute(any(Runnable.class));
        verify(mapper, times(1)).insert(any(QuantNotification.class));
    }

    @Test
    void manualOrderTradeSyncFailureQueuesSystemMessage() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-manual-sync-failure-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), mock(TaskExecutor.class));
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(702L);
            return 1;
        });
        var credential = new QuantCredential();
        credential.setId(10L);
        var failure = new IllegalStateException("JCTUSDT 历史成交同步失败");

        assertDoesNotThrow(() -> service.notifyOrderTradeSyncFailure(credential, null, org.dromara.quant.reconcile.TradingReconciliationService.ManualTradingHistoryRange.THREE_DAYS, failure));

        var notification = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(notification.capture());
        assertEquals("SYSTEM", notification.getValue().getChannel());
        assertEquals("TERMINAL", notification.getValue().getRecipient());
        assertEquals("订单与成交同步未完成", notification.getValue().getSubject());
        assertTrue(notification.getValue().getContent().contains("JCTUSDT 历史成交同步失败"));
        assertTrue(notification.getValue().getContent().contains("失败前已完成的交易对数据可能已经保存"));
    }

    @Test
    void manualOrderTradeSyncNotificationPersistenceFailureDoesNotPropagate() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-manual-sync-persist-failure-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var executor = mock(TaskExecutor.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), executor);
        when(mapper.insert(any(QuantNotification.class))).thenThrow(new IllegalStateException("database unavailable"));
        var credential = new QuantCredential();
        credential.setId(10L);

        assertDoesNotThrow(() -> service.notifyOrderTradeSyncResult(credential, null, 1, 5, 4, org.dromara.quant.reconcile.TradingReconciliationService.ManualTradingHistoryRange.THREE_DAYS));

        verify(mapper).insert(any(QuantNotification.class));
        verifyNoInteractions(executor);
    }


    @Test
    void recentClosedCycleWithoutSnapshotCreatesImmediateRecoveryTask() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-recent-snapshot-recovery-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var credentials = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        var credentialMapperField = QuantTradeNotificationService.class.getDeclaredField("credentialMapper");
        credentialMapperField.setAccessible(true);
        credentialMapperField.set(service, credentials);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("TESTNET");
        when(credentials.selectById(10L)).thenReturn(credential);

        String closeTime = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(1)
            .format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        when(jdbc.selectRecentCloseSnapshotCandidates(any())).thenReturn(List.of(java.util.Map.of(
            "credential_id", 10L, "symbol", "ETHUSDT", "exchange_order_id", 999L, "close_time_utc", closeTime)));
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            ((QuantNotification) invocation.getArgument(0)).setId(950L);
            return 1;
        });
        when(mapper.claim(eq(950L), any(), any())).thenReturn(1);
        when(jdbc.existsVerifiedCloseOrder(any(), any(), any(), any())).thenReturn(1);
        when(jdbc.clearNotificationLastError(any())).thenReturn(1);
        when(gateway.queryAccountFresh(any())).thenReturn(
            new ExchangeGateway.AccountSnapshot(new BigDecimal("1000"), new BigDecimal("900"),
                new BigDecimal("1003"), new BigDecimal("3")));

        service.recoverRecentCloseSnapshots(10L, new ExchangeGateway.Credential("test-key", "test-secret", "HMAC", "TESTNET"));

        verify(gateway, timeout(3000)).queryAccountFresh(any());
        var task = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(task.capture());
        assertEquals("FACT_PENDING", task.getValue().getChannel());
        assertEquals("SNAPSHOT:ETHUSDT:999", task.getValue().getRecipient());
        verify(jdbc).updateIncompleteCloseEquity(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }


    @Test
    void independentSnapshotRecoveryScansTestnetCredentialsWithoutUserStreams() throws Exception {
        var notificationMapper = mock(QuantNotificationMapper.class);
        var queryMapper = mock(QuantTradeNotificationQueryMapper.class);
        var credentialMapper = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), notificationMapper,
            new QuantProperties(), mock(MessageService.class), queryMapper, mock(ExchangeGateway.class), mock(TaskExecutor.class));
        var field = QuantTradeNotificationService.class.getDeclaredField("credentialMapper");
        field.setAccessible(true);
        field.set(service, credentialMapper);

        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode("TESTNET");
        when(queryMapper.selectRecentCloseSnapshotCredentialIds()).thenReturn(List.of(10L));
        when(credentialMapper.selectById(10L)).thenReturn(credential);
        when(queryMapper.selectRecentCloseSnapshotCandidates(10L)).thenReturn(List.of());

        service.recoverRecentCloseSnapshotsWithoutUserStream();

        verify(credentialMapper).selectById(10L);
        verify(queryMapper).selectRecentCloseSnapshotCandidates(10L);
    }

    @Test
    void recentCloseSnapshotRecoveryReactivatesFailedTaskWhenSnapshotIsMissing() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "notification-failed-snapshot-recovery-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var jdbc = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), jdbc, gateway, mock(TaskExecutor.class));
        var failedTask = new QuantNotification();
        failedTask.setId(951L);
        failedTask.setCredentialId(10L);
        failedTask.setChannel("FACT_PENDING");
        failedTask.setRecipient("SNAPSHOT:BTCUSDT:100");
        failedTask.setStatus("FAILED");
        var retryTask = new QuantNotification();
        retryTask.setId(951L);
        retryTask.setCredentialId(10L);
        retryTask.setChannel("FACT_PENDING");
        retryTask.setRecipient("SNAPSHOT:BTCUSDT:100");
        retryTask.setStatus("RETRY");
        var closeTime = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(1)
            .format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        when(jdbc.selectRecentCloseSnapshotCandidates(10L)).thenReturn(List.of(java.util.Map.of(
            "credential_id", 10L, "symbol", "BTCUSDT", "exchange_order_id", 100L, "close_time_utc", closeTime)));
        when(mapper.selectOne(any())).thenReturn(failedTask);
        when(jdbc.reactivateIncompleteCloseSnapshotTask(10L, "BTCUSDT", 100L)).thenReturn(1);
        when(mapper.selectById(951L)).thenReturn(retryTask);
        when(mapper.claim(eq(951L), any(), any())).thenReturn(1);
        when(jdbc.existsVerifiedCloseOrder(any(), any(), any(), any())).thenReturn(1);
        when(gateway.queryAccountFresh(any())).thenReturn(
            new ExchangeGateway.AccountSnapshot(new BigDecimal("1000"), new BigDecimal("900"),
                new BigDecimal("1003"), new BigDecimal("3")));

        service.recoverRecentCloseSnapshots(10L,
            new ExchangeGateway.Credential("test-key", "test-secret", "HMAC", "TESTNET"));

        verify(jdbc).reactivateIncompleteCloseSnapshotTask(10L, "BTCUSDT", 100L);
        verify(gateway, timeout(3000)).queryAccountFresh(any());
        verify(mapper, never()).insert(any(QuantNotification.class));
    }
    @Test
    void positionReconciliationNotificationPersistsFactWithoutEstimatedCloseValues() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(),
                "notification-position-reconciliation-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), mock(TaskExecutor.class));
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setAccountName("test-account");
        credential.setRunMode("LIVE");
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            QuantNotification row = invocation.getArgument(0);
            row.setId(100L);
            return 1;
        });

        service.notifyPositionReconciliation(null, credential, 20L, 30L, "cycle-1", "BTCUSDT", "LONG",
            new BigDecimal("2"), new BigDecimal("0.5"), new BigDecimal("1.5"), new BigDecimal("100"),
            "USDT", null, Instant.parse("2026-12-05T00:00:00Z"), "POSITION_RECONCILIATION:10:30:1.5",
            "交易所快照确认部分减仓");

        var row = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(row.capture());
        assertEquals("FACT_PENDING", row.getValue().getChannel());
        assertEquals("POSITION_RECONCILIATION:10:30:1.5", row.getValue().getEventKey());
        assertTrue(row.getValue().getRecipient().startsWith("POSITION_FACT:"));
        var data = org.dromara.quant.util.QuantJsonMapper.readMap(row.getValue().getContent());
        assertEquals("POSITION_RECONCILIATION", data.get("taskType"));
        assertEquals("0.5", data.get("closedQuantity"));
        assertEquals("1.5", data.get("remainingQuantity"));
        assertEquals("100", data.get("entryPrice"));
        verify(mapper, never()).insert(argThat((QuantNotification notification) -> "SYSTEM".equals(notification.getChannel())));
    }

    @Test
    void positionReconciliationNotificationReusesPendingFactOnReplay() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(),
                "notification-position-reconciliation-idempotency-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), mock(TaskExecutor.class));
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setRunMode("LIVE");
        var persisted = new java.util.concurrent.atomic.AtomicReference<QuantNotification>();
        when(mapper.selectOne(any())).thenAnswer(invocation -> persisted.get());
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            QuantNotification row = invocation.getArgument(0);
            row.setId(101L);
            persisted.set(row);
            return 1;
        });

        for (int i = 0; i < 2; i++) {
            service.notifyPositionReconciliation(null, credential, 20L, 30L, "cycle-1", "BTCUSDT", "LONG",
                new BigDecimal("2"), new BigDecimal("0.5"), new BigDecimal("1.5"), new BigDecimal("100"),
                "USDT", null, null, "POSITION_RECONCILIATION:10:30:1.5", "交易所快照确认部分减仓");
        }

        verify(mapper, times(1)).insert(any(QuantNotification.class));
    }

    @Test
    void positionReconciliationFactRetryPersistsOutboxAfterRestart() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(),
                "notification-position-reconciliation-retry-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var riskMapper = mock(QuantRiskConfigMapper.class);
        var queryMapper = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(riskMapper, mapper, new QuantProperties(),
            mock(MessageService.class), queryMapper, mock(ExchangeGateway.class), mock(TaskExecutor.class));
        var credentialMapper = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var credentialMapperField = QuantTradeNotificationService.class.getDeclaredField("credentialMapper");
        credentialMapperField.setAccessible(true);
        credentialMapperField.set(service, credentialMapper);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setAccountName("test-account");
        credential.setRunMode("LIVE");
        when(credentialMapper.selectById(10L)).thenReturn(credential);

        var task = new QuantNotification();
        task.setId(71L);
        task.setCreatedAt(java.time.LocalDateTime.now().minusDays(6));
        task.setChannel("FACT_PENDING");
        task.setRecipient("POSITION_FACT:POSITION_RECONCILIATION:10:30:1.5");
        task.setEventKey("POSITION_RECONCILIATION:10:30:1.5");
        task.setStatus("PENDING");
        task.setRetryCount(0);
        task.setNextRetryAt(java.time.LocalDateTime.now());
        task.setContent(org.dromara.quant.util.QuantJsonMapper.writeMap(java.util.Map.ofEntries(
            java.util.Map.entry("taskType", "POSITION_RECONCILIATION"),
            java.util.Map.entry("credentialId", "10"),
            java.util.Map.entry("strategyName", "test-strategy"),
            java.util.Map.entry("strategyInstanceId", "20"),
            java.util.Map.entry("positionId", "30"),
            java.util.Map.entry("positionCycleKey", "cycle-1"),
            java.util.Map.entry("runMode", "LIVE"),
            java.util.Map.entry("symbol", "BTCUSDT"),
            java.util.Map.entry("direction", "LONG"),
            java.util.Map.entry("requestedQuantity", "2"),
            java.util.Map.entry("closedQuantity", "0.5"),
            java.util.Map.entry("remainingQuantity", "1.5"),
            java.util.Map.entry("entryPrice", "100"),
            java.util.Map.entry("quoteAsset", "USDT"),
            java.util.Map.entry("eventKey", "POSITION_RECONCILIATION:10:30:1.5"),
            java.util.Map.entry("reason", "交易所快照确认部分减仓"))));
        when(mapper.selectList(any())).thenReturn(List.of(task));
        when(mapper.claim(eq(71L), anyString(), any())).thenReturn(1);
        when(mapper.insert(any(QuantNotification.class))).thenAnswer(invocation -> {
            QuantNotification notification = invocation.getArgument(0);
            notification.setId(72L);
            return 1;
        });
        when(mapper.updateClaimedFactPendingTask(eq(71L), anyString(), eq("SENT"), any(), any(), isNull(), isNull())).thenReturn(1);

        service.retryPendingCloseFacts();

        var outbox = ArgumentCaptor.forClass(QuantNotification.class);
        verify(mapper).insert(outbox.capture());
        assertEquals("SYSTEM", outbox.getValue().getChannel());
        assertEquals("POSITION_RECONCILIATION:10:30:1.5", outbox.getValue().getEventKey());
        assertTrue(outbox.getValue().getContent().contains("实际平仓价格: 待核实"));
        assertTrue(outbox.getValue().getContent().contains("已实现盈亏: 待核实"));
        verify(mapper).updateClaimedFactPendingTask(eq(71L), anyString(), eq("SENT"), any(), any(), isNull(), isNull());
    }

    @Test
    void positionReconciliationFactRemainsRetryableWhenOutboxPersistenceFails() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(),
                "notification-position-reconciliation-outbox-failure-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var riskMapper = mock(QuantRiskConfigMapper.class);
        var queryMapper = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(riskMapper, mapper, new QuantProperties(),
            mock(MessageService.class), queryMapper, mock(ExchangeGateway.class), mock(TaskExecutor.class));
        var credentialMapper = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var credentialMapperField = QuantTradeNotificationService.class.getDeclaredField("credentialMapper");
        credentialMapperField.setAccessible(true);
        credentialMapperField.set(service, credentialMapper);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setAccountName("test-account");
        credential.setRunMode("LIVE");
        when(credentialMapper.selectById(10L)).thenReturn(credential);

        var task = new QuantNotification();
        task.setId(81L);
        task.setCreatedAt(java.time.LocalDateTime.now().minusDays(6));
        task.setChannel("FACT_PENDING");
        task.setRecipient("POSITION_FACT:POSITION_RECONCILIATION:10:30:0");
        task.setEventKey("POSITION_RECONCILIATION:10:30:0");
        task.setStatus("PENDING");
        task.setRetryCount(0);
        task.setNextRetryAt(java.time.LocalDateTime.now());
        task.setContent(org.dromara.quant.util.QuantJsonMapper.writeMap(java.util.Map.ofEntries(
            java.util.Map.entry("taskType", "POSITION_RECONCILIATION"),
            java.util.Map.entry("credentialId", "10"),
            java.util.Map.entry("strategyInstanceId", "20"),
            java.util.Map.entry("positionId", "30"),
            java.util.Map.entry("positionCycleKey", "cycle-1"),
            java.util.Map.entry("runMode", "LIVE"),
            java.util.Map.entry("symbol", "BTCUSDT"),
            java.util.Map.entry("direction", "SHORT"),
            java.util.Map.entry("requestedQuantity", "1"),
            java.util.Map.entry("closedQuantity", "1"),
            java.util.Map.entry("remainingQuantity", "0"),
            java.util.Map.entry("entryPrice", "100"),
            java.util.Map.entry("quoteAsset", "USDT"),
            java.util.Map.entry("eventKey", "POSITION_RECONCILIATION:10:30:0"),
            java.util.Map.entry("reason", "交易所快照确认全部平仓"))));
        when(mapper.selectList(any())).thenReturn(List.of(task));
        when(mapper.claim(eq(81L), anyString(), any())).thenReturn(1);
        when(mapper.insert(any(QuantNotification.class))).thenThrow(new IllegalStateException("outbox unavailable"));
        when(mapper.updateClaimedFactPendingTask(eq(81L), anyString(), eq("RETRY"), any(), isNull(), any(), any())).thenReturn(1);

        service.retryPendingCloseFacts();

        verify(mapper).updateClaimedFactPendingTask(eq(81L), anyString(), eq("RETRY"), any(), isNull(), any(), any());
    }

    @Test
    void positionReconciliationFactPersistenceFailurePropagatesSoReconciliationCanRetry() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(),
                "notification-position-reconciliation-fact-failure-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), mock(TaskExecutor.class));
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setRunMode("TESTNET");
        when(mapper.insert(any(QuantNotification.class))).thenThrow(new IllegalStateException("fact storage unavailable"));

        assertThrows(IllegalStateException.class, () -> service.notifyPositionReconciliation(null, credential, 20L, 30L, "cycle-1",
            "BTCUSDT", "SHORT", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.TEN,
            "USDT", null, null, "POSITION_RECONCILIATION:10:30:0", "交易所快照确认全部平仓"));
        verify(mapper).insert(any(QuantNotification.class));
    }


    @Test
    void systemOutboxWithSnapshottedUserIdDoesNotResolveCurrentCredentialRecipients() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(),
                "notification-recipient-snapshot-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var messageService = mock(MessageService.class);
        var queryMapper = mock(QuantTradeNotificationQueryMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            messageService, queryMapper, mock(ExchangeGateway.class), mock(TaskExecutor.class));
        var notification = new QuantNotification();
        notification.setId(42L);
        notification.setCredentialId(9L);
        notification.setChannel("SYSTEM");
        notification.setRecipient("101");
        notification.setSubject("开仓通知");
        notification.setContent("已确认开仓");
        notification.setStatus("PENDING");
        when(mapper.selectById(42L)).thenReturn(notification);
        when(mapper.claim(eq(42L), anyString(), any())).thenReturn(1);
        when(mapper.completeClaimedDelivery(anyLong(), anyString(), anyString(), any(), any(), any(), any())).thenReturn(1);

        service.retry(42L);

        verify(messageService).publishMessage(eq(List.of(101L)), any());
        verify(queryMapper, never()).selectCredentialOwnerId(anyLong());
        verify(queryMapper, never()).selectActiveAdminUserIds();
    }

    @Test
    void confirmedExchangeNotificationsPersistExplicitEventFactsBeforeOutbox() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(),
                "notification-exchange-event-test"), QuantNotification.class);
        var mapper = mock(QuantNotificationMapper.class);
        var service = new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class), mapper, new QuantProperties(),
            mock(MessageService.class), mock(QuantTradeNotificationQueryMapper.class), mock(ExchangeGateway.class), mock(TaskExecutor.class));
        var credentialMapper = mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var credentialMapperField = QuantTradeNotificationService.class.getDeclaredField("credentialMapper");
        credentialMapperField.setAccessible(true);
        credentialMapperField.set(service, credentialMapper);
        var eventRecorder = mock(QuantNotificationEventRecorder.class);
        var recorderField = QuantTradeNotificationService.class.getDeclaredField("notificationEventRecorder");
        recorderField.setAccessible(true);
        recorderField.set(service, eventRecorder);
        var credential = new QuantCredential();
        credential.setId(10L);
        credential.setRunMode("TESTNET");
        when(credentialMapper.selectById(10L)).thenReturn(credential);

        var send = QuantTradeNotificationService.class.getDeclaredMethod("sendTradeNotification", Long.class,
            String.class, String.class, String.class, String.class, String.class, String.class);
        send.setAccessible(true);
        assertEquals(true, send.invoke(service, 10L, "open-event-1", "OPEN", "BTCUSDT", "short",
            "已确认开仓", "已确认成交"));
        assertEquals(true, send.invoke(service, 10L, "close-event-1", "CLOSE", "ETHUSDT", "LONG",
            "已确认平仓", "平仓订单: 123, 456"));
        assertEquals(true, send.invoke(service, 10L, "close-event-2", "CLOSE", "ETHUSDT", "LONG",
            "已确认平仓", "平仓订单: 789"));
        var snapshots = ArgumentCaptor.forClass(PaperTradeNotificationSnapshot.class);
        verify(eventRecorder, times(3)).record(snapshots.capture());
        assertEquals("OPEN", snapshots.getAllValues().get(0).eventType());
        assertEquals("EXCHANGE_ORDER", snapshots.getAllValues().get(0).eventSource());
        assertEquals("BTCUSDT", snapshots.getAllValues().get(0).symbol());
        assertEquals("SHORT", snapshots.getAllValues().get(0).direction());
        assertEquals("TESTNET", snapshots.getAllValues().get(0).runMode());
        assertEquals("CLOSE", snapshots.getAllValues().get(1).eventType());
        assertEquals("PROTECTION_ORDERS", snapshots.getAllValues().get(1).eventSource());
        assertEquals("ETHUSDT", snapshots.getAllValues().get(1).symbol());
        assertEquals("LONG", snapshots.getAllValues().get(1).direction());
        assertEquals("CLOSE", snapshots.getAllValues().get(2).eventType());
        assertEquals("EXCHANGE_ORDER", snapshots.getAllValues().get(2).eventSource());
        verify(mapper, never()).insert(any(QuantNotification.class));
    }

    @Test
    void oversizedPersistedSystemAlertCanRetryWithoutLosingOutboxContent() {
        var mapper=mock(QuantNotificationMapper.class);
        var message=mock(MessageService.class);
        var row=new QuantNotification();
        String reason="SQL exception: Illegal mix of collations\n" + "故障😀".repeat(1200);
        row.setId(42L); row.setChannel("SYSTEM"); row.setRetryCount(1); row.setRecipient("7");
        row.setSubject("RIVERUSDT SHORT protection"); row.setContent(reason);
        var service=new QuantTradeNotificationService(mock(QuantRiskConfigMapper.class),mapper,new QuantProperties(),
            message,mock(QuantTradeNotificationQueryMapper.class),mock(ExchangeGateway.class),mock(TaskExecutor.class));
        when(mapper.selectById(42L)).thenReturn(row);
        when(mapper.claim(eq(42L),anyString(),any())).thenReturn(1);
        when(mapper.completeClaimedDelivery(eq(42L),anyString(),eq("SENT"),eq(1),notNull(),isNull(),isNull())).thenReturn(1);
        doAnswer(invocation->{
            org.dromara.system.api.domain.PushPayloadDTO payload=invocation.getArgument(1);
            assertTrue(payload.getMessage().codePointCount(0,payload.getMessage().length())<=500,
                "sys_message.message is varchar(500)");
            assertTrue(payload.getMessage().startsWith("RIVERUSDT SHORT protection\nSQL exception"));
            assertEquals(row.getSubject()+"\n"+reason,((java.util.Map<?,?>)payload.getData()).get("noticeContent"));
            return null;
        }).when(message).publishMessage(eq(List.of(7L)),any());
        service.retry(42L);
        verify(message).publishMessage(eq(List.of(7L)),any());
        assertEquals(reason,row.getContent(),"outbox body remains unchanged for email/audit");
        verify(mapper).completeClaimedDelivery(eq(42L),anyString(),eq("SENT"),eq(1),notNull(),isNull(),isNull());
    }

}
