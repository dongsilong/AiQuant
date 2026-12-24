package org.dromara.quant.execution.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.session.Configuration;
import org.dromara.quant.execution.StrategyOrderIntentMapper;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.InputStream;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StrategyOrderIntentMapperTest {
    @Test
    void bindsBothPositionSideWithoutOverwritingExchangeFact() throws Exception {
        var source = new DriverManagerDataSource(
            "jdbc:h2:mem:strategy_order_intent_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            CREATE TABLE quant_order (
              id BIGINT PRIMARY KEY, credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              exchange_order_id BIGINT NOT NULL, client_order_id VARCHAR(80) NOT NULL,
              strategy_id BIGINT, strategy_instance_id BIGINT, position_side VARCHAR(20),
              reduce_only BOOLEAN
            )
            """);

        var configuration = new Configuration();
        String resource = "mapper/quant/StrategyOrderIntentMapper.xml";
        try (InputStream input = Resources.getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, configuration, resource, configuration.getSqlFragments()).parse();
        }
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()))
            .getMapper(StrategyOrderIntentMapper.class);

        insertOrder(jdbc, 1L, "BOTH");
        insertOrder(jdbc, 2L, "BOTH");
        insertOrder(jdbc, 3L, "LONG");
        insertOrder(jdbc, 4L, "SHORT");
        insertOrder(jdbc, 5L, "LONG");
        insertOrder(jdbc, 6L, "SHORT");
        insertOrder(jdbc, 7L, null);
        jdbc.update("""
            INSERT INTO quant_order
              (id, credential_id, symbol, exchange_order_id, client_order_id,
               strategy_id, strategy_instance_id, position_side, reduce_only)
            VALUES (8, 10, 'BTCUSDT', 108, 'cid-8', 999, 30, 'LONG', FALSE),
                   (9, 10, 'BTCUSDT', 109, 'cid-9', 20, 999, 'LONG', FALSE),
                   (10, 10, 'BTCUSDT', 110, 'cid-10', 20, 30, 'LONG', TRUE)
            """);

        assertEquals(1, mapper.bindRecoveredOrder(1L, 10L, "BTCUSDT", 101L, "cid-1", 20L, 30L, "LONG", false));
        assertEquals(1, mapper.countExactRecoveredBinding(1L, 10L, "BTCUSDT", 101L, "cid-1", 20L, 30L, "LONG", false));
        assertEquals("BOTH", jdbc.queryForObject("SELECT position_side FROM quant_order WHERE id=1", String.class));

        assertEquals(1, mapper.bindRecoveredOrder(2L, 10L, "BTCUSDT", 102L, "cid-2", 20L, 30L, "SHORT", false));
        assertEquals(1, mapper.countExactRecoveredBinding(2L, 10L, "BTCUSDT", 102L, "cid-2", 20L, 30L, "SHORT", false));
        assertEquals("BOTH", jdbc.queryForObject("SELECT position_side FROM quant_order WHERE id=2", String.class));

        assertEquals(1, mapper.bindRecoveredOrder(5L, 10L, "BTCUSDT", 105L, "cid-5", 20L, 30L, "LONG", false));
        assertEquals(1, mapper.countExactRecoveredBinding(5L, 10L, "BTCUSDT", 105L, "cid-5", 20L, 30L, "LONG", false));
        assertEquals(1, mapper.bindRecoveredOrder(6L, 10L, "BTCUSDT", 106L, "cid-6", 20L, 30L, "SHORT", false));
        assertEquals(1, mapper.countExactRecoveredBinding(6L, 10L, "BTCUSDT", 106L, "cid-6", 20L, 30L, "SHORT", false));
        assertEquals(1, mapper.bindRecoveredOrder(7L, 10L, "BTCUSDT", 107L, "cid-7", 20L, 30L, "LONG", false));
        assertEquals("LONG", jdbc.queryForObject("SELECT position_side FROM quant_order WHERE id=7", String.class));

        assertRejected(mapper, 3L, 103L, "cid-3", "SHORT");
        assertRejected(mapper, 4L, 104L, "cid-4", "LONG");
        assertRejected(mapper, 8L, 108L, "cid-8", "LONG");
        assertRejected(mapper, 9L, 109L, "cid-9", "LONG");
        assertRejected(mapper, 10L, 110L, "cid-10", "LONG");
        assertRejected(mapper, 5L, 999L, "cid-5", "LONG");
        assertRejected(mapper, 5L, 105L, "wrong-client-id", "LONG");
    }

    @Test
    void promotesHedgeIntentFromExactFactsWithOrWithoutLegacyTicket() throws Exception {
        var source = new DriverManagerDataSource(
            "jdbc:h2:mem:strategy_order_intent_recovery_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE ALIAS UTC_TIMESTAMP FOR \"org.dromara.quant.execution.LiveOrderDispatcherTest.utcTimestamp\"");
        jdbc.execute("""
            CREATE TABLE quant_order (
              id BIGINT PRIMARY KEY, credential_id BIGINT, symbol VARCHAR(32), exchange_order_id BIGINT,
              client_order_id VARCHAR(80), strategy_id BIGINT, strategy_instance_id BIGINT,
              side VARCHAR(8), position_side VARCHAR(8), reduce_only BOOLEAN
            )
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_hedge_round (
              id BIGINT PRIMARY KEY, credential_id BIGINT, strategy_id BIGINT, instance_id BIGINT,
              symbol VARCHAR(32), status VARCHAR(24), long_order_id BIGINT, long_client_order_id VARCHAR(80),
              long_idempotency_key VARCHAR(128), long_leg_status VARCHAR(24),
              short_order_id BIGINT, short_client_order_id VARCHAR(80),
              short_idempotency_key VARCHAR(128), short_leg_status VARCHAR(24)
            )
            """);
        jdbc.execute("""
            CREATE TABLE quant_execution_record (
              credential_id BIGINT, strategy_id BIGINT, strategy_instance_id BIGINT, symbol VARCHAR(32),
              operation_type VARCHAR(8), execution_status VARCHAR(16), idempotency_key VARCHAR(128),
              client_order_id VARCHAR(80), exchange_order_id BIGINT
            )
            """);
        jdbc.execute("""
            CREATE TABLE quant_order_dispatch_ticket (
              credential_id BIGINT, idempotency_key VARCHAR(128), symbol VARCHAR(32),
              client_order_id VARCHAR(80), operation_type VARCHAR(8), strategy_instance_id BIGINT
            )
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_position_state (
              instance_id BIGINT, position_cycle_key VARCHAR(36), status VARCHAR(20),
              pending_action VARCHAR(20), leg_key VARCHAR(8), direction VARCHAR(8),
              pending_idempotency_key VARCHAR(128), pending_client_order_id VARCHAR(80)
            )
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_order_intent (
              credential_id BIGINT, symbol VARCHAR(32), exchange_order_id BIGINT, strategy_id BIGINT,
              strategy_instance_id BIGINT, position_side VARCHAR(8), fill_role VARCHAR(8),
              position_cycle_key VARCHAR(36), exchange_side VARCHAR(8), client_order_id VARCHAR(80),
              created_at TIMESTAMP
            )
            """);
        jdbc.update("""
            INSERT INTO quant_order VALUES
              (10, 1, 'BTCUSDT', 77, 'cid-1', 2, 3, 'BUY', 'LONG', FALSE)
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_hedge_round
              (id,credential_id,strategy_id,instance_id,symbol,status,
               long_order_id,long_client_order_id,long_idempotency_key,long_leg_status)
            VALUES (20,1,2,3,'BTCUSDT','DEGRADED',77,'cid-1','cid-1','ACCEPTED')
            """);
        jdbc.update("""
            INSERT INTO quant_execution_record VALUES
              (1,2,3,'BTCUSDT','OPEN','RECOVERED','cid-1','cid-1',77)
            """);
        jdbc.update("""
            INSERT INTO quant_order_dispatch_ticket VALUES
              (1,'cid-1','BTCUSDT','cid-1','OPEN',3)
            """);
        jdbc.update("""
            INSERT INTO quant_order VALUES
              (11, 1, 'BTCUSDT', 78, 'cid-2', 2, 3, 'BUY', 'LONG', FALSE),
              (12, 1, 'BTCUSDT', 79, 'cid-3', 2, 3, 'BUY', 'LONG', FALSE)
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_hedge_round
              (id,credential_id,strategy_id,instance_id,symbol,status,
               long_order_id,long_client_order_id,long_idempotency_key,long_leg_status)
            VALUES
              (21,1,2,3,'BTCUSDT','OPENING',78,'cid-2','cid-2','ACCEPTED'),
              (22,1,2,3,'BTCUSDT','OPENING',79,'cid-3','cid-3','ACCEPTED')
            """);
        jdbc.update("""
            INSERT INTO quant_execution_record VALUES
              (1,2,3,'BTCUSDT','OPEN','RECOVERED','cid-2','cid-2',78),
              (1,2,3,'BTCUSDT','OPEN','RECOVERED','cid-3','cid-3',79)
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_state VALUES
              (3,'cycle-2','OPEN_PENDING','OPEN','LONG','LONG','cid-2','cid-2'),
              (3,'cycle-3','OPEN_PENDING','OPEN','LONG','LONG','cid-3','cid-3')
            """);
        jdbc.update("""
            INSERT INTO quant_order_dispatch_ticket VALUES
              (1,'cid-3','BTCUSDT','cid-3','CLOSE',3)
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_state VALUES
              (3,'cycle-1','OPEN_PENDING','OPEN','LONG','LONG','cid-1','cid-1')
            """);

        var configuration = new Configuration();
        String resource = "mapper/quant/StrategyOrderIntentMapper.xml";
        try (InputStream input = Resources.getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, configuration, resource, configuration.getSqlFragments()).parse();
        }
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()))
            .getMapper(StrategyOrderIntentMapper.class);

        assertEquals(1, mapper.promoteRecoveredHedgeOpen(10L, 1L, "BTCUSDT", 77L, "cid-1"));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_strategy_order_intent WHERE credential_id=1 AND exchange_order_id=77 AND position_cycle_key='cycle-1'",
            Integer.class));
        // A legacy order without any dispatch ticket remains recoverable from the exact round,
        // pre-created execution record and pending position-cycle facts.
        assertEquals(1, mapper.promoteRecoveredHedgeOpen(11L, 1L, "BTCUSDT", 78L, "cid-2"));
        // A present but contradictory ticket must still fail closed.
        assertEquals(0, mapper.promoteRecoveredHedgeOpen(12L, 1L, "BTCUSDT", 79L, "cid-3"));
    }

    @Test
    void recoveredHedgeIntentRequiresExactRoundExecutionTicketAndPendingCycle() throws Exception {
        var configuration = new Configuration();
        String resource = "mapper/quant/StrategyOrderIntentMapper.xml";
        try (InputStream input = Resources.getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, configuration, resource, configuration.getSqlFragments()).parse();
        }
        var parameters = new java.util.HashMap<String, Object>();
        parameters.put("localOrderId", 10L);
        parameters.put("credentialId", 1L);
        parameters.put("symbol", "BTCUSDT");
        parameters.put("orderId", 77L);
        parameters.put("clientOrderId", "cid-1");
        String sql = configuration.getMappedStatement(
            StrategyOrderIntentMapper.class.getName() + ".promoteRecoveredHedgeOpen")
            .getBoundSql(parameters).getSql().toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("quant_strategy_hedge_round"));
        assertTrue(sql.contains("quant_execution_record"));
        assertTrue(sql.contains("quant_order_dispatch_ticket"));
        assertTrue(sql.contains("not exists"));
        assertTrue(sql.contains("quant_strategy_position_state"));
        assertTrue(sql.contains("pending_idempotency_key"));
        assertTrue(sql.contains("position_cycle_key"));
        assertTrue(sql.contains("exchange_order_id"));
    }

    private void assertRejected(StrategyOrderIntentMapper mapper, long localId, long orderId,
                                String clientOrderId, String positionSide) {
        assertEquals(0, mapper.bindRecoveredOrder(localId, 10L, "BTCUSDT", orderId, clientOrderId,
            20L, 30L, positionSide, false));
        assertEquals(0, mapper.countExactRecoveredBinding(localId, 10L, "BTCUSDT", orderId, clientOrderId,
            20L, 30L, positionSide, false));
    }

    private void insertOrder(JdbcTemplate jdbc, long id, String positionSide) {
        jdbc.update("""
            INSERT INTO quant_order
              (id, credential_id, symbol, exchange_order_id, client_order_id, position_side, reduce_only)
            VALUES (?, 10, 'BTCUSDT', ?, ?, ?, FALSE)
            """, id, 100L + id, "cid-" + id, positionSide);
    }
}
