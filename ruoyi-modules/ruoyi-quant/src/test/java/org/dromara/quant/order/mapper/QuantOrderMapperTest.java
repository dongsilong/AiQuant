package org.dromara.quant.order.mapper;

import org.apache.ibatis.session.Configuration;
import org.dromara.quant.order.domain.QuantOrder;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
class QuantOrderMapperTest {

    @Test
    void auditsCumulativeOrderQuantitiesAgainstAccountTradeRows() throws Exception {
        var source = new DriverManagerDataSource(
            "jdbc:h2:mem:quant_order_fill_audit_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            CREATE TABLE quant_order (
              id BIGINT PRIMARY KEY, credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              exchange_order_id BIGINT, executed_quantity DECIMAL(20,10) NOT NULL
            )
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade (
              credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              exchange_order_id BIGINT NOT NULL, quantity DECIMAL(20,10) NOT NULL
            )
            """);
        jdbc.update("""
            INSERT INTO quant_order (id,credential_id,symbol,exchange_order_id,executed_quantity)
            VALUES
              (1,10,'BTCUSDT',101,1.0000000000),
              (2,10,'BTCUSDT',102,1.0000000000),
              (3,10,'ETHUSDT',103,0.5000000000),
              (4,10,'SOLUSDT',NULL,0.2000000000)
            """);
        jdbc.update("""
            INSERT INTO quant_trade (credential_id,symbol,exchange_order_id,quantity)
            VALUES
              (10,'BTCUSDT',101,0.4000000000),
              (10,'BTCUSDT',101,0.6000000000),
              (10,'BTCUSDT',102,0.7000000000),
              (10,'ETHUSDT',103,0.8000000000),
              (10,'XRPUSDT',999,0.1000000000)
            """);

        var configuration = new Configuration();
        configuration.addMapper(QuantOrderMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
            .getResource("classpath:mapper/quant/QuantOrderMapper.xml"));
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()))
            .getMapper(QuantOrderMapper.class);

        var audit = mapper.auditExecutedFillQuantities(10L);

        assertEquals(1L, ((Number) audit.get("order_quantity_exceeds_trade_rows_count")).longValue());
        assertEquals(1L, ((Number) audit.get("trade_quantity_exceeds_order_count")).longValue());
        assertEquals(1L, ((Number) audit.get("executed_order_missing_exchange_identity_count")).longValue());
        assertEquals(1L, ((Number) audit.get("trade_group_missing_order_count")).longValue());
        assertEquals(1L, ((Number) audit.get("exact_order_trade_quantity_count")).longValue());
    }

    @Test
    void classifiesOrderFillDifferencesOnlyWhenTheExactSymbolHistoryIntervalCoversTheOrder() throws Exception {
        var source = new DriverManagerDataSource(
            "jdbc:h2:mem:quant_order_fill_coverage_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            CREATE TABLE quant_order (
              id BIGINT PRIMARY KEY, credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              exchange_order_id BIGINT, status VARCHAR(32) NOT NULL,
              executed_quantity DECIMAL(20,8) NOT NULL,
              exchange_created_at TIMESTAMP, updated_at TIMESTAMP NOT NULL
            )
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade (
              credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              exchange_order_id BIGINT NOT NULL, quantity DECIMAL(20,8) NOT NULL
            )
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_sync_cursor (
              credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              last_complete_from TIMESTAMP NOT NULL, last_complete_to TIMESTAMP NOT NULL,
              PRIMARY KEY (credential_id,symbol)
            )
            """);
        jdbc.update("""
            INSERT INTO quant_order
              (id,credential_id,symbol,exchange_order_id,status,executed_quantity,exchange_created_at,updated_at)
            VALUES
              (1,10,'BTCUSDT',101,'FILLED',1.00000000,'2026-12-01 10:00:00','2026-12-01 10:05:00'),
              (2,10,'ETHUSDT',102,'CANCELED',1.00000000,'2026-12-01 10:00:00','2026-12-01 10:05:00'),
              (3,10,'SOLUSDT',103,'EXPIRED',1.00000000,'2026-12-01 10:00:00','2026-12-01 10:05:00'),
              (4,10,'BNBUSDT',104,'PARTIALLY_FILLED',1.00000000,'2026-12-01 10:00:00','2026-12-01 10:05:00'),
              (5,10,'XRPUSDT',NULL,'FILLED',1.00000000,'2026-12-01 10:00:00','2026-12-01 10:05:00'),
              (6,10,'ADAUSDT',106,'FILLED',1.00000000,NULL,'2026-12-01 10:05:00'),
              (7,10,'DOGEUSDT',107,'FILLED',1.00000000,'2026-12-01 10:00:00','2026-12-01 10:05:00'),
              (8,11,'BTCUSDT',101,'FILLED',1.00000000,'2026-12-01 10:00:00','2026-12-01 10:05:00')
            """);
        jdbc.update("""
            INSERT INTO quant_trade (credential_id,symbol,exchange_order_id,quantity)
            VALUES
              (10,'BTCUSDT',101,0.60000000),
              (10,'ETHUSDT',102,0.60000000),
              (10,'SOLUSDT',103,1.10000000),
              (10,'BNBUSDT',104,0.60000000),
              (10,'DOGEUSDT',107,1.00000000),
              (11,'BTCUSDT',101,0.10000000)
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_sync_cursor
              (credential_id,symbol,last_complete_from,last_complete_to)
            VALUES
              (10,'BTCUSDT','2026-12-01 09:00:00','2026-12-01 11:00:00'),
              (10,'ETHUSDT','2026-12-01 10:01:00','2026-12-01 11:00:00'),
              (10,'SOLUSDT','2026-12-01 09:00:00','2026-12-01 11:00:00'),
              (10,'BNBUSDT','2026-12-01 09:00:00','2026-12-01 11:00:00'),
              (10,'DOGEUSDT','2026-12-01 09:00:00','2026-12-01 11:00:00')
            """);

