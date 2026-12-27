package org.dromara.quant.strategy.dualhedge.hedge.mapper;

import java.io.InputStream;
import java.sql.*;
import java.util.*;
import java.util.regex.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Element;
import static org.junit.jupiter.api.Assertions.*;

/** Runs the exact (plain CDATA) production MySQL mapper update against a fresh H2 in-memory fixture. */
class DualHedgeTerminalProtectionScopeTest {
    Connection db;
    String mapped;
    static final String XML="mapper/quant/strategy/dualhedge/QuantStrategyHedgeRoundMapper.xml";
    @BeforeEach void fixture() throws Exception {
        db=DriverManager.getConnection("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        var f=DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd",false);
        f.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD,"");
        try(InputStream in=getClass().getClassLoader().getResourceAsStream(XML)) {
            var nodes=f.newDocumentBuilder().parse(Objects.requireNonNull(in)).getElementsByTagName("update");
            for(int i=0;i<nodes.getLength();i++){var e=(Element)nodes.item(i);
                if("finishVerifiedTerminal".equals(e.getAttribute("id"))) mapped=e.getTextContent().trim();}
        }
        assertNotNull(mapped);
        sql("CREATE TABLE quant_strategy_hedge_round(id BIGINT,version INT,status VARCHAR,long_leg_status VARCHAR,short_leg_status VARCHAR,updated_at TIMESTAMP)");
        sql("CREATE TABLE quant_strategy_position_state(instance_id BIGINT,leg_key VARCHAR,direction VARCHAR,status VARCHAR,position_qty DECIMAL,position_id BIGINT,position_cycle_key VARCHAR,pending_action VARCHAR,pending_idempotency_key VARCHAR,pending_client_order_id VARCHAR,pending_order_id BIGINT,recovery_required INT,unsafe_recovery INT,other_recovery_required INT,other_unsafe_recovery INT,protection_recovery_required INT,protection_unsafe_recovery INT)");
        sql("CREATE TABLE quant_execution_record(strategy_instance_id BIGINT,execution_status VARCHAR,exchange_order_status VARCHAR)");
        sql("CREATE TABLE quant_protection_order(id BIGINT,credential_id BIGINT,symbol VARCHAR,strategy_id BIGINT,strategy_instance_id BIGINT,position_cycle_key VARCHAR,position_id BIGINT,status VARCHAR,position_side VARCHAR,executed_quantity DECIMAL(20,4),exchange_order_id BIGINT,client_order_id VARCHAR,trigger_time_epoch_ms BIGINT)");
        sql("CREATE TABLE quant_order(id BIGINT,credential_id BIGINT,symbol VARCHAR,strategy_id BIGINT,strategy_instance_id BIGINT,exchange_order_id BIGINT,client_order_id VARCHAR,idempotency_key VARCHAR,side VARCHAR,position_side VARCHAR,original_quantity DECIMAL(20,4),executed_quantity DECIMAL(20,4),status VARCHAR)");
        sql("CREATE TABLE quant_trade(credential_id BIGINT,symbol VARCHAR,exchange_order_id BIGINT,exchange_trade_id BIGINT,quantity DECIMAL(20,4),price DECIMAL(20,4),side VARCHAR,position_side VARCHAR,strategy_id BIGINT,strategy_instance_id BIGINT)");
        sql("CREATE TABLE quant_strategy_fill_allocation(credential_id BIGINT,symbol VARCHAR,strategy_id BIGINT,strategy_instance_id BIGINT,exchange_order_id BIGINT,fill_role VARCHAR,position_side VARCHAR,position_cycle_key VARCHAR,allocated_qty DECIMAL(20,4))");
        sql("CREATE TABLE quant_order_dispatch_ticket(credential_id BIGINT,symbol VARCHAR,client_order_id VARCHAR,dispatch_status VARCHAR,exchange_order_id BIGINT,operation_type VARCHAR,idempotency_key VARCHAR)");
        sql("CREATE TABLE quant_live_dispatch_guard(credential_id BIGINT,symbol VARCHAR,active_dispatch_key VARCHAR, paired_dispatch_key VARCHAR(160), parallel_round_id BIGINT, active_hedge_leg VARCHAR(8))");
        sql("INSERT INTO quant_order_dispatch_ticket VALUES(4,'VVVUSDT','not-sent','FAILED_NOT_SENT',NULL,'PROTECT_CREATE','PROT_CREATE:300:uuid')");
        sql("INSERT INTO quant_strategy_hedge_round VALUES(1,3,'DEGRADED','CLOSED','FAILED',NULL)");
        sql("INSERT INTO quant_strategy_position_state VALUES(6,'LONG','LONG','CLOSED',0,8,'current-long',NULL,NULL,NULL,NULL,0,0,0,0,0,0),(6,'SHORT','SHORT','CLOSED',0,NULL,'current-short',NULL,NULL,NULL,NULL,0,0,0,0,0,0)");
        sql("INSERT INTO quant_protection_order VALUES(100,4,'VVVUSDT',5,6,'current-long',8,'FINISHED','LONG',273.99,501,'current',1000),(200,4,'VVVUSDT',5,6,'older-long',8,'FINISHED','LONG',253.05,502,'old',900),(300,4,'VVVUSDT',5,6,'older-2',8,'NOT_SENT','LONG',0,NULL,'not-sent',NULL)");
        sql("INSERT INTO quant_order VALUES(1,4,'VVVUSDT',5,6,804645866,'c1','PROTECTION_CHILD:100:804645866','SELL','LONG',273.99,273.99,'FILLED'),(2,4,'VVVUSDT',5,6,804556461,'c2','PROTECTION_CHILD:200:804556461','SELL','LONG',253.05,253.05,'FILLED')");
        sql("INSERT INTO quant_trade VALUES(4,'VVVUSDT',804556461,101,200,13.1,'SELL','LONG',NULL,NULL),(4,'VVVUSDT',804556461,102,53.05,13.1,'SELL','LONG',NULL,NULL)");
        sql("INSERT INTO quant_strategy_fill_allocation VALUES(4,'VVVUSDT',5,6,804645866,'CLOSE','LONG','current-long',273.99)");
    }
    @AfterEach void close() throws SQLException {if(db!=null)db.close();}
    void sql(String statement) throws SQLException {try(var s=db.createStatement()){s.executeUpdate(statement);}}
    int finish() throws SQLException {
        Map<String,Object> p=new HashMap<>(Map.of("target","CLOSED","r.id",1L,"r.version",3,"r.credentialId",4L,"r.symbol","VVVUSDT","r.strategyId",5L,"r.instanceId",6L,"r.longPositionId",8L,"updatedAt",Timestamp.valueOf("2026-12-22 15:00:00")));
        p.put("r.shortPositionId",null);
        var pattern=Pattern.compile("#\\{([^}]+)}"); var m=pattern.matcher(mapped);
        try(var s=db.prepareStatement(m.replaceAll("?"))) {
            m.reset();int i=1;while(m.find()){assertTrue(p.containsKey(m.group(1)));s.setObject(i++,p.get(m.group(1)));}
            return s.executeUpdate();
        }
    }
    @Test void settledHistoricalChildAndProvablyUnsentHistoryNeverNeedCurrentCycleAllocation() throws SQLException {
        assertEquals(1,finish());assertEquals(0,finish());
        try(var s=db.createStatement();var result=s.executeQuery("SELECT COUNT(*) FROM quant_strategy_fill_allocation WHERE position_cycle_key='older-long'")){
            assertTrue(result.next());assertEquals(0,result.getInt(1)); // no invented historical allocation
        }
    }
    @Test void sameClosedCycleWithExactNeverSentHardStopCanFinish() throws SQLException {
        sql("UPDATE quant_protection_order SET position_cycle_key='current-long' WHERE id=300");
        assertEquals(1,finish());
    }

    @ParameterizedTest @ValueSource(strings={
        "DELETE FROM quant_order_dispatch_ticket",
        "UPDATE quant_order_dispatch_ticket SET dispatch_status='UNKNOWN'",
        "UPDATE quant_order_dispatch_ticket SET idempotency_key='PROT_CREATE:301:wrong'",
        "UPDATE quant_protection_order SET position_id=9 WHERE id=300",
        "UPDATE quant_protection_order SET position_side='SHORT' WHERE id=300",
        "UPDATE quant_protection_order SET strategy_instance_id=NULL WHERE id=300",
        "UPDATE quant_protection_order SET exchange_order_id=700 WHERE id=300",
        "UPDATE quant_protection_order SET executed_quantity=1 WHERE id=300",
        "UPDATE quant_protection_order SET trigger_time_epoch_ms=100 WHERE id=300",
        "INSERT INTO quant_live_dispatch_guard(credential_id,symbol,active_dispatch_key) VALUES(4,'VVVUSDT','PROT_CREATE:300:uuid')",
        "INSERT INTO quant_order VALUES(4,4,'VVVUSDT',5,6,94,'c4','PROTECTION_CHILD:300:94','SELL','LONG',1,0,'NEW')"
    }) void sameCycleDoesNotExemptUncertainOrForeignProtection(String mutation) throws SQLException {
        sql("UPDATE quant_protection_order SET position_cycle_key='current-long' WHERE id=300");sql(mutation);
        assertEquals(0,finish(),mutation);
    }

    @Test void bothClosedLabelsCanFinishOnlyAfterExistingTerminalGuardsPass() throws SQLException {
        sql("UPDATE quant_strategy_hedge_round SET short_leg_status='CLOSED'");
        sql("INSERT INTO quant_execution_record VALUES(6,'UNKNOWN',NULL)");
        assertEquals(0,finish());
        sql("DELETE FROM quant_execution_record");
        sql("UPDATE quant_strategy_position_state SET protection_recovery_required=1 WHERE leg_key='SHORT'");
        assertEquals(0,finish());
        sql("UPDATE quant_strategy_position_state SET protection_recovery_required=0 WHERE leg_key='SHORT'");
        sql("UPDATE quant_protection_order SET status='WORKING' WHERE id=100");
        assertEquals(0,finish());
        sql("UPDATE quant_protection_order SET status='FINISHED' WHERE id=100");
        // This mapper test isolates the existing guards; the coordinator test proves two exact cycles.
        assertEquals(1,finish());
    }

    @ParameterizedTest @ValueSource(strings={
        "DELETE FROM quant_strategy_fill_allocation WHERE position_cycle_key='current-long'",
        "UPDATE quant_protection_order SET position_cycle_key='current-long' WHERE id=200",
        "UPDATE quant_protection_order SET position_cycle_key=NULL WHERE id=200",
        "UPDATE quant_protection_order SET position_cycle_key=' ' WHERE id=200",
        "UPDATE quant_protection_order SET position_cycle_key='current-short' WHERE id=200",
        "UPDATE quant_protection_order SET strategy_instance_id=NULL WHERE id=200",
        "UPDATE quant_protection_order SET status='WORKING',position_id=11 WHERE id=200",
        "UPDATE quant_protection_order SET status='UNKNOWN',position_id=11 WHERE id=200",
        "UPDATE quant_protection_order SET status='TRIGGERING',position_id=11 WHERE id=200",
        "UPDATE quant_order SET status='PARTIALLY_FILLED' WHERE id=2",
        "DELETE FROM quant_trade WHERE exchange_trade_id=102",
        "UPDATE quant_trade SET quantity=53.04 WHERE exchange_trade_id=102",
        "UPDATE quant_trade SET exchange_trade_id=101 WHERE exchange_trade_id=102",
        "UPDATE quant_trade SET position_side='SHORT' WHERE exchange_trade_id=101",
        "UPDATE quant_order SET strategy_instance_id=7 WHERE id=2",
        "INSERT INTO quant_order VALUES(3,4,'VVVUSDT',5,6,93,'c3','PROTECTION_CHILD:200:93','SELL','LONG',1,0,'NEW')",
        "UPDATE quant_protection_order SET executed_quantity=1 WHERE id=300",
        "UPDATE quant_protection_order SET exchange_order_id=700 WHERE id=300",
        "UPDATE quant_protection_order SET trigger_time_epoch_ms=123 WHERE id=300",
         "INSERT INTO quant_order_dispatch_ticket VALUES(4,'VVVUSDT','not-sent','UNKNOWN',NULL,'PROTECT_CREATE','PROT_CREATE:300:other')",
        "DELETE FROM quant_order_dispatch_ticket",
        "UPDATE quant_order_dispatch_ticket SET idempotency_key='PROT_CREATE:301:uuid'",
        "INSERT INTO quant_live_dispatch_guard(credential_id,symbol,active_dispatch_key) VALUES(4,'VVVUSDT','PROT_CREATE:300:uuid')",
        "INSERT INTO quant_order VALUES(4,4,'VVVUSDT',5,6,94,'c4','PROTECTION_CHILD:300:94','SELL','LONG',1,0,'NEW')",
        "UPDATE quant_protection_order SET position_cycle_key=NULL WHERE id=300"
    }) void uncertaintyStillBlocks(String mutation) throws SQLException {
        sql(mutation);assertEquals(0,finish(),mutation);
    }
}
