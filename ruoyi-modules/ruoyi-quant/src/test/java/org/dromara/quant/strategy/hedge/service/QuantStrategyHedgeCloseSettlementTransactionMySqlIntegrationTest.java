package org.dromara.quant.strategy.hedge.service;

import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class QuantStrategyHedgeCloseSettlementTransactionMySqlIntegrationTest {
    private static final long ROUND_ID = 998877665544333001L;
    private static final long POSITION_STATE_ID = 998877665544333002L;
    private static final long POSITION_ID = 998877665544333003L;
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
    void setUp() {
        var mysql = new DriverManagerDataSource();
        mysql.setDriverClassName("com.mysql.cj.jdbc.Driver");
        mysql.setUrl(System.getenv("QUANT_MYSQL_URL"));
        mysql.setUsername(System.getenv("QUANT_MYSQL_USER"));
        mysql.setPassword(System.getenv("QUANT_MYSQL_PASSWORD"));
        dataSource = mysql;
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM quant_strategy_position_state WHERE id=?", POSITION_STATE_ID);
        jdbc.update("DELETE FROM quant_strategy_hedge_round WHERE id=?", ROUND_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_position_state
                (id, instance_id, leg_key, position_id, position_cycle_key, status,
                 position_qty, recovery_required, unsafe_recovery, updated_at)
            VALUES (?, ?, 'LONG', ?, ?, 'EXIT_PENDING', 10, '0', '0', UTC_TIMESTAMP(3))
            """, POSITION_STATE_ID, INSTANCE_ID, POSITION_ID, "cycle-close-transaction");
        jdbc.update("""
            INSERT INTO quant_strategy_hedge_round
                (id, hedge_round_key, strategy_id, instance_id, credential_id, symbol,
                 entry_kline_open_time, status, entry_equity_snapshot, long_leg_status,
                 short_leg_status, long_position_id, created_at, updated_at, version)
            VALUES (?, ?, ?, ?, ?, ?, ?, 'CLOSING', 1000, 'CLOSING', 'OPEN', ?,
                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), 4)
            """, ROUND_ID, "99887766-5544-3328-2182-000000000002", STRATEGY_ID,
            INSTANCE_ID, CREDENTIAL_ID, SYMBOL, LocalDateTime.of(2026, 12, 10, 8, 0), POSITION_ID);

        verifier = mock(QuantStrategyHedgeCloseFactVerifier.class);
        when(verifier.verify(ROUND_ID, "LONG")).thenReturn(new QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts(
            ROUND_ID, INSTANCE_ID, "LONG", POSITION_ID, "cycle-close-transaction",
            "close-key-transaction", "close-client-transaction", 4, 700L,
            new BigDecimal("6"), new BigDecimal("4")));

        positions = mock(StrategyPositionStateService.class);
        doAnswer(invocation -> {
            BigDecimal remaining = invocation.getArgument(6);
            int updated = jdbc.update("""
                UPDATE quant_strategy_position_state
                SET status=?, position_qty=?, updated_at=UTC_TIMESTAMP(3)
                WHERE id=? AND instance_id=? AND position_id=? AND position_cycle_key=?
                  AND leg_key='LONG' AND status='EXIT_PENDING'
                """, remaining.signum() == 0 ? "CLOSED" : "OPEN", remaining,
                POSITION_STATE_ID, invocation.getArgument(0), invocation.getArgument(2), invocation.getArgument(3));
            assertEquals(1, updated, "LONG 持仓腿必须恰好更新一行");
            return new QuantStrategyPositionState();
        }).when(positions).settleConfirmedHedgeLegClose(
            anyLong(), anyString(), anyLong(), anyString(), anyString(), anyString(), any(BigDecimal.class));

        rounds = mock(QuantStrategyHedgeRoundService.class);
        AtomicBoolean failAfterRoundWrite = new AtomicBoolean(true);
        doAnswer(invocation -> {
            int updated = jdbc.update("""
                UPDATE quant_strategy_hedge_round
                SET long_leg_status=?, status=CASE
                    WHEN ?='CLOSED' AND short_leg_status='CLOSED' THEN 'CLOSED'
                    WHEN ?='OPEN' AND short_leg_status='OPEN' THEN 'OPEN'
                    ELSE 'CLOSING' END,
                    version=version+1, updated_at=UTC_TIMESTAMP(3)
                WHERE id=? AND version=? AND status='CLOSING'
                  AND long_leg_status='CLOSING' AND long_position_id=?
                """, invocation.getArgument(3), invocation.getArgument(3), invocation.getArgument(3),
                invocation.getArgument(0), invocation.getArgument(4), invocation.getArgument(2));
            if (updated != 1) {
                throw new QuantStrategyHedgeRoundService.RoundConflictException(ROUND_ID);
            }
            if (failAfterRoundWrite.getAndSet(false)) {
                throw new IllegalStateException("模拟轮次CAS更新后事务失败");
            }
            return null;
        }).when(rounds).settleLegClose(anyLong(), anyString(), anyLong(), anyString(), anyInt());

        var target = new QuantStrategyHedgeCloseSettlementCoordinator(verifier, positions, rounds);
        var proxyFactory = new ProxyFactory(target);
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new TransactionInterceptor(
            new DataSourceTransactionManager(dataSource), new AnnotationTransactionAttributeSource()));
        coordinator = (QuantStrategyHedgeCloseSettlementCoordinator) proxyFactory.getProxy();
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM quant_strategy_position_state WHERE id=?", POSITION_STATE_ID);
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

    private void assertPositionState(String status, BigDecimal quantity) {
        var row = jdbc.queryForMap("""
            SELECT status, position_qty FROM quant_strategy_position_state WHERE id=?
            """, POSITION_STATE_ID);
        assertEquals(status, row.get("status"));
        assertEquals(0, quantity.compareTo((BigDecimal) row.get("position_qty")));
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
