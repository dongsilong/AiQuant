package org.dromara.quant.strategy.hedge.service;

import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.strategy.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.interceptor.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class QuantStrategyHedgeRecoveryTransactionMySqlIntegrationTest {
    private static final long ROUND_ID = 998877665544332821L;
    private static final long ORDER_ID = 998877665544332822L;
    private static final long POSITION_ID = 998877665544332823L;
    private static final long STRATEGY_ID = 998877665544332824L;
    private static final long INSTANCE_ID = 998877665544332825L;
    private static final long CREDENTIAL_ID = 998877665544332826L;
    private static final String SYMBOL = "TXROLLBACKBTC";
    private static final String IDEMPOTENCY_KEY = "hedge-recovery-tx-998877665544332821";
    private static final String CLIENT_ORDER_ID = "hedge-recovery-client-998877665544332821";

    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private QuantStrategyHedgeRoundMapper roundMapper;
    private QuantStrategyHedgeExecutionLinkService executionLink;
    private QuantStrategyHedgeRoundService roundService;
    private QuantStrategyHedgePositionLinkService positionLink;
    private QuantExecutionRecord execution;
    private QuantStrategyHedgeRecoveryService service;

    @BeforeEach
    void setUp() {
        var mysql = new DriverManagerDataSource();
        mysql.setDriverClassName("com.mysql.cj.jdbc.Driver");
        mysql.setUrl(System.getenv("QUANT_MYSQL_URL"));
        mysql.setUsername(System.getenv("QUANT_MYSQL_USER"));
        mysql.setPassword(System.getenv("QUANT_MYSQL_PASSWORD"));
        dataSource = mysql;
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM quant_strategy_hedge_round WHERE id=?", ROUND_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_hedge_round
                (id, hedge_round_key, strategy_id, instance_id, credential_id, symbol,
                 entry_kline_open_time, status, entry_equity_snapshot, long_leg_status,
                 short_leg_status, long_idempotency_key, long_client_order_id,
                 created_at, updated_at, version)
            VALUES (?, ?, ?, ?, ?, ?, ?, 'DEGRADED', 1000, 'UNKNOWN', 'FAILED', ?, ?,
                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), 0)
            """, ROUND_ID, "99887766-5544-3328-2182-000000000001", STRATEGY_ID, INSTANCE_ID,
            CREDENTIAL_ID, SYMBOL, LocalDateTime.of(2026, 12, 9, 10, 0), IDEMPOTENCY_KEY, CLIENT_ORDER_ID);

        roundMapper = mock(QuantStrategyHedgeRoundMapper.class);
        when(roundMapper.selectById(eq(ROUND_ID))).thenAnswer(invocation ->
            jdbc.queryForObject("""
                SELECT id, strategy_id, instance_id, credential_id, symbol, status, version,
                       long_leg_status, long_order_id, long_position_id,
                       long_idempotency_key, long_client_order_id
                FROM quant_strategy_hedge_round WHERE id=?
                """, (rs, rowNum) -> {
                var round = new QuantStrategyHedgeRound();
                round.setId(rs.getLong("id"));
                round.setStrategyId(rs.getLong("strategy_id"));
                round.setInstanceId(rs.getLong("instance_id"));
                round.setCredentialId(rs.getLong("credential_id"));
                round.setSymbol(rs.getString("symbol"));
                round.setStatus(rs.getString("status"));
                round.setVersion(rs.getInt("version"));
                round.setLongLegStatus(rs.getString("long_leg_status"));
                round.setLongOrderId((Long) rs.getObject("long_order_id"));
                round.setLongPositionId((Long) rs.getObject("long_position_id"));
                round.setLongIdempotencyKey(rs.getString("long_idempotency_key"));
                round.setLongClientOrderId(rs.getString("long_client_order_id"));
                return round;
            }, ROUND_ID));

        when(roundMapper.attachLongExecutionOrder(anyLong(), anyLong(), anyString(), anyString(), anyInt(), any()))
            .thenAnswer(invocation -> jdbc.update("""
                UPDATE quant_strategy_hedge_round
                SET long_order_id=?, version=version+1, updated_at=?
                WHERE id=? AND version=? AND long_idempotency_key=? AND long_client_order_id=?
                  AND long_order_id IS NULL
                  AND long_leg_status IN ('DISPATCHING', 'ACCEPTED', 'PARTIALLY_FILLED', 'OPEN', 'UNKNOWN')
                """, invocation.getArgument(1), invocation.getArgument(5), invocation.getArgument(0),
                invocation.getArgument(4), invocation.getArgument(2), invocation.getArgument(3)));

        when(roundMapper.recoverLongLegOpen(anyLong(), anyLong(), anyInt(), any()))
            .thenAnswer(invocation -> jdbc.update("""
                UPDATE quant_strategy_hedge_round
                SET long_leg_status='OPEN',
                    status=CASE WHEN short_leg_status='OPEN' THEN 'OPEN' ELSE 'DEGRADED' END,
                    version=version+1, updated_at=?
                WHERE id=? AND version=? AND status IN ('OPENING', 'DEGRADED')
                  AND long_leg_status='UNKNOWN' AND long_order_id=?
                """, invocation.getArgument(3), invocation.getArgument(0),
                invocation.getArgument(2), invocation.getArgument(1)));

        execution = new QuantExecutionRecord();
        execution.setCredentialId(CREDENTIAL_ID);
        execution.setStrategyId(STRATEGY_ID);
        execution.setStrategyInstanceId(INSTANCE_ID);
        execution.setSymbol(SYMBOL);
        execution.setIdempotencyKey(IDEMPOTENCY_KEY);
        execution.setOperationType("OPEN");
        execution.setClientOrderId(CLIENT_ORDER_ID);
        execution.setExchangeOrderId(ORDER_ID);
        execution.setExecutionStatus("RECOVERED");
        execution.setExchangeOrderStatus("FILLED");

        executionLink = mock(QuantStrategyHedgeExecutionLinkService.class);
        when(executionLink.attachConfirmedOrder(eq(ROUND_ID), eq("LONG"), anyInt())).thenAnswer(invocation -> {
            assertEquals(IDEMPOTENCY_KEY, jdbc.queryForObject(
                "SELECT long_idempotency_key FROM quant_strategy_hedge_round WHERE id=?", String.class, ROUND_ID));
            assertEquals(CLIENT_ORDER_ID, jdbc.queryForObject(
                "SELECT long_client_order_id FROM quant_strategy_hedge_round WHERE id=?", String.class, ROUND_ID));
            assertEquals(1, roundMapper.attachLongExecutionOrder(ROUND_ID, ORDER_ID, IDEMPOTENCY_KEY,
                CLIENT_ORDER_ID, invocation.getArgument(2), LocalDateTime.now()));
            return execution;
        });

        roundService = mock(QuantStrategyHedgeRoundService.class);
        positionLink = mock(QuantStrategyHedgePositionLinkService.class);
        service = transactionalProxy(new QuantStrategyHedgeRecoveryService(
            roundMapper, executionLink, roundService, positionLink));
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM quant_strategy_hedge_round WHERE id=?", ROUND_ID);
    }

    @Test
    void rollsBackOrderAndLegWritesWhenPositionBindingFailsThenRetriesWithSameIdentity() {
        var attempts = new AtomicInteger();
        doAnswer(invocation -> {
            assertEquals(1, jdbc.update("""
                UPDATE quant_strategy_hedge_round
                SET long_position_id=?, version=version+1, updated_at=?
                WHERE id=? AND version=? AND long_order_id=? AND long_leg_status='OPEN'
                  AND long_position_id IS NULL
                """, POSITION_ID, LocalDateTime.now(), ROUND_ID, invocation.getArgument(2), ORDER_ID));
            if (attempts.getAndIncrement() == 0) {
                throw new IllegalStateException("模拟持仓绑定阶段失败");
            }
            return null;
        }).when(positionLink).attachConfirmedPosition(eq(ROUND_ID), eq("LONG"), anyInt());

        assertThrows(IllegalStateException.class, () -> service.recoverConfirmedOpenLeg(ROUND_ID, "LONG"));
        assertRoundState(null, "UNKNOWN", null, 0);

        service.recoverConfirmedOpenLeg(ROUND_ID, "LONG");

        assertRoundState(ORDER_ID, "OPEN", POSITION_ID, 3);
        verify(executionLink, times(2)).attachConfirmedOrder(ROUND_ID, "LONG", 0);
        verify(positionLink, times(2)).attachConfirmedPosition(eq(ROUND_ID), eq("LONG"), anyInt());
    }

    @Test
    void commitsOrderLegAndPositionAsOneTransaction() {
        doAnswer(invocation -> {
            assertEquals(1, jdbc.update("""
                UPDATE quant_strategy_hedge_round
                SET long_position_id=?, version=version+1, updated_at=?
                WHERE id=? AND version=? AND long_order_id=? AND long_leg_status='OPEN'
                  AND long_position_id IS NULL
                """, POSITION_ID, LocalDateTime.now(), ROUND_ID, invocation.getArgument(2), ORDER_ID));
            return null;
        }).when(positionLink).attachConfirmedPosition(eq(ROUND_ID), eq("LONG"), anyInt());

        service.recoverConfirmedOpenLeg(ROUND_ID, "LONG");

        assertRoundState(ORDER_ID, "OPEN", POSITION_ID, 3);
    }

    private QuantStrategyHedgeRecoveryService transactionalProxy(QuantStrategyHedgeRecoveryService target) {
        var transactionManager = new DataSourceTransactionManager(dataSource);
        var proxyFactory = new ProxyFactory(target);
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new TransactionInterceptor(
            transactionManager, new AnnotationTransactionAttributeSource()));
        return (QuantStrategyHedgeRecoveryService) proxyFactory.getProxy();
    }

    private void assertRoundState(Long orderId, String legStatus, Long positionId, int version) {
        var row = jdbc.queryForMap("SELECT long_order_id, long_leg_status, long_position_id, version "
            + "FROM quant_strategy_hedge_round WHERE id=?", ROUND_ID);
        assertEquals(orderId, row.get("long_order_id"));
        assertEquals(legStatus, row.get("long_leg_status"));
        assertEquals(positionId, row.get("long_position_id"));
        assertEquals(version, ((Number) row.get("version")).intValue());
    }
}
