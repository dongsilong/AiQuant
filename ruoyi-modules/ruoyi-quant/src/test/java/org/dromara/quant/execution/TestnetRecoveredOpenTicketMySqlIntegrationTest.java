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
import java.sql.Connection;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
@EnabledIfEnvironmentVariable(named="QUANT_TESTNET_TICKET_MYSQL_URL",matches="jdbc:mysql://127[.]0[.]0[.]1:13407/quant_ticket_isolated.*")
class TestnetRecoveredOpenTicketMySqlIntegrationTest {
    private DataSource data;
    private SqlSessionFactory factory;
    private boolean verified;
    private static final long ACCOUNT=881234567001L;
    private static final String CLIENT="DHLExactClient";
    private static final String KEY="open-ExactKey";
    private void execute(String sql) throws Exception {try(var c=data.getConnection(); var st=c.createStatement()){st.executeUpdate(sql);}}
    @BeforeEach
    void createFixture() throws Exception {
        data=new UnpooledDataSource("com.mysql.cj.jdbc.Driver",System.getenv("QUANT_TESTNET_TICKET_MYSQL_URL"),"root","");
        try(var c=data.getConnection();var st=c.createStatement();var v=st.executeQuery("SELECT @@port,DATABASE(),@@datadir")) {
            assertTrue(v.next()); assertEquals(13407,v.getInt(1)); assertEquals("quant_ticket_isolated",v.getString(2));
            assertTrue(v.getString(3).contains("aiquant-testnet-open-ticket-recovery-20261226"));
        }
        verified=true;
        clear();
        execute("INSERT INTO quant_credential(id,user_id,account_name,run_mode,credential_runtime_version,del_flag) VALUES(881234567001,1,'ticket-fixture','TESTNET',4,0),(881234567002,1,'other-fixture','TESTNET',4,0)");
        execute("INSERT INTO quant_order_dispatch_ticket(id,credential_id,symbol,idempotency_key,operation_type,client_order_id,strategy_instance_id,lease_epoch,dispatch_status) VALUES(881234567020,881234567001,'FRAXUSDT','open-ExactKey','OPEN','DHLExactClient',72,1,'UNKNOWN')");
        execute("INSERT INTO quant_execution_record(id,credential_id,strategy_id,strategy_instance_id,target_quantity,operation_type,symbol,idempotency_key,client_order_id,exchange_order_id,execution_status,exchange_order_status,created_at,updated_at) VALUES(881234567010,881234567001,71,72,5105,'OPEN','FRAXUSDT','open-ExactKey','DHLExactClient',280263995,'RECOVERED','FILLED',UTC_TIMESTAMP(),UTC_TIMESTAMP())");
        execute("INSERT INTO quant_strategy_pre_dispatch_intent(credential_id,symbol,idempotency_key,client_order_id,strategy_id,strategy_instance_id,operation_type,position_side,exchange_side,lease_epoch,position_cycle_key) VALUES(881234567001,'FRAXUSDT','open-ExactKey','DHLExactClient',71,72,'OPEN','LONG','BUY',2,'Cycle-Exact')");
        execute("INSERT INTO quant_strategy_order_intent(credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,position_side,fill_role,exchange_side,client_order_id,position_cycle_key) VALUES(881234567001,'FRAXUSDT',280263995,71,72,'LONG','OPEN','BUY','DHLExactClient','Cycle-Exact')");
        execute("INSERT INTO quant_order(id,credential_id,strategy_id,strategy_instance_id,symbol,exchange_order_id,client_order_id,side,order_type,status,position_side,average_price,original_quantity,executed_quantity,idempotency_key,created_at,updated_at) VALUES(881234567030,881234567001,71,72,'FRAXUSDT',280263995,'DHLExactClient','BUY','MARKET','FILLED','LONG',0.3721,5105,5105,'EXCHANGE_ORDER:FRAXUSDT:280263995',UTC_TIMESTAMP(),UTC_TIMESTAMP())");
        var config=new org.apache.ibatis.session.Configuration(new Environment("ticket-isolated",new JdbcTransactionFactory(),data));
        config.setMapUnderscoreToCamelCase(true);
        try(var xml=getClass().getClassLoader().getResourceAsStream("mapper/quant/QuantExecutionRecordMapper.xml")) {new XMLMapperBuilder(xml,config,"mapper/quant/QuantExecutionRecordMapper.xml",config.getSqlFragments()).parse();}
        factory=new SqlSessionFactoryBuilder().build(config);
    }
    @AfterEach void clear() throws Exception {
        if(data==null || !verified)return;
        for(String table:new String[]{"quant_live_dispatch_guard","quant_strategy_order_intent","quant_strategy_pre_dispatch_intent","quant_order","quant_execution_record","quant_order_dispatch_ticket"})
            execute("DELETE FROM "+table+" WHERE credential_id IN (881234567001,881234567002)");
        execute("DELETE FROM quant_credential WHERE id IN (881234567001,881234567002)");
    }
    private QuantExecutionRecord candidate() {try(var s=factory.openSession(true)){var found=s.getMapper(QuantExecutionRecordMapper.class).strandedRecoveredTestnetOpenTickets(); assertEquals(1,found.size()); return found.getFirst();}}
    private int countCandidates() {try(var s=factory.openSession(true)){return s.getMapper(QuantExecutionRecordMapper.class).strandedRecoveredTestnetOpenTickets().size();}}
    private int recover(QuantExecutionRecord e) {try(var s=factory.openSession(true)){return s.getMapper(QuantExecutionRecordMapper.class).recoverUnknownTestnetOpenTicket(e,4L,"BUY","LONG","MARKET",new BigDecimal("5105"),new BigDecimal("0.3721"));}}
    private String value(String sql) throws Exception {try(var c=data.getConnection(); var st=c.createStatement(); var rows=st.executeQuery(sql)){assertTrue(rows.next());return rows.getString(1);}}
    @Test void twoConsumersOnlyUpdateTicketOnceAndNeverTouchGuard() throws Exception {
        var e=candidate(); assertEquals("Cycle-Exact",e.getPositionCycleKey());
        execute("INSERT INTO quant_live_dispatch_guard(credential_id,symbol,active_dispatch_key) VALUES(881234567001,'FRAXUSDT','unrelated')");
        try(var pool=Executors.newFixedThreadPool(2)){
            var start=new CountDownLatch(1); var a=pool.submit(()->{start.await();return recover(e);}); var b=pool.submit(()->{start.await();return recover(e);}); start.countDown(); assertEquals(1,a.get()+b.get());
        }
        assertEquals(0,countCandidates());
        assertEquals("RECOVERED:280263995",value("SELECT CONCAT(dispatch_status,':',exchange_order_id) FROM quant_order_dispatch_ticket WHERE id=881234567020"));
        assertEquals("unrelated",value("SELECT active_dispatch_key FROM quant_live_dispatch_guard WHERE credential_id=881234567001"));
        assertEquals("RECOVERED:FILLED",value("SELECT CONCAT(execution_status,':',exchange_order_status) FROM quant_execution_record WHERE id=881234567010"));
    }
    @ParameterizedTest
    @ValueSource(strings={"live","deleted","version","zero-version","dispatching","acknowledged","other-account","different-symbol","client-case","key-case","intent-cycle","both-cycles-changed","wrong-side","wrong-order","partial","quantity","average","ledger-missing","same-guard","intent-missing","wrong-strategy"})
    void staleCandidateMustBeRevalidatedAtomically(String change) throws Exception {
        var e=candidate();
        String sql=switch(change){
            case "live" -> "UPDATE quant_credential SET run_mode='LIVE' WHERE id=881234567001";
            case "deleted" -> "UPDATE quant_credential SET del_flag=1 WHERE id=881234567001";
            case "version" -> "UPDATE quant_credential SET credential_runtime_version=5 WHERE id=881234567001";
            case "zero-version" -> "UPDATE quant_credential SET credential_runtime_version=0 WHERE id=881234567001";
            case "dispatching" -> "UPDATE quant_order_dispatch_ticket SET dispatch_status='DISPATCHING' WHERE id=881234567020";
            case "acknowledged" -> "UPDATE quant_order_dispatch_ticket SET dispatch_status='ACKED' WHERE id=881234567020";
            case "other-account" -> "UPDATE quant_order SET credential_id=881234567002 WHERE id=881234567030";
            case "different-symbol" -> "UPDATE quant_order SET symbol='ETHUSDT' WHERE id=881234567030";
            case "client-case" -> "UPDATE quant_strategy_pre_dispatch_intent SET client_order_id='dhlexactclient' WHERE credential_id=881234567001";
            case "key-case" -> "UPDATE quant_strategy_pre_dispatch_intent SET idempotency_key='open-exactkey' WHERE credential_id=881234567001";
            case "intent-cycle" -> "UPDATE quant_strategy_order_intent SET position_cycle_key='cycle-exact' WHERE credential_id=881234567001";
            case "both-cycles-changed" -> "UPDATE quant_strategy_order_intent i JOIN quant_strategy_pre_dispatch_intent p ON p.credential_id=i.credential_id SET i.position_cycle_key='new-cycle',p.position_cycle_key='new-cycle' WHERE i.credential_id=881234567001";
            case "wrong-side" -> "UPDATE quant_order SET position_side='SHORT' WHERE id=881234567030";
            case "wrong-order" -> "UPDATE quant_execution_record SET exchange_order_id=280263996 WHERE id=881234567010";
            case "partial" -> "UPDATE quant_order SET status='PARTIALLY_FILLED' WHERE id=881234567030";
            case "quantity" -> "UPDATE quant_order SET executed_quantity=5104 WHERE id=881234567030";
            case "average" -> "UPDATE quant_order SET average_price=0.3722 WHERE id=881234567030";
            case "ledger-missing" -> "DELETE FROM quant_order WHERE id=881234567030";
            case "same-guard" -> "INSERT INTO quant_live_dispatch_guard(credential_id,symbol,active_dispatch_key) VALUES(881234567001,'FRAXUSDT','open-ExactKey')";
            case "intent-missing" -> "DELETE FROM quant_strategy_order_intent WHERE credential_id=881234567001";
            case "wrong-strategy" -> "UPDATE quant_order SET strategy_id=999 WHERE id=881234567030";
            default -> throw new AssertionError(change);
        };
        execute(sql);
        assertEquals(0,recover(e));
        if(!java.util.Set.of("version","both-cycles-changed","average").contains(change))assertEquals(0,countCandidates());
        assertNotEquals("RECOVERED",value("SELECT dispatch_status FROM quant_order_dispatch_ticket WHERE id=881234567020"));
    }
    @Test void candidateUsesUnresolvedIndexWithoutScanningHealthyHistory() throws Exception {
        // Hundreds of old ACKED tickets do not have any matching execution, and must not be visited by the unresolved scan.
        try(var c=data.getConnection();var st=c.prepareStatement("INSERT INTO quant_order_dispatch_ticket(credential_id,symbol,idempotency_key,operation_type,client_order_id,strategy_instance_id,lease_epoch,dispatch_status) VALUES(881234567002,'FRAXUSDT',?,'OPEN',?,72,1,'ACKED')")) {
            for(int i=0;i<1000;i++){st.setString(1,"historical-key-"+i);st.setString(2,"historical-client-"+i);st.addBatch();}
            st.executeBatch();
        }
        assertEquals(1,countCandidates());
        var bound=factory.getConfiguration().getMappedStatement(QuantExecutionRecordMapper.class.getName()+".strandedRecoveredTestnetOpenTickets").getBoundSql(null);
        try(var c=data.getConnection();var st=c.createStatement();var rows=st.executeQuery("EXPLAIN FORMAT=JSON "+bound.getSql())){
            assertTrue(rows.next()); String plan=rows.getString(1);
            var json=new com.fasterxml.jackson.databind.ObjectMapper().readTree(plan);
            for(var table:json.findValues("table")){
                if(!"t".equals(table.path("table_name").asText()))continue;
                assertEquals("ix_live_ticket_unresolved",table.path("key").asText(),plan);
                assertTrue(java.util.Set.of("ref","range").contains(table.path("access_type").asText()),plan);
                assertEquals("dispatch_status",table.path("used_key_parts").get(0).asText(),plan);
                assertTrue(table.path("rows_examined_per_scan").asLong()>0 && table.path("rows_examined_per_scan").asLong()<100,plan);
                return;
            }
            fail("No unresolved ticket access plan: "+plan);
        }
    }
}
