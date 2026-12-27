package org.dromara.quant.reconcile;

import org.apache.ibatis.session.Configuration;
import org.dromara.quant.reconcile.mapper.LiveUserStreamLeaseMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Tag("mysql")
@EnabledIfEnvironmentVariable(named = "AIQUANT_MYSQL_URL", matches = ".+")
class LiveUserStreamLeaseMySqlIntegrationTest {
    private static DriverManagerDataSource source() {
        String url = System.getenv("AIQUANT_MYSQL_URL");
        if (url == null || !url.matches("(?i)^jdbc:mysql://[^/]+/aiquant_ci_test(?:\\?.*)?$")) {
            throw new IllegalStateException("MySQL integration tests must use the disposable aiquant_ci_test database only");
        }
        return new DriverManagerDataSource(url, System.getenv().getOrDefault("AIQUANT_MYSQL_USERNAME", "root"),
            System.getenv().getOrDefault("AIQUANT_MYSQL_PASSWORD", "only_for_ci"));
    }

    private static LiveUserStreamLeaseMapper mapper(DriverManagerDataSource source) throws Exception {
        var configuration = new Configuration();
        configuration.addMapper(LiveUserStreamLeaseMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver()
            .getResources("classpath*:mapper/quant/LiveUserStreamLeaseMapper.xml"));
        return new SqlSessionTemplate(java.util.Objects.requireNonNull(factory.getObject()))
            .getMapper(LiveUserStreamLeaseMapper.class);
    }

