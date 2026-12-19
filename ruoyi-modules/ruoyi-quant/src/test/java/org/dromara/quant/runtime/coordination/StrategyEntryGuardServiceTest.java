package org.dromara.quant.runtime.coordination;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.dromara.quant.runtime.coordination.mapper.StrategyEntryGuardMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
public class StrategyEntryGuardServiceTest {
    public static Timestamp utcTimestamp() {
        return Timestamp.from(Instant.now());
    }

    private TestDatabase database() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE ALIAS UTC_TIMESTAMP FOR '" + getClass().getName() + ".utcTimestamp'");
        jdbc.execute("CREATE TABLE quant_strategy_entry_guard (id BIGINT AUTO_INCREMENT PRIMARY KEY, credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL, instance_id " +
            "BIGINT NOT NULL, kline_open_time TIMESTAMP NOT NULL, order_id BIGINT, guard_type VARCHAR(16) NOT NULL DEFAULT 'ENTRY', created_at TIMESTAMP NOT NULL, UNIQUE(credential_id,symbol,kline_open_time))");
        // Each mapper call uses a managed SqlSession; no SqlSession is shared between virtual threads.
        var configuration = new Configuration(new Environment("guard-test", new JdbcTransactionFactory(), source));
        String mapperXml = "mapper/quant/StrategyEntryGuardMapper.xml";
        try (var stream = Resources.getResourceAsStream(mapperXml)) {
            new XMLMapperBuilder(stream, configuration, mapperXml, configuration.getSqlFragments()).parse();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        var session = new SqlSessionTemplate(new SqlSessionFactoryBuilder().build(configuration));
        return new TestDatabase(jdbc, session.getMapper(StrategyEntryGuardMapper.class));
    }

