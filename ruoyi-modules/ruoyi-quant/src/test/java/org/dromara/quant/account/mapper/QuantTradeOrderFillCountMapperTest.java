package org.dromara.quant.account.mapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

class QuantTradeOrderFillCountMapperTest {
    @Test void groupingMatchesExactAccountSymbolOrderAndDoesNotCountOtherOrders() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var db = new JdbcTemplate(ds);
        db.execute("CREATE TABLE quant_trade(id BIGINT PRIMARY KEY, credential_id BIGINT, symbol VARCHAR(32), exchange_order_id BIGINT)");
        db.update("INSERT INTO quant_trade VALUES(1,1,'BTCUSDT',20),(2,1,'BTCUSDT',20),(3,1,'ETHUSDT',20),"
            +"(4,2,'BTCUSDT',20),(5,3,'BTCUSDT',20),(6,1,'BTCUSDT',21),(7,1,'btcusdt',20),(8,1,'BTCUSDT ',20)");
        var cfg = new Configuration(); cfg.addMapper(QuantTradeMapper.class);
        var factory = new SqlSessionFactoryBean(); factory.setDataSource(ds); factory.setConfiguration(cfg);
        var mapper = new SqlSessionTemplate(java.util.Objects.requireNonNull(factory.getObject())).getMapper(QuantTradeMapper.class);
        var counts = mapper.countFillsByOrder(List.of(1L,2L),List.of(20L)).stream().collect(Collectors.toMap(
            x -> x.credentialId()+":"+x.symbol()+":"+x.exchangeOrderId(),QuantTradeMapper.OrderFillCount::fillCount));
        assertEquals(Map.of("1:BTCUSDT:20",2L,"1:ETHUSDT:20",1L,"2:BTCUSDT:20",1L,
            "1:btcusdt:20",1L,"1:BTCUSDT :20",1L), counts);
        assertTrue(mapper.countFillsByOrder(List.of(1L),List.of(999L)).isEmpty());
    }
}
