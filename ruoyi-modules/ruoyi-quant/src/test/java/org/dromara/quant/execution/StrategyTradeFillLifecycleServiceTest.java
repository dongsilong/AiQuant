package org.dromara.quant.execution;

import org.dromara.quant.decision.DecisionLogEvent;
import org.dromara.quant.decision.spi.StrategyDecisionLogCapability;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StrategyTradeFillLifecycleServiceTest {
    @Test
    void privateStreamAndRestReplayProduceTheSameFillIdentityAndQuantities() {
        QuantOrder order = new QuantOrder();
        order.setCredentialId(10L);
        order.setStrategyId(20L);
        order.setStrategyInstanceId(30L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(101L);
        order.setClientOrderId("strategy-open-1");
        Map<String, Object> intent = Map.of(
            "strategy_id", 20L, "strategy_instance_id", 30L,
            "position_side", "LONG", "fill_role", "OPEN",
            "exchange_side", "BUY", "client_order_id", "strategy-open-1");
        List<ConfirmedTradeFill> notifications = new ArrayList<>();
        List<DecisionLogEvent> logs = new ArrayList<>();
        var service = new StrategyTradeFillLifecycleService(
            proxy(QuantOrderMapper.class, (method, args) -> "selectOne".equals(method) ? order : null),
            proxy(StrategyOrderIntentMapper.class, (method, args) -> "find".equals(method) ? intent : null),
            proxy(QuantStrategyMapper.class, (method, args) -> {
                QuantStrategy strategy = new QuantStrategy();
                strategy.setStrategyName("Slope");
                return strategy;
            }),
            proxy(StrategyDecisionLogCapability.class, (method, args) -> {
                if ("record".equals(method)) logs.add((DecisionLogEvent) args[0]);
                return null;
            }),
            proxy(StrategyTradeNotificationCapability.class, (method, args) -> {
                if ("notifyFill".equals(method)) notifications.add((ConfirmedTradeFill) args[0]);
                return null;
            }));

        Instant fillTime = Instant.parse("2026-12-16T01:00:00Z");
        service.onPrivateFill(10L, "LIVE", new ExchangeGateway.OrderFill("BTCUSDT", 101L, 501L,
            "BUY", "LONG", new BigDecimal("0.02"), new BigDecimal("0.05"),
            new BigDecimal("91000.5"), fillTime));
        service.onReconciledFill(10L, "LIVE", new ExchangeGateway.TradeSnapshot("BTCUSDT", 501L, 101L,
            "BUY", new BigDecimal("0.02"), new BigDecimal("91000.5"), BigDecimal.ZERO,
            BigDecimal.ZERO, fillTime, "USDT", "LONG"), new BigDecimal("0.05"), order);

        assertEquals(2, notifications.size());
        assertEquals(notifications.get(0).eventKey(), notifications.get(1).eventKey());
        assertEquals(new BigDecimal("0.02"), notifications.get(0).quantity());
        assertEquals(new BigDecimal("0.05"), notifications.get(0).cumulativeQuantity());
        assertEquals(notifications.get(0).eventKey(), logs.get(0).eventKey());
        assertEquals(logs.get(0).eventKey(), logs.get(1).eventKey());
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
