package org.dromara.quant.execution;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
@EnabledIfEnvironmentVariable(named="QUANT_TESTNET_CLOSE_TICKET_MYSQL_URL",matches="jdbc:mysql://127[.]0[.]0[.]1:13407/quant_close_ticket_isolated.*")
class TestnetRecoveredCloseTicketMySqlIntegrationTest {
    private DataSource data; private SqlSessionFactory factory; private boolean verified;
    private static final LocalDateTime CREATED=LocalDateTime.parse("2026-12-26T09:39:16.967");
    private static final LocalDateTime UPDATED=CREATED.plusNanos(1_000_000);
    private void execute(String sql) throws Exception {try(var c=data.getConnection(); var st=c.createStatement()){st.executeUpdate(sql);}}
    @BeforeEach void fixture() throws Exception {
        data=new UnpooledDataSource("com.mysql.cj.jdbc.Driver",System.getenv("QUANT_TESTNET_CLOSE_TICKET_MYSQL_URL"),"root","");
        try(var c=data.getConnection();var st=c.createStatement();var v=st.executeQuery("SELECT @@port,DATABASE(),@@datadir")) {
            assertTrue(v.next()); assertEquals(13407,v.getInt(1)); assertEquals("quant_close_ticket_isolated",v.getString(2));
            assertTrue(v.getString(3).contains("aiquant-testnet-close-ticket-recovery-20261226"));
        }
        verified=true; clear();
        execute("INSERT INTO quant_credential(id,user_id,account_name,run_mode,credential_runtime_version,del_flag) VALUES(881234568001,1,'close-fixture','TESTNET',4,0),(881234568002,1,'other-close','TESTNET',4,0)");
        execute("INSERT INTO quant_order_dispatch_ticket(id,credential_id,symbol,idempotency_key,operation_type,client_order_id,strategy_instance_id,lease_epoch,dispatch_status) VALUES(881234568020,881234568001,'FRAXUSDT','dh-exit:ExactKey','CLOSE','ExactClient',72,1,'UNKNOWN')");
        execute("INSERT INTO quant_execution_record(id,credential_id,strategy_id,strategy_instance_id,position_id,position_cycle_key,target_quantity,operation_type,symbol,idempotency_key,client_order_id,exchange_order_id,execution_status,exchange_order_status,created_at,updated_at) VALUES(881234568010,881234568001,71,72,881234568050,'Cycle-Exact',4969,'CLOSE','FRAXUSDT','dh-exit:ExactKey','ExactClient',280285434,'RECOVERED','FILLED',UTC_TIMESTAMP(),UTC_TIMESTAMP())");
        execute("INSERT INTO quant_position(id,credential_id,symbol,position_side,quantity,entry_price,mark_price,unrealized_pnl,updated_at) VALUES(881234568050,881234568001,'FRAXUSDT','SHORT',0,0.3800,0.3823,0,UTC_TIMESTAMP())");
        execute("INSERT INTO quant_strategy_pre_dispatch_intent(credential_id,symbol,idempotency_key,client_order_id,strategy_id,strategy_instance_id,operation_type,position_side,exchange_side,lease_epoch,position_cycle_key) VALUES(881234568001,'FRAXUSDT','dh-exit:ExactKey','ExactClient',71,72,'CLOSE','SHORT','BUY',2,'Cycle-Exact')");
        execute("INSERT INTO quant_strategy_order_intent(credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,position_side,fill_role,exchange_side,client_order_id,position_cycle_key) VALUES(881234568001,'FRAXUSDT',280285434,71,72,'SHORT','CLOSE','BUY','ExactClient','Cycle-Exact')");
        execute("INSERT INTO quant_order(id,credential_id,strategy_id,strategy_instance_id,symbol,exchange_order_id,client_order_id,side,order_type,status,position_side,average_price,original_quantity,executed_quantity,reduce_only,close_position,idempotency_key,exchange_created_at,created_at,updated_at) VALUES(881234568030,881234568001,71,72,'FRAXUSDT',280285434,'ExactClient','BUY','MARKET','FILLED','SHORT',0.3823,4969,4969,'1','0','EXCHANGE_ORDER:FRAXUSDT:280285434','2026-12-26 09:39:16.967',UTC_TIMESTAMP(),UTC_TIMESTAMP())");
        for(int i=0;i<2;i++) {
            long trade=62914558+i; int qty=i==0?2000:2969; long row=881234568060L+i; String at=i==0?"2026-12-26 09:39:16.967":"2026-12-26 09:39:16.968";
            execute("INSERT INTO quant_strategy_fill_journal(id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,quantity,price,trade_time,attribution_status,created_at,updated_at) VALUES("+row+",881234568001,'FRAXUSDT',"+trade+",280285434,'BUY','SHORT',"+qty+",0.3823,'"+at+"','ATTRIBUTED',UTC_TIMESTAMP(),UTC_TIMESTAMP())");
            execute("INSERT INTO quant_strategy_fill_allocation(credential_id,symbol,exchange_trade_id,exchange_order_id,strategy_id,strategy_instance_id,side,position_side,fill_role,position_cycle_key,allocated_qty,allocated_price,allocated_fee,allocated_fee_asset,realized_pnl,trade_time) VALUES(881234568001,'FRAXUSDT',"+trade+",280285434,71,72,'BUY','SHORT','CLOSE','Cycle-Exact',"+qty+",0.3823,0,'USDT',0,'2026-12-26 09:39:17')");
            execute("INSERT INTO quant_trade(id,credential_id,strategy_id,strategy_instance_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,quantity,price,trade_time) VALUES("+(row+10)+",881234568001,71,72,'FRAXUSDT',"+trade+",280285434,'BUY','SHORT',"+qty+",0.3823,'2026-12-26 09:39:17')");
        }
        var config=new org.apache.ibatis.session.Configuration(new Environment("close-ticket-isolated",new JdbcTransactionFactory(),data));config.setMapUnderscoreToCamelCase(true);
        try(var xml=getClass().getClassLoader().getResourceAsStream("mapper/quant/QuantExecutionRecordMapper.xml")){new XMLMapperBuilder(xml,config,"mapper/quant/QuantExecutionRecordMapper.xml",config.getSqlFragments()).parse();}
        factory=new SqlSessionFactoryBuilder().build(config);
    }
    @AfterEach void clear() throws Exception {
        if(!verified || data==null)return;
        for(String table:new String[]{"quant_live_dispatch_guard","quant_strategy_fill_allocation","quant_strategy_fill_journal","quant_trade","quant_strategy_order_intent","quant_strategy_pre_dispatch_intent","quant_order","quant_position","quant_execution_record","quant_order_dispatch_ticket"}) execute("DELETE FROM "+table+" WHERE credential_id IN (881234568001,881234568002)");
        execute("DELETE FROM quant_credential WHERE id IN (881234568001,881234568002)");
    }
    private QuantExecutionRecord candidate(){try(var s=factory.openSession(true)){var found=s.getMapper(QuantExecutionRecordMapper.class).strandedRecoveredTestnetCloseTickets();assertEquals(1,found.size());return found.getFirst();}}
    private int countCandidates(){try(var s=factory.openSession(true)){return s.getMapper(QuantExecutionRecordMapper.class).strandedRecoveredTestnetCloseTickets().size();}}
    private int recover(QuantExecutionRecord e){return recover(e,CREATED,UPDATED);}
    private int recover(QuantExecutionRecord e,LocalDateTime start,LocalDateTime end){try(var s=factory.openSession(true)){return s.getMapper(QuantExecutionRecordMapper.class).recoverUnknownTestnetCloseTicket(e,4L,"BUY","SHORT",new BigDecimal("4969"),new BigDecimal("0.3823"),start,end);}}
    private String value(String sql)throws Exception{try(var c=data.getConnection();var s=c.createStatement();var r=s.executeQuery(sql)){assertTrue(r.next());return r.getString(1);}}
    @Test void twoConsumersOneTicketCurrentPositionReuseNeverTouchesUnrelatedGuard() throws Exception {
        var e=candidate(); assertEquals(881234568050L,e.getPositionId()); assertEquals("Cycle-Exact",e.getPositionCycleKey());
        execute("UPDATE quant_position SET quantity=-999,entry_price=0.4000 WHERE id=881234568050");
        execute("INSERT INTO quant_live_dispatch_guard(credential_id,symbol,active_dispatch_key) VALUES(881234568001,'FRAXUSDT','unrelated')");
        try(var pool=Executors.newFixedThreadPool(2)) {var start=new CountDownLatch(1);var a=pool.submit(()->{start.await();return recover(e);});var b=pool.submit(()->{start.await();return recover(e);});start.countDown();assertEquals(1,a.get()+b.get());}
        assertEquals(0,countCandidates()); assertEquals("RECOVERED:280285434",value("SELECT CONCAT(dispatch_status,':',exchange_order_id) FROM quant_order_dispatch_ticket WHERE id=881234568020"));
        assertEquals("unrelated",value("SELECT active_dispatch_key FROM quant_live_dispatch_guard WHERE credential_id=881234568001"));
        assertEquals("-999.00000000",value("SELECT quantity FROM quant_position WHERE id=881234568050"));
        assertEquals("2",value("SELECT COUNT(*) FROM quant_strategy_fill_allocation WHERE credential_id=881234568001"));
    }
    @Test void longSellCloseUsesSameExactLedgerAndCannotUseShortBuyProof() throws Exception {
        execute("UPDATE quant_position SET position_side='LONG' WHERE id=881234568050");
        execute("UPDATE quant_strategy_pre_dispatch_intent SET position_side='LONG',exchange_side='SELL' WHERE credential_id=881234568001");
        execute("UPDATE quant_strategy_order_intent SET position_side='LONG',exchange_side='SELL' WHERE credential_id=881234568001");
        for(String table:new String[]{"quant_order","quant_strategy_fill_allocation","quant_strategy_fill_journal","quant_trade"})
            execute("UPDATE "+table+" SET position_side='LONG',side='SELL' WHERE credential_id=881234568001");
        var e=candidate(); assertEquals(0,recover(e));
        try(var s=factory.openSession(true)){assertEquals(1,s.getMapper(QuantExecutionRecordMapper.class).recoverUnknownTestnetCloseTicket(e,4L,"SELL","LONG",new BigDecimal("4969"),new BigDecimal("0.3823"),CREATED,UPDATED));}
        assertEquals(0,countCandidates());
    }
    @Test void freshOrderWindowBoundary() throws Exception {
        var e=candidate(); assertEquals(0,recover(e,CREATED,CREATED)); assertEquals(0,recover(e,CREATED,CREATED.minusNanos(1_000_000)));
        assertEquals(0,recover(e,CREATED,CREATED.plusNanos(60_001_000_000L))); assertEquals(0,recover(e,CREATED.minusNanos(1_000_000),UPDATED));
        assertEquals(1,recover(e,CREATED,CREATED.plusSeconds(60)));
    }
    @ParameterizedTest
    @ValueSource(strings={"live","deleted","version","zero-version","dispatching","acknowledged","other-account","different-symbol","client-case","key-case","intent-cycle","wrong-position","wrong-position-side","wrong-order","partial","quantity","average","ledger-missing","non-reduce","close-position","no-order-time","same-guard","intent-missing","wrong-strategy","allocation-less","allocation-more","allocation-cycle","allocation-side","allocation-extra","journal-missing","journal-conflict","journal-price","journal-time-before","journal-time-after","journal-null-time","journal-time-after-fresh","trade-missing","trade-price","trade-ownership","extra-journal-in-window","extra-pending-outside-window","extra-conflict-null-time"})
    void staleCandidateMustBeRevalidatedAtomically(String change)throws Exception {
        var e=candidate(); String sql=switch(change){
            case "live" -> "UPDATE quant_credential SET run_mode='LIVE' WHERE id=881234568001";
            case "deleted" -> "UPDATE quant_credential SET del_flag=1 WHERE id=881234568001";
            case "version" -> "UPDATE quant_credential SET credential_runtime_version=5 WHERE id=881234568001";
            case "zero-version" -> "UPDATE quant_credential SET credential_runtime_version=0 WHERE id=881234568001";
            case "dispatching" -> "UPDATE quant_order_dispatch_ticket SET dispatch_status='DISPATCHING' WHERE id=881234568020";
            case "acknowledged" -> "UPDATE quant_order_dispatch_ticket SET dispatch_status='ACKED' WHERE id=881234568020";
            case "other-account" -> "UPDATE quant_order SET credential_id=881234568002 WHERE id=881234568030";
            case "different-symbol" -> "UPDATE quant_order SET symbol='ETHUSDT' WHERE id=881234568030";
            case "client-case" -> "UPDATE quant_strategy_pre_dispatch_intent SET client_order_id='exactclient' WHERE credential_id=881234568001";
            case "key-case" -> "UPDATE quant_strategy_pre_dispatch_intent SET idempotency_key='dh-exit:exactkey' WHERE credential_id=881234568001";
            case "intent-cycle" -> "UPDATE quant_strategy_order_intent SET position_cycle_key='cycle-exact' WHERE credential_id=881234568001";
            case "wrong-position" -> "UPDATE quant_execution_record SET position_id=881234568051 WHERE id=881234568010";
            case "wrong-position-side" -> "UPDATE quant_position SET position_side='LONG' WHERE id=881234568050";
            case "wrong-order" -> "UPDATE quant_execution_record SET exchange_order_id=280285435 WHERE id=881234568010";
            case "partial" -> "UPDATE quant_order SET status='PARTIALLY_FILLED' WHERE id=881234568030";
            case "quantity" -> "UPDATE quant_order SET executed_quantity=4968 WHERE id=881234568030";
            case "average" -> "UPDATE quant_order SET average_price=0.3824 WHERE id=881234568030";
            case "ledger-missing" -> "DELETE FROM quant_order WHERE id=881234568030";
            case "non-reduce" -> "UPDATE quant_order SET reduce_only='0' WHERE id=881234568030";
            case "close-position" -> "UPDATE quant_order SET close_position='1' WHERE id=881234568030";
            case "no-order-time" -> "UPDATE quant_order SET exchange_created_at=NULL WHERE id=881234568030";
            case "same-guard" -> "INSERT INTO quant_live_dispatch_guard(credential_id,symbol,active_dispatch_key) VALUES(881234568001,'FRAXUSDT','dh-exit:ExactKey')";
            case "intent-missing" -> "DELETE FROM quant_strategy_order_intent WHERE credential_id=881234568001";
            case "wrong-strategy" -> "UPDATE quant_order SET strategy_id=999 WHERE id=881234568030";
            case "allocation-less" -> "DELETE FROM quant_strategy_fill_allocation WHERE credential_id=881234568001 AND exchange_trade_id=62914558";
            case "allocation-more" -> "UPDATE quant_strategy_fill_allocation SET allocated_qty=2001 WHERE credential_id=881234568001 AND exchange_trade_id=62914558";
            case "allocation-cycle" -> "UPDATE quant_strategy_fill_allocation SET position_cycle_key='other' WHERE credential_id=881234568001 AND exchange_trade_id=62914558";
            case "allocation-side" -> "UPDATE quant_strategy_fill_allocation SET side='SELL' WHERE credential_id=881234568001 AND exchange_trade_id=62914558";
            case "allocation-extra" -> "INSERT INTO quant_strategy_fill_allocation(credential_id,symbol,exchange_trade_id,exchange_order_id,strategy_id,strategy_instance_id,side,position_side,fill_role,position_cycle_key,allocated_qty,allocated_price,allocated_fee,allocated_fee_asset,realized_pnl,trade_time) VALUES(881234568001,'FRAXUSDT',62914560,280285434,71,72,'BUY','SHORT','CLOSE','Cycle-Exact',1,0.3823,0,'USDT',0,UTC_TIMESTAMP())";
            case "journal-missing" -> "DELETE FROM quant_strategy_fill_journal WHERE id=881234568060";
            case "journal-conflict" -> "UPDATE quant_strategy_fill_journal SET attribution_status='CONFLICT' WHERE id=881234568060";
            case "journal-price" -> "UPDATE quant_strategy_fill_journal SET price=0.3824 WHERE id=881234568060";
            case "journal-time-before" -> "UPDATE quant_strategy_fill_journal SET trade_time='2026-12-26 09:39:16.966' WHERE id=881234568060";
            case "journal-time-after" -> "UPDATE quant_strategy_fill_journal SET trade_time='2026-12-26 09:40:16.968' WHERE id=881234568060";
            case "journal-null-time" -> "UPDATE quant_strategy_fill_journal SET trade_time=NULL WHERE id=881234568060";
            case "journal-time-after-fresh" -> "UPDATE quant_strategy_fill_journal SET trade_time='2026-12-26 09:39:16.969' WHERE id=881234568060";
            case "trade-missing" -> "DELETE FROM quant_trade WHERE id=881234568070";
            case "trade-price" -> "UPDATE quant_trade SET price=0.3824 WHERE id=881234568070";
            case "trade-ownership" -> "UPDATE quant_trade SET strategy_instance_id=999 WHERE id=881234568070";
            case "extra-journal-in-window" -> extraJournal("ATTRIBUTED","'2026-12-26 09:39:16.968'");
            case "extra-pending-outside-window" -> extraJournal("PENDING_FACTS","'2025-01-01 00:00:00.000'");
            case "extra-conflict-null-time" -> extraJournal("CONFLICT","NULL");
            default -> throw new AssertionError(change);
        };execute(sql);assertEquals(0,recover(e));
        if(!java.util.Set.of("version","average","journal-time-after-fresh","extra-journal-in-window","extra-pending-outside-window","extra-conflict-null-time").contains(change))assertEquals(0,countCandidates());
        assertNotEquals("RECOVERED",value("SELECT dispatch_status FROM quant_order_dispatch_ticket WHERE id=881234568020"));
    }
    private static String extraJournal(String status,String time){return "INSERT INTO quant_strategy_fill_journal(id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,quantity,price,trade_time,attribution_status,created_at,updated_at) VALUES(881234568062,881234568001,'FRAXUSDT',62914560,280285434,'BUY','SHORT',1,0.3823,"+time+",'"+status+"',UTC_TIMESTAMP(),UTC_TIMESTAMP())";}
    @Test void candidateAndCasPlansUseExistingScopedIndexes() throws Exception {
        try(var c=data.getConnection();var st=c.prepareStatement("INSERT INTO quant_order_dispatch_ticket(credential_id,symbol,idempotency_key,operation_type,client_order_id,strategy_instance_id,lease_epoch,dispatch_status) VALUES(881234568002,'FRAXUSDT',?,'CLOSE',?,72,1,'ACKED')")) {
            for(int i=0;i<1000;i++){st.setString(1,"historical-key-"+i);st.setString(2,"historical-client-"+i);st.addBatch();}st.executeBatch();
        }
        try(var c=data.getConnection();var st=c.prepareStatement("INSERT INTO quant_strategy_fill_journal(id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,quantity,price,trade_time,attribution_status,created_at,updated_at) VALUES(?,881234568001,'FRAXUSDT',?,?, 'BUY','SHORT',1,0.38,'2025-01-01 00:00:00','ATTRIBUTED',UTC_TIMESTAMP(),UTC_TIMESTAMP())")) {
            for(int i=0;i<1000;i++){st.setLong(1,881234569000L+i);st.setLong(2,70000000L+i);st.setLong(3,300000000L+i);st.addBatch();}st.executeBatch();
        }
        try(var c=data.getConnection();var st=c.prepareStatement("INSERT INTO quant_trade(id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,quantity,price,trade_time) VALUES(?,881234568001,'FRAXUSDT',?,?, 'BUY','SHORT',1,0.38,'2025-01-01 00:00:00')")) {
            for(int i=0;i<1000;i++){st.setLong(1,881234570000L+i);st.setLong(2,70000000L+i);st.setLong(3,300000000L+i);st.addBatch();}st.executeBatch();
        }
        var e=candidate(); var config=factory.getConfiguration(); var mapper=QuantExecutionRecordMapper.class.getName();
        var select=config.getMappedStatement(mapper+".strandedRecoveredTestnetCloseTickets");var selectSql=select.getBoundSql(null);
        try(var c=data.getConnection();var st=c.createStatement();var rows=st.executeQuery("EXPLAIN FORMAT=JSON "+selectSql.getSql())){
            assertTrue(rows.next());var plan=rows.getString(1);var json=new com.fasterxml.jackson.databind.ObjectMapper().readTree(plan);
            assertTrue(planTables(json).stream().anyMatch(t->"t".equals(t.path("table_name").asText()) && "ix_live_ticket_unresolved".equals(t.path("key").asText()) && t.path("rows_examined_per_scan").asLong()<100),plan);
            assertPlanIndex(json,plan,"ix_strategy_fill_order",3); assertPlanIndex(json,plan,"uk_strategy_fill_journal_trade",3); assertPlanIndex(json,plan,"uk_quant_trade",3);
        }
        var update=config.getMappedStatement(mapper+".recoverUnknownTestnetCloseTicket"); var params=Map.of("record",e,"runtimeVersion",4L,"side","BUY","positionSide","SHORT","quantity",new BigDecimal("4969"),"averagePrice",new BigDecimal("0.3823"),"exchangeCreatedAt",CREATED,"exchangeUpdatedAt",UPDATED); var sql=update.getBoundSql(params);
        try(var c=data.getConnection();var ps=c.prepareStatement("EXPLAIN FORMAT=JSON "+sql.getSql())){
            new org.apache.ibatis.scripting.defaults.DefaultParameterHandler(update,params,sql).setParameters(ps);
            try(var rows=ps.executeQuery()){assertTrue(rows.next());String plan=rows.getString(1);
                var json=new com.fasterxml.jackson.databind.ObjectMapper().readTree(plan);
                assertPlanIndex(json,plan,"idx_strategy_fill_journal_time",3);
                assertPlanIndex(json,plan,"idx_strategy_fill_journal_pending",2);
            }
        }
        assertEquals(1,recover(e));
    }
    private static java.util.List<com.fasterxml.jackson.databind.JsonNode> planTables(com.fasterxml.jackson.databind.JsonNode node) {
        var result=new java.util.ArrayList<com.fasterxml.jackson.databind.JsonNode>();
        if(node.has("table_name"))result.add(node);
        node.forEach(child->result.addAll(planTables(child)));
        return result;
    }
    private static void assertPlanIndex(com.fasterxml.jackson.databind.JsonNode json,String plan,String key,int minParts) {
        var matches=planTables(json).stream().filter(t->key.equals(t.path("key").asText())).toList();
        assertTrue(matches.stream().anyMatch(t->java.util.Set.of("eq_ref","ref","range").contains(t.path("access_type").asText())
            && t.path("used_key_parts").size()>=minParts && t.path("rows_examined_per_scan").asLong()<100),plan);
        System.out.println("stage37 index="+key+" access="+matches.getFirst().path("access_type")+" parts="+matches.getFirst().path("used_key_parts")+" rows="+matches.getFirst().path("rows_examined_per_scan"));
    }
}
