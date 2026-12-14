package org.dromara.quant.execution;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class StrategyPositionProjectionContractTest {
    @Test
    void inventoryUsesRowLockAndReplayIsUnique() throws Exception {
        String mapper = readResource("/mapper/quant/StrategyPositionProjectionMapper.xml");
        assertTrue(mapper.contains("FOR UPDATE"));
        assertTrue(mapper.contains("FROM quant_strategy_order_intent"));
        assertTrue(mapper.contains("exchange_order_id=#{orderId}"));
        assertTrue(mapper.contains("exchange_trade_id=#{tradeId}"));
        assertTrue(mapper.contains("INSERT INTO quant_strategy_position_fill_event"));

        String migration = readResource("/db/quant/V20261214_01__strategy_position_projection_storage.sql");
        assertTrue(migration.contains("UNIQUE KEY uk_strategy_position_fill_trade"));
        assertTrue(migration.contains("(credential_id, symbol, exchange_trade_id)"));
    }

    private static String readResource(String path) throws Exception {
        try (var stream = StrategyPositionProjectionContractTest.class.getResourceAsStream(path)) {
            assertNotNull(stream, "Missing classpath resource: " + path);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
