package org.dromara.quant.config;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class LiveSchemaContractMapperMySqlIntegrationTest {
    private static final List<String> EXPECTED_COLUMNS = List.of(
        "quant_execution_record|close_trigger_mark_price|decimal(32,16)|YES|<NULL>",
        "quant_execution_record|close_trigger_at_epoch_ms|bigint|YES|<NULL>",
        "quant_execution_record|close_trigger_leverage|int|YES|<NULL>",
        "quant_execution_record|close_trigger_return_rate|decimal(38,16)|YES|<NULL>",
        "quant_execution_record|close_trigger_source|varchar(32)|YES|<NULL>",
        "quant_protection_order|close_position|tinyint(1)|YES|<NULL>",
        "quant_strategy_position_state|protection_recovery_revision|bigint|NO|0",
        "quant_risk_config|credential_id|bigint|NO|<NULL>",
        "quant_risk_config|max_open_positions|int|NO|1",
        "quant_strategy_symbol|strategy_id|bigint|NO|<NULL>",
        "quant_strategy_symbol|symbol_id|bigint|NO|<NULL>",
        "quant_symbol|symbol|varchar(32)|NO|<NULL>",
        "quant_symbol|price_tick_size|decimal(20,10)|NO|<NULL>",
        "quant_symbol|quantity_step|decimal(20,10)|NO|<NULL>",
        "quant_symbol|market_quantity_step|decimal(20,10)|NO|<NULL>",
        "quant_symbol|min_notional|decimal(20,10)|NO|<NULL>",
        "quant_trade_history_collection_lease|credential_id|bigint|NO|<NULL>",
        "quant_trade_history_collection_lease|symbol|varchar(32)|NO|<NULL>",
        "quant_trade_history_collection_lease|owner_token|varchar(36)|NO|",
        "quant_trade_history_collection_lease|lease_epoch|bigint|NO|0",
        "quant_trade_history_collection_lease|lease_until|datetime(6)|NO|<NULL>",
        "quant_trade_ledger_recovery|credential_id|bigint|NO|<NULL>",
        "quant_trade_ledger_recovery|status|varchar(16)|NO|READY",
        "quant_trade_ledger_recovery|lease_until|datetime(3)|NO|<NULL>",
        "quant_trade_ledger_recovery|updated_at|datetime(3)|NO|<NULL>",
        "quant_live_user_stream_lease|credential_id|bigint|NO|<NULL>",
        "quant_live_user_stream_lease|owner_token|varchar(96)|NO|<NULL>",
        "quant_live_user_stream_lease|lease_epoch|bigint|NO|1",
        "quant_live_user_stream_lease|lease_until|datetime(6)|NO|<NULL>");
    private static final List<String> EXPECTED_INDEXES = List.of(
        "quant_risk_config|uk_quant_risk_credential|0|credential_id|BTREE|YES|0",
        "quant_strategy_symbol|uk_quant_strategy_symbol|0|strategy_id,symbol_id|BTREE|YES|0",
        "quant_symbol|uk_quant_symbol|0|symbol|BTREE|YES|0",
        "quant_trade_history_collection_lease|PRIMARY|0|credential_id,symbol|BTREE|YES|0",
        "quant_trade_history_collection_lease|idx_quant_trade_history_collection_lease_until|1|lease_until|BTREE|YES|0",
        "quant_trade_ledger_recovery|PRIMARY|0|credential_id|BTREE|YES|0",
        "quant_trade_ledger_recovery|idx_quant_trade_ledger_recovery_lease|1|status,lease_until|BTREE|YES|0",
        "quant_live_user_stream_lease|PRIMARY|0|credential_id|BTREE|YES|0");

    private DataSource dataSource;
    private String databaseName;
    private SqlSessionFactory sessionFactory;

    @BeforeEach
    void setUp() throws Exception {
        String sourceUrl = System.getenv("QUANT_MYSQL_URL");
        databaseName = "quant_live_schema_it_" + UUID.randomUUID().toString().replace("-", "");
        int query = sourceUrl.indexOf('?');
        int slash = sourceUrl.lastIndexOf('/', query < 0 ? sourceUrl.length() : query);
        String testUrl = sourceUrl.substring(0, slash + 1) + databaseName
            + (query < 0 ? "" : sourceUrl.substring(query));
        var admin = mysqlDataSource(sourceUrl);
        try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + databaseName);
        }

        dataSource = mysqlDataSource(testUrl);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
            CREATE TABLE quant_execution_record (
                id BIGINT PRIMARY KEY,
                close_trigger_mark_price DECIMAL(32,16) NULL DEFAULT NULL,
                close_trigger_at_epoch_ms BIGINT NULL DEFAULT NULL,
                close_trigger_leverage INT NULL DEFAULT NULL,
                close_trigger_return_rate DECIMAL(38,16) NULL DEFAULT NULL,
                close_trigger_source VARCHAR(32) NULL DEFAULT NULL
            ) ENGINE=InnoDB
            """);
        jdbc.execute("CREATE TABLE quant_protection_order (id BIGINT PRIMARY KEY, close_position TINYINT(1) NULL DEFAULT NULL) ENGINE=InnoDB");
        jdbc.execute("CREATE TABLE quant_strategy_position_state (id BIGINT PRIMARY KEY, protection_recovery_revision BIGINT NOT NULL DEFAULT 0) ENGINE=InnoDB");
        jdbc.execute("""
            CREATE TABLE quant_risk_config (
                credential_id BIGINT NOT NULL,
                max_open_positions INT NOT NULL DEFAULT 1,
                UNIQUE KEY uk_quant_risk_credential (credential_id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_symbol (
                strategy_id BIGINT NOT NULL,
                symbol_id BIGINT NOT NULL,
                UNIQUE KEY uk_quant_strategy_symbol (strategy_id, symbol_id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_symbol (
                symbol VARCHAR(32) NOT NULL,
                price_tick_size DECIMAL(20,10) NOT NULL,
                quantity_step DECIMAL(20,10) NOT NULL,
                market_quantity_step DECIMAL(20,10) NOT NULL,
                min_notional DECIMAL(20,10) NOT NULL,
                UNIQUE KEY uk_quant_symbol (symbol)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade_history_collection_lease (
                credential_id BIGINT NOT NULL,
                symbol VARCHAR(32) NOT NULL,
                owner_token VARCHAR(36) NOT NULL DEFAULT '',
                lease_epoch BIGINT NOT NULL DEFAULT 0,
                lease_until DATETIME(6) NOT NULL,
                PRIMARY KEY (credential_id, symbol),
                KEY idx_quant_trade_history_collection_lease_until (lease_until)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_live_user_stream_lease (
                credential_id BIGINT NOT NULL,
                owner_token VARCHAR(96) NOT NULL,
                lease_epoch BIGINT NOT NULL DEFAULT 1,
                lease_until DATETIME(6) NOT NULL,
                PRIMARY KEY (credential_id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade_ledger_recovery (
                credential_id BIGINT NOT NULL,
                status VARCHAR(16) NOT NULL DEFAULT 'READY',
                lease_until DATETIME(3) NOT NULL,
                updated_at DATETIME(3) NOT NULL,
                PRIMARY KEY (credential_id),
                KEY idx_quant_trade_ledger_recovery_lease (status, lease_until)
            ) ENGINE=InnoDB
            """);

        jdbc.execute("""
            CREATE TABLE quant_financial_event (
                id BIGINT NOT NULL,
                credential_id BIGINT NOT NULL,
                symbol VARCHAR(32) NOT NULL,
                exchange_trade_id BIGINT NULL DEFAULT NULL,
                PRIMARY KEY (id),
                KEY idx_quant_financial_event_trade (credential_id, exchange_trade_id, symbol)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade (
                credential_id BIGINT NOT NULL,
                symbol VARCHAR(32) NOT NULL,
                exchange_trade_id BIGINT NOT NULL,
                UNIQUE KEY uk_quant_trade (credential_id, symbol, exchange_trade_id)
            ) ENGINE=InnoDB
            """);

        var configuration = new org.apache.ibatis.session.Configuration(
            new Environment("live-schema-contract-mysql-test", new JdbcTransactionFactory(), dataSource));
        try (InputStream mapperXml = getClass().getClassLoader()
            .getResourceAsStream("mapper/quant/LiveSchemaContractMapper.xml")) {
            if (mapperXml == null) throw new IllegalStateException("未找到 LiveSchemaContractMapper.xml");
            new XMLMapperBuilder(mapperXml, configuration, "mapper/quant/LiveSchemaContractMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        sessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (databaseName == null) return;
        var admin = mysqlDataSource(System.getenv("QUANT_MYSQL_URL"));
        try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + databaseName);
        }
    }

    @Test
    void readsExactCoreDependencyColumnsAndIndexContractsFromMysqlMetadata() {
        try (var session = sessionFactory.openSession()) {
            var mapper = session.getMapper(LiveSchemaContractMapper.class);
            assertEquals(new HashSet<>(EXPECTED_COLUMNS), new HashSet<>(mapper.coreDependencyColumns()));
            assertEquals(new HashSet<>(EXPECTED_INDEXES), new HashSet<>(mapper.coreDependencyIndexes()));
            assertTrue(mapper.uniqueContracts().contains("quant_trade|credential_id,symbol,exchange_trade_id|0"));
            assertEquals(List.of("quant_financial_event|exchange_trade_id"), mapper.financialEventTradeIdColumns());
            assertEquals(List.of("quant_financial_event|1|credential_id,exchange_trade_id,symbol|BTREE|YES|0"),
                mapper.financialEventTradeIdIndexes());
        }

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("ALTER TABLE quant_financial_event DROP INDEX idx_quant_financial_event_trade, "
            + "ADD INDEX idx_quant_financial_event_trade (credential_id, exchange_trade_id, symbol(8))");
        try (var session = sessionFactory.openSession()) {
            var mapper = session.getMapper(LiveSchemaContractMapper.class);
            assertTrue(mapper.financialEventTradeIdIndexes().contains(
                "quant_financial_event|1|credential_id,exchange_trade_id,symbol|BTREE|YES|1"));
        }
        jdbc.execute("ALTER TABLE quant_financial_event DROP INDEX idx_quant_financial_event_trade, "
            + "ADD INDEX idx_quant_financial_event_trade (credential_id, exchange_trade_id, symbol)");

        jdbc.execute("ALTER TABLE quant_trade DROP INDEX uk_quant_trade, "
            + "ADD UNIQUE INDEX uk_quant_trade (credential_id, symbol(8), exchange_trade_id)");
        try (var session = sessionFactory.openSession()) {
            var mapper = session.getMapper(LiveSchemaContractMapper.class);
            assertTrue(mapper.uniqueContracts().contains(
                "quant_trade|credential_id,symbol,exchange_trade_id|1"));
            assertFalse(mapper.uniqueContracts().contains(
                "quant_trade|credential_id,symbol,exchange_trade_id|0"));
        }
        jdbc.execute("ALTER TABLE quant_trade DROP INDEX uk_quant_trade, "
            + "ADD UNIQUE INDEX uk_quant_trade (credential_id, symbol, exchange_trade_id)");

        jdbc.execute("ALTER TABLE quant_risk_config MODIFY max_open_positions BIGINT NOT NULL DEFAULT 1");
        jdbc.execute("ALTER TABLE quant_trade_history_collection_lease "
            + "ALTER INDEX idx_quant_trade_history_collection_lease_until INVISIBLE");
        try (var session = sessionFactory.openSession()) {
            var mapper = session.getMapper(LiveSchemaContractMapper.class);
            assertTrue(mapper.coreDependencyColumns().contains(
                "quant_risk_config|max_open_positions|bigint|NO|1"));
            assertTrue(mapper.coreDependencyIndexes().contains(
                "quant_trade_history_collection_lease|idx_quant_trade_history_collection_lease_until|1|lease_until|BTREE|NO|0"));
        }

        jdbc.execute("ALTER TABLE quant_trade DROP INDEX uk_quant_trade, "
            + "ADD UNIQUE INDEX uk_quant_trade (credential_id, exchange_trade_id)");
        try (var session = sessionFactory.openSession()) {
            var mapper = session.getMapper(LiveSchemaContractMapper.class);
            assertFalse(mapper.uniqueContracts().contains("quant_trade|credential_id,symbol,exchange_trade_id|0"));
            assertTrue(mapper.uniqueContracts().contains("quant_trade|credential_id,exchange_trade_id|0"));
        }

        jdbc.execute("ALTER TABLE quant_financial_event MODIFY exchange_trade_id BIGINT UNSIGNED NULL DEFAULT NULL");
        jdbc.execute("ALTER TABLE quant_financial_event ALTER INDEX idx_quant_financial_event_trade INVISIBLE");
        try (var session = sessionFactory.openSession()) {
            var mapper = session.getMapper(LiveSchemaContractMapper.class);
            assertTrue(mapper.financialEventTradeIdColumns().isEmpty());
            assertTrue(mapper.financialEventTradeIdIndexes().contains(
                "quant_financial_event|1|credential_id,exchange_trade_id,symbol|BTREE|NO|0"));
        }
    }

    private static DataSource mysqlDataSource(String url) {
        return new DriverManagerDataSource(url, System.getenv("QUANT_MYSQL_USER"),
            System.getenv("QUANT_MYSQL_PASSWORD"));
    }
}
