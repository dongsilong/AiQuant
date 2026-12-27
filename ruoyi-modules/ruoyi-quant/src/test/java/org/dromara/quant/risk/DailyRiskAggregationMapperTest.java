package org.dromara.quant.risk;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import org.apache.ibatis.session.Configuration;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.finance.mapper.QuantFinancialEventMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
class DailyRiskAggregationMapperTest {
    @Test void exactLegacyNullAndTimeWindowSemantics() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE quant_financial_event(credential_id BIGINT, event_time TIMESTAMP, event_type VARCHAR(30), amount DECIMAL(30,12))");
        jdbc.execute("CREATE TABLE quant_trade(credential_id BIGINT, trade_time TIMESTAMP, realized_pnl DECIMAL(30,12), funding_fee DECIMAL(30,12))");
        var config = new Configuration();
        config.addMapper(QuantFinancialEventMapper.class);
        config.addMapper(QuantTradeMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setConfiguration(config);
        var session = new SqlSessionTemplate(java.util.Objects.requireNonNull(factory.getObject()));
        var finance = session.getMapper(QuantFinancialEventMapper.class);
        var trades = session.getMapper(QuantTradeMapper.class);
        var from = LocalDateTime.parse("2026-12-22T16:00:00");
        var to = from.plusDays(1);
        assertNull(finance.sumDailyRiskIncome(1L, from, to));
        assertEquals(0, BigDecimal.ZERO.compareTo(trades.sumLegacyDailyRiskPnl(1L, from, to)));
        jdbc.update("INSERT INTO quant_financial_event VALUES(1,?,'COMMISSION',NULL)", from);
        assertEquals(0, BigDecimal.ZERO.compareTo(finance.sumDailyRiskIncome(1L, from, to)));
        jdbc.update("INSERT INTO quant_financial_event VALUES(1,?,'REALIZED_PNL',9.123456789123),(1,?,'FUNDING_FEE',-4.123456789123),(1,?,'TRANSFER',999),(2,?,'REALIZED_PNL',999),(1,?,'REALIZED_PNL',999)", from, from, from, from, to);
        assertEquals(0, new BigDecimal("5").compareTo(finance.sumDailyRiskIncome(1L, from, to)));
        jdbc.update("INSERT INTO quant_trade VALUES(1,?,3.2,NULL),(1,?,NULL,-2.1),(1,?,1.1,-3.2),(1,?,999,0),(2,?,999,0)", from, from, from, to, from);
        assertEquals(0, new BigDecimal("-1").compareTo(trades.sumLegacyDailyRiskPnl(1L, from, to)));
    }
}