        var configuration = new Configuration();
        configuration.addMapper(QuantOrderMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
            .getResource("classpath:mapper/quant/QuantOrderMapper.xml"));
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()))
            .getMapper(QuantOrderMapper.class);

        var audit = mapper.auditExecutedFillCoverage(10L);

        assertEquals(1L, ((Number) audit.get("confirmed_missing_trade_quantity_count")).longValue());
        assertEquals(1L, ((Number) audit.get("incomplete_history_count")).longValue());
        assertEquals(1L, ((Number) audit.get("trade_quantity_exceeds_order_count")).longValue());
        assertEquals(1L, ((Number) audit.get("nonterminal_order_count")).longValue());
        assertEquals(2L, ((Number) audit.get("identity_incomplete_count")).longValue());
        assertEquals(1L, ((Number) audit.get("exact_order_trade_quantity_count")).longValue());
    }

    @Test
    void locksOnlyTheExactCredentialSymbolAndExchangeOrder() throws Exception {
        var source = new DriverManagerDataSource(
            "jdbc:h2:mem:quant_order_lock_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            CREATE TABLE quant_order (
              id BIGINT PRIMARY KEY, credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              exchange_order_id BIGINT NOT NULL, client_order_id VARCHAR(64), status VARCHAR(32),
              strategy_id BIGINT, strategy_instance_id BIGINT, position_side VARCHAR(16),
              executed_quantity DECIMAL(20,10)
            )
            """);
        jdbc.update("""
            INSERT INTO quant_order
              (id,credential_id,symbol,exchange_order_id,client_order_id,status,strategy_id,
               strategy_instance_id,position_side,executed_quantity)
            VALUES
              (1,10,'BTCUSDT',101,'client-101','FILLED',20,30,'LONG',1),
              (2,11,'BTCUSDT',101,'client-201','FILLED',20,30,'LONG',1),
              (3,10,'ETHUSDT',101,'client-301','FILLED',20,30,'LONG',1)
            """);

        var configuration = new Configuration();
        configuration.addMapper(QuantOrderMapper.class);
        configuration.setMapUnderscoreToCamelCase(true);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
            .getResource("classpath:mapper/quant/QuantOrderMapper.xml"));
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()))
            .getMapper(QuantOrderMapper.class);

        QuantOrder order = mapper.findByExchangeOrderForUpdate(10L, "BTCUSDT", 101L);

        assertNotNull(order);
        assertEquals(1L, order.getId());
        assertEquals(10L, order.getCredentialId());
        assertEquals("BTCUSDT", order.getSymbol());
        assertEquals(101L, order.getExchangeOrderId());
        assertNull(mapper.findByExchangeOrderForUpdate(10L, "BTCUSDT", 201L));
    }
}
