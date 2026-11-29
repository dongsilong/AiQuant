package org.dromara.quant.execution;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class StrategyPositionProjectionMapperContractTest {

    @Test
    void projectionSqlCarriesImmutablePositionCycleIdentity() throws Exception {
        String xml;
        try (var stream = getClass().getClassLoader().getResourceAsStream("mapper/quant/StrategyPositionProjectionMapper.xml")) {
            org.junit.jupiter.api.Assertions.assertNotNull(stream, "strategy position projection mapper XML must be available");
            xml = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertTrue(xml.contains("position_cycle_key"), "verified order intent and fill replay must include the immutable cycle key");
        assertTrue(xml.contains("id=\"cyclePositionKey\""), "active inventory cycle identity must be readable");
        assertTrue(xml.contains("cycle_number,position_cycle_key,opened_at"), "new cycles must persist the immutable cycle key");
        assertTrue(xml.contains("fill_role,position_cycle_key,exchange_side"), "fill events must persist the immutable cycle key");
    }

    @Test
    void migrationPreservesHistoricalCycleIdentityAsUnknown() throws Exception {
        String sql;
        try (var stream = getClass().getClassLoader().getResourceAsStream("script/sql/quant/V20261130_01__strategy_position_cycle_identity.sql")) {
            org.junit.jupiter.api.Assertions.assertNotNull(stream, "position cycle identity migration must be available");
            sql = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertTrue(sql.contains("ADD COLUMN position_cycle_key varchar(36) NULL DEFAULT NULL"));
        assertTrue(sql.contains("现存历史周期保持 NULL"));
        assertTrue(sql.contains("quant_strategy_position_cycle"));
        assertTrue(sql.contains("quant_strategy_position_fill_event"));
    }
}
