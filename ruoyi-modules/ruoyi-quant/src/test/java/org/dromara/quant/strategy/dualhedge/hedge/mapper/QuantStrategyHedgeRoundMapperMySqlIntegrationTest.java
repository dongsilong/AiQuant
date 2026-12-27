package org.dromara.quant.strategy.dualhedge.hedge.mapper;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MAPPER_INTEGRATION_MYSQL_URL", matches = ".+")
class QuantStrategyHedgeRoundMapperMySqlIntegrationTest {
    private static final long CREDENTIAL_ID = 998877665544330001L;
    private static final long STRATEGY_ID = 998877665544330011L;
    private static final long OPEN_ROUND_ID = 998877665544330021L;
    private static final long RECOVERY_ROUND_ID = 998877665544330022L;
    private static final long ABORT_ROUND_ID = 998877665544330023L;
    private static final long TRANSITION_ROUND_ID = 998877665544330024L;
    private static final long SIGNAL_ABORT_ROUND_ID = 998877665544330025L;
    private static final long PROTECTION_ROUND_ID = 998877665544330026L;
    private static final long FLAT_RECOVERY_ROUND_ID = 998877665544330027L;

    private JdbcTemplate jdbc;
    private SqlSessionFactory sessionFactory;

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new DriverManagerDataSource(
            System.getenv("QUANT_MAPPER_INTEGRATION_MYSQL_URL"),
            System.getenv("QUANT_MAPPER_INTEGRATION_MYSQL_USER"),
            System.getenv("QUANT_MAPPER_INTEGRATION_MYSQL_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM quant_strategy_hedge_round WHERE id IN (?, ?, ?, ?, ?, ?, ?)",
            OPEN_ROUND_ID, RECOVERY_ROUND_ID, ABORT_ROUND_ID, TRANSITION_ROUND_ID, SIGNAL_ABORT_ROUND_ID,
            PROTECTION_ROUND_ID, FLAT_RECOVERY_ROUND_ID);

        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        var globalConfig = new GlobalConfig();
        globalConfig.setDbConfig(new GlobalConfig.DbConfig());
        globalConfig.setIdentifierGenerator(new DefaultIdentifierGenerator());
        GlobalConfigUtils.setGlobalConfig(configuration, globalConfig);
        configuration.setEnvironment(
            new Environment("quant-hedge-round-mysql-test", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(QuantStrategyHedgeRoundMapper.class);
        String resource = "mapper/quant/strategy/dualhedge/QuantStrategyHedgeRoundMapper.xml";
        try (var input = getClass().getClassLoader().getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("未找到 Mapper XML：" + resource);
            }
            new XMLMapperBuilder(input, configuration, resource, configuration.getSqlFragments()).parse();
        }
        sessionFactory = new MybatisSqlSessionFactoryBuilder().build(configuration);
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
        insertRound(SIGNAL_ABORT_ROUND_ID, "xml-query-hedge-signal-abort", 92005L, "XMLQUERYHEDGEF",
            "SIGNAL_READY", "NOT_STARTED", "NOT_STARTED", null, null, null, null, null, null);
        insertRound(PROTECTION_ROUND_ID, "xml-query-hedge-protection", 92006L, "XMLQUERYHEDGEG",
            "OPENING", "OPEN", "OPEN", null, null, null, null, null, null);
        jdbc.update("UPDATE quant_strategy_hedge_round SET long_position_id=703, short_position_id=704 WHERE id=?",
            PROTECTION_ROUND_ID);

        try (var session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyHedgeRoundMapper.class);
            assertEquals(OPEN_ROUND_ID, mapper.findByIdForUpdate(OPEN_ROUND_ID).getId());
            assertEquals(OPEN_ROUND_ID,
                mapper.selectByHedgeRoundKey("xml-query-hedge-open").getId());
            assertTrue(mapper.findByExecutionIdentityForUpdate(CREDENTIAL_ID, "round-long-open-key")
                .stream().anyMatch(round -> round.getId().equals(OPEN_ROUND_ID)));
            assertTrue(mapper.findUnfinishedByInstance(92001L)
                .stream().anyMatch(round -> round.getId().equals(OPEN_ROUND_ID)));
            assertEquals(OPEN_ROUND_ID, mapper.findActiveByScope(92001L, "xmlqueryhedgea").getId());
            assertTrue(mapper.findUnresolvedInstanceIds().containsAll(
                List.of(92001L, 92002L, 92003L, 92004L, 92005L, 92006L)));
            assertEquals(6L, mapper.countUnresolvedByStrategy(STRATEGY_ID));
            assertEquals(0L, mapper.countUnresolvedByStrategy(STRATEGY_ID + 1));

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
            assertEquals(1, mapper.abortSignalReady(SIGNAL_ABORT_ROUND_ID, 0, now));
            assertEquals("ABORTED", mapper.selectById(SIGNAL_ABORT_ROUND_ID).getStatus());
            assertEquals(1, mapper.transitionStatus(TRANSITION_ROUND_ID,
                "SIGNAL_READY", "DEGRADED", 0, now));

            assertEquals(1, mapper.reconcileProtectionTriggeredLeg(
                PROTECTION_ROUND_ID, "LONG", 703L, "CLOSED", 0, now));
            var oneProtectedLegClosed = mapper.selectById(PROTECTION_ROUND_ID);
            assertEquals("DEGRADED", oneProtectedLegClosed.getStatus());
            assertEquals("CLOSED", oneProtectedLegClosed.getLongLegStatus());
            assertEquals("OPEN", oneProtectedLegClosed.getShortLegStatus());
            assertEquals(1, mapper.reconcileProtectionTriggeredLeg(
                PROTECTION_ROUND_ID, "SHORT", 704L, "CLOSED", 1, now));
            var bothProtectedLegsClosed = mapper.selectById(PROTECTION_ROUND_ID);
            assertEquals("CLOSED", bothProtectedLegsClosed.getStatus());
            assertEquals("CLOSED", bothProtectedLegsClosed.getLongLegStatus());
            assertEquals("CLOSED", bothProtectedLegsClosed.getShortLegStatus());
        }
    }


