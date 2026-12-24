package org.dromara.quant.notification;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.notification.domain.QuantNotification;
import org.dromara.quant.notification.mapper.QuantNotificationMapper;
import org.dromara.quant.notification.mapper.QuantTradeNotificationQueryMapper;
import org.dromara.quant.risk.mapper.QuantRiskConfigMapper;
import org.dromara.system.api.MessageService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StrategyTradeFillNotificationTest {
    @Test
    void protectionFailureCreatesOneSystemAndOneEmailNotification() {
        TableInfoHelper.initTableInfo(
            new MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "protection-failure-notification"),
            QuantNotification.class);
        List<QuantNotification> inserted = new ArrayList<>();
        var mapper = proxy(QuantNotificationMapper.class, (method, args) -> {
            if ("insert".equals(method) && args != null && args[0] instanceof QuantNotification notification) {
                inserted.add(notification);
                return 1;
            }
            if ("selectCount".equals(method)) return 0L;
            return 0;
        });
        var properties = new QuantProperties();
        properties.getNotification().setDefaultEmails("ops@example.test");
        var service = new QuantTradeNotificationService(
            proxy(QuantRiskConfigMapper.class, (method, args) -> null), mapper, properties,
            proxy(MessageService.class, (method, args) -> null),
            proxy(QuantTradeNotificationQueryMapper.class, (method, args) -> null),
            proxy(org.dromara.quant.exchange.ExchangeGateway.class, (method, args) -> null),
            command -> { });

        service.notifyProtectionFailure(10L, 11L, 12L, "LONG", "BTCUSDT", "交易所未确认硬止损");

        assertEquals(2, inserted.size());
        assertEquals("SYSTEM", inserted.get(0).getChannel());
        assertEquals("EMAIL", inserted.get(1).getChannel());
        assertEquals(inserted.get(0).getEventKey(), inserted.get(1).getEventKey());
        assertTrue(inserted.get(0).getContent().contains("交易所未确认硬止损"));
    }

    @Test
    void replayedProtectionFailureUsesExistingPerRecipientIdentityWithoutNewInsert() {
        var mapper = org.mockito.Mockito.mock(QuantNotificationMapper.class);
        org.mockito.Mockito.when(mapper.selectCount(org.mockito.ArgumentMatchers.any())).thenReturn(0L, 0L, 1L, 1L);
        org.mockito.Mockito.when(mapper.insert(org.mockito.ArgumentMatchers.any(QuantNotification.class))).thenReturn(1);
        var properties = new QuantProperties();
        properties.getNotification().setDefaultEmails("ops@example.test");
        var service = new QuantTradeNotificationService(
            proxy(QuantRiskConfigMapper.class, (method, args) -> null), mapper, properties,
            proxy(MessageService.class, (method, args) -> null),
            proxy(QuantTradeNotificationQueryMapper.class, (method, args) -> null),
            proxy(org.dromara.quant.exchange.ExchangeGateway.class, (method, args) -> null),
            command -> { });
        for (int attempt = 0; attempt < 2; attempt++) {
            assertEquals(Boolean.TRUE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "send", 10L, "protection", "pending", "fixed-event"));
        }
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.times(2)).insert(org.mockito.ArgumentMatchers.any(QuantNotification.class));
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.times(4)).selectCount(org.mockito.ArgumentMatchers.argThat(wrapper ->
            wrapper.getSqlSegment().contains("event_identity = SHA2")));
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, ProxyCall call) {
        return (T) java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (ignored, method, args) -> call.invoke(method.getName(), args));
    }

    @FunctionalInterface
    private interface ProxyCall {
        Object invoke(String method, Object[] args);
    }
}
