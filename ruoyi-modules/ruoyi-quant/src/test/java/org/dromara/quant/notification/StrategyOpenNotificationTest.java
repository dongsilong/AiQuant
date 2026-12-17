package org.dromara.quant.notification;

import org.dromara.quant.execution.ConfirmedOpenExecution;
import org.dromara.quant.util.QuantJsonMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StrategyOpenNotificationTest {
    @Test
    void recoverySnapshotRetainsOpenAndProtectionDetails() throws Exception {
        var execution = new ConfirmedOpenExecution(10L, 20L, 30L, 40L, "OPEN:42", "BTCUSDT", "LONG",
            "TESTNET", new BigDecimal("0.25"), new BigDecimal("100"), new BigDecimal("0.25"),
            new BigDecimal("100"), Instant.parse("2026-12-17T12:00:00Z"), 42L, "client-42",
            ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER);
        var expected = new StrategyOpenNotification(execution, "strategy", 5, new BigDecimal("0.2"),
            "entry", new BigDecimal("95"), 2, 1, false, new BigDecimal("0.1"),
            "待交易所确认", "HARD_STOP=95, STEP_TP=110(第2阶)");

        var actual = StrategyOpenNotification.fromMap(QuantJsonMapper.readMap(QuantJsonMapper.writeMap(expected.toMap())));

        assertEquals(expected, actual);
    }

    @Test
    void snapshotEnvelopeRetainsSeparateOpenCycles() throws Exception {
        var first = notification("OPEN:1", 1L);
        var second = notification("OPEN:2", 2L);

        var actual = StrategyOpenNotification.fromSnapshotMap(QuantJsonMapper.readMap(
            QuantJsonMapper.writeMap(StrategyOpenNotification.toSnapshotMap(List.of(first, second)))));

        assertEquals(List.of(first, second), actual);
    }

    private StrategyOpenNotification notification(String key, long orderId) {
        var execution = new ConfirmedOpenExecution(10L, 20L, 30L, 40L, key, "BTCUSDT", "LONG", "TESTNET",
            new BigDecimal("0.25"), null, new BigDecimal("0.25"), new BigDecimal("100"),
            Instant.parse("2026-12-17T12:00:00Z"), orderId, "client-" + orderId,
            ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER);
        return new StrategyOpenNotification(execution, "strategy", 5, new BigDecimal("0.2"), "entry",
            new BigDecimal("95"), 2, 1, false, new BigDecimal("0.1"), "待交易所确认", "HARD_STOP=95");
    }
}
