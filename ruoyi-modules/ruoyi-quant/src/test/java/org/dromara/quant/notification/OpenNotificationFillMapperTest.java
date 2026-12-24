package org.dromara.quant.notification;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.dromara.quant.notification.mapper.QuantTradeNotificationQueryMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
class OpenNotificationFillMapperTest {
    @Test
    void verifiesWholeOrderAndRejectsInconsistentOrIncompleteLedgerFacts() throws Exception {
        var ds = new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:open_notice_"+System.nanoTime()+";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (var conn=ds.getConnection(); var sql=conn.createStatement()) {
            sql.execute("CREATE TABLE quant_order(id BIGINT PRIMARY KEY, credential_id BIGINT, symbol VARCHAR(20), exchange_order_id BIGINT, client_order_id VARCHAR(40), strategy_id BIGINT,strategy_instance_id BIGINT,side VARCHAR(10),position_side VARCHAR(10),reduce_only CHAR(1),close_position CHAR(1),status VARCHAR(24),executed_quantity DECIMAL(20,8))");
            sql.execute("CREATE TABLE quant_execution_record(credential_id BIGINT,symbol VARCHAR(20),exchange_order_id BIGINT,client_order_id VARCHAR(40),strategy_id BIGINT,strategy_instance_id BIGINT,idempotency_key VARCHAR(40),operation_type VARCHAR(10),execution_status VARCHAR(20),exchange_order_status VARCHAR(24))");
            sql.execute("CREATE TABLE quant_strategy_order_intent(credential_id BIGINT,symbol VARCHAR(20),exchange_order_id BIGINT,client_order_id VARCHAR(40),strategy_id BIGINT,strategy_instance_id BIGINT,fill_role VARCHAR(10),position_side VARCHAR(10),exchange_side VARCHAR(10),position_cycle_key VARCHAR(40))");
            sql.execute("CREATE TABLE quant_trade(exchange_trade_id BIGINT PRIMARY KEY,credential_id BIGINT,symbol VARCHAR(20),exchange_order_id BIGINT,strategy_id BIGINT,strategy_instance_id BIGINT,side VARCHAR(10),position_side VARCHAR(10),quantity DECIMAL(20,8),price DECIMAL(20,8),trade_time TIMESTAMP)");
            sql.execute("INSERT INTO quant_order VALUES(1,10,'BTCUSDT',102,'client',20,30,'BUY','LONG','0','0','FILLED',2)");
            sql.execute("INSERT INTO quant_execution_record VALUES(10,'BTCUSDT',102,'client',20,30,'idem','OPEN','RECOVERED','FILLED')");
            sql.execute("INSERT INTO quant_strategy_order_intent VALUES(10,'BTCUSDT',102,'client',20,30,'OPEN','LONG','BUY','cycle')");
            sql.execute("INSERT INTO quant_trade VALUES(1,10,'BTCUSDT',102,20,30,'BUY','LONG',1,100,TIMESTAMP '2026-12-23 07:22:31'),(2,10,'BTCUSDT',102,20,30,'BUY','LONG',1,100,TIMESTAMP '2026-12-23 07:22:30')");
        }
        var configuration=new Configuration(new Environment("open-notice",new JdbcTransactionFactory(),ds));
        try(var xml=getClass().getClassLoader().getResourceAsStream("mapper/quant/QuantTradeNotificationQueryMapper.xml")) {
            assertNotNull(xml);
            new XMLMapperBuilder(xml,configuration,"mapper/quant/QuantTradeNotificationQueryMapper.xml",configuration.getSqlFragments()).parse();
        }
        var factory=new SqlSessionFactoryBuilder().build(configuration);
        try(var session=factory.openSession(true)) {
            var mapper=session.getMapper(QuantTradeNotificationQueryMapper.class);
            assertEquals(LocalDateTime.of(2026,12,23,7,22,30),mapper.selectVerifiedOpenFillTime(10L,20L,30L,"BTCUSDT",102L,"client","idem","LONG","BUY",BigDecimal.valueOf(2)));
            assertNull(mapper.selectVerifiedOpenFillTime(10L,20L,30L,"BTCUSDT",102L,"client","wrong","LONG","BUY",BigDecimal.valueOf(2)));
            assertNull(mapper.selectVerifiedOpenFillTime(10L,20L,30L,"BTCUSDT",102L,"client","idem","LONG","BUY",BigDecimal.ONE));
        }
        try(var conn=ds.getConnection();var sql=conn.createStatement()) {sql.execute("UPDATE quant_trade SET strategy_instance_id=99 WHERE exchange_trade_id=2");}
        try(var session=factory.openSession(true)) {
            assertNull(session.getMapper(QuantTradeNotificationQueryMapper.class).selectVerifiedOpenFillTime(10L,20L,30L,"BTCUSDT",102L,"client","idem","LONG","BUY",BigDecimal.valueOf(2)));
        }
        try(var conn=ds.getConnection();var sql=conn.createStatement()) {sql.execute("DELETE FROM quant_trade WHERE exchange_trade_id=2");}
        try(var session=factory.openSession(true)) {
            assertNull(session.getMapper(QuantTradeNotificationQueryMapper.class).selectVerifiedOpenFillTime(10L,20L,30L,"BTCUSDT",102L,"client","idem","LONG","BUY",BigDecimal.valueOf(2)));
        }
    }
}
