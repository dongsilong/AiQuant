package org.dromara.quant.execution;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class PaperCloseRecoveryClaimMapperTest {

    private SqlSessionFactory sessionFactory;
    private DataSource dataSource;

    @BeforeEach
    void setUp() throws Exception {
        String database = "jdbc:h2:mem:paper_recovery_" + System.nanoTime()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000";
        dataSource = new UnpooledDataSource("org.h2.Driver", database, "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("""
                CREATE TABLE quant_execution_record (
                    id BIGINT PRIMARY KEY,
                    operation_type VARCHAR(16) NOT NULL,
                    execution_status VARCHAR(16) NOT NULL,
                    paper_settled TINYINT,
                    recovery_attempts INT,
                    last_recovery_at TIMESTAMP
                )
                """);
            statement.execute("""
                INSERT INTO quant_execution_record
                    (id, operation_type, execution_status, paper_settled, recovery_attempts, last_recovery_at)
                VALUES (1, 'CLOSE', 'CONFIRMED', 0, 0, NULL)
                """);
        }
        var configuration = new org.apache.ibatis.session.Configuration(
            new Environment("paper-recovery-test", new JdbcTransactionFactory(), dataSource));
        try (InputStream mapperXml = getClass().getClassLoader()
            .getResourceAsStream("mapper/quant/QuantExecutionRecordMapper.xml")) {
            assertNotNull(mapperXml, "未找到 QuantExecutionRecordMapper.xml");
            new XMLMapperBuilder(mapperXml, configuration, "mapper/quant/QuantExecutionRecordMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        sessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    @Test
    void onlyOneIndependentSessionCanClaimTheSameRecoveryRecord() throws Exception {
        LocalDateTime now = LocalDateTime.of(2026, 12, 6, 6, 0);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> claimAfterBarrier(ready, start, now));
            var second = executor.submit(() -> claimAfterBarrier(ready, start, now));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            int totalClaimed = first.get(10, TimeUnit.SECONDS) + second.get(10, TimeUnit.SECONDS);
            assertEquals(1, totalClaimed);
        } finally {
            executor.shutdownNow();
        }
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("SELECT recovery_attempts FROM quant_execution_record WHERE id=1")) {
            assertTrue(result.next());
            assertEquals(1, result.getInt(1));
        }
    }

    @Test
    void expiredRecoveryLeaseCanBeClaimedAgainButSettledRecordCannot() throws Exception {
        LocalDateTime firstClaim = LocalDateTime.of(2026, 12, 6, 6, 0);
        LocalDateTime afterExpiry = firstClaim.plusMinutes(2);
        try (SqlSession session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantExecutionRecordMapper.class);
            assertEquals(1, mapper.claimPaperCloseRecovery(1L, firstClaim, firstClaim.minusMinutes(1)));
            assertEquals(1, mapper.claimPaperCloseRecovery(1L, afterExpiry, afterExpiry.minusMinutes(1)));
        }
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE quant_execution_record SET paper_settled=1 WHERE id=1");
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantExecutionRecordMapper.class);
            assertEquals(0, mapper.claimPaperCloseRecovery(1L, afterExpiry.plusMinutes(2),
                afterExpiry.plusMinutes(1)));
        }
    }

    private int claimAfterBarrier(CountDownLatch ready, CountDownLatch start, LocalDateTime now) throws Exception {
        ready.countDown();
        assertTrue(start.await(5, TimeUnit.SECONDS));
        try (SqlSession session = sessionFactory.openSession(true)) {
            return session.getMapper(QuantExecutionRecordMapper.class)
                .claimPaperCloseRecovery(1L, now, now.minusMinutes(1));
        }
    }
}
