package org.dromara.quant.runtime.service;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.notification.QuantTradeNotificationService;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyOpenLifecycleServiceTest {
    private final QuantTradeNotificationService notificationService = mock(QuantTradeNotificationService.class);
    private final StrategyOpenLifecycleService service = new StrategyOpenLifecycleService(notificationService);

    @Test
    void delegatesOpenNotificationToDurableNotificationService() {
        QuantStrategy strategy = new QuantStrategy();
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        Instant openTime = Instant.parse("2026-12-03T10:00:00Z");

        service.notifyOpen(strategy, credential, "BTCUSDT", "LONG", new BigDecimal("0.1"),
            new BigDecimal("90000"), 10, new BigDecimal("0.1"), openTime, 123L, "测试开仓");

        verify(notificationService).notifyOpen(strategy, credential, "BTCUSDT", "LONG",
            new BigDecimal("0.1"), new BigDecimal("90000"), 10, new BigDecimal("0.1"),
            openTime, 123L, "测试开仓");
    }

    @Test
    void notificationFailureDoesNotEscapeIntoTradeLifecycle() {
        QuantStrategy strategy = new QuantStrategy();
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        doThrow(new IllegalStateException("通知服务不可用")).when(notificationService)
            .notifyOpen(any(), any(), anyString(), anyString(), any(), any(), anyInt(), any(),
                any(), any(), anyString());

        assertDoesNotThrow(() -> service.notifyOpen(strategy, credential, "BTCUSDT", "LONG",
            BigDecimal.ONE, new BigDecimal("90000"), 10, new BigDecimal("0.1"),
            Instant.parse("2026-12-03T10:00:00Z"), 123L, "测试开仓"));
    }
}