    @Test
    void reconcilesFlatOpenLegsWithExactOrderIdentityAndRoundVersionAgainstMySql() {
        insertRound(FLAT_RECOVERY_ROUND_ID, "xml-query-hedge-flat-recovery", 92007L, "XMLQUERYHEDGEH",
            "DEGRADED", "OPEN", "OPEN",
            "flat-long-key", "flat-short-key",
            "flat-long-client", "flat-short-client", 801L, 802L);

        try (var session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyHedgeRoundMapper.class);
            LocalDateTime now = LocalDateTime.now();

            assertEquals(0, mapper.reconcileFlatPositionLeg(FLAT_RECOVERY_ROUND_ID, "LONG", 901L,
                999L, "flat-long-key", "flat-long-client", 0, now));
            assertEquals("OPEN", mapper.selectById(FLAT_RECOVERY_ROUND_ID).getLongLegStatus());
            assertEquals(0, mapper.selectById(FLAT_RECOVERY_ROUND_ID).getVersion());

            assertEquals(1, mapper.reconcileFlatPositionLeg(FLAT_RECOVERY_ROUND_ID, "LONG", 901L,
                801L, "flat-long-key", "flat-long-client", 0, now));
            var oneLegClosed = mapper.selectById(FLAT_RECOVERY_ROUND_ID);
            assertEquals(901L, oneLegClosed.getLongPositionId());
            assertEquals("CLOSED", oneLegClosed.getLongLegStatus());
            assertEquals("OPEN", oneLegClosed.getShortLegStatus());
            assertEquals("DEGRADED", oneLegClosed.getStatus());
            assertEquals(1, oneLegClosed.getVersion());

            assertEquals(0, mapper.reconcileFlatPositionLeg(FLAT_RECOVERY_ROUND_ID, "SHORT", 902L,
                802L, "flat-short-key", "flat-short-client", 0, now));
            assertEquals("OPEN", mapper.selectById(FLAT_RECOVERY_ROUND_ID).getShortLegStatus());

            assertEquals(1, mapper.reconcileFlatPositionLeg(FLAT_RECOVERY_ROUND_ID, "SHORT", 902L,
                802L, "flat-short-key", "flat-short-client", 1, now));
            var bothLegsClosed = mapper.selectById(FLAT_RECOVERY_ROUND_ID);
            assertEquals(902L, bothLegsClosed.getShortPositionId());
            assertEquals("CLOSED", bothLegsClosed.getLongLegStatus());
            assertEquals("CLOSED", bothLegsClosed.getShortLegStatus());
            assertEquals("CLOSED", bothLegsClosed.getStatus());
            assertEquals(2, bothLegsClosed.getVersion());
        }
    }

    @Test
    void recoversShortFromLegacyClosingRoundWithoutReopeningClosedLong() {
        insertRound(RECOVERY_ROUND_ID, "legacy-closing-short", 92002L, "RECOVERSHORT",
            "CLOSING", "CLOSED", "ACCEPTED", "legacy-long-key", "legacy-short-key",
            "legacy-long-client", "legacy-short-client", 711L, 712L);
        jdbc.update("UPDATE quant_strategy_hedge_round SET long_position_id=701 WHERE id=?", RECOVERY_ROUND_ID);

        try (var session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyHedgeRoundMapper.class);
            LocalDateTime now = LocalDateTime.now();
            assertEquals(0, mapper.updateShortLegStatus(RECOVERY_ROUND_ID, "OPEN", 0, now));
            assertEquals(0, mapper.recoverShortLegOpen(RECOVERY_ROUND_ID, 799L, 0, now));
            assertEquals(0, mapper.recoverShortLegOpen(RECOVERY_ROUND_ID, 712L, 99, now));
            assertEquals(0, mapper.recoverLongLegOpen(RECOVERY_ROUND_ID, 711L, 0, now));
            assertEquals(1, mapper.recoverShortLegOpen(RECOVERY_ROUND_ID, 712L, 0, now));
            var round = mapper.selectById(RECOVERY_ROUND_ID);
            assertEquals("DEGRADED", round.getStatus());
            assertEquals("CLOSED", round.getLongLegStatus());
            assertEquals("OPEN", round.getShortLegStatus());
            assertEquals(1, round.getVersion());
            assertEquals(1, mapper.attachShortPosition(RECOVERY_ROUND_ID, 702L, 712L, 1, now));
            assertEquals(702L, mapper.selectById(RECOVERY_ROUND_ID).getShortPositionId());
        }
    }

    @Test
    void exactRecoveryKeepsSiblingCloseInFlightAndSettlementStopsClosingOnceNoLegIsClosing() {
        insertRound(RECOVERY_ROUND_ID, "closing-short-recover-long", 92002L, "RECOVERLONG",
            "CLOSING", "PARTIALLY_FILLED", "CLOSING", "recovery-long-key", "closing-short-key",
            "recovery-long-client", "closing-short-client", 811L, 812L);
        insertRound(OPEN_ROUND_ID, "closing-long-pending-short", 92001L, "PENDINGSHORT",
            "CLOSING", "CLOSING", "ACCEPTED", "closing-long-key", "pending-short-key",
            "closing-long-client", "pending-short-client", 821L, 822L);
        jdbc.update("UPDATE quant_strategy_hedge_round SET short_position_id=802 WHERE id=?", RECOVERY_ROUND_ID);
        jdbc.update("UPDATE quant_strategy_hedge_round SET long_position_id=801 WHERE id=?", OPEN_ROUND_ID);

        try (var session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantStrategyHedgeRoundMapper.class);
            LocalDateTime now = LocalDateTime.now();
            assertEquals(1, mapper.recoverLongLegOpen(RECOVERY_ROUND_ID, 811L, 0, now));
            assertEquals("CLOSING", mapper.selectById(RECOVERY_ROUND_ID).getStatus());
            assertEquals("CLOSING", mapper.selectById(RECOVERY_ROUND_ID).getShortLegStatus());
            assertEquals(1, mapper.settleShortLegClose(RECOVERY_ROUND_ID, 802L, "CLOSED", 1, now));
            assertEquals("DEGRADED", mapper.selectById(RECOVERY_ROUND_ID).getStatus());

            assertEquals(1, mapper.settleLongLegClose(OPEN_ROUND_ID, 801L, "CLOSED", 0, now));
            assertEquals("DEGRADED", mapper.selectById(OPEN_ROUND_ID).getStatus());
            assertEquals("ACCEPTED", mapper.selectById(OPEN_ROUND_ID).getShortLegStatus());
            assertEquals(1, mapper.recoverShortLegOpen(OPEN_ROUND_ID, 822L, 1, now));
        }
    }

    @Test
    void concurrentFailureProjectionsRequireFreshVersionAndMissingFactsCannotFinalize() throws Exception {
        insertRound(ABORT_ROUND_ID, "concurrent-zero-fill", 92003L, "XMLZERO",
            "OPENING", "DISPATCHING","DISPATCHING","L-zero","S-zero","L-zero","S-zero",null,null);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        var start=new java.util.concurrent.CountDownLatch(1);
        try {
            java.util.List<java.util.concurrent.Future<Integer>> results=new java.util.ArrayList<>();
            for(String leg:java.util.List.of("LONG","SHORT")) results.add(pool.submit(() -> {
                try(var session=sessionFactory.openSession(true)) {
                    if(!start.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return session.getMapper(QuantStrategyHedgeRoundMapper.class).projectFailedOpenLeg(ABORT_ROUND_ID,0,leg,java.time.LocalDateTime.now());
                }
            }));
            start.countDown();
            assertEquals(1, results.get(0).get(10,java.util.concurrent.TimeUnit.SECONDS)+results.get(1).get(10,java.util.concurrent.TimeUnit.SECONDS));
        } finally { pool.shutdownNow(); }
        try(var session=sessionFactory.openSession(true)) {
            var m=session.getMapper(QuantStrategyHedgeRoundMapper.class);
            var r=m.selectById(ABORT_ROUND_ID);
            String losingLeg="FAILED".equals(r.getLongLegStatus()) ? "SHORT" : "LONG";
            assertEquals(1,m.projectFailedOpenLeg(ABORT_ROUND_ID,r.getVersion(),losingLeg,java.time.LocalDateTime.now()));
            r=m.selectById(ABORT_ROUND_ID);
            org.junit.jupiter.api.Assertions.assertFalse(m.exactZeroFillProof(r,"SHORT","S-zero","other-cycle",false,false));
            org.junit.jupiter.api.Assertions.assertFalse(m.exactSettledCycle(r,"LONG",123L,321L,"foreign-cycle"));
            assertEquals(0,m.finishVerifiedTerminal(r,"ABORTED",java.time.LocalDateTime.now())); // bare FAILED/FAILED is not proof
            assertEquals("DEGRADED",m.selectById(ABORT_ROUND_ID).getStatus());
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
            VALUES (?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(), ?, 1000,
                    ?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(), UTC_TIMESTAMP(), 0)
            """, id, roundKey, STRATEGY_ID, instanceId, CREDENTIAL_ID, symbol, status,
            longStatus, shortStatus, longKey, shortKey, longClientId, shortClientId,
            longOrderId, shortOrderId);
    }
}
