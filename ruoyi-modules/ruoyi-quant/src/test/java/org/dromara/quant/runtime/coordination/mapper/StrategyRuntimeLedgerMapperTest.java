package org.dromara.quant.runtime.coordination.mapper;

import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class StrategyRuntimeLedgerMapperTest {
    private Configuration configuration() throws Exception {
        Configuration configuration = new Configuration();
        try (InputStream input = Resources.getResourceAsStream("mapper/quant/StrategyRuntimeLedgerMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/StrategyRuntimeLedgerMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        return configuration;
    }

    @Test
    void countsTwoLegsOfOneStrategyCycleAsOneExposure() throws Exception {
        BoundSql boundSql = configuration().getMappedStatement(
            StrategyRuntimeLedgerMapper.class.getName() + ".countStrategyExposures")
            .getBoundSql(Map.of("strategyId", 1L, "credentialId", 2L));
        String sql = boundSql.getSql().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("count(distinct case"), sql);
        assertTrue(sql.contains("s.strategy_cycle_key"), sql);
        assertTrue(sql.contains("left join quant_position p on p.id=s.position_id"), sql);
        assertTrue(sql.contains("(s.status <> 'open' or p.quantity > 0 or p.quantity is null)"), sql);
    }

    @Test
    void exposesLegDetailsForPositionDiagnostics() throws Exception {
        BoundSql boundSql = configuration().getMappedStatement(
            StrategyRuntimeLedgerMapper.class.getName() + ".findStrategyExposures")
            .getBoundSql(Map.of("strategyId", 1L, "credentialId", 2L));
        String sql = boundSql.getSql().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("s.leg_key as legkey"), sql);
        assertTrue(sql.contains("s.strategy_cycle_key as strategycyclekey"), sql);
        assertTrue(sql.contains("left join quant_position p on p.id=s.position_id"), sql);
    }
}