    @Test
    void concurrentInstancesAndRestartCannotReopenSuccessfulCandle() throws Exception {
        var db = database();
        var jdbc = db.jdbc();
        var first = new StrategyEntryGuardService(db.mapper());
        var second = new StrategyEntryGuardService(db.mapper());
        var candle = Instant.parse("2026-10-12T00:00:00Z");
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = executor.submit(() -> first.tryClaim(1L, 10L, "btcusdt", candle));
            var two = executor.submit(() -> second.tryClaim(2L, 10L, "BTCUSDT", candle));
            boolean won = one.get();
            assertNotEquals(won, two.get());
            long owner = won ? 1L : 2L;
            first.bindOrder(owner, 10L, "BTCUSDT", candle, 55L);
            first.release(owner, 10L, "BTCUSDT", candle);
            var restarted = new StrategyEntryGuardService(db.mapper());
            assertFalse(restarted.tryClaim(3L, 10L, "BTCUSDT", candle));
            assertTrue(restarted.tryClaim(3L, 10L, "BTCUSDT", candle.plusSeconds(60)));
            assertTrue(restarted.tryClaim(3L, 11L, "BTCUSDT", candle));
            assertTrue(restarted.tryClaim(3L, 10L, "ETHUSDT", candle));
        }
    }

    @Test
    void unknownClaimIsRetainedAndOnlyItsOwnerCanBindOrReleaseIt() {
        var db = database();
        var jdbc = db.jdbc();
        var guard = new StrategyEntryGuardService(db.mapper());
        var candle = Instant.parse("2026-10-12T00:00:00Z");
        assertTrue(guard.tryClaim(1L, 10L, "BTCUSDT", candle));
        assertFalse(new StrategyEntryGuardService(db.mapper()).tryClaim(2L, 10L, "BTCUSDT", candle));
        guard.bindOrder(2L, 10L, "BTCUSDT", candle, 99L);
        assertNull(jdbc.queryForObject("SELECT order_id FROM quant_strategy_entry_guard", Long.class));
        guard.release(2L, 10L, "BTCUSDT", candle);
        assertFalse(guard.tryClaim(2L, 10L, "BTCUSDT", candle));
        guard.release(1L, 10L, "BTCUSDT", candle);
        assertTrue(guard.tryClaim(2L, 10L, "BTCUSDT", candle));
    }

    @Test
    void databaseFailureMustNotBeReportedAsDuplicateEntryGuard() {
        var mapper = org.mockito.Mockito.mock(StrategyEntryGuardMapper.class);
        org.mockito.Mockito.when(mapper.tryClaim(
            org.mockito.ArgumentMatchers.eq(10L),
            org.mockito.ArgumentMatchers.eq("BTCUSDT"),
            org.mockito.ArgumentMatchers.eq(1L),
            org.mockito.ArgumentMatchers.any()
        )).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("database unavailable"));

        var guard = new StrategyEntryGuardService(mapper);
        var candle = Instant.parse("2026-10-12T00:00:00Z");

        assertThrows(org.springframework.dao.DataAccessResourceFailureException.class,
            () -> guard.tryClaim(1L, 10L, "BTCUSDT", candle));
    }

    @Test
    void confirmedCloseBlocksThatCandleAcrossInstancesButAllowsNextCandle() {
        var db = database();
        var first = new StrategyEntryGuardService(db.mapper());
        var candle = Instant.parse("2026-10-12T00:00:00Z");

        assertTrue(first.tryClaim(1L, 10L, "BTCUSDT", candle));
        first.bindOrder(1L, 10L, "BTCUSDT", candle, 55L);
        first.blockClosedCandle(1L, 10L, "BTCUSDT", candle);
        first.release(1L, 10L, "BTCUSDT", candle);
        first.blockClosedCandle(1L, 10L, "BTCUSDT", candle.plusSeconds(60));
        first.release(1L, 10L, "BTCUSDT", candle.plusSeconds(60));

        assertFalse(new StrategyEntryGuardService(db.mapper()).tryClaim(2L, 10L, "BTCUSDT", candle));
        assertFalse(new StrategyEntryGuardService(db.mapper()).tryClaim(2L, 10L, "BTCUSDT", candle.plusSeconds(60)));
        assertTrue(new StrategyEntryGuardService(db.mapper()).tryClaim(2L, 10L, "BTCUSDT", candle.plusSeconds(120)));
        assertEquals(2, db.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_entry_guard WHERE guard_type='CLOSE'", Integer.class));
    }

    @Test
    void releaseFailedOpenEntryUsesTheExactStrategyOpenKey() {
        var mapper = org.mockito.Mockito.mock(StrategyEntryGuardMapper.class);
        var guard = new StrategyEntryGuardService(mapper);
        Instant candle = Instant.parse("2026-10-12T00:15:00.123Z");

        guard.releaseFailedOpenEntry(1L, 10L, "btcusdt", "OPEN",
            "STRATEGY:1:OPEN:" + candle.toEpochMilli());

        org.mockito.Mockito.verify(mapper).release(1L, 10L, "BTCUSDT",
            LocalDateTime.ofInstant(candle, ZoneOffset.UTC));
        org.mockito.Mockito.verifyNoMoreInteractions(mapper);
    }

    @Test
    void releaseFailedOpenEntryRequiresMatchingOpenActionAndInstanceIdentity() {
        var mapper = org.mockito.Mockito.mock(StrategyEntryGuardMapper.class);
        var guard = new StrategyEntryGuardService(mapper);
        String validKey = "STRATEGY:1:OPEN:1791764100000";

        guard.releaseFailedOpenEntry(1L, 10L, "BTCUSDT", "CLOSE", validKey);
        guard.releaseFailedOpenEntry(2L, 10L, "BTCUSDT", "OPEN", validKey);
        guard.releaseFailedOpenEntry(1L, 10L, "BTCUSDT", "OPEN", "STRATEGY:1:CLOSE:1791764100000");
        guard.releaseFailedOpenEntry(1L, 10L, "BTCUSDT", "OPEN", "STRATEGY:1:OPEN:not-a-time");
        guard.releaseFailedOpenEntry(1L, 10L, "BTCUSDT", "OPEN", "STRATEGY:1:OPEN");

        org.mockito.Mockito.verifyNoInteractions(mapper);
    }

    private record TestDatabase(JdbcTemplate jdbc, StrategyEntryGuardMapper mapper) {
    }
}