    private static void awaitLeaseRowLockWait(JdbcTemplate jdbc, Future<?> operation, String message) throws Exception {
        assertEquals(1, jdbc.queryForObject("SELECT @@performance_schema", Integer.class),
            "MySQL performance_schema must be enabled for deterministic row-lock assertions");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            assertFalse(operation.isDone(), message + " (operation completed before the lock wait was observed)");
            Integer waiting = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM performance_schema.data_lock_waits waits
                JOIN performance_schema.data_locks requested
                  ON requested.ENGINE = waits.ENGINE
                 AND requested.ENGINE_LOCK_ID = waits.REQUESTING_ENGINE_LOCK_ID
                WHERE requested.OBJECT_SCHEMA = DATABASE()
                  AND requested.OBJECT_NAME = 'quant_live_user_stream_lease'
                  AND requested.LOCK_STATUS = 'WAITING'
                """, Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(10L);
        }
        fail(message + " (timed out waiting for performance_schema.data_lock_waits)");
    }

    @Test
    void expiredLeaseTakeoverWaitsForPositionWriterTransactionAndFencesOldEpoch() throws Exception {
        var source = source();
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("DROP TABLE IF EXISTS quant_live_user_stream_lease");
        jdbc.execute("""
            CREATE TABLE quant_live_user_stream_lease (
              credential_id BIGINT NOT NULL,
              owner_token VARCHAR(96) NOT NULL,
              lease_epoch BIGINT NOT NULL DEFAULT 1,
              lease_until DATETIME(6) NOT NULL,
              PRIMARY KEY (credential_id)
            ) ENGINE=InnoDB
            """);
        jdbc.update("INSERT INTO quant_live_user_stream_lease (credential_id, owner_token, lease_epoch, lease_until) " +
            "VALUES (991, 'node-a', 5, DATE_ADD(NOW(6), INTERVAL 1 SECOND))");

        var mapper = mapper(source);
        var manager = new DataSourceTransactionManager(source);
        var transaction = new TransactionTemplate(manager);
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var writer = pool.submit(() -> transaction.execute(status -> {
                assertEquals(5L, mapper.lockOwnedEpoch(991L, "node-a", 5L));
                locked.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("writer release timed out");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return null;
            }));

            assertTrue(locked.await(5, TimeUnit.SECONDS));
            Thread.sleep(1_200L);
            var takeover = pool.submit(() -> mapper.acquireOrRenew(991L, "node-b", 60));
            awaitLeaseRowLockWait(jdbc, takeover,
                "lease takeover must wait while the position writer holds SELECT FOR UPDATE");

            release.countDown();
            writer.get(10, TimeUnit.SECONDS);
            assertEquals(1, takeover.get(10, TimeUnit.SECONDS));
        }

        assertEquals(6L, jdbc.queryForObject(
            "SELECT lease_epoch FROM quant_live_user_stream_lease WHERE credential_id=991", Long.class));
        assertEquals(0, mapper.acquireOrRenew(991L, "node-a", 60),
            "the former owner must not renew or reclaim the lease after another node takes over");
        assertNull(mapper.lockOwnedEpoch(991L, "node-a", 5L), "the former owner epoch must be fenced after takeover");
        assertEquals(6L, mapper.lockOwnedEpoch(991L, "node-b", 6L));

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        jdbc.update("INSERT INTO quant_live_user_stream_lease (credential_id, owner_token, lease_epoch, lease_until) " +
            "VALUES (992, 'node-c', 8, DATE_ADD(NOW(6), INTERVAL 60 SECOND))");
        var blockerLocked = new CountDownLatch(1);
        var releaseBlocker = new CountDownLatch(1);
        var blocker = pool.submit(() -> transaction.execute(status -> {
            jdbc.queryForObject("SELECT credential_id FROM quant_live_user_stream_lease WHERE credential_id=992 FOR UPDATE",
                Long.class);
            blockerLocked.countDown();
            try {
                if (!releaseBlocker.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("lease blocker release timed out");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
            jdbc.update("UPDATE quant_live_user_stream_lease SET lease_until=DATE_SUB(NOW(6), INTERVAL 1 SECOND) " +
                "WHERE credential_id=992");
            return null;
        }));
        assertTrue(blockerLocked.await(5, TimeUnit.SECONDS));
        var staleWriter = pool.submit(() -> transaction.execute(status -> {
            Long lockedEpoch = mapper.lockOwnedEpoch(992L, "node-c", 8L);
            return lockedEpoch != null && mapper.ownsEpochAfterLock(992L, "node-c", 8L) == 1;
        }));
        awaitLeaseRowLockWait(jdbc, staleWriter, "the writer must wait for the lease row lock");
        releaseBlocker.countDown();
        blocker.get(10, TimeUnit.SECONDS);
        assertFalse(Boolean.TRUE.equals(staleWriter.get(10, TimeUnit.SECONDS)),
            "an epoch that expired while waiting for the row lock must fail the post-lock validity check");

        jdbc.update("INSERT INTO quant_live_user_stream_lease (credential_id, owner_token, lease_epoch, lease_until) " +
            "VALUES (993, 'node-d', 3, DATE_ADD(NOW(6), INTERVAL 60 SECOND))");
        var releaseLocked = new CountDownLatch(1);
        var releaseWriter = new CountDownLatch(1);
        var writer = pool.submit(() -> transaction.execute(status -> {
                assertEquals(3L, mapper.lockOwnedEpoch(993L, "node-d", 3L));
                releaseLocked.countDown();
                try {
                    if (!releaseWriter.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("release writer timed out");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return null;
            }));
            assertTrue(releaseLocked.await(5, TimeUnit.SECONDS));
            var releaseFuture = pool.submit(() -> mapper.release(993L, "node-d"));
            awaitLeaseRowLockWait(jdbc, releaseFuture,
                "lease release must wait for an active position writer transaction");
            releaseWriter.countDown();
            writer.get(10, TimeUnit.SECONDS);
            assertEquals(1, releaseFuture.get(10, TimeUnit.SECONDS));
            assertFalse(Boolean.TRUE.equals(transaction.execute(status -> {
                Long lockedEpoch = mapper.lockOwnedEpoch(993L, "node-d", 3L);
                return lockedEpoch != null && mapper.ownsEpochAfterLock(993L, "node-d", 3L) == 1;
            })), "a released lease must reject the former owner's subsequent position snapshot write");
        }
    }
}
