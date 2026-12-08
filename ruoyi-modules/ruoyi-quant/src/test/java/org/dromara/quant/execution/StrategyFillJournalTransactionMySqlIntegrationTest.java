package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import org.apache.ibatis.session.Configuration;
import org.dromara.quant.account.domain.QuantTrade;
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
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class StrategyFillJournalTransactionMySqlIntegrationTest {
    private static final long CREDENTIAL_ID = 998877665544332810L;
    private static final long TRADE_ID = 998877665544332811L;
    private static final long ORDER_ID = 998877665544332812L;
    private static final long STRATEGY_ID = 998877665544332813L;
    private static final long INSTANCE_ID = 998877665544332814L;
    private static final String SYMBOL = "BTCUSDT";
    private static final String CLIENT_ORDER_ID = "fill-tx-rollback-998877665544332812";

    private javax.sql.DataSource dataSource;
    private JdbcTemplate jdbc;
    private StrategyFillJournalService service;
    private TransactionTemplate transaction;
    private QuantTradeMapper trades;
    private QuantTradeMapper realTrades;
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
        var allocations = session.getMapper(StrategyFillAllocationMapper.class);
        var intents = session.getMapper(StrategyOrderIntentMapper.class);

        jdbc.update("DELETE FROM quant_trade WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, SYMBOL, TRADE_ID);
        jdbc.update("DELETE FROM quant_strategy_fill_journal WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, SYMBOL, TRADE_ID);
        jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, SYMBOL, TRADE_ID);
        jdbc.update("DELETE FROM quant_strategy_order_intent WHERE credential_id=? AND symbol=? AND exchange_order_id=?",
            CREDENTIAL_ID, SYMBOL, ORDER_ID);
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
            "LONG", "OPEN", "cycle-fill-transaction-rollback", "BUY", CLIENT_ORDER_ID);

        order = new QuantOrder();
        order.setCredentialId(CREDENTIAL_ID);
        order.setStrategyId(STRATEGY_ID);
        order.setStrategyInstanceId(INSTANCE_ID);
        order.setExchangeOrderId(ORDER_ID);
        order.setSymbol(SYMBOL);
        order.setClientOrderId(CLIENT_ORDER_ID);
        orders = mock(QuantOrderMapper.class);
        when(orders.selectOne(any(LambdaQueryWrapper.class))).thenReturn(order);

        trades = mock(QuantTradeMapper.class);
        when(trades.selectOne(any(LambdaQueryWrapper.class)))
            .thenReturn(mainTrade(null, null), mainTrade(STRATEGY_ID + 1, INSTANCE_ID + 1));

        allocationService = new StrategyFillAllocationService(allocations, intents);
        service = new StrategyFillJournalService(journal, allocationService, orders, trades);
        var tradeFactory = new MybatisSqlSessionFactoryBean();
        tradeFactory.setDataSource(dataSource);
        var tradeConfiguration = new MybatisConfiguration();
        tradeConfiguration.addMapper(QuantTradeMapper.class);
        tradeFactory.setConfiguration(tradeConfiguration);
        realTrades = new SqlSessionTemplate(Objects.requireNonNull(tradeFactory.getObject()))
            .getMapper(QuantTradeMapper.class);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM quant_trade WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, SYMBOL, TRADE_ID);
        jdbc.update("DELETE FROM quant_strategy_fill_journal WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, SYMBOL, TRADE_ID);
        jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, SYMBOL, TRADE_ID);
        jdbc.update("DELETE FROM quant_strategy_order_intent WHERE credential_id=? AND symbol=? AND exchange_order_id=?",
            CREDENTIAL_ID, SYMBOL, ORDER_ID);
    }

    @Test
    void allocationAndJournalAttributionRollbackWhenMainTradeOwnershipCasCannotBeConfirmed() {
        assertThrows(IllegalStateException.class,
            () -> transaction.executeWithoutResult(status -> service.retryPending(CREDENTIAL_ID)));

        assertEquals(0, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_strategy_fill_allocation
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, Integer.class, CREDENTIAL_ID, SYMBOL, TRADE_ID));
        assertEquals("CAPTURED", jdbc.queryForObject("""
            SELECT attribution_status FROM quant_strategy_fill_journal
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, String.class, CREDENTIAL_ID, SYMBOL, TRADE_ID));
    }

    @Test
    void allocationAndJournalAttributionCommitWhenMainTradeOwnershipCasSucceeds() {
        jdbc.update("""
            INSERT INTO quant_trade
                (id,credential_id,strategy_id,strategy_instance_id,symbol,exchange_trade_id,exchange_order_id,
                 side,position_side,quantity,price,commission,funding_fee,realized_pnl,trade_time,commission_asset)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """, 998877665544332816L, CREDENTIAL_ID, null, null, SYMBOL, TRADE_ID, ORDER_ID,
            "BUY", "LONG", new BigDecimal("0.0100000000"), new BigDecimal("100.0000000000"),
            new BigDecimal("0.0100000000"), BigDecimal.ZERO, BigDecimal.ZERO,
            LocalDateTime.of(2026, 12, 7, 10, 0, 0), "USDT");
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
        assertEquals("cycle-fill-transaction-rollback", jdbc.queryForObject("""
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

    private QuantTrade mainTrade(Long strategyId, Long instanceId) {
        var trade = new QuantTrade();
        trade.setCredentialId(CREDENTIAL_ID);
        trade.setStrategyId(strategyId);
        trade.setStrategyInstanceId(instanceId);
        trade.setSymbol(SYMBOL);
        trade.setExchangeTradeId(TRADE_ID);
        trade.setExchangeOrderId(ORDER_ID);
        trade.setSide("BUY");
        trade.setPositionSide("LONG");
        trade.setQuantity(new BigDecimal("0.0100000000"));
        trade.setPrice(new BigDecimal("100.0000000000"));
        trade.setCommission(new BigDecimal("0.0100000000"));
        trade.setCommissionAsset("USDT");
        trade.setRealizedPnl(BigDecimal.ZERO);
        trade.setTradeTime(LocalDateTime.of(2026, 12, 7, 10, 0, 0));
        return trade;
    }
}
