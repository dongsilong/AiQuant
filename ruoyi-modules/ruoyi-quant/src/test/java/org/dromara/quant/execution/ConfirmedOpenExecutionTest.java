package org.dromara.quant.execution;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ConfirmedOpenExecutionTest {
    private static final Instant CONFIRMED_AT = Instant.parse("2026-12-05T09:00:00Z");

    @Test
    void acceptsPaperSettlementWithoutExchangeOrderFacts() {
        assertDoesNotThrow(() -> new ConfirmedOpenExecution(
            1L, 2L, 3L, 4L, "OPEN:1", "BTCUSDT", "LONG", "PAPER",
            null, null, new BigDecimal("0.01"), new BigDecimal("90000"), CONFIRMED_AT,
            null, null, ConfirmedOpenExecution.Source.PAPER_SETTLEMENT));
    }

    @Test
    void acceptsExchangeFillWithOptionalOrderAveragePrice() {
        assertDoesNotThrow(() -> new ConfirmedOpenExecution(
            1L, 2L, 3L, 4L, "OPEN:2", "BTCUSDT", "SHORT", "TESTNET",
            new BigDecimal("0.02"), new BigDecimal("91000"),
            new BigDecimal("0.02"), new BigDecimal("91000"), CONFIRMED_AT,
            99L, "client-order-99", ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER));
        assertDoesNotThrow(() -> new ConfirmedOpenExecution(
            1L, 2L, 3L, 4L, "OPEN:2B", "BTCUSDT", "SHORT", "LIVE",
            new BigDecimal("0.02"), null,
            new BigDecimal("0.02"), new BigDecimal("91000"), CONFIRMED_AT,
            100L, "client-order-100", ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER));
    }

    @Test
    void acceptsTerminalPartialExchangeOrderWithConfirmedPosition() {
        assertDoesNotThrow(() -> new ConfirmedOpenExecution(
            1L, 2L, 3L, 4L, "OPEN:2C", "BTCUSDT", "SHORT", "TESTNET",
            new BigDecimal("0.01"), new BigDecimal("91000"),
            new BigDecimal("0.01"), new BigDecimal("91000"), CONFIRMED_AT,
            101L, "client-order-101", ConfirmedOpenExecution.Source.EXCHANGE_TERMINAL_PARTIAL_ORDER));
    }

    @Test
    void rejectsIncompleteOrNonPositivePositionAndOrderFacts() {
        assertThrows(IllegalArgumentException.class, () -> new ConfirmedOpenExecution(
            1L, 2L, 3L, 4L, "OPEN:3", "BTCUSDT", "LONG", "LIVE",
            BigDecimal.ZERO, new BigDecimal("90000"),
            new BigDecimal("0.01"), new BigDecimal("90000"), CONFIRMED_AT,
            101L, "client-order-101", ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER));
        assertThrows(IllegalArgumentException.class, () -> new ConfirmedOpenExecution(
            1L, 2L, 3L, 4L, "OPEN:4", "BTCUSDT", "LONG", "LIVE",
            new BigDecimal("0.01"), new BigDecimal("90000"),
            BigDecimal.ZERO, new BigDecimal("90000"), CONFIRMED_AT,
            102L, "client-order-102", ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER));
        assertThrows(IllegalArgumentException.class, () -> new ConfirmedOpenExecution(
            1L, 2L, 3L, 4L, "OPEN:5", "BTCUSDT", "LONG", "LIVE",
            new BigDecimal("0.01"), BigDecimal.ZERO,
            new BigDecimal("0.01"), new BigDecimal("90000"), CONFIRMED_AT,
            103L, "client-order-103", ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER));
        assertThrows(IllegalArgumentException.class, () -> new ConfirmedOpenExecution(
            1L, 2L, 3L, 4L, "OPEN:6", "BTCUSDT", "BOTH", "LIVE",
            new BigDecimal("0.01"), new BigDecimal("90000"),
            new BigDecimal("0.01"), new BigDecimal("90000"), CONFIRMED_AT,
            104L, "client-order-104", ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER));
    }

    @Test
    void rejectsPaperAndExchangeSourceMismatches() {
        assertThrows(IllegalArgumentException.class, () -> new ConfirmedOpenExecution(
            1L, 2L, 3L, 4L, "OPEN:7", "BTCUSDT", "LONG", "PAPER",
            null, null, new BigDecimal("0.01"), new BigDecimal("90000"), CONFIRMED_AT,
            105L, "client-order-105", ConfirmedOpenExecution.Source.PAPER_SETTLEMENT));
        assertThrows(IllegalArgumentException.class, () -> new ConfirmedOpenExecution(
            1L, 2L, 3L, 4L, "OPEN:8", "BTCUSDT", "LONG", "LIVE",
            null, null, new BigDecimal("0.01"), new BigDecimal("90000"), CONFIRMED_AT,
            null, "client-order-106", ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER));
    }
}
