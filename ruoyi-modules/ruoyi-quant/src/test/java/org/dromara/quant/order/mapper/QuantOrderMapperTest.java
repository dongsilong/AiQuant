package org.dromara.quant.order.mapper;

import org.apache.ibatis.session.Configuration;
import org.dromara.quant.order.domain.QuantOrder;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
class QuantOrderMapperTest {

    @Test
    void locksOnlyTheExactCredentialSymbolAndExchangeOrder() throws Exception {
        var source = new DriverManagerDataSource(
            "jdbc:h2:mem:quant_order_lock_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            CREATE TABLE quant_order (
              id BIGINT PRIMARY KEY, credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              exchange_order_id BIGINT NOT NULL, client_order_id VARCHAR(64), status VARCHAR(32),
              strategy_id BIGINT, strategy_instance_id BIGINT, position_side VARCHAR(16),
              executed_quantity DECIMAL(20,10)
            )
            """);
        jdbc.update("""
            INSERT INTO quant_order
              (id,credential_id,symbol,exchange_order_id,client_order_id,status,strategy_id,
               strategy_instance_id,position_side,executed_quantity)
            VALUES
              (1,10,'BTCUSDT',101,'client-101','FILLED',20,30,'LONG',1),
              (2,11,'BTCUSDT',101,'client-201','FILLED',20,30,'LONG',1),
              (3,10,'ETHUSDT',101,'client-301','FILLED',20,30,'LONG',1)
            """);

        var configuration = new Configuration();
        configuration.addMapper(QuantOrderMapper.class);
        configuration.setMapUnderscoreToCamelCase(true);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()))
            .getMapper(QuantOrderMapper.class);

        QuantOrder order = mapper.findByExchangeOrderForUpdate(10L, "BTCUSDT", 101L);

        assertNotNull(order);
        assertEquals(1L, order.getId());
        assertEquals(10L, order.getCredentialId());
        assertEquals("BTCUSDT", order.getSymbol());
        assertEquals(101L, order.getExchangeOrderId());
        assertNull(mapper.findByExchangeOrderForUpdate(10L, "BTCUSDT", 201L));
    }
}
