package org.dromara.quant.execution;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.order.domain.QuantOrder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class StrategyPositionProjectionMySqlIntegrationTest {
    private static final long CREDENTIAL_ID = 998877665544332820L;
    private static final long STRATEGY_ID = 998877665544332821L;
    private static final long INSTANCE_ID = 998877665544332822L;
    private static final long ORDER_ID = 998877665544332823L;
    private static final long TRADE_ID = 998877665544332824L;
    private static final String SYMBOL = "BTCUSDT";
    private static final String CLIENT_ORDER_ID = "position-projection-mysql-998877665544332823";

    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private StrategyPositionProjectionMapper mapper;
    private DataSourceTransactionManager transactionManager;
    private QuantOrder order;
    private ExchangeGateway.TradeSnapshot trade;

    @BeforeEach
    void setUp() throws Exception {
        var mysql = new DriverManagerDataSource();
        mysql.setDriverClassName("com.mysql.cj.jdbc.Driver");
        mysql.setUrl(System.getenv("QUANT_MYSQL_URL"));
        mysql.setUsername(System.getenv("QUANT_MYSQL_USER"));
        mysql.setPassword(System.getenv("QUANT_MYSQL_PASSWORD"));
        dataSource = mysql;
        jdbc = new JdbcTemplate(dataSource);
        transactionManager = new DataSourceTransactionManager(dataSource);

        var configuration = new org.apache.ibatis.session.Configuration(
            new Environment("strategy-position-projection-mysql-test", new SpringManagedTransactionFactory(), dataSource));
        try (InputStream mapperXml = getClass().getClassLoader()
            .getResourceAsStream("mapper/quant/StrategyPositionProjectionMapper.xml")) {
            if (mapperXml == null) throw new IllegalStateException("未找到 StrategyPositionProjectionMapper.xml");
            new XMLMapperBuilder(mapperXml, configuration, "mapper/quant/StrategyPositionProjectionMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        SqlSessionFactory factory = new SqlSessionFactoryBuilder().build(configuration);
        mapper = new SqlSessionTemplate(factory).getMapper(StrategyPositionProjectionMapper.class);

        cleanup();
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent
                (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,
                 position_side,fill_role,position_cycle_key,exchange_side,client_order_id)
            VALUES (?,?,?,?,?,'LONG','OPEN','mysql-projection-cycle','BUY',?)
            """, CREDENTIAL_ID, SYMBOL, ORDER_ID, STRATEGY_ID, INSTANCE_ID, CLIENT_ORDER_ID);

        order = new QuantOrder();
        order.setCredentialId(CREDENTIAL_ID);
        order.setStrategyId(STRATEGY_ID);
        order.setStrategyInstanceId(INSTANCE_ID);
        order.setSymbol(SYMBOL);
        order.setExchangeOrderId(ORDER_ID);
        order.setClientOrderId(CLIENT_ORDER_ID);
        order.setPositionSide("LONG");
        order.setSide("BUY");
        order.setReduceOnly(false);
        trade = new ExchangeGateway.TradeSnapshot(SYMBOL, TRADE_ID, ORDER_ID, "BUY",
            new BigDecimal("1.25000000"), new BigDecimal("100.00000000"), new BigDecimal("0.01000000"),
            BigDecimal.ZERO, Instant.parse("2026-12-07T00:00:00Z"), "USDT", "LONG");
    }

    @AfterEach
    void tearDown() {
        if (jdbc != null) cleanup();
    }

    @Test
    void concurrentServiceProjectionOfSameFillIsIdempotentUnderRepeatableRead() throws Exception {
        var bothVerifiedIntent = new CountDownLatch(2);
        var synchronizedMapper = proxy((method, args) -> {
            if (method.getName().equals("verifiedIntent")) {
                Object result = invoke(mapper, method, args);
                bothVerifiedIntent.countDown();
                if (!bothVerifiedIntent.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("两个投影事务未能同时完成归属核验");
                }
                return result;
            }
            return invoke(mapper, method, args);
        });
        var service = new StrategyPositionProjectionService(synchronizedMapper, transactionManager);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            var first = executor.submit(() -> {
                await(start);
                service.project(CREDENTIAL_ID, order, trade, StrategyPositionAccounting.PositionSide.LONG,
                    StrategyPositionAccounting.Role.OPEN);
            });
            var second = executor.submit(() -> {
                await(start);
                service.project(CREDENTIAL_ID, order, trade, StrategyPositionAccounting.PositionSide.LONG,
                    StrategyPositionAccounting.Role.OPEN);
            });
            start.countDown();
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);

            assertEquals(1, count("quant_strategy_position_fill_event"));
            assertEquals(1, count("quant_strategy_position_cycle"));
            assertEquals(0, new BigDecimal("1.25000000").compareTo(jdbc.queryForObject("""
                SELECT open_quantity FROM quant_strategy_position_inventory
                WHERE credential_id=? AND symbol=? AND strategy_instance_id=? AND position_side='LONG'
                """, BigDecimal.class, CREDENTIAL_ID, SYMBOL, INSTANCE_ID)));
            assertEquals(0, new BigDecimal("125.00000000").compareTo(jdbc.queryForObject("""
                SELECT cost_basis FROM quant_strategy_position_inventory
                WHERE credential_id=? AND symbol=? AND strategy_instance_id=? AND position_side='LONG'
                """, BigDecimal.class, CREDENTIAL_ID, SYMBOL, INSTANCE_ID)));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void fillPersistenceFailureRollsBackCycleAndInventoryTogether() {
        var failingMapper = proxy((method, args) -> {
            Object result = invoke(mapper, method, args);
            if (method.getName().equals("insertFill")) {
                throw new IllegalStateException("模拟成交事实写入后的事务失败");
            }
            return result;
        });
        var service = new StrategyPositionProjectionService(failingMapper, transactionManager);

        assertThrows(IllegalStateException.class, () -> service.project(CREDENTIAL_ID, order, trade,
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN));

        assertEquals(0, count("quant_strategy_position_inventory"));
        assertEquals(0, count("quant_strategy_position_cycle"));
        assertEquals(0, count("quant_strategy_position_fill_event"));
    }

    @Test
    void mixedCommissionAssetsRemainInFillFactsWithoutBlockingLaterCycles() {
        var service = new StrategyPositionProjectionService(mapper, transactionManager);
        projectFill(service, ORDER_ID + 30, TRADE_ID + 30, "OPEN", "BUY", false, "USDT", "1", "100", "0.010",
            "2026-12-07T00:00:00Z");
        projectFill(service, ORDER_ID + 40, TRADE_ID + 40, "CLOSE", "SELL", true, "USDT", "1", "110", "0.010",
            "2026-12-07T00:00:01Z");
        projectFill(service, ORDER_ID + 50, TRADE_ID + 50, "OPEN", "BUY", false, "BNB", "0.5", "120", "0.0001",
            "2026-12-07T00:00:02Z");
        projectFill(service, ORDER_ID + 60, TRADE_ID + 60, "OPEN", "BUY", false, "BNB", "0.25", "121", "0.00005",
            "2026-12-07T00:00:03Z");

        Map<String, Object> inventory = jdbc.queryForMap("""
            SELECT open_quantity,commissions,commission_asset,cycle_number
            FROM quant_strategy_position_inventory
            WHERE credential_id=? AND symbol=? AND strategy_instance_id=? AND position_side='LONG'
            """, CREDENTIAL_ID, SYMBOL, INSTANCE_ID);
        assertEquals(0, new BigDecimal("0.75").compareTo((BigDecimal) inventory.get("open_quantity")));
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) inventory.get("commissions")));
        assertEquals("MIXED", inventory.get("commission_asset"));
        assertEquals(2L, ((Number) inventory.get("cycle_number")).longValue());
        assertEquals(4, count("quant_strategy_position_fill_event"));
        assertEquals(0, new BigDecimal("0.010").compareTo(jdbc.queryForObject("""
            SELECT commission FROM quant_strategy_position_fill_event
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, BigDecimal.class, CREDENTIAL_ID, SYMBOL, TRADE_ID + 30)));
        assertEquals("BNB", jdbc.queryForObject("""
            SELECT commission_asset FROM quant_strategy_position_fill_event
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, String.class, CREDENTIAL_ID, SYMBOL, TRADE_ID + 50));
        assertEquals(0, new BigDecimal("0.00005").compareTo(jdbc.queryForObject("""
            SELECT commission FROM quant_strategy_position_fill_event
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, BigDecimal.class, CREDENTIAL_ID, SYMBOL, TRADE_ID + 60)));
        assertEquals("BNB", jdbc.queryForObject("""
            SELECT commission_asset FROM quant_strategy_position_fill_event
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=?
            """, String.class, CREDENTIAL_ID, SYMBOL, TRADE_ID + 60));
    }

    private void projectFill(StrategyPositionProjectionService service, long orderId, long tradeId, String role,
                            String exchangeSide, boolean reduceOnly, String feeAsset, String quantity, String price,
                            String fee, String time) {
        String clientOrderId = CLIENT_ORDER_ID + "-" + orderId;
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent
                (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,
                 position_side,fill_role,position_cycle_key,exchange_side,client_order_id)
            VALUES (?,?,?,?,?,'LONG',?,?,?,?)
            """, CREDENTIAL_ID, SYMBOL, orderId, STRATEGY_ID, INSTANCE_ID, role,
            "cycle-" + orderId, exchangeSide, clientOrderId);
        QuantOrder verifiedOrder = new QuantOrder();
        verifiedOrder.setCredentialId(CREDENTIAL_ID);
        verifiedOrder.setStrategyId(STRATEGY_ID);
        verifiedOrder.setStrategyInstanceId(INSTANCE_ID);
        verifiedOrder.setSymbol(SYMBOL);
        verifiedOrder.setExchangeOrderId(orderId);
        verifiedOrder.setClientOrderId(clientOrderId);
        verifiedOrder.setPositionSide("LONG");
        verifiedOrder.setSide(exchangeSide);
        verifiedOrder.setReduceOnly(reduceOnly);
        ExchangeGateway.TradeSnapshot snapshot = new ExchangeGateway.TradeSnapshot(SYMBOL, tradeId, orderId, exchangeSide,
            new BigDecimal(quantity), new BigDecimal(price), new BigDecimal(fee), BigDecimal.ZERO,
            Instant.parse(time), feeAsset, "LONG");
        service.project(CREDENTIAL_ID, verifiedOrder, snapshot, StrategyPositionAccounting.PositionSide.LONG,
            StrategyPositionAccounting.Role.valueOf(role));
    }

    private StrategyPositionProjectionMapper proxy(MapperInvocation invocation) {
        return (StrategyPositionProjectionMapper) Proxy.newProxyInstance(
            StrategyPositionProjectionMapper.class.getClassLoader(),
            new Class<?>[]{StrategyPositionProjectionMapper.class},
            (proxy, method, args) -> invocation.invoke(method, args));
    }

    private static Object invoke(StrategyPositionProjectionMapper target, java.lang.reflect.Method method, Object[] args)
        throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table
            + " WHERE credential_id=? AND symbol=?", Integer.class, CREDENTIAL_ID, SYMBOL);
    }

    private void cleanup() {
        jdbc.update("DELETE FROM quant_strategy_position_fill_event WHERE credential_id=? AND symbol=?",
            CREDENTIAL_ID, SYMBOL);
        jdbc.update("DELETE FROM quant_strategy_position_cycle WHERE credential_id=? AND symbol=?",
            CREDENTIAL_ID, SYMBOL);
        jdbc.update("DELETE FROM quant_strategy_position_inventory WHERE credential_id=? AND symbol=?",
            CREDENTIAL_ID, SYMBOL);
        jdbc.update("DELETE FROM quant_strategy_order_intent WHERE credential_id=? AND symbol=?",
            CREDENTIAL_ID, SYMBOL);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("并发投影测试启动超时");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("并发投影测试被中断", interrupted);
        }
    }

    @FunctionalInterface
    private interface MapperInvocation {
        Object invoke(java.lang.reflect.Method method, Object[] args) throws Throwable;
    }
}
