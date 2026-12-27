package org.dromara.quant.protection;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.apache.ibatis.session.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="QUANT_MAPPER_INTEGRATION_MYSQL_URL", matches=".+")
class SettledFirstProfitProofMySqlTest {
    @Test void exactFullyAttributedChildRejectsEveryChangedFact() throws Exception {
        String base=System.getenv("QUANT_MAPPER_INTEGRATION_MYSQL_URL");
        assertTrue(base.matches("(?i)^jdbc:mysql://127\\.0\\.0\\.1:13392/quant_mapper_integration_test(?:\\?.*)?$"));
        String schema="quant_settled_tp_"+UUID.randomUUID().toString().replace("-", "");
        String user=System.getenv("QUANT_MAPPER_INTEGRATION_MYSQL_USER"), password=System.getenv("QUANT_MAPPER_INTEGRATION_MYSQL_PASSWORD");
        var admin=new JdbcTemplate(new DriverManagerDataSource(base,user,password));
        admin.execute("CREATE DATABASE "+schema+" CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        try {
            var ds=new DriverManagerDataSource(base.replace("/quant_mapper_integration_test", "/"+schema),user,password);
            var db=new JdbcTemplate(ds);
            String ddl="""
              CREATE TABLE quant_protection_order(id BIGINT PRIMARY KEY,credential_id BIGINT,symbol VARCHAR(32),position_id BIGINT,position_cycle_key VARCHAR(36),strategy_id BIGINT,strategy_instance_id BIGINT,position_side VARCHAR(8),protection_type VARCHAR(32),order_type VARCHAR(32),working_type VARCHAR(16),exchange_order_id BIGINT,executed_quantity DECIMAL(20,8),quantity DECIMAL(20,8),status VARCHAR(20),close_position TINYINT,client_order_id VARCHAR(64),created_at_epoch_ms BIGINT,trigger_time_epoch_ms BIGINT,child_created_at_epoch_ms BIGINT,actual_fill_price DECIMAL(20,12));
              CREATE TABLE quant_order(id BIGINT PRIMARY KEY,credential_id BIGINT,symbol VARCHAR(32),idempotency_key VARCHAR(160),exchange_order_id BIGINT,client_order_id VARCHAR(64),strategy_id BIGINT,strategy_instance_id BIGINT,position_side VARCHAR(8),side VARCHAR(8),order_type VARCHAR(32),executed_quantity DECIMAL(20,8),original_quantity DECIMAL(20,8),average_price DECIMAL(20,12),status VARCHAR(20),exchange_created_at DATETIME(6),reduce_only TINYINT,close_position TINYINT);
              CREATE TABLE quant_strategy_order_intent(credential_id BIGINT,symbol VARCHAR(32),exchange_order_id BIGINT,client_order_id VARCHAR(64),strategy_id BIGINT,strategy_instance_id BIGINT,fill_role VARCHAR(8),position_cycle_key VARCHAR(36),position_side VARCHAR(8),exchange_side VARCHAR(8));
              CREATE TABLE quant_strategy_fill_allocation(credential_id BIGINT,symbol VARCHAR(32),exchange_order_id BIGINT,exchange_trade_id BIGINT,strategy_id BIGINT,strategy_instance_id BIGINT,position_cycle_key VARCHAR(36),position_side VARCHAR(8),fill_role VARCHAR(8),side VARCHAR(8),allocated_qty DECIMAL(20,8),allocated_price DECIMAL(20,8));
              CREATE TABLE quant_strategy_fill_journal(credential_id BIGINT,symbol VARCHAR(32),exchange_trade_id BIGINT,exchange_order_id BIGINT,attribution_status VARCHAR(16),quantity DECIMAL(20,8),price DECIMAL(20,8),position_side VARCHAR(8),side VARCHAR(8) COLLATE utf8mb4_general_ci,trade_time DATETIME(6));
              """;
            for(String sql:ddl.split(";")) if(!sql.isBlank())db.execute(sql);
            long time=java.time.Instant.parse("2026-12-25T05:21:14.069Z").toEpochMilli();
            db.update("INSERT INTO quant_protection_order VALUES(7,1,'FRAXUSDT',5,'cycle',2,3,'LONG','FIRST_TP','TAKE_PROFIT_MARKET','MARK_PRICE',101,5,5,'FINISHED',NULL,'QFTP_exact',?,?,?,1)",time-1000,time-5,time);
            db.update("INSERT INTO quant_order VALUES(10,1,'FRAXUSDT','PROTECTION_CHILD:7:102',102,'QFTP_exact',2,3,'LONG','SELL','MARKET',5,5,1,'FILLED','2026-12-25 05:21:14.069',1,0)");
            db.update("INSERT INTO quant_strategy_order_intent VALUES(1,'FRAXUSDT',102,'QFTP_exact',2,3,'CLOSE','cycle','LONG','SELL')");
            db.update("INSERT INTO quant_strategy_fill_allocation VALUES(1,'FRAXUSDT',102,103,2,3,'cycle','LONG','CLOSE','SELL',2,1),(1,'FRAXUSDT',102,104,2,3,'cycle','LONG','CLOSE','SELL',3,1)");
            db.update("INSERT INTO quant_strategy_fill_journal VALUES(1,'FRAXUSDT',103,102,'ATTRIBUTED',2,1,'LONG','SELL','2026-12-25 05:21:14.069'),(1,'FRAXUSDT',104,102,'ATTRIBUTED',3,1,'LONG','SELL','2026-12-25 05:21:14.070')");
            var cfg=new Configuration(); cfg.addMapper(QuantProtectionOrderMapper.class);
            var factory=new SqlSessionFactoryBean();factory.setDataSource(ds);factory.setConfiguration(cfg);factory.setMapperLocations(new ClassPathResource("mapper/quant/QuantProtectionOrderMapper.xml"));
            var mapper=new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(QuantProtectionOrderMapper.class);
            var parent=new QuantProtectionOrder(); parent.setId(7L);parent.setCredentialId(1L);parent.setPositionId(5L);parent.setPositionCycleKey("cycle");parent.setStrategyId(2L);parent.setStrategyInstanceId(3L);parent.setPositionSide("LONG");parent.setSymbol("FRAXUSDT");parent.setClientOrderId("QFTP_exact");parent.setExchangeOrderId(101L);parent.setQuantity(new BigDecimal("5"));
            assertEquals(1,mapper.verifiedSettledFirstProfit(parent));
            String[][] cases={
                {"UPDATE quant_protection_order SET status='CANCELED'","UPDATE quant_protection_order SET status='FINISHED'"},
                {"UPDATE quant_protection_order SET executed_quantity=4","UPDATE quant_protection_order SET executed_quantity=5"},
                {"UPDATE quant_order SET status='PARTIALLY_FILLED'","UPDATE quant_order SET status='FILLED'"},
                {"UPDATE quant_order SET average_price=2","UPDATE quant_order SET average_price=1"},
                {"UPDATE quant_order SET exchange_created_at='2026-12-25 05:21:14.070'","UPDATE quant_order SET exchange_created_at='2026-12-25 05:21:14.069'"},
                {"UPDATE quant_order SET reduce_only=0","UPDATE quant_order SET reduce_only=1"},
                {"UPDATE quant_strategy_order_intent SET position_cycle_key='other'","UPDATE quant_strategy_order_intent SET position_cycle_key='cycle'"},
                {"UPDATE quant_strategy_fill_allocation SET allocated_qty=1 WHERE exchange_trade_id=103","UPDATE quant_strategy_fill_allocation SET allocated_qty=2 WHERE exchange_trade_id=103"},
                {"UPDATE quant_strategy_fill_journal SET attribution_status='WAITING_ORDER' WHERE exchange_trade_id=103","UPDATE quant_strategy_fill_journal SET attribution_status='ATTRIBUTED' WHERE exchange_trade_id=103"},
                {"UPDATE quant_strategy_fill_journal SET side='BUY' WHERE exchange_trade_id=104","UPDATE quant_strategy_fill_journal SET side='SELL' WHERE exchange_trade_id=104"},
                {"INSERT INTO quant_strategy_fill_journal VALUES(1,'FRAXUSDT',105,102,'WAITING_ORDER',1,1,'LONG','SELL','2026-12-25 05:21:14.071')","DELETE FROM quant_strategy_fill_journal WHERE exchange_trade_id=105"},
                {"INSERT INTO quant_order SELECT 11,credential_id,symbol,'PROTECTION_CHILD:7:999',999,client_order_id,strategy_id,strategy_instance_id,position_side,side,order_type,executed_quantity,original_quantity,average_price,status,exchange_created_at,reduce_only,close_position FROM quant_order WHERE id=10","DELETE FROM quant_order WHERE id=11"}
            };
            for(var pair:cases){db.update(pair[0]);assertEquals(0,mapper.verifiedSettledFirstProfit(parent),pair[0]);db.update(pair[1]);assertEquals(1,mapper.verifiedSettledFirstProfit(parent),pair[1]);}
            parent.setPositionCycleKey("wrong");assertEquals(0,mapper.verifiedSettledFirstProfit(parent));
        } finally {admin.execute("DROP DATABASE "+schema);}
    }
}
