package org.dromara.quant.order.mapper;

import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("dev")
class QuantOrderFillCoverageMySqlIntegrationTest {

    @Test
    void classifiesFillCoverageUsingMySqlDecimalAndExactCredentialSymbolIntervals() throws Exception {
        String configuredUrl = System.getenv("QUANT_MYSQL_URL");
        Assumptions.assumeTrue(configuredUrl != null && !configuredUrl.isBlank(),
            "MySQL integration URL is provided by the strategy-isolation CI workflow");
        String username = System.getenv("QUANT_MYSQL_USER");
        String password = System.getenv("QUANT_MYSQL_PASSWORD");
        int databasePath = configuredUrl.indexOf("/quantdb");
        Assumptions.assumeTrue(databasePath > 0, "MySQL integration URL must target the isolated quantdb service");

        String serverUrl = configuredUrl.substring(0, databasePath);
        String database = "quant_order_fill_" + UUID.randomUUID().toString().replace("-", "");
        var admin = new DriverManagerDataSource(serverUrl + "/", username, password);
        var adminJdbc = new JdbcTemplate(admin);
        adminJdbc.execute("CREATE DATABASE " + database);

        try {
            var source = new DriverManagerDataSource(serverUrl + "/" + database, username, password);
            var jdbc = new JdbcTemplate(source);
            jdbc.execute("""
                CREATE TABLE quant_order (
                  id BIGINT PRIMARY KEY,
                  credential_id BIGINT NOT NULL,
                  symbol VARCHAR(32) NOT NULL,
                  exchange_order_id BIGINT,
                  status VARCHAR(32) NOT NULL,
                  executed_quantity DECIMAL(20,8) NOT NULL,
                  exchange_created_at DATETIME(3),
                  updated_at DATETIME NOT NULL
                ) ENGINE=InnoDB
                """);
            jdbc.execute("""
                CREATE TABLE quant_trade (
                  credential_id BIGINT NOT NULL,
                  symbol VARCHAR(32) NOT NULL,
                  exchange_order_id BIGINT NOT NULL,
                  quantity DECIMAL(20,8) NOT NULL
                ) ENGINE=InnoDB
                """);
            jdbc.execute("""
                CREATE TABLE quant_strategy_fill_sync_cursor (
                  credential_id BIGINT NOT NULL,
                  symbol VARCHAR(32) NOT NULL,
                  last_complete_from DATETIME(3) NOT NULL,
                  last_complete_to DATETIME(3) NOT NULL,
                  PRIMARY KEY (credential_id,symbol)
                ) ENGINE=InnoDB
                """);
            jdbc.update("""
                INSERT INTO quant_order
                  (id,credential_id,symbol,exchange_order_id,status,executed_quantity,exchange_created_at,updated_at)
                VALUES
                  (1,10,'BTCUSDT',101,'FILLED',1.00000000,'2026-12-01 10:00:00.000','2026-12-01 10:05:00'),
                  (2,10,'ETHUSDT',102,'CANCELED',1.00000000,'2026-12-01 10:00:00.000','2026-12-01 10:05:00'),
                  (3,10,'SOLUSDT',103,'EXPIRED',1.00000000,'2026-12-01 10:00:00.000','2026-12-01 10:05:00'),
                  (4,10,'BNBUSDT',104,'PARTIALLY_FILLED',1.00000000,'2026-12-01 10:00:00.000','2026-12-01 10:05:00'),
                  (5,10,'XRPUSDT',NULL,'FILLED',1.00000000,'2026-12-01 10:00:00.000','2026-12-01 10:05:00'),
                  (6,10,'ADAUSDT',106,'FILLED',1.00000000,NULL,'2026-12-01 10:05:00'),
                  (7,10,'DOGEUSDT',107,'FILLED',1.00000000,'2026-12-01 10:00:00.000','2026-12-01 10:05:00'),
                  (8,11,'BTCUSDT',101,'FILLED',1.00000000,'2026-12-01 10:00:00.000','2026-12-01 10:05:00'),
                  (9,10,'LTCUSDT',109,'FILLED',1.00000000,'2026-12-01 10:00:00.000','2026-12-01 10:05:00')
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
                  (10,'BTCUSDT','2026-12-01 09:00:00.000','2026-12-01 11:00:00.000'),
                  (10,'ETHUSDT','2026-12-01 10:01:00.000','2026-12-01 11:00:00.000'),
                  (10,'SOLUSDT','2026-12-01 09:00:00.000','2026-12-01 11:00:00.000'),
                  (10,'BNBUSDT','2026-12-01 09:00:00.000','2026-12-01 11:00:00.000'),
                  (10,'DOGEUSDT','2026-12-01 09:00:00.000','2026-12-01 11:00:00.000'),
                  (10,'LTCUSDT','2026-12-01 09:00:00.000','2026-12-01 11:00:00.000')
                """);

            var configuration = new Configuration();
            configuration.addMapper(QuantOrderMapper.class);
            var factory = new SqlSessionFactoryBean();
            factory.setDataSource(source);
            factory.setConfiguration(configuration);
            factory.setMapperLocations(new PathMatchingResourcePatternResolver()
                .getResource("classpath:mapper/quant/QuantOrderMapper.xml"));
            var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()))
                .getMapper(QuantOrderMapper.class);

            var audit = mapper.auditExecutedFillCoverage(10L);

            assertEquals(2L, ((Number) audit.get("confirmed_missing_trade_quantity_count")).longValue());
            assertEquals(1L, ((Number) audit.get("incomplete_history_count")).longValue());
            assertEquals(1L, ((Number) audit.get("trade_quantity_exceeds_order_count")).longValue());
            assertEquals(1L, ((Number) audit.get("nonterminal_order_count")).longValue());
            assertEquals(2L, ((Number) audit.get("identity_incomplete_count")).longValue());
            assertEquals(1L, ((Number) audit.get("exact_order_trade_quantity_count")).longValue());
        } finally {
            adminJdbc.execute("DROP DATABASE " + database);
        }
    }
}
