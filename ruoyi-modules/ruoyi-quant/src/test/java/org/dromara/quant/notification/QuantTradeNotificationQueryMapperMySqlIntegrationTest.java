package org.dromara.quant.notification;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.finance.mapper.QuantFinancialEventMapper;
import org.dromara.quant.notification.mapper.QuantTradeNotificationQueryMapper;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_NOTIFICATION_QUERY_MYSQL_URL", matches = ".+")
class QuantTradeNotificationQueryMapperMySqlIntegrationTest {
    private static final long CREDENTIAL_ID = 998877665544330001L;
    private static final long USER_ID = 998877665544330002L;
    private static final long DISABLED_USER_ID = 998877665544330003L;
    private static final long ROLE_ID = 998877665544330004L;
    private static final long CYCLE_ID = 998877665544330005L;
    private static final long CLOSE_ORDER_ID = 998877665544330006L;
    private static final long EQUITY_ORDER_ID = 998877665544330007L;
    private static final long TASK_NOTIFICATION_ID = 998877665544330008L;
    private static final long ERROR_NOTIFICATION_ID = 998877665544330009L;
    private static final long TRADE_ID = 998877665544330010L;
    private static final long EVENT_ID = 998877665544330011L;
    private static final long CONFLICTING_EVENT_ID = 998877665544330012L;
    private static final long PARTIAL_EVENT_ID = 998877665544330013L;
    private static final long UNMATCHED_EVENT_ID = 998877665544330014L;
    private static final long UNRESOLVED_INSTANCE_ID = 998877665544330015L;
    private static final long UNRESOLVED_PENDING_ID = 998877665544330016L;
    private static final long UNRESOLVED_PARTIAL_ID = 998877665544330017L;
    private static final long RESOLVED_FAILED_ID = 998877665544330018L;
    private static final long RESOLVED_FILLED_ID = 998877665544330019L;
    private static final long OTHER_INSTANCE_ID = 998877665544330020L;
    private static final long OPEN_ROUND_ID = 998877665544330021L;
    private static final long RECOVERY_ROUND_ID = 998877665544330022L;
    private static final long ABORT_ROUND_ID = 998877665544330023L;
    private static final long TRANSITION_ROUND_ID = 998877665544330024L;
    private static final String SYMBOL = "XMLQUERYBTC";

