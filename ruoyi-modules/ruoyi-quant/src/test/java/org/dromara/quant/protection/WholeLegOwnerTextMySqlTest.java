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
import java.util.UUID;
import java.util.Objects;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="QUANT_MYSQL_URL", matches=".+")
class WholeLegOwnerTextMySqlTest {
    @Test void realTextSerializationAndSealedNeverSentRecoveryRemainExact() throws Exception {
        String base=System.getenv("QUANT_MYSQL_URL");
        // This fixture creates and drops only a unique schema in the local disposable integration server.
        assertTrue(base.matches("(?i)^jdbc:mysql://127\\.0\\.0\\.1:13391/aiquant_ci_test(?:\\?.*)?$"));
        String schema="quant_whole_leg_text_it_"+UUID.randomUUID().toString().replace("-", "");
        var admin=new JdbcTemplate(new DriverManagerDataSource(base,System.getenv("QUANT_MYSQL_USER"),System.getenv("QUANT_MYSQL_PASSWORD")));
        admin.execute("CREATE DATABASE "+schema);
        try {
            var ds=new DriverManagerDataSource(base.replace("/aiquant_ci_test", "/"+schema),System.getenv("QUANT_MYSQL_USER"),System.getenv("QUANT_MYSQL_PASSWORD"));
            var db=new JdbcTemplate(ds);
            String ddl="""
                CREATE TABLE quant_credential(id BIGINT PRIMARY KEY,run_mode VARCHAR(16));
                CREATE TABLE quant_strategy(id BIGINT PRIMARY KEY,plugin_code VARCHAR(32));
                CREATE TABLE quant_strategy_instance(id BIGINT PRIMARY KEY,strategy_id BIGINT,credential_id BIGINT);
                CREATE TABLE quant_strategy_position_state(id BIGINT PRIMARY KEY,instance_id BIGINT,position_id BIGINT,position_cycle_key VARCHAR(36),leg_key VARCHAR(8),direction VARCHAR(8),strategy_params_snapshot LONGTEXT,status VARCHAR(16),pending_action VARCHAR(16),position_qty DECIMAL(20,8),other_recovery_required TINYINT,other_unsafe_recovery TINYINT,unsafe_recovery TINYINT,protection_unsafe_recovery TINYINT,recovery_required TINYINT,protection_recovery_required TINYINT,first_take_profit_target_qty DECIMAL(20,8),first_take_profit_triggered TINYINT,confirmed_protection_step INT);
                CREATE TABLE quant_position(id BIGINT PRIMARY KEY,credential_id BIGINT,symbol VARCHAR(32),position_side VARCHAR(8),quantity DECIMAL(20,8));
                CREATE TABLE quant_strategy_hedge_round(id BIGINT PRIMARY KEY,credential_id BIGINT,instance_id BIGINT,symbol VARCHAR(32),strategy_id BIGINT,strategy_params_snapshot LONGTEXT,long_position_id BIGINT,short_position_id BIGINT,long_leg_status VARCHAR(16),short_leg_status VARCHAR(16));
                CREATE TABLE quant_protection_order(id BIGINT PRIMARY KEY,credential_id BIGINT,symbol VARCHAR(32),position_id BIGINT,position_cycle_key VARCHAR(36),strategy_id BIGINT,strategy_instance_id BIGINT,position_side VARCHAR(8),protection_type VARCHAR(32),order_type VARCHAR(32),working_type VARCHAR(16),exchange_order_id BIGINT,executed_quantity DECIMAL(20,8),quantity DECIMAL(20,8),status VARCHAR(20),close_position TINYINT,step_index INT,client_order_id VARCHAR(64),trigger_time_epoch_ms BIGINT,stop_price DECIMAL(20,8));
                CREATE TABLE quant_protection_target(target_key VARCHAR(64) PRIMARY KEY,credential_id BIGINT,position_id BIGINT,position_cycle_key VARCHAR(36),position_side VARCHAR(8),protection_type VARCHAR(32),target_version BIGINT,step_index INT,confirmed_step INT,quantity DECIMAL(20,8),trigger_price DECIMAL(20,8),order_type VARCHAR(32),current_order_id BIGINT,pending_order_id BIGINT,previous_order_id BIGINT,owner_token VARCHAR(36),lease_until DATETIME(6));
                CREATE TABLE quant_order_dispatch_ticket(id BIGINT PRIMARY KEY,credential_id BIGINT,symbol VARCHAR(32),client_order_id VARCHAR(64),idempotency_key VARCHAR(160),operation_type VARCHAR(20),dispatch_status VARCHAR(32),exchange_order_id BIGINT);
                CREATE TABLE quant_order(id BIGINT PRIMARY KEY,credential_id BIGINT,symbol VARCHAR(32),client_order_id VARCHAR(64),idempotency_key VARCHAR(160));
                """;
            for(String sql:ddl.split(";")) if(!sql.isBlank())db.execute(sql);
            db.update("INSERT INTO quant_credential VALUES(1,'TESTNET')");
            db.update("INSERT INTO quant_strategy VALUES(2,'dual_hedge_slope')");
            db.update("INSERT INTO quant_strategy_instance VALUES(3,2,1)");
            String round="{\"marginRatio\":0.1,\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}";
            String state="{ \"_executionSnapshot\" : { \"nativeWholeLegHardStopVersion\" : 1 }, \"marginRatio\" : 0.1 }";
            db.update("INSERT INTO quant_strategy_position_state VALUES(4,3,5,'cycle','LONG','LONG',?,'OPEN',NULL,10,0,0,0,0,1,1,5,0,0)",state);
            db.update("INSERT INTO quant_position VALUES(5,1,'ONDOUSDT','LONG',10)");
            db.update("INSERT INTO quant_strategy_hedge_round VALUES(6,1,3,'ONDOUSDT',2,?,5,NULL,'OPEN','FAILED')",round);
            db.update("INSERT INTO quant_protection_order VALUES(7,1,'ONDOUSDT',5,'cycle',2,3,'LONG','HARD_STOP','STOP_MARKET','MARK_PRICE',NULL,0,10,'DISPATCHING',1,0,'native-client',NULL,0.1)");
            var cfg=new Configuration();cfg.addMapper(QuantProtectionOrderMapper.class);var factory=new SqlSessionFactoryBean();factory.setDataSource(ds);factory.setConfiguration(cfg);factory.setMapperLocations(new ClassPathResource("mapper/quant/QuantProtectionOrderMapper.xml"));
            var mapper=new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(QuantProtectionOrderMapper.class);
            assertEquals(0,db.queryForObject("SELECT r.strategy_params_snapshot=ps.strategy_params_snapshot FROM quant_strategy_hedge_round r CROSS JOIN quant_strategy_position_state ps",Integer.class));
            assertEquals(1,mapper.countOpenWholeLegHardStopOwner(7L),"actual TEXT formatting differs but semantic identity is same");
            db.update("INSERT INTO quant_protection_order VALUES(17,1,'ONDOUSDT',5,'historical',2,3,'LONG','HARD_STOP','STOP_MARKET','MARK_PRICE',NULL,0,10,'ABSENT_CONFIRMED',1,0,'retired-client',NULL,0.1)");
            assertEquals(0,mapper.countOpenWholeLegHardStopOwner(7L),"status alone must never authorize a whole-leg stop");
            db.update("INSERT INTO quant_order_dispatch_ticket VALUES(18,1,'ONDOUSDT','retired-client','PROT_CREATE:17:retired','PROTECT_CREATE','SUPERSEDED',NULL)");
            assertEquals(1,mapper.countOpenWholeLegHardStopOwner(7L),"exact old absence cannot block a new cycle");
            db.update("UPDATE quant_order_dispatch_ticket SET idempotency_key='PROT_CREATE:99:wrong' WHERE id=18");
            assertEquals(0,mapper.countOpenWholeLegHardStopOwner(7L));
            db.update("UPDATE quant_order_dispatch_ticket SET idempotency_key='PROT_CREATE:17:retired' WHERE id=18");
            db.update("UPDATE quant_protection_order SET executed_quantity=1 WHERE id=17");
            assertEquals(0,mapper.countOpenWholeLegHardStopOwner(7L));
            db.update("UPDATE quant_protection_order SET executed_quantity=0 WHERE id=17");
            db.update("UPDATE quant_strategy_position_state SET strategy_params_snapshot=JSON_SET(strategy_params_snapshot,'$.marginRatio',0.2)");
            assertEquals(0,mapper.countOpenWholeLegHardStopOwner(7L));
            db.update("UPDATE quant_strategy_position_state SET strategy_params_snapshot=?",state);
            db.update("UPDATE quant_strategy_position_state SET status='EXIT_PENDING',pending_action='CLOSE'");
            db.update("UPDATE quant_strategy_hedge_round SET long_leg_status='CLOSING'");
            db.update("UPDATE quant_protection_order SET status='NOT_SENT' WHERE id=7");
            db.update("INSERT INTO quant_protection_target VALUES('target',1,5,'cycle','LONG','HARD_STOP',1,0,0,10,0.1,'STOP_MARKET',NULL,NULL,NULL,NULL,NULL)");
            java.util.function.IntSupplier proof=()->mapper.countSealedNeverSentWholeLegHardStop(1L,5L,"cycle","ONDOUSDT","LONG");
            assertEquals(0,proof.getAsInt(),"missing create evidence");
            db.update("INSERT INTO quant_order_dispatch_ticket VALUES(8,1,'ONDOUSDT','native-client','PROT_CREATE:7:attempt1','PROTECT_CREATE','FAILED_NOT_SENT',NULL),(9,1,'ONDOUSDT','native-client','PROT_CREATE:7:attempt2','PROTECT_CREATE','FAILED_NOT_SENT',NULL)");
            assertEquals(1,proof.getAsInt());
            db.update("UPDATE quant_order_dispatch_ticket SET dispatch_status='UNKNOWN' WHERE id=18"); assertEquals(0,proof.getAsInt(),"old unknown ticket still blocks local fallback");
            db.update("UPDATE quant_order_dispatch_ticket SET dispatch_status='SUPERSEDED' WHERE id=18");
            db.update("UPDATE quant_protection_order SET exchange_order_id=55 WHERE id=17"); assertEquals(0,proof.getAsInt());
            db.update("UPDATE quant_protection_order SET exchange_order_id=NULL WHERE id=17"); assertEquals(1,proof.getAsInt());
            db.update("UPDATE quant_order_dispatch_ticket SET dispatch_status='UNKNOWN' WHERE id=8"); assertEquals(0,proof.getAsInt());
            db.update("UPDATE quant_order_dispatch_ticket SET dispatch_status='FAILED_NOT_SENT',exchange_order_id=50 WHERE id=8"); assertEquals(0,proof.getAsInt());
            db.update("UPDATE quant_order_dispatch_ticket SET exchange_order_id=NULL,idempotency_key='PROT_CREATE:88:wrong' WHERE id=8"); assertEquals(0,proof.getAsInt());
            db.update("UPDATE quant_order_dispatch_ticket SET idempotency_key='PROT_CREATE:7:attempt1' WHERE id=8");
            db.update("UPDATE quant_protection_target SET owner_token='owner' WHERE target_key='target'");assertEquals(0,proof.getAsInt());
            db.update("UPDATE quant_protection_target SET owner_token=NULL WHERE target_key='target'");
            db.update("INSERT INTO quant_order VALUES(10,1,'ONDOUSDT','child','PROTECTION_CHILD:7:123')");assertEquals(0,proof.getAsInt());
            db.update("DELETE FROM quant_order WHERE id=10");
            db.update("UPDATE quant_position SET quantity=0");assertEquals(0,proof.getAsInt(),"already flat cannot send again");
            db.update("UPDATE quant_position SET quantity=10");assertEquals(1,proof.getAsInt());
            db.update("INSERT INTO quant_order_dispatch_ticket VALUES(11,1,'ONDOUSDT','other-client','other-key','CLOSE','UNKNOWN',NULL)");assertEquals(0,proof.getAsInt());
            db.update("DELETE FROM quant_order_dispatch_ticket WHERE id=11");
            db.update("UPDATE quant_strategy_position_state SET first_take_profit_target_qty=0,strategy_params_snapshot=JSON_SET(strategy_params_snapshot,'$._wholePositionLadderCycle','cycle')");assertEquals(1,proof.getAsInt());
            db.update("UPDATE quant_strategy_position_state SET strategy_params_snapshot=JSON_SET(strategy_params_snapshot,'$._wholePositionLadderCycle','other')");assertEquals(0,proof.getAsInt());
            db.update("UPDATE quant_strategy_position_state SET strategy_params_snapshot=?,first_take_profit_target_qty=5",state);assertEquals(1,proof.getAsInt());
            db.update("UPDATE quant_protection_order SET trigger_time_epoch_ms=123 WHERE id=7");assertEquals(0,proof.getAsInt());
            db.update("UPDATE quant_protection_order SET trigger_time_epoch_ms=NULL WHERE id=7");
            db.update("UPDATE quant_credential SET run_mode='LIVE'");assertEquals(0,proof.getAsInt());
        } finally {admin.execute("DROP DATABASE "+schema);}
    }

