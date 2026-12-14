package org.dromara.quant.protection;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.session.Configuration;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.mapper.ProtectionTargetMapper;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.DriverManager;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
class ProtectionTargetMySqlConcurrencyTest {

    @Test
    void concurrentCoordinatorsAcquireOneProtectionTargetLeaseOnMysql() throws Exception {
        String baseUrl = System.getenv("AIQUANT_MYSQL_URL");
        String username = System.getenv("AIQUANT_MYSQL_USERNAME");
        String password = System.getenv("AIQUANT_MYSQL_PASSWORD");
        org.junit.jupiter.api.Assumptions.assumeTrue(
            baseUrl != null && username != null && password != null,
            "MySQL integration environment is not configured");

        String database = "aiquant_protection_lock_" + UUID.randomUUID().toString().replace("-", "");
        String databaseUrl = databaseUrl(baseUrl, database);
        try (var connection = DriverManager.getConnection(baseUrl, username, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }

        try {
            DataSource dataSource = new DriverManagerDataSource(databaseUrl, username, password);
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            jdbc.execute("""
                CREATE TABLE quant_protection_target (
                  target_key VARCHAR(64) NOT NULL PRIMARY KEY,
                  credential_id BIGINT NOT NULL,
                  position_id BIGINT NOT NULL,
                  position_cycle_key VARCHAR(36) NOT NULL,
                  position_side VARCHAR(8) NOT NULL,
                  protection_type VARCHAR(24) NOT NULL,
                  target_version BIGINT NOT NULL DEFAULT 0,
                  step_index INT NOT NULL DEFAULT 0,
                  confirmed_step INT NOT NULL DEFAULT 0,
                  quantity DECIMAL(20,8),
                  trigger_price DECIMAL(20,8),
                  order_type VARCHAR(32),
                  current_order_id BIGINT,
                  pending_order_id BIGINT,
                  previous_order_id BIGINT,
                  owner_token VARCHAR(36),
                  lease_until DATETIME(6),
                  updated_at DATETIME(6) NOT NULL,
                  UNIQUE KEY uk_quant_protection_target_cycle
                    (credential_id, position_cycle_key, position_side, protection_type)
                ) ENGINE=InnoDB
                """);
            var mapper = mapper(dataSource);
            var transactionManager = new DataSourceTransactionManager(dataSource);
            var first = new ProtectionTargetCoordinator(mapper, transactionManager);
            var second = new ProtectionTargetCoordinator(mapper, transactionManager);
            var position = new QuantPosition();
            position.setId(101L);
            position.setPositionSide("LONG");
            position.setProtectionCycleKey(UUID.randomUUID().toString());

            var pool = Executors.newFixedThreadPool(2);
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            var attempted = new CountDownLatch(2);
            var release = new CountDownLatch(1);
            var acquired = new AtomicInteger();
            try {
                var firstAttempt = pool.submit(() -> acquire(first, position, ready, start, attempted, release, acquired));
                var secondAttempt = pool.submit(() -> acquire(second, position, ready, start, attempted, release, acquired));

                assertTrue(ready.await(5, TimeUnit.SECONDS));
                start.countDown();
                assertTrue(attempted.await(10, TimeUnit.SECONDS));
                assertEquals(1, acquired.get(), "同一保护目标在 MySQL 中只能有一个租约持有者");
                assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM quant_protection_target WHERE owner_token IS NOT NULL AND lease_until>CURRENT_TIMESTAMP",
                    Integer.class));
                release.countDown();
                assertNotEquals(firstAttempt.get(5, TimeUnit.SECONDS), secondAttempt.get(5, TimeUnit.SECONDS));
            } finally {
                release.countDown();
                pool.shutdownNow();
            }

            jdbc.execute("""
                CREATE TABLE test_protection_order (
                  id BIGINT NOT NULL PRIMARY KEY,
                  client_id VARCHAR(64) NOT NULL
                ) ENGINE=InnoDB
                """);
            jdbc.execute("""
                ALTER TABLE quant_protection_target
                ADD CONSTRAINT reject_test_pending_order CHECK (pending_order_id IS NULL OR pending_order_id <> 701)
                """);
            var rollbackPosition = new QuantPosition();
            rollbackPosition.setId(103L);
            rollbackPosition.setPositionSide("LONG");
            rollbackPosition.setProtectionCycleKey(UUID.randomUUID().toString());
            try (var rollbackLease = first.acquire(1L, rollbackPosition, "HARD_STOP")) {
                var candidate = new QuantProtectionOrder();
                candidate.setId(701L);
                candidate.setQuantity(new java.math.BigDecimal("1"));
                candidate.setStopPrice(new java.math.BigDecimal("100"));
                candidate.setOrderType("STOP_MARKET");
                assertThrows(RuntimeException.class, () -> rollbackLease.prepare(candidate, 0, null,
                    row -> jdbc.update("INSERT INTO test_protection_order VALUES (?, ?)", row.getId(), "client-701")));
                assertEquals(0, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM test_protection_order WHERE id=701", Integer.class));
                assertEquals(0L, rollbackLease.state().version());
                assertNull(rollbackLease.state().pendingOrderId());
            }

            var stalePosition = new QuantPosition();
            stalePosition.setId(102L);
            stalePosition.setPositionSide("LONG");
            stalePosition.setProtectionCycleKey(UUID.randomUUID().toString());
            var staleOwner = first.acquire(1L, stalePosition, "HARD_STOP");
            jdbc.update("""
                UPDATE quant_protection_target
                SET target_version=1,current_order_id=501,lease_until=DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 1 SECOND)
                WHERE target_key=?
                """, targetKey(1L, stalePosition, "HARD_STOP"));
            var newOwner = second.acquire(1L, stalePosition, "HARD_STOP");
            var terminalOrder = new QuantProtectionOrder();
            terminalOrder.setId(501L);
            terminalOrder.setTargetVersion(0L);

            assertThrows(IllegalStateException.class, () -> staleOwner.confirmed(terminalOrder, 1));
            assertThrows(IllegalStateException.class, () -> newOwner.confirmed(terminalOrder, 1),
                "新租约持有者也不能确认旧目标版本的订单");
            assertThrows(IllegalStateException.class, () -> staleOwner.markOrderTerminal(terminalOrder));
            assertEquals(501L, jdbc.queryForObject(
                "SELECT current_order_id FROM quant_protection_target WHERE position_id=102", Long.class));
            String replacementOwner = jdbc.queryForObject(
                "SELECT owner_token FROM quant_protection_target WHERE position_id=102", String.class);
            assertNotNull(replacementOwner);
            staleOwner.close();
            assertEquals(replacementOwner, jdbc.queryForObject(
                "SELECT owner_token FROM quant_protection_target WHERE position_id=102", String.class));
            newOwner.close();
        } finally {
            try (var connection = DriverManager.getConnection(baseUrl, username, password);
                 var statement = connection.createStatement()) {
                statement.execute("DROP DATABASE " + database);
            }
        }
    }

