package org.dromara.quant.execution;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.sql.DataSource;
import java.io.InputStream;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class ManualCloseReservationMySqlIntegrationTest {
    private static final long RECORD_ID = 998877665544332211L;
    private static final long CREDENTIAL_ID = 998877665544332212L;
    private static final long STRATEGY_ID = 998877665544332213L;
    private static final long INSTANCE_ID = 998877665544332214L;
    private static final long POSITION_ID = 998877665544332215L;

    private DataSource dataSource;
    private SqlSessionFactory sessionFactory;
    private boolean executionTableCreatedByTest;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new UnpooledDataSource("com.mysql.cj.jdbc.Driver", System.getenv("QUANT_MYSQL_URL"),
            System.getenv("QUANT_MYSQL_USER"), System.getenv("QUANT_MYSQL_PASSWORD"));
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            try (var result = statement.executeQuery("SELECT 1 FROM information_schema.tables "
                + "WHERE table_schema=DATABASE() AND table_name='quant_execution_record'")) {
                executionTableCreatedByTest = !result.next();
            }
            if (executionTableCreatedByTest) {
                statement.execute("""
                    CREATE TABLE quant_execution_record (
                        id BIGINT NOT NULL,
                        credential_id BIGINT NOT NULL,
                        strategy_id BIGINT NULL,
                        strategy_instance_id BIGINT NULL,
                        position_id BIGINT NULL,
                        position_cycle_key VARCHAR(36) NULL,
                        target_quantity DECIMAL(32,16) NULL,
                        requested_by BIGINT NULL,
                        claim_token VARCHAR(64) NULL,
                        claim_until DATETIME NULL,
                        operation_type VARCHAR(20) NOT NULL,
                        symbol VARCHAR(32) NOT NULL,
                        idempotency_key VARCHAR(128) NOT NULL,
                        client_order_id VARCHAR(128) NOT NULL,
                        exchange_order_id BIGINT NULL,
                        execution_status VARCHAR(20) NOT NULL,
                        exchange_order_status VARCHAR(30) NULL,
                        error_message VARCHAR(2000) NULL,
                        created_at DATETIME NOT NULL,
                        recovery_attempts INT NOT NULL DEFAULT 0,
                        last_recovery_at DATETIME NULL,
                        paper_settled CHAR(1) NOT NULL DEFAULT '0',
                        updated_at DATETIME NOT NULL,
                        PRIMARY KEY (id),
                        UNIQUE KEY uk_quant_execution_idempotency (credential_id,idempotency_key),
                        KEY idx_quant_execution_status (execution_status,updated_at),
                        KEY idx_quant_execution_pending (execution_status,created_at),
                        KEY idx_quant_execution_strategy_instance (strategy_instance_id,created_at),
                        KEY idx_quant_execution_cycle_lookup (credential_id,symbol,exchange_order_id,operation_type)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
                    """);
            }
            statement.executeUpdate("DELETE FROM quant_execution_record WHERE id=" + RECORD_ID);
            statement.executeUpdate("""
                INSERT INTO quant_execution_record
                    (id, credential_id, strategy_id, strategy_instance_id, position_id, position_cycle_key,
                     target_quantity, operation_type, symbol, idempotency_key, client_order_id,
                     execution_status, created_at, recovery_attempts, paper_settled, updated_at)
                VALUES (%d, %d, %d, %d, %d, 'manual-close-cycle', 0.25, 'CLOSE', 'BTCUSDT',
                    'manual-close-mysql-idempotency', 'manual-close-mysql-client', 'RESERVED',
                    UTC_TIMESTAMP(), 0, '0', UTC_TIMESTAMP())
                """.formatted(RECORD_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, POSITION_ID));
        }
        var configuration = new org.apache.ibatis.session.Configuration(
            new Environment("manual-close-reservation-mysql-test", new JdbcTransactionFactory(), dataSource));
        try (InputStream xml = getClass().getClassLoader().getResourceAsStream("mapper/quant/QuantExecutionRecordMapper.xml")) {
            if (xml == null) throw new IllegalStateException("未找到 QuantExecutionRecordMapper.xml");
            new XMLMapperBuilder(xml, configuration, "mapper/quant/QuantExecutionRecordMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        sessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (dataSource != null) {
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM quant_execution_record WHERE id=" + RECORD_ID);
                if (executionTableCreatedByTest) {
                    statement.execute("DROP TABLE quant_execution_record");
                }
            }
        }
    }

    @Test
    void concurrentMysqlClaimsAllowOnlyOneRuntimeToOwnReservation() throws Exception {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> claimAfterBarrier("runtime-claim-a", now, now.plusMinutes(2), ready, start));
            var second = executor.submit(() -> claimAfterBarrier("runtime-claim-b", now, now.plusMinutes(2), ready, start));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(1, (first.get(10, TimeUnit.SECONDS) ? 1 : 0) + (second.get(10, TimeUnit.SECONDS) ? 1 : 0));
        } finally {
            executor.shutdownNow();
        }
        try (SqlSession session = sessionFactory.openSession(true);
             var result = session.getConnection().createStatement().executeQuery(
                 "SELECT claim_token, execution_status FROM quant_execution_record WHERE id=" + RECORD_ID)) {
            assertTrue(result.next());
            assertTrue("runtime-claim-a".equals(result.getString(1) == null ? "" : result.getString(1))
                || "runtime-claim-b".equals(result.getString(1)));
            assertEquals("RESERVED", result.getString(2));
        }
    }

    @Test
    void mysqlClaimCanBeRetakenOnlyAfterPreviousLeaseExpires() throws Exception {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        assertTrue(claim("runtime-claim-first", now, now.plusMinutes(2)));
        assertEquals(0, claim("runtime-claim-second", now.plusSeconds(1), now.plusMinutes(2)) ? 1 : 0);
        assertTrue(claim("runtime-claim-second", now.plusMinutes(3), now.plusMinutes(5)));
        try (SqlSession session = sessionFactory.openSession(true);
             var result = session.getConnection().createStatement().executeQuery(
                 "SELECT claim_token, execution_status FROM quant_execution_record WHERE id=" + RECORD_ID)) {
            assertTrue(result.next());
            assertEquals("runtime-claim-second", result.getString(1));
            assertEquals("RESERVED", result.getString(2));
        }
    }

    @Test
    void mysqlClaimCanRecoverReservationWithTokenButMissingLease() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE quant_execution_record SET claim_token='orphaned-token', claim_until=NULL "
                + "WHERE id=" + RECORD_ID);
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        assertTrue(claim("runtime-claim-recovered", now, now.plusMinutes(2)));
        try (SqlSession session = sessionFactory.openSession(true);
             var result = session.getConnection().createStatement().executeQuery(
                 "SELECT claim_token, execution_status FROM quant_execution_record WHERE id=" + RECORD_ID)) {
            assertTrue(result.next());
            assertEquals("runtime-claim-recovered", result.getString(1));
            assertEquals("RESERVED", result.getString(2));
        }
    }

    @Test
    void mysqlRecoveryScanMatchesClaimLeaseEligibility() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE quant_execution_record SET claim_token='active-token', "
                + "claim_until=UTC_TIMESTAMP() + INTERVAL 2 MINUTE WHERE id=" + RECORD_ID);
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            assertTrue(session.getMapper(QuantExecutionRecordMapper.class)
                .findReservedManualCloses(List.of(INSTANCE_ID), LocalDateTime.now(ZoneOffset.UTC), 100).isEmpty());
        }

        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE quant_execution_record SET claim_until=NULL WHERE id=" + RECORD_ID);
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            var records = session.getMapper(QuantExecutionRecordMapper.class)
                .findReservedManualCloses(List.of(INSTANCE_ID), LocalDateTime.now(ZoneOffset.UTC), 100);
            assertEquals(1, records.size());
            assertEquals(RECORD_ID, records.getFirst().getId());
        }

        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE quant_execution_record SET claim_until=UTC_TIMESTAMP() - INTERVAL 1 SECOND "
                + "WHERE id=" + RECORD_ID);
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            var records = session.getMapper(QuantExecutionRecordMapper.class)
                .findReservedManualCloses(List.of(INSTANCE_ID), LocalDateTime.now(ZoneOffset.UTC), 100);
            assertEquals(1, records.size());
            assertEquals(RECORD_ID, records.getFirst().getId());
        }
    }

    @Test
    void expiredRuntimeCannotPromoteAfterAnotherRuntimeReclaimsReservation() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        assertTrue(claim("runtime-claim-old", now, now.plusMinutes(2)));
        assertTrue(claim("runtime-claim-new", now.plusMinutes(3), now.plusMinutes(5)));

        assertEquals(0, promote("runtime-claim-old", now.plusMinutes(3)));
        assertEquals(1, promote("runtime-claim-new", now.plusMinutes(3)));
        try (SqlSession session = sessionFactory.openSession(true);
             var result = session.getConnection().createStatement().executeQuery(
                 "SELECT execution_status, claim_token, claim_until FROM quant_execution_record WHERE id=" + RECORD_ID)) {
            assertTrue(result.next());
            assertEquals("PENDING", result.getString(1));
            assertNull(result.getString(2));
            assertNull(result.getTimestamp(3));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Test
    void mysqlCanFailOnlyAnUnpromotedReservedCloseAndReleasesItsClaim() throws Exception {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        assertTrue(claim("runtime-claim-fail", now, now.plusMinutes(2)));

        try (SqlSession session = sessionFactory.openSession(true)) {
            int failed = session.getMapper(QuantExecutionRecordMapper.class).failReservedManualClose(
                RECORD_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, "BTCUSDT", POSITION_ID,
                "manual-close-cycle", new BigDecimal("0.25"), "manual-close-mysql-idempotency",
                "manual-close-mysql-client", "runtime-claim-fail", "预检发现持仓数量变化，未发送", now.plusSeconds(1));
            assertEquals(1, failed);
        }
        assertEquals(0, promote("runtime-claim-fail", now.plusSeconds(2)));

        try (SqlSession session = sessionFactory.openSession(true);
             var result = session.getConnection().createStatement().executeQuery(
                 "SELECT execution_status, claim_token, claim_until, exchange_order_id, error_message "
                     + "FROM quant_execution_record WHERE id=" + RECORD_ID)) {
            assertTrue(result.next());
            assertEquals("FAILED", result.getString(1));
            assertNull(result.getString(2));
            assertNull(result.getTimestamp(3));
            assertNull(result.getObject(4));
            assertEquals("预检发现持仓数量变化，未发送", result.getString(5));
        }
    }

    private int failReserved(String token, LocalDateTime now) {
        try (SqlSession session = sessionFactory.openSession(true)) {
            return session.getMapper(QuantExecutionRecordMapper.class).failReservedManualClose(
                RECORD_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, "BTCUSDT", POSITION_ID,
                "manual-close-cycle", new BigDecimal("0.25"), "manual-close-mysql-idempotency",
                "manual-close-mysql-client", token, "预检发现持仓数量变化，未发送", now);
        }
    }

    private int promote(String token, LocalDateTime now) {
        try (SqlSession session = sessionFactory.openSession(true)) {
            return session.getMapper(QuantExecutionRecordMapper.class).promoteReservedManualClose(
                RECORD_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, "BTCUSDT", POSITION_ID,
                "manual-close-cycle", new BigDecimal("0.25"), "manual-close-mysql-idempotency",
                "manual-close-mysql-client", token, now);
        }
    }

    private boolean claimAfterBarrier(String token, LocalDateTime now, LocalDateTime until,
                                      CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("并发领取测试启动超时");
        return claim(token, now, until);
    }

    private boolean claim(String token, LocalDateTime now, LocalDateTime until) {
        try (SqlSession session = sessionFactory.openSession(true)) {
            return session.getMapper(QuantExecutionRecordMapper.class).claimReservedManualClose(
                RECORD_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, "BTCUSDT", POSITION_ID,
                "manual-close-cycle", new BigDecimal("0.25"), "manual-close-mysql-idempotency",
                "manual-close-mysql-client", token, now, until) == 1;
        }
    }
}