    private JdbcTemplate jdbc;
    private SqlSessionFactory sessionFactory;

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new DriverManagerDataSource(
            System.getenv("QUANT_NOTIFICATION_QUERY_MYSQL_URL"),
            System.getenv("QUANT_NOTIFICATION_QUERY_MYSQL_USER"),
            System.getenv("QUANT_NOTIFICATION_QUERY_MYSQL_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        deleteFixtures();

        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        var globalConfig = new GlobalConfig();
        globalConfig.setDbConfig(new GlobalConfig.DbConfig());
        globalConfig.setIdentifierGenerator(new DefaultIdentifierGenerator());
        GlobalConfigUtils.setGlobalConfig(configuration, globalConfig);
        configuration.setEnvironment(
            new Environment("quant-notification-query-mysql-test", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(QuantCredentialMapper.class);
        configuration.addMapper(QuantExecutionRecordMapper.class);
        configuration.addMapper(QuantFinancialEventMapper.class);
        configuration.addMapper(QuantStrategyHedgeRoundMapper.class);
        configuration.addMapper(QuantTradeNotificationQueryMapper.class);
        for (String resource : List.of(
            "mapper/quant/QuantCredentialMapper.xml",
            "mapper/quant/QuantExecutionRecordMapper.xml",
            "mapper/quant/QuantFinancialEventMapper.xml",
            "mapper/quant/strategy/dualhedge/QuantStrategyHedgeRoundMapper.xml",
            "mapper/quant/QuantTradeNotificationQueryMapper.xml")) {
            try (var input = getClass().getClassLoader().getResourceAsStream(resource)) {
                if (input == null) {
                    throw new IllegalStateException("未找到 Mapper XML：" + resource);
                }
                new XMLMapperBuilder(input, configuration, resource, configuration.getSqlFragments()).parse();
            }
        }
        sessionFactory = new MybatisSqlSessionFactoryBuilder().build(configuration);

        jdbc.update("""
            INSERT INTO quant_credential (id, user_id, account_name)
            VALUES (?, ?, 'XML Mapper Query Test')
            """, CREDENTIAL_ID, USER_ID);
        jdbc.update("""
            INSERT INTO sys_user (user_id, status, del_flag)
            VALUES (?, '0', '0'), (?, '1', '0')
            """, USER_ID, DISABLED_USER_ID);
        jdbc.update("INSERT INTO sys_role (role_id, role_key) VALUES (?, 'admin')", ROLE_ID);
        jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (?, ?), (?, ?)",
            USER_ID, ROLE_ID, DISABLED_USER_ID, ROLE_ID);

        jdbc.update("""
            INSERT INTO quant_trade_cycle
                (id, cycle_key, credential_id, symbol, position_side, status,
                 reconstruction_source, reconciliation_status, commission_by_asset,
                 closed_at, created_at, updated_at)
            VALUES (?, 'xml-query-cycle', ?, ?, 'LONG', 'CLOSED',
                    'EXCHANGE', 'CONFIRMED', JSON_OBJECT(),
                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, CYCLE_ID, CREDENTIAL_ID, SYMBOL);
        insertCloseFill(CLOSE_ORDER_ID, CLOSE_ORDER_ID + 100L);
    }

    @Test
    void executesAdminOwnerAndNotificationErrorStatementsAgainstMySql() {
        try (var session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantTradeNotificationQueryMapper.class);
            assertEquals(List.of(USER_ID), mapper.selectActiveAdminUserIds());
            assertEquals(USER_ID, mapper.selectCredentialOwnerId(CREDENTIAL_ID));

            jdbc.update("""
                INSERT INTO quant_notification
                    (id, credential_id, channel, recipient, subject, content, status, created_at, last_error)
                VALUES (?, ?, 'EMAIL', 'xml-query-error@test.invalid', 'subject', 'content',
                        'FAILED', UTC_TIMESTAMP(3), 'previous error')
                """, ERROR_NOTIFICATION_ID, CREDENTIAL_ID);
            assertEquals(1, mapper.clearNotificationLastError(ERROR_NOTIFICATION_ID));
            assertNull(jdbc.queryForObject(
                "SELECT last_error FROM quant_notification WHERE id=?",
                String.class, ERROR_NOTIFICATION_ID));

            jdbc.update("UPDATE quant_credential SET del_flag=1 WHERE id=?", CREDENTIAL_ID);
            assertNull(mapper.selectCredentialOwnerId(CREDENTIAL_ID));
        }
    }

    @Test
    void updatesAndInsertsCloseEquityWithoutOverwritingCompleteFacts() {
        LocalDateTime eventTime = LocalDateTime.now().minusSeconds(3);
        LocalDateTime restStartedAt = LocalDateTime.now().minusSeconds(2);
        LocalDateTime restReceivedAt = LocalDateTime.now().minusSeconds(1);
        try (var session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantTradeNotificationQueryMapper.class);
            jdbc.update("""
                INSERT INTO quant_trade_close_equity
                    (credential_id, symbol, exchange_order_id, closing_equity, wallet_balance,
                     captured_at)
                VALUES (?, ?, ?, NULL, NULL, UTC_TIMESTAMP(3))
                """, CREDENTIAL_ID, SYMBOL, CLOSE_ORDER_ID);

            assertEquals(1, mapper.updateIncompleteCloseEquity(CREDENTIAL_ID, SYMBOL, CLOSE_ORDER_ID,
                new BigDecimal("1234.5000000000"), new BigDecimal("1200.2500000000"),
                new BigDecimal("34.2500000000"), "ACCOUNT_UPDATE", eventTime, eventTime,
                eventTime, eventTime, restStartedAt, restReceivedAt));
            assertEquals(0, mapper.updateIncompleteCloseEquity(CREDENTIAL_ID, SYMBOL, CLOSE_ORDER_ID,
                new BigDecimal("9999"), new BigDecimal("9999"), BigDecimal.ZERO, "REST_FALLBACK",
                eventTime, eventTime, eventTime, eventTime, restStartedAt, restReceivedAt));
            assertEquals(1, mapper.existsCompleteCloseEquity(CREDENTIAL_ID, SYMBOL, CLOSE_ORDER_ID));

            assertEquals(1, mapper.insertCloseEquityIfAbsent(CREDENTIAL_ID, SYMBOL, EQUITY_ORDER_ID,
                new BigDecimal("2000"), new BigDecimal("1900"), new BigDecimal("100"),
                "REST_FALLBACK", eventTime, null, eventTime, null, restStartedAt, restReceivedAt));
            mapper.insertCloseEquityIfAbsent(CREDENTIAL_ID, SYMBOL, EQUITY_ORDER_ID,
                new BigDecimal("3000"), new BigDecimal("2900"), new BigDecimal("100"),
                "REST_FALLBACK", eventTime, null, eventTime, null, restStartedAt, restReceivedAt);
            assertEquals(1, mapper.existsCompleteCloseEquity(CREDENTIAL_ID, SYMBOL, EQUITY_ORDER_ID));
            assertEquals(new BigDecimal("2000.0000000000"), jdbc.queryForObject("""
                SELECT closing_equity FROM quant_trade_close_equity
                WHERE credential_id=? AND symbol=? AND exchange_order_id=?
                """, BigDecimal.class, CREDENTIAL_ID, SYMBOL, EQUITY_ORDER_ID));
            assertEquals(0, mapper.existsCompleteCloseEquity(CREDENTIAL_ID, SYMBOL, EQUITY_ORDER_ID + 1L));
        }
    }

    @Test
    void findsAndReactivatesOnlyIncompleteRecentCloseSnapshotTasks() {
        try (var session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantTradeNotificationQueryMapper.class);
            assertTrue(mapper.selectRecentCloseSnapshotCredentialIds().contains(CREDENTIAL_ID));
            var candidates = mapper.selectRecentCloseSnapshotCandidates(CREDENTIAL_ID);
            assertEquals(1, candidates.size());

            jdbc.update("""
                INSERT INTO quant_notification
                    (id, credential_id, channel, recipient, subject, content, status, retry_count,
                     created_at, owner_token, lease_until, last_error)
                VALUES (?, ?, 'FACT_PENDING', ?, 'snapshot', 'snapshot', 'SENDING', 4,
                        UTC_TIMESTAMP(3), 'old-worker', DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 MINUTE),
                        'previous failure')
                """, TASK_NOTIFICATION_ID, CREDENTIAL_ID, snapshotRecipient());
            session.clearCache();
            assertFalse(mapper.selectRecentCloseSnapshotCredentialIds().contains(CREDENTIAL_ID));
            assertTrue(mapper.selectRecentCloseSnapshotCandidates(CREDENTIAL_ID).isEmpty());

            jdbc.update("UPDATE quant_notification SET status='FAILED' WHERE id=?", TASK_NOTIFICATION_ID);
            session.clearCache();
            assertTrue(mapper.selectRecentCloseSnapshotCredentialIds().contains(CREDENTIAL_ID));
            assertEquals(1, mapper.reactivateIncompleteCloseSnapshotTask(CREDENTIAL_ID, SYMBOL, CLOSE_ORDER_ID));
            var task = jdbc.queryForMap("""
                SELECT status, retry_count, owner_token, lease_until, last_error
                FROM quant_notification WHERE id=?
                """, TASK_NOTIFICATION_ID);
            assertEquals("RETRY", task.get("status"));
            assertEquals(0, ((Number) task.get("retry_count")).intValue());
            assertNull(task.get("owner_token"));
            assertNull(task.get("lease_until"));
            assertEquals("快照缺失，重新进入即时采集队列", task.get("last_error"));
            assertFalse(mapper.selectRecentCloseSnapshotCredentialIds().contains(CREDENTIAL_ID));
        }
    }

    @Test
    void incrementsCredentialRuntimeVersionThroughItsXmlStatement() {
        try (var session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantCredentialMapper.class);
            assertEquals(1, mapper.incrementRuntimeVersion(CREDENTIAL_ID));
            assertEquals(2L, jdbc.queryForObject(
                "SELECT credential_runtime_version FROM quant_credential WHERE id=?",
                Long.class, CREDENTIAL_ID));
        }
    }

    @Test
    void executesExecutionRecordLockAndUnresolvedQueriesAgainstMySql() {
        LocalDateTime oldest = LocalDateTime.now().minusMinutes(3);
        LocalDateTime newest = LocalDateTime.now().minusMinutes(2);
        insertExecutionRecord(UNRESOLVED_PENDING_ID, UNRESOLVED_INSTANCE_ID,
            "xml-query-unresolved-pending", "PENDING", null, oldest);
        insertExecutionRecord(UNRESOLVED_PARTIAL_ID, UNRESOLVED_INSTANCE_ID,
            "xml-query-unresolved-partial", "CONFIRMED", "PARTIALLY_FILLED", newest);
        insertExecutionRecord(RESOLVED_FAILED_ID, UNRESOLVED_INSTANCE_ID,
            "xml-query-resolved-failed", "FAILED", null, LocalDateTime.now().minusMinutes(1));
        insertExecutionRecord(RESOLVED_FILLED_ID, UNRESOLVED_INSTANCE_ID,
            "xml-query-resolved-filled", "CONFIRMED", "FILLED", LocalDateTime.now());
        insertExecutionRecord(OTHER_INSTANCE_ID, OTHER_INSTANCE_ID,
            "xml-query-other-instance", "PENDING", null, oldest);

        try (var session = sessionFactory.openSession()) {
            var mapper = session.getMapper(QuantExecutionRecordMapper.class);
            var locked = mapper.findForUpdate(CREDENTIAL_ID, "xml-query-unresolved-pending");
            assertEquals(UNRESOLVED_PENDING_ID, locked.getId());

            var unresolved = mapper.findUnresolvedByStrategyInstance(UNRESOLVED_INSTANCE_ID);
            assertTrue(unresolved.stream().map(record -> record.getId()).toList()
                .equals(List.of(UNRESOLVED_PENDING_ID, UNRESOLVED_PARTIAL_ID)));
        }
    }

    @Test
    void backfillsOnlyExactNonConflictingFinancialEventOwnership() {
        jdbc.update("""
            INSERT INTO quant_trade
                (id, credential_id, strategy_id, strategy_instance_id, symbol, exchange_trade_id,
                 exchange_order_id, side, quantity, price, trade_time)
            VALUES (?, ?, 700, 701, ?, 99001, 99002, 'BUY', 1, 100, UTC_TIMESTAMP())
            """, TRADE_ID, CREDENTIAL_ID, SYMBOL);
        insertFinancialEvent(EVENT_ID, null, null, SYMBOL, 99001L, "xml-query-event-exact");
        insertFinancialEvent(CONFLICTING_EVENT_ID, 999L, null, SYMBOL, 99001L, "xml-query-event-conflict");
        insertFinancialEvent(PARTIAL_EVENT_ID, 700L, null, SYMBOL, 99001L, "xml-query-event-partial");
        insertFinancialEvent(UNMATCHED_EVENT_ID, null, null, "XMLQUERYOTHER", 99001L,
            "xml-query-event-unmatched");

        try (var session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantFinancialEventMapper.class);
            assertEquals(2, mapper.backfillStrategyAttributionFromExactTrades(CREDENTIAL_ID));
        }

        var exact = jdbc.queryForMap("SELECT strategy_id, strategy_instance_id FROM quant_financial_event WHERE id=?",
            EVENT_ID);
        assertEquals(700L, ((Number) exact.get("strategy_id")).longValue());
        assertEquals(701L, ((Number) exact.get("strategy_instance_id")).longValue());

        var conflict = jdbc.queryForMap(
            "SELECT strategy_id, strategy_instance_id FROM quant_financial_event WHERE id=?",
            CONFLICTING_EVENT_ID);
        assertEquals(999L, ((Number) conflict.get("strategy_id")).longValue());
        assertNull(conflict.get("strategy_instance_id"));

        var partial = jdbc.queryForMap(
            "SELECT strategy_id, strategy_instance_id FROM quant_financial_event WHERE id=?",
            PARTIAL_EVENT_ID);
        assertEquals(700L, ((Number) partial.get("strategy_id")).longValue());
        assertEquals(701L, ((Number) partial.get("strategy_instance_id")).longValue());

        var unmatched = jdbc.queryForMap(
            "SELECT strategy_id, strategy_instance_id FROM quant_financial_event WHERE id=?",
            UNMATCHED_EVENT_ID);
        assertNull(unmatched.get("strategy_id"));
        assertNull(unmatched.get("strategy_instance_id"));
    }

    @Test
    void executesHedgeRoundQueriesAndLegStateCasStatementsAgainstMySql() {
        insertRound(OPEN_ROUND_ID, "xml-query-hedge-open", 92001L, "XMLQUERYHEDGEA",
            "SIGNAL_READY", "NOT_STARTED", "NOT_STARTED",
            "round-long-open-key", "round-short-open-key",
            "round-long-open-client", "round-short-open-client", null, null);
        insertRound(RECOVERY_ROUND_ID, "xml-query-hedge-recovery", 92002L, "XMLQUERYHEDGEB",
            "DEGRADED", "UNKNOWN", "UNKNOWN",
            "round-long-recovery-key", "round-short-recovery-key",
            "round-long-recovery-client", "round-short-recovery-client", 711L, 712L);
        insertRound(ABORT_ROUND_ID, "xml-query-hedge-abort", 92003L, "XMLQUERYHEDGEC",
            "DEGRADED", "FAILED", "FAILED", null, null, null, null, null, null);
        insertRound(TRANSITION_ROUND_ID, "xml-query-hedge-transition", 92004L, "XMLQUERYHEDGED",
            "SIGNAL_READY", "NOT_STARTED", "NOT_STARTED", null, null, null, null, null, null);

        try (var session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyHedgeRoundMapper.class);
            assertEquals(OPEN_ROUND_ID, mapper.findByIdForUpdate(OPEN_ROUND_ID).getId());
            assertEquals(OPEN_ROUND_ID,
                mapper.selectByHedgeRoundKey("xml-query-hedge-open").getId());
            assertTrue(mapper.findByExecutionIdentityForUpdate(CREDENTIAL_ID, "round-long-open-key")
                .stream().anyMatch(round -> round.getId().equals(OPEN_ROUND_ID)));
            assertTrue(mapper.findUnfinishedByInstance(92001L)
                .stream().anyMatch(round -> round.getId().equals(OPEN_ROUND_ID)));
            assertTrue(mapper.findUnresolvedInstanceIds().containsAll(
                List.of(92001L, 92002L, 92003L, 92004L)));

            LocalDateTime now = LocalDateTime.now();
            assertEquals(1, mapper.beginOpeningDispatch(OPEN_ROUND_ID, 0, now));
            assertEquals(1, mapper.attachLongExecutionOrder(OPEN_ROUND_ID, 601L,
                "round-long-open-key", "round-long-open-client", 1, now));
            assertEquals(1, mapper.attachShortExecutionOrder(OPEN_ROUND_ID, 602L,
                "round-short-open-key", "round-short-open-client", 2, now));
            assertEquals(1, mapper.updateLongLegStatus(OPEN_ROUND_ID, "OPEN", 3, now));
            assertEquals(1, mapper.updateShortLegStatus(OPEN_ROUND_ID, "OPEN", 4, now));
            assertEquals(1, mapper.attachLongPosition(OPEN_ROUND_ID, 701L, 601L, 5, now));
            assertEquals(1, mapper.attachShortPosition(OPEN_ROUND_ID, 702L, 602L, 6, now));
            assertEquals(1, mapper.beginLongLegClose(OPEN_ROUND_ID, 701L, 7, now));
            assertEquals(1, mapper.beginShortLegClose(OPEN_ROUND_ID, 702L, 8, now));
            assertEquals(1, mapper.settleLongLegClose(OPEN_ROUND_ID, 701L, "CLOSED", 9, now));
            assertEquals(1, mapper.settleShortLegClose(OPEN_ROUND_ID, 702L, "CLOSED", 10, now));

            assertEquals(1, mapper.recoverLongLegOpen(RECOVERY_ROUND_ID, 711L, 0, now));
            assertEquals(1, mapper.recoverShortLegOpen(RECOVERY_ROUND_ID, 712L, 1, now));
            assertEquals(1, mapper.abortFailedOpening(ABORT_ROUND_ID, 0, now));
            assertEquals(1, mapper.transitionStatus(TRANSITION_ROUND_ID,
                "SIGNAL_READY", "DEGRADED", 0, now));
        }
    }

    @Test
    void detectsEveryPersistedCloseOrderIdentitySource() {
        try (var session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantTradeNotificationQueryMapper.class);
            long strategyOrderId = CLOSE_ORDER_ID + 10L;
            long executionOrderId = CLOSE_ORDER_ID + 20L;
            long preDispatchOrderId = CLOSE_ORDER_ID + 30L;
            long fillOrderId = CLOSE_ORDER_ID;

            jdbc.update("""
                INSERT INTO quant_strategy_order_intent
                    (credential_id, symbol, exchange_order_id, strategy_id, strategy_instance_id,
                     position_side, fill_role, exchange_side, client_order_id)
                VALUES (?, ?, ?, 1, 2, 'LONG', 'CLOSE', 'SELL', 'xml-query-strategy-intent')
                """, CREDENTIAL_ID, SYMBOL, strategyOrderId);
            assertEquals(1, mapper.existsVerifiedCloseOrder(CREDENTIAL_ID, SYMBOL, strategyOrderId,
                "not-used-by-strategy-intent"));

            jdbc.update("""
                INSERT INTO quant_execution_record
                    (id, credential_id, operation_type, symbol, idempotency_key, client_order_id,
                     exchange_order_id, execution_status, created_at, updated_at)
                VALUES (?, ?, 'CLOSE', ?, 'xml-query-execution-key', 'xml-query-execution-client',
                        ?, 'CONFIRMED', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                """, CREDENTIAL_ID + 20L, CREDENTIAL_ID, SYMBOL, executionOrderId);
            assertEquals(1, mapper.existsVerifiedCloseOrder(CREDENTIAL_ID, SYMBOL, executionOrderId,
                "xml-query-execution-client"));

            jdbc.update("""
                INSERT INTO quant_order_dispatch_ticket
                    (credential_id, symbol, idempotency_key, operation_type, client_order_id,
                     strategy_instance_id, lease_epoch, dispatch_status)
                VALUES (?, ?, 'xml-query-pre-dispatch-key', 'CLOSE', 'xml-query-pre-dispatch-client',
                        2, 1, 'DISPATCHED')
                """, CREDENTIAL_ID, SYMBOL);
            jdbc.update("""
                INSERT INTO quant_strategy_pre_dispatch_intent
                    (credential_id, symbol, idempotency_key, client_order_id, strategy_id,
                     strategy_instance_id, operation_type, position_side, exchange_side, lease_epoch)
                VALUES (?, ?, 'xml-query-pre-dispatch-key', 'xml-query-pre-dispatch-client',
                        1, 2, 'CLOSE', 'LONG', 'SELL', 1)
                """, CREDENTIAL_ID, SYMBOL);
            assertEquals(1, mapper.existsVerifiedCloseOrder(CREDENTIAL_ID, SYMBOL, preDispatchOrderId,
                "xml-query-pre-dispatch-client"));

            assertEquals(1, mapper.existsVerifiedCloseOrder(CREDENTIAL_ID, SYMBOL, fillOrderId,
                "not-used-by-fill"));
            assertEquals(0, mapper.existsVerifiedCloseOrder(CREDENTIAL_ID, SYMBOL, CLOSE_ORDER_ID + 99L,
                "xml-query-absent-client"));
        }
    }

    private void insertRound(long id, String roundKey, long instanceId, String symbol,
                              String status, String longStatus, String shortStatus,
                              String longKey, String shortKey,
                              String longClientId, String shortClientId,
                              Long longOrderId, Long shortOrderId) {
        jdbc.update("""
            INSERT INTO quant_strategy_hedge_round
                (id, hedge_round_key, strategy_id, instance_id, credential_id, symbol,
                 entry_kline_open_time, status, entry_equity_snapshot,
                 long_leg_status, short_leg_status, long_idempotency_key, short_idempotency_key,
                 long_client_order_id, short_client_order_id, long_order_id, short_order_id,
                 created_at, updated_at, version)
            VALUES (?, ?, 9001, ?, ?, ?, UTC_TIMESTAMP(), ?, 1000,
                    ?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(), UTC_TIMESTAMP(), 0)
            """, id, roundKey, instanceId, CREDENTIAL_ID, symbol, status,
            longStatus, shortStatus, longKey, shortKey, longClientId, shortClientId,
            longOrderId, shortOrderId);
    }

    private void insertExecutionRecord(long id, long instanceId, String idempotencyKey,
                                       String executionStatus, String exchangeOrderStatus,
                                       LocalDateTime createdAt) {
        jdbc.update("""
            INSERT INTO quant_execution_record
                (id, credential_id, strategy_instance_id, operation_type, symbol,
                 idempotency_key, client_order_id, execution_status, exchange_order_status,
                 created_at, updated_at)
            VALUES (?, ?, ?, 'OPEN', ?, ?, ?, ?, ?, ?, ?)
            """, id, CREDENTIAL_ID, instanceId, SYMBOL, idempotencyKey,
            "client-" + idempotencyKey, executionStatus, exchangeOrderStatus, createdAt, createdAt);
    }

    private void insertFinancialEvent(long id, Long strategyId, Long instanceId,
                                      String symbol, long exchangeTradeId, String identity) {
        jdbc.update("""
            INSERT INTO quant_financial_event
                (id, credential_id, strategy_id, strategy_instance_id, symbol, event_type, amount,
                 exchange_transaction_id, exchange_trade_id, event_time, created_at, event_identity_key)
            VALUES (?, ?, ?, ?, ?, 'REALIZED_PNL', 0, ?, ?, UTC_TIMESTAMP(), UTC_TIMESTAMP(), ?)
            """, id, CREDENTIAL_ID, strategyId, instanceId, symbol, id + 1000L, exchangeTradeId, identity);
    }

    private void insertCloseFill(long orderId, long tradeId) {
        jdbc.update("""
            INSERT INTO quant_trade_cycle_fill
                (id, cycle_id, credential_id, symbol, exchange_trade_id, exchange_order_id,
                 fill_role, position_side, allocated_quantity, price, trade_time, created_at)
            VALUES (?, ?, ?, ?, ?, ?, 'CLOSE', 'LONG', 1, 100,
                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """, tradeId + 100L, CYCLE_ID, CREDENTIAL_ID, SYMBOL, tradeId, orderId);
    }

    private String snapshotRecipient() {
        return "SNAPSHOT:" + SYMBOL + ":" + CLOSE_ORDER_ID;
    }

    private void deleteFixtures() {
        jdbc.update("DELETE FROM quant_strategy_pre_dispatch_intent WHERE credential_id=?", CREDENTIAL_ID);
        jdbc.update("DELETE FROM quant_order_dispatch_ticket WHERE credential_id=?", CREDENTIAL_ID);
        jdbc.update("DELETE FROM quant_strategy_order_intent WHERE credential_id=?", CREDENTIAL_ID);
        jdbc.update("DELETE FROM quant_execution_record WHERE credential_id=?", CREDENTIAL_ID);
        jdbc.update("DELETE FROM quant_strategy_hedge_round WHERE id IN (?, ?, ?, ?)",
            OPEN_ROUND_ID, RECOVERY_ROUND_ID, ABORT_ROUND_ID, TRANSITION_ROUND_ID);
        jdbc.update("DELETE FROM quant_financial_event WHERE credential_id=?", CREDENTIAL_ID);
        jdbc.update("DELETE FROM quant_trade WHERE credential_id=?", CREDENTIAL_ID);
        jdbc.update("DELETE FROM quant_trade_cycle_fill WHERE credential_id=? AND symbol=?", CREDENTIAL_ID, SYMBOL);
        jdbc.update("DELETE FROM quant_trade_cycle WHERE credential_id=? AND symbol=?", CREDENTIAL_ID, SYMBOL);
        jdbc.update("DELETE FROM quant_trade_close_equity WHERE credential_id=? AND symbol=?", CREDENTIAL_ID, SYMBOL);
        jdbc.update("DELETE FROM quant_notification WHERE id IN (?, ?)", TASK_NOTIFICATION_ID, ERROR_NOTIFICATION_ID);
        jdbc.update("DELETE FROM quant_credential WHERE id=?", CREDENTIAL_ID);
        jdbc.update("DELETE FROM sys_user_role WHERE user_id IN (?, ?)", USER_ID, DISABLED_USER_ID);
        jdbc.update("DELETE FROM sys_role WHERE role_id=?", ROLE_ID);
        jdbc.update("DELETE FROM sys_user WHERE user_id IN (?, ?)", USER_ID, DISABLED_USER_ID);
    }
}
