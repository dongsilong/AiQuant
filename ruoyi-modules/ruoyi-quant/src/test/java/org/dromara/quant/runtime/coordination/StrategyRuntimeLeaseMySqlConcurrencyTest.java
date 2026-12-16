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
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

public class StrategyRuntimeLeaseMySqlConcurrencyTest {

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

    @Test
    void leaseOwnershipIsEnforcedAcrossIndependentJvmProcesses() throws Exception {
        String baseUrl = System.getenv("AIQUANT_MYSQL_URL");
        String username = System.getenv("AIQUANT_MYSQL_USERNAME");
        String password = System.getenv("AIQUANT_MYSQL_PASSWORD");
        org.junit.jupiter.api.Assumptions.assumeTrue(
            baseUrl != null && username != null && password != null,
            "MySQL integration environment is not configured");

        String database = "aiquant_lease_nodes_" + UUID.randomUUID().toString().replace("-", "");
        String databaseUrl = databaseUrl(baseUrl, database);
        try (var connection = DriverManager.getConnection(baseUrl, username, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }

        Process authorization = null;
        Process release = null;
        Process staleNode = null;
        try {
            DataSource dataSource = new DriverManagerDataSource(databaseUrl, username, password);
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            createSchema(jdbc);
            seed(jdbc, 201L, "BTCUSDT");

            authorization = startNodeProcess("authorize-hold", databaseUrl, username, password, "201", "BTCUSDT", "node-a");
            BufferedReader authorizationOutput = new BufferedReader(
                new InputStreamReader(authorization.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("LOCKED", readLine(authorizationOutput), "node A must lock the compute lease");

            release = startNodeProcess("release", databaseUrl, username, password, "201", "BTCUSDT", "node-a");
            BufferedReader releaseOutput = new BufferedReader(
                new InputStreamReader(release.getInputStream(), StandardCharsets.UTF_8));
            String waiting = readLine(releaseOutput);
            assertTrue(waiting != null && waiting.startsWith("WAITING:"), "node B must start lease release");
            long releaseConnectionId = Long.parseLong(waiting.substring("WAITING:".length()));
            assertTrue(awaitMySqlLockWait(jdbc, releaseConnectionId, 5, TimeUnit.SECONDS),
                "independent JVM release must wait on node A's MySQL row lock");
            assertTrue(release.isAlive(), "node B must not release the lease before node A commits");

            try (OutputStreamWriter input = new OutputStreamWriter(authorization.getOutputStream(), StandardCharsets.UTF_8)) {
                input.write("\n");
                input.flush();
            }
            assertTrue(authorization.waitFor(10, TimeUnit.SECONDS), "node A did not finish");
            assertEquals(0, authorization.exitValue(), "node A process failed");
            assertEquals("COMMITTED", readLine(authorizationOutput));

            assertTrue(release.waitFor(10, TimeUnit.SECONDS), "node B did not finish");
            assertEquals(0, release.exitValue(), "node B process failed");
            assertEquals("RELEASED:1", readLine(releaseOutput));

            jdbc.update("""
                UPDATE quant_strategy_runtime_lease
                SET owner_token='node-b', lease_epoch=lease_epoch+1,
                    lease_until=DATE_ADD(NOW(), INTERVAL 5 MINUTE)
                WHERE credential_id=2 AND symbol='BTCUSDT'
                  AND lease_type='COMPUTE' AND scope_strategy_id=9
                """);
            staleNode = startNodeProcess("authorize-once", databaseUrl, username, password, "201", "BTCUSDT", "node-a");
            try (BufferedReader staleOutput = new BufferedReader(
                new InputStreamReader(staleNode.getInputStream(), StandardCharsets.UTF_8))) {
                assertTrue(staleNode.waitFor(10, TimeUnit.SECONDS), "stale node check did not finish");
                assertEquals(0, staleNode.exitValue(), "stale node process failed");
                assertEquals("DENIED", readLine(staleOutput),
                    "old node must be denied after lease ownership transfers to node B");
            }
        } finally {
            if (authorization != null && authorization.isAlive()) {
                authorization.destroyForcibly();
            }
            if (release != null && release.isAlive()) {
                release.destroyForcibly();
            }
            if (staleNode != null && staleNode.isAlive()) {
                staleNode.destroyForcibly();
            }
            try (var connection = DriverManager.getConnection(baseUrl, username, password);
                 var statement = connection.createStatement()) {
                statement.execute("DROP DATABASE " + database);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        String url = System.getenv("AIQUANT_MYSQL_URL");
        String username = System.getenv("AIQUANT_MYSQL_USERNAME");
        String password = System.getenv("AIQUANT_MYSQL_PASSWORD");
        long instanceId = Long.parseLong(args[1]);
        String symbol = args[2];
        String ownerToken = args[3];

        DataSource dataSource = new DriverManagerDataSource(url, username, password);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        StrategyRuntimeLeaseMapper mapper = mapper(dataSource);
        TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

        if ("authorize-hold".equals(mode)) {
            transaction.execute(status -> {
                Long epoch = mapper.lockCurrentComputeEpoch(instanceId, 2L, symbol, 9L, ownerToken, 7L);
                if (epoch == null) {
                    System.out.println("DENIED");
                    System.out.flush();
                    return null;
                }
                jdbc.update("UPDATE quant_strategy_hedge_round SET long_leg_status='DISPATCHING' WHERE id=?", instanceId);
                System.out.println("LOCKED");
                System.out.flush();
                try {
                    if (System.in.read() < 0) {
                        throw new IllegalStateException("Parent process closed authorization input");
                    }
                } catch (java.io.IOException ex) {
                    throw new IllegalStateException("Unable to await parent process", ex);
                }
                return epoch;
            });
            System.out.println("COMMITTED");
            return;
        }
        if ("release".equals(mode)) {
            Integer released = transaction.execute(status -> {
                Long connectionId = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
                System.out.println("WAITING:" + connectionId);
                System.out.flush();
                return mapper.release(2L, symbol, "COMPUTE", 9L, ownerToken);
            });
            System.out.println("RELEASED:" + released);
            return;
        }
        if ("authorize-once".equals(mode)) {
            Long epoch = transaction.execute(status ->
                mapper.lockCurrentComputeEpoch(instanceId, 2L, symbol, 9L, ownerToken, 7L));
            System.out.println(epoch == null ? "DENIED" : "AUTHORIZED");
            return;
        }
        throw new IllegalArgumentException("Unknown node process mode: " + mode);
    }

    private static Process startNodeProcess(String mode, String url, String username, String password,
                                            String instanceId, String symbol, String ownerToken) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder process = new ProcessBuilder(java, "-cp", classpath,
            StrategyRuntimeLeaseMySqlConcurrencyTest.class.getName(), mode, instanceId, symbol, ownerToken);
        process.environment().put("AIQUANT_MYSQL_URL", url);
        process.environment().put("AIQUANT_MYSQL_USERNAME", username);
        process.environment().put("AIQUANT_MYSQL_PASSWORD", password);
        process.redirectErrorStream(true);
        return process.start();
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
        factory.afterPropertiesSet();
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

    private static String readLine(BufferedReader reader) throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return reader.readLine();
            } catch (java.io.IOException ex) {
                throw new java.util.concurrent.CompletionException(ex);
            }
        }).get(10, TimeUnit.SECONDS);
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
