package org.dromara.quant.execution;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CloseNotificationEventTest {
    private static final Instant CLOSE_TIME = Instant.parse("2026-12-05T10:00:00Z");

    @Test
    void acceptsPaperSettlementWithExactCloseFacts() {
        assertDoesNotThrow(() -> new CloseNotificationEvent(
            1L, 2L, 3L, "cycle-1", "STRATEGY:2:CLOSE:1", "BTCUSDT", "LONG", "PAPER",
            BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("100"), new BigDecimal("110"), new BigDecimal("10"),
            null, null, "USDT", null, null, CLOSE_TIME, null, "STOP", "paper close",
            CloseNotificationEvent.Source.PAPER_SETTLEMENT));
    }

    @Test
    void acceptsExchangeOrderAndPositionReconciliationEventsWithoutEstimatedPnl() {
        assertDoesNotThrow(() -> new CloseNotificationEvent(
            1L, 2L, 3L, "cycle-1", "STRATEGY:2:CLOSE:2", "BTCUSDT", "SHORT", "TESTNET",
            BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("100"), null, null,
            99L, "close-99", "USDT", null, null, null, null, "TP", "exchange close",
            CloseNotificationEvent.Source.EXCHANGE_ORDER));
        assertDoesNotThrow(() -> new CloseNotificationEvent(
            1L, 2L, 3L, "cycle-1", "POSITION:1:3:0", "BTCUSDT", "LONG", "LIVE",
            BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("100"), null, null,
            null, null, "USDT", null, null, null, null, "EXTERNAL", "position reconciled",
            CloseNotificationEvent.Source.POSITION_RECONCILIATION));
    }

    @Test
    void rejectsPaperEventsWithoutSettlementFactsAndExchangeEventsWithEstimatedPnl() {
        assertThrows(IllegalArgumentException.class, () -> new CloseNotificationEvent(
            1L, 2L, 3L, "cycle-1", "bad-paper", "BTCUSDT", "LONG", "PAPER",
            BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("100"), null, null,
            null, null, "USDT", null, null, null, null, "STOP", "paper close",
            CloseNotificationEvent.Source.PAPER_SETTLEMENT));
        assertThrows(IllegalArgumentException.class, () -> new CloseNotificationEvent(
            1L, 2L, 3L, "cycle-1", "bad-exchange", "BTCUSDT", "LONG", "LIVE",
            BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("100"), new BigDecimal("110"), new BigDecimal("10"),
            99L, "close-99", "USDT", null, null, null, null, "STOP", "exchange close",
            CloseNotificationEvent.Source.EXCHANGE_ORDER));
    }
}
