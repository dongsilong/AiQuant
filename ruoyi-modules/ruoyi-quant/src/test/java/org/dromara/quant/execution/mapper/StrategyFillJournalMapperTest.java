package org.dromara.quant.execution.mapper;

import org.apache.ibatis.session.Configuration;
import org.dromara.quant.execution.StrategyFillJournalRecord;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@Tag("dev")
class StrategyFillJournalMapperTest {
    public static class H2Functions {
        public static java.sql.Timestamp utcTimestamp(int precision) {
            var now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);
            int factor = (int) Math.pow(10, 9 - precision);
            return java.sql.Timestamp.valueOf(now.withNano((now.getNano() / factor) * factor));
        }
    }

    @Test
    void storesNullableRawFactsAndExposesRetryAndUnresolvedQueries() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:fill_journal_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE ALIAS UTC_TIMESTAMP FOR \"org.dromara.quant.execution.mapper.StrategyFillJournalMapperTest$H2Functions.utcTimestamp\"");
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_journal (
              id BIGINT PRIMARY KEY, credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              exchange_trade_id BIGINT NOT NULL, exchange_order_id BIGINT NULL, side VARCHAR(10) NULL, position_side VARCHAR(20) NULL,
              quantity DECIMAL(20,10) NULL, price DECIMAL(20,10) NULL, commission DECIMAL(20,10) NULL,
              commission_asset VARCHAR(32) NULL, realized_pnl DECIMAL(20,10) NULL, trade_time DATETIME(3) NULL,
              attribution_status VARCHAR(24) NOT NULL, status_reason VARCHAR(500) NULL,
              attempt_count INT NOT NULL DEFAULT 0, last_attempt_at DATETIME(3) NULL,
              created_at DATETIME(3) NOT NULL, updated_at DATETIME(3) NOT NULL,
              UNIQUE(credential_id,symbol,exchange_trade_id))
            """);
        var configuration = new Configuration();
        configuration.addMapper(StrategyFillJournalMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver()
            .getResources("classpath*:mapper/quant/StrategyFillJournalMapper.xml"));
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(StrategyFillJournalMapper.class);

        var raw = new StrategyFillJournalRecord();
        raw.setId(1L);
        raw.setCredentialId(2L);
        raw.setSymbol("BTCUSDT");
        raw.setExchangeTradeId(3L);
        raw.setExchangeOrderId(4L);
        raw.setSide("BUY");
        raw.setPositionSide("SHORT");
        raw.setQuantity(new BigDecimal("0.0000000123"));
        raw.setPrice(new BigDecimal("0.0000000123"));
        raw.setCommission(null);
        raw.setCommissionAsset(null);
        raw.setRealizedPnl(null);
        raw.setTradeTime(LocalDateTime.of(2026, 10, 17, 0, 0));

        assertEquals(1, mapper.insertRaw(raw));
        var stored = mapper.selectByKey(2L, "BTCUSDT", 3L);
        assertNull(stored.getCommission());
        assertNull(stored.getCommissionAsset());
        assertNull(stored.getRealizedPnl());
        assertEquals("SHORT", stored.getPositionSide());
        assertEquals("CAPTURED", stored.getAttributionStatus());
        assertEquals(0, new BigDecimal("0.0000000123").compareTo(stored.getQuantity()));
        assertEquals(0, new BigDecimal("0.0000000123").compareTo(stored.getPrice()));

        var complete = new StrategyFillJournalRecord();
        complete.setId(1L);
        complete.setCredentialId(2L);
        complete.setSymbol("BTCUSDT");
        complete.setExchangeTradeId(3L);
        complete.setExchangeOrderId(4L);
        complete.setSide("BUY");
        complete.setPositionSide("SHORT");
        complete.setQuantity(new BigDecimal("0.0000000123"));
        complete.setPrice(new BigDecimal("0.0000000123"));
        complete.setCommission(new BigDecimal("0.0000000123"));
        complete.setCommissionAsset("USDT");
        complete.setRealizedPnl(new BigDecimal("-0.0000000123"));
        complete.setTradeTime(LocalDateTime.of(2026, 10, 17, 0, 0));
        assertEquals(1, mapper.enrichMissingFacts(complete));
        var current = mapper.selectByKeyForUpdate(2L, "BTCUSDT", 3L);
        assertEquals(0, new BigDecimal("0.0000000123").compareTo(current.getCommission()));
        assertEquals("USDT", current.getCommissionAsset());
        assertEquals(0, new BigDecimal("-0.0000000123").compareTo(current.getRealizedPnl()));

        var conflictingReplay = new StrategyFillJournalRecord();
        conflictingReplay.setId(1L);
        conflictingReplay.setCredentialId(2L);
        conflictingReplay.setSymbol("BTCUSDT");
        conflictingReplay.setExchangeTradeId(3L);
        conflictingReplay.setQuantity(new BigDecimal("2"));
        conflictingReplay.setPrice(new BigDecimal("2"));
        conflictingReplay.setCommission(new BigDecimal("2"));
        conflictingReplay.setCommissionAsset("BNB");
        conflictingReplay.setRealizedPnl(new BigDecimal("0.5"));
        assertEquals(0, mapper.enrichMissingFacts(conflictingReplay));
        var unchanged = mapper.selectByKey(2L, "BTCUSDT", 3L);
        assertEquals(0, new BigDecimal("0.0000000123").compareTo(unchanged.getQuantity()));
        assertEquals(0, new BigDecimal("0.0000000123").compareTo(unchanged.getPrice()));
        assertEquals(0, new BigDecimal("0.0000000123").compareTo(unchanged.getCommission()));
        assertEquals("USDT", unchanged.getCommissionAsset());
        assertEquals(0, new BigDecimal("-0.0000000123").compareTo(unchanged.getRealizedPnl()));

        assertEquals(1, mapper.selectPending(2L, 100).size());
        assertEquals(1, mapper.updateStatus(1L, "WAITING_ORDER", "missing local order"));
        assertEquals(1, mapper.countUnresolved(2L));
        assertEquals("WAITING_ORDER", mapper.selectUnresolved(2L, "BTCUSDT", 10).getFirst().getAttributionStatus());
        var starts = raw.getTradeTime();
        assertEquals(0, mapper.countUnresolvedForHedgeClose(2L, "BTCUSDT", "LONG", starts, 7L));
        assertEquals(0, mapper.countUnresolvedForHedgeClose(2L, "BTCUSDT", "SHORT", starts.plusSeconds(1), 7L));
        assertEquals(1, mapper.countUnresolvedForHedgeClose(2L, "BTCUSDT", "SHORT", starts, 7L));
        assertEquals(1, mapper.countUnresolvedForHedgeClose(2L, "BTCUSDT", "LONG", starts.plusSeconds(1), 4L));
        jdbc.update("UPDATE quant_strategy_fill_journal SET position_side=NULL, trade_time=NULL WHERE id=1");
        assertEquals(1, mapper.countUnresolvedForHedgeClose(2L, "BTCUSDT", "LONG", starts.plusSeconds(1), 7L));
        jdbc.update("UPDATE quant_strategy_fill_journal SET position_side='SHORT', trade_time=? WHERE id=1", starts);
        assertEquals(1, jdbc.queryForObject("SELECT attempt_count FROM quant_strategy_fill_journal WHERE id=1", Integer.class));
        assertEquals(1, mapper.updateStatus(1L, "ATTRIBUTED", null));
        assertEquals(0, mapper.countUnresolved(2L));

        assertEquals(0, mapper.updateStatus(1L, "WAITING_ORDER", "late retry must not regress attributed fill"));
        assertEquals("ATTRIBUTED", mapper.selectByKey(2L, "BTCUSDT", 3L).getAttributionStatus());

        assertEquals(1, mapper.updateStatus(1L, "CONFLICT", "cross-ledger mismatch"));
        assertEquals(0, mapper.updateStatus(1L, "ATTRIBUTED", null));
        assertEquals(0, mapper.updateStatus(1L, "PENDING_FACTS", "retry must not clear conflict"));
        var quarantined = mapper.selectByKey(2L, "BTCUSDT", 3L);
        assertEquals("CONFLICT", quarantined.getAttributionStatus());
        assertEquals("cross-ledger mismatch", quarantined.getStatusReason());
        assertEquals(1, mapper.updateStatus(1L, "CONFLICT", "conflict details refreshed"));
        assertEquals("conflict details refreshed", mapper.selectByKey(2L, "BTCUSDT", 3L).getStatusReason());
        assertEquals(1, mapper.countUnresolved(2L));
        assertEquals(1, mapper.countUnresolvedForHedgeClose(2L, "BTCUSDT", "LONG", starts.plusSeconds(1), 7L));
    }
}
