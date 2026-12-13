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

            var evaluation = new java.util.concurrent.FutureTask<Void>(() -> {
                var evaluation = new java.util.concurrent.FutureTask<Void>(() -> {
                var evaluation = new java.util.concurrent.FutureTask<Void>(() -> {
                ReflectionTestUtils.invokeMethod(f.service(), "evaluateEntry", f.runtime(), context, null, null);
                return null;
            });
            Thread.ofVirtual().start(evaluation);
                return null;
            });
            Thread.ofVirtual().start(evaluation);
                return null;
            });
            Thread.ofVirtual().start(evaluation);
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
            evaluation.get(3, java.util.concurrent.TimeUnit.SECONDS);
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
            evaluation.get(3, java.util.concurrent.TimeUnit.SECONDS);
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

            evaluation.get(3, java.util.concurrent.TimeUnit.SECONDS);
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

}
