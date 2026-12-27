package org.dromara.quant.strategy.dualhedge.hedge.mapper;

import java.time.LocalDateTime;
import java.util.UUID;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.*;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.*;

/** Uses the actual production MyBatis statements. Only a new volatile in-memory DB is reachable. */
class DualHedgeUnsentExpiryMapperTest {
    private static final String REASON="原始开仓信号已过期，确认该预留未向交易所发送";
    private static final LocalDateTime AT=LocalDateTime.parse("2026-12-22T07:22:59.250");
    private SqlSessionFactory sessions;
    private SqlSession session;
    private JdbcTemplate jdbc;
    private QuantStrategyHedgeRoundMapper mapper;

    @BeforeEach void setup() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE","sa","");
        var cfg=new com.baomidou.mybatisplus.core.MybatisConfiguration();
        cfg.setEnvironment(new Environment("isolated",new JdbcTransactionFactory(),ds));
        var globals=new com.baomidou.mybatisplus.core.config.GlobalConfig();
        globals.setDbConfig(new com.baomidou.mybatisplus.core.config.GlobalConfig.DbConfig());
        globals.setIdentifierGenerator(new com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator());
        com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils.setGlobalConfig(cfg,globals);
        cfg.addMapper(QuantStrategyHedgeRoundMapper.class);
        cfg.setMapUnderscoreToCamelCase(true);cfg.setLocalCacheScope(LocalCacheScope.STATEMENT);
        String xml="mapper/quant/strategy/dualhedge/QuantStrategyHedgeRoundMapper.xml";
        try(var in=getClass().getClassLoader().getResourceAsStream(xml)){
            new XMLMapperBuilder(in,cfg,xml,cfg.getSqlFragments()).parse();
        }
        sessions=new com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder().build(cfg);
        session=sessions.openSession(true);
        session.getConnection(); mapper=session.getMapper(QuantStrategyHedgeRoundMapper.class);jdbc=new JdbcTemplate(ds);
        sql("CREATE TABLE quant_strategy_hedge_round(id BIGINT PRIMARY KEY,credential_id BIGINT,strategy_id BIGINT,instance_id BIGINT,symbol VARCHAR,status VARCHAR,signal_attempt INT,expiry_recheck_after_utc TIMESTAMP,signal_event_time TIMESTAMP,long_leg_status VARCHAR,short_leg_status VARCHAR,long_idempotency_key VARCHAR,short_idempotency_key VARCHAR,long_client_order_id VARCHAR,short_client_order_id VARCHAR,long_order_id BIGINT,short_order_id BIGINT,long_position_id BIGINT,short_position_id BIGINT,updated_at TIMESTAMP,version INT)");
        sql("CREATE TABLE quant_execution_record(credential_id BIGINT,strategy_id BIGINT,strategy_instance_id BIGINT,symbol VARCHAR,operation_type VARCHAR,execution_status VARCHAR,error_message VARCHAR,idempotency_key VARCHAR,client_order_id VARCHAR,target_quantity DECIMAL,exchange_order_id BIGINT,exchange_order_status VARCHAR,position_id BIGINT,claim_token VARCHAR,claim_until TIMESTAMP,UNIQUE(credential_id,idempotency_key))");
        sql("CREATE TABLE quant_strategy_position_state(instance_id BIGINT,leg_key VARCHAR,direction VARCHAR,status VARCHAR,position_qty DECIMAL,initial_position_qty DECIMAL,position_cycle_key VARCHAR,position_id BIGINT,opened_at TIMESTAMP,pending_action VARCHAR,pending_idempotency_key VARCHAR,pending_client_order_id VARCHAR,pending_order_id BIGINT,recovery_required INT,unsafe_recovery INT,other_recovery_required INT,other_unsafe_recovery INT,protection_recovery_required INT,protection_unsafe_recovery INT)");
        sql("CREATE TABLE quant_order_dispatch_ticket(credential_id BIGINT,symbol VARCHAR,idempotency_key VARCHAR,client_order_id VARCHAR,dispatch_status VARCHAR,operation_type VARCHAR,exchange_order_id BIGINT)");
        sql("CREATE TABLE quant_protection_order(id BIGINT,credential_id BIGINT,symbol VARCHAR,client_order_id VARCHAR,status VARCHAR,close_position BOOLEAN,exchange_order_id BIGINT,executed_quantity DECIMAL,position_cycle_key VARCHAR)");
        sql("CREATE TABLE quant_live_dispatch_guard(credential_id BIGINT,symbol VARCHAR,active_dispatch_key VARCHAR, paired_dispatch_key VARCHAR(160), parallel_round_id BIGINT, active_hedge_leg VARCHAR(8))");
        sql("CREATE TABLE quant_strategy_pre_dispatch_intent(credential_id BIGINT,idempotency_key VARCHAR,client_order_id VARCHAR)");
        sql("CREATE TABLE quant_strategy_order_intent(credential_id BIGINT,symbol VARCHAR,client_order_id VARCHAR)");
        sql("CREATE TABLE quant_order(credential_id BIGINT,symbol VARCHAR,idempotency_key VARCHAR,client_order_id VARCHAR,status VARCHAR)");
        sql("CREATE TABLE quant_trade(credential_id BIGINT,symbol VARCHAR,trade_time TIMESTAMP)");
        sql("CREATE TABLE quant_strategy_fill_allocation(credential_id BIGINT,symbol VARCHAR,trade_time TIMESTAMP,position_cycle_key VARCHAR)");
        sql("INSERT INTO quant_strategy_hedge_round VALUES(1,4,2,3,'RIVERUSDT','DEGRADED',0,NULL,'2026-12-22 07:22:54','FAILED','FAILED','L','S','L','S',NULL,NULL,NULL,NULL,NULL,4)");
        for(String leg:new String[]{"LONG","SHORT"}) {
            String key=leg.substring(0,1);
            jdbc.update("INSERT INTO quant_execution_record VALUES(4,2,3,'RIVERUSDT','OPEN','FAILED',?,?,?,20,NULL,NULL,NULL,NULL,NULL)",REASON,key,key);
            jdbc.update("INSERT INTO quant_strategy_position_state VALUES(3,?,?,'CLOSED',0,0,?,NULL,NULL,NULL,NULL,NULL,NULL,0,0,0,0,0,0)",leg,leg,"cycle-"+key);
        }
    }
    @AfterEach void close(){if(session!=null)session.close();}
    private void sql(String q){jdbc.execute(q);}
    private QuantStrategyHedgeRound row(){return mapper.findByIdForUpdate(1L);}
    @Test void twoFailedLegsAloneCannotRearm() {
        assertEquals(0,mapper.stampExpiredUnsentPair(row(),REASON,AT));
        assertFalse(mapper.verifiesUnsentExpiry(row(),REASON));
        sql("UPDATE quant_strategy_hedge_round SET status='ABORTED'");
        assertEquals(1,mapper.stampExpiredUnsentPair(row(),REASON,AT));assertEquals(AT,row().getExpiryRecheckAfterUtc());
        assertTrue(mapper.verifiesUnsentExpiry(row(),REASON));assertEquals(0,mapper.stampExpiredUnsentPair(row(),REASON,AT.plusSeconds(1)));
    }
    @Test void concurrentWorkersAndRestartCannotCreateAThirdAttemptOrReuseAnOldOrderIdentity() throws Exception {
        sql("ALTER TABLE quant_strategy_hedge_round ADD hedge_round_key VARCHAR(36) UNIQUE");
        sql("ALTER TABLE quant_strategy_hedge_round ADD entry_kline_open_time TIMESTAMP");
        sql("ALTER TABLE quant_strategy_hedge_round ADD entry_equity_snapshot DECIMAL");
        sql("ALTER TABLE quant_strategy_hedge_round ADD created_at TIMESTAMP");
        sql("ALTER TABLE quant_strategy_hedge_round ADD active_scope VARCHAR GENERATED ALWAYS AS (CASE WHEN status NOT IN ('CLOSED','ABORTED') THEN CONCAT(instance_id,':',UPPER(symbol)) ELSE NULL END) UNIQUE");
        sql("ALTER TABLE quant_strategy_hedge_round ADD UNIQUE(instance_id,symbol,entry_kline_open_time,signal_attempt)");
        sql("ALTER TABLE quant_strategy_hedge_round ADD CHECK(signal_attempt IN (0,1))");
        sql("UPDATE quant_strategy_hedge_round SET hedge_round_key='root',entry_kline_open_time='2026-12-22 07:15:00',entry_equity_snapshot=100,status='ABORTED'");
        assertEquals(1,mapper.stampExpiredUnsentPair(row(),REASON,AT));
        var go=new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.Callable<Boolean> attempt=()->{
            go.await();try(var worker=sessions.openSession(false)){
                worker.getConnection().setTransactionIsolation(java.sql.Connection.TRANSACTION_READ_COMMITTED);
                var rounds=new org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeRoundService(worker.getMapper(QuantStrategyHedgeRoundMapper.class));
                var fresh=new QuantStrategyHedgeRound();fresh.setHedgeRoundKey("root");fresh.setStrategyId(2L);fresh.setInstanceId(3L);fresh.setCredentialId(4L);
                fresh.setSymbol("RIVERUSDT");fresh.setEntryKlineOpenTime(LocalDateTime.parse("2026-12-22T07:15:00"));
                fresh.setSignalEventTime(AT.plusSeconds(1));fresh.setEntryEquitySnapshot(new java.math.BigDecimal("110"));
                fresh.setLongIdempotencyKey("L");fresh.setLongClientOrderId("L");fresh.setShortIdempotencyKey("S");fresh.setShortClientOrderId("S");
                try{var next=rounds.createAfterUnsentExpiry(1L,fresh,AT.plusSeconds(1).toInstant(java.time.ZoneOffset.UTC),()->true);assertEquals(1,next.getSignalAttempt());worker.commit();return true;}
                catch(org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeRoundService.ExistingSignalException expected){worker.rollback();return false;}
            }
        };
        try(var threads=java.util.concurrent.Executors.newFixedThreadPool(2)){
            var a=threads.submit(attempt);var b=threads.submit(attempt);go.countDown();
            assertNotEquals(a.get(10,java.util.concurrent.TimeUnit.SECONDS),b.get(10,java.util.concurrent.TimeUnit.SECONDS));
        }
        assertFalse(attempt.call()); // new process/session, already won
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM quant_strategy_hedge_round",Integer.class));
        assertEquals("ABORTED",row().getStatus());assertEquals("L",row().getLongClientOrderId());
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(DISTINCT short_client_order_id) FROM quant_strategy_hedge_round",Integer.class));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->sql("UPDATE quant_strategy_hedge_round SET signal_attempt=2 WHERE signal_attempt=1"));
    }

    @Test void neverReservedExpiryIsNotAGenericAbort() {
        sql("DELETE FROM quant_execution_record");
        sql("UPDATE quant_strategy_hedge_round SET status='SIGNAL_READY',long_leg_status='NOT_STARTED',short_leg_status='NOT_STARTED'");
        assertEquals(0,mapper.abortExpiredSignalReady(1L,AT.minusSeconds(10),AT,AT));
        assertEquals(1,mapper.abortExpiredSignalReady(1L,AT.minusSeconds(2),AT,AT));assertTrue(mapper.verifiesUnsentExpiry(row(),REASON));
        sql("UPDATE quant_strategy_hedge_round SET expiry_recheck_after_utc=NULL");
        assertFalse(mapper.verifiesUnsentExpiry(row(),REASON));
    }
    @Test void retiredNativeProofDoesNotBlockFreshUnsentRecheckButOwnOrUnverifiedTicketsStillDo() {
        sql("DELETE FROM quant_execution_record");
        sql("UPDATE quant_strategy_hedge_round SET status='SIGNAL_READY',long_leg_status='NOT_STARTED',short_leg_status='NOT_STARTED'");
        assertEquals(1,mapper.abortExpiredSignalReady(1L,AT.minusSeconds(2),AT,AT));
        sql("INSERT INTO quant_order_dispatch_ticket VALUES(4,'RIVERUSDT','PROT_CREATE:9:old','QHARD_old','SUPERSEDED','PROTECT_CREATE',NULL)");
        sql("INSERT INTO quant_protection_order VALUES(9,4,'RIVERUSDT','QHARD_old','SUPERSEDED',TRUE,NULL,0,'old-cycle')");
        assertFalse(mapper.verifiesUnsentExpiry(row(),REASON));
        sql("UPDATE quant_protection_order SET status='ABSENT_CONFIRMED'");
        assertTrue(mapper.verifiesUnsentExpiry(row(),REASON));
        sql("UPDATE quant_order_dispatch_ticket SET idempotency_key='PROT_CREATE:8:wrong'");
        assertFalse(mapper.verifiesUnsentExpiry(row(),REASON));
        sql("UPDATE quant_order_dispatch_ticket SET idempotency_key='PROT_CREATE:9:old',dispatch_status='UNKNOWN'");
        assertFalse(mapper.verifiesUnsentExpiry(row(),REASON));
        sql("UPDATE quant_order_dispatch_ticket SET dispatch_status='SUPERSEDED'");
        sql("UPDATE quant_protection_order SET executed_quantity=1");
        assertFalse(mapper.verifiesUnsentExpiry(row(),REASON));
        sql("UPDATE quant_protection_order SET executed_quantity=0,client_order_id='L'");
        sql("UPDATE quant_order_dispatch_ticket SET client_order_id='L'");
        assertFalse(mapper.verifiesUnsentExpiry(row(),REASON));
    }

    @ParameterizedTest @ValueSource(strings={
        "UPDATE quant_execution_record SET error_message='Exchange price-band rejection' WHERE client_order_id='S'",
        "UPDATE quant_execution_record SET execution_status='UNKNOWN' WHERE client_order_id='S'",
        "UPDATE quant_execution_record SET exchange_order_id=998 WHERE client_order_id='S'",
        "UPDATE quant_execution_record SET exchange_order_status='PARTIALLY_FILLED' WHERE client_order_id='S'",
        "UPDATE quant_execution_record SET claim_token='pending' WHERE client_order_id='S'",
        "DELETE FROM quant_execution_record WHERE client_order_id='S'",
        "UPDATE quant_execution_record SET client_order_id='T' WHERE idempotency_key='S'",
        "UPDATE quant_execution_record SET credential_id=99 WHERE client_order_id='S'",
        "UPDATE quant_execution_record SET strategy_instance_id=99 WHERE client_order_id='L'",
        "INSERT INTO quant_execution_record(credential_id,symbol,idempotency_key,client_order_id,execution_status) VALUES(4,'RIVERUSDT','OTHER','OTHER','RESERVED')",
        "INSERT INTO quant_order_dispatch_ticket(credential_id,symbol,idempotency_key,client_order_id,dispatch_status) VALUES(4,'RIVERUSDT','OTHER','OTHER','UNKNOWN')",
        "INSERT INTO quant_order_dispatch_ticket(credential_id,symbol,idempotency_key,client_order_id,dispatch_status) VALUES(4,'RIVERUSDT','OTHER','L','ACKED')",
        "INSERT INTO quant_live_dispatch_guard(credential_id,symbol,active_dispatch_key) VALUES(4,'RIVERUSDT','ANY_OWNER')",
        "INSERT INTO quant_strategy_pre_dispatch_intent VALUES(4,'L','L')",
        "INSERT INTO quant_strategy_order_intent VALUES(4,'RIVERUSDT','S')",
        "INSERT INTO quant_order VALUES(4,'RIVERUSDT','S','OTHER','FILLED')",
        "INSERT INTO quant_trade VALUES(4,'RIVERUSDT',TIMESTAMP '2026-12-22 07:22:55')",
        "INSERT INTO quant_strategy_fill_allocation VALUES(4,'RIVERUSDT',TIMESTAMP '2026-12-22 07:22:51','cycle-S')",
        "UPDATE quant_strategy_position_state SET status='EXIT_PENDING' WHERE leg_key='LONG'",
        "UPDATE quant_strategy_position_state SET position_qty=4 WHERE leg_key='SHORT'",
        "UPDATE quant_strategy_position_state SET protection_unsafe_recovery=1 WHERE leg_key='SHORT'",
        "UPDATE quant_strategy_position_state SET position_id=11 WHERE leg_key='LONG'",
        "DELETE FROM quant_strategy_position_state WHERE leg_key='SHORT'",
        "UPDATE quant_strategy_hedge_round SET status='OPENING'",
        "UPDATE quant_strategy_hedge_round SET long_leg_status='CLOSED'",
        "UPDATE quant_strategy_hedge_round SET short_order_id=1234",
        "UPDATE quant_strategy_hedge_round SET signal_attempt=1",
        "UPDATE quant_strategy_hedge_round SET expiry_recheck_after_utc=NULL"
    }) void contradictoryFactIndependentlyBlocks(String change) {
        sql("UPDATE quant_strategy_hedge_round SET status='ABORTED'");
        assertEquals(1,mapper.stampExpiredUnsentPair(row(),REASON,AT));sql(change);
        assertFalse(mapper.verifiesUnsentExpiry(row(),REASON));
    }
}
