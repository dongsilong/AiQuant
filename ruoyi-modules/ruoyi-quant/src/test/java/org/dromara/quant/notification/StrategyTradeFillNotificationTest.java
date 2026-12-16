package org.dromara.quant.notification;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.ConfirmedTradeFill;
import org.dromara.quant.notification.domain.QuantNotification;
import org.dromara.quant.notification.mapper.QuantNotificationMapper;
import org.dromara.quant.notification.mapper.QuantTradeNotificationQueryMapper;
import org.dromara.quant.risk.mapper.QuantRiskConfigMapper;
import org.dromara.system.api.MessageService;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskExecutor;

import java.math.BigDecimal;
import java.time.Instant;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StrategyTradeFillNotificationTest {
    @Test
    void confirmedFillNotificationUsesTradeIdAndShowsIncrementalAndCumulativeQuantity() {
        TableInfoHelper.initTableInfo(
            new MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "strategy-trade-fill-notification"),
            QuantNotification.class);
        List<QuantNotification> inserted = new ArrayList<>();
        Set<String> identities = new HashSet<>();
        var mapper = proxy(QuantNotificationMapper.class, (method, args) -> {
            if ("insert".equals(method) && args != null && args[0] instanceof QuantNotification notification) {
                String identity = notification.getEventKey() + ":" + notification.getChannel() + ":" + notification.getRecipient();
                if (!identities.add(identity)) {
                    throw new org.springframework.dao.DuplicateKeyException("duplicate notification event");
                }
                inserted.add(notification);
                return 1;
            }
            return 0;
        });
        var properties = new QuantProperties();
        properties.getNotification().setDefaultEmails("fills@example.test");
        var service = new QuantTradeNotificationService(
            proxy(QuantRiskConfigMapper.class, (method, args) -> null), mapper, properties,
            proxy(MessageService.class, (method, args) -> null),
            proxy(QuantTradeNotificationQueryMapper.class, (method, args) -> null),
            proxy(org.dromara.quant.exchange.ExchangeGateway.class, (method, args) -> null),
            command -> { });
        var fill = new ConfirmedTradeFill(10L, 20L, 30L, "Slope", "LIVE", "BTCUSDT", "BUY", "LONG", "OPEN",
            101L, 501L, new BigDecimal("0.02"), new BigDecimal("0.05"), new BigDecimal("91000.5"),
            Instant.parse("2026-12-16T01:00:00Z"));

        service.notifyFill(fill);
        service.notifyFill(fill);

        assertEquals("SYSTEM", inserted.getFirst().getChannel());
        assertEquals("EMAIL", inserted.getLast().getChannel());
        assertEquals("FILL:10:BTCUSDT:101:501", inserted.getFirst().getEventKey());
        assertTrue(inserted.getFirst().getContent().contains("本次成交数量: 0.02"));
        assertTrue(inserted.getFirst().getContent().contains("当前订单累计成交数量: 0.05"));
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, ProxyCall call) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (ignored, method, args) -> call.invoke(method.getName(), args));
    }

    @FunctionalInterface
    private interface ProxyCall {
        Object invoke(String method, Object[] args);
    }
}
