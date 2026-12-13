package org.dromara.quant.runtime.coordination;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.io.Resources;
import org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLeaseMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.DriverManager;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class StrategyRuntimeLeaseMySqlConcurrencyTest {

    @Test
    void dispatchAuthorizationRowLockSerializesLeaseReleaseOnMysql() throws Exception {
        String baseUrl = System.getenv("AIQUANT_MYSQL_URL");
        String username = System.getenv("AIQUANT_MYSQL_USERNAME");
        String password = System.getenv("AIQUANT_MYSQL_PASSWORD");
        org.junit.jupiter.api.Assumptions.assumeTrue(
            baseUrl != null && username != null && password != null,
            "MySQL integration environment is not configured");

        String database = "aiquant_lease_lock_" + UUID.randomUUID().toString().replace("-", "");
        String databaseUrl = databaseUrl(baseUrl, database);
        try (var connection = DriverManager.getConnection(baseUrl, username, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }

        try {
            DataSource dataSource = new DriverManagerDataSource(databaseUrl, username, password);
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            createSchema(jdbc);
            StrategyRuntimeLeaseMapper mapper = mapper(dataSource);
            TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
            seed(jdbc, 101L, "BTCUSDT");

            CountDownLatch authorizationLocked = new CountDownLatch(1);
            CountDownLatch allowAuthorizationCommit = new CountDownLatch(1);
            CountDownLatch releaseStarted = new CountDownLatch(1);
            AtomicLong releaseConnectionId = new AtomicLong();
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                var authorization = executor.submit(() -> transaction.execute(status -> {
                    Long epoch = mapper.lockCurrentComputeEpoch(101L, 2L, "BTCUSDT", 9L, "node-a", 7L);
                    assertEquals(5L, epoch);
                    jdbc.update("UPDATE quant_strategy_hedge_round SET long_leg_status='DISPATCHING' WHERE id=101");
                    authorizationLocked.countDown();
                    await(allowAuthorizationCommit);
                    return epoch;
                }));
                assertTrue(authorizationLocked.await(5, TimeUnit.SECONDS), "authorization did not lock lease row");

                var release = executor.submit(() -> transaction.execute(status -> {
                    releaseConnectionId.set(jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class));
                    releaseStarted.countDown();
                    return mapper.release(2L, "BTCUSDT", "COMPUTE", 9L, "node-a");
                }));
                assertTrue(releaseStarted.await(5, TimeUnit.SECONDS));
                assertTrue(awaitMySqlLockWait(jdbc, releaseConnectionId.get(), 5, TimeUnit.SECONDS),
                    "lease release did not enter a MySQL row-lock wait");
                assertFalse(release.isDone(), "lease release must wait for the authorization transaction");

                allowAuthorizationCommit.countDown();
                assertEquals(5L, authorization.get(5, TimeUnit.SECONDS));
                assertEquals(1, release.get(5, TimeUnit.SECONDS));
                assertEquals("DISPATCHING", jdbc.queryForObject(
                    "SELECT long_leg_status FROM quant_strategy_hedge_round WHERE id=101", String.class));
                assertEquals(0L, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM quant_strategy_runtime_lease WHERE lease_until>NOW()", Long.class));
            } finally {
                allowAuthorizationCommit.countDown();
                executor.shutdownNow();
            }

            seed(jdbc, 102L, "ETHUSDT");
            assertEquals(1, transaction.<Integer>execute(status ->
                mapper.release(2L, "ETHUSDT", "COMPUTE", 9L, "node-a")).intValue());
            assertNull(transaction.execute(status ->
                mapper.lockCurrentComputeEpoch(102L, 2L, "ETHUSDT", 9L, "node-a", 7L)),
                "authorization must fail when release committed first");
        } finally {
            try (var connection = DriverManager.getConnection(baseUrl, username, password);
                 var statement = connection.createStatement()) {
                statement.execute("DROP DATABASE " + database);
            }
        }
    }

    private static void createSchema(JdbcTemplate jdbc) {
        jdbc.execute("""
            CREATE TABLE quant_strategy_runtime_lease (
              instance_id BIGINT NOT NULL, credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              lease_type VARCHAR(16) NOT NULL, scope_strategy_id BIGINT NOT NULL,
              owner_token VARCHAR(200) NOT NULL, lease_epoch BIGINT NOT NULL, lease_until DATETIME(6) NOT NULL,
              create_time DATETIME(6), update_time DATETIME(6),
              PRIMARY KEY (credential_id, symbol, lease_type, scope_strategy_id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_instance (
              id BIGINT PRIMARY KEY, credential_id BIGINT NOT NULL, strategy_id BIGINT NOT NULL
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_credential (
              id BIGINT PRIMARY KEY, del_flag INT NOT NULL, credential_runtime_version BIGINT NOT NULL
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_hedge_round (
              id BIGINT PRIMARY KEY, long_leg_status VARCHAR(32) NOT NULL
            ) ENGINE=InnoDB
            """);
    }

    private static void seed(JdbcTemplate jdbc, long instanceId, String symbol) {
        jdbc.update("INSERT IGNORE INTO quant_credential VALUES (2, 0, 7)");
        jdbc.update("INSERT INTO quant_strategy_instance VALUES (?, 2, 9)", instanceId);
        jdbc.update("""
            INSERT INTO quant_strategy_runtime_lease
            (instance_id, credential_id, symbol, lease_type, scope_strategy_id, owner_token,
             lease_epoch, lease_until, create_time, update_time)
            VALUES (?, 2, ?, 'COMPUTE', 9, 'node-a', 5, DATE_ADD(NOW(), INTERVAL 5 MINUTE), NOW(), NOW())
            """, instanceId, symbol);
        jdbc.update("INSERT INTO quant_strategy_hedge_round VALUES (?, 'NOT_STARTED')", instanceId);
    }

    private static StrategyRuntimeLeaseMapper mapper(DataSource dataSource) throws Exception {
        Configuration configuration = new Configuration();
        configuration.addMapper(StrategyRuntimeLeaseMapper.class);
        try (var input = Resources.getResourceAsStream("mapper/quant/StrategyRuntimeLeaseMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/StrategyRuntimeLeaseMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        var factory = new org.mybatis.spring.SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        return new org.mybatis.spring.SqlSessionTemplate(factory.getObject())
            .getMapper(StrategyRuntimeLeaseMapper.class);
    }

    private static String databaseUrl(String baseUrl, String database) {
        int query = baseUrl.indexOf('?');
        String suffix = query < 0 ? "" : baseUrl.substring(query);
        String address = query < 0 ? baseUrl : baseUrl.substring(0, query);
        int slash = address.lastIndexOf('/');
        if (slash < "jdbc:mysql://".length()) {
            throw new IllegalArgumentException("Invalid AIQUANT_MYSQL_URL");
        }
        return address.substring(0, slash + 1) + database + suffix;
    }

    private static boolean awaitMySqlLockWait(JdbcTemplate jdbc, long connectionId, long timeout, TimeUnit unit)
        throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            Long waiting = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM performance_schema.data_lock_waits w
                JOIN performance_schema.threads t
                  ON t.THREAD_ID=w.REQUESTING_THREAD_ID
                WHERE t.PROCESSLIST_ID=?
                """, Long.class, connectionId);
            if (waiting != null && waiting > 0) {
                return true;
            }
            Thread.sleep(10);
        }
        return false;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for test coordination");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while coordinating MySQL concurrency test", ex);
        }
    }
}
