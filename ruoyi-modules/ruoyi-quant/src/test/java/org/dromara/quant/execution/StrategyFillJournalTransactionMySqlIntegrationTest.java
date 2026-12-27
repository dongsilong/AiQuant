package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.dromara.quant.account.domain.QuantTrade;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.execution.mapper.StrategyFillJournalMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class StrategyFillJournalTransactionMySqlIntegrationTest {
    private static final long CREDENTIAL_ID = 998877665544332810L;
    private static final long TRADE_ID = 998877665544332811L;
    private static final long ORDER_ID = 998877665544332812L;
    private static final long STRATEGY_ID = 998877665544332813L;
    private static final long INSTANCE_ID = 998877665544332814L;
    private static final long LOCAL_CLOSE_ORDER_ID = 998877665544332820L;
    private static final long PROTECTION_CHILD_ORDER_ID = 998877665544332821L;
    private static final long PROTECTION_ID = 998877665544332822L;
    private static final String SYMBOL = "BTCUSDT";
    private static final String POSITION_CYCLE_KEY = "cycle-fill-transaction-rollback";
    private static final String CLIENT_ORDER_ID = "fill-tx-rollback-998877665544332812";

    private javax.sql.DataSource dataSource;
    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;
    private QuantTradeMapper realTrades;
    private StrategyFillAllocationMapper allocations;
    private QuantOrder order;
    private QuantOrderMapper orders;
    private StrategyFillAllocationService allocationService;
    private StrategyFillJournalMapper journal;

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
        configuration.addMapper(StrategyOrderIntentMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var resources = new PathMatchingResourcePatternResolver();
        factory.setMapperLocations(
            resources.getResource("classpath:mapper/quant/StrategyFillJournalMapper.xml"),
            resources.getResource("classpath:mapper/quant/StrategyFillAllocationMapper.xml"),
            resources.getResource("classpath:mapper/quant/StrategyOrderIntentMapper.xml"));
        var session = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        journal = session.getMapper(StrategyFillJournalMapper.class);
        allocations = session.getMapper(StrategyFillAllocationMapper.class);
        var intents = session.getMapper(StrategyOrderIntentMapper.class);

        jdbc.update("DELETE FROM quant_order WHERE credential_id=? AND symbol=? AND exchange_order_id IN (?,?)",
            CREDENTIAL_ID, SYMBOL, LOCAL_CLOSE_ORDER_ID, PROTECTION_CHILD_ORDER_ID);
        jdbc.update("DELETE FROM quant_trade WHERE credential_id=? AND symbol=? AND exchange_trade_id IN (?,?,?,?,?)",
            CREDENTIAL_ID, SYMBOL, TRADE_ID, TRADE_ID + 1, TRADE_ID + 21, TRADE_ID + 22, TRADE_ID + 23);
        jdbc.update("DELETE FROM quant_strategy_fill_journal WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, SYMBOL, TRADE_ID);
        jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=? AND symbol=? AND exchange_trade_id IN (?,?,?,?)",
            CREDENTIAL_ID, SYMBOL, TRADE_ID, TRADE_ID + 21, TRADE_ID + 22, TRADE_ID + 23);
        jdbc.update("DELETE FROM quant_strategy_order_intent WHERE credential_id=? AND symbol=? AND exchange_order_id=?",
            CREDENTIAL_ID, SYMBOL, ORDER_ID);
        jdbc.update("DELETE FROM quant_credential WHERE id=?", CREDENTIAL_ID);
        jdbc.update("""
            INSERT INTO quant_credential (id,user_id,account_name,run_mode)
            VALUES (?,?,?,'LIVE')
            """, CREDENTIAL_ID, CREDENTIAL_ID, "fill-audit-live-" + CREDENTIAL_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_journal
                (id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,quantity,price,
                 commission,commission_asset,realized_pnl,trade_time,attribution_status,attempt_count,created_at,updated_at)
            VALUES (998877665544332815,?,?,?,?,?,?,?,?,?,?,?,?,'CAPTURED',0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
            """, CREDENTIAL_ID, SYMBOL, TRADE_ID, ORDER_ID, "BUY", "LONG",
            new BigDecimal("0.0100000000"), new BigDecimal("100.0000000000"),
            new BigDecimal("0.0100000000"), "USDT", BigDecimal.ZERO,
            LocalDateTime.of(2026, 12, 7, 10, 0, 0));
        intents.insert(CREDENTIAL_ID, SYMBOL, ORDER_ID, STRATEGY_ID, INSTANCE_ID,
            "LONG", "OPEN", POSITION_CYCLE_KEY, "BUY", CLIENT_ORDER_ID);

        order = new QuantOrder();
        order.setCredentialId(CREDENTIAL_ID);
        order.setStrategyId(STRATEGY_ID);
        order.setStrategyInstanceId(INSTANCE_ID);
        order.setExchangeOrderId(ORDER_ID);
        order.setSymbol(SYMBOL);
        order.setClientOrderId(CLIENT_ORDER_ID);
        orders = mock(QuantOrderMapper.class);
        when(orders.selectOne(any(LambdaQueryWrapper.class))).thenReturn(order);

        allocationService = new StrategyFillAllocationService(allocations, intents, orders);
        var tradeConfiguration = new MybatisConfiguration(
            new Environment("quant-trade-mysql-test", new SpringManagedTransactionFactory(), dataSource));
        tradeConfiguration.addMapper(QuantTradeMapper.class);
        var tradeFactory = new MybatisSqlSessionFactoryBuilder().build(tradeConfiguration);
        realTrades = new SqlSessionTemplate(tradeFactory).getMapper(QuantTradeMapper.class);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM quant_order WHERE credential_id=? AND symbol=? AND exchange_order_id IN (?,?)",
            CREDENTIAL_ID, SYMBOL, LOCAL_CLOSE_ORDER_ID, PROTECTION_CHILD_ORDER_ID);
        jdbc.update("DELETE FROM quant_trade WHERE credential_id=? AND symbol=? AND exchange_trade_id IN (?,?,?,?,?)",
            CREDENTIAL_ID, SYMBOL, TRADE_ID, TRADE_ID + 1, TRADE_ID + 21, TRADE_ID + 22, TRADE_ID + 23);
        jdbc.update("DELETE FROM quant_strategy_fill_journal WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, SYMBOL, TRADE_ID);
        jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=? AND symbol=? AND exchange_trade_id IN (?,?,?,?)",
            CREDENTIAL_ID, SYMBOL, TRADE_ID, TRADE_ID + 21, TRADE_ID + 22, TRADE_ID + 23);
        jdbc.update("DELETE FROM quant_strategy_order_intent WHERE credential_id=? AND symbol=? AND exchange_order_id=?",
            CREDENTIAL_ID, SYMBOL, ORDER_ID);
        jdbc.update("DELETE FROM quant_credential WHERE id=?", CREDENTIAL_ID);
    }

    @Test
    void allocationAndJournalAttributionRollbackWhenMainTradeOwnershipCasCannotBeConfirmed() throws Exception {
        insertMainTrade();
        StrategyFillAllocationService racingAllocations = spy(allocationService);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            try (var connection = DriverManager.getConnection(System.getenv("QUANT_MYSQL_URL"),
                    System.getenv("QUANT_MYSQL_USER"), System.getenv("QUANT_MYSQL_PASSWORD"));
                 var statement = connection.prepareStatement("""
                    UPDATE quant_trade SET strategy_id=?, strategy_instance_id=?
                    WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
                    """)) {
                statement.setLong(1, STRATEGY_ID + 1);
                statement.setLong(2, INSTANCE_ID + 1);
                statement.setLong(3, CREDENTIAL_ID);
                statement.setString(4, SYMBOL);
                statement.setLong(5, TRADE_ID);
                assertEquals(1, statement.executeUpdate());
            }
            return null;
        }).when(racingAllocations).allocate(any(ExchangeGateway.TradeSnapshot.class),
            any(QuantOrder.class), eq(CREDENTIAL_ID));
        var rollbackService = new StrategyFillJournalService(journal, racingAllocations, orders, realTrades);
        assertThrows(IllegalStateException.class,
            () -> transaction.executeWithoutResult(status -> rollbackService.retryPending(CREDENTIAL_ID)));

        assertEquals(0, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_strategy_fill_allocation
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, Integer.class, CREDENTIAL_ID, SYMBOL, TRADE_ID));
        assertEquals("CAPTURED", jdbc.queryForObject("""
            SELECT attribution_status FROM quant_strategy_fill_journal
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, String.class, CREDENTIAL_ID, SYMBOL, TRADE_ID));
        assertEquals(STRATEGY_ID + 1, jdbc.queryForObject("""
            SELECT strategy_id FROM quant_trade
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, Long.class, CREDENTIAL_ID, SYMBOL, TRADE_ID));
        assertEquals(INSTANCE_ID + 1, jdbc.queryForObject("""
            SELECT strategy_instance_id FROM quant_trade
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, Long.class, CREDENTIAL_ID, SYMBOL, TRADE_ID));
    }

    @Test
    void allocationAndJournalAttributionCommitWhenMainTradeOwnershipCasSucceeds() {
        insertMainTrade();
        var realService = new StrategyFillJournalService(journal, allocationService, orders, realTrades);
        int attributed = transaction.execute(status -> realService.retryPending(CREDENTIAL_ID));

        assertEquals(1, attributed);
        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_strategy_fill_allocation
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, Integer.class, CREDENTIAL_ID, SYMBOL, TRADE_ID));
        assertEquals(STRATEGY_ID, jdbc.queryForObject("""
            SELECT strategy_id FROM quant_strategy_fill_allocation
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, Long.class, CREDENTIAL_ID, SYMBOL, TRADE_ID));
        assertEquals(INSTANCE_ID, jdbc.queryForObject("""
            SELECT strategy_instance_id FROM quant_strategy_fill_allocation
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, Long.class, CREDENTIAL_ID, SYMBOL, TRADE_ID));
        assertEquals("LONG", jdbc.queryForObject("""
            SELECT position_side FROM quant_strategy_fill_allocation
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, String.class, CREDENTIAL_ID, SYMBOL, TRADE_ID));
        assertEquals("OPEN", jdbc.queryForObject("""
            SELECT fill_role FROM quant_strategy_fill_allocation
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, String.class, CREDENTIAL_ID, SYMBOL, TRADE_ID));
        assertEquals(POSITION_CYCLE_KEY, jdbc.queryForObject("""
            SELECT position_cycle_key FROM quant_strategy_fill_allocation
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, String.class, CREDENTIAL_ID, SYMBOL, TRADE_ID));
        assertEquals("ATTRIBUTED", jdbc.queryForObject("""
            SELECT attribution_status FROM quant_strategy_fill_journal
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, String.class, CREDENTIAL_ID, SYMBOL, TRADE_ID));
        QuantTrade persistedTrade = realTrades.selectOne(new LambdaQueryWrapper<QuantTrade>()
            .eq(QuantTrade::getCredentialId, CREDENTIAL_ID)
            .eq(QuantTrade::getSymbol, SYMBOL)
            .eq(QuantTrade::getExchangeTradeId, TRADE_ID));
        assertEquals(STRATEGY_ID, persistedTrade.getStrategyId());
        assertEquals(INSTANCE_ID, persistedTrade.getStrategyInstanceId());
    }

    @Test
    void summarizesLocalCloseSeparatelyFromProtectionChildFillOnMySql() {
        insertCycleAllocation(TRADE_ID + 21, ORDER_ID, "BUY", "OPEN",
            new BigDecimal("3.0000000000"), "cycle-open-order");
        insertCycleAllocation(TRADE_ID + 22, LOCAL_CLOSE_ORDER_ID, "SELL", "CLOSE",
            new BigDecimal("0.4000000000"), "cycle-local-close");
        insertCycleAllocation(TRADE_ID + 23, PROTECTION_CHILD_ORDER_ID, "SELL", "CLOSE",
            new BigDecimal("0.6000000000"), "cycle-protection-child");

        insertCycleOrder(998877665544332823L, LOCAL_CLOSE_ORDER_ID, "cycle-local-close",
            new BigDecimal("0.4000000000"));
        insertCycleOrder(998877665544332824L, PROTECTION_CHILD_ORDER_ID,
            "PROTECTION_CHILD:" + PROTECTION_ID + ":" + PROTECTION_CHILD_ORDER_ID,
            new BigDecimal("0.6000000000"));

        Map<String, Object> summary = allocations.summarizeHedgePositionCycleFills(
            CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, SYMBOL, "LONG", POSITION_CYCLE_KEY);

        assertEquals(0L, ((Number) summary.get("invalid_role_count")).longValue());
        assertEquals(0, ((BigDecimal) summary.get("open_qty")).compareTo(new BigDecimal("3.0000000000")));
        assertEquals(0, ((BigDecimal) summary.get("close_qty")).compareTo(new BigDecimal("1.0000000000")));
        assertEquals(0, ((BigDecimal) summary.get("local_close_qty")).compareTo(new BigDecimal("0.4000000000")));
    }

    @Test
    void auditsAccountFillLedgersAndReportsMissingAllocationWithoutExternalClassification() {
        insertMainTrade();
        var service = new StrategyFillJournalService(journal, allocationService, orders, realTrades);
        Integer retriedCount = transaction.execute(status -> service.retryPending(CREDENTIAL_ID));
        assertEquals(Integer.valueOf(1), retriedCount);

        jdbc.update("""
            INSERT INTO quant_trade
                (id,credential_id,strategy_id,strategy_instance_id,symbol,exchange_trade_id,exchange_order_id,
                 side,position_side,quantity,price,commission,funding_fee,realized_pnl,trade_time,commission_asset)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """, 998877665544332817L, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, SYMBOL, TRADE_ID + 1, ORDER_ID,
            "BUY", "LONG", new BigDecimal("0.0200000000"), new BigDecimal("100.0000000000"),
            new BigDecimal("0.0200000000"), BigDecimal.ZERO, BigDecimal.ZERO,
            LocalDateTime.of(2026, 12, 7, 10, 0, 1), "USDT");
        jdbc.update("""
            UPDATE quant_trade SET price=?
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, new BigDecimal("101.0000000000"), CREDENTIAL_ID, SYMBOL, TRADE_ID);

        var audit = allocations.auditAccountFillLedger(CREDENTIAL_ID);

        assertEquals(0L, ((Number) audit.get("allocation_without_trade_count")).longValue());
        assertEquals(1L, ((Number) audit.get("allocation_trade_mismatch_count")).longValue());
        assertEquals(1L, ((Number) audit.get("strategy_trade_missing_allocation_count")).longValue());
        assertEquals(0L, ((Number) audit.get("attributed_journal_missing_allocation_count")).longValue());
        assertEquals(0L, ((Number) audit.get("allocation_with_unattributed_journal_count")).longValue());
        assertEquals(1L, ((Number) audit.get("journal_trade_mismatch_count")).longValue());
        assertEquals(0L, ((Number) audit.get("unresolved_journal_missing_facts_count")).longValue());
        assertEquals(0L, ((Number) audit.get("unresolved_journal_count")).longValue());
        assertEquals(0L, ((Number) audit.get("partial_strategy_identity_count")).longValue());
    }

    @Test
    void auditNormalizesOnlyActualSecondPrecisionAndStillDetectsWrongTime() {
        insertMainTrade();
        var service = new StrategyFillJournalService(journal, allocationService, orders, realTrades);
        assertEquals(Integer.valueOf(1), transaction.execute(status -> service.retryPending(CREDENTIAL_ID)));
        for (String rawTime : new String[]{"2026-12-07 10:00:00.499", "2026-12-07 09:59:59.500"}) {
            jdbc.update("UPDATE quant_strategy_fill_journal SET trade_time=? WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
                rawTime, CREDENTIAL_ID, SYMBOL, TRADE_ID);
            assertEquals(0L, ((Number) allocations.auditAccountFillLedger(CREDENTIAL_ID)
                .get("journal_trade_mismatch_count")).longValue());
        }
        jdbc.update("UPDATE quant_strategy_fill_journal SET trade_time='2026-12-07 10:00:00.500' WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, SYMBOL, TRADE_ID);
        assertEquals(1L, ((Number) allocations.auditAccountFillLedger(CREDENTIAL_ID)
            .get("journal_trade_mismatch_count")).longValue());
    }

    @Test
    void incompleteAllocationFactsCommitPendingJournalStatusInsideOuterTransaction() {
        long pendingTradeId = TRADE_ID + 20;
        long pendingOrderId = ORDER_ID + 20;
        String pendingSymbol = "ETHUSDT";
        jdbc.update("DELETE FROM quant_strategy_fill_journal WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, pendingSymbol, pendingTradeId);
        var pendingOrder = new QuantOrder();
        pendingOrder.setCredentialId(CREDENTIAL_ID);
        pendingOrder.setStrategyId(STRATEGY_ID);
        pendingOrder.setStrategyInstanceId(INSTANCE_ID);
        pendingOrder.setExchangeOrderId(pendingOrderId);
        pendingOrder.setSymbol(pendingSymbol);
        pendingOrder.setClientOrderId(CLIENT_ORDER_ID + "-pending");
        when(orders.selectOne(any())).thenReturn(pendingOrder);
        var proxyFactory = new ProxyFactory(allocationService);
        proxyFactory.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(dataSource),
            new AnnotationTransactionAttributeSource()));
        var proxiedAllocations = (StrategyFillAllocationService) proxyFactory.getProxy();
        var service = new StrategyFillJournalService(journal, proxiedAllocations, orders, realTrades);
        var incompleteFill = new ExchangeGateway.TradeSnapshot(pendingSymbol, pendingTradeId, pendingOrderId, "BUY",
            new BigDecimal("0.0100000000"), new BigDecimal("100.0000000000"), null, null,
            java.time.Instant.parse("2026-12-07T10:00:00Z"), null, "LONG");

        String status = transaction.execute(tx -> service.attribute(incompleteFill, pendingOrder, CREDENTIAL_ID));

        assertEquals("PENDING_FACTS", status);
        assertEquals("PENDING_FACTS", jdbc.queryForObject("""
            SELECT attribution_status FROM quant_strategy_fill_journal
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, String.class, CREDENTIAL_ID, pendingSymbol, pendingTradeId));
        assertEquals(0, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_strategy_fill_allocation
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, Integer.class, CREDENTIAL_ID, pendingSymbol, pendingTradeId));
        jdbc.update("DELETE FROM quant_strategy_fill_journal WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, pendingSymbol, pendingTradeId);
    }

    private void insertCycleAllocation(long tradeId, long orderId, String side, String role,
                                       BigDecimal quantity, String orderKey) {
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation
                (credential_id,symbol,exchange_trade_id,exchange_order_id,strategy_id,strategy_instance_id,
                 side,position_side,fill_role,position_cycle_key,allocated_qty,allocated_price,allocated_fee,
                 allocated_fee_asset,realized_pnl,trade_time)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """, CREDENTIAL_ID, SYMBOL, tradeId, orderId, STRATEGY_ID, INSTANCE_ID,
            side, "LONG", role, POSITION_CYCLE_KEY, quantity, new BigDecimal("100.0000000000"),
            BigDecimal.ZERO, "USDT", BigDecimal.ZERO, LocalDateTime.of(2026, 12, 7, 10, 0, 0));
    }

    private void insertCycleOrder(long localId, long exchangeOrderId, String idempotencyKey,
                                  BigDecimal quantity) {
        jdbc.update("""
            INSERT INTO quant_order
                (id,credential_id,strategy_id,strategy_instance_id,symbol,exchange_order_id,client_order_id,
                 side,order_type,status,position_side,original_quantity,executed_quantity,idempotency_key,
                 created_at,updated_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
            """, localId, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, SYMBOL, exchangeOrderId,
            "cycle-child-" + exchangeOrderId, "SELL", "MARKET", "FILLED", "LONG",
            quantity, quantity, idempotencyKey);
    }

    private void insertMainTrade() {
        jdbc.update("""
            INSERT INTO quant_trade
                (id,credential_id,strategy_id,strategy_instance_id,symbol,exchange_trade_id,exchange_order_id,
                 side,position_side,quantity,price,commission,funding_fee,realized_pnl,trade_time,commission_asset)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """, 998877665544332816L, CREDENTIAL_ID, null, null, SYMBOL, TRADE_ID, ORDER_ID,
            "BUY", "LONG", new BigDecimal("0.0100000000"), new BigDecimal("100.0000000000"),
            new BigDecimal("0.0100000000"), BigDecimal.ZERO, BigDecimal.ZERO,
            LocalDateTime.of(2026, 12, 7, 10, 0, 0), "USDT");
    }
}
