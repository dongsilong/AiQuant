package org.dromara.quant.execution;

import org.apache.ibatis.session.Configuration;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.execution.StrategyPositionRuntimeProjection;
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
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StrategyPositionProjectionTransactionTest {

    @Test
    @Tag("dev")
    void runtimeProjectionFailureRollsBackCycleInventoryAndFillEvent() throws Exception {
        var fixture = fixture();
        var stateMapper = mock(StrategyPositionRuntimeProjection.class);
        when(stateMapper.updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any())).thenThrow(
            new IllegalStateException("runtime state projection failure"));
        var service = new StrategyPositionProjectionService(fixture.mapper(), stateMapper,
            new DataSourceTransactionManager(fixture.dataSource()));

        assertThrows(IllegalStateException.class, () -> service.project(1L, order(), fill(),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN));

        assertEquals(0L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_cycle", Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_fill_event", Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_inventory", Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_instance WHERE fill_projection_trade_time IS NOT NULL", Long.class));
    }

    @Test
    @Tag("integration")
    void allocationAndPositionProjectionRollbackTogetherAndRetryExactlyOnce() throws Exception {
        var fixture = fixture();
        fixture.jdbc().update("UPDATE quant_strategy_instance SET fill_projection_status='READY', fill_projection_verified_through=TIMESTAMP '2026-10-18 00:00:00' WHERE id=4");
        var stateMapper = mock(StrategyPositionRuntimeProjection.class);
        var actualProjector = new StrategyPositionProjectionService(fixture.mapper(), stateMapper,
            new DataSourceTransactionManager(fixture.dataSource()));
        var projector = mock(StrategyPositionProjectionService.class);
        doAnswer(invocation -> actualProjector.projectLive(invocation.getArgument(0), invocation.getArgument(1),
            invocation.getArgument(2), invocation.getArgument(3), invocation.getArgument(4)))
            .when(projector).projectLive(anyLong(), any(), any(), any(), any());
        var allocation = new StrategyFillAllocationService(fixture.allocationMapper(), projector);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(fixture.dataSource()));

        when(stateMapper.updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any()))
            .thenThrow(new IllegalStateException("runtime projection write failed"));

        assertThrows(StrategyFillAllocationService.ProjectionInvariantException.class, () ->
            transaction.executeWithoutResult(status -> {
                fixture.jdbc().update("INSERT INTO quant_strategy_fill_journal (id,credential_id,symbol,exchange_trade_id,attribution_status) VALUES (1,1,'BTCUSDT',101,'CAPTURED')");
                fixture.jdbc().update("INSERT INTO quant_trade (credential_id,symbol,exchange_trade_id,exchange_order_id,quantity,price) VALUES (1,'BTCUSDT',101,202,1,10)");
                allocation.allocate(fill(), order(), 1L);
            }));

        assertEquals(0L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_fill_journal", Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_trade", Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_fill_allocation", Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_cycle", Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_fill_event", Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_inventory", Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_instance WHERE fill_projection_trade_id IS NOT NULL", Long.class));

        reset(stateMapper);
        when(stateMapper.updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(true);
        transaction.executeWithoutResult(status -> {
            fixture.jdbc().update("INSERT INTO quant_strategy_fill_journal (id,credential_id,symbol,exchange_trade_id,attribution_status) VALUES (2,1,'BTCUSDT',101,'CAPTURED')");
            fixture.jdbc().update("INSERT INTO quant_trade (credential_id,symbol,exchange_trade_id,exchange_order_id,quantity,price) VALUES (1,'BTCUSDT',101,202,1,10)");
            allocation.allocate(fill(), order(), 1L);
        });
        transaction.executeWithoutResult(status -> allocation.allocate(fill(), order(), 1L));

        assertEquals(1L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_fill_journal", Long.class));
        assertEquals(1L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_trade", Long.class));
        assertEquals(1L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_fill_allocation", Long.class));
        assertEquals(1L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_cycle", Long.class));
        assertEquals(1L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_fill_event", Long.class));
        assertEquals(1L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_inventory", Long.class));
        assertEquals(0, BigDecimal.ONE.compareTo(fixture.jdbc().queryForObject("SELECT open_quantity FROM quant_strategy_position_inventory", BigDecimal.class)));
        assertEquals(101L, fixture.jdbc().queryForObject("SELECT fill_projection_trade_id FROM quant_strategy_instance WHERE id=4", Long.class));
        verify(stateMapper, times(1)).updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    @Tag("dev")
    void instanceBecomesReadyOnlyAtTheExactCommittedReplayBoundary() throws Exception {
        var fixture = fixture();
        var stateMapper = mock(StrategyPositionRuntimeProjection.class);
        when(stateMapper.updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(true);
        var service = new StrategyPositionProjectionService(fixture.mapper(), stateMapper,
            new DataSourceTransactionManager(fixture.dataSource()));

        service.beginReplay(4L);
        assertEquals("REBUILDING", fixture.jdbc().queryForObject(
            "SELECT fill_projection_status FROM quant_strategy_instance WHERE id=4", String.class));
        assertThrows(IllegalStateException.class, () -> service.completeReplay(4L,
            java.time.LocalDateTime.parse("2026-10-17T00:00:00.123"), 101L,
            java.time.LocalDateTime.parse("2026-10-17T00:00:01.123")));
        assertEquals("REBUILDING", fixture.jdbc().queryForObject(
            "SELECT fill_projection_status FROM quant_strategy_instance WHERE id=4", String.class));

        service.project(1L, order(), fill(), StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN);
        service.completeReplay(4L, java.time.LocalDateTime.parse("2026-10-17T00:00:00.123"), 101L,
            java.time.LocalDateTime.parse("2026-10-18T00:00:00.000"));
        assertEquals("READY", fixture.jdbc().queryForObject(
            "SELECT fill_projection_status FROM quant_strategy_instance WHERE id=4", String.class));
        assertEquals("2026-10-18 00:00:00.0", fixture.jdbc().queryForObject(
            "SELECT CAST(fill_projection_verified_through AS VARCHAR) FROM quant_strategy_instance WHERE id=4", String.class));

        service.beginReplay(4L);
        service.blockReplay(4L);
        assertEquals("BLOCKED", fixture.jdbc().queryForObject(
            "SELECT fill_projection_status FROM quant_strategy_instance WHERE id=4", String.class));
    }

    @Test
    @Tag("dev")
    void unattributedExchangeFillBlocksOnlyInstancesAlreadyCreatedForThatSymbol() throws Exception {
        var fixture = fixture();
        fixture.jdbc().update("""
            INSERT INTO quant_strategy_instance
              (id,credential_id,strategy_symbol_id,created_at,fill_projection_status)
            VALUES (5,1,5,TIMESTAMP '2026-10-18 00:00:00','READY')
            """);
        var service = new StrategyPositionProjectionService(fixture.mapper(), mock(StrategyPositionRuntimeProjection.class),
            new DataSourceTransactionManager(fixture.dataSource()));

        service.blockForUnattributedFill(1L, "btcusdt", java.time.LocalDateTime.parse("2026-10-17T12:00:00"));

        assertEquals("BLOCKED", fixture.jdbc().queryForObject(
            "SELECT fill_projection_status FROM quant_strategy_instance WHERE id=4", String.class));
        assertEquals("READY", fixture.jdbc().queryForObject(
            "SELECT fill_projection_status FROM quant_strategy_instance WHERE id=5", String.class));
    }

    @Test
    @Tag("dev")
    void attributedFillBlocksSiblingInstancesSharingTheSameAccountSymbol() throws Exception {
        var fixture = fixture();
        fixture.jdbc().update("""
            INSERT INTO quant_strategy_instance
              (id,credential_id,strategy_symbol_id,created_at,fill_projection_status)
            VALUES (5,1,5,TIMESTAMP '2026-10-16 00:00:00','READY'),
                   (6,1,5,TIMESTAMP '2026-10-18 00:00:00','READY')
            """);
        var service = new StrategyPositionProjectionService(fixture.mapper(), mock(StrategyPositionRuntimeProjection.class),
            new DataSourceTransactionManager(fixture.dataSource()));

        service.blockSiblingInstancesForStrategyFill(1L, "BTCUSDT",
            java.time.LocalDateTime.parse("2026-10-17T12:00:00"), 4L);

        assertEquals("REBUILDING", fixture.jdbc().queryForObject(
            "SELECT fill_projection_status FROM quant_strategy_instance WHERE id=4", String.class));
        assertEquals("BLOCKED", fixture.jdbc().queryForObject(
            "SELECT fill_projection_status FROM quant_strategy_instance WHERE id=5", String.class));
        assertEquals("READY", fixture.jdbc().queryForObject(
            "SELECT fill_projection_status FROM quant_strategy_instance WHERE id=6", String.class));
    }

    @Test
    @Tag("dev")
    void siblingBlockingLocksAllEligibleInstancesBeforeUpdatingOnlySiblings() throws Exception {
        var fixture = fixture();
        var mapper = mock(StrategyPositionProjectionMapper.class);
        var tradeTime = java.time.LocalDateTime.parse("2026-10-17T12:00:00");
        when(mapper.lockInstancesForSymbol(1L, "BTCUSDT", tradeTime)).thenReturn(List.of(4L, 5L));
        var service = new StrategyPositionProjectionService(mapper, mock(StrategyPositionRuntimeProjection.class),
            new DataSourceTransactionManager(fixture.dataSource()));

        service.blockSiblingInstancesForStrategyFill(1L, "btcusdt", tradeTime, 4L);

        var sequence = inOrder(mapper);
        sequence.verify(mapper).lockInstancesForSymbol(1L, "BTCUSDT", tradeTime);
        sequence.verify(mapper).blockSiblingInstancesForStrategyFill(1L, "BTCUSDT", tradeTime, 4L);
    }

    @Test
    @Tag("dev")
    void liveFillCannotRaceAnInstanceHistoricalRebuild() throws Exception {
        var fixture = fixture();
        var stateMapper = mock(StrategyPositionRuntimeProjection.class);
        var service = new StrategyPositionProjectionService(fixture.mapper(), stateMapper,
            new DataSourceTransactionManager(fixture.dataSource()));

        assertFalse(service.projectLive(1L, order(), fill(),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN));

        assertEquals(0L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_fill_event", Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_inventory", Long.class));
        assertEquals("REBUILDING", fixture.jdbc().queryForObject(
            "SELECT fill_projection_status FROM quant_strategy_instance WHERE id=4", String.class));
    }

    @Test
    @Tag("dev")
    void readyInstanceProjectsNewLiveFillWithoutChangingHistoricalCoverageBoundary() throws Exception {
        var fixture = fixture();
        fixture.jdbc().update("""
            UPDATE quant_strategy_instance
            SET fill_projection_status='READY',
                fill_projection_verified_through=TIMESTAMP '2026-10-16 00:00:00'
            WHERE id=4
            """);
        var stateMapper = mock(StrategyPositionRuntimeProjection.class);
        when(stateMapper.updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(true);
        var service = new StrategyPositionProjectionService(fixture.mapper(), stateMapper,
            new DataSourceTransactionManager(fixture.dataSource()));

        service.projectLive(1L, order(), fill(), StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN);

        assertEquals("READY", fixture.jdbc().queryForObject(
            "SELECT fill_projection_status FROM quant_strategy_instance WHERE id=4", String.class));
        assertEquals(101L, fixture.jdbc().queryForObject(
            "SELECT fill_projection_trade_id FROM quant_strategy_instance WHERE id=4", Long.class));
        assertEquals("2026-10-16 00:00:00.0", fixture.jdbc().queryForObject(
            "SELECT CAST(fill_projection_verified_through AS VARCHAR) FROM quant_strategy_instance WHERE id=4", String.class));
    }

    @Test
    @Tag("dev")
    void olderReplayCannotMoveVerifiedHistoryBoundaryBackwards() throws Exception {
        var fixture = fixture();
        var stateMapper = mock(StrategyPositionRuntimeProjection.class);
        when(stateMapper.updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(true);
        var service = new StrategyPositionProjectionService(fixture.mapper(), stateMapper,
            new DataSourceTransactionManager(fixture.dataSource()));
        var tradeTime = java.time.LocalDateTime.parse("2026-10-17T00:00:00.123");
        var verifiedThrough = java.time.LocalDateTime.parse("2026-10-18T00:00:00.000");

        service.beginReplay(4L);
        service.project(1L, order(), fill(), StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN);
        service.completeReplay(4L, tradeTime, 101L, verifiedThrough);
        service.beginReplay(4L);

        assertThrows(IllegalStateException.class,
            () -> service.completeReplay(4L, tradeTime, 101L, tradeTime));

        assertEquals("REBUILDING", fixture.jdbc().queryForObject(
            "SELECT fill_projection_status FROM quant_strategy_instance WHERE id=4", String.class));
        assertEquals("2026-10-18 00:00:00.0", fixture.jdbc().queryForObject(
            "SELECT CAST(fill_projection_verified_through AS VARCHAR) FROM quant_strategy_instance WHERE id=4", String.class));
    }

    @Test
    @Tag("dev")
    void replayOfCommittedFillDoesNotApplyInventoryOrRuntimeProjectionTwice() throws Exception {
        var fixture = fixture();
        var stateMapper = mock(StrategyPositionRuntimeProjection.class);
        when(stateMapper.updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(true);
        var service = new StrategyPositionProjectionService(fixture.mapper(), stateMapper,
            new DataSourceTransactionManager(fixture.dataSource()));

        service.project(1L, order(), fill(), StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN);
        service.project(1L, order(), fill(), StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN);

        assertEquals(1L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_cycle", Long.class));
        assertEquals(1L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_fill_event", Long.class));
        assertEquals(1L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_inventory", Long.class));
        assertEquals(0, new BigDecimal("1").compareTo(fixture.jdbc().queryForObject(
            "SELECT open_quantity FROM quant_strategy_position_inventory", BigDecimal.class)));
        verify(stateMapper, times(1)).updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any());
        assertEquals(1L, fixture.jdbc().queryForObject("SELECT fill_projection_trade_id FROM quant_strategy_instance WHERE id=4", Long.class));
        assertEquals("2026-10-17 00:00:00.123", fixture.jdbc().queryForObject(
            "SELECT CAST(fill_projection_trade_time AS VARCHAR) FROM quant_strategy_instance WHERE id=4", String.class));
    }

    @Test
    @Tag("dev")
    void instanceCursorOrdersLongAndShortFillsTogether() throws Exception {
        var fixture = fixture();
        var stateMapper = mock(StrategyPositionRuntimeProjection.class);
        when(stateMapper.updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(true);
        var service = new StrategyPositionProjectionService(fixture.mapper(), stateMapper,
            new DataSourceTransactionManager(fixture.dataSource()));

        service.project(1L, order(), fill(), StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN);
        fixture.jdbc().update("""
            INSERT INTO quant_strategy_order_intent
              (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,position_side,
               fill_role,position_cycle_key,exchange_side,client_order_id)
            VALUES (1,'BTCUSDT',206,3,4,'SHORT','OPEN','short-cycle-206','SELL','client-206')
            """);
        var shortOrder = order(206L, "client-206", "SELL", false);
        shortOrder.setPositionSide("SHORT");
        var shortFill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 102L, 206L, "SELL", BigDecimal.ONE, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse("2026-10-17T00:00:01.123Z"), "USDT", "SHORT");

        service.project(1L, shortOrder, shortFill, StrategyPositionAccounting.PositionSide.SHORT, StrategyPositionAccounting.Role.OPEN);

        assertEquals(2L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_inventory", Long.class));
        assertEquals(102L, fixture.jdbc().queryForObject("SELECT fill_projection_trade_id FROM quant_strategy_instance WHERE id=4", Long.class));
        verify(stateMapper, times(2)).updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    @Tag("dev")
    void newCycleCanUseDifferentCommissionAssetAfterPreviousCycleCloses() throws Exception {
        var fixture = fixture();
        var stateMapper = mock(StrategyPositionRuntimeProjection.class);
        when(stateMapper.updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(true);
        var service = new StrategyPositionProjectionService(fixture.mapper(), stateMapper,
            new DataSourceTransactionManager(fixture.dataSource()));

        service.project(1L, order(), fill(), StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN);

        fixture.jdbc().update("""
            INSERT INTO quant_strategy_order_intent
              (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,position_side,
               fill_role,position_cycle_key,exchange_side,client_order_id)
            VALUES (1,'BTCUSDT',203,3,4,'LONG','CLOSE','cycle-202','SELL','client-203')
            """);
        service.project(1L, order(203L, "client-203", "SELL", true),
            fill(102L, 203L, "SELL", BigDecimal.ONE, "USDT", "2026-10-17T00:00:01.123Z"),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.CLOSE);

        fixture.jdbc().update("""
            INSERT INTO quant_strategy_order_intent
              (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,position_side,
               fill_role,position_cycle_key,exchange_side,client_order_id)
            VALUES (1,'BTCUSDT',204,3,4,'LONG','OPEN','cycle-204','BUY','client-204')
            """);
        service.project(1L, order(204L, "client-204", "BUY", false),
            fill(103L, 204L, "BUY", new BigDecimal("2"), "BNB", "2026-10-17T00:00:02.123Z"),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN);

        assertEquals(2L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_cycle", Long.class));
        assertEquals(3L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_fill_event", Long.class));
        assertEquals(0, new BigDecimal("2").compareTo(fixture.jdbc().queryForObject(
            "SELECT open_quantity FROM quant_strategy_position_inventory", BigDecimal.class)));
        assertEquals("BNB", fixture.jdbc().queryForObject(
            "SELECT commission_asset FROM quant_strategy_position_inventory", String.class));
        assertEquals(2L, fixture.jdbc().queryForObject(
            "SELECT cycle_number FROM quant_strategy_position_inventory", Long.class));
        assertEquals("cycle-204", fixture.jdbc().queryForObject(
            "SELECT position_cycle_key FROM quant_strategy_position_cycle WHERE closed_at IS NULL", String.class));
        verify(stateMapper, times(3)).updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    @Tag("dev")
    void sameOpenCycleStillRejectsMixedCommissionAssets() throws Exception {
        var fixture = fixture();
        var stateMapper = mock(StrategyPositionRuntimeProjection.class);
        when(stateMapper.updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(true);
        var service = new StrategyPositionProjectionService(fixture.mapper(), stateMapper,
            new DataSourceTransactionManager(fixture.dataSource()));

        service.project(1L, order(), fill(), StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN);
        fixture.jdbc().update("""
            INSERT INTO quant_strategy_order_intent
              (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,position_side,
               fill_role,position_cycle_key,exchange_side,client_order_id)
            VALUES (1,'BTCUSDT',205,3,4,'LONG','OPEN','cycle-202','BUY','client-205')
            """);

        assertThrows(IllegalStateException.class, () -> service.project(1L, order(205L, "client-205", "BUY", false),
            fill(104L, 205L, "BUY", new BigDecimal("0.5"), "BNB", "2026-10-17T00:00:01.123Z"),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN));

        assertEquals(1L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_fill_event", Long.class));
        assertEquals(0, BigDecimal.ONE.compareTo(fixture.jdbc().queryForObject(
            "SELECT open_quantity FROM quant_strategy_position_inventory", BigDecimal.class)));
        assertEquals("USDT", fixture.jdbc().queryForObject(
            "SELECT commission_asset FROM quant_strategy_position_inventory", String.class));
        verify(stateMapper, times(1)).updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    @Tag("dev")
    void historicalReplayAcrossMultipleCyclesSynchronizesRuntimeOnlyAfterLatestCycle() throws Exception {
        var fixture = fixture();
        fixture.jdbc().update("""
            INSERT INTO quant_strategy_order_intent
              (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,position_side,
               fill_role,position_cycle_key,exchange_side,client_order_id)
            VALUES (1,'BTCUSDT',203,3,4,'LONG','CLOSE','cycle-202','SELL','client-203'),
                   (1,'BTCUSDT',204,3,4,'LONG','OPEN','cycle-204','BUY','client-204')
            """);
        var stateMapper = mock(StrategyPositionRuntimeProjection.class);
        when(stateMapper.updateFillProjection(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(true);
        var service = new StrategyPositionProjectionService(fixture.mapper(), stateMapper,
            new DataSourceTransactionManager(fixture.dataSource()));

        service.beginReplay(4L);
        service.projectHistorical(1L, order(), fill(), StrategyPositionAccounting.PositionSide.LONG,
            StrategyPositionAccounting.Role.OPEN, false);
        service.projectHistorical(1L, order(203L, "client-203", "SELL", true),
            fill(102L, 203L, "SELL", BigDecimal.ONE, "USDT", "2026-10-17T00:00:01.123Z"),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.CLOSE, false);
        service.projectHistorical(1L, order(204L, "client-204", "BUY", false),
            fill(103L, 204L, "BUY", BigDecimal.ONE, "USDT", "2026-10-17T00:00:02.123Z"),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN, true);
        service.completeReplay(4L, java.time.LocalDateTime.parse("2026-10-17T00:00:02.123"), 103L,
            java.time.LocalDateTime.parse("2026-10-18T00:00:00.000"));

        // A restarted bootstrap replays immutable fills idempotently and still synchronizes only the latest cycle.
        service.beginReplay(4L);
        service.projectHistorical(1L, order(), fill(), StrategyPositionAccounting.PositionSide.LONG,
            StrategyPositionAccounting.Role.OPEN, false);
        service.projectHistorical(1L, order(203L, "client-203", "SELL", true),
            fill(102L, 203L, "SELL", BigDecimal.ONE, "USDT", "2026-10-17T00:00:01.123Z"),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.CLOSE, false);
        service.projectHistorical(1L, order(204L, "client-204", "BUY", false),
            fill(103L, 204L, "BUY", BigDecimal.ONE, "USDT", "2026-10-17T00:00:02.123Z"),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN, true);
        service.completeReplay(4L, java.time.LocalDateTime.parse("2026-10-17T00:00:02.123"), 103L,
            java.time.LocalDateTime.parse("2026-10-18T00:00:00.000"));

        assertEquals(2L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_cycle", Long.class));
        assertEquals(3L, fixture.jdbc().queryForObject("SELECT COUNT(*) FROM quant_strategy_position_fill_event", Long.class));
        assertEquals(0, BigDecimal.ONE.compareTo(fixture.jdbc().queryForObject(
            "SELECT open_quantity FROM quant_strategy_position_inventory", BigDecimal.class)));
        assertEquals(2L, fixture.jdbc().queryForObject(
            "SELECT cycle_number FROM quant_strategy_position_inventory", Long.class));
        verify(stateMapper, times(2)).updateFillProjection(eq(4L), eq("LONG"), eq("cycle-204"),
            eq(BigDecimal.ONE), eq(BigDecimal.TEN), eq(BigDecimal.ZERO));
    }

    private static Fixture fixture() throws Exception {
        var dataSource = new DriverManagerDataSource(
            "jdbc:h2:mem:position_projection_tx_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE ALIAS UTC_TIMESTAMP AS " + "$".repeat(2)
            + " java.time.LocalDateTime utcTimestamp(Integer... precision) { return java.time.LocalDateTime.ofInstant(java.time.Instant.now(), java.time.ZoneOffset.UTC); } " + "$".repeat(2));
        jdbc.execute("""
            CREATE TABLE quant_strategy_instance (
              id BIGINT PRIMARY KEY, credential_id BIGINT, strategy_symbol_id BIGINT, created_at TIMESTAMP,
              fill_projection_status VARCHAR(16) NOT NULL,
              fill_projection_trade_time TIMESTAMP, fill_projection_trade_id BIGINT,
              fill_projection_verified_through TIMESTAMP)
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_instance
              (id,credential_id,strategy_symbol_id,created_at,fill_projection_status)
            VALUES (4,1,5,TIMESTAMP '2026-10-16 00:00:00','REBUILDING')
            """);
        jdbc.execute("CREATE TABLE quant_strategy_symbol (id BIGINT PRIMARY KEY, symbol_id BIGINT NOT NULL)");
        jdbc.execute("CREATE TABLE quant_symbol (id BIGINT PRIMARY KEY, symbol VARCHAR(32) NOT NULL)");
        jdbc.update("INSERT INTO quant_strategy_symbol (id,symbol_id) VALUES (5,6)");
        jdbc.update("INSERT INTO quant_symbol (id,symbol) VALUES (6,'BTCUSDT')");
        jdbc.execute("""
            CREATE TABLE quant_strategy_order_intent (
              credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL, exchange_order_id BIGINT NOT NULL,
              strategy_id BIGINT NOT NULL, strategy_instance_id BIGINT NOT NULL, position_side VARCHAR(8) NOT NULL,
              fill_role VARCHAR(8) NOT NULL, position_cycle_key VARCHAR(64) NOT NULL,
              exchange_side VARCHAR(8) NOT NULL, client_order_id VARCHAR(64) NOT NULL,
              PRIMARY KEY(credential_id, symbol, exchange_order_id))
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_allocation (
              credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL, exchange_trade_id BIGINT NOT NULL,
              exchange_order_id BIGINT NOT NULL, strategy_id BIGINT NOT NULL, strategy_instance_id BIGINT NOT NULL,
              side VARCHAR(8) NOT NULL, allocated_qty DECIMAL(38,16) NOT NULL, allocated_price DECIMAL(38,16) NOT NULL,
              allocated_fee DECIMAL(38,16) NOT NULL, allocated_fee_asset VARCHAR(20) NOT NULL,
              realized_pnl DECIMAL(38,16) NOT NULL, trade_time TIMESTAMP NOT NULL, created_at TIMESTAMP,
              PRIMARY KEY(credential_id,symbol,exchange_trade_id))
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_journal (
              id BIGINT PRIMARY KEY, credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              exchange_trade_id BIGINT NOT NULL, attribution_status VARCHAR(24) NOT NULL)
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade (
              credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL, exchange_trade_id BIGINT NOT NULL,
              exchange_order_id BIGINT NOT NULL, quantity DECIMAL(38,16), price DECIMAL(38,16),
              PRIMARY KEY(credential_id,symbol,exchange_trade_id))
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_position_inventory (
              credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL, strategy_instance_id BIGINT NOT NULL,
              position_side VARCHAR(8) NOT NULL, strategy_id BIGINT NOT NULL,
              open_quantity DECIMAL(38,16) NOT NULL DEFAULT 0, cost_basis DECIMAL(38,16) NOT NULL DEFAULT 0,
              realized_pnl DECIMAL(38,16) NOT NULL DEFAULT 0, commissions DECIMAL(38,16) NOT NULL DEFAULT 0,
              commission_asset VARCHAR(20), cycle_number BIGINT NOT NULL DEFAULT 0, cycle_id BIGINT,
              last_trade_time TIMESTAMP, last_trade_id BIGINT, updated_at TIMESTAMP,
              PRIMARY KEY(credential_id, symbol, strategy_instance_id, position_side))
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_position_cycle (
              id BIGINT PRIMARY KEY, credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              strategy_instance_id BIGINT NOT NULL, position_side VARCHAR(8) NOT NULL,
              cycle_number BIGINT NOT NULL, position_cycle_key VARCHAR(64) NOT NULL,
              opened_at TIMESTAMP NOT NULL, closed_at TIMESTAMP)
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_position_fill_event (
              id BIGINT PRIMARY KEY, credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
              strategy_id BIGINT NOT NULL, strategy_instance_id BIGINT NOT NULL, cycle_id BIGINT NOT NULL,
              exchange_trade_id BIGINT NOT NULL, exchange_order_id BIGINT NOT NULL, position_side VARCHAR(8) NOT NULL,
              fill_role VARCHAR(8) NOT NULL, position_cycle_key VARCHAR(64) NOT NULL, exchange_side VARCHAR(8) NOT NULL,
              quantity DECIMAL(38,16) NOT NULL, fill_price DECIMAL(38,16) NOT NULL,
              commission DECIMAL(38,16) NOT NULL, commission_asset VARCHAR(20) NOT NULL,
              realized_pnl DECIMAL(38,16) NOT NULL, trade_time TIMESTAMP NOT NULL,
              UNIQUE(credential_id, symbol, exchange_trade_id))
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent
              (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,position_side,
               fill_role,position_cycle_key,exchange_side,client_order_id)
            VALUES (1,'BTCUSDT',202,3,4,'LONG','OPEN','cycle-202','BUY','client-202')
            """);

        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(new Configuration());
        var resolver = new PathMatchingResourcePatternResolver();
        factory.setMapperLocations(
            resolver.getResource("classpath:mapper/quant/StrategyPositionProjectionMapper.xml"),
            resolver.getResource("classpath:mapper/quant/StrategyFillAllocationMapper.xml"));
        var session = new SqlSessionTemplate(factory.getObject());
        return new Fixture(dataSource, jdbc, session.getMapper(StrategyPositionProjectionMapper.class),
            session.getMapper(StrategyFillAllocationMapper.class));
    }

    private static QuantOrder order() {
        return order(202L, "client-202", "BUY", false);
    }

    private static QuantOrder order(Long exchangeOrderId, String clientOrderId, String side, boolean reduceOnly) {
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(exchangeOrderId);
        order.setStrategyId(3L);
        order.setStrategyInstanceId(4L);
        order.setClientOrderId(clientOrderId);
        order.setSide(side);
        order.setPositionSide("LONG");
        order.setReduceOnly(reduceOnly);
        return order;
    }

    private static ExchangeGateway.TradeSnapshot fill() {
        return fill(101L, 202L, "BUY", BigDecimal.ONE, "USDT", "2026-10-17T00:00:00.123Z");
    }

    private static ExchangeGateway.TradeSnapshot fill(Long tradeId, Long orderId, String side, BigDecimal quantity,
                                                       String feeAsset, String time) {
        return new ExchangeGateway.TradeSnapshot("BTCUSDT", tradeId, orderId, side, quantity, BigDecimal.TEN,
            new BigDecimal("0.01"), BigDecimal.ZERO, Instant.parse(time), feeAsset, "LONG");
    }

    private record Fixture(DriverManagerDataSource dataSource, JdbcTemplate jdbc, StrategyPositionProjectionMapper mapper, StrategyFillAllocationMapper allocationMapper) {
    }
}
