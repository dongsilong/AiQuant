package org.dromara.quant.execution.mapper;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.apache.ibatis.session.Configuration;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.dromara.quant.execution.spi.VerifiedNativeCloseAllocations.Scope;
import static org.junit.jupiter.api.Assertions.*;

class VerifiedNativeCloseCandidateMapperTest {
    @Test void exactPersistedAlgoChildAndFullCycleAreRequiredAndSiblingOrIndependentCloseIsRejected() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var db=new JdbcTemplate(ds);
        db.execute("CREATE TABLE quant_credential (id BIGINT PRIMARY KEY,run_mode VARCHAR(20))");
        db.execute("CREATE TABLE quant_protection_order (id BIGINT PRIMARY KEY,credential_id BIGINT,strategy_id BIGINT,strategy_instance_id BIGINT,symbol VARCHAR,position_id BIGINT,position_cycle_key VARCHAR,position_side VARCHAR,protection_type VARCHAR,order_type VARCHAR,status VARCHAR,exchange_order_id BIGINT,client_order_id VARCHAR,quantity DECIMAL,executed_quantity DECIMAL)");
        db.execute("CREATE TABLE quant_order(id BIGINT PRIMARY KEY,credential_id BIGINT,strategy_id BIGINT,strategy_instance_id BIGINT,symbol VARCHAR,idempotency_key VARCHAR,exchange_order_id BIGINT,client_order_id VARCHAR,exchange_created_at TIMESTAMP,status VARCHAR,order_type VARCHAR,side VARCHAR,position_side VARCHAR,reduce_only BOOLEAN,close_position BOOLEAN,original_quantity DECIMAL,executed_quantity DECIMAL)");
        db.execute("CREATE TABLE quant_strategy_fill_allocation(credential_id BIGINT,strategy_id BIGINT,strategy_instance_id BIGINT,symbol VARCHAR,position_side VARCHAR,position_cycle_key VARCHAR,fill_role VARCHAR,exchange_order_id BIGINT,allocated_qty DECIMAL)");
        db.update("INSERT INTO quant_credential VALUES(1,'TESTNET')");
        db.update("INSERT INTO quant_protection_order VALUES(5,1,2,3,'FRAXUSDT',4,'cycle','LONG','HARD_STOP','STOP_MARKET','FINISHED',500,'native',18260,18260)");
        db.update("INSERT INTO quant_order VALUES(6,1,2,3,'FRAXUSDT','PROTECTION_CHILD:5:277646799',277646799,'child','2026-12-21 11:34:00','FILLED','MARKET','SELL','LONG',FALSE,FALSE,18260,18260)");
        db.update("INSERT INTO quant_strategy_fill_allocation VALUES(1,2,3,'FRAXUSDT','LONG','cycle','OPEN',277646198,9260),(1,2,3,'FRAXUSDT','LONG','cycle','OPEN',277646198,9000),(1,2,3,'FRAXUSDT','SHORT','cycle','CLOSE',277647429,18260)");
        var cfg=new Configuration();cfg.setMapUnderscoreToCamelCase(true);cfg.addMapper(StrategyFillAllocationMapper.class);
        var fac=new SqlSessionFactoryBean();fac.setDataSource(ds);fac.setConfiguration(cfg);
        fac.setMapperLocations(new ClassPathResource("mapper/quant/StrategyFillAllocationMapper.xml"));
        var mapper=new SqlSessionTemplate(Objects.requireNonNull(fac.getObject())).getMapper(StrategyFillAllocationMapper.class);
        var s=new Scope(1L,2L,3L,"FRAXUSDT","LONG",4L,"cycle",new BigDecimal("18260"),LocalDateTime.parse("2026-12-21T11:32:00"),"independent-close");
        assertEquals(277646799L,mapper.findFullNativeCloseForReplay(s).getFirst().getExchangeOrderId());
        db.update("UPDATE quant_order SET idempotency_key='PROTECTION_CHILD:7:277646799'");assertTrue(mapper.findFullNativeCloseForReplay(s).isEmpty());
        db.update("UPDATE quant_order SET idempotency_key='PROTECTION_CHILD:5:277646799'");db.update("UPDATE quant_protection_order SET position_cycle_key='previous'");
        assertTrue(mapper.findFullNativeCloseForReplay(s).isEmpty());db.update("UPDATE quant_protection_order SET position_cycle_key='cycle'");
        db.update("INSERT INTO quant_order(id,credential_id,symbol,exchange_order_id,idempotency_key) VALUES(82,1,'FRAXUSDT',82,'PROTECTION_CHILD:5:82')");
        assertTrue(mapper.findFullNativeCloseForReplay(s).isEmpty());db.update("DELETE FROM quant_order WHERE id=82");
        db.update("INSERT INTO quant_strategy_fill_allocation VALUES(1,2,3,'FRAXUSDT','LONG','cycle','CLOSE',82,1)");assertTrue(mapper.findFullNativeCloseForReplay(s).isEmpty());
        db.update("DELETE FROM quant_strategy_fill_allocation WHERE exchange_order_id=82");
        db.update("UPDATE quant_strategy_fill_allocation SET allocated_qty=1 WHERE allocated_qty=9260");assertTrue(mapper.findFullNativeCloseForReplay(s).isEmpty());
        db.update("UPDATE quant_strategy_fill_allocation SET allocated_qty=9260 WHERE allocated_qty=1");
        db.update("UPDATE quant_credential SET run_mode='PAPER'");assertTrue(mapper.findFullNativeCloseForReplay(s).isEmpty());
        db.update("UPDATE quant_credential SET run_mode='LIVE'");assertEquals(1,mapper.findFullNativeCloseForReplay(s).size());
    }
}
