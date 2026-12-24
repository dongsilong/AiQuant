package org.dromara.quant.runtime.coordination;

import org.apache.ibatis.session.Configuration;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLeaseMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.*;

@Tag("mysql")
@EnabledIfEnvironmentVariable(named = "RUNTIME_LEASE_MYSQL_URL", matches = ".+")
class StrategyRuntimeLeaseMySqlIntegrationTest {
    private static final long CREDENTIAL_ID = 7001L;
    private static final long INSTANCE_ID = 7002L;
    private static final long STRATEGY_ID = 7003L;
    private static final long RUNTIME_VERSION = 11L;

    private JdbcTemplate jdbc;
    private StrategyRuntimeLeaseService nodeA;
    private StrategyRuntimeLeaseService nodeB;

    @BeforeEach
    void setUp() throws Exception {
        var source = new DriverManagerDataSource(
            System.getenv("RUNTIME_LEASE_MYSQL_URL"),
            System.getenv().getOrDefault("RUNTIME_LEASE_MYSQL_USERNAME", "root"),
            System.getenv().getOrDefault("RUNTIME_LEASE_MYSQL_PASSWORD", "root"));
        jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_credential (
              id BIGINT NOT NULL PRIMARY KEY,
              del_flag INT NOT NULL DEFAULT 0,
              credential_runtime_version BIGINT NOT NULL DEFAULT 1
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_strategy_instance (
              id BIGINT NOT NULL PRIMARY KEY,
              strategy_id BIGINT NOT NULL,
              credential_id BIGINT NOT NULL,
              status VARCHAR(16) NOT NULL DEFAULT 'RUNNING'
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS quant_strategy_runtime_lease (
              id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
              instance_id BIGINT NOT NULL,
              credential_id BIGINT NOT NULL,
              symbol VARCHAR(32) NOT NULL,
              lease_type VARCHAR(16) NOT NULL DEFAULT 'TRADE',
              scope_strategy_id BIGINT NOT NULL DEFAULT 0,
              owner_token VARCHAR(128) NOT NULL,
              lease_until DATETIME NOT NULL,
              create_time DATETIME NOT NULL,
              update_time DATETIME NOT NULL,
              lease_epoch BIGINT NOT NULL DEFAULT 1,
              UNIQUE KEY uk_quant_runtime_lease_scope (credential_id, symbol, lease_type, scope_strategy_id)
            ) ENGINE=InnoDB
            """);
        jdbc.update("DELETE FROM quant_strategy_runtime_lease");
        jdbc.update("DELETE FROM quant_strategy_instance");
        jdbc.update("DELETE FROM quant_credential");
        jdbc.update("INSERT INTO quant_credential (id, del_flag, credential_runtime_version) VALUES (?, 0, ?)",
            CREDENTIAL_ID, RUNTIME_VERSION);
        jdbc.update("INSERT INTO quant_strategy_instance (id, strategy_id, credential_id) VALUES (?, ?, ?)",
            INSTANCE_ID, STRATEGY_ID, CREDENTIAL_ID);

        var configuration = new Configuration();
        configuration.addMapper(StrategyRuntimeLeaseMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver()
            .getResources("classpath*:mapper/quant/StrategyRuntimeLeaseMapper.xml"));
        var mapper = new SqlSessionTemplate(java.util.Objects.requireNonNull(factory.getObject()))
            .getMapper(StrategyRuntimeLeaseMapper.class);
        nodeA = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        nodeB = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
    }

    @Test
    void rejectedTradeStartupReleaseDoesNotTouchComputeOrNewEpoch() {
        var first = nodeA.acquireOrRenewSnapshot(INSTANCE_ID, CREDENTIAL_ID, "BTCUSDT", RUNTIME_VERSION);
        assertNotNull(first);
        assertTrue(nodeA.acquireOrRenewCompute(INSTANCE_ID, STRATEGY_ID, CREDENTIAL_ID, "BTCUSDT", RUNTIME_VERSION));
        assertTrue(nodeA.releaseUnstartedTrade(INSTANCE_ID, CREDENTIAL_ID, "BTCUSDT", first));
        var second = nodeB.acquireOrRenewSnapshot(INSTANCE_ID, CREDENTIAL_ID, "BTCUSDT", RUNTIME_VERSION);
        assertNotNull(second);
        assertTrue(second.epoch() > first.epoch());
        assertFalse(nodeA.releaseUnstartedTrade(INSTANCE_ID, CREDENTIAL_ID, "BTCUSDT", first));
        assertFalse(nodeB.releaseUnstartedTrade(INSTANCE_ID, CREDENTIAL_ID, "BTCUSDT", first));
        assertEquals(second.epoch(), nodeB.requireCurrentEpoch(INSTANCE_ID, CREDENTIAL_ID, "BTCUSDT", RUNTIME_VERSION));
        assertFalse(nodeB.acquireOrRenewCompute(INSTANCE_ID, STRATEGY_ID, CREDENTIAL_ID, "BTCUSDT", RUNTIME_VERSION));
    }

    @Test
    void expiredComputeLeaseTakeoverFencesPreviousNodeAndStaleReleaseCannotReleaseNewOwner() {
        assertTrue(nodeA.acquireOrRenewCompute(INSTANCE_ID, STRATEGY_ID, CREDENTIAL_ID, "btcusdt", RUNTIME_VERSION));
        assertFalse(nodeB.acquireOrRenewCompute(INSTANCE_ID, STRATEGY_ID, CREDENTIAL_ID, "BTCUSDT", RUNTIME_VERSION));

        String firstOwner = jdbc.queryForObject(
            "SELECT owner_token FROM quant_strategy_runtime_lease WHERE credential_id=? AND lease_type='COMPUTE' AND scope_strategy_id=?",
            String.class, CREDENTIAL_ID, STRATEGY_ID);
        jdbc.update("""
            UPDATE quant_strategy_runtime_lease SET lease_until=DATE_SUB(NOW(), INTERVAL 1 SECOND)
            WHERE credential_id=? AND symbol='BTCUSDT' AND lease_type='COMPUTE' AND scope_strategy_id=?
            """, CREDENTIAL_ID, STRATEGY_ID);

        assertTrue(nodeB.acquireOrRenewCompute(INSTANCE_ID, STRATEGY_ID, CREDENTIAL_ID, "BTCUSDT", RUNTIME_VERSION));
        String secondOwner = jdbc.queryForObject(
            "SELECT owner_token FROM quant_strategy_runtime_lease WHERE credential_id=? AND lease_type='COMPUTE' AND scope_strategy_id=?",
            String.class, CREDENTIAL_ID, STRATEGY_ID);
        assertNotEquals(firstOwner, secondOwner);
        assertEquals(2L, jdbc.queryForObject(
            "SELECT lease_epoch FROM quant_strategy_runtime_lease WHERE credential_id=? AND lease_type='COMPUTE' AND scope_strategy_id=?",
            Long.class, CREDENTIAL_ID, STRATEGY_ID));

        assertThrows(IllegalStateException.class,
            () -> nodeA.requireCurrentComputeOwner(INSTANCE_ID, STRATEGY_ID, CREDENTIAL_ID, "BTCUSDT", RUNTIME_VERSION));
        nodeA.releaseCompute(INSTANCE_ID, STRATEGY_ID, CREDENTIAL_ID, "BTCUSDT");
        nodeB.requireCurrentComputeOwner(INSTANCE_ID, STRATEGY_ID, CREDENTIAL_ID, "BTCUSDT", RUNTIME_VERSION);
        assertEquals(secondOwner, jdbc.queryForObject(
            "SELECT owner_token FROM quant_strategy_runtime_lease WHERE credential_id=? AND lease_type='COMPUTE' AND scope_strategy_id=?",
            String.class, CREDENTIAL_ID, STRATEGY_ID));
    }

    @Test
    void computeScopesAreIndependentByStrategyWhileTradeScopeRemainsShared() {
        jdbc.update("INSERT INTO quant_strategy_instance (id, strategy_id, credential_id) VALUES (?, ?, ?)",
            INSTANCE_ID + 1, STRATEGY_ID + 1, CREDENTIAL_ID);
        assertTrue(nodeA.acquireOrRenewCompute(INSTANCE_ID, STRATEGY_ID, CREDENTIAL_ID, "BTCUSDT", RUNTIME_VERSION));
        assertTrue(nodeB.acquireOrRenewCompute(INSTANCE_ID + 1, STRATEGY_ID + 1, CREDENTIAL_ID, "BTCUSDT", RUNTIME_VERSION));
        assertEquals(2, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_strategy_runtime_lease WHERE credential_id=? AND symbol='BTCUSDT' AND lease_type='COMPUTE'",
            Integer.class, CREDENTIAL_ID));

        assertTrue(nodeA.acquireOrRenew(INSTANCE_ID, CREDENTIAL_ID, "BTCUSDT", RUNTIME_VERSION));
        assertFalse(nodeB.acquireOrRenew(INSTANCE_ID + 1, CREDENTIAL_ID, "BTCUSDT", RUNTIME_VERSION));
        assertEquals(3, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_strategy_runtime_lease WHERE credential_id=? AND symbol='BTCUSDT'",
            Integer.class, CREDENTIAL_ID));
    }
}
