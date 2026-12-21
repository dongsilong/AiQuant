package org.dromara.quant.execution.mapper;

import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("dev")
class StrategyFillAllocationMapperTest {

    @Test
    void countsAllocationsWithoutProvableHedgeDirectionOrCycle() throws Exception {
        var source = new DriverManagerDataSource(
            "jdbc:h2:mem:fill_allocation_unattributed_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_allocation (
              credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              strategy_id BIGINT NOT NULL, strategy_instance_id BIGINT NOT NULL,
              position_side VARCHAR(8), fill_role VARCHAR(8), position_cycle_key VARCHAR(64),
              allocated_qty DECIMAL(20,10) NOT NULL, exchange_order_id BIGINT
            )
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation
              (credential_id,symbol,strategy_id,strategy_instance_id,position_side,fill_role,position_cycle_key,allocated_qty)
            VALUES
              (1,'BTCUSDT',2,3,'LONG','OPEN','cycle-a',10),
              (1,'BTCUSDT',2,3,'SHORT','OPEN','cycle-b',8),
              (1,'BTCUSDT',2,3,NULL,'OPEN',NULL,1),
              (1,'BTCUSDT',2,3,'LONG',NULL,'cycle-c',2),
              (1,'ETHUSDT',2,3,NULL,'OPEN',NULL,3),
              (1,'BTCUSDT',2,4,NULL,'OPEN',NULL,4)
            """);

        var configuration = new Configuration();
        configuration.addMapper(StrategyFillAllocationMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver()
            .getResources("classpath*:mapper/quant/StrategyFillAllocationMapper.xml"));
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()))
            .getMapper(StrategyFillAllocationMapper.class);

        assertEquals(1L, mapper.countUnattributedHedgeFills(1L, 2L, 3L, "BTCUSDT"));
    }

    @Test
    void summarizesOnlyExactHedgePositionCycleAndExposesInvalidRoles() throws Exception {
        var source = new DriverManagerDataSource(
            "jdbc:h2:mem:fill_allocation_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_allocation (
              credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              strategy_id BIGINT NOT NULL, strategy_instance_id BIGINT NOT NULL,
              position_side VARCHAR(8), fill_role VARCHAR(8), position_cycle_key VARCHAR(64),
              allocated_qty DECIMAL(20,10) NOT NULL, exchange_order_id BIGINT
            )
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation
              (credential_id,symbol,strategy_id,strategy_instance_id,position_side,fill_role,position_cycle_key,allocated_qty)
            VALUES
              (1,'BTCUSDT',2,3,'LONG','OPEN','cycle-a',10),
              (1,'BTCUSDT',2,3,'LONG','CLOSE','cycle-a',4),
              (1,'BTCUSDT',2,3,'LONG',NULL,'cycle-a',0.5),
              (1,'BTCUSDT',2,3,'LONG','OPEN','cycle-b',100),
              (1,'BTCUSDT',2,3,'SHORT','OPEN','cycle-a',200)
            """);
        jdbc.execute("""
            CREATE TABLE quant_order (credential_id BIGINT, symbol VARCHAR(32), exchange_order_id BIGINT, idempotency_key VARCHAR(160))
            """);
        jdbc.update("UPDATE quant_strategy_fill_allocation SET exchange_order_id=42 WHERE fill_role='CLOSE'");

        var configuration = new Configuration();
        configuration.addMapper(StrategyFillAllocationMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver()
            .getResources("classpath*:mapper/quant/StrategyFillAllocationMapper.xml"));
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()))
            .getMapper(StrategyFillAllocationMapper.class);

        Map<String, Object> summary = mapper.summarizeHedgePositionCycleFills(
            1L, 2L, 3L, "BTCUSDT", "LONG", "cycle-a");

        assertEquals(3L, ((Number) summary.get("fill_count")).longValue());
        assertEquals(0, new BigDecimal("10").compareTo((BigDecimal) summary.get("open_qty")));
        assertEquals(0, new BigDecimal("4").compareTo((BigDecimal) summary.get("close_qty")));
        assertEquals(1L, ((Number) summary.get("invalid_role_count")).longValue());
    }
}
