package org.dromara.quant.runtime.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.decision.TradeDecisionLogService;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.notification.QuantTradeNotificationService;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class StrategyCloseLifecycleServiceTest {
    private final QuantStrategyMapper strategyMapper = mock(QuantStrategyMapper.class);
    private final QuantSymbolMapper symbolMapper = mock(QuantSymbolMapper.class);
    private final QuantTradeNotificationService notificationService = mock(QuantTradeNotificationService.class);
    private final TradeDecisionLogService decisionLogs = mock(TradeDecisionLogService.class);
    private final StrategyCloseLifecycleService service =
        new StrategyCloseLifecycleService(strategyMapper, symbolMapper, notificationService, decisionLogs);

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
    void recordsConfirmedCloseOrderAndQueuesNotification() {
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        QuantStrategy strategy = new QuantStrategy();
        QuantSymbol symbol = new QuantSymbol();
        symbol.setQuoteAsset("USDT");
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(2L);
        state.setDirection("LONG");
        state.setEntryPrice(new BigDecimal("100"));
        state.setOpenedAt(LocalDateTime.of(2026, 12, 3, 10, 0));
        state.setMaximumReturnRate(new BigDecimal("0.2"));
        state.setTrailingStopRoi(new BigDecimal("0.1"));
        state.setPendingAction("HARD_STOP");
        ExchangeGateway.OrderSnapshot order = new ExchangeGateway.OrderSnapshot(
            "BTCUSDT", 123L, "close-client", "SELL", "MARKET", "FILLED", new BigDecimal("110"),
            BigDecimal.ONE, BigDecimal.ONE, Instant.parse("2026-12-03T10:01:00Z"),
            new BigDecimal("110"), "LONG", true, Instant.parse("2026-12-03T10:00:59Z"), false);
        org.mockito.Mockito.when(strategyMapper.selectById(11L)).thenReturn(strategy);
        org.mockito.Mockito.when(symbolMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(symbol);

        service.notifyCloseByOrder(state, credential, 11L, "BTCUSDT", order, "止损触发");

        verify(decisionLogs).order(3L, order);
        verify(notificationService).notifyCloseByOrder(strategy, credential, "BTCUSDT", "LONG",
            BigDecimal.ONE, new BigDecimal("100"), 123L, "USDT", new BigDecimal("0.2"),
            Instant.parse("2026-12-03T10:00:00Z"), new BigDecimal("0.1"), "HARD_STOP", "止损触发");
    }

    @Test
    void recoveredCloseQueuesNotificationWithoutDuplicatingOrderDecisionLog() {
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        QuantStrategy strategy = new QuantStrategy();
        QuantSymbol symbol = new QuantSymbol();
        symbol.setQuoteAsset("USDT");
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(2L);
        state.setDirection("SHORT");
        state.setEntryPrice(new BigDecimal("100"));
        state.setOpenedAt(LocalDateTime.of(2026, 12, 3, 10, 0));
        state.setMaximumReturnRate(new BigDecimal("0.2"));
        state.setTrailingStopRoi(new BigDecimal("0.1"));
        state.setPendingAction("FIRST_TAKE_PROFIT");
        ExchangeGateway.OrderSnapshot order = new ExchangeGateway.OrderSnapshot(
            "BTCUSDT", 124L, "recovered-close-client", "BUY", "MARKET", "CANCELED",
            new BigDecimal("95"), new BigDecimal("2"), BigDecimal.ONE,
            Instant.parse("2026-12-03T10:01:00Z"), new BigDecimal("95"), "SHORT",
            false, Instant.parse("2026-12-03T10:00:59Z"), false);
        org.mockito.Mockito.when(strategyMapper.selectById(11L)).thenReturn(strategy);
        org.mockito.Mockito.when(symbolMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(symbol);

        service.notifyRecoveredCloseByOrder(state, credential, 11L, "BTCUSDT", order, "恢复确认部分止盈");

        verify(notificationService).notifyCloseByOrder(strategy, credential, "BTCUSDT", "SHORT",
            BigDecimal.ONE, new BigDecimal("100"), 124L, "USDT", new BigDecimal("0.2"),
            Instant.parse("2026-12-03T10:00:00Z"), new BigDecimal("0.1"),
            "FIRST_TAKE_PROFIT", "恢复确认部分止盈");
        verifyNoMoreInteractions(notificationService);
        org.mockito.Mockito.verifyNoInteractions(decisionLogs);
    }

    @Test
    void delegatesPaperCloseToTheSameDurableNotificationService() {
        QuantStrategy strategy = new QuantStrategy();
        QuantCredential credential = new QuantCredential();
        credential.setId(3L);
        Instant openTime = Instant.parse("2026-12-03T10:00:00Z");
        Instant closeTime = Instant.parse("2026-12-03T10:01:00Z");

        service.notifyPaperClose(strategy, credential, "BTCUSDT", "LONG", BigDecimal.ONE,
            BigDecimal.TEN, new BigDecimal("11"), BigDecimal.ONE, "USDT",
            new BigDecimal("101"), new BigDecimal("90"), BigDecimal.ZERO, new BigDecimal("8"),
            openTime, closeTime, new BigDecimal("5"), "TAKE_PROFIT", "模拟止盈", "paper-close-1");

        verify(notificationService).notifyClosePaper(strategy, credential, "BTCUSDT", "LONG",
            BigDecimal.ONE, BigDecimal.TEN, new BigDecimal("11"), BigDecimal.ONE, "USDT",
            new BigDecimal("101"), new BigDecimal("90"), BigDecimal.ZERO, new BigDecimal("8"),
            openTime, closeTime, new BigDecimal("5"), "TAKE_PROFIT", "模拟止盈", "paper-close-1");
        verifyNoMoreInteractions(notificationService);
        org.mockito.Mockito.verifyNoInteractions(decisionLogs);
    }

    @Test
    void ignoresInvalidCloseQuantity() {
        service.notifyLiveClose(new QuantStrategy(), new QuantCredential(), 10L, "cycle-3",
            "BTCUSDT", "LONG", BigDecimal.ZERO, BigDecimal.TEN, null, "USDT",
            null, null, null, "STOP_LOSS", "止损平仓");

        verifyNoMoreInteractions(notificationService);
    }
}
