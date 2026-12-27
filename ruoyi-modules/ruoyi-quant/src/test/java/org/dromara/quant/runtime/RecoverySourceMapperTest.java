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
class RecoverySourceMapperTest {

    private SqlSessionFactory sessionFactory;
    private DataSource dataSource;

    @BeforeEach
    void setUp() throws Exception {
        String database = "jdbc:h2:mem:recovery_sources_" + System.nanoTime()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000";
        dataSource = new UnpooledDataSource("org.h2.Driver", database, "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("""
                CREATE TABLE quant_strategy_position_state (
                    id BIGINT PRIMARY KEY,
                    other_recovery_required CHAR(1) NOT NULL DEFAULT '0',
                    other_unsafe_recovery CHAR(1) NOT NULL DEFAULT '0',
                    protection_recovery_required CHAR(1) NOT NULL DEFAULT '0',
                    protection_unsafe_recovery CHAR(1) NOT NULL DEFAULT '0',
                    protection_recovery_revision BIGINT NOT NULL DEFAULT 0,
                    recovery_required CHAR(1) NOT NULL DEFAULT '0',
                    unsafe_recovery CHAR(1) NOT NULL DEFAULT '0',
                    status VARCHAR(20),
                    position_qty DECIMAL(30, 8),
                    position_id BIGINT,
                    position_cycle_key VARCHAR(100),
                    updated_at TIMESTAMP
                )
                """);
            statement.execute("INSERT INTO quant_strategy_position_state (id) VALUES (1)");
        }
        var configuration = new org.apache.ibatis.session.Configuration(
            new Environment("recovery-source-test", new JdbcTransactionFactory(), dataSource));
        try (InputStream mapperXml = getClass().getClassLoader()
            .getResourceAsStream("mapper/quant/QuantStrategyPositionStateMapper.xml")) {
            if (mapperXml == null) throw new IllegalStateException("未找到 QuantStrategyPositionStateMapper.xml");
            new XMLMapperBuilder(mapperXml, configuration, "mapper/quant/QuantStrategyPositionStateMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        sessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    @Test
    void clearingOrdinarySourceDoesNotClearProtectionSource() throws Exception {
        try (SqlSession session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyPositionStateMapper.class);
            assertEquals(1, mapper.updateOtherRecoveryState(1L, true, true));
            assertEquals(1, mapper.updateProtectionRecoveryState(1L, true, false));
            assertEquals(1, mapper.updateOtherRecoveryState(1L, false, false));
        }
        assertState("0", "0", "1", "0", "1", "0");
    }

    @Test
    void clearingProtectionRecoveryRequiresUnchangedClosedPositionSnapshot() throws Exception {
        java.time.LocalDateTime staleSnapshot = java.time.LocalDateTime.of(2000, 1, 1, 0, 0);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                UPDATE quant_strategy_position_state
                SET status='CLOSED', position_qty=0, position_id=10, position_cycle_key='cycle-a',
                    updated_at=TIMESTAMP '2000-01-01 00:00:00'
                WHERE id=1
                """);
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyPositionStateMapper.class);
            assertEquals(1, mapper.updateProtectionRecoveryState(1L, true, true));
            assertEquals(0, mapper.clearProtectionRecoveryStateIfUnchanged(1L, 10L, "cycle-a", staleSnapshot, 0L));
        }
        java.time.LocalDateTime currentSnapshot;
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("SELECT updated_at FROM quant_strategy_position_state WHERE id=1")) {
            assertTrue(result.next());
            currentSnapshot = result.getTimestamp(1).toLocalDateTime();
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyPositionStateMapper.class);
            assertEquals(1, mapper.clearProtectionRecoveryStateIfUnchanged(1L, 10L, "cycle-a", currentSnapshot, 1L));
        }
        assertState("0", "0", "0", "0", "0", "0");
    }

    @Test
    void clearingProtectionSourceDoesNotClearOrdinarySource() throws Exception {
        try (SqlSession session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyPositionStateMapper.class);
            assertEquals(1, mapper.updateProtectionRecoveryState(1L, true, true));
            assertEquals(1, mapper.updateOtherRecoveryState(1L, true, false));
            assertEquals(1, mapper.updateProtectionRecoveryState(1L, false, false));
        }
        assertState("1", "0", "0", "0", "1", "0");
    }

    @Test
    void concurrentUpdatesToDifferentSourcesPreserveBothSourcesAndAggregateGates() throws Exception {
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
        assertState("1", "1", "1", "1", "1", "1");
    }

    private int updateAfterBarrier(CountDownLatch ready, CountDownLatch start, boolean ordinary) throws Exception {
        ready.countDown();
        assertTrue(start.await(5, TimeUnit.SECONDS));
        try (SqlSession session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyPositionStateMapper.class);
            return ordinary
                ? mapper.updateOtherRecoveryState(1L, true, true)
                : mapper.updateProtectionRecoveryState(1L, true, true);
        }
    }

    private void assertState(String otherRequired, String otherUnsafe, String protectionRequired,
                             String protectionUnsafe, String aggregateRequired, String aggregateUnsafe) {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("""
                 SELECT other_recovery_required, other_unsafe_recovery,
                        protection_recovery_required, protection_unsafe_recovery,
                        recovery_required, unsafe_recovery
                 FROM quant_strategy_position_state WHERE id=1
                 """)) {
            assertTrue(result.next());
            assertEquals(otherRequired, result.getString(1));
            assertEquals(otherUnsafe, result.getString(2));
            assertEquals(protectionRequired, result.getString(3));
            assertEquals(protectionUnsafe, result.getString(4));
            assertEquals(aggregateRequired, result.getString(5));
            assertEquals(aggregateUnsafe, result.getString(6));
        } catch (Exception ex) {
            throw new AssertionError("读取恢复来源测试状态失败", ex);
        }
    }
}