    @Test void priorNativeReductionWorksWithProductionMixedSideCollations() throws Exception {
        String base=System.getenv("QUANT_MYSQL_URL");
        assertTrue(base.matches("(?i)^jdbc:mysql://127\\.0\\.0\\.1:13391/aiquant_ci_test(?:\\?.*)?$"));
        String schema="quant_native_reduction_it_"+UUID.randomUUID().toString().replace("-", "");
        var admin=new JdbcTemplate(new DriverManagerDataSource(base,System.getenv("QUANT_MYSQL_USER"),System.getenv("QUANT_MYSQL_PASSWORD")));
        admin.execute("CREATE DATABASE "+schema+" CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        try {
            var ds=new DriverManagerDataSource(base.replace("/aiquant_ci_test", "/"+schema),System.getenv("QUANT_MYSQL_USER"),System.getenv("QUANT_MYSQL_PASSWORD"));
            var db=new JdbcTemplate(ds);
            String ddl="""
                CREATE TABLE quant_protection_order(id BIGINT PRIMARY KEY,credential_id BIGINT,symbol VARCHAR(32),position_id BIGINT,position_cycle_key VARCHAR(36),strategy_id BIGINT,strategy_instance_id BIGINT,position_side VARCHAR(8),protection_type VARCHAR(32),order_type VARCHAR(32),exchange_order_id BIGINT,executed_quantity DECIMAL(20,8),status VARCHAR(20),close_position TINYINT);
                CREATE TABLE quant_order(id BIGINT PRIMARY KEY,credential_id BIGINT,symbol VARCHAR(32),idempotency_key VARCHAR(160),exchange_order_id BIGINT,client_order_id VARCHAR(64),strategy_id BIGINT,strategy_instance_id BIGINT,position_side VARCHAR(8),side VARCHAR(8),order_type VARCHAR(32),executed_quantity DECIMAL(20,8),original_quantity DECIMAL(20,8),average_price DECIMAL(20,8),status VARCHAR(20),exchange_created_at DATETIME(6),close_position TINYINT);
                CREATE TABLE quant_strategy_order_intent(credential_id BIGINT,symbol VARCHAR(32),exchange_order_id BIGINT,client_order_id VARCHAR(64),strategy_id BIGINT,strategy_instance_id BIGINT,fill_role VARCHAR(8),position_cycle_key VARCHAR(36),position_side VARCHAR(8),exchange_side VARCHAR(8));
                CREATE TABLE quant_strategy_fill_allocation(credential_id BIGINT,symbol VARCHAR(32),exchange_order_id BIGINT,exchange_trade_id BIGINT,strategy_id BIGINT,strategy_instance_id BIGINT,position_cycle_key VARCHAR(36),position_side VARCHAR(8),fill_role VARCHAR(8),side VARCHAR(8),allocated_qty DECIMAL(20,8),allocated_price DECIMAL(20,8));
                CREATE TABLE quant_strategy_fill_journal(credential_id BIGINT,symbol VARCHAR(32),exchange_trade_id BIGINT,exchange_order_id BIGINT,attribution_status VARCHAR(16),quantity DECIMAL(20,8),price DECIMAL(20,8),position_side VARCHAR(8),side VARCHAR(8) COLLATE utf8mb4_general_ci,trade_time DATETIME(6));
                """;
            for(String sql:ddl.split(";")) if(!sql.isBlank())db.execute(sql);
            db.update("INSERT INTO quant_protection_order VALUES(7,1,'RIVERUSDT',5,'cycle',2,3,'LONG','FIRST_TP','TAKE_PROFIT_MARKET',101,5,'FINISHED',NULL)");
            db.update("INSERT INTO quant_order VALUES(10,1,'RIVERUSDT','PROTECTION_CHILD:7:102',102,'first',2,3,'LONG','SELL','MARKET',5,5,1,'FILLED','2026-12-24 00:00:05',NULL)");
            db.update("INSERT INTO quant_strategy_order_intent VALUES(1,'RIVERUSDT',102,'first',2,3,'CLOSE','cycle','LONG','SELL')");
            db.update("INSERT INTO quant_strategy_fill_allocation VALUES(1,'RIVERUSDT',102,103,2,3,'cycle','LONG','CLOSE','SELL',5,1)");
            db.update("INSERT INTO quant_strategy_fill_journal VALUES(1,'RIVERUSDT',103,102,'ATTRIBUTED',5,1,'LONG','SELL','2026-12-24 00:00:05')");
            var cfg=new Configuration();cfg.addMapper(QuantProtectionOrderMapper.class);var factory=new SqlSessionFactoryBean();factory.setDataSource(ds);factory.setConfiguration(cfg);factory.setMapperLocations(new ClassPathResource("mapper/quant/QuantProtectionOrderMapper.xml"));
            var mapper=new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(QuantProtectionOrderMapper.class);
            var parent=new org.dromara.quant.protection.domain.QuantProtectionOrder();
            parent.setId(8L); parent.setCredentialId(1L); parent.setSymbol("RIVERUSDT"); parent.setPositionId(5L); parent.setPositionCycleKey("cycle"); parent.setStrategyId(2L); parent.setStrategyInstanceId(3L); parent.setPositionSide("LONG");
            var from=java.time.LocalDateTime.parse("2026-12-24T00:00:00");var to=from.plusSeconds(10);
            java.util.function.Supplier<java.math.BigDecimal> proof=()->mapper.verifiedPriorNativeReduction(parent,from,to);
            assertEquals(0,new java.math.BigDecimal("5").compareTo(proof.get()));
            db.update("UPDATE quant_strategy_fill_journal SET side='BUY'"); assertEquals(0,proof.get().signum());
            db.update("UPDATE quant_strategy_fill_journal SET side='SELL', attribution_status='WAITING_ORDER'"); assertEquals(0,proof.get().signum());
            db.update("UPDATE quant_strategy_fill_journal SET attribution_status='ATTRIBUTED'"); assertEquals(0,new java.math.BigDecimal("5").compareTo(proof.get()));
            db.update("UPDATE quant_strategy_fill_allocation SET position_cycle_key='other'");assertEquals(0,proof.get().signum());
            db.update("UPDATE quant_strategy_fill_allocation SET position_cycle_key='cycle'");assertEquals(0,new java.math.BigDecimal("5").compareTo(proof.get()));
            db.update("UPDATE quant_strategy_fill_journal SET trade_time='2026-12-24 00:00:11'");assertEquals(0,proof.get().signum());
            // The same real journal side collation is joined by the manual review lifecycle.
            db.execute("ALTER TABLE quant_strategy_fill_journal ADD commission DECIMAL(20,8), ADD commission_asset VARCHAR(8), ADD realized_pnl DECIMAL(20,8)");
            db.execute("ALTER TABLE quant_strategy_fill_allocation ADD allocated_fee DECIMAL(20,8), ADD allocated_fee_asset VARCHAR(8), ADD realized_pnl DECIMAL(20,8)");
            db.update("UPDATE quant_strategy_fill_journal SET commission=0.1,commission_asset='USDT',realized_pnl=1");
            db.update("UPDATE quant_strategy_fill_allocation SET allocated_fee=0.1,allocated_fee_asset='USDT',realized_pnl=1");
            String reviewDdl="""
                CREATE TABLE quant_credential(id BIGINT PRIMARY KEY,user_id BIGINT,del_flag CHAR(1));
                CREATE TABLE quant_strategy_position_state(instance_id BIGINT,position_id BIGINT,position_cycle_key VARCHAR(36),direction VARCHAR(8),position_qty DECIMAL(20,8),updated_at DATETIME(6),recovery_required CHAR(1),unsafe_recovery CHAR(1),other_recovery_required CHAR(1),other_unsafe_recovery CHAR(1));
                CREATE TABLE quant_strategy_instance(id BIGINT PRIMARY KEY,credential_id BIGINT,strategy_id BIGINT,strategy_symbol_id BIGINT);
                CREATE TABLE quant_strategy_symbol(id BIGINT PRIMARY KEY,strategy_id BIGINT,symbol_id BIGINT);
                CREATE TABLE quant_symbol(id BIGINT PRIMARY KEY,symbol VARCHAR(32));
                CREATE TABLE quant_strategy_position_review_case(case_id BIGINT PRIMARY KEY,credential_id BIGINT,strategy_id BIGINT,strategy_instance_id BIGINT,position_id BIGINT,position_cycle_key VARCHAR(36),symbol VARCHAR(32),position_side VARCHAR(8),review_type VARCHAR(32),exchange_trade_id BIGINT,exchange_order_id BIGINT,position_qty_snapshot DECIMAL(20,8),position_updated_at DATETIME(6),requested_by BIGINT,evidence_sha256 VARCHAR(64),detail_sha256 VARCHAR(64),state VARCHAR(32),created_at DATETIME(6),reviewed_by BIGINT,review_evidence_sha256 VARCHAR(64),reviewed_at DATETIME(6),execution_claim_token VARCHAR(64),execution_claim_until DATETIME(6),execution_started_by BIGINT,execution_started_at DATETIME(6),execution_finished_by BIGINT,execution_finished_at DATETIME(6),execution_result_sha256 VARCHAR(64),execution_error VARCHAR(255));
                """;
            for(String sql:reviewDdl.split(";")) if(!sql.isBlank())db.execute(sql);
            db.update("INSERT INTO quant_credential VALUES(1,66,'0')");
            db.update("INSERT INTO quant_strategy_position_state VALUES(3,5,'cycle','LONG',10,'2026-12-24 00:00:00','1','1','1','1')");
            db.update("INSERT INTO quant_strategy_instance VALUES(3,1,2,4)");
            db.update("INSERT INTO quant_strategy_symbol VALUES(4,2,5)");
            db.update("INSERT INTO quant_symbol VALUES(5,'RIVERUSDT')");
            var reviewFactory=new SqlSessionFactoryBean();reviewFactory.setDataSource(ds);reviewFactory.setMapperLocations(new ClassPathResource("mapper/quant/StrategyPositionReviewMapper.xml"));
            var review=new SqlSessionTemplate(Objects.requireNonNull(reviewFactory.getObject())).getMapper(org.dromara.quant.execution.mapper.StrategyPositionReviewMapper.class);
            String hash="a".repeat(64);
            db.update("UPDATE quant_strategy_fill_journal SET side='BUY'");
            assertEquals(0,review.request(40,1,3,5,"cycle","RIVERUSDT","STRATEGY_FILL",103L,102L,66,hash,hash,false));
            db.update("UPDATE quant_strategy_fill_journal SET side='SELL'");
            assertEquals(1,review.request(40,1,3,5,"cycle","RIVERUSDT","STRATEGY_FILL",103L,102L,66,hash,hash,false));
            assertEquals(0,review.approve(40,66,hash,66,false));
            assertEquals(1,review.approve(40,77,hash,77,true));
            assertEquals(1,review.claimExecution(40,77,"claim",120,77,true));
            db.update("UPDATE quant_strategy_fill_journal SET side='BUY'");
            assertEquals(0,review.completeExecution(40,"claim",77,hash,77,true));
            db.update("UPDATE quant_strategy_fill_journal SET side='SELL'");
            assertEquals(1,review.completeExecution(40,"claim",77,hash,77,true));

        } finally {admin.execute("DROP DATABASE "+schema);}
    }

}
