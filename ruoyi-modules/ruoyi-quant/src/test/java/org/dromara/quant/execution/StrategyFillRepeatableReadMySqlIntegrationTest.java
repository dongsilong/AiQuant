package org.dromara.quant.execution;

import org.apache.ibatis.session.Configuration;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.execution.mapper.StrategyFillJournalMapper;
import org.dromara.quant.execution.StrategyFillJournalRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class StrategyFillRepeatableReadMySqlIntegrationTest {
    private static final long CREDENTIAL_ID = 998877665544332800L;
    private static final String SYMBOL = "BTCUSDT";
    private static final long JOURNAL_TRADE_ID = 998877665544332801L;
    private static final long ALLOCATION_TRADE_ID = 998877665544332802L;
    private static final long LOCK_TEST_CREDENTIAL_ID = 998877665544332810L;
    private static final long LOCK_TEST_ORDER_ID = 998877665544332811L;
    private static final long LOCK_TEST_TRADE_ID = 998877665544332812L;
    private static final long LOCK_TEST_STRATEGY_ID = 998877665544332813L;
    private static final long LOCK_TEST_INSTANCE_ID = 998877665544332814L;

    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private StrategyFillJournalMapper journal;
    private StrategyFillAllocationMapper allocations;
    private TransactionTemplate repeatableRead;

    @BeforeEach
    void setUp() throws Exception {
        var mysql = new DriverManagerDataSource();
        mysql.setDriverClassName("com.mysql.cj.jdbc.Driver");
        mysql.setUrl(System.getenv("QUANT_MYSQL_URL"));
        mysql.setUsername(System.getenv("QUANT_MYSQL_USER"));
        mysql.setPassword(System.getenv("QUANT_MYSQL_PASSWORD"));
        dataSource = mysql;
        jdbc = new JdbcTemplate(dataSource);
        var configuration = new Configuration();
        configuration.addMapper(StrategyFillJournalMapper.class);
        configuration.addMapper(StrategyFillAllocationMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var resources = new PathMatchingResourcePatternResolver();
        factory.setMapperLocations(
            resources.getResource("classpath:mapper/quant/StrategyFillJournalMapper.xml"),
            resources.getResource("classpath:mapper/quant/StrategyFillAllocationMapper.xml"));
        var session = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        journal = session.getMapper(StrategyFillJournalMapper.class);
        allocations = session.getMapper(StrategyFillAllocationMapper.class);
        var transactionManager = new DataSourceTransactionManager(dataSource);
        repeatableRead = new TransactionTemplate(transactionManager);
        repeatableRead.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        jdbc.update("DELETE FROM quant_strategy_fill_journal WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, SYMBOL, JOURNAL_TRADE_ID);
        jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, SYMBOL, ALLOCATION_TRADE_ID);
    }

    @AfterEach
    void tearDown() {
        if (jdbc != null) {
            jdbc.update("DELETE FROM quant_strategy_fill_journal WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
                CREDENTIAL_ID, SYMBOL, JOURNAL_TRADE_ID);
            jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
                CREDENTIAL_ID, SYMBOL, ALLOCATION_TRADE_ID);
            jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
                LOCK_TEST_CREDENTIAL_ID, SYMBOL, LOCK_TEST_TRADE_ID);
            jdbc.update("DELETE FROM quant_order WHERE credential_id=? AND symbol=? AND exchange_order_id=?",
                LOCK_TEST_CREDENTIAL_ID, SYMBOL, LOCK_TEST_ORDER_ID);
        }
    }

    @Test
    void journalDuplicateInsertUsesCurrentReadAfterRepeatableReadSnapshot() throws Exception {
        var snapshotRead = new CountDownLatch(1);
        var winnerCommitted = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var loser = executor.submit(() -> repeatableRead.execute(status -> {
                assertNull(journal.selectByKey(CREDENTIAL_ID, SYMBOL, JOURNAL_TRADE_ID),
                    "T1 must establish an empty consistent-read snapshot");
                snapshotRead.countDown();
                await(winnerCommitted);
                assertThrows(DuplicateKeyException.class, () -> journal.insertRaw(journalRecord(2L)));
                return journal.selectByKeyForUpdate(CREDENTIAL_ID, SYMBOL, JOURNAL_TRADE_ID);
            }));

            assertTrue(snapshotRead.await(10, TimeUnit.SECONDS));
            repeatableRead.execute(status -> {
                assertEquals(1, journal.insertRaw(journalRecord(1L)));
                return null;
            });
            winnerCommitted.countDown();

            StrategyFillJournalRecord winner = loser.get(10, TimeUnit.SECONDS);
            assertNotNull(winner, "FOR UPDATE must see the committed winner despite T1's earlier RR snapshot");
            assertEquals(CREDENTIAL_ID + 11L, winner.getId());
            assertEquals(0, new BigDecimal("0.0001").compareTo(winner.getQuantity()));
            assertEquals(0, new BigDecimal("0.00000001").compareTo(winner.getPrice()));
        } finally {
            winnerCommitted.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void allocationDuplicateInsertUsesCurrentReadAfterRepeatableReadSnapshot() throws Exception {
        var snapshotRead = new CountDownLatch(1);
        var winnerCommitted = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var loser = executor.submit(() -> repeatableRead.execute(status -> {
                assertNull(allocations.getAllocation(CREDENTIAL_ID, SYMBOL, ALLOCATION_TRADE_ID),
                    "T1 must establish an empty consistent-read snapshot");
                snapshotRead.countDown();
                await(winnerCommitted);
                assertThrows(DuplicateKeyException.class, () -> insertAllocation(2L));
                return allocations.getAllocationForUpdate(CREDENTIAL_ID, SYMBOL, ALLOCATION_TRADE_ID);
            }));

            assertTrue(snapshotRead.await(10, TimeUnit.SECONDS));
            repeatableRead.execute(status -> {
                insertAllocation(1L);
                return null;
            });
            winnerCommitted.countDown();

            var winner = loser.get(10, TimeUnit.SECONDS);
            assertNotNull(winner, "FOR UPDATE must see the committed winner despite T1's earlier RR snapshot");
            assertEquals(1L, ((Number) winner.get("exchange_order_id")).longValue());
            assertEquals("cycle-current-read", winner.get("position_cycle_key"));
            assertEquals(0, new BigDecimal("0.00000001").compareTo((BigDecimal) winner.get("allocated_price")));
        } finally {
            winnerCommitted.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void positionBindingWaitsForFillAllocationAndReadsCommittedQuantityUnderRepeatableRead() throws Exception {
        jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            LOCK_TEST_CREDENTIAL_ID, SYMBOL, LOCK_TEST_TRADE_ID);
        jdbc.update("DELETE FROM quant_order WHERE credential_id=? AND symbol=? AND exchange_order_id=?",
            LOCK_TEST_CREDENTIAL_ID, SYMBOL, LOCK_TEST_ORDER_ID);
        jdbc.update("""
            INSERT INTO quant_order
              (id, credential_id, strategy_id, strategy_instance_id, symbol, exchange_order_id,
               client_order_id, side, order_type, status, original_quantity, executed_quantity, idempotency_key, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'repeatable-read-order', 'BUY', 'MARKET', 'NEW', 1, 0,
                'repeatable-read-order', UTC_TIMESTAMP(), UTC_TIMESTAMP())
            """, LOCK_TEST_ORDER_ID, LOCK_TEST_CREDENTIAL_ID, LOCK_TEST_STRATEGY_ID,
            LOCK_TEST_INSTANCE_ID, SYMBOL, LOCK_TEST_ORDER_ID);

        var allocationLocked = new CountDownLatch(1);
        var releaseAllocation = new CountDownLatch(1);
        var snapshotEstablished = new CountDownLatch(1);
        var bindingAttempted = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var allocation = executor.submit(() -> repeatableRead.execute(status -> {
                jdbc.queryForObject("""
                    SELECT id FROM quant_order
                    WHERE credential_id=? AND symbol=? AND exchange_order_id=? FOR UPDATE
                    """, Long.class, LOCK_TEST_CREDENTIAL_ID, SYMBOL, LOCK_TEST_ORDER_ID);
                allocationLocked.countDown();
                await(releaseAllocation);
                jdbc.update("UPDATE quant_order SET executed_quantity=? WHERE id=?",
                    new BigDecimal("1.25000000"), LOCK_TEST_ORDER_ID);
                insertLockTestAllocation();
                return null;
            }));

            assertTrue(allocationLocked.await(10, TimeUnit.SECONDS));
            var positionBinding = executor.submit(() -> repeatableRead.execute(status -> {
                assertEquals(0L, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM quant_strategy_fill_allocation
                    WHERE credential_id=? AND symbol=? AND exchange_order_id=?
                    """, Long.class, LOCK_TEST_CREDENTIAL_ID, SYMBOL, LOCK_TEST_ORDER_ID));
                snapshotEstablished.countDown();
                bindingAttempted.countDown();
                BigDecimal executedQuantity = jdbc.queryForObject("""
                    SELECT executed_quantity FROM quant_order
                    WHERE credential_id=? AND symbol=? AND exchange_order_id=? FOR UPDATE
                    """, BigDecimal.class, LOCK_TEST_CREDENTIAL_ID, SYMBOL, LOCK_TEST_ORDER_ID);
                var fills = allocations.findAllocationsByOrder(LOCK_TEST_CREDENTIAL_ID, SYMBOL, LOCK_TEST_ORDER_ID);
                BigDecimal allocatedQuantity = fills.stream()
                    .map(row -> (BigDecimal) row.get("allocated_qty"))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
                assertEquals(0, executedQuantity.compareTo(allocatedQuantity),
                    "position binding must see all committed fill allocations after the order lock is released");
                return fills.size();
            }));

            assertTrue(snapshotEstablished.await(10, TimeUnit.SECONDS));
            assertTrue(bindingAttempted.await(10, TimeUnit.SECONDS));
            Thread.sleep(200);
            assertFalse(positionBinding.isDone(),
                "position binding must wait while the fill allocation transaction owns the quant_order row");
            releaseAllocation.countDown();
            allocation.get(10, TimeUnit.SECONDS);
            assertEquals(1, positionBinding.get(10, TimeUnit.SECONDS));
        } finally {
            releaseAllocation.countDown();
            executor.shutdownNow();
            jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
                LOCK_TEST_CREDENTIAL_ID, SYMBOL, LOCK_TEST_TRADE_ID);
            jdbc.update("DELETE FROM quant_order WHERE credential_id=? AND symbol=? AND exchange_order_id=?",
                LOCK_TEST_CREDENTIAL_ID, SYMBOL, LOCK_TEST_ORDER_ID);
        }
    }

    private void insertLockTestAllocation() {
        allocations.insertAllocation(LOCK_TEST_CREDENTIAL_ID, SYMBOL, LOCK_TEST_TRADE_ID, LOCK_TEST_ORDER_ID,
            LOCK_TEST_STRATEGY_ID, LOCK_TEST_INSTANCE_ID, "BUY", "LONG", "OPEN", "cycle-lock-test",
            new BigDecimal("1.25000000"), new BigDecimal("100.00000000"), BigDecimal.ZERO,
            "USDT", BigDecimal.ZERO, LocalDateTime.of(2026, 12, 9, 0, 0));
    }

    private StrategyFillJournalRecord journalRecord(long id) {
        var record = new StrategyFillJournalRecord();
        record.setId(CREDENTIAL_ID + 10L + id);
        record.setCredentialId(CREDENTIAL_ID);
        record.setSymbol(SYMBOL);
        record.setExchangeTradeId(JOURNAL_TRADE_ID);
        record.setExchangeOrderId(id);
        record.setSide("BUY");
        record.setPositionSide("LONG");
        record.setQuantity(new BigDecimal("0.0001"));
        record.setPrice(new BigDecimal("0.00000001"));
        record.setCommission(new BigDecimal("0.00000001"));
        record.setCommissionAsset("USDT");
        record.setRealizedPnl(BigDecimal.ZERO);
        record.setTradeTime(LocalDateTime.of(2026, 12, 7, 0, 0));
        return record;
    }

    private void insertAllocation(long orderId) {
        allocations.insertAllocation(CREDENTIAL_ID, SYMBOL, ALLOCATION_TRADE_ID, orderId,
            998877665544332803L, 998877665544332804L, "BUY", "LONG", "OPEN",
            "cycle-current-read", new BigDecimal("0.0001"), new BigDecimal("0.00000001"),
            new BigDecimal("0.00000001"), "USDT", BigDecimal.ZERO,
            LocalDateTime.of(2026, 12, 7, 0, 0));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待另一个 MySQL 事务提交超时");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 MySQL 并发测试被中断", interrupted);
        }
    }
}
