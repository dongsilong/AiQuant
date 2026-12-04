package org.dromara.quant.execution;

import org.apache.ibatis.session.Configuration;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.execution.mapper.StrategyFillJournalMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Verifies that raw journal writes roll back when the real allocation mapper fails. */
@Tag("dev")
class StrategyFillLedgerTransactionTest {

    @Test
    void allocationDatabaseFailureRollsBackPreviouslyInsertedJournalFact() throws Exception {
        var dataSource = new DriverManagerDataSource(
            "jdbc:h2:mem:fill_ledger_tx_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_journal (
              id BIGINT PRIMARY KEY, credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              exchange_trade_id BIGINT NOT NULL, exchange_order_id BIGINT, side VARCHAR(8),
              position_side VARCHAR(8), quantity DECIMAL(38,16), price DECIMAL(38,16),
              commission DECIMAL(38,16), commission_asset VARCHAR(20), realized_pnl DECIMAL(38,16),
              trade_time TIMESTAMP, attribution_status VARCHAR(32) NOT NULL, status_reason VARCHAR(500),
              attempt_count INT NOT NULL, last_attempt_at TIMESTAMP, created_at TIMESTAMP, updated_at TIMESTAMP,
              UNIQUE(credential_id, symbol, exchange_trade_id))
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_order_intent (
              credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL, exchange_order_id BIGINT NOT NULL,
              strategy_id BIGINT NOT NULL, strategy_instance_id BIGINT NOT NULL, position_side VARCHAR(8) NOT NULL,
              fill_role VARCHAR(8) NOT NULL, exchange_side VARCHAR(8) NOT NULL, client_order_id VARCHAR(64) NOT NULL,
              PRIMARY KEY(credential_id, symbol, exchange_order_id))
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_allocation (
              credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL, exchange_trade_id BIGINT NOT NULL,
              exchange_order_id BIGINT NOT NULL, strategy_id BIGINT NOT NULL, strategy_instance_id BIGINT NOT NULL,
              side VARCHAR(8) NOT NULL, allocated_qty DECIMAL(38,16) NOT NULL CONSTRAINT allocation_reject_positive_qty CHECK (allocated_qty < 0),
              allocated_price DECIMAL(38,16) NOT NULL, allocated_fee DECIMAL(38,16) NOT NULL,
              allocated_fee_asset VARCHAR(20) NOT NULL, realized_pnl DECIMAL(38,16) NOT NULL,
              trade_time TIMESTAMP NOT NULL, created_at TIMESTAMP,
              UNIQUE(credential_id, symbol, exchange_trade_id))
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent
              (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,position_side,fill_role,exchange_side,client_order_id)
            VALUES (1,'BTCUSDT',202,3,4,'LONG','OPEN','BUY','client-202')
            """);

        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(new Configuration());
        var resolver = new PathMatchingResourcePatternResolver();
        factory.setMapperLocations(
            resolver.getResource("classpath:mapper/quant/StrategyFillJournalMapper.xml"),
            resolver.getResource("classpath:mapper/quant/StrategyFillAllocationMapper.xml"));
        var session = new SqlSessionTemplate(factory.getObject());
        var journal = session.getMapper(StrategyFillJournalMapper.class);
        var allocation = session.getMapper(StrategyFillAllocationMapper.class);
        var service = new StrategyFillJournalService(journal, new StrategyFillAllocationService(allocation, mock(StrategyPositionProjectionService.class)), mock(QuantOrderMapper.class));
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        order.setSide("BUY");
        order.setPositionSide("LONG");
        order.setClientOrderId("client-202");
        var fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:00:00.123Z"), "USDT", "LONG");
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

        var failure = assertThrows(RuntimeException.class,
            () -> transaction.executeWithoutResult(status -> service.attribute(fill, order, 1L)));
        String failureMessages = failure.getMessage();
        for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            failureMessages += " " + cause.getMessage();
        }
        assertTrue(failureMessages.toLowerCase().contains("allocation_reject_positive_qty"), failureMessages);

        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM quant_strategy_fill_journal", Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM quant_strategy_fill_allocation", Long.class));
    }
}
