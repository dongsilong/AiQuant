package org.dromara.quant.reconcile.mapper;

import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("dev")
class StrategyFillSyncCursorMapperTest {
    @Test
    void cursorAdvancesMonotonicallyAndListsKnownSymbols() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:fill_cursor_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE ALIAS UTC_TIMESTAMP AS $$ java.time.LocalDateTime utcTimestamp(Integer precision) { return java.time.LocalDateTime.ofInstant(java.time.Instant.now(), java.time.ZoneOffset.UTC); } $$");
        jdbc.execute("""
            CREATE TABLE quant_trade_history_collection_lease (
              credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              owner_token VARCHAR(36) NOT NULL DEFAULT '', lease_epoch BIGINT NOT NULL DEFAULT 0,
              lease_until DATETIME(6) NOT NULL, last_complete_to DATETIME(3),
              cursor_updated_at DATETIME(3), PRIMARY KEY(credential_id,symbol))
            """);
        var configuration = new Configuration();
        configuration.addMapper(StrategyFillSyncCursorMapper.class);
        try (var input = org.apache.ibatis.io.Resources.getResourceAsStream("mapper/quant/StrategyFillSyncCursorMapper.xml")) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(input, configuration,
                "mapper/quant/StrategyFillSyncCursorMapper.xml", configuration.getSqlFragments()).parse();
        }
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(StrategyFillSyncCursorMapper.class);
        var first = LocalDateTime.of(2026, 10, 17, 0, 0);
        var later = first.plusHours(1);
        new JdbcTemplate(source).update("""
            INSERT INTO quant_trade_history_collection_lease
              (credential_id,symbol,lease_until)
            VALUES (9,'BTCUSDT',TIMESTAMP '2026-10-18 00:00:00')
            """);

        assertEquals(1, mapper.insertCursor(9L, "BTCUSDT", first));
        assertEquals(1, mapper.advanceIfBehind(9L, "BTCUSDT", later));
        assertEquals(0, mapper.advanceIfBehind(9L, "BTCUSDT", first.minusHours(1)));

        assertEquals(later, mapper.selectLastCompleteTo(9L, "BTCUSDT"));
        assertEquals(java.util.List.of("BTCUSDT"), mapper.selectSymbols(9L));
        assertEquals(1, mapper.repairFuture(9L, "BTCUSDT", later, first));
        assertEquals(0, mapper.repairFuture(9L, "BTCUSDT", later, first.minusHours(1)));
        assertEquals(0, mapper.repairFuture(9L, "BTCUSDT", first, later));
        assertEquals(first, mapper.selectLastCompleteTo(9L, "BTCUSDT"));
    }

    public static java.time.LocalDateTime utcTimestamp() {
        return java.time.LocalDateTime.ofInstant(java.time.Instant.now(), java.time.ZoneOffset.UTC);
    }
}
