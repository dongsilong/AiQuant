package org.dromara.quant.reconcile;

import org.dromara.quant.account.domain.QuantTrade;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExchangeOrderTradeLedgerVerifierTest {
    private final TradingReconciliationService reconciliationService = mock(TradingReconciliationService.class);
    private final QuantTradeMapper tradeMapper = mock(QuantTradeMapper.class);
    private final ExchangeOrderTradeLedgerVerifier verifier =
        new ExchangeOrderTradeLedgerVerifier(reconciliationService, tradeMapper);
    private final ExchangeGateway.Credential credential =
        new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET");

    @org.junit.jupiter.api.BeforeEach
    void initializeTableMetadata() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(), "test"),
            QuantTrade.class);
    }

    @Test
    void acceptsCompleteExactOrderTradeLedger() {
        when(tradeMapper.selectList(any())).thenReturn(List.of(trade("SELL", "LONG", "0.4"), trade("SELL", "LONG", "0.6")));

        assertDoesNotThrow(() -> verifier.verify(9L, credential, order(), "SELL", "LONG", decimal("1")));

        verify(reconciliationService).recoverOrderTrades(9L, credential, order());
    }

    @Test
    void rejectsMissingTradeLedger() {
        when(tradeMapper.selectList(any())).thenReturn(List.of());

        assertThrows(IllegalStateException.class,
            () -> verifier.verify(9L, credential, order(), "SELL", "LONG", decimal("1")));
    }

    @Test
    void rejectsTradeQuantityMismatch() {
        when(tradeMapper.selectList(any())).thenReturn(List.of(trade("SELL", "LONG", "0.9")));

        assertThrows(IllegalStateException.class,
            () -> verifier.verify(9L, credential, order(), "SELL", "LONG", decimal("1")));
    }

    @Test
    void rejectsDuplicateTradeIdsEvenWhenQuantitiesSumToOrderFill() {
        when(tradeMapper.selectList(any())).thenReturn(List.of(
            trade("SELL", "LONG", "0.5"), trade("SELL", "LONG", "0.5")));

        assertThrows(IllegalStateException.class,
            () -> verifier.verify(9L, credential, order(), "SELL", "LONG", decimal("1")));
    }

    @Test
    void rejectsWrongPositionSide() {
        when(tradeMapper.selectList(any())).thenReturn(List.of(trade("SELL", "BOTH", "1")));

        assertThrows(IllegalStateException.class,
            () -> verifier.verify(9L, credential, order(), "SELL", "LONG", decimal("1")));
    }

    private static ExchangeGateway.OrderSnapshot order() {
        Instant start = Instant.parse("2026-12-03T04:00:00Z");
        Instant end = Instant.parse("2026-12-03T04:00:02Z");
        return new ExchangeGateway.OrderSnapshot("BTCUSDT", 101L, "close-101", "SELL", "MARKET",
            "FILLED", decimal("100"), decimal("1"), decimal("1"), end, decimal("100"),
            "LONG", true, start, false);
    }

    private static QuantTrade trade(String side, String positionSide, String quantity) {
        QuantTrade trade = new QuantTrade();
        trade.setCredentialId(9L);
        trade.setSymbol("BTCUSDT");
        trade.setExchangeOrderId(101L);
        trade.setExchangeTradeId((long) (quantity.hashCode() & 0x7fffffff));
        trade.setSide(side);
        trade.setPositionSide(positionSide);
        trade.setQuantity(decimal(quantity));
        trade.setTradeTime(java.time.LocalDateTime.ofInstant(
            Instant.parse("2026-12-03T04:00:01Z"), java.time.ZoneOffset.UTC));
        return trade;
    }

    private static BigDecimal decimal(String value) {
        return new BigDecimal(value);
    }
}
