package org.dromara.quant.strategy.dualhedge.hedge.service;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.core.io.ClassPathResource;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgePositionStateMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class QuantStrategyHedgeRecoveryTransactionMySqlIntegrationTest {
    private static final long ROUND_ID = 998877665544332821L;
    private static final long ORDER_ID = 998877665544332822L;
    private static final long POSITION_ID = 998877665544332823L;
    private static final long STRATEGY_ID = 998877665544332824L;
    private static final long INSTANCE_ID = 998877665544332825L;
    private static final long CREDENTIAL_ID = 998877665544332826L;
    private static final String SYMBOL = "TXROLLBACKBTC";
    private static final String IDEMPOTENCY_KEY = "hedge-recovery-tx-998877665544332821";
    private static final String CLIENT_ORDER_ID = "hedge-recovery-client-998877665544332821";
    private static final long SHORT_ORDER_ID = 998877665544332827L;
    private static final long SHORT_POSITION_ID = 998877665544332828L;
    private static final String SHORT_IDEMPOTENCY_KEY = "hedge-recovery-short-998877665544332821";
    private static final String SHORT_CLIENT_ORDER_ID = "hedge-recovery-short-client-998877665544332821";

    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private QuantStrategyHedgeRoundMapper roundMapper;
    private QuantStrategyHedgeExecutionLinkService executionLink;
    private ExecutionRecordService executionRecordService;
    private StrategyFillAllocationMapper allocationMapper;
    private StrategyPositionStateService positionStateService;
    private DualHedgePositionStateService hedgePositionStateService;
    private QuantOrderMapper orderMapper;
    private QuantPositionMapper positionMapper;
    private QuantSymbolMapper symbolMapper;
    private QuantPosition longSnapshot;
    private QuantPosition shortSnapshot;
    private QuantOrder order;
    private QuantStrategyPositionState positionState;
    private QuantStrategyHedgeRoundService roundService;
    private QuantStrategyHedgePositionLinkService positionLink;
    private QuantExecutionRecord execution;
    private QuantStrategyHedgeRecoveryService service;

    @BeforeEach
    void setUp() {
        var mysql = new DriverManagerDataSource();
        mysql.setDriverClassName("com.mysql.cj.jdbc.Driver");
        mysql.setUrl(System.getenv("QUANT_MYSQL_URL"));
        mysql.setUsername(System.getenv("QUANT_MYSQL_USER"));
        mysql.setPassword(System.getenv("QUANT_MYSQL_PASSWORD"));
        dataSource = mysql;
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM quant_strategy_hedge_round WHERE id=?", ROUND_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_hedge_round
                (id, hedge_round_key, strategy_id, instance_id, credential_id, symbol,
                 entry_kline_open_time, status, entry_equity_snapshot, long_leg_status,
                 short_leg_status, long_idempotency_key, short_idempotency_key,
                 long_client_order_id, short_client_order_id,
                 created_at, updated_at, version)
            VALUES (?, ?, ?, ?, ?, ?, ?, 'DEGRADED', 1000, 'UNKNOWN', 'FAILED', ?, ?, ?, ?,
                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), 0)
            """, ROUND_ID, "99887766-5544-3328-2182-000000000001", STRATEGY_ID, INSTANCE_ID,
            CREDENTIAL_ID, SYMBOL, LocalDateTime.of(2026, 12, 9, 10, 0), IDEMPOTENCY_KEY,
            SHORT_IDEMPOTENCY_KEY, CLIENT_ORDER_ID, SHORT_CLIENT_ORDER_ID);

        roundMapper = mock(QuantStrategyHedgeRoundMapper.class);
        when(roundMapper.selectById(eq(ROUND_ID))).thenAnswer(invocation -> selectRound(""));
        when(roundMapper.findByIdForUpdate(eq(ROUND_ID))).thenAnswer(invocation -> selectRound("FOR UPDATE"));

        when(roundMapper.attachLongExecutionOrder(anyLong(), anyLong(), anyString(), anyString(), anyInt(), any()))
            .thenAnswer(invocation -> jdbc.update("""
                UPDATE quant_strategy_hedge_round
                SET long_order_id=?, version=version+1, updated_at=?
                WHERE id=? AND version=? AND long_idempotency_key=? AND long_client_order_id=?
                  AND long_order_id IS NULL
                  AND long_leg_status IN ('DISPATCHING', 'ACCEPTED', 'PARTIALLY_FILLED', 'OPEN', 'UNKNOWN')
                """, invocation.getArgument(1), invocation.getArgument(5), invocation.getArgument(0),
                invocation.getArgument(4), invocation.getArgument(2), invocation.getArgument(3)));

        when(roundMapper.recoverLongLegOpen(anyLong(), anyLong(), anyInt(), any()))
            .thenAnswer(invocation -> jdbc.update("""
                UPDATE quant_strategy_hedge_round
                SET long_leg_status='OPEN',
                    status='DEGRADED',
                    version=version+1, updated_at=?
                WHERE id=? AND version=? AND status IN ('OPENING', 'DEGRADED')
                  AND long_leg_status='UNKNOWN' AND long_order_id=?
                """, invocation.getArgument(3), invocation.getArgument(0),
                invocation.getArgument(2), invocation.getArgument(1)));

        when(roundMapper.attachLongPosition(anyLong(), anyLong(), anyLong(), anyInt(), any()))
            .thenAnswer(invocation -> jdbc.update("""
                UPDATE quant_strategy_hedge_round
                SET long_position_id=?, version=version+1, updated_at=?
                WHERE id=? AND version=? AND long_order_id=? AND long_leg_status='OPEN'
                  AND long_position_id IS NULL
                """, invocation.getArgument(1), invocation.getArgument(4), invocation.getArgument(0),
                invocation.getArgument(3), invocation.getArgument(2)));
        when(roundMapper.attachShortExecutionOrder(anyLong(), anyLong(), anyString(), anyString(), anyInt(), any()))
            .thenAnswer(invocation -> jdbc.update("""
                UPDATE quant_strategy_hedge_round
                SET short_order_id=?, version=version+1, updated_at=?
                WHERE id=? AND version=? AND short_idempotency_key=? AND short_client_order_id=?
                  AND short_order_id IS NULL
                  AND short_leg_status IN ('DISPATCHING', 'ACCEPTED', 'PARTIALLY_FILLED', 'OPEN', 'UNKNOWN')
                """, invocation.getArgument(1), invocation.getArgument(5), invocation.getArgument(0),
                invocation.getArgument(4), invocation.getArgument(2), invocation.getArgument(3)));
        when(roundMapper.recoverShortLegOpen(anyLong(), anyLong(), anyInt(), any()))
            .thenAnswer(invocation -> jdbc.update("""
                UPDATE quant_strategy_hedge_round
                SET short_leg_status='OPEN',
                    status='DEGRADED',
                    version=version+1, updated_at=?
                WHERE id=? AND version=? AND status IN ('OPENING', 'DEGRADED')
                  AND short_leg_status='UNKNOWN' AND short_order_id=?
                """, invocation.getArgument(3), invocation.getArgument(0),
                invocation.getArgument(2), invocation.getArgument(1)));
        when(roundMapper.attachShortPosition(anyLong(), anyLong(), anyLong(), anyInt(), any()))
            .thenAnswer(invocation -> jdbc.update("""
                UPDATE quant_strategy_hedge_round
                SET short_position_id=?, version=version+1, updated_at=?
                WHERE id=? AND version=? AND short_order_id=? AND short_leg_status='OPEN'
                  AND short_position_id IS NULL
                """, invocation.getArgument(1), invocation.getArgument(4), invocation.getArgument(0),
                invocation.getArgument(3), invocation.getArgument(2)));

        execution = new QuantExecutionRecord();
        execution.setCredentialId(CREDENTIAL_ID);
        execution.setStrategyId(STRATEGY_ID);
        execution.setStrategyInstanceId(INSTANCE_ID);
        execution.setSymbol(SYMBOL);
        execution.setIdempotencyKey(IDEMPOTENCY_KEY);
        execution.setOperationType("OPEN");
        execution.setClientOrderId(CLIENT_ORDER_ID);
        execution.setExchangeOrderId(ORDER_ID);
        execution.setExecutionStatus("RECOVERED");
        execution.setExchangeOrderStatus("FILLED");

        executionRecordService = mock(ExecutionRecordService.class);
        when(executionRecordService.find(CREDENTIAL_ID, IDEMPOTENCY_KEY)).thenReturn(execution);
        executionLink = new QuantStrategyHedgeExecutionLinkService(roundMapper, executionRecordService);

        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), ""), QuantOrder.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), ""), QuantPosition.class);
        positionMapper = mock(QuantPositionMapper.class);
        longSnapshot = positionSnapshot(POSITION_ID, "LONG");
        shortSnapshot = positionSnapshot(SHORT_POSITION_ID, "SHORT");
        when(positionMapper.selectOne(any())).thenReturn(longSnapshot);
        symbolMapper = mock(QuantSymbolMapper.class);
        var symbol = new QuantSymbol();
        symbol.setSymbol(SYMBOL);
        symbol.setStatus("0");
        symbol.setExchangeStatus("TRADING");
        symbol.setMarketQuantityStep(new BigDecimal("0.01"));
        when(symbolMapper.selectOne(any())).thenReturn(symbol);
        orderMapper = mock(QuantOrderMapper.class);
        order = new QuantOrder();
        order.setCredentialId(CREDENTIAL_ID);
        order.setStrategyId(STRATEGY_ID);
        order.setStrategyInstanceId(INSTANCE_ID);
        order.setSymbol(SYMBOL);
        order.setExchangeOrderId(ORDER_ID);
        order.setClientOrderId(CLIENT_ORDER_ID);
        order.setStatus("FILLED");
        order.setExecutedQuantity(new BigDecimal("1.25"));
        when(orderMapper.selectOne(any())).thenReturn(order);

        positionStateService = mock(StrategyPositionStateService.class);
        hedgePositionStateService = mock(DualHedgePositionStateService.class);
        positionState = new QuantStrategyPositionState();
        positionState.setInstanceId(INSTANCE_ID);
        positionState.setLegKey("LONG");
        positionState.setPositionId(POSITION_ID);
        positionState.setPositionCycleKey("cycle-998877665544332821");
        positionState.setDirection("LONG");
        positionState.setStatus("OPEN");
        positionState.setPositionQty(new BigDecimal("1.25"));
        positionState.setEntryPrice(new BigDecimal("100"));
        when(positionStateService.findByInstanceForUpdate(INSTANCE_ID, "LONG")).thenReturn(positionState);

        allocationMapper = mock(StrategyFillAllocationMapper.class);
        when(allocationMapper.findAllocationsByOrder(CREDENTIAL_ID, SYMBOL, ORDER_ID)).thenReturn(List.of(Map.of(
            "credential_id", CREDENTIAL_ID,
            "symbol", SYMBOL,
            "exchange_order_id", ORDER_ID,
            "strategy_id", STRATEGY_ID,
            "strategy_instance_id", INSTANCE_ID,
            "position_side", "LONG",
            "fill_role", "OPEN",
            "position_cycle_key", "cycle-998877665544332821",
            "allocated_qty", new BigDecimal("1.25"))));
        var credentialMapper = mock(QuantCredentialMapper.class);
        positionLink = new QuantStrategyHedgePositionLinkService(
            roundMapper, positionStateService, hedgePositionStateService, allocationMapper, orderMapper,
            positionMapper, symbolMapper, credentialMapper);

        roundService = mock(QuantStrategyHedgeRoundService.class);
        service = transactionalProxy(new QuantStrategyHedgeRecoveryService(
            roundMapper, executionLink, roundService, positionLink, mock(QuantStrategyMapper.class),
            credentialMapper, mock(StrategyTradeNotificationCapability.class)));
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM quant_strategy_hedge_round WHERE id=?", ROUND_ID);
    }

    @Test
    void rollsBackOrderAndLegWritesWhenPositionBindingFailsThenRetriesWithSameIdentity() {
        var attempts = new AtomicInteger();
        doAnswer(invocation -> {
            int updated = jdbc.update("""
                UPDATE quant_strategy_hedge_round
                SET long_position_id=?, version=version+1, updated_at=?
                WHERE id=? AND version=? AND long_order_id=? AND long_leg_status='OPEN'
                  AND long_position_id IS NULL
                """, invocation.getArgument(1), invocation.getArgument(4), invocation.getArgument(0),
                invocation.getArgument(3), invocation.getArgument(2));
            if (attempts.getAndIncrement() == 0) {
                throw new IllegalStateException("模拟持仓绑定写入后事务失败");
            }
            return updated;
        }).when(roundMapper).attachLongPosition(anyLong(), anyLong(), anyLong(), anyInt(), any());

        assertThrows(IllegalStateException.class, () -> service.recoverConfirmedOpenLeg(ROUND_ID, "LONG"));
        assertRoundState(null, "UNKNOWN", null, 0);

        service.recoverConfirmedOpenLeg(ROUND_ID, "LONG");

        assertRoundState(ORDER_ID, "OPEN", POSITION_ID, 3);
        verify(executionRecordService, times(2)).find(CREDENTIAL_ID, IDEMPOTENCY_KEY);
        verify(roundMapper, times(2)).attachLongExecutionOrder(eq(ROUND_ID), eq(ORDER_ID),
            eq(IDEMPOTENCY_KEY), eq(CLIENT_ORDER_ID), eq(0), any());
        verify(roundMapper, times(2)).attachLongPosition(eq(ROUND_ID), eq(POSITION_ID), eq(ORDER_ID), eq(2), any());
    }

    @Test
    void serializesConcurrentRecoveryForSameRoundWithoutDuplicateOrderOrPositionBinding() throws Exception {
        var firstExecutionLookup = new java.util.concurrent.CountDownLatch(1);
        var releaseFirstExecutionLookup = new java.util.concurrent.CountDownLatch(1);
        var secondLockAttempt = new java.util.concurrent.CountDownLatch(1);
        var lockAttempts = new AtomicInteger();
        doAnswer(invocation -> {
            if (lockAttempts.incrementAndGet() == 2) {
                secondLockAttempt.countDown();
            }
            return selectRound("FOR UPDATE");
        }).when(roundMapper).findByIdForUpdate(ROUND_ID);
        doAnswer(invocation -> {
            if (firstExecutionLookup.getCount() == 1) {
                firstExecutionLookup.countDown();
                assertTrue(releaseFirstExecutionLookup.await(10, java.util.concurrent.TimeUnit.SECONDS));
            }
            return execution;
        }).when(executionRecordService).find(CREDENTIAL_ID, IDEMPOTENCY_KEY);

        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> service.recoverConfirmedOpenLeg(ROUND_ID, "LONG"));
            assertTrue(firstExecutionLookup.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var second = executor.submit(() -> service.recoverConfirmedOpenLeg(ROUND_ID, "LONG"));
            assertTrue(secondLockAttempt.await(5, java.util.concurrent.TimeUnit.SECONDS));

            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline
                && jdbc.queryForObject("""
                    SELECT COUNT(*)
                    FROM performance_schema.data_lock_waits waits
                    JOIN performance_schema.data_locks requesting
                      ON requesting.ENGINE_LOCK_ID = waits.REQUESTING_ENGINE_LOCK_ID
                     AND requesting.ENGINE_TRANSACTION_ID = waits.REQUESTING_ENGINE_TRANSACTION_ID
                    WHERE requesting.OBJECT_SCHEMA = DATABASE()
                      AND requesting.OBJECT_NAME = 'quant_strategy_hedge_round'
                    """, Integer.class) == 0) {
                Thread.sleep(10);
            }
            assertTrue(jdbc.queryForObject("""
                SELECT COUNT(*)
                    FROM performance_schema.data_lock_waits waits
                    JOIN performance_schema.data_locks requesting
                      ON requesting.ENGINE_LOCK_ID = waits.REQUESTING_ENGINE_LOCK_ID
                     AND requesting.ENGINE_TRANSACTION_ID = waits.REQUESTING_ENGINE_TRANSACTION_ID
                    WHERE requesting.OBJECT_SCHEMA = DATABASE()
                      AND requesting.OBJECT_NAME = 'quant_strategy_hedge_round'
                """, Integer.class) > 0, "second recovery must wait on the same round row lock");

            releaseFirstExecutionLookup.countDown();
            first.get(10, java.util.concurrent.TimeUnit.SECONDS);
            second.get(10, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            releaseFirstExecutionLookup.countDown();
            executor.shutdownNow();
        }

        assertRoundState(ORDER_ID, "OPEN", POSITION_ID, 3);
        verify(roundMapper, times(1)).attachLongExecutionOrder(eq(ROUND_ID), eq(ORDER_ID),
            eq(IDEMPOTENCY_KEY), eq(CLIENT_ORDER_ID), eq(0), any());
        verify(roundMapper, times(1)).recoverLongLegOpen(eq(ROUND_ID), eq(ORDER_ID), eq(1), any());
        verify(roundMapper, times(1)).attachLongPosition(eq(ROUND_ID), eq(POSITION_ID), eq(ORDER_ID), eq(2), any());
    }

    @Test
    void serializesConcurrentShortRecoveryForSameRoundWithoutDuplicateOrderOrPositionBinding() throws Exception {
        when(positionMapper.selectOne(any())).thenReturn(shortSnapshot);
        jdbc.update("""
            UPDATE quant_strategy_hedge_round
            SET short_leg_status='UNKNOWN'
            WHERE id=?
            """, ROUND_ID);
        execution.setIdempotencyKey(SHORT_IDEMPOTENCY_KEY);
        execution.setClientOrderId(SHORT_CLIENT_ORDER_ID);
        execution.setExchangeOrderId(SHORT_ORDER_ID);
        order.setExchangeOrderId(SHORT_ORDER_ID);
        positionState.setLegKey("SHORT");
        positionState.setPositionId(SHORT_POSITION_ID);
        positionState.setPositionCycleKey("cycle-short-998877665544332821");
        positionState.setDirection("SHORT");
        when(positionStateService.findByInstanceForUpdate(INSTANCE_ID, "SHORT")).thenReturn(positionState);
        when(executionRecordService.find(CREDENTIAL_ID, SHORT_IDEMPOTENCY_KEY)).thenReturn(execution);
        when(allocationMapper.findAllocationsByOrder(CREDENTIAL_ID, SYMBOL, SHORT_ORDER_ID)).thenReturn(List.of(Map.of(
            "credential_id", CREDENTIAL_ID,
            "symbol", SYMBOL,
            "exchange_order_id", SHORT_ORDER_ID,
            "strategy_id", STRATEGY_ID,
            "strategy_instance_id", INSTANCE_ID,
            "position_side", "SHORT",
            "fill_role", "OPEN",
            "position_cycle_key", "cycle-short-998877665544332821",
            "allocated_qty", new BigDecimal("1.25"))));

        var firstExecutionLookup = new java.util.concurrent.CountDownLatch(1);
        var releaseFirstExecutionLookup = new java.util.concurrent.CountDownLatch(1);
        var secondLockAttempt = new java.util.concurrent.CountDownLatch(1);
        var lockAttempts = new AtomicInteger();
        doAnswer(invocation -> {
            if (lockAttempts.incrementAndGet() == 2) {
                secondLockAttempt.countDown();
            }
            return selectRound("FOR UPDATE");
        }).when(roundMapper).findByIdForUpdate(ROUND_ID);
        doAnswer(invocation -> {
            if (firstExecutionLookup.getCount() == 1) {
                firstExecutionLookup.countDown();
                assertTrue(releaseFirstExecutionLookup.await(10, java.util.concurrent.TimeUnit.SECONDS));
            }
            return execution;
        }).when(executionRecordService).find(CREDENTIAL_ID, SHORT_IDEMPOTENCY_KEY);

        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> service.recoverConfirmedOpenLeg(ROUND_ID, "SHORT"));
            assertTrue(firstExecutionLookup.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var second = executor.submit(() -> service.recoverConfirmedOpenLeg(ROUND_ID, "SHORT"));
            assertTrue(secondLockAttempt.await(5, java.util.concurrent.TimeUnit.SECONDS));

            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline
                && jdbc.queryForObject("""
                    SELECT COUNT(*)
                    FROM performance_schema.data_lock_waits waits
                    JOIN performance_schema.data_locks requesting
                      ON requesting.ENGINE_LOCK_ID = waits.REQUESTING_ENGINE_LOCK_ID
                     AND requesting.ENGINE_TRANSACTION_ID = waits.REQUESTING_ENGINE_TRANSACTION_ID
                    WHERE requesting.OBJECT_SCHEMA = DATABASE()
                      AND requesting.OBJECT_NAME = 'quant_strategy_hedge_round'
                    """, Integer.class) == 0) {
                Thread.sleep(10);
            }
            assertTrue(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM performance_schema.data_lock_waits waits
                JOIN performance_schema.data_locks requesting
                  ON requesting.ENGINE_LOCK_ID = waits.REQUESTING_ENGINE_LOCK_ID
                 AND requesting.ENGINE_TRANSACTION_ID = waits.REQUESTING_ENGINE_TRANSACTION_ID
                WHERE requesting.OBJECT_SCHEMA = DATABASE()
                  AND requesting.OBJECT_NAME = 'quant_strategy_hedge_round'
                """, Integer.class) > 0, "second SHORT recovery must wait on the same round row lock");

            releaseFirstExecutionLookup.countDown();
            first.get(10, java.util.concurrent.TimeUnit.SECONDS);
            second.get(10, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            releaseFirstExecutionLookup.countDown();
            executor.shutdownNow();
        }

        assertShortRoundState(SHORT_ORDER_ID, "OPEN", SHORT_POSITION_ID, 3);
        verify(roundMapper, times(1)).attachShortExecutionOrder(eq(ROUND_ID), eq(SHORT_ORDER_ID),
            eq(SHORT_IDEMPOTENCY_KEY), eq(SHORT_CLIENT_ORDER_ID), eq(0), any());
        verify(roundMapper, times(1)).recoverShortLegOpen(eq(ROUND_ID), eq(SHORT_ORDER_ID), eq(1), any());
        verify(roundMapper, times(1)).attachShortPosition(eq(ROUND_ID), eq(SHORT_POSITION_ID), eq(SHORT_ORDER_ID), eq(2), any());
    }

    @Test
    void serializesConcurrentLongAndShortRecoveryOnSameRoundWithoutLostVersionUpdates() throws Exception {
        when(positionMapper.selectOne(any())).thenReturn(longSnapshot, shortSnapshot);
        jdbc.update("""
            UPDATE quant_strategy_hedge_round
            SET short_leg_status='UNKNOWN'
            WHERE id=?
            """, ROUND_ID);

        var shortExecution = new QuantExecutionRecord();
        shortExecution.setCredentialId(CREDENTIAL_ID);
        shortExecution.setStrategyId(STRATEGY_ID);
        shortExecution.setStrategyInstanceId(INSTANCE_ID);
        shortExecution.setSymbol(SYMBOL);
        shortExecution.setIdempotencyKey(SHORT_IDEMPOTENCY_KEY);
        shortExecution.setOperationType("OPEN");
        shortExecution.setClientOrderId(SHORT_CLIENT_ORDER_ID);
        shortExecution.setExchangeOrderId(SHORT_ORDER_ID);
        shortExecution.setExecutionStatus("RECOVERED");
        shortExecution.setExchangeOrderStatus("FILLED");
        when(executionRecordService.find(CREDENTIAL_ID, SHORT_IDEMPOTENCY_KEY)).thenReturn(shortExecution);

        var shortPositionState = new QuantStrategyPositionState();
        shortPositionState.setInstanceId(INSTANCE_ID);
        shortPositionState.setLegKey("SHORT");
        shortPositionState.setPositionId(SHORT_POSITION_ID);
        shortPositionState.setPositionCycleKey("cycle-short-998877665544332821");
        shortPositionState.setDirection("SHORT");
        shortPositionState.setStatus("OPEN");
        shortPositionState.setPositionQty(new BigDecimal("1.25"));
        shortPositionState.setEntryPrice(new BigDecimal("100"));
        when(positionStateService.findByInstanceForUpdate(INSTANCE_ID, "SHORT")).thenReturn(shortPositionState);

        var shortOrder = new QuantOrder();
        shortOrder.setCredentialId(CREDENTIAL_ID);
        shortOrder.setStrategyId(STRATEGY_ID);
        shortOrder.setStrategyInstanceId(INSTANCE_ID);
        shortOrder.setSymbol(SYMBOL);
        shortOrder.setExchangeOrderId(SHORT_ORDER_ID);
        shortOrder.setExecutedQuantity(new BigDecimal("1.25"));
        var orderLookups = new AtomicInteger();
        when(orderMapper.selectOne(any())).thenAnswer(invocation ->
            orderLookups.getAndIncrement() == 0 ? order : shortOrder);

        when(allocationMapper.findAllocationsByOrder(CREDENTIAL_ID, SYMBOL, SHORT_ORDER_ID)).thenReturn(List.of(Map.of(
            "credential_id", CREDENTIAL_ID,
            "symbol", SYMBOL,
            "exchange_order_id", SHORT_ORDER_ID,
            "strategy_id", STRATEGY_ID,
            "strategy_instance_id", INSTANCE_ID,
            "position_side", "SHORT",
            "fill_role", "OPEN",
            "position_cycle_key", "cycle-short-998877665544332821",
            "allocated_qty", new BigDecimal("1.25"))));

        var firstExecutionLookup = new java.util.concurrent.CountDownLatch(1);
        var releaseFirstExecutionLookup = new java.util.concurrent.CountDownLatch(1);
        var secondLockAttempt = new java.util.concurrent.CountDownLatch(1);
        var lockAttempts = new AtomicInteger();
        doAnswer(invocation -> {
            if (lockAttempts.incrementAndGet() == 2) {
                secondLockAttempt.countDown();
            }
            return selectRound("FOR UPDATE");
        }).when(roundMapper).findByIdForUpdate(ROUND_ID);
        doAnswer(invocation -> {
            if (IDEMPOTENCY_KEY.equals(invocation.getArgument(1))
                && firstExecutionLookup.getCount() == 1) {
                firstExecutionLookup.countDown();
                assertTrue(releaseFirstExecutionLookup.await(10, java.util.concurrent.TimeUnit.SECONDS));
            }
            return SHORT_IDEMPOTENCY_KEY.equals(invocation.getArgument(1)) ? shortExecution : execution;
        }).when(executionRecordService).find(eq(CREDENTIAL_ID), anyString());

        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var longRecovery = executor.submit(() -> service.recoverConfirmedOpenLeg(ROUND_ID, "LONG"));
            assertTrue(firstExecutionLookup.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var shortRecovery = executor.submit(() -> service.recoverConfirmedOpenLeg(ROUND_ID, "SHORT"));
            assertTrue(secondLockAttempt.await(5, java.util.concurrent.TimeUnit.SECONDS));

            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline
                && jdbc.queryForObject("""
                    SELECT COUNT(*)
                    FROM performance_schema.data_lock_waits waits
                    JOIN performance_schema.data_locks requesting
                      ON requesting.ENGINE_LOCK_ID = waits.REQUESTING_ENGINE_LOCK_ID
                     AND requesting.ENGINE_TRANSACTION_ID = waits.REQUESTING_ENGINE_TRANSACTION_ID
                    WHERE requesting.OBJECT_SCHEMA = DATABASE()
                      AND requesting.OBJECT_NAME = 'quant_strategy_hedge_round'
                    """, Integer.class) == 0) {
                Thread.sleep(10);
            }
            assertTrue(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM performance_schema.data_lock_waits waits
                JOIN performance_schema.data_locks requesting
                  ON requesting.ENGINE_LOCK_ID = waits.REQUESTING_ENGINE_LOCK_ID
                 AND requesting.ENGINE_TRANSACTION_ID = waits.REQUESTING_ENGINE_TRANSACTION_ID
                WHERE requesting.OBJECT_SCHEMA = DATABASE()
                  AND requesting.OBJECT_NAME = 'quant_strategy_hedge_round'
                """, Integer.class) > 0, "SHORT recovery must wait for LONG recovery on the same round row");

            releaseFirstExecutionLookup.countDown();
            longRecovery.get(10, java.util.concurrent.TimeUnit.SECONDS);
            shortRecovery.get(10, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            releaseFirstExecutionLookup.countDown();
            executor.shutdownNow();
        }

        var row = jdbc.queryForMap("""
            SELECT long_order_id, long_leg_status, long_position_id,
                   short_order_id, short_leg_status, short_position_id, version
            FROM quant_strategy_hedge_round WHERE id=?
            """, ROUND_ID);
        assertEquals(ORDER_ID, row.get("long_order_id"));
        assertEquals("OPEN", row.get("long_leg_status"));
        assertEquals(POSITION_ID, row.get("long_position_id"));
        assertEquals(SHORT_ORDER_ID, row.get("short_order_id"));
        assertEquals("OPEN", row.get("short_leg_status"));
        assertEquals(SHORT_POSITION_ID, row.get("short_position_id"));
        assertEquals("DEGRADED", jdbc.queryForObject(
            "SELECT status FROM quant_strategy_hedge_round WHERE id=?", String.class, ROUND_ID));
        assertEquals(6, ((Number) row.get("version")).intValue());
        verify(roundMapper, times(1)).attachLongExecutionOrder(eq(ROUND_ID), eq(ORDER_ID),
            eq(IDEMPOTENCY_KEY), eq(CLIENT_ORDER_ID), eq(0), any());
        verify(roundMapper, times(1)).recoverLongLegOpen(eq(ROUND_ID), eq(ORDER_ID), eq(1), any());
        verify(roundMapper, times(1)).attachLongPosition(eq(ROUND_ID), eq(POSITION_ID), eq(ORDER_ID), eq(2), any());
        verify(roundMapper, times(1)).attachShortExecutionOrder(eq(ROUND_ID), eq(SHORT_ORDER_ID),
            eq(SHORT_IDEMPOTENCY_KEY), eq(SHORT_CLIENT_ORDER_ID), eq(3), any());
        verify(roundMapper, times(1)).recoverShortLegOpen(eq(ROUND_ID), eq(SHORT_ORDER_ID), eq(4), any());
        verify(roundMapper, times(1)).attachShortPosition(eq(ROUND_ID), eq(SHORT_POSITION_ID), eq(SHORT_ORDER_ID), eq(5), any());
    }


    @Test
    void rollsBackRealPositionStateCasWhenRoundPositionBindingFailsThenRetries() throws Exception {
        long stateId = 998877665544332829L;
        jdbc.update("DELETE FROM quant_strategy_position_state WHERE id=?", stateId);
        jdbc.update("""
            INSERT INTO quant_strategy_position_state
                (id, instance_id, leg_key, position_id, position_cycle_key, status, direction,
                 entry_price, position_qty, initial_position_qty, initial_margin,
                 strategy_params_snapshot, highest_price_since_entry, lowest_price_since_entry,
                 highest_step, confirmed_protection_step, first_take_profit_triggered,
                 pending_action, pending_idempotency_key, pending_client_order_id, pending_order_id,
                 pending_order_time, recovery_required, unsafe_recovery, other_recovery_required,
                 other_unsafe_recovery, protection_recovery_required, protection_unsafe_recovery,
                 pending_not_found_confirmations, updated_at, version)
            VALUES (?, ?, 'LONG', NULL, 'cycle-998877665544332821', 'OPEN_PENDING', 'LONG',
                    100, 1.25, 0, 100, JSON_OBJECT(), 100, 100, 0, 0, '0',
                    'OPEN', ?, ?, ?, 1765274400000, '0', '0', '0', '0', '0', '0', 0,
                    UTC_TIMESTAMP(3), 0)
            """, stateId, INSTANCE_ID, IDEMPOTENCY_KEY, CLIENT_ORDER_ID, ORDER_ID);
        jdbc.update("""
            UPDATE quant_strategy_hedge_round
            SET status='DEGRADED', long_leg_status='OPEN', long_order_id=?,
                long_position_id=NULL, version=0
            WHERE id=?
            """, ORDER_ID, ROUND_ID);

        var configuration = new MybatisConfiguration();
        configuration.addMapper(QuantStrategyPositionStateMapper.class);
        configuration.addMapper(QuantStrategyHedgePositionStateMapper.class);
        configuration.setEnvironment(new Environment(
            "mysql-test", new SpringManagedTransactionFactory(), dataSource));
        var interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new OptimisticLockerInnerInterceptor());
        configuration.addInterceptor(interceptor);
        var mapperResource = new ClassPathResource("mapper/quant/QuantStrategyPositionStateMapper.xml");
        try (var mapperInput = mapperResource.getInputStream()) {
            new XMLMapperBuilder(mapperInput, configuration, mapperResource.toString(),
                configuration.getSqlFragments()).parse();
        }
        var hedgeMapperResource = new ClassPathResource(
            "mapper/quant/strategy/dualhedge/hedge/QuantStrategyHedgePositionStateMapper.xml");
        try (var mapperInput = hedgeMapperResource.getInputStream()) {
            new XMLMapperBuilder(mapperInput, configuration, hedgeMapperResource.toString(),
                configuration.getSqlFragments()).parse();
        }
        var sessionFactory = new SqlSessionFactoryBuilder().build(configuration);
        var sessionTemplate = new SqlSessionTemplate(sessionFactory);
        var realPositionStateService = new StrategyPositionStateService(
            sessionTemplate.getMapper(QuantStrategyPositionStateMapper.class));
        when(roundMapper.selectById(eq(ROUND_ID))).thenAnswer(invocation -> selectRound(""));
        var realHedgePositionStateService = new DualHedgePositionStateService(realPositionStateService,
            sessionTemplate.getMapper(QuantStrategyHedgePositionStateMapper.class));
        var credentialMapper = mock(QuantCredentialMapper.class);
        var credential = new QuantCredential();
        credential.setId(CREDENTIAL_ID);
        credential.setRunMode("TESTNET");
        when(credentialMapper.selectById(CREDENTIAL_ID)).thenReturn(credential);
        var realPositionLink = new QuantStrategyHedgePositionLinkService(
            roundMapper, realPositionStateService, realHedgePositionStateService,
            allocationMapper, orderMapper, positionMapper, symbolMapper, credentialMapper);
        var proxyFactory = new ProxyFactory(realPositionLink);
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new TransactionInterceptor(
            new DataSourceTransactionManager(dataSource), new AnnotationTransactionAttributeSource()));
        var transactionalPositionLink = (QuantStrategyHedgePositionLinkService) proxyFactory.getProxy();

        var attempts = new AtomicInteger();
        doAnswer(invocation -> {
            int updated = jdbc.update("""
                UPDATE quant_strategy_hedge_round
                SET long_position_id=?, version=version+1, updated_at=?
                WHERE id=? AND version=? AND long_order_id=? AND long_leg_status='OPEN'
                  AND long_position_id IS NULL
                """, invocation.getArgument(1), invocation.getArgument(4), invocation.getArgument(0),
                invocation.getArgument(3), invocation.getArgument(2));
            if (attempts.getAndIncrement() == 0) {
                throw new IllegalStateException("模拟轮次持仓绑定写入后事务失败");
            }
            return updated;
        }).when(roundMapper).attachLongPosition(anyLong(), anyLong(), anyLong(), anyInt(), any());

        assertThrows(IllegalStateException.class,
            () -> transactionalPositionLink.attachConfirmedPosition(ROUND_ID, "LONG", 0));
        var rolledBackState = jdbc.queryForMap(
            "SELECT status, position_id, pending_action, version FROM quant_strategy_position_state WHERE id=?",
            stateId);
        assertEquals("OPEN_PENDING", rolledBackState.get("status"));
        assertNull(rolledBackState.get("position_id"));
        assertEquals("OPEN", rolledBackState.get("pending_action"));
        assertEquals(0, ((Number) rolledBackState.get("version")).intValue());
        assertRoundState(ORDER_ID, "OPEN", null, 0);

        transactionalPositionLink.attachConfirmedPosition(ROUND_ID, "LONG", 0);

        var committedState = jdbc.queryForMap(
            "SELECT status, position_id, pending_action, position_qty, entry_price, version "
                + "FROM quant_strategy_position_state WHERE id=?", stateId);
        assertEquals("OPEN", committedState.get("status"));
        assertEquals(POSITION_ID, committedState.get("position_id"));
        assertNull(committedState.get("pending_action"));
        assertEquals(0, new BigDecimal("1.25").compareTo((BigDecimal) committedState.get("position_qty")));
        assertEquals(0, new BigDecimal("100").compareTo((BigDecimal) committedState.get("entry_price")));
        assertEquals(1, ((Number) committedState.get("version")).intValue());
        assertRoundState(ORDER_ID, "OPEN", POSITION_ID, 1);
    }

    @Test
    void commitsOrderLegAndPositionAsOneTransaction() {
        service.recoverConfirmedOpenLeg(ROUND_ID, "LONG");

        assertRoundState(ORDER_ID, "OPEN", POSITION_ID, 3);
        verify(roundMapper).attachLongPosition(eq(ROUND_ID), eq(POSITION_ID), eq(ORDER_ID), eq(2), any());
    }

    private QuantPosition positionSnapshot(Long id, String side) {
        var position = new QuantPosition();
        position.setId(id);
        position.setCredentialId(CREDENTIAL_ID);
        position.setSymbol(SYMBOL);
        position.setPositionSide(side);
        position.setQuantity(new BigDecimal("1.25"));
        position.setEntryPrice(new BigDecimal("100"));
        return position;
    }

    private QuantStrategyHedgeRound selectRound(String lockClause) {
        return jdbc.queryForObject("""
            SELECT id, strategy_id, instance_id, credential_id, symbol, status, version,
                   long_leg_status, short_leg_status, long_order_id, short_order_id,
                   long_position_id, short_position_id,
                   long_idempotency_key, short_idempotency_key,
                   long_client_order_id, short_client_order_id
            FROM quant_strategy_hedge_round WHERE id=?
            """ + lockClause, (rs, rowNum) -> {
            var round = new QuantStrategyHedgeRound();
            round.setId(rs.getLong("id"));
            round.setStrategyId(rs.getLong("strategy_id"));
            round.setInstanceId(rs.getLong("instance_id"));
            round.setCredentialId(rs.getLong("credential_id"));
            round.setSymbol(rs.getString("symbol"));
            round.setStatus(rs.getString("status"));
            round.setVersion(rs.getInt("version"));
            round.setLongLegStatus(rs.getString("long_leg_status"));
            round.setShortLegStatus(rs.getString("short_leg_status"));
            round.setLongOrderId((Long) rs.getObject("long_order_id"));
            round.setShortOrderId((Long) rs.getObject("short_order_id"));
            round.setLongPositionId((Long) rs.getObject("long_position_id"));
            round.setShortPositionId((Long) rs.getObject("short_position_id"));
            round.setLongIdempotencyKey(rs.getString("long_idempotency_key"));
            round.setShortIdempotencyKey(rs.getString("short_idempotency_key"));
            round.setLongClientOrderId(rs.getString("long_client_order_id"));
            round.setShortClientOrderId(rs.getString("short_client_order_id"));
            return round;
        }, ROUND_ID);
    }

    private void assertShortRoundState(Long orderId, String legStatus, Long positionId, int version) {
        var row = jdbc.queryForMap("SELECT short_order_id, short_leg_status, short_position_id, version "
            + "FROM quant_strategy_hedge_round WHERE id=?", ROUND_ID);
        assertEquals(orderId, row.get("short_order_id"));
        assertEquals(legStatus, row.get("short_leg_status"));
        assertEquals(positionId, row.get("short_position_id"));
        assertEquals(version, ((Number) row.get("version")).intValue());
    }

    private QuantStrategyHedgeRecoveryService transactionalProxy(QuantStrategyHedgeRecoveryService target) {
        var transactionManager = new DataSourceTransactionManager(dataSource);
        var proxyFactory = new ProxyFactory(target);
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new TransactionInterceptor(
            transactionManager, new AnnotationTransactionAttributeSource()));
        return (QuantStrategyHedgeRecoveryService) proxyFactory.getProxy();
    }

    private void assertRoundState(Long orderId, String legStatus, Long positionId, int version) {
        var row = jdbc.queryForMap("SELECT long_order_id, long_leg_status, long_position_id, version "
            + "FROM quant_strategy_hedge_round WHERE id=?", ROUND_ID);
        assertEquals(orderId, row.get("long_order_id"));
        assertEquals(legStatus, row.get("long_leg_status"));
        assertEquals(positionId, row.get("long_position_id"));
        assertEquals(version, ((Number) row.get("version")).intValue());
    }
}
