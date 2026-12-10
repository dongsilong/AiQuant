package org.dromara.quant.reconcile.mapper;

import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("dev")
class StrategyFillSyncCursorMapperTest {
    public static class H2Functions {
        public static java.sql.Timestamp utcTimestamp(int precision) {
            var now = LocalDateTime.now(java.time.ZoneOffset.UTC);
            int factor = (int) Math.pow(10, 9 - precision);
            return java.sql.Timestamp.valueOf(now.withNano((now.getNano() / factor) * factor));
        }
    }

    @Test
    void cursorAdvancesMonotonicallyAndListsKnownSymbols() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:fill_cursor_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            CREATE ALIAS UTC_TIMESTAMP FOR "org.dromara.quant.reconcile.mapper.StrategyFillSyncCursorMapperTest$H2Functions.utcTimestamp"
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_sync_cursor (
              credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              last_complete_from DATETIME(3) NOT NULL, last_complete_to DATETIME(3) NOT NULL, updated_at DATETIME(3) NOT NULL,
              PRIMARY KEY(credential_id,symbol))
            """);
        var configuration = new Configuration();
        configuration.addMapper(StrategyFillSyncCursorMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver()
            .getResources("classpath*:mapper/quant/StrategyFillSyncCursorMapper.xml"));
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(StrategyFillSyncCursorMapper.class);
        var first = LocalDateTime.of(2026, 10, 17, 0, 0);
        var later = first.plusHours(1);

        assertEquals(1, mapper.insertCursor(9L, "BTCUSDT", first, later));
        assertEquals(1, mapper.advanceIfContinuous(9L, "BTCUSDT", first.minusHours(1), later.plusHours(1)));
        assertEquals(0, mapper.advanceIfContinuous(9L, "BTCUSDT", later.plusHours(2), later.plusDays(1)));

        assertEquals(first.minusHours(1), mapper.selectLastCompleteFrom(9L, "BTCUSDT"));
        assertEquals(later.plusHours(1), mapper.selectLastCompleteTo(9L, "BTCUSDT"));
        assertEquals(java.util.List.of("BTCUSDT"), mapper.selectSymbols(9L));
        assertEquals(1, mapper.repairFuture(9L, "BTCUSDT", later.plusHours(1), later.plusHours(1), later.plusHours(2)));
        assertEquals(0, mapper.repairFuture(9L, "BTCUSDT", later.plusHours(1), later.plusHours(1), later.plusHours(3)));
        assertEquals(0, mapper.repairFuture(9L, "BTCUSDT", first, later, later.plusHours(2)));
        assertEquals(later.plusHours(1), mapper.selectLastCompleteFrom(9L, "BTCUSDT"));
        assertEquals(later.plusHours(2), mapper.selectLastCompleteTo(9L, "BTCUSDT"));
    }
}
