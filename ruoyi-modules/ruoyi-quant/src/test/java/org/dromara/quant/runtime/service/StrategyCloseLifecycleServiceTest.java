package org.dromara.quant.runtime.service;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.notification.QuantTradeNotificationService;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class StrategyCloseLifecycleServiceTest {
    private final QuantStrategyMapper strategyMapper = mock(QuantStrategyMapper.class);
    private final QuantSymbolMapper symbolMapper = mock(QuantSymbolMapper.class);
    private final QuantTradeNotificationService notificationService = mock(QuantTradeNotificationService.class);
    private final StrategyCloseLifecycleService service =
        new StrategyCloseLifecycleService(strategyMapper, symbolMapper, notificationService);

    @Test
    void dispatchesLiveCloseByExchangeOrderWhenOrderIdExists() {
        QuantStrategy strategy = new QuantStrategy();
        QuantCredential credential = new QuantCredential();
        BigDecimal quantity = new BigDecimal("2");
        BigDecimal entryPrice = new BigDecimal("100");
        BigDecimal profitRate = new BigDecimal("0.05");

        service.notifyLiveClose(strategy, credential, 10L, "cycle-1", "BTCUSDT", "LONG",
            quantity, entryPrice, 77L, "USDT", null, null, profitRate, "STOP_LOSS", "止损平仓");

        verify(notificationService).notifyCloseByOrder(strategy, credential, "BTCUSDT", "LONG",
            quantity, entryPrice, 77L, "USDT", null, null, profitRate, "STOP_LOSS", "止损平仓");
        verifyNoMoreInteractions(notificationService);
    }

    @Test
    void dispatchesLiveCloseByStrategyCycleWhenOrderIdIsMissing() {
        QuantStrategy strategy = new QuantStrategy();
        QuantCredential credential = new QuantCredential();
        BigDecimal quantity = new BigDecimal("1");
        BigDecimal entryPrice = new BigDecimal("200");
        BigDecimal profitRate = new BigDecimal("0.02");

        service.notifyLiveClose(strategy, credential, 10L, "cycle-2", "ETHUSDT", "SHORT",
            quantity, entryPrice, null, "USDT", null, null, profitRate, "TAKE_PROFIT", "止盈平仓");

        verify(notificationService).notifyCloseByStrategyOrder(strategy, credential, 10L, "cycle-2",
            "ETHUSDT", "SHORT", quantity, entryPrice, "USDT", null, null, profitRate,
            "TAKE_PROFIT", "止盈平仓");
        verifyNoMoreInteractions(notificationService);
    }

    @Test
    void ignoresInvalidCloseQuantity() {
        service.notifyLiveClose(new QuantStrategy(), new QuantCredential(), 10L, "cycle-3",
            "BTCUSDT", "LONG", BigDecimal.ZERO, BigDecimal.TEN, null, "USDT",
            null, null, null, "STOP_LOSS", "止损平仓");

        verifyNoMoreInteractions(notificationService);
    }
}
