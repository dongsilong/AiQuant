package org.dromara.quant.protection;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import javax.sql.DataSource;
import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
@EnabledIfEnvironmentVariable(named="QUANT_RETIRED_TARGET_MYSQL_URL",matches="jdbc:mysql://127[.]0[.]0[.]1:13409/quant_retired_target_isolated.*")
class RetiredNativeWholeLegTargetClosureMySqlIntegrationTest {
    private DataSource data; private SqlSessionFactory factory; private boolean verified;
    static final long CREDENTIAL=881234569001L, POSITION=881234569050L, PROTECTION=881234569030L;
    static final String CYCLE="5cc7c384-1207-44b9-9b65-7ca8fdd02da8";
    private static final String TARGET_KEY="SHA2(CONCAT('881234569001:', '"+CYCLE+"', ':SHORT:DUAL_HEDGE_STEP_SL'),256)";
    private void execute(String sql) throws Exception {try(var c=data.getConnection();var st=c.createStatement()){st.executeUpdate(sql);}}
    @BeforeEach void setup() throws Exception {
        data=new UnpooledDataSource("com.mysql.cj.jdbc.Driver",System.getenv("QUANT_RETIRED_TARGET_MYSQL_URL"),"root","");
        try(var c=data.getConnection();var st=c.createStatement();var r=st.executeQuery("SELECT @@port,DATABASE(),@@datadir")){
            assertTrue(r.next());assertEquals(13409,r.getInt(1));assertEquals("quant_retired_target_isolated",r.getString(2));assertTrue(r.getString(3).contains("aiquant-retired-target-closure-20261226"));
        }
        verified=true;clear();
        execute("INSERT INTO quant_credential(id,user_id,account_name,run_mode,credential_runtime_version,del_flag,status) VALUES(881234569001,1,'retired-target','TESTNET',3,0,'0')");
        execute("INSERT INTO quant_strategy(id,strategy_name,plugin_code,plugin_version,strategy_type,default_interval,default_open_ratio,default_stop_loss_ratio,params_json) VALUES(881234569011,'dual fixture','dual_hedge_slope','1','DUAL','1m',0.1,0.03,'{}')");
        execute("INSERT INTO quant_symbol(id,symbol,quote_asset,price_precision,quantity_precision,price_tick_size,quantity_step,market_quantity_step,min_notional,exchange_status) VALUES(881234569012,'RIVERUSDT','USDT',4,2,0.0001,0.01,0.01,1,'TRADING')");
        execute("INSERT INTO quant_strategy_symbol(id,strategy_id,symbol_id,interval_code,open_ratio,stop_loss_ratio,leverage,params_json) VALUES(881234569013,881234569011,881234569012,'1m',0.1,0.03,10,'{}')");
        execute("INSERT INTO quant_strategy_instance(id,strategy_id,strategy_symbol_id,credential_id,status) VALUES(881234569014,881234569011,881234569013,881234569001,'RUNNING')");
        execute("INSERT INTO quant_position(id,credential_id,symbol,position_side,quantity,entry_price,mark_price,unrealized_pnl,updated_at) VALUES(881234569050,881234569001,'RIVERUSDT','SHORT',0,1.2,1.182,0,UTC_TIMESTAMP())");
        execute("INSERT INTO quant_position(id,credential_id,symbol,position_side,quantity,entry_price,mark_price,unrealized_pnl,updated_at) VALUES(881234569051,881234569001,'RIVERUSDT','LONG',0,1.2,1.182,0,UTC_TIMESTAMP())");
        execute("INSERT INTO quant_strategy_hedge_round(id,hedge_round_key,strategy_id,instance_id,credential_id,symbol,entry_kline_open_time,status,entry_equity_snapshot,long_leg_status,short_leg_status,long_order_id,short_order_id,long_position_id,short_position_id,created_at,updated_at) VALUES(881234569020,'old-round',881234569011,881234569014,881234569001,'RIVERUSDT','2026-12-24 10:00:00','CLOSED',1000,'CLOSED','CLOSED',42,43,881234569051,881234569050,UTC_TIMESTAMP(),UTC_TIMESTAMP())");
        execute("INSERT INTO quant_strategy_order_intent(credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,position_side,fill_role,exchange_side,client_order_id,position_cycle_key) VALUES(881234569001,'RIVERUSDT',43,881234569011,881234569014,'SHORT','OPEN','SELL','old-open-client','"+CYCLE+"')");
        execute("INSERT INTO quant_protection_order(id,credential_id,position_id,symbol,position_side,client_order_id,created_at_epoch_ms,protection_type,order_type,working_type,quantity,stop_price,status,position_cycle_key,executed_quantity,target_version,step_index,strategy_id,strategy_instance_id,close_position) VALUES(881234569030,881234569001,881234569050,'RIVERUSDT','SHORT','QSTOP_retired',1798272000000,'DUAL_HEDGE_STEP_SL','STOP_MARKET','MARK_PRICE',1067.3,1.182,'SUPERSEDED','"+CYCLE+"',0,1,1,881234569011,881234569014,1)");
        execute("INSERT INTO quant_protection_target(target_key,credential_id,position_id,position_cycle_key,position_side,protection_type,target_version,step_index,confirmed_step,quantity,trigger_price,order_type,pending_order_id,updated_at) VALUES("+TARGET_KEY+",881234569001,881234569050,'"+CYCLE+"','SHORT','DUAL_HEDGE_STEP_SL',1,1,0,1067.3,1.182,'STOP_MARKET',881234569030,UTC_TIMESTAMP())");
        execute("INSERT INTO quant_order_dispatch_ticket(id,credential_id,symbol,idempotency_key,operation_type,client_order_id,dispatch_status,updated_at) VALUES(881234569040,881234569001,'RIVERUSDT','PROT_CREATE:881234569030:1','PROTECT_CREATE','QSTOP_retired','SUPERSEDED',DATE_SUB(UTC_TIMESTAMP(),INTERVAL 300 SECOND))");
        var conf=new org.apache.ibatis.session.Configuration(new Environment("retired-target-isolated",new JdbcTransactionFactory(),data));conf.setMapUnderscoreToCamelCase(true);
        try(var xml=getClass().getClassLoader().getResourceAsStream("mapper/quant/QuantProtectionOrderMapper.xml")){new XMLMapperBuilder(xml,conf,"mapper/quant/QuantProtectionOrderMapper.xml",conf.getSqlFragments()).parse();}
        factory=new SqlSessionFactoryBuilder().build(conf);
    }
    @AfterEach void clear() throws Exception {
        if(!verified || data==null)return;
        for(String table:new String[]{"quant_protection_target","quant_protection_order","quant_strategy_fill_journal","quant_strategy_order_intent","quant_strategy_hedge_round","quant_live_dispatch_guard","quant_execution_record","quant_order","quant_order_dispatch_ticket","quant_position"})execute("DELETE FROM "+table+" WHERE credential_id=881234569001");
        execute("DELETE FROM quant_strategy_position_state WHERE instance_id=881234569014");
        execute("DELETE FROM quant_strategy_instance WHERE id=881234569014");execute("DELETE FROM quant_strategy_symbol WHERE id=881234569013");execute("DELETE FROM quant_symbol WHERE id=881234569012");execute("DELETE FROM quant_strategy WHERE id=881234569011");execute("DELETE FROM quant_credential WHERE id=881234569001");
    }
    private QuantProtectionOrder protection(){var p=new QuantProtectionOrder();p.setId(PROTECTION);p.setCredentialId(CREDENTIAL);p.setPositionId(POSITION);p.setSymbol("RIVERUSDT");p.setPositionSide("SHORT");p.setPositionCycleKey(CYCLE);p.setClientOrderId("QSTOP_retired");p.setCreatedAtEpochMillis(1798272000000L);return p;}
    private int mark(){try(var s=factory.openSession(true)){return s.getMapper(QuantProtectionOrderMapper.class).markVerifiedAbsentNativeWholeLegStop(protection(),3L);}}
    private String value(String sql)throws Exception{try(var c=data.getConnection();var st=c.createStatement();var r=st.executeQuery(sql)){assertTrue(r.next());return r.getString(1);}}
    private String pending()throws Exception{return value("SELECT pending_order_id FROM quant_protection_target WHERE credential_id=881234569001 AND position_cycle_key='"+CYCLE+"' AND protection_type='DUAL_HEDGE_STEP_SL'");}
    private String status()throws Exception{return value("SELECT status FROM quant_protection_order WHERE id=881234569030");}
    @Test void exactRetiredConfirmedAbsenceMustCloseOnlyOriginalPendingReference()throws Exception{
        execute("INSERT INTO quant_strategy_position_state(id,instance_id,leg_key,position_id,position_cycle_key,status,direction,position_qty,protection_recovery_required,updated_at) VALUES(881234569060,881234569014,'SHORT',881234569050,'new-cycle','CLOSED','SHORT',0,'1',UTC_TIMESTAMP())");
        execute("INSERT INTO quant_protection_target(target_key,credential_id,position_id,position_cycle_key,position_side,protection_type,target_version,step_index,confirmed_step,quantity,trigger_price,order_type,pending_order_id,owner_token,lease_until,updated_at) VALUES(SHA2('881234569001:new-cycle:SHORT:DUAL_HEDGE_STEP_SL',256),881234569001,881234569050,'new-cycle','SHORT','DUAL_HEDGE_STEP_SL',2,2,1,3,1.1,'STOP_MARKET',999,'new-owner',DATE_ADD(UTC_TIMESTAMP(),INTERVAL 30 SECOND),UTC_TIMESTAMP())");
        execute("INSERT INTO quant_strategy_fill_journal(id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,quantity,price,trade_time,attribution_status,created_at,updated_at) VALUES(881234569061,881234569001,'RIVERUSDT',9999,9998,'BUY','SHORT',1067.3,1.18,UTC_TIMESTAMP(),'WAITING_ORDER',UTC_TIMESTAMP(),UTC_TIMESTAMP())");
        assertEquals(2,mark(),"both exact terminal order and target update in same statement");assertEquals("ABSENT_CONFIRMED",status());
        assertNull(pending(),"exact pending target cannot survive a fresh confirmed absence");
        assertEquals("999:new-owner",value("SELECT CONCAT(pending_order_id,':',owner_token) FROM quant_protection_target WHERE position_cycle_key='new-cycle' AND credential_id=881234569001"));
        assertEquals("1:1:0:1067.30000000:1.18200000:STOP_MARKET",value("SELECT CONCAT(target_version,':',step_index,':',confirmed_step,':',quantity,':',trigger_price,':',order_type) FROM quant_protection_target WHERE target_key="+TARGET_KEY));
        assertEquals("WAITING_ORDER",value("SELECT attribution_status FROM quant_strategy_fill_journal WHERE id=881234569061"));
        assertEquals("1",value("SELECT protection_recovery_required FROM quant_strategy_position_state WHERE id=881234569060"));
        assertEquals("SUPERSEDED",value("SELECT dispatch_status FROM quant_order_dispatch_ticket WHERE id=881234569040"));
        assertEquals(0,mark());
    }
    @Test void competingConfirmationsOnlyOneAtomicClosure()throws Exception{
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)){
            var start=new java.util.concurrent.CountDownLatch(1);var a=pool.submit(()->{start.await();return mark();});var b=pool.submit(()->{start.await();return mark();});start.countDown();assertEquals(2,a.get()+b.get());
        }
        assertEquals("ABSENT_CONFIRMED",status());assertNull(pending());
    }
    @Test void concurrentOwnerClaimWinsBeforeTargetCasWithoutLosingAbsenceProof()throws Exception{
        try(var c=data.getConnection();var workers=java.util.concurrent.Executors.newFixedThreadPool(1)){
            c.setAutoCommit(false);
            try(var st=c.createStatement()){
                assertEquals(1,st.executeUpdate("UPDATE quant_protection_target SET owner_token='racing-owner',lease_until=DATE_ADD(UTC_TIMESTAMP(),INTERVAL 30 SECOND) WHERE target_key="+TARGET_KEY));
                var started=new java.util.concurrent.CountDownLatch(1);
                var future=workers.submit(()->{started.countDown();return mark();});
                assertTrue(started.await(2,java.util.concurrent.TimeUnit.SECONDS));
                Thread.sleep(100);assertFalse(future.isDone());
                c.commit(); assertEquals(1,future.get(5,java.util.concurrent.TimeUnit.SECONDS));
            } finally {c.rollback();}
        }
        assertEquals("ABSENT_CONFIRMED",status());assertEquals("881234569030",pending());
        assertEquals("racing-owner",value("SELECT owner_token FROM quant_protection_target WHERE target_key="+TARGET_KEY));
    }
    @Test void noTargetStillConfirmsOriginalOrder()throws Exception{
        execute("DELETE FROM quant_protection_target WHERE target_key="+TARGET_KEY);
        assertEquals(1,mark());assertEquals("ABSENT_CONFIRMED",status());
        assertEquals("0",value("SELECT COUNT(*) FROM quant_protection_target WHERE credential_id=881234569001"));
    }
    @Test void historicalAbsenceWithoutFreshProofIsNotRewritten()throws Exception{
        execute("UPDATE quant_protection_order SET status='ABSENT_CONFIRMED' WHERE id=881234569030");
        assertEquals(0,mark());assertEquals("881234569030",pending());
    }
    @ParameterizedTest
    @ValueSource(strings={"target-current","target-previous","target-owner","target-lease-only","target-version","target-step","target-quantity","target-price","target-order-type","target-key","trigger","child","actual-fill","round-open","intent-cycle","ambiguous-round","other-active-round","active-state","pending-state","other-owner","single-strategy","deleted-credential","client-case","key-case"})
    void ambiguousTargetKeepsPendingWhileOriginalAbsenceStillConfirms(String scenario)throws Exception{
        String sql=switch(scenario){
            case "target-current" -> "UPDATE quant_protection_target SET current_order_id=77 WHERE target_key="+TARGET_KEY;
            case "target-previous" -> "UPDATE quant_protection_target SET previous_order_id=77 WHERE target_key="+TARGET_KEY;
            case "target-owner" -> "UPDATE quant_protection_target SET owner_token='busy',lease_until=DATE_ADD(UTC_TIMESTAMP(),INTERVAL 30 SECOND) WHERE target_key="+TARGET_KEY;
            case "target-lease-only" -> "UPDATE quant_protection_target SET lease_until=DATE_ADD(UTC_TIMESTAMP(),INTERVAL 30 SECOND) WHERE target_key="+TARGET_KEY;
            case "target-version" -> "UPDATE quant_protection_target SET target_version=2 WHERE target_key="+TARGET_KEY;
            case "target-step" -> "UPDATE quant_protection_target SET step_index=2 WHERE target_key="+TARGET_KEY;
            case "target-quantity" -> "UPDATE quant_protection_target SET quantity=1067.4 WHERE target_key="+TARGET_KEY;
            case "target-price" -> "UPDATE quant_protection_target SET trigger_price=1.183 WHERE target_key="+TARGET_KEY;
            case "target-order-type" -> "UPDATE quant_protection_target SET order_type='TAKE_PROFIT_MARKET' WHERE target_key="+TARGET_KEY;
            case "target-key" -> "UPDATE quant_protection_target SET target_key='wrong-hash' WHERE target_key="+TARGET_KEY;
            case "trigger" -> "UPDATE quant_protection_order SET trigger_time_epoch_ms=1798272000001 WHERE id=881234569030";
            case "child" -> "UPDATE quant_protection_order SET child_created_at_epoch_ms=1798272000001 WHERE id=881234569030";
            case "actual-fill" -> "UPDATE quant_protection_order SET actual_fill_price=1.182 WHERE id=881234569030";
            case "round-open" -> "UPDATE quant_strategy_hedge_round SET status='OPEN' WHERE id=881234569020";
            case "intent-cycle" -> "UPDATE quant_strategy_order_intent SET position_cycle_key='different-cycle' WHERE credential_id=881234569001 AND exchange_order_id=43";
            case "ambiguous-round" -> otherRound("duplicate-closed","CLOSED");
            case "other-active-round" -> otherRound("new-round","OPENING");
            case "active-state" -> state("OPEN",1,"NULL");
            case "pending-state" -> state("CLOSED",0,"'CLOSE'");
            case "other-owner" -> "INSERT INTO quant_protection_target(target_key,credential_id,position_id,position_cycle_key,position_side,protection_type,target_version,step_index,confirmed_step,owner_token,lease_until,updated_at) VALUES(SHA2('881234569001:"+CYCLE+":SHORT:HARD_STOP',256),881234569001,881234569050,'"+CYCLE+"','SHORT','HARD_STOP',0,0,0,'another-owner',DATE_ADD(UTC_TIMESTAMP(),INTERVAL 30 SECOND),UTC_TIMESTAMP())";
            case "single-strategy" -> "UPDATE quant_strategy SET plugin_code='ma_cross_step' WHERE id=881234569011";
            case "deleted-credential" -> "UPDATE quant_credential SET del_flag=1 WHERE id=881234569001";
            case "client-case" -> "UPDATE quant_order_dispatch_ticket SET client_order_id='qstop_retired' WHERE id=881234569040";
            case "key-case" -> "UPDATE quant_order_dispatch_ticket SET idempotency_key='prot_create:881234569030:1' WHERE id=881234569040";
            default -> throw new AssertionError(scenario);
        };
        execute(sql);assertEquals(1,mark());assertEquals("ABSENT_CONFIRMED",status());assertEquals("881234569030",pending());
    }
    @ParameterizedTest
    @ValueSource(strings={"live","credential-version","position-open","gate","duplicate-ticket","order-executed"})
    void originalStrictEvidenceStillBlocksBothUpdates(String scenario)throws Exception{
        String sql=switch(scenario){
            case "live" -> "UPDATE quant_credential SET run_mode='LIVE' WHERE id=881234569001";
            case "credential-version" -> "UPDATE quant_credential SET credential_runtime_version=4 WHERE id=881234569001";
            case "position-open" -> "UPDATE quant_position SET quantity=-1 WHERE id=881234569050";
            case "gate" -> "INSERT INTO quant_live_dispatch_guard(credential_id,symbol,active_dispatch_key) VALUES(881234569001,'RIVERUSDT','new-dispatch')";
            case "duplicate-ticket" -> "INSERT INTO quant_order_dispatch_ticket(id,credential_id,symbol,idempotency_key,operation_type,client_order_id,dispatch_status,updated_at) VALUES(881234569041,881234569001,'RIVERUSDT','PROT_CREATE:881234569030:2','PROTECT_CREATE','QSTOP_retired','SUPERSEDED',DATE_SUB(UTC_TIMESTAMP(),INTERVAL 300 SECOND))";
            case "order-executed" -> "UPDATE quant_protection_order SET executed_quantity=1 WHERE id=881234569030";
            default -> throw new AssertionError(scenario);
        }; execute(sql);assertEquals(0,mark());assertEquals("SUPERSEDED",status());assertEquals("881234569030",pending());
    }
    @Test void targetClosurePlanUsesExactCycleAndPositionIndexes()throws Exception{
        // Old unrelated cycles for this same position must not require target history scanning.
        try(var c=data.getConnection();var ps=c.prepareStatement("INSERT INTO quant_protection_target(target_key,credential_id,position_id,position_cycle_key,position_side,protection_type,target_version,step_index,confirmed_step,updated_at) VALUES(SHA2(?,256),881234569001,881234569050,?,'SHORT','DUAL_HEDGE_STEP_SL',0,0,0,UTC_TIMESTAMP())")) {
            for(int j=0;j<1000;j++){ps.setString(1,"old-target-"+j);ps.setString(2,"other-cycle-"+j);ps.addBatch();}ps.executeBatch();
        }
        var update=factory.getConfiguration().getMappedStatement(QuantProtectionOrderMapper.class.getName()+".markVerifiedAbsentNativeWholeLegStop");
        var params=java.util.Map.of("p",protection(),"credentialVersion",3L); var bound=update.getBoundSql(params);
        try(var c=data.getConnection();var ps=c.prepareStatement("EXPLAIN FORMAT=JSON "+bound.getSql())){
            new org.apache.ibatis.scripting.defaults.DefaultParameterHandler(update,params,bound).setParameters(ps);
            try(var rows=ps.executeQuery()){
                assertTrue(rows.next());String plan=rows.getString(1);var json=new com.fasterxml.jackson.databind.ObjectMapper().readTree(plan);
                assertPlanIndex(json,plan,"retiredTarget","uk_quant_protection_target_cycle",4);
                assertPlanIndex(json,plan,"busy","idx_quant_protection_target_position",3);
            }
        }
        assertEquals(2,mark()); assertNull(pending());assertEquals("1001",value("SELECT COUNT(*) FROM quant_protection_target WHERE credential_id=881234569001"));
    }
    private static java.util.List<com.fasterxml.jackson.databind.JsonNode> planTables(com.fasterxml.jackson.databind.JsonNode node){var out=new java.util.ArrayList<com.fasterxml.jackson.databind.JsonNode>();if(node.has("table_name"))out.add(node);node.forEach(c->out.addAll(planTables(c)));return out;}
    private static void assertPlanIndex(com.fasterxml.jackson.databind.JsonNode json,String plan,String table,String key,int parts){var matches=planTables(json).stream().filter(t->table.equals(t.path("table_name").asText())&&key.equals(t.path("key").asText())).toList();assertTrue(matches.stream().anyMatch(t->java.util.Set.of("eq_ref","ref","range","const").contains(t.path("access_type").asText())&&t.path("used_key_parts").size()>=parts&&t.path("rows_examined_per_scan").asLong()<100),plan);System.out.println("stage39 index="+key+" table="+table+" parts="+matches.getFirst().path("used_key_parts")+" rows="+matches.getFirst().path("rows_examined_per_scan"));}
    private static String otherRound(String key,String status){return "INSERT INTO quant_strategy_hedge_round(id,hedge_round_key,strategy_id,instance_id,credential_id,symbol,entry_kline_open_time,status,entry_equity_snapshot,long_leg_status,short_leg_status,long_order_id,short_order_id,long_position_id,short_position_id,created_at,updated_at) VALUES(881234569021,'"+key+"',881234569011,881234569014,881234569001,'RIVERUSDT','2026-12-24 10:01:00','"+status+"',1000,'CLOSED','CLOSED',42,43,881234569051,881234569050,UTC_TIMESTAMP(),UTC_TIMESTAMP())";}
    private static String state(String status,int qty,String pending){return "INSERT INTO quant_strategy_position_state(id,instance_id,leg_key,position_id,position_cycle_key,status,direction,position_qty,pending_action,updated_at) VALUES(881234569060,881234569014,'SHORT',881234569050,'new-cycle','"+status+"','SHORT',"+qty+","+pending+",UTC_TIMESTAMP())";}
}
