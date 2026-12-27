package org.dromara.quant.strategy.dualhedge.hedge.service;

import java.time.Instant;
import java.math.BigDecimal;
import java.util.List;
import org.dromara.quant.execution.PrivateReductionFillHint;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.SyncTaskExecutor;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class DualHedgePrivateFillWakeTest {
    @Test void slotReleaseSignalIsPublishedOnlyAfterTheVerifiedReleaseCommits() {
        var mapper = mock(org.dromara.quant.execution.mapper.LiveOrderDispatchMapper.class);
        var manager = mock(org.springframework.transaction.PlatformTransactionManager.class);
        var pubs = mock(org.springframework.context.ApplicationEventPublisher.class);
        when(manager.getTransaction(any())).thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        when(mapper.acknowledge(3L,"key",10L)).thenReturn(1);
        when(mapper.release(3L,"BTCUSDT","key")).thenReturn(1);
        var disp = new org.dromara.quant.execution.LiveOrderDispatcher(mapper, manager);
        disp.setEventPublisher(pubs);
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            disp.acknowledged(new org.dromara.quant.execution.LiveOrderDispatcher.Ticket(3L,"BTCUSDT","key"),10L);
            verifyNoInteractions(pubs);
            var callbacks=org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations();
            assertEquals(1,callbacks.size());
            callbacks.forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
            verify(pubs).publishEvent(new org.dromara.quant.execution.LiveOrderDispatcher.SlotReleased(3L,"BTCUSDT"));
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test void streamRequiresAHedgeReductionWithRealTradeIdentity() {
        var at = Instant.now();
        assertTrue(PrivateReductionFillHint.from(3L,"TESTNET", new ExchangeGateway.OrderFill("BTCUSDT",4L,5L,"SELL","LONG",
            BigDecimal.ONE,BigDecimal.ONE,BigDecimal.TEN,at)).isPresent());
        assertTrue(PrivateReductionFillHint.from(3L,"TESTNET", new ExchangeGateway.OrderFill("BTCUSDT",4L,5L,"BUY","LONG",
            BigDecimal.ONE,BigDecimal.ONE,BigDecimal.TEN,at)).isEmpty());
        assertTrue(PrivateReductionFillHint.from(3L,"TESTNET", new ExchangeGateway.OrderFill("BTCUSDT",4L,null,"SELL","LONG",
            BigDecimal.ONE,BigDecimal.ONE,BigDecimal.TEN,at)).isEmpty());
        assertTrue(PrivateReductionFillHint.from(3L,"PAPER", new ExchangeGateway.OrderFill("BTCUSDT",4L,5L,"SELL","LONG",
            BigDecimal.ONE,BigDecimal.ONE,BigDecimal.TEN,at)).isEmpty());
    }

    @Test void rejectedImmediateWakeRetainsPendingHintForScheduledDrain() {
        var mapper = mock(QuantStrategyHedgeRoundMapper.class);
        var coordinator = mock(DualHedgeRuntimeRecoveryCoordinator.class);
        var wakeScheduler = mock(java.util.concurrent.ScheduledExecutorService.class);
        doThrow(new java.util.concurrent.RejectedExecutionException()).when(wakeScheduler).execute(any());
        var queue = new DualHedgePrivateFillWake(mapper, coordinator, new SyncTaskExecutor(), wakeScheduler);
        var hint = new PrivateReductionFillHint(3L,"TESTNET","BTCUSDT","LONG",123L,Instant.now());
        var target = new QuantStrategyHedgeRoundMapper.ProtectionWakeTarget(5L,6L,7L,"a");
        when(mapper.findProtectionWakeCandidates(eq(3L),eq("BTCUSDT"),eq("LONG"),any())).thenReturn(List.of(target));
        when(coordinator.tryVerifyPrivateChild(hint,target)).thenReturn(true);
        queue.accept(hint);
        verifyNoInteractions(mapper, coordinator);
        queue.drain();
        verify(coordinator).tryVerifyPrivateChild(hint,target);
    }

    @Test void ingressNeverTouchesDatabaseAndDuplicateHintsCoalesceWithoutCrossAccountRecovery() {
        var mapper = mock(QuantStrategyHedgeRoundMapper.class);
        var coordinator = mock(DualHedgeRuntimeRecoveryCoordinator.class);
        var wakeScheduler = mock(java.util.concurrent.ScheduledExecutorService.class);
        var queue = new DualHedgePrivateFillWake(mapper, coordinator, new SyncTaskExecutor(), wakeScheduler);
        var first = new PrivateReductionFillHint(3L,"TESTNET","BTCUSDT","LONG",123L,Instant.now());
        var other = new PrivateReductionFillHint(4L,"TESTNET","BTCUSDT","LONG",123L,Instant.now());
        var target = new QuantStrategyHedgeRoundMapper.ProtectionWakeTarget(5L,6L,7L,"a");
        when(mapper.findProtectionWakeCandidates(eq(3L),eq("BTCUSDT"),eq("LONG"),any())).thenReturn(List.of(target));
        when(mapper.findProtectionWakeCandidates(eq(4L),eq("BTCUSDT"),eq("LONG"),any())).thenReturn(List.of(target,target));
        when(coordinator.tryVerifyPrivateChild(first,target)).thenReturn(true);
        queue.accept(first);queue.accept(first);queue.accept(other);
        verifyNoInteractions(mapper,coordinator);
        var wake = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(wakeScheduler, times(1)).execute(wake.capture());
        wake.getValue().run();
        queue.drain();queue.drain();
        verify(coordinator,times(1)).tryVerifyPrivateChild(first,target);
        verifyNoMoreInteractions(coordinator);
    }
}
