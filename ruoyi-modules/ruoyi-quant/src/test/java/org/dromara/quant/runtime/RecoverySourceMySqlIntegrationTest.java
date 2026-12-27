package org.dromara.quant.runtime;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class RecoverySourceMySqlIntegrationTest {

    private SqlSessionFactory sessionFactory;
    private DataSource dataSource;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new UnpooledDataSource("com.mysql.cj.jdbc.Driver",
            System.getenv("QUANT_MYSQL_URL"),
            System.getenv("QUANT_MYSQL_USER"),
            System.getenv("QUANT_MYSQL_PASSWORD"));
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            for (String[] column : new String[][] {
                {"status", "VARCHAR(20)"},
                {"position_qty", "DECIMAL(30, 8)"},
                {"position_id", "BIGINT"},
                {"position_cycle_key", "VARCHAR(100)"}
            }) {
                boolean exists;
                try (var result = statement.executeQuery("SELECT 1 FROM information_schema.columns "
                    + "WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state' "
                    + "AND column_name='" + column[0] + "'")) {
                    exists = result.next();
                }
                if (!exists) {
                    statement.execute("ALTER TABLE quant_strategy_position_state ADD COLUMN "
                        + column[0] + " " + column[1]);
                }
            }
            statement.executeUpdate("DELETE FROM quant_strategy_position_state WHERE id=2");
            statement.executeUpdate("""
                INSERT INTO quant_strategy_position_state
                    (id, instance_id, recovery_required, unsafe_recovery, updated_at)
                VALUES (2, 2, '0', '0', CURRENT_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE recovery_required='0', unsafe_recovery='0',
                    other_recovery_required='0', other_unsafe_recovery='0',
                    protection_recovery_required='0', protection_unsafe_recovery='0'
                """);
        }
        var configuration = new org.apache.ibatis.session.Configuration(
            new Environment("recovery-source-mysql-test", new JdbcTransactionFactory(), dataSource));
        try (InputStream mapperXml = getClass().getClassLoader()
            .getResourceAsStream("mapper/quant/QuantStrategyPositionStateMapper.xml")) {
            if (mapperXml == null) throw new IllegalStateException("未找到 QuantStrategyPositionStateMapper.xml");
            new XMLMapperBuilder(mapperXml, configuration, "mapper/quant/QuantStrategyPositionStateMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        sessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    @Test
    void migrationBackfillsLegacyAggregateFlagsIntoOrdinarySource() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("""
                 SELECT other_recovery_required, other_unsafe_recovery,
                        protection_recovery_required, protection_unsafe_recovery,
                        recovery_required, unsafe_recovery
                 FROM quant_strategy_position_state WHERE id=1
                 """)) {
            assertTrue(result.next(), "迁移前的历史恢复记录必须保留");
            assertEquals("1", result.getString(1));
            assertEquals("1", result.getString(2));
            assertEquals("0", result.getString(3));
            assertEquals("0", result.getString(4));
            assertEquals("1", result.getString(5));
            assertEquals("1", result.getString(6));
        }
    }

    @Test
    void concurrentMysqlUpdatesPreserveBothRecoverySourcesAndAggregateGates() throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var ordinary = executor.submit(() -> updateAfterBarrier(ready, start, true));
            var protection = executor.submit(() -> updateAfterBarrier(ready, start, false));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(1, ordinary.get(10, TimeUnit.SECONDS));
            assertEquals(1, protection.get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("""
                 SELECT other_recovery_required, other_unsafe_recovery,
                        protection_recovery_required, protection_unsafe_recovery,
                        recovery_required, unsafe_recovery
                 FROM quant_strategy_position_state WHERE id=2
                 """)) {
            assertTrue(result.next());
            assertEquals("1", result.getString(1));
            assertEquals("1", result.getString(2));
            assertEquals("1", result.getString(3));
            assertEquals("1", result.getString(4));
            assertEquals("1", result.getString(5));
            assertEquals("1", result.getString(6));
        }
    }

    @Test
    void concurrentProtectionCleanupCasCanBeClaimedByOnlyOneNode() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                UPDATE quant_strategy_position_state
                SET status='CLOSED', position_qty=0, position_id=10, position_cycle_key='cycle-concurrent',
                    leg_key='LONG', other_recovery_required='0', other_unsafe_recovery='0',
                    protection_recovery_required='1', protection_unsafe_recovery='0',
                    recovery_required='1', unsafe_recovery='0',
                    updated_at='2000-01-01 00:00:00.000000'
                WHERE id=2
                """);
        }
        java.time.LocalDateTime snapshot;
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("SELECT updated_at FROM quant_strategy_position_state WHERE id=2")) {
            assertTrue(result.next());
            snapshot = result.getObject(1, java.time.LocalDateTime.class);
        }

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        int first;
        int second;
        try {
            var nodeA = executor.submit(() -> clearProtectionAfterBarrier(ready, start, snapshot));
            var nodeB = executor.submit(() -> clearProtectionAfterBarrier(ready, start, snapshot));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            first = nodeA.get(10, TimeUnit.SECONDS);
            second = nodeB.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        assertEquals(1, first + second, "same closed-cycle snapshot can be cleared by only one concurrent node");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("""
                 SELECT status, position_qty, protection_recovery_required, recovery_required
                 FROM quant_strategy_position_state WHERE id=2
                 """)) {
            assertTrue(result.next());
            assertEquals("CLOSED", result.getString(1));
            assertEquals(0, result.getBigDecimal(2).compareTo(java.math.BigDecimal.ZERO));
            assertEquals("0", result.getString(3));
            assertEquals("0", result.getString(4));
        }
    }

    private int clearProtectionAfterBarrier(CountDownLatch ready, CountDownLatch start,
            java.time.LocalDateTime snapshot) throws Exception {
        ready.countDown();
        assertTrue(start.await(5, TimeUnit.SECONDS));
        try (SqlSession session = sessionFactory.openSession(true)) {
            return session.getMapper(QuantStrategyPositionStateMapper.class)
                .clearProtectionRecoveryStateIfUnchanged(2L, 10L, "cycle-concurrent", snapshot, 0L);
        }
    }

    private int updateAfterBarrier(CountDownLatch ready, CountDownLatch start, boolean ordinary) throws Exception {
        ready.countDown();
        assertTrue(start.await(5, TimeUnit.SECONDS));
        try (SqlSession session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyPositionStateMapper.class);
            return ordinary
                ? mapper.updateOtherRecoveryState(2L, true, true)
                : mapper.updateProtectionRecoveryState(2L, true, true);
        }
    }

    @Test
    void mysqlProtectionRecoveryClearRejectsStalePositionSnapshot() throws Exception {
        java.time.LocalDateTime staleSnapshot = java.time.LocalDateTime.of(2000, 1, 1, 0, 0);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                UPDATE quant_strategy_position_state
                SET status='CLOSED', position_qty=0, position_id=10, position_cycle_key='cycle-a',
                    other_recovery_required='0', other_unsafe_recovery='0',
                    protection_recovery_required='0', protection_unsafe_recovery='0',
                    recovery_required='0', unsafe_recovery='0',
                    updated_at='2000-01-01 00:00:00.000000'
                WHERE id=2
                """);
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyPositionStateMapper.class);
            assertEquals(1, mapper.updateProtectionRecoveryState(2L, true, true));
            assertEquals(0, mapper.clearProtectionRecoveryStateIfUnchanged(2L, 10L, "cycle-a", staleSnapshot, 0L));
        }
        java.time.LocalDateTime currentSnapshot;
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("SELECT updated_at FROM quant_strategy_position_state WHERE id=2")) {
            assertTrue(result.next());
            currentSnapshot = result.getObject(1, java.time.LocalDateTime.class);
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyPositionStateMapper.class);
            assertEquals(1, mapper.clearProtectionRecoveryStateIfUnchanged(2L, 10L, "cycle-a", currentSnapshot, 1L));
        }
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("""
                 SELECT protection_recovery_required, protection_unsafe_recovery, recovery_required, unsafe_recovery
                 FROM quant_strategy_position_state WHERE id=2
                 """)) {
            assertTrue(result.next());
            assertEquals("0", result.getString(1));
            assertEquals("0", result.getString(2));
            assertEquals("0", result.getString(3));
            assertEquals("0", result.getString(4));
        }
    }

    @Test
    void sameSecondProtectionReassertionInvalidatesOlderCleanupAndOnlyOneCleanupCanWin() throws Exception {
        try (SqlSession session = sessionFactory.openSession(true);
             Statement statement = session.getConnection().createStatement()) {
            statement.execute("SET timestamp=1798130400");
            statement.executeUpdate("UPDATE quant_strategy_position_state SET status='CLOSED', position_qty=0, position_id=10, "
                + "position_cycle_key='same-second', protection_recovery_required='1', recovery_required='1', "
                + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=2");
            java.time.LocalDateTime stamp;
            try (var row = statement.executeQuery("SELECT updated_at FROM quant_strategy_position_state WHERE id=2")) {
                assertTrue(row.next()); stamp = row.getObject(1, java.time.LocalDateTime.class);
            }
            var mapper = session.getMapper(QuantStrategyPositionStateMapper.class);
            assertEquals(1, mapper.updateProtectionRecoveryState(2L, true, true));
            assertEquals(0, mapper.clearProtectionRecoveryStateIfUnchanged(2L, 10L, "same-second", stamp, 0L));
            try (var row = statement.executeQuery("SELECT updated_at, protection_recovery_revision, protection_unsafe_recovery FROM quant_strategy_position_state WHERE id=2")) {
                assertTrue(row.next()); assertEquals(stamp, row.getObject(1, java.time.LocalDateTime.class));
                assertEquals(1L, row.getLong(2)); assertEquals("1", row.getString(3));
            }
            assertEquals(1, mapper.clearProtectionRecoveryStateIfUnchanged(2L, 10L, "same-second", stamp, 1L));
            assertEquals(0, mapper.clearProtectionRecoveryStateIfUnchanged(2L, 10L, "same-second", stamp, 1L));
            try (var row = statement.executeQuery("SELECT protection_recovery_revision, protection_unsafe_recovery, version FROM quant_strategy_position_state WHERE id=2")) {
                assertTrue(row.next()); assertEquals(2L, row.getLong(1)); assertEquals("0", row.getString(2));
                assertEquals(0, row.getInt(3));
            }
        }
    }

    @Test
    void mysqlAtomicUpdatesKeepRecoverySourcesIndependent() throws Exception {
        try (SqlSession session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyPositionStateMapper.class);
            assertEquals(1, mapper.updateOtherRecoveryState(2L, true, true));
            assertEquals(1, mapper.updateProtectionRecoveryState(2L, true, false));
            assertEquals(1, mapper.updateOtherRecoveryState(2L, false, false));
        }
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("""
                 SELECT other_recovery_required, other_unsafe_recovery,
                        protection_recovery_required, protection_unsafe_recovery,
                        recovery_required, unsafe_recovery
                 FROM quant_strategy_position_state WHERE id=2
                 """)) {
            assertTrue(result.next());
            assertEquals("0", result.getString(1));
            assertEquals("0", result.getString(2));
            assertEquals("1", result.getString(3));
            assertEquals("0", result.getString(4));
            assertEquals("1", result.getString(5));
            assertEquals("0", result.getString(6));
        }
    }
}
