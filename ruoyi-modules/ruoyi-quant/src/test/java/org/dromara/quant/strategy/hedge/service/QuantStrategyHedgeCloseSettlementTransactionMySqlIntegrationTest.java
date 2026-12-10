package org.dromara.quant.strategy.hedge.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.framework.ProxyFactory;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class QuantStrategyHedgeCloseSettlementTransactionMySqlIntegrationTest {
    private static final long ROUND_ID = 998877665544333001L;
    private static final long POSITION_STATE_ID = 998877665544333002L;
    private static final long POSITION_ID = 998877665544333003L;
    private static final long SHORT_POSITION_STATE_ID = 998877665544333007L;
    private static final long SHORT_POSITION_ID = 998877665544333008L;
    private static final long STRATEGY_ID = 998877665544333004L;
    private static final long INSTANCE_ID = 998877665544333005L;
    private static final long CREDENTIAL_ID = 998877665544333006L;
    private static final String SYMBOL = "TXCLOSEBTC";

    private JdbcTemplate jdbc;
    private DataSource dataSource;
    private QuantStrategyHedgeCloseFactVerifier verifier;
    private StrategyPositionStateService positions;
    private QuantStrategyHedgeRoundService rounds;
    private QuantStrategyHedgeCloseSettlementCoordinator coordinator;

    @BeforeEach
    void setUp() throws Exception {
        var mysql = new DriverManagerDataSource();
        mysql.setDriverClassName("com.mysql.cj.jdbc.Driver");
        mysql.setUrl(System.getenv("QUANT_MYSQL_URL"));
        mysql.setUsername(System.getenv("QUANT_MYSQL_USER"));
        mysql.setPassword(System.getenv("QUANT_MYSQL_PASSWORD"));
        dataSource = mysql;
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM quant_strategy_position_state WHERE id IN (?, ?)", POSITION_STATE_ID, SHORT_POSITION_STATE_ID);
        jdbc.update("DELETE FROM quant_strategy_hedge_round WHERE id=?", ROUND_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_position_state
                (id, instance_id, leg_key, position_id, position_cycle_key, status,
                 position_qty, pending_action, pending_idempotency_key, pending_client_order_id,
                 recovery_required, unsafe_recovery, version, updated_at)
            VALUES (?, ?, 'LONG', ?, ?, 'EXIT_PENDING', 10, 'CLOSE',
                    'close-key-transaction', 'close-client-transaction', '0', '0', 4, UTC_TIMESTAMP(3))
            """, POSITION_STATE_ID, INSTANCE_ID, POSITION_ID, "cycle-close-transaction");
        jdbc.update("""
            INSERT INTO quant_strategy_position_state
                (id, instance_id, leg_key, position_id, position_cycle_key, status,
                 position_qty, pending_action, pending_idempotency_key, pending_client_order_id,
                 recovery_required, unsafe_recovery, version, updated_at)
            VALUES (?, ?, 'SHORT', ?, ?, 'EXIT_PENDING', 10, 'CLOSE',
                    'short-close-key-transaction', 'short-close-client-transaction', '0', '0', 4, UTC_TIMESTAMP(3))
            """, SHORT_POSITION_STATE_ID, INSTANCE_ID, SHORT_POSITION_ID, "cycle-short-close-transaction");
        jdbc.update("""
            INSERT INTO quant_strategy_hedge_round
                (id, hedge_round_key, strategy_id, instance_id, credential_id, symbol,
                 entry_kline_open_time, status, entry_equity_snapshot, long_leg_status,
                 short_leg_status, long_position_id, short_position_id, created_at, updated_at, version)
            VALUES (?, ?, ?, ?, ?, ?, ?, 'CLOSING', 1000, 'CLOSING', 'OPEN', ?, ?,
                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), 4)
            """, ROUND_ID, "99887766-5544-3328-2182-000000000002", STRATEGY_ID,
            INSTANCE_ID, CREDENTIAL_ID, SYMBOL, LocalDateTime.of(2026, 12, 10, 8, 0), POSITION_ID, SHORT_POSITION_ID);

        verifier = mock(QuantStrategyHedgeCloseFactVerifier.class);
        when(verifier.verify(ROUND_ID, "LONG")).thenReturn(
            new QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts(
                ROUND_ID, INSTANCE_ID, "LONG", POSITION_ID, "cycle-close-transaction",
                "close-key-transaction", "close-client-transaction", 3, 700L,
                new BigDecimal("6"), new BigDecimal("4")),
            new QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts(
                ROUND_ID, INSTANCE_ID, "LONG", POSITION_ID, "cycle-close-transaction",
                "close-key-transaction", "close-client-transaction", 4, 700L,
                new BigDecimal("6"), new BigDecimal("4")));

        when(verifier.verify(ROUND_ID, "SHORT")).thenReturn(
            new QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts(
                ROUND_ID, INSTANCE_ID, "SHORT", SHORT_POSITION_ID, "cycle-short-close-transaction",
                "short-close-key-transaction", "short-close-client-transaction", 4, 701L,
                new BigDecimal("6"), new BigDecimal("4")));

        var mybatisConfiguration = new MybatisConfiguration();
        mybatisConfiguration.addMapper(QuantStrategyPositionStateMapper.class);
        mybatisConfiguration.addMapper(QuantStrategyHedgeRoundMapper.class);
        mybatisConfiguration.setEnvironment(
            new Environment("mysql-test", new SpringManagedTransactionFactory(), dataSource));
        var mapperResource = new ClassPathResource("mapper/quant/QuantStrategyPositionStateMapper.xml");
        try (var mapperInput = mapperResource.getInputStream()) {
            new XMLMapperBuilder(mapperInput, mybatisConfiguration, mapperResource.toString(),
                mybatisConfiguration.getSqlFragments()).parse();
        }
        var sessionFactory = new SqlSessionFactoryBuilder().build(mybatisConfiguration);
        var sqlSessionTemplate = new SqlSessionTemplate(sessionFactory);
        positions = new StrategyPositionStateService(sqlSessionTemplate.getMapper(QuantStrategyPositionStateMapper.class));
        rounds = new QuantStrategyHedgeRoundService(sqlSessionTemplate.getMapper(QuantStrategyHedgeRoundMapper.class));

        var target = new QuantStrategyHedgeCloseSettlementCoordinator(verifier, positions, rounds);
        var proxyFactory = new ProxyFactory(target);
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new TransactionInterceptor(
            new DataSourceTransactionManager(dataSource), new AnnotationTransactionAttributeSource()));
        coordinator = (QuantStrategyHedgeCloseSettlementCoordinator) proxyFactory.getProxy();
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM quant_strategy_position_state WHERE id IN (?, ?)", POSITION_STATE_ID, SHORT_POSITION_STATE_ID);
        jdbc.update("DELETE FROM quant_strategy_hedge_round WHERE id=?", ROUND_ID);
    }

    @Test
    void rollsBackPositionAndRoundTogetherWhenRoundSettlementFailsThenRetries() {
        assertThrows(IllegalStateException.class, () -> coordinator.settle(ROUND_ID, "LONG"));
        assertPositionState("EXIT_PENDING", new BigDecimal("10"));
        assertRoundState("CLOSING", "CLOSING", 4);

        var facts = coordinator.settle(ROUND_ID, "LONG");

        assertEquals(new BigDecimal("4"), facts.remainingQuantity());
        assertPositionState("OPEN", new BigDecimal("4"));
        assertRoundState("OPEN", "OPEN", 5);
        verify(verifier, times(2)).verify(ROUND_ID, "LONG");
    }

    @Test
    void settlesShortLegPartialCloseAndReopensRoundWhenLongLegIsOpen() {
        jdbc.update("""
            UPDATE quant_strategy_hedge_round
            SET status='CLOSING', long_leg_status='OPEN', short_leg_status='CLOSING'
            WHERE id=?
            """, ROUND_ID);

        var facts = coordinator.settle(ROUND_ID, "SHORT");

        assertEquals(new BigDecimal("4"), facts.remainingQuantity());
        assertShortPositionState("OPEN", new BigDecimal("4"));
        assertRoundState("OPEN", "OPEN", 5);
        assertShortLegStatus("OPEN");
    }

    @Test
    void closesRoundWhenFinalOpenLegIsFullySettled() {
        jdbc.update("""
            UPDATE quant_strategy_position_state
            SET status='CLOSED', position_qty=0, pending_action=NULL,
                pending_idempotency_key=NULL, pending_client_order_id=NULL,
                pending_order_id=NULL, pending_order_time=NULL, version=5
            WHERE id=?
            """, SHORT_POSITION_STATE_ID);
        jdbc.update("""
            UPDATE quant_strategy_hedge_round
            SET short_leg_status='CLOSED'
            WHERE id=?
            """, ROUND_ID);
        assertShortPositionState("CLOSED", BigDecimal.ZERO);
        when(verifier.verify(ROUND_ID, "LONG")).thenReturn(
            new QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts(
                ROUND_ID, INSTANCE_ID, "LONG", POSITION_ID, "cycle-close-transaction",
                "close-key-transaction", "close-client-transaction", 4, 700L,
                new BigDecimal("10"), BigDecimal.ZERO));

        var facts = coordinator.settle(ROUND_ID, "LONG");

        assertEquals(BigDecimal.ZERO, facts.remainingQuantity());
        assertPositionState("CLOSED", BigDecimal.ZERO);
        assertRoundState("CLOSED", "CLOSED", 5);
        assertShortLegStatus("CLOSED");
    }

    @Test
    void closesRoundWhenShortLegIsTheFinalOpenLeg() {
        jdbc.update("""
            UPDATE quant_strategy_position_state
            SET status='CLOSED', position_qty=0, pending_action=NULL,
                pending_idempotency_key=NULL, pending_client_order_id=NULL,
                pending_order_id=NULL, pending_order_time=NULL, version=5
            WHERE id=?
            """, POSITION_STATE_ID);
        jdbc.update("""
            UPDATE quant_strategy_hedge_round
            SET long_leg_status='CLOSED'
            WHERE id=?
            """, ROUND_ID);
        assertPositionState("CLOSED", BigDecimal.ZERO);
        when(verifier.verify(ROUND_ID, "SHORT")).thenReturn(
            new QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts(
                ROUND_ID, INSTANCE_ID, "SHORT", SHORT_POSITION_ID, "cycle-short-close-transaction",
                "short-close-key-transaction", "short-close-client-transaction", 4, 701L,
                new BigDecimal("10"), BigDecimal.ZERO));

        var facts = coordinator.settle(ROUND_ID, "SHORT");

        assertEquals(BigDecimal.ZERO, facts.remainingQuantity());
        assertShortPositionState("CLOSED", BigDecimal.ZERO);
        assertRoundState("CLOSED", "CLOSED", 5);
        assertShortLegStatus("CLOSED");
    }

    private void assertShortLegStatus(String expectedStatus) {
        assertEquals(expectedStatus, jdbc.queryForObject(
            "SELECT short_leg_status FROM quant_strategy_hedge_round WHERE id=?", String.class, ROUND_ID));
    }

    private void assertShortPositionState(String status, BigDecimal quantity) {
        var row = jdbc.queryForMap("""
            SELECT status, position_qty, version, pending_action
            FROM quant_strategy_position_state WHERE id=?
            """, SHORT_POSITION_STATE_ID);
        assertEquals(status, row.get("status"));
        assertEquals(0, quantity.compareTo((BigDecimal) row.get("position_qty")));
        assertEquals("EXIT_PENDING".equals(status) ? 4 : 5, ((Number) row.get("version")).intValue());
        assertEquals("EXIT_PENDING".equals(status) ? "CLOSE" : null, row.get("pending_action"));
    }

    private void assertPositionState(String status, BigDecimal quantity) {
        var row = jdbc.queryForMap("""
            SELECT status, position_qty, version, pending_action
            FROM quant_strategy_position_state WHERE id=?
            """, POSITION_STATE_ID);
        assertEquals(status, row.get("status"));
        assertEquals(0, quantity.compareTo((BigDecimal) row.get("position_qty")));
        assertEquals("EXIT_PENDING".equals(status) ? 4 : 5, ((Number) row.get("version")).intValue());
        assertEquals("EXIT_PENDING".equals(status) ? "CLOSE" : null, row.get("pending_action"));
    }

    private void assertRoundState(String status, String legStatus, int version) {
        var row = jdbc.queryForMap("""
            SELECT status, long_leg_status, version FROM quant_strategy_hedge_round WHERE id=?
            """, ROUND_ID);
        assertEquals(status, row.get("status"));
        assertEquals(legStatus, row.get("long_leg_status"));
        assertEquals(version, ((Number) row.get("version")).intValue());
    }
}
