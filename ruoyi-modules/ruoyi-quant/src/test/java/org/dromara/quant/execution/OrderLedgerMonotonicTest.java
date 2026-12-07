package org.dromara.quant.execution;

import org.apache.ibatis.session.Configuration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.mockito.ArgumentCaptor;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.dao.DuplicateKeyException;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class OrderLedgerMonotonicTest {
    private Fixture fixture() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:oms_order_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
            CREATE ALIAS UTC_TIMESTAMP AS $
            java.sql.Timestamp utcTimestamp() {
                return new java.sql.Timestamp(System.currentTimeMillis());
            }
            $
            """);
        jdbc.execute("""
            CREATE TABLE quant_order (
              id BIGINT PRIMARY KEY,
              credential_id BIGINT NOT NULL, strategy_id BIGINT,
              strategy_instance_id BIGINT, symbol VARCHAR(40),
              exchange_order_id BIGINT, client_order_id VARCHAR(128),
              side VARCHAR(8), order_type VARCHAR(24), status VARCHAR(32),
              position_side VARCHAR(8), price DECIMAL(30,12),
              original_quantity DECIMAL(30,12), executed_quantity DECIMAL(30,12),
              reduce_only BOOLEAN, reduce_only_source VARCHAR(24), close_position BOOLEAN,
              average_price DECIMAL(30,12), leverage_snapshot INT, price_tick_size_snapshot DECIMAL(32,16),
              post_fill_wallet_balance DECIMAL(32,16), post_fill_balance_at TIMESTAMP,
              post_fill_balance_requested_at TIMESTAMP, idempotency_key VARCHAR(128) NOT NULL,
              exchange_created_at TIMESTAMP, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP,
              UNIQUE (credential_id, idempotency_key),
              UNIQUE (credential_id, symbol, exchange_order_id)
            )
            """);
        jdbc.execute("CREATE INDEX idx_quant_order_client ON quant_order(credential_id, symbol, client_order_id)");
        jdbc.update("""
            INSERT INTO quant_order (id,credential_id,strategy_id,strategy_instance_id,
              symbol,exchange_order_id,client_order_id,side,order_type,status,
              executed_quantity,idempotency_key,created_at,updated_at)
            VALUES (1,1,10,20,'BTCUSDT',99,'cid-99','BUY','LIMIT',
              'PARTIALLY_FILLED',0.7,'local-cid-99',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """);
        var config = new Configuration();
        config.addMapper(QuantOrderMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
            .getResources("classpath*:mapper/quant/QuantOrderMapper.xml"));
        factory.setConfiguration(config);
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(QuantOrderMapper.class);
        return new Fixture(mapper, jdbc);
    }

    private QuantOrder fact(String status, String filled) {
        var x = new QuantOrder();
        x.setId(1L);
        x.setCredentialId(1L);
        x.setStrategyId(10L);
        x.setStrategyInstanceId(20L);
        x.setSymbol("BTCUSDT");
        x.setExchangeOrderId(99L);
        x.setClientOrderId("cid-99");
        x.setSide("BUY");
        x.setOrderType("LIMIT");
        x.setStatus(status);
        x.setExecutedQuantity(new BigDecimal(filled));
        x.setOriginalQuantity(BigDecimal.ONE);
        x.setUpdatedAt(LocalDateTime.now());
        return x;
    }

    @Test
    void concurrentInsertOfSameExchangeOrderMergesIntoTheWinningLedgerRow() {
        QuantOrderMapper mapper = mock(QuantOrderMapper.class);
        QuantOrder existing = new QuantOrder();
        existing.setId(77L);
        existing.setCredentialId(1L);
        existing.setSymbol("BTCUSDT");
        existing.setExchangeOrderId(99L);
        existing.setClientOrderId("cid-99");
        existing.setSide("BUY");
        existing.setPositionSide("BOTH");
        existing.setReduceOnly(false);
        existing.setClosePosition(false);
        when(mapper.selectOne(any())).thenReturn(null, null, existing);
        when(mapper.insert(any(QuantOrder.class))).thenThrow(new DuplicateKeyException("concurrent order insert"));
        when(mapper.mergeExchangeFactIfMonotonic(any(QuantOrder.class))).thenReturn(1);

        var snapshot = new org.dromara.quant.exchange.ExchangeGateway.OrderSnapshot(
            "BTCUSDT", 99L, "cid-99", "BUY", "LIMIT", "FILLED",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, java.time.Instant.now(),
            BigDecimal.ONE, "BOTH", false, java.time.Instant.now(), false);
        var persisted = new OrderLedgerService(mapper).syncSnapshot(1L, "BTCUSDT", snapshot);

        assertEquals(77L, persisted.getId());
        verify(mapper).mergeExchangeFactIfMonotonic(argThat(order -> order.getId().equals(77L)));
    }

    @Test
    void concurrentInsertWithConflictingClientOrderIdFailsClosed() {
        QuantOrderMapper mapper = mock(QuantOrderMapper.class);
        QuantOrder existing = new QuantOrder();
        existing.setId(77L);
        existing.setCredentialId(1L);
        existing.setSymbol("BTCUSDT");
        existing.setExchangeOrderId(99L);
        existing.setClientOrderId("different-client-id");
        existing.setSide("BUY");
        when(mapper.selectOne(any())).thenReturn(null, null, existing);
        when(mapper.insert(any(QuantOrder.class))).thenThrow(new DuplicateKeyException("concurrent order insert"));

        var snapshot = new org.dromara.quant.exchange.ExchangeGateway.OrderSnapshot(
            "BTCUSDT", 99L, "cid-99", "BUY", "LIMIT", "FILLED",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, java.time.Instant.now(),
            BigDecimal.ONE, "BOTH", false, java.time.Instant.now(), false);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> new OrderLedgerService(mapper).syncSnapshot(1L, "BTCUSDT", snapshot));
        verify(mapper, never()).mergeExchangeFactIfMonotonic(any(QuantOrder.class));
    }

    @Test
    void sameClientOrderIdWithDifferentExchangeOrderIdsRemainSeparateOrders() throws Exception {
        var f = fixture();
        f.jdbc().update("UPDATE quant_order SET client_order_id=? WHERE id=1", "autoclose-same-client-id");
        f.jdbc().update("""
            INSERT INTO quant_order (id,credential_id,symbol,exchange_order_id,client_order_id,
                side,order_type,status,original_quantity,executed_quantity,idempotency_key,created_at,updated_at)
            VALUES (2,1,'BTCUSDT',100,'autoclose-same-client-id','SELL','LIMIT','FILLED',
                1,1,'EXCHANGE_ORDER:BTCUSDT:100',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """);

        assertEquals(2, f.jdbc().queryForObject("SELECT COUNT(*) FROM quant_order WHERE credential_id=1", Integer.class));
        assertEquals(1, f.jdbc().queryForObject("SELECT COUNT(*) FROM quant_order WHERE exchange_order_id=99", Integer.class));
        assertEquals(1, f.jdbc().queryForObject("SELECT COUNT(*) FROM quant_order WHERE exchange_order_id=100", Integer.class));
    }

    @Test
    void snapshotDoesNotClaimAnAlreadyBoundClientOrderId() {
        QuantOrderMapper mapper = mock(QuantOrderMapper.class);
        when(mapper.selectOne(any())).thenReturn(null, null);
        when(mapper.insert(any(QuantOrder.class))).thenAnswer(invocation -> {
            QuantOrder inserted = invocation.getArgument(0);
            inserted.setId(2L);
            return 1;
        });
        var createTime = java.time.Instant.parse("2026-10-07T15:51:00Z");
        var snapshot = new org.dromara.quant.exchange.ExchangeGateway.OrderSnapshot(
            "BTCUSDT", 100L, "autoclose-same-client-id", "SELL", "LIMIT", "FILLED",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, java.time.Instant.now(),
            BigDecimal.ONE, "SHORT", false, createTime, false);

        var persisted = new OrderLedgerService(mapper).syncSnapshot(1L, "BTCUSDT", snapshot);

        assertEquals(2L, persisted.getId());
        assertEquals(100L, persisted.getExchangeOrderId());
        assertEquals("autoclose-same-client-id", persisted.getClientOrderId());
        assertEquals("EXCHANGE_ORDER:BTCUSDT:100", persisted.getIdempotencyKey());
        ArgumentCaptor<LambdaQueryWrapper<QuantOrder>> queries = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(mapper, times(2)).selectOne(queries.capture());
        assertTrue(queries.getAllValues().get(1).getSqlSegment().contains("exchange_order_id IS NULL"));
    }

    @Test
    void existingOrderSnapshotBackfillsMissingExchangeCreationTime() {
        QuantOrderMapper mapper = mock(QuantOrderMapper.class);
        QuantOrder existing = new QuantOrder();
        existing.setId(1L);
        existing.setCredentialId(1L);
        existing.setSymbol("BTCUSDT");
        existing.setExchangeOrderId(99L);
        existing.setClientOrderId("cid-99");
        existing.setSide("BUY");
        existing.setPositionSide("BOTH");
        existing.setReduceOnly(false);
        existing.setClosePosition(false);
        when(mapper.selectOne(any())).thenReturn(existing);
        when(mapper.mergeExchangeFactIfMonotonic(any(QuantOrder.class))).thenReturn(1);
        var createTime = java.time.Instant.parse("2026-10-07T15:51:00Z");
        var snapshot = new org.dromara.quant.exchange.ExchangeGateway.OrderSnapshot(
            "BTCUSDT", 99L, "cid-99", "BUY", "LIMIT", "PARTIALLY_FILLED",
            BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("0.7"), java.time.Instant.now(),
            BigDecimal.ONE, "BOTH", false, createTime, false);

        var persisted = new OrderLedgerService(mapper).syncSnapshot(1L, "BTCUSDT", snapshot);

        assertEquals(1L, persisted.getId());
        assertEquals(LocalDateTime.ofInstant(createTime, java.time.ZoneOffset.UTC), persisted.getExchangeCreatedAt());
        verify(mapper).mergeExchangeFactIfMonotonic(any(QuantOrder.class));
    }

    @Test
    void staleNewFactCannotDecreasePartiallyFilledQuantity() throws Exception {
        var f = fixture();
        assertEquals(0, f.mapper().mergeExchangeFactIfMonotonic(fact("NEW", "0")));
        assertEquals("PARTIALLY_FILLED", f.jdbc().queryForObject("SELECT status FROM quant_order WHERE id=1", String.class));
        assertEquals(0, new BigDecimal("0.7").compareTo(f.jdbc().queryForObject("SELECT executed_quantity FROM quant_order WHERE id=1", BigDecimal.class)));
    }

    @Test
    void terminalCancellationAfterPartialFillIsPermanent() throws Exception {
        var f = fixture();
        assertEquals(1, f.mapper().mergeExchangeFactIfMonotonic(fact("CANCELED", "0.7")));
        assertEquals(0, f.mapper().mergeExchangeFactIfMonotonic(fact("NEW", "0.7")));
        assertEquals(0, f.mapper().mergeExchangeFactIfMonotonic(fact("PARTIALLY_FILLED", "0.7")));
        assertEquals("CANCELED", f.jdbc().queryForObject("SELECT status FROM quant_order", String.class));
    }

    @Test
    void newerPartialFillCanIncreaseQuantityButNotDecreaseIt() throws Exception {
        var f = fixture();
        assertEquals(1, f.mapper().mergeExchangeFactIfMonotonic(fact("PARTIALLY_FILLED", "0.9")));
        assertEquals(0, f.mapper().mergeExchangeFactIfMonotonic(fact("PARTIALLY_FILLED", "0.8")));
        assertEquals(0, new BigDecimal("0.9").compareTo(f.jdbc().queryForObject("SELECT executed_quantity FROM quant_order", BigDecimal.class)));
    }

    @Test
    void strategyOrderIdentityCannotBeReassignedByAnotherReconciler() throws Exception {
        var f = fixture();
        var other = fact("FILLED", "1");
        other.setStrategyInstanceId(21L);
        assertEquals(0, f.mapper().mergeExchangeFactIfMonotonic(other));
        var wrongExchange = fact("FILLED", "1");
        wrongExchange.setExchangeOrderId(100L);
        assertEquals(0, f.mapper().mergeExchangeFactIfMonotonic(wrongExchange));
        assertEquals(20L, f.jdbc().queryForObject("SELECT strategy_instance_id FROM quant_order", Long.class));
    }

    @Test
    void acceptedOpeningMetadataIsMergedOnceAndNotClearedByLaterSnapshots() throws Exception {
        var f = fixture();
        var accepted = fact("PARTIALLY_FILLED", "0.8");
        accepted.setLeverageSnapshot(5);
        accepted.setPriceTickSizeSnapshot(new BigDecimal("0.001"));
        assertEquals(1, f.mapper().mergeExchangeFactIfMonotonic(accepted));
        assertEquals(1, f.mapper().mergeExchangeFactIfMonotonic(fact("FILLED", "1")));
        assertEquals(5, f.jdbc().queryForObject("SELECT leverage_snapshot FROM quant_order WHERE id=1", Integer.class));
        assertEquals(0, new BigDecimal("0.001").compareTo(f.jdbc().queryForObject("SELECT price_tick_size_snapshot FROM quant_order WHERE id=1", BigDecimal.class)));
    }

    @Test
    void postFillBalanceSnapshotUsesDatabaseThrottleAndPersistsObservedTime() throws Exception {
        var f = fixture();
        var requestedAt = LocalDateTime.now();
        assertEquals(1, f.mapper().claimPostFillBalanceSnapshot(1L, requestedAt, requestedAt.minusSeconds(1)));
        assertEquals(0, f.mapper().claimPostFillBalanceSnapshot(1L, requestedAt.plusSeconds(10), requestedAt.minusSeconds(1)));
        f.jdbc().update("UPDATE quant_order SET post_fill_balance_requested_at=TIMESTAMPADD(SECOND, -31, CURRENT_TIMESTAMP) WHERE id=1");
        assertEquals(1, f.mapper().claimPostFillBalanceSnapshot(1L, requestedAt.plusSeconds(31), requestedAt.minusSeconds(1)));
        assertEquals(1, f.mapper().savePostFillBalanceSnapshot(1L, new BigDecimal("125.5"), requestedAt.plusSeconds(32)));
        assertEquals(0, new BigDecimal("125.5").compareTo(f.jdbc().queryForObject("SELECT post_fill_wallet_balance FROM quant_order WHERE id=1", BigDecimal.class)));
        f.jdbc().update("UPDATE quant_order SET post_fill_balance_requested_at=TIMESTAMPADD(SECOND, -31, CURRENT_TIMESTAMP) WHERE id=1");
        assertEquals(0, f.mapper().claimPostFillBalanceSnapshot(1L, requestedAt.plusSeconds(33), requestedAt.minusSeconds(1)));
        assertEquals(1, f.mapper().claimPostFillBalanceSnapshot(1L, requestedAt.plusSeconds(34), requestedAt.plusSeconds(33)));
    }

    private record Fixture(QuantOrderMapper mapper, JdbcTemplate jdbc) {
    }
}