    private static String targetKey(Long credentialId, QuantPosition position, String type) throws Exception {
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        return java.util.HexFormat.of().formatHex(digest.digest((credentialId + ":"
            + position.getProtectionCycleKey() + ":" + position.getPositionSide() + ":" + type)
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private static boolean acquire(ProtectionTargetCoordinator coordinator, QuantPosition position,
                                   CountDownLatch ready, CountDownLatch start, CountDownLatch attempted,
                                   CountDownLatch release, AtomicInteger acquired) throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Timed out waiting to start concurrent acquisition");
        }
        try (var lease = coordinator.acquire(1L, position, "HARD_STOP")) {
            acquired.incrementAndGet();
            attempted.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting to release protection target lease");
            }
            return true;
        } catch (IllegalStateException leaseUnavailable) {
            if (!"保护目标正在同步，等待原目标恢复".equals(leaseUnavailable.getMessage())) {
                throw leaseUnavailable;
            }
            attempted.countDown();
            return false;
        }
    }

    private static ProtectionTargetMapper mapper(DataSource dataSource) throws Exception {
        Configuration configuration = new Configuration();
        configuration.addMapper(ProtectionTargetMapper.class);
        try (var input = Resources.getResourceAsStream("mapper/quant/ProtectionTargetMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/ProtectionTargetMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        var factory = new org.mybatis.spring.SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        return new org.mybatis.spring.SqlSessionTemplate(factory.getObject()).getMapper(ProtectionTargetMapper.class);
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
}
