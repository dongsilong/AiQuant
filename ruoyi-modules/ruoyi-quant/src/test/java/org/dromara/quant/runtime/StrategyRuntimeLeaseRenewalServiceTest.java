package org.dromara.quant.runtime;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseRenewalService;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.MarketRuntime;
import org.dromara.quant.strategy.StrategyPlugin;
import org.dromara.quant.strategy.StrategyRuntimeExtensionCoordinator;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class StrategyRuntimeLeaseRenewalServiceTest {

    @Test
    void updatesLeaseSnapshotOnlyAfterRenewalTaskCompletesUnderTheLeaseLock() {
        var leaseService = mock(StrategyRuntimeLeaseService.class);
        var extensions = mock(StrategyRuntimeExtensionCoordinator.class);
        var service = new StrategyRuntimeLeaseRenewalService(leaseService, extensions);
        var executor = mock(ExecutorService.class);
        var task = new AtomicReference<Runnable>();
        doAnswer(invocation -> {
            task.set(invocation.getArgument(0));
            return null;
        }).when(executor).execute(any(Runnable.class));
        ReflectionTestUtils.setField(service, "leaseRenewalExecutor", executor);

        ActiveRuntime runtime = runtime("LIVE");
        var previous = new StrategyRuntimeLeaseService.LeaseSnapshot(1L, 100L);
        var renewed = new StrategyRuntimeLeaseService.LeaseSnapshot(2L, 200L);
        runtime.updateLeaseSnapshot(previous);
        when(leaseService.acquireOrRenewSnapshot(7L, 3L, "BTCUSDT", 1L)).thenReturn(renewed);

        service.renew(List.of(runtime));

        assertSame(previous, runtime.leaseSnapshot());
        assertTrue(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(runtime, "leaseRenewing")).get());
        assertNotNull(task.get());

        task.get().run();

        assertSame(renewed, runtime.leaseSnapshot());
        assertFalse(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(runtime, "leaseRenewing")).get());
        assertFalse(runtime.leaseOperationLock.isLocked());
        verify(extensions).renewActiveRuntimeLeases();
        verify(leaseService).acquireOrRenewSnapshot(7L, 3L, "BTCUSDT", 1L);
        service.close();
        verify(executor).shutdownNow();
    }

    @Test
    void doesNotRenewPaperOrClosedRuntime() {
        var leaseService = mock(StrategyRuntimeLeaseService.class);
        var extensions = mock(StrategyRuntimeExtensionCoordinator.class);
        var service = new StrategyRuntimeLeaseRenewalService(leaseService, extensions);
        var executor = mock(ExecutorService.class);
        ReflectionTestUtils.setField(service, "leaseRenewalExecutor", executor);

        ActiveRuntime paper = runtime("PAPER");
        ActiveRuntime closed = runtime("LIVE");
        closed.closed = true;

        service.renew(List.of(paper, closed));

        verify(extensions).renewActiveRuntimeLeases();
        verifyNoInteractions(executor, leaseService);
        service.close();
    }

    @Test
    void keepsPreviousSnapshotWhenRenewalCannotConfirmANewEpoch() {
        var leaseService = mock(StrategyRuntimeLeaseService.class);
        var extensions = mock(StrategyRuntimeExtensionCoordinator.class);
        var service = new StrategyRuntimeLeaseRenewalService(leaseService, extensions);
        var executor = mock(ExecutorService.class);
        var task = new AtomicReference<Runnable>();
        doAnswer(invocation -> {
            task.set(invocation.getArgument(0));
            return null;
        }).when(executor).execute(any(Runnable.class));
        ReflectionTestUtils.setField(service, "leaseRenewalExecutor", executor);

        ActiveRuntime runtime = runtime("LIVE");
        var previous = new StrategyRuntimeLeaseService.LeaseSnapshot(1L, 100L);
        runtime.updateLeaseSnapshot(previous);
        when(leaseService.acquireOrRenewSnapshot(7L, 3L, "BTCUSDT", 1L)).thenReturn(null);

        service.renew(List.of(runtime));
        task.get().run();

        assertSame(previous, runtime.leaseSnapshot());
        assertFalse(((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(runtime, "leaseRenewing")).get());
        verify(leaseService).acquireOrRenewSnapshot(7L, 3L, "BTCUSDT", 1L);
        service.close();
    }

    private static ActiveRuntime runtime(String runMode) {
        var instance = new QuantStrategyInstance();
        instance.setId(7L);
        var strategy = new QuantStrategy();
        var binding = new QuantStrategySymbol();
        var credential = new QuantCredential();
        credential.setId(3L);
        credential.setCredentialRuntimeVersion(1L);
        credential.setRunMode(runMode);
        var symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        return new ActiveRuntime(instance, strategy, binding, credential, symbol,
            mock(StrategyPlugin.class), java.util.Map.of(), new MarketRuntime());
    }
}
