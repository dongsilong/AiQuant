package org.dromara.quant.execution;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ConfirmedCloseExecutionTest {
    private static final Instant CONFIRMED_AT = Instant.parse("2026-12-05T10:00:00Z");

    @Test
    void acceptsPaperSettlementWithPersistedRealizedFacts() {
        assertDoesNotThrow(() -> new ConfirmedCloseExecution(
            1L, 2L, 3L, 4L, "CLOSE:paper:1", "BTCUSDT", "LONG", "PAPER",
            new BigDecimal("0.02"), new BigDecimal("0.01"), new BigDecimal("0.01"),
            new BigDecimal("90000"), new BigDecimal("91000"), new BigDecimal("10"),
            null, null, CONFIRMED_AT, null, null, ConfirmedCloseExecution.Source.PAPER_SETTLEMENT));
    }

    @Test
    void acceptsExchangeOrderFillWithoutInventingRealizedPnl() {
        assertDoesNotThrow(() -> new ConfirmedCloseExecution(
            1L, null, null, 4L, "MANUAL:CLOSE:1", "BTCUSDT", "SHORT", "LIVE",
            new BigDecimal("0.02"), new BigDecimal("0.01"), new BigDecimal("0.01"),
            new BigDecimal("90000"), null, null, new BigDecimal("0.01"), null,
            CONFIRMED_AT, 100L, "close-100", ConfirmedCloseExecution.Source.EXCHANGE_ORDER_FILL));
    }

    @Test
    void acceptsExternalPositionSnapshotWithoutTradePriceOrPnl() {
        assertDoesNotThrow(() -> new ConfirmedCloseExecution(
            1L, 2L, 3L, 4L, "POSITION_CHANGE:4:0.01", "BTCUSDT", "LONG", "TESTNET",
            new BigDecimal("0.02"), new BigDecimal("0.01"), new BigDecimal("0.01"),
            new BigDecimal("90000"), null, null, null, null, CONFIRMED_AT, null, null,
            ConfirmedCloseExecution.Source.EXTERNAL_POSITION_SNAPSHOT));
    }

    @Test
    void rejectsInvalidQuantitiesAndMismatchedOrderFill() {
        assertThrows(IllegalArgumentException.class, () -> new ConfirmedCloseExecution(
            1L, 2L, 3L, 4L, "CLOSE:1", "BTCUSDT", "LONG", "LIVE",
            new BigDecimal("0.01"), new BigDecimal("0.02"), BigDecimal.ZERO,
            new BigDecimal("90000"), null, null, new BigDecimal("0.02"), null,
            CONFIRMED_AT, 100L, "close-100", ConfirmedCloseExecution.Source.EXCHANGE_ORDER_FILL));
        assertThrows(IllegalArgumentException.class, () -> new ConfirmedCloseExecution(
            1L, 2L, 3L, 4L, "CLOSE:2", "BTCUSDT", "LONG", "LIVE",
            new BigDecimal("0.02"), new BigDecimal("0.01"), new BigDecimal("0.01"),
            new BigDecimal("90000"), null, null, new BigDecimal("0.02"), null,
            CONFIRMED_AT, 101L, "close-101", ConfirmedCloseExecution.Source.EXCHANGE_ORDER_FILL));
    }

    @Test
    void rejectsPaperExternalSnapshotBecausePaperMustUseSettlementFacts() {
        assertThrows(IllegalArgumentException.class, () -> new ConfirmedCloseExecution(
            1L, null, null, 4L, "POSITION_CHANGE:4:0.01", "BTCUSDT", "LONG", "PAPER",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, new BigDecimal("90000"),
            null, null, null, null, CONFIRMED_AT, null, null,
            ConfirmedCloseExecution.Source.EXTERNAL_POSITION_SNAPSHOT));
    }

    @Test
    void rejectsSourceAndRunModeMismatchOrFabricatedSnapshotFacts() {
        assertThrows(IllegalArgumentException.class, () -> new ConfirmedCloseExecution(
            1L, null, null, 4L, "CLOSE:3", "BTCUSDT", "LONG", "LIVE",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, new BigDecimal("90000"),
            new BigDecimal("91000"), BigDecimal.ZERO, null, null, CONFIRMED_AT,
            null, null, ConfirmedCloseExecution.Source.PAPER_SETTLEMENT));
        assertThrows(IllegalArgumentException.class, () -> new ConfirmedCloseExecution(
            1L, null, null, 4L, "CLOSE:4", "BTCUSDT", "LONG", "PAPER",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, new BigDecimal("90000"),
            null, null, BigDecimal.ONE, null, CONFIRMED_AT,
            100L, "close-100", ConfirmedCloseExecution.Source.EXCHANGE_ORDER_FILL));
        assertThrows(IllegalArgumentException.class, () -> new ConfirmedCloseExecution(
            1L, null, null, 4L, "POSITION_CHANGE:4:0", "BTCUSDT", "LONG", "TESTNET",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, new BigDecimal("90000"),
            new BigDecimal("91000"), null, null, null, CONFIRMED_AT,
            null, null, ConfirmedCloseExecution.Source.EXTERNAL_POSITION_SNAPSHOT));
    }
}
