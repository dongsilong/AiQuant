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
        assertTrue(xml.contains("id=\"beginReplay\"") && xml.contains("fill_projection_status='REBUILDING'"));
        assertTrue(xml.contains("id=\"advanceReplayCursor\"") && xml.contains("fill_projection_status='REBUILDING'"));
        assertTrue(xml.contains("id=\"completeReplay\"") && xml.contains("fill_projection_status='READY'"));
        assertTrue(xml.contains("id=\"blockReplay\"") && xml.contains("fill_projection_status='BLOCKED'"));
        assertTrue(xml.contains("id=\"lockInstancesForSymbol\"") && xml.contains("FORCE INDEX (uk_quant_strategy_instance)")
                && xml.contains("ORDER BY strategy_symbol_id\nFOR UPDATE"),
            "sibling blocking must lock all eligible instances in stable order before updating any sibling");
    }

}
