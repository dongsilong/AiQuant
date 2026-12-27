package org.dromara.quant.strategy.dualhedge.hedge.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.execution.StrategyOrderIntentMapper;
import org.dromara.quant.execution.StrategyFillJournalService;
import org.dromara.quant.reconcile.StrategyFillSyncCursorService;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgePositionStateMapper;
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
import java.util.List;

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
    private static final long EXECUTION_ID = 998877665544333009L;
    private static final long SHORT_EXECUTION_ID = 998877665544333014L;
    private static final long ORDER_ID = 998877665544333010L;
    private static final long SECOND_EXECUTION_ID = 998877665544333017L;
    private static final long SECOND_ORDER_ID = 998877665544333016L;
    private static final long SECOND_CLOSE_TRADE_ID = 998877665544333015L;
    private static final long THIRD_EXECUTION_ID = 998877665544333018L;
    private static final long THIRD_ORDER_ID = 998877665544333019L;
    private static final long THIRD_CLOSE_TRADE_ID = 998877665544333020L;
    private static final long FOURTH_EXECUTION_ID = 998877665544333021L;
    private static final long FOURTH_ORDER_ID = 998877665544333022L;
    private static final long FOURTH_CLOSE_TRADE_ID = 998877665544333023L;
    private static final String SYMBOL = "TXCLOSEBTC";

    private JdbcTemplate jdbc;
    private DataSource dataSource;
    private QuantStrategyHedgeCloseFactVerifier verifier;
    private StrategyPositionStateService positions;
    private DualHedgePositionStateService hedgePositions;
    private ExecutionRecordService executions;
    private QuantStrategyHedgeRoundService rounds;
    private QuantStrategyHedgeCloseSettlementCoordinator coordinator;
    private QuantStrategyHedgeCloseSettlementCoordinator realVerifierCoordinator;
    private StrategyOrderIntentMapper orderIntents;

    @BeforeEach
    void setUp() throws Exception {
        var mysql = new DriverManagerDataSource();
        mysql.setDriverClassName("com.mysql.cj.jdbc.Driver");
        mysql.setUrl(System.getenv("QUANT_MYSQL_URL"));
        mysql.setUsername(System.getenv("QUANT_MYSQL_USER"));
        mysql.setPassword(System.getenv("QUANT_MYSQL_PASSWORD"));
        dataSource = mysql;
        jdbc = new JdbcTemplate(dataSource);
        deleteVerifierFacts();
        jdbc.update("DELETE FROM quant_strategy_position_state WHERE id IN (?, ?)", POSITION_STATE_ID, SHORT_POSITION_STATE_ID);
        jdbc.update("DELETE FROM quant_strategy_hedge_round WHERE id=?", ROUND_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_position_state
                (id, instance_id, leg_key, position_id, position_cycle_key, status, direction,
                 position_qty, pending_action, pending_idempotency_key, pending_client_order_id,
                 recovery_required, unsafe_recovery, version, updated_at)
            VALUES (?, ?, 'LONG', ?, ?, 'EXIT_PENDING', 'LONG', 10, 'CLOSE',
                    'close-key-transaction', 'close-client-transaction', '0', '0', 4, UTC_TIMESTAMP(3))
            """, POSITION_STATE_ID, INSTANCE_ID, POSITION_ID, "cycle-close-transaction");
        jdbc.update("""
            INSERT INTO quant_strategy_position_state
                (id, instance_id, leg_key, position_id, position_cycle_key, status, direction,
                 position_qty, pending_action, pending_idempotency_key, pending_client_order_id,
                 recovery_required, unsafe_recovery, version, updated_at)
            VALUES (?, ?, 'SHORT', ?, ?, 'EXIT_PENDING', 'SHORT', 10, 'CLOSE',
                    'short-close-key-transaction', 'short-close-client-transaction', '0', '0', 4, UTC_TIMESTAMP(3))
            """, SHORT_POSITION_STATE_ID, INSTANCE_ID, SHORT_POSITION_ID, "cycle-short-close-transaction");
        jdbc.update("""
            INSERT INTO quant_strategy_hedge_round
                (id, hedge_round_key, strategy_id, instance_id, credential_id, symbol,
                 entry_kline_open_time, status, entry_equity_snapshot, long_leg_status,
                 short_leg_status, long_position_id, short_position_id, long_idempotency_key,
                 long_client_order_id, short_idempotency_key, short_client_order_id,
                 created_at, updated_at, version)
            VALUES (?, ?, ?, ?, ?, ?, ?, 'CLOSING', 1000, 'CLOSING', 'OPEN', ?, ?,
                    'close-key-transaction', 'close-client-transaction',
                    'short-close-key-transaction', 'short-close-client-transaction',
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
        mybatisConfiguration.addMapper(QuantStrategyHedgePositionStateMapper.class);
        mybatisConfiguration.addMapper(QuantExecutionRecordMapper.class);
        mybatisConfiguration.addMapper(QuantOrderMapper.class);
        mybatisConfiguration.addMapper(StrategyOrderIntentMapper.class);
        mybatisConfiguration.addMapper(StrategyFillAllocationMapper.class);
        mybatisConfiguration.setEnvironment(
            new Environment("mysql-test", new SpringManagedTransactionFactory(), dataSource));
        for (String mapperPath : new String[] {
            "mapper/quant/QuantStrategyPositionStateMapper.xml",
            "mapper/quant/QuantExecutionRecordMapper.xml",
            "mapper/quant/StrategyOrderIntentMapper.xml",
            "mapper/quant/StrategyFillAllocationMapper.xml",
            "mapper/quant/strategy/dualhedge/QuantStrategyHedgeRoundMapper.xml",
            "mapper/quant/strategy/dualhedge/hedge/QuantStrategyHedgePositionStateMapper.xml",
            "mapper/quant/QuantOrderMapper.xml"
        }) {
            var mapperResource = new ClassPathResource(mapperPath);
            try (var mapperInput = mapperResource.getInputStream()) {
                new XMLMapperBuilder(mapperInput, mybatisConfiguration, mapperResource.toString(),
                    mybatisConfiguration.getSqlFragments()).parse();
            }
        }
        var sessionFactory = new SqlSessionFactoryBuilder().build(mybatisConfiguration);
        var sqlSessionTemplate = new SqlSessionTemplate(sessionFactory);
        positions = new StrategyPositionStateService(sqlSessionTemplate.getMapper(QuantStrategyPositionStateMapper.class));
        hedgePositions = new DualHedgePositionStateService(positions,
            sqlSessionTemplate.getMapper(QuantStrategyHedgePositionStateMapper.class));
        var roundMapper = sqlSessionTemplate.getMapper(QuantStrategyHedgeRoundMapper.class);
        rounds = new QuantStrategyHedgeRoundService(roundMapper);
        var fillSyncCursor = mock(StrategyFillSyncCursorService.class);
        when(fillSyncCursor.isCompleteThrough(anyLong(), anyString(), any())).thenReturn(true);
        executions = new ExecutionRecordService(sqlSessionTemplate.getMapper(QuantExecutionRecordMapper.class));
        var realVerifier = new QuantStrategyHedgeCloseFactVerifier(
            roundMapper, positions,
            executions,
            sqlSessionTemplate.getMapper(QuantOrderMapper.class),
            sqlSessionTemplate.getMapper(StrategyOrderIntentMapper.class),
            sqlSessionTemplate.getMapper(StrategyFillAllocationMapper.class),
            mock(StrategyFillJournalService.class),
            fillSyncCursor);
        orderIntents = sqlSessionTemplate.getMapper(StrategyOrderIntentMapper.class);

        var target = new QuantStrategyHedgeCloseSettlementCoordinator(verifier, executions, positions, hedgePositions, rounds,
            mock(QuantStrategyMapper.class), mock(QuantSymbolMapper.class), mock(StrategyTradeNotificationCapability.class));
        var proxyFactory = new ProxyFactory(target);
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new TransactionInterceptor(
            new DataSourceTransactionManager(dataSource), new AnnotationTransactionAttributeSource()));
        coordinator = (QuantStrategyHedgeCloseSettlementCoordinator) proxyFactory.getProxy();

        var realTarget = new QuantStrategyHedgeCloseSettlementCoordinator(realVerifier, executions, positions, hedgePositions, rounds,
            mock(QuantStrategyMapper.class), mock(QuantSymbolMapper.class), mock(StrategyTradeNotificationCapability.class));
        var realProxyFactory = new ProxyFactory(realTarget);
        realProxyFactory.setProxyTargetClass(true);
        realProxyFactory.addAdvice(new TransactionInterceptor(
            new DataSourceTransactionManager(dataSource), new AnnotationTransactionAttributeSource()));
        realVerifierCoordinator = (QuantStrategyHedgeCloseSettlementCoordinator) realProxyFactory.getProxy();
    }

    @AfterEach
    void tearDown() {
        deleteVerifierFacts();
        jdbc.update("DELETE FROM quant_strategy_position_state WHERE id IN (?, ?)", POSITION_STATE_ID, SHORT_POSITION_STATE_ID);
        jdbc.update("DELETE FROM quant_strategy_hedge_round WHERE id=?", ROUND_ID);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"safe", "old-unknown", "current-ticket", "active-claim"})
    void rebindsLegacyStopCloseOnlyBeforeDispatchAndKeepsTheOldIntent(String scenario) {
        String cycle = "cycle-close-transaction";
        String oldCycle = "cycle-close-prior";
        String key = "dualhedge-stop-trigger:" + POSITION_ID + ":" + cycle;
        String oldKey = "dualhedge-stop-trigger:" + POSITION_ID + ":" + oldCycle;
        String oldClient = "QHST" + POSITION_ID;
        String newClient = org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent.clientOrderId(POSITION_ID, cycle);
        var now = LocalDateTime.now(java.time.ZoneOffset.UTC);
        try {
            jdbc.update("""
                UPDATE quant_strategy_position_state SET pending_idempotency_key=?, pending_client_order_id=? WHERE id=?
                """, key, oldClient, POSITION_STATE_ID);
            jdbc.update("""
                INSERT INTO quant_execution_record
                    (id,credential_id,strategy_id,strategy_instance_id,position_id,position_cycle_key,operation_type,symbol,
                     target_quantity,idempotency_key,client_order_id,execution_status,created_at,updated_at)
                VALUES (?,?,?,?,?,?,'CLOSE',?,10,?,?,'RESERVED',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, EXECUTION_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, POSITION_ID, cycle, SYMBOL, key, oldClient);
            jdbc.update("""
                INSERT INTO quant_order_dispatch_ticket
                    (credential_id,symbol,idempotency_key,operation_type,client_order_id,strategy_instance_id,lease_epoch,dispatch_status)
                VALUES (?,?,?,'CLOSE',?,?,11,?)
                """, CREDENTIAL_ID, SYMBOL, oldKey, oldClient, INSTANCE_ID,
                "old-unknown".equals(scenario) ? "UNKNOWN" : "FAILED_NOT_SENT");
            jdbc.update("""
                INSERT INTO quant_strategy_pre_dispatch_intent
                    (credential_id,symbol,idempotency_key,client_order_id,strategy_id,strategy_instance_id,operation_type,
                     position_side,exchange_side,position_cycle_key,lease_epoch)
                VALUES (?,?,?,?,?,?,'CLOSE','LONG','SELL',?,11)
                """, CREDENTIAL_ID, SYMBOL, oldKey, oldClient, STRATEGY_ID, INSTANCE_ID, oldCycle);
            if ("current-ticket".equals(scenario)) {
                jdbc.update("""
                    INSERT INTO quant_order_dispatch_ticket
                        (credential_id,symbol,idempotency_key,operation_type,client_order_id,strategy_instance_id,lease_epoch,dispatch_status)
                    VALUES (?,?,?,'CLOSE',?,?,11,'DISPATCHING')
                    """, CREDENTIAL_ID, SYMBOL, key, oldClient, INSTANCE_ID);
            }
            if ("active-claim".equals(scenario)) {
                jdbc.update("UPDATE quant_execution_record SET claim_token='owned', claim_until=? WHERE id=?",
                    now.plusMinutes(2), EXECUTION_ID);
            }

            var tx = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(dataSource));
            boolean safe = "safe".equals(scenario);
            assertEquals(Boolean.valueOf(safe), tx.execute(status -> {
                rounds.findByIdForUpdate(ROUND_ID);
                var execution = executions.findForUpdate(CREDENTIAL_ID, key);
                positions.findByInstanceForUpdate(INSTANCE_ID, "LONG");
                boolean changed = executions.rebindUnsentLegacyStopClose(execution, "LONG", newClient, now);
                if (changed) {
                    assertEquals(newClient, execution.getClientOrderId());
                    assertTrue(executions.claimReservedManualClose(execution, "new-claim", now, now.plusMinutes(2)));
                }
                return changed;
            }));
            String expected = safe ? newClient : oldClient;
            assertEquals(expected, jdbc.queryForObject("SELECT pending_client_order_id FROM quant_strategy_position_state WHERE id=?",
                String.class, POSITION_STATE_ID));
            assertEquals(expected, jdbc.queryForObject("SELECT client_order_id FROM quant_execution_record WHERE id=?",
                String.class, EXECUTION_ID));
            assertEquals(oldClient, jdbc.queryForObject(
                "SELECT client_order_id FROM quant_strategy_pre_dispatch_intent WHERE credential_id=? AND idempotency_key=?",
                String.class, CREDENTIAL_ID, oldKey));
        } finally {
            jdbc.update("DELETE FROM quant_strategy_pre_dispatch_intent WHERE credential_id=? AND idempotency_key=?", CREDENTIAL_ID, oldKey);
            jdbc.update("DELETE FROM quant_order_dispatch_ticket WHERE credential_id=? AND idempotency_key IN (?,?)", CREDENTIAL_ID, oldKey, key);
        }
    }

    @Test
    void definitelyFailedCloseRestoresPositionAndRoundAtomicallyAndIsIdempotent() {
        jdbc.update("""
            INSERT INTO quant_execution_record
                (id, credential_id, strategy_id, strategy_instance_id, position_id,
                 position_cycle_key, operation_type, symbol, target_quantity,
                 idempotency_key, client_order_id, execution_status,
                 exchange_order_id, exchange_order_status, paper_settled, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'CLOSE', ?, 5,
                    'close-key-transaction', 'close-client-transaction', 'FAILED',
                    NULL, NULL, '0', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, EXECUTION_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, POSITION_ID,
            "cycle-close-transaction", SYMBOL);

        assertTrue(coordinator.recoverDefinitelyFailed(ROUND_ID, "LONG"));

        assertPositionState("OPEN", new BigDecimal("10"));
        assertRoundState("OPEN", "OPEN", 5);
        assertFalse(coordinator.recoverDefinitelyFailed(ROUND_ID, "LONG"));
        assertPositionState("OPEN", new BigDecimal("10"));
        assertRoundState("OPEN", "OPEN", 5);
        assertEquals("FAILED", jdbc.queryForObject(
            "SELECT execution_status FROM quant_execution_record WHERE id=?", String.class, EXECUTION_ID));
    }

    @Test
    void twoDefinitelyFailedLegsRecoverSequentiallyWithoutClosingTheRound() {
        jdbc.update("""
            INSERT INTO quant_execution_record
                (id, credential_id, strategy_id, strategy_instance_id, position_id,
                 position_cycle_key, operation_type, symbol, target_quantity,
                 idempotency_key, client_order_id, execution_status,
                 exchange_order_id, exchange_order_status, paper_settled, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'CLOSE', ?, 5,
                    'close-key-transaction', 'close-client-transaction', 'FAILED',
                    NULL, NULL, '0', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3)),
                   (?, ?, ?, ?, ?, ?, 'CLOSE', ?, 5,
                    'short-close-key-transaction', 'short-close-client-transaction', 'FAILED',
                    NULL, NULL, '0', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, EXECUTION_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, POSITION_ID,
            "cycle-close-transaction", SYMBOL,
            SHORT_EXECUTION_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, SHORT_POSITION_ID,
            "cycle-short-close-transaction", SYMBOL);
        jdbc.update("""
            UPDATE quant_strategy_hedge_round
            SET short_leg_status='CLOSING'
            WHERE id=?
            """, ROUND_ID);

        assertTrue(coordinator.recoverDefinitelyFailed(ROUND_ID, "LONG"));
        assertRoundState("CLOSING", "OPEN", 5);
        assertTrue(coordinator.recoverDefinitelyFailed(ROUND_ID, "SHORT"));

        assertPositionState("OPEN", new BigDecimal("10"));
        assertShortPositionState("OPEN", new BigDecimal("10"));
        assertRoundState("OPEN", "OPEN", 6);
        assertShortLegStatus("OPEN");
        assertEquals(List.of("FAILED", "FAILED"), jdbc.queryForList("""
            SELECT execution_status FROM quant_execution_record
            WHERE id IN (?, ?) ORDER BY id
            """, String.class, EXECUTION_ID, SHORT_EXECUTION_ID));
    }

    @Test
    void rejectsExecutedQuantityMismatchAndRollsBackPositionAndRoundTogether() {
        when(verifier.verify(ROUND_ID, "LONG")).thenReturn(
            new QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts(
                ROUND_ID, INSTANCE_ID, "LONG", POSITION_ID, "cycle-close-transaction",
                "close-key-transaction", "close-client-transaction", 3, 700L,
                new BigDecimal("5"), new BigDecimal("4")));

        assertThrows(IllegalStateException.class, () -> coordinator.settle(ROUND_ID, "LONG"));

        assertPositionState("EXIT_PENDING", new BigDecimal("10"));
        assertRoundState("CLOSING", "CLOSING", 4);
    }

    @Test
    void realVerifierSettlesPartialCloseFromMySqlExecutionOrderIntentAndFillFacts() {
        insertVerifierFacts("CONFIRMED");
        assertEquals(List.of(ORDER_ID), orderIntents.findCloseOrderIdsByCycle(
            CREDENTIAL_ID, SYMBOL, INSTANCE_ID, "cycle-close-transaction", "LONG", "SELL",
            new BigDecimal("10")));

        var facts = realVerifierCoordinator.settle(ROUND_ID, "LONG");

        assertEquals(0, new BigDecimal("2").compareTo(facts.executedQuantity()));
        assertEquals(0, new BigDecimal("8").compareTo(facts.remainingQuantity()));
        assertPositionState("OPEN", new BigDecimal("8"));
        assertRoundState("OPEN", "OPEN", 5);
    }

    @Test
    void realVerifierSettlesTwoPartialFirstTakeProfitsWithFreshExecutionIdentity() {
        jdbc.update("""
            UPDATE quant_strategy_position_state
            SET pending_action='FIRST_TAKE_PROFIT',
                first_take_profit_target_qty=4,
                first_take_profit_executed_qty=0
            WHERE id=?
            """, POSITION_STATE_ID);
        insertVerifierFacts("CONFIRMED");

        var firstFacts = realVerifierCoordinator.settle(ROUND_ID, "LONG");

        assertEquals(0, new BigDecimal("2").compareTo(firstFacts.executedQuantity()));
        assertEquals(0, new BigDecimal("8").compareTo(firstFacts.remainingQuantity()));
        assertPositionState("OPEN", new BigDecimal("8"));
        assertEquals(0, new BigDecimal("2").compareTo(jdbc.queryForObject(
            "SELECT first_take_profit_executed_qty FROM quant_strategy_position_state WHERE id=?",
            BigDecimal.class, POSITION_STATE_ID)));
        assertEquals(Boolean.FALSE, jdbc.queryForObject(
            "SELECT first_take_profit_triggered FROM quant_strategy_position_state WHERE id=?",
            Boolean.class, POSITION_STATE_ID));

        assertEquals(1, jdbc.update("""
            UPDATE quant_strategy_hedge_round
            SET status='CLOSING', long_leg_status='CLOSING',
                version=version+1, updated_at=UTC_TIMESTAMP(3)
            WHERE id=? AND status='OPEN' AND long_leg_status='OPEN'
            """, ROUND_ID));
        assertEquals(1, jdbc.update("""
            UPDATE quant_strategy_position_state
            SET status='EXIT_PENDING', pending_action='FIRST_TAKE_PROFIT',
                pending_idempotency_key='close-key-transaction-second',
                pending_client_order_id='close-client-transaction-second',
                version=version+1, updated_at=UTC_TIMESTAMP(3)
            WHERE id=? AND status='OPEN' AND position_qty=8
            """, POSITION_STATE_ID));
        jdbc.update("""
            INSERT INTO quant_execution_record
                (id, credential_id, strategy_id, strategy_instance_id, position_id,
                 position_cycle_key, operation_type, symbol, target_quantity, idempotency_key,
                 client_order_id, exchange_order_id, execution_status, exchange_order_status,
                 created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'CLOSE', ?, 2, 'close-key-transaction-second',
                    'close-client-transaction-second', ?, 'CONFIRMED', 'CANCELED',
                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, SECOND_EXECUTION_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, POSITION_ID,
            "cycle-close-transaction", SYMBOL, SECOND_ORDER_ID);
        jdbc.update("""
            INSERT INTO quant_order
                (id, credential_id, strategy_id, strategy_instance_id, symbol, exchange_order_id,
                 client_order_id, side, order_type, status, position_side, original_quantity,
                 executed_quantity, reduce_only, close_position, idempotency_key, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'close-client-transaction-second', 'SELL', 'MARKET', 'CANCELED',
                    'LONG', 2, 2, '0', '0', 'close-order-key-transaction-second',
                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, SECOND_ORDER_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, SYMBOL, SECOND_ORDER_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent
                (credential_id, symbol, exchange_order_id, strategy_id, strategy_instance_id,
                 position_side, fill_role, exchange_side, client_order_id, position_cycle_key)
            VALUES (?, ?, ?, ?, ?, 'LONG', 'CLOSE', 'SELL',
                    'close-client-transaction-second', 'cycle-close-transaction')
            """, CREDENTIAL_ID, SYMBOL, SECOND_ORDER_ID, STRATEGY_ID, INSTANCE_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation
                (credential_id, symbol, exchange_trade_id, exchange_order_id, strategy_id,
                 strategy_instance_id, side, position_side, fill_role, position_cycle_key,
                 allocated_qty, allocated_price, allocated_fee, allocated_fee_asset,
                 realized_pnl, trade_time)
            VALUES (?, ?, ?, ?, ?, ?, 'SELL', 'LONG', 'CLOSE',
                    'cycle-close-transaction', 2, 50200, 0, 'USDT', 0, UTC_TIMESTAMP(3))
            """, CREDENTIAL_ID, SYMBOL, SECOND_CLOSE_TRADE_ID, SECOND_ORDER_ID, STRATEGY_ID, INSTANCE_ID);

        var secondFacts = realVerifierCoordinator.settle(ROUND_ID, "LONG");

        assertEquals(0, new BigDecimal("2").compareTo(secondFacts.executedQuantity()));
        assertEquals(0, new BigDecimal("6").compareTo(secondFacts.remainingQuantity()));
        var settledPosition = jdbc.queryForMap("""
            SELECT status, position_qty, version
            FROM quant_strategy_position_state WHERE id=?
            """, POSITION_STATE_ID);
        assertEquals("OPEN", settledPosition.get("status"));
        assertEquals(0, new BigDecimal("6").compareTo((BigDecimal) settledPosition.get("position_qty")));
        assertEquals(7, ((Number) settledPosition.get("version")).intValue());
        assertRoundState("OPEN", "OPEN", 7);
        assertEquals(0, new BigDecimal("4").compareTo(jdbc.queryForObject(
            "SELECT first_take_profit_executed_qty FROM quant_strategy_position_state WHERE id=?",
            BigDecimal.class, POSITION_STATE_ID)));
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
            "SELECT first_take_profit_triggered FROM quant_strategy_position_state WHERE id=?",
            Boolean.class, POSITION_STATE_ID));
        assertEquals(List.of("close-key-transaction", "close-key-transaction-second"),
            jdbc.queryForList("""
                SELECT idempotency_key FROM quant_execution_record
                WHERE id IN (?, ?) ORDER BY id
                """, String.class, EXECUTION_ID, SECOND_EXECUTION_ID));
        assertEquals(List.of("close-client-transaction", "close-client-transaction-second"),
            jdbc.queryForList("""
                SELECT client_order_id FROM quant_execution_record
                WHERE id IN (?, ?) ORDER BY id
                """, String.class, EXECUTION_ID, SECOND_EXECUTION_ID));

        assertEquals(1, jdbc.update("""
            UPDATE quant_strategy_hedge_round
            SET status='CLOSING', long_leg_status='CLOSING',
                version=version+1, updated_at=UTC_TIMESTAMP(3)
            WHERE id=? AND status='OPEN' AND long_leg_status='OPEN'
            """, ROUND_ID));
        assertEquals(1, jdbc.update("""
            UPDATE quant_strategy_position_state
            SET status='EXIT_PENDING', pending_action='CLOSE',
                pending_idempotency_key='close-key-transaction-third',
                pending_client_order_id='close-client-transaction-third',
                version=version+1, updated_at=UTC_TIMESTAMP(3)
            WHERE id=? AND status='OPEN' AND position_qty=6
            """, POSITION_STATE_ID));
        jdbc.update("""
            INSERT INTO quant_execution_record
                (id, credential_id, strategy_id, strategy_instance_id, position_id,
                 position_cycle_key, operation_type, symbol, target_quantity, idempotency_key,
                 client_order_id, exchange_order_id, execution_status, exchange_order_status,
                 created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'CLOSE', ?, 6, 'close-key-transaction-third',
                    'close-client-transaction-third', ?, 'CONFIRMED', 'CANCELED',
                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, THIRD_EXECUTION_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, POSITION_ID,
            "cycle-close-transaction", SYMBOL, THIRD_ORDER_ID);
        jdbc.update("""
            INSERT INTO quant_order
                (id, credential_id, strategy_id, strategy_instance_id, symbol, exchange_order_id,
                 client_order_id, side, order_type, status, position_side, original_quantity,
                 executed_quantity, reduce_only, close_position, idempotency_key, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'close-client-transaction-third', 'SELL', 'MARKET', 'CANCELED',
                    'LONG', 6, 6, '0', '0', 'close-order-key-transaction-third',
                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, THIRD_ORDER_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, SYMBOL, THIRD_ORDER_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent
                (credential_id, symbol, exchange_order_id, strategy_id, strategy_instance_id,
                 position_side, fill_role, exchange_side, client_order_id, position_cycle_key)
            VALUES (?, ?, ?, ?, ?, 'LONG', 'CLOSE', 'SELL',
                    'close-client-transaction-third', 'cycle-close-transaction')
            """, CREDENTIAL_ID, SYMBOL, THIRD_ORDER_ID, STRATEGY_ID, INSTANCE_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation
                (credential_id, symbol, exchange_trade_id, exchange_order_id, strategy_id,
                 strategy_instance_id, side, position_side, fill_role, position_cycle_key,
                 allocated_qty, allocated_price, allocated_fee, allocated_fee_asset,
                 realized_pnl, trade_time)
            VALUES (?, ?, ?, ?, ?, ?, 'SELL', 'LONG', 'CLOSE',
                    'cycle-close-transaction', 6, 50300, 0, 'USDT', 0, UTC_TIMESTAMP(3))
            """, CREDENTIAL_ID, SYMBOL, THIRD_CLOSE_TRADE_ID, THIRD_ORDER_ID, STRATEGY_ID, INSTANCE_ID);

        var finalFacts = realVerifierCoordinator.settle(ROUND_ID, "LONG");

        assertEquals(0, BigDecimal.ZERO.compareTo(finalFacts.remainingQuantity()));
        var finalPosition = jdbc.queryForMap("""
            SELECT status, position_qty, version, pending_action
            FROM quant_strategy_position_state WHERE id=?
            """, POSITION_STATE_ID);
        assertEquals("CLOSED", finalPosition.get("status"));
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) finalPosition.get("position_qty")));
        assertEquals(9, ((Number) finalPosition.get("version")).intValue());
        assertEquals(null, finalPosition.get("pending_action"));
        assertRoundState("DEGRADED", "CLOSED", 9);
        assertEquals("OPEN", jdbc.queryForObject(
            "SELECT short_leg_status FROM quant_strategy_hedge_round WHERE id=?", String.class, ROUND_ID));

        assertEquals(1, jdbc.update("""
            UPDATE quant_strategy_hedge_round
            SET status='CLOSING', short_leg_status='CLOSING',
                version=version+1, updated_at=UTC_TIMESTAMP(3)
            WHERE id=? AND status='DEGRADED' AND short_leg_status='OPEN'
            """, ROUND_ID));
        assertEquals(1, jdbc.update("""
            UPDATE quant_strategy_position_state
            SET status='EXIT_PENDING', pending_action='CLOSE',
                pending_idempotency_key='short-close-key-transaction-final',
                pending_client_order_id='short-close-client-transaction-final',
                version=version+1, updated_at=UTC_TIMESTAMP(3)
            WHERE id=? AND status='EXIT_PENDING' AND position_qty=10
            """, SHORT_POSITION_STATE_ID));
        jdbc.update("""
            INSERT INTO quant_execution_record
                (id, credential_id, strategy_id, strategy_instance_id, position_id,
                 position_cycle_key, operation_type, symbol, target_quantity, idempotency_key,
                 client_order_id, exchange_order_id, execution_status, exchange_order_status,
                 created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'CLOSE', ?, 10, 'short-close-key-transaction-final',
                    'short-close-client-transaction-final', ?, 'CONFIRMED', 'CANCELED',
                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, FOURTH_EXECUTION_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, SHORT_POSITION_ID,
            "cycle-short-close-transaction", SYMBOL, FOURTH_ORDER_ID);
        jdbc.update("""
            INSERT INTO quant_order
                (id, credential_id, strategy_id, strategy_instance_id, symbol, exchange_order_id,
                 client_order_id, side, order_type, status, position_side, original_quantity,
                 executed_quantity, reduce_only, close_position, idempotency_key, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'short-close-client-transaction-final', 'BUY', 'MARKET', 'CANCELED',
                    'SHORT', 10, 10, '0', '0', 'short-close-order-key-transaction-final',
                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, FOURTH_ORDER_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, SYMBOL, FOURTH_ORDER_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent
                (credential_id, symbol, exchange_order_id, strategy_id, strategy_instance_id,
                 position_side, fill_role, exchange_side, client_order_id, position_cycle_key)
            VALUES (?, ?, ?, ?, ?, 'SHORT', 'CLOSE', 'BUY',
                    'short-close-client-transaction-final', 'cycle-short-close-transaction')
            """, CREDENTIAL_ID, SYMBOL, FOURTH_ORDER_ID, STRATEGY_ID, INSTANCE_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation
                (credential_id, symbol, exchange_trade_id, exchange_order_id, strategy_id,
                 strategy_instance_id, side, position_side, fill_role, position_cycle_key,
                 allocated_qty, allocated_price, allocated_fee, allocated_fee_asset,
                 realized_pnl, trade_time)
            VALUES (?, ?, 998877665544333024, 998877665544333025, ?, ?, 'SELL',
                    'SHORT', 'OPEN', 'cycle-short-close-transaction', 10, 50000, 0, 'USDT', 0, UTC_TIMESTAMP(3)),
                   (?, ?, ?, ?, ?, ?, 'BUY', 'SHORT', 'CLOSE',
                    'cycle-short-close-transaction', 10, 49900, 0, 'USDT', 0, UTC_TIMESTAMP(3))
            """, CREDENTIAL_ID, SYMBOL, STRATEGY_ID, INSTANCE_ID,
            CREDENTIAL_ID, SYMBOL, FOURTH_CLOSE_TRADE_ID, FOURTH_ORDER_ID, STRATEGY_ID, INSTANCE_ID);

        var shortFinalFacts = realVerifierCoordinator.settle(ROUND_ID, "SHORT");

        assertEquals(0, shortFinalFacts.remainingQuantity().compareTo(BigDecimal.ZERO));
        assertShortPositionState("CLOSED", BigDecimal.ZERO, 6);
        var finalRound = jdbc.queryForMap("""
            SELECT status, long_leg_status, short_leg_status, version
            FROM quant_strategy_hedge_round WHERE id=?
            """, ROUND_ID);
        assertEquals("CLOSED", finalRound.get("status"));
        assertEquals("CLOSED", finalRound.get("long_leg_status"));
        assertEquals("CLOSED", finalRound.get("short_leg_status"));
        assertEquals(11, ((Number) finalRound.get("version")).intValue());
    }

    @Test
    void unknownCloseIsNotReleasedByMySqlRecovery() {
        jdbc.update("""
            INSERT INTO quant_execution_record
                (id, credential_id, strategy_id, strategy_instance_id, position_id,
                 position_cycle_key, operation_type, symbol, target_quantity,
                 idempotency_key, client_order_id, execution_status,
                 exchange_order_id, exchange_order_status, paper_settled, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'CLOSE', ?, 5,
                    'close-key-transaction', 'close-client-transaction', 'UNKNOWN',
                    NULL, NULL, '0', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, EXECUTION_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, POSITION_ID,
            "cycle-close-transaction", SYMBOL);

        assertFalse(coordinator.recoverDefinitelyFailed(ROUND_ID, "LONG"));

        assertPositionState("EXIT_PENDING", new BigDecimal("10"));
        assertRoundState("CLOSING", "CLOSING", 4);
        assertEquals("UNKNOWN", jdbc.queryForObject(
            "SELECT execution_status FROM quant_execution_record WHERE id=?", String.class, EXECUTION_ID));
    }

    @Test
    void failedCloseWithExchangeOrderIdentityIsNotReleasedByMySqlRecovery() {
        jdbc.update("""
            INSERT INTO quant_execution_record
                (id, credential_id, strategy_id, strategy_instance_id, position_id,
                 position_cycle_key, operation_type, symbol, target_quantity,
                 idempotency_key, client_order_id, execution_status,
                 exchange_order_id, exchange_order_status, paper_settled, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'CLOSE', ?, 5,
                    'close-key-transaction', 'close-client-transaction', 'FAILED',
                    998877665544333026, 'CANCELED', '0', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, EXECUTION_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, POSITION_ID,
            "cycle-close-transaction", SYMBOL);

        assertFalse(coordinator.recoverDefinitelyFailed(ROUND_ID, "LONG"));

        assertPositionState("EXIT_PENDING", new BigDecimal("10"));
        assertRoundState("CLOSING", "CLOSING", 4);
        assertEquals("FAILED", jdbc.queryForObject(
            "SELECT execution_status FROM quant_execution_record WHERE id=?", String.class, EXECUTION_ID));
        assertEquals(998877665544333026L, jdbc.queryForObject(
            "SELECT exchange_order_id FROM quant_execution_record WHERE id=?", Long.class, EXECUTION_ID));
    }

    @Test
    void realVerifierRejectsUnknownExecutionWithoutSettlingPosition() {
        insertVerifierFacts("UNKNOWN");

        assertThrows(IllegalStateException.class, () -> realVerifierCoordinator.settle(ROUND_ID, "LONG"));

        assertPositionState("EXIT_PENDING", new BigDecimal("10"));
        assertRoundState("CLOSING", "CLOSING", 4);
    }

    @Test
    void realVerifierRejectsAllocationQuantityMismatchWithoutSettlingPosition() {
        insertVerifierFacts("CONFIRMED");
        jdbc.update("""
            UPDATE quant_strategy_fill_allocation
            SET allocated_qty=3
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=998877665544333013
            """, CREDENTIAL_ID, SYMBOL);

        assertThrows(IllegalStateException.class, () -> realVerifierCoordinator.settle(ROUND_ID, "LONG"));

        assertPositionState("EXIT_PENDING", new BigDecimal("10"));
        assertRoundState("CLOSING", "CLOSING", 4);
    }

    @Test
    void realVerifierRejectsPositionCycleNetQuantityMismatchWithoutSettlingPosition() {
        insertVerifierFacts("CONFIRMED");
        jdbc.update("""
            UPDATE quant_strategy_fill_allocation
            SET allocated_qty=11
            WHERE credential_id=? AND symbol=? AND exchange_trade_id=998877665544333011
            """, CREDENTIAL_ID, SYMBOL);

        assertThrows(IllegalStateException.class, () -> realVerifierCoordinator.settle(ROUND_ID, "LONG"));

        assertPositionState("EXIT_PENDING", new BigDecimal("10"));
        assertRoundState("CLOSING", "CLOSING", 4);
    }

    private void insertVerifierFacts(String executionStatus) {
        jdbc.update("""
            INSERT INTO quant_execution_record
                (id, credential_id, strategy_id, strategy_instance_id, position_id,
                 position_cycle_key, operation_type, symbol, target_quantity, idempotency_key, client_order_id,
                 exchange_order_id, execution_status, exchange_order_status, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'CLOSE', ?, 4, 'close-key-transaction',
                    'close-client-transaction', ?, ?, 'CANCELED', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, EXECUTION_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, POSITION_ID,
            "cycle-close-transaction", SYMBOL, ORDER_ID, executionStatus);
        jdbc.update("""
            INSERT INTO quant_order
                (id, credential_id, strategy_id, strategy_instance_id, symbol, exchange_order_id,
                 client_order_id, side, order_type, status, position_side, original_quantity,
                 executed_quantity, reduce_only, close_position, idempotency_key, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'close-client-transaction', 'SELL', 'MARKET', 'CANCELED',
                    'LONG', 4, 2, '0', '0', 'close-order-key-transaction',
                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, ORDER_ID, CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, SYMBOL, ORDER_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent
                (credential_id, symbol, exchange_order_id, strategy_id, strategy_instance_id,
                 position_side, fill_role, exchange_side, client_order_id, position_cycle_key)
            VALUES (?, ?, ?, ?, ?, 'LONG', 'CLOSE', 'SELL',
                    'close-client-transaction', 'cycle-close-transaction')
            """, CREDENTIAL_ID, SYMBOL, ORDER_ID, STRATEGY_ID, INSTANCE_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation
                (credential_id, symbol, exchange_trade_id, exchange_order_id, strategy_id,
                 strategy_instance_id, side, position_side, fill_role, position_cycle_key,
                 allocated_qty, allocated_price, allocated_fee, allocated_fee_asset,
                 realized_pnl, trade_time)
            VALUES (?, ?, 998877665544333011, 998877665544333012, ?, ?, 'BUY',
                    'LONG', 'OPEN', 'cycle-close-transaction', 10, 50000, 0, 'USDT', 0, UTC_TIMESTAMP(3)),
                   (?, ?, 998877665544333013, ?, ?, ?, 'SELL',
                    'LONG', 'CLOSE', 'cycle-close-transaction', 2, 50100, 0, 'USDT', 0, UTC_TIMESTAMP(3))
            """, CREDENTIAL_ID, SYMBOL, STRATEGY_ID, INSTANCE_ID,
            CREDENTIAL_ID, SYMBOL, ORDER_ID, STRATEGY_ID, INSTANCE_ID);
    }

    private void deleteVerifierFacts() {
        jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=? AND symbol=? AND exchange_trade_id IN (998877665544333011, 998877665544333013)", CREDENTIAL_ID, SYMBOL);
        jdbc.update("DELETE FROM quant_strategy_order_intent WHERE credential_id=? AND symbol=? AND exchange_order_id=?", CREDENTIAL_ID, SYMBOL, ORDER_ID);
        jdbc.update("DELETE FROM quant_order WHERE id=?", ORDER_ID);
        jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, SYMBOL, SECOND_CLOSE_TRADE_ID);
        jdbc.update("DELETE FROM quant_strategy_order_intent WHERE credential_id=? AND symbol=? AND exchange_order_id=?",
            CREDENTIAL_ID, SYMBOL, SECOND_ORDER_ID);
        jdbc.update("DELETE FROM quant_order WHERE id=?", SECOND_ORDER_ID);
        jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=? AND symbol=? AND exchange_trade_id=?",
            CREDENTIAL_ID, SYMBOL, THIRD_CLOSE_TRADE_ID);
        jdbc.update("DELETE FROM quant_strategy_order_intent WHERE credential_id=? AND symbol=? AND exchange_order_id=?",
            CREDENTIAL_ID, SYMBOL, THIRD_ORDER_ID);
        jdbc.update("DELETE FROM quant_order WHERE id=?", THIRD_ORDER_ID);
        jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=? AND symbol=? AND exchange_trade_id IN (998877665544333024, ?)",
            CREDENTIAL_ID, SYMBOL, FOURTH_CLOSE_TRADE_ID);
        jdbc.update("DELETE FROM quant_strategy_order_intent WHERE credential_id=? AND symbol=? AND exchange_order_id=?",
            CREDENTIAL_ID, SYMBOL, FOURTH_ORDER_ID);
        jdbc.update("DELETE FROM quant_order WHERE id=?", FOURTH_ORDER_ID);
        jdbc.update("DELETE FROM quant_execution_record WHERE id=?", FOURTH_EXECUTION_ID);
        jdbc.update("DELETE FROM quant_execution_record WHERE id=?", THIRD_EXECUTION_ID);
        jdbc.update("DELETE FROM quant_execution_record WHERE id=?", SECOND_EXECUTION_ID);
        jdbc.update("DELETE FROM quant_execution_record WHERE id=?", EXECUTION_ID);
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
            SET long_leg_status='CLOSED', short_leg_status='CLOSING'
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

    @Test
    void roundClosesOnlyAfterBothHedgeLegsAreFullySettled() {
        when(verifier.verify(ROUND_ID, "LONG")).thenReturn(
            new QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts(
                ROUND_ID, INSTANCE_ID, "LONG", POSITION_ID, "cycle-close-transaction",
                "close-key-transaction", "close-client-transaction", 4, 700L,
                new BigDecimal("10"), BigDecimal.ZERO));

        var longFacts = coordinator.settle(ROUND_ID, "LONG");

        assertEquals(BigDecimal.ZERO, longFacts.remainingQuantity());
        assertPositionState("CLOSED", BigDecimal.ZERO);
        var afterLongClose = jdbc.queryForMap("""
            SELECT status, long_leg_status, short_leg_status, version
            FROM quant_strategy_hedge_round WHERE id=?
            """, ROUND_ID);
        assertEquals("DEGRADED", afterLongClose.get("status"));
        assertEquals("CLOSED", afterLongClose.get("long_leg_status"));
        assertEquals("OPEN", afterLongClose.get("short_leg_status"));
        assertEquals(5, ((Number) afterLongClose.get("version")).intValue());

        assertEquals(1, jdbc.update("""
            UPDATE quant_strategy_hedge_round
            SET status='CLOSING', short_leg_status='CLOSING',
                version=version+1, updated_at=UTC_TIMESTAMP(3)
            WHERE id=? AND status='DEGRADED' AND short_leg_status='OPEN'
            """, ROUND_ID));
        when(verifier.verify(ROUND_ID, "SHORT")).thenReturn(
            new QuantStrategyHedgeCloseFactVerifier.VerifiedCloseFacts(
                ROUND_ID, INSTANCE_ID, "SHORT", SHORT_POSITION_ID, "cycle-short-close-transaction",
                "short-close-key-transaction", "short-close-client-transaction", 6, 701L,
                new BigDecimal("10"), BigDecimal.ZERO));

        var shortFacts = coordinator.settle(ROUND_ID, "SHORT");

        assertEquals(BigDecimal.ZERO, shortFacts.remainingQuantity());
        assertShortPositionState("CLOSED", BigDecimal.ZERO);
        assertRoundState("CLOSED", "CLOSED", 7);
        assertShortLegStatus("CLOSED");
    }

    private void assertShortLegStatus(String expectedStatus) {
        assertEquals(expectedStatus, jdbc.queryForObject(
            "SELECT short_leg_status FROM quant_strategy_hedge_round WHERE id=?", String.class, ROUND_ID));
    }

    private void assertShortPositionState(String status, BigDecimal quantity) {
        assertShortPositionState(status, quantity, "EXIT_PENDING".equals(status) ? 4 : 5);
    }

    private void assertShortPositionState(String status, BigDecimal quantity, int expectedVersion) {
        var row = jdbc.queryForMap("""
            SELECT status, position_qty, version, pending_action
            FROM quant_strategy_position_state WHERE id=?
            """, SHORT_POSITION_STATE_ID);
        assertEquals(status, row.get("status"));
        assertEquals(0, quantity.compareTo((BigDecimal) row.get("position_qty")));
        assertEquals(expectedVersion, ((Number) row.get("version")).intValue());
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
