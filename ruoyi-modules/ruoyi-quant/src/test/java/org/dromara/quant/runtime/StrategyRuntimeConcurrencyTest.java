package org.dromara.quant.runtime;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.strategy.*;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StrategyRuntimeConcurrencyTest {
    @Test
    void entryGuardClaimRunsOutsideRuntimeMonitorAndRevalidatesChangedMarketState() throws Exception {
        var f = new StrategyRuntimeSafetyTest().fixture();
        var claimEntered = new java.util.concurrent.CountDownLatch(1);
        var releaseClaim = new java.util.concurrent.CountDownLatch(1);
        try {
            ReflectionTestUtils.setField(f.runtime(), "position", null);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime(), "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            var symbolConfig = (QuantStrategySymbol) ReflectionTestUtils.getField(f.runtime(), "strategySymbol");
            symbolConfig.setOpenRatio(new BigDecimal("0.1"));
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime(), "reconciling")).set(true);
            var fillAudit = (org.dromara.quant.execution.StrategyFillAuditService) ReflectionTestUtils.getField(f.service(), "fillAudit");
            when(fillAudit.isPositionProjectionReady(f.instance())).thenReturn(true);
            var capacity = (org.dromara.quant.risk.OpenCapacityService) ReflectionTestUtils.getField(f.service(), "openCapacityService");
            when(capacity.availableBalance(any(), nullable(org.dromara.quant.market.AccountBalanceSnapshot.class)))
                .thenReturn(new BigDecimal("100"));
            when(f.plugin().evaluateEntry(any(), anyMap()))
                .thenReturn(Optional.of(new EntrySignal(EntrySignal.Direction.LONG, "test")));
            var guard = (org.dromara.quant.runtime.coordination.StrategyEntryGuardService)
                ReflectionTestUtils.getField(f.service(), "entryGuardService");
            doAnswer(invocation -> {
                claimEntered.countDown();
                if (!releaseClaim.await(3, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IllegalStateException("测试未及时释放开仓准入门禁");
                }
                return true;
            }).when(guard).tryClaim(any(), any(), any(), any());
            var execution = (org.dromara.quant.execution.TradeExecutionApplicationService)
                ReflectionTestUtils.getField(f.service(), "executionService");
            ReflectionTestUtils.setField(f.runtime(), "leaseSnapshot",
                new org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.LeaseSnapshot(3L,
                    System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1)));
            ReflectionTestUtils.setField(f.runtime(), "positionFactsReady", true);
            ReflectionTestUtils.setField(f.runtime(), "marketStreamReady", true);
            ReflectionTestUtils.invokeMethod(f.service(), "onMarketEvent", f.runtime(),
                new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupReady", true);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupProofGeneration", 0L);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupEpoch", 3L);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupConfirmedAt", Instant.now().minusSeconds(1));
            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE,
                Instant.now(), false, Instant.now(), BigDecimal.ZERO, BigDecimal.ZERO);

            ReflectionTestUtils.invokeMethod(f.service(), "evaluateEntry", f.runtime(), context, null, null);
            assertTrue(claimEntered.await(3, java.util.concurrent.TimeUnit.SECONDS), "开仓准入应进入数据库认领阶段");

            var monitorMutation = new java.util.concurrent.FutureTask<Void>(() -> {
                synchronized (f.runtime()) {
                    ReflectionTestUtils.setField(f.runtime(), "leaseSnapshot",
                        new org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.LeaseSnapshot(4L,
                            System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1)));
                }
                return null;
            });
            Thread mutationThread = new Thread(monitorMutation, "runtime-monitor-availability-test");
            mutationThread.start();
            assertDoesNotThrow(() -> monitorMutation.get(1, java.util.concurrent.TimeUnit.SECONDS),
                "数据库准入阻塞期间不应持有 Runtime monitor");
            releaseClaim.countDown();
            verify(guard, timeout(3000)).release(any(), any(), any(), any());
            verify(execution, never()).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
            assertNull(state.getPendingAction());
        } finally {
            releaseClaim.countDown();
            f.service().destroy();
        }
    }

    @Test
    void executionRecordLookupRunsOutsideRuntimeMonitorAndRejectsChangedLeaseEpoch() throws Exception {
        var f = new StrategyRuntimeSafetyTest().fixture();
        var lookupEntered = new java.util.concurrent.CountDownLatch(1);
        var releaseLookup = new java.util.concurrent.CountDownLatch(1);
        try {
            ReflectionTestUtils.setField(f.runtime(), "position", null);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime(), "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            var symbolConfig = (QuantStrategySymbol) ReflectionTestUtils.getField(f.runtime(), "strategySymbol");
            symbolConfig.setOpenRatio(new BigDecimal("0.1"));
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime(), "reconciling")).set(true);
            var fillAudit = (org.dromara.quant.execution.StrategyFillAuditService) ReflectionTestUtils.getField(f.service(), "fillAudit");
            when(fillAudit.isPositionProjectionReady(f.instance())).thenReturn(true);
            var capacity = (org.dromara.quant.risk.OpenCapacityService) ReflectionTestUtils.getField(f.service(), "openCapacityService");
            when(capacity.availableBalance(any(), nullable(org.dromara.quant.market.AccountBalanceSnapshot.class)))
                .thenReturn(new BigDecimal("100"));
            when(f.plugin().evaluateEntry(any(), anyMap()))
                .thenReturn(Optional.of(new EntrySignal(EntrySignal.Direction.LONG, "test")));
            var guard = (org.dromara.quant.runtime.coordination.StrategyEntryGuardService)
                ReflectionTestUtils.getField(f.service(), "entryGuardService");
            when(guard.tryClaim(any(), any(), any(), any())).thenReturn(true);
            var records = (org.dromara.quant.execution.ExecutionRecordService)
                ReflectionTestUtils.getField(f.service(), "executionRecordService");
            doAnswer(invocation -> {
                lookupEntered.countDown();
                if (!releaseLookup.await(3, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IllegalStateException("测试未及时释放执行幂等记录查询");
                }
                return null;
            }).when(records).find(any(), any());
            var execution = (org.dromara.quant.execution.TradeExecutionApplicationService)
                ReflectionTestUtils.getField(f.service(), "executionService");
            ReflectionTestUtils.setField(f.runtime(), "leaseSnapshot",
                new org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.LeaseSnapshot(3L,
                    System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1)));
            ReflectionTestUtils.setField(f.runtime(), "positionFactsReady", true);
            ReflectionTestUtils.setField(f.runtime(), "marketStreamReady", true);
            ReflectionTestUtils.invokeMethod(f.service(), "onMarketEvent", f.runtime(),
                new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupReady", true);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupProofGeneration", 0L);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupEpoch", 3L);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupConfirmedAt", Instant.now().minusSeconds(1));
            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE,
                Instant.now(), false, Instant.now(), BigDecimal.ZERO, BigDecimal.ZERO);

            ReflectionTestUtils.invokeMethod(f.service(), "evaluateEntry", f.runtime(), context, null, null);
            assertTrue(lookupEntered.await(3, java.util.concurrent.TimeUnit.SECONDS), "开仓流程应进入执行幂等记录查询阶段");

            var monitorMutation = new java.util.concurrent.FutureTask<Void>(() -> {
                synchronized (f.runtime()) {
                    ReflectionTestUtils.setField(f.runtime(), "leaseSnapshot",
                        new org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.LeaseSnapshot(4L,
                            System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1)));
                }
                return null;
            });
            Thread mutationThread = new Thread(monitorMutation, "runtime-monitor-availability-test");
            mutationThread.start();
            assertDoesNotThrow(() -> monitorMutation.get(1, java.util.concurrent.TimeUnit.SECONDS),
                "执行幂等记录查询阻塞期间不应持有 Runtime monitor");
            releaseLookup.countDown();
            verify(guard, timeout(3000)).release(any(), any(), any(), any());
            verify(execution, never()).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
            assertNull(state.getPendingAction());
        } finally {
            releaseLookup.countDown();
            f.service().destroy();
        }
    }

    @Test
    void runtimeShutdownDuringExecutionRecordLookupReleasesUnboundEntryGuardWithoutOpening() throws Exception {
        var f = new StrategyRuntimeSafetyTest().fixture();
        var lookupEntered = new java.util.concurrent.CountDownLatch(1);
        var releaseLookup = new java.util.concurrent.CountDownLatch(1);
        var closeDone = new java.util.concurrent.CountDownLatch(1);
        var closeFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        try {
            ReflectionTestUtils.setField(f.runtime(), "position", null);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime(), "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            ((QuantStrategySymbol) ReflectionTestUtils.getField(f.runtime(), "strategySymbol"))
                .setOpenRatio(new BigDecimal("0.1"));
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime(), "reconciling")).set(true);
            var fillAudit = (org.dromara.quant.execution.StrategyFillAuditService)
                ReflectionTestUtils.getField(f.service(), "fillAudit");
            when(fillAudit.isPositionProjectionReady(f.instance())).thenReturn(true);
            var capacity = (org.dromara.quant.risk.OpenCapacityService)
                ReflectionTestUtils.getField(f.service(), "openCapacityService");
            when(capacity.availableBalance(any(), nullable(org.dromara.quant.market.AccountBalanceSnapshot.class)))
                .thenReturn(new BigDecimal("100"));
            when(f.plugin().evaluateEntry(any(), anyMap()))
                .thenReturn(Optional.of(new EntrySignal(EntrySignal.Direction.LONG, "test")));
            var guard = (org.dromara.quant.runtime.coordination.StrategyEntryGuardService)
                ReflectionTestUtils.getField(f.service(), "entryGuardService");
            when(guard.tryClaim(any(), any(), any(), any())).thenReturn(true);
            var records = (org.dromara.quant.execution.ExecutionRecordService)
                ReflectionTestUtils.getField(f.service(), "executionRecordService");
            doAnswer(invocation -> {
                lookupEntered.countDown();
                if (!releaseLookup.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IllegalStateException("测试未及时释放执行幂等记录查询");
                }
                return null;
            }).when(records).find(any(), any());
            var execution = (org.dromara.quant.execution.TradeExecutionApplicationService)
                ReflectionTestUtils.getField(f.service(), "executionService");
            ReflectionTestUtils.setField(f.runtime(), "leaseSnapshot",
                new org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.LeaseSnapshot(3L,
                    System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1)));
            ReflectionTestUtils.setField(f.runtime(), "positionFactsReady", true);
            ReflectionTestUtils.setField(f.runtime(), "marketStreamReady", true);
            ReflectionTestUtils.invokeMethod(f.service(), "onMarketEvent", f.runtime(),
                new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupReady", true);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupProofGeneration", 0L);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupEpoch", 3L);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupConfirmedAt", Instant.now().minusSeconds(1));
            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE,
                Instant.now(), false, Instant.now(), BigDecimal.ZERO, BigDecimal.ZERO);

            ReflectionTestUtils.invokeMethod(f.service(), "evaluateEntry", f.runtime(), context, null, null);
            assertTrue(lookupEntered.await(3, java.util.concurrent.TimeUnit.SECONDS), "开仓流程应进入执行幂等记录查询阶段");

            ((java.util.Map<?, ?>) ReflectionTestUtils.getField(f.service(), "activeRuntimes")).remove(1L);
            Thread closer = Thread.ofVirtual().start(() -> {
                try {
                    ReflectionTestUtils.invokeMethod(f.service(), "closeRuntime", f.runtime());
                } catch (Throwable ex) {
                    closeFailure.set(ex);
                } finally {
                    closeDone.countDown();
                }
            });
            long closingDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (!(boolean) ReflectionTestUtils.getField(f.runtime(), "closing")
                && System.nanoTime() < closingDeadline) {
                Thread.sleep(5);
            }
            assertTrue((boolean) ReflectionTestUtils.getField(f.runtime(), "closing"),
                "shutdown must fence the Runtime before the blocked database lookup completes");
            assertEquals(1L, closeDone.getCount(), "shutdown must wait for the in-flight entry dispatch");
            releaseLookup.countDown();

            assertTrue(closeDone.await(3, java.util.concurrent.TimeUnit.SECONDS), "shutdown should finish after admission exits");
            assertNull(closeFailure.get());
            verify(guard, timeout(3000)).release(any(), any(), any(), any());
            verify(execution, never()).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
            assertNull(state.getPendingAction());
            assertEquals("CLOSED", state.getStatus());
        } finally {
            releaseLookup.countDown();
            f.service().destroy();
        }
    }

    @Test
    void executionRecordLookupFailureRetainsEntryGuardAndBlocksOrderDispatch() throws Exception {
        var f = new StrategyRuntimeSafetyTest().fixture();
        try {
            ReflectionTestUtils.setField(f.runtime(), "position", null);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime(), "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            ((QuantStrategySymbol) ReflectionTestUtils.getField(f.runtime(), "strategySymbol"))
                .setOpenRatio(new BigDecimal("0.1"));
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime(), "reconciling")).set(true);
            var fillAudit = (org.dromara.quant.execution.StrategyFillAuditService)
                ReflectionTestUtils.getField(f.service(), "fillAudit");
            when(fillAudit.isPositionProjectionReady(f.instance())).thenReturn(true);
            var capacity = (org.dromara.quant.risk.OpenCapacityService)
                ReflectionTestUtils.getField(f.service(), "openCapacityService");
            when(capacity.availableBalance(any(), nullable(org.dromara.quant.market.AccountBalanceSnapshot.class)))
                .thenReturn(new BigDecimal("100"));
            when(f.plugin().evaluateEntry(any(), anyMap()))
                .thenReturn(Optional.of(new EntrySignal(EntrySignal.Direction.LONG, "test")));
            var guard = (org.dromara.quant.runtime.coordination.StrategyEntryGuardService)
                ReflectionTestUtils.getField(f.service(), "entryGuardService");
            when(guard.tryClaim(any(), any(), any(), any())).thenReturn(true);
            var records = (org.dromara.quant.execution.ExecutionRecordService)
                ReflectionTestUtils.getField(f.service(), "executionRecordService");
            when(records.find(any(), any())).thenThrow(new IllegalStateException("database unavailable"));
            var execution = (org.dromara.quant.execution.TradeExecutionApplicationService)
                ReflectionTestUtils.getField(f.service(), "executionService");
            ReflectionTestUtils.setField(f.runtime(), "leaseSnapshot",
                new org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.LeaseSnapshot(3L,
                    System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1)));
            ReflectionTestUtils.setField(f.runtime(), "positionFactsReady", true);
            ReflectionTestUtils.setField(f.runtime(), "marketStreamReady", true);
            ReflectionTestUtils.invokeMethod(f.service(), "onMarketEvent", f.runtime(),
                new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupReady", true);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupProofGeneration", 0L);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupEpoch", 3L);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupConfirmedAt", Instant.now().minusSeconds(1));
            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE,
                Instant.now(), false, Instant.now(), BigDecimal.ZERO, BigDecimal.ZERO);

            ReflectionTestUtils.invokeMethod(f.service(), "evaluateEntry", f.runtime(), context, null, null);
            verify(records, timeout(3000)).find(any(), any());
            verify(guard, never()).release(any(), any(), any(), any());
            verify(execution, never()).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
            assertNull(state.getPendingAction());
            assertEquals("CLOSED", state.getStatus());
        } finally {
            f.service().destroy();
        }
    }

    private void verifyOpenFailure(boolean unknown) throws Exception {
        verifyOpenFailure(unknown, false);
    }

    private void verifyOpenFailure(boolean unknown, boolean capacityBlocked) throws Exception {
        var f = new StrategyRuntimeSafetyTest().fixture();
        try {
            ReflectionTestUtils.setField(f.runtime(), "position", null);
            var state = (QuantStrategyPositionState) ReflectionTestUtils.getField(f.runtime(), "state");
            state.setStatus("CLOSED");
            state.setPositionQty(BigDecimal.ZERO);
            var symbolConfig = (QuantStrategySymbol) ReflectionTestUtils.getField(f.runtime(), "strategySymbol");
            symbolConfig.setOpenRatio(new BigDecimal("0.1"));
            ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(f.runtime(), "reconciling")).set(true);
            var gateway = (ExchangeGateway) ReflectionTestUtils.getField(f.service(), "gateway");
            var fillAudit = (org.dromara.quant.execution.StrategyFillAuditService) ReflectionTestUtils.getField(f.service(), "fillAudit");
            when(fillAudit.isPositionProjectionReady(f.instance())).thenReturn(true);
            var capacity = (org.dromara.quant.risk.OpenCapacityService) ReflectionTestUtils.getField(f.service(), "openCapacityService");
            when(capacity.availableBalance(any(), nullable(org.dromara.quant.market.AccountBalanceSnapshot.class))).thenReturn(new BigDecimal("100"));
            when(f.plugin().evaluateEntry(any(), anyMap())).thenReturn(Optional.of(new EntrySignal(EntrySignal.Direction.LONG, "test")));
            var guard = (org.dromara.quant.runtime.coordination.StrategyEntryGuardService) ReflectionTestUtils.getField(f.service(), "entryGuardService");
            when(guard.tryClaim(any(), any(), any(), any())).thenReturn(true);
            var records = (org.dromara.quant.execution.ExecutionRecordService) ReflectionTestUtils.getField(f.service(), "executionRecordService");
            var attempted = new java.util.concurrent.atomic.AtomicBoolean();
            var record = new org.dromara.quant.execution.domain.QuantExecutionRecord();
            record.setExecutionStatus(unknown ? "UNKNOWN" : "FAILED");
            when(records.find(any(), any())).thenAnswer(i -> attempted.get() ? record : null);
            var execution = (org.dromara.quant.execution.TradeExecutionApplicationService) ReflectionTestUtils.getField(f.service(), "executionService");
            doAnswer(i -> {
                assertEquals("CLOSED", state.getStatus(), "cleanup must run before pending overwrites close evidence");
                assertNull(state.getPendingAction());
                return null;
            }).when(execution).releaseClosedOpenReservationsForRuntime(any(), any(), any(), any());
            var capacityState = new java.util.concurrent.atomic.AtomicReference<>("occupied");
            doAnswer(i -> {
                if ("occupied".equals(capacityState.get())) {
                    throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("账户最大持仓数已达到", true);
                }
                return null;
            }).when(execution).requireOpenCapacityForRuntime(any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(),
                nullable(org.dromara.quant.market.AccountBalanceSnapshot.class));
            when(execution.openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any())).thenAnswer(i -> {
                attempted.set(true);
                if (unknown) {
                    throw new IllegalStateException("timeout", new java.net.SocketTimeoutException());
                }
                if (capacityBlocked) {
                    throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("账户最大持仓数已达到", true);
                }
                throw new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-4023, "step size");
            });
            var states = (org.dromara.quant.runtime.service.StrategyPositionStateService) ReflectionTestUtils.getField(f.service(), "stateService");
            doAnswer(i -> {
                state.setStatus("CLOSED");
                state.setPositionQty(BigDecimal.ZERO);
                state.setPendingAction(null);
                return null;
            }).when(states).markClosed(state);
            ReflectionTestUtils.setField(f.runtime(), "leaseSnapshot", new org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService.LeaseSnapshot(3L, System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1)));
            ReflectionTestUtils.setField(f.runtime(), "positionFactsReady", true);
            ReflectionTestUtils.setField(f.runtime(), "marketStreamReady", true);
            ReflectionTestUtils.invokeMethod(f.service(), "onMarketEvent", f.runtime(), new ExchangeGateway.MarketEvent("CONNECTED", "BTCUSDT", "1m", null, null, Instant.now()));
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupReady", true);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupProofGeneration", 0L);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupEpoch", 3L);
            ReflectionTestUtils.setField(f.runtime(), "entryProtectionCleanupConfirmedAt", Instant.now().minusSeconds(1));
            var context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE, Instant.now(), false, Instant.now(), BigDecimal.ZERO,
                BigDecimal.ZERO);
            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(f.service(), "evaluateEntry", f.runtime(), context, null, null));
            assertTrue(attempted.get(), "test must actually attempt execution");
            var order = inOrder(execution);
            order.verify(execution).releaseClosedOpenReservationsForRuntime(any(), any(), any(), any());
            order.verify(execution).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
            assertTrue((boolean) ReflectionTestUtils.getField(f.runtime(), "marketHealthy"));
            assertEquals(unknown ? "OPEN_PENDING" : "CLOSED", state.getStatus());
            if (unknown) {
                assertTrue(Boolean.TRUE.equals(state.getRecoveryRequired()));
                verify(guard, never()).release(any(), any(), any(), any());
            } else {
                verify(guard).release(any(), any(), any(), any());
                assertNull(state.getPendingAction());
                assertEquals(0, state.getPositionQty().signum());
                verify((org.dromara.quant.runtime.service.StrategyPositionStateService) ReflectionTestUtils.getField(f.service(), "stateService")).markClosed(state);
            }
            ReflectionTestUtils.invokeMethod(f.service(), "evaluateEntry", f.runtime(), context, null, null);
            verify(execution, times(1)).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
            // 价格或行情时间变化不能绕过执行退避，策略仍会评估信号。
            var changedPrice = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("101"), BigDecimal.ONE, context.klineOpenTime(), false, context.eventTime()
                , BigDecimal.ZERO, BigDecimal.ZERO);
            ReflectionTestUtils.invokeMethod(f.service(), "evaluateEntry", f.runtime(), changedPrice, null, null);
            verify(execution, times(1)).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
            var fresh = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("102"), BigDecimal.ONE, context.klineOpenTime(), false,
                context.eventTime().plusMillis(1), BigDecimal.ZERO, BigDecimal.ZERO);
            ReflectionTestUtils.invokeMethod(f.service(), "evaluateEntry", f.runtime(), fresh, null, null);
            verify(execution, times(1)).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
            if (!unknown) {
                var retryGate = ReflectionTestUtils.getField(f.runtime(), "entryRetryGate");
                ReflectionTestUtils.setField(retryGate, "nextCheckAt", 0L);
                if (capacityBlocked) {
                    ReflectionTestUtils.invokeMethod(f.service(), "evaluateEntry", f.runtime(), fresh, null, null);
                    verify(execution, times(1)).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
                    capacityState.set("released");
                    ReflectionTestUtils.setField(retryGate, "nextCheckAt", 0L);
                }
                ReflectionTestUtils.invokeMethod(f.service(), "evaluateEntry", f.runtime(), fresh, null, null);
                verify(execution, times(2)).openByRuntime(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
            }
            verify(gateway, never()).queryAccount(any());
        } finally {
            f.service().destroy();
        }
    }

}
