package org.dromara.quant.account.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TerminalPositionLadderMapperTest {
    @Test
    void onlyUsesTheSameAccountCycleAndWorkingConfirmedOrder() throws Exception {
        var source = new UnpooledDataSource("org.h2.Driver",
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var conf = new Configuration(new Environment("test", new JdbcTransactionFactory(), source));
        conf.setMapUnderscoreToCamelCase(true);
        var resource = "mapper/quant/TerminalPositionLadderMapper.xml";
        try (var input = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(input);
            new XMLMapperBuilder(input, conf, resource, conf.getSqlFragments()).parse();
        }
        try (var conn = source.getConnection(); var s = conn.createStatement()) {
            s.execute("CREATE TABLE quant_position(id BIGINT, credential_id BIGINT, symbol VARCHAR(20), position_side VARCHAR(8), quantity DECIMAL(20,8), entry_price DECIMAL(20,8))");
            s.execute("CREATE TABLE quant_strategy_position_state(instance_id BIGINT,position_id BIGINT,position_cycle_key VARCHAR(36),status VARCHAR(20),leg_key VARCHAR(8),direction VARCHAR(8),position_qty DECIMAL(20,8),entry_price DECIMAL(20,8),maximum_return_rate DECIMAL(32,16),lowest_price_since_entry DECIMAL(20,8),highest_price_since_entry DECIMAL(20,8),frozen_leverage INT,highest_step INT,confirmed_protection_step INT)");
            s.execute("CREATE TABLE quant_strategy_instance(id BIGINT,credential_id BIGINT,strategy_id BIGINT)");
            s.execute("CREATE TABLE quant_strategy(id BIGINT,plugin_code VARCHAR(80))");
            s.execute("CREATE TABLE quant_protection_target(position_id BIGINT,credential_id BIGINT,position_cycle_key VARCHAR(36),position_side VARCHAR(8),protection_type VARCHAR(24),current_order_id BIGINT,confirmed_step INT)");
            s.execute("CREATE TABLE quant_protection_order(id BIGINT,credential_id BIGINT,position_id BIGINT,symbol VARCHAR(20),position_side VARCHAR(8),position_cycle_key VARCHAR(36),protection_type VARCHAR(24),strategy_id BIGINT,strategy_instance_id BIGINT,status VARCHAR(20),stop_price DECIMAL(20,8),step_index INT)");
            s.execute("INSERT INTO quant_position VALUES (11,10,'BTCUSDT','SHORT',3,2),(12,10,'BTCUSDT','LONG',3,2)");
            s.execute("INSERT INTO quant_strategy VALUES (31,'dual_hedge_slope'),(32,'kline_slope_rate')");
            s.execute("INSERT INTO quant_strategy_instance VALUES (21,10,31),(22,10,32),(29,90,31)");
            s.execute("INSERT INTO quant_strategy_position_state VALUES (21,11,'cycle-now','OPEN','SHORT','SHORT',3,2,18.5,1.9,2,10,3,1),(22,12,'cycle-long','OPEN','SINGLE','LONG',3,2,0,2,2.2,10,0,0),(21,11,'old','CLOSED','SHORT','SHORT',3,2,99,1.9,2,10,8,8),(29,11,'foreign','OPEN','SHORT','SHORT',3,2,99,1.9,2,10,9,9)");
            s.execute("ALTER TABLE quant_strategy_position_state ADD COLUMN strategy_params_snapshot VARCHAR(500)");
            s.execute("UPDATE quant_strategy_position_state SET strategy_params_snapshot='{\"_quantProtectionPolicyVersion\":4}' WHERE instance_id=22");
            s.execute("INSERT INTO quant_protection_target VALUES (11,10,'cycle-now','SHORT','DUAL_HEDGE_STEP_SL',42,2),(11,10,'old','SHORT','DUAL_HEDGE_STEP_SL',43,9),(12,10,'cycle-long','LONG','STEP_TP',NULL,0)");
            s.execute("INSERT INTO quant_protection_order VALUES (42,10,11,'BTCUSDT','SHORT','cycle-now','DUAL_HEDGE_STEP_SL',31,21,'WORKING',1.91,1),(43,10,11,'BTCUSDT','SHORT','old','DUAL_HEDGE_STEP_SL',31,21,'WORKING',9,9)");
        }
        var factory = new SqlSessionFactoryBuilder().build(conf);
        try (var session = factory.openSession()) {
            var mapper = session.getMapper(TerminalPositionLadderMapper.class);
            var rows = mapper.selectActive(10L, List.of("BTCUSDT"));
            assertEquals(2, rows.size());
            assertEquals("{\"_quantProtectionPolicyVersion\":4}", rows.stream().filter(row -> "LONG".equals(row.getDirection())).findFirst().orElseThrow().getStrategyParamsSnapshot());
            var shortLeg = rows.stream().filter(row -> "SHORT".equals(row.getDirection())).findFirst().orElseThrow();
            assertEquals("cycle-now", shortLeg.getCycleKey());
            assertEquals(3, shortLeg.getHighestStep());
            assertEquals(2, shortLeg.getConfirmedStep());
            assertEquals(0, new BigDecimal("1.91").compareTo(shortLeg.getTriggerPrice()),
                "a higher step can confirm the same standing order after tick-size rounding");
            assertTrue(mapper.selectActive(90L, List.of("BTCUSDT")).isEmpty());
            assertTrue(mapper.selectActive(10L, List.of("ETHUSDT")).isEmpty());
        }
        try (var conn = source.getConnection(); var s = conn.createStatement()) {
            s.execute("UPDATE quant_protection_order SET status='CANCELED' WHERE id=42");
        }
        try (var session = factory.openSession()) {
            var shortLeg = session.getMapper(TerminalPositionLadderMapper.class).selectActive(10L, List.of("BTCUSDT"))
                .stream().filter(row -> "SHORT".equals(row.getDirection())).findFirst().orElseThrow();
            assertEquals(2, shortLeg.getConfirmedStep());
            assertNull(shortLeg.getTriggerPrice());
        }
    }
}
