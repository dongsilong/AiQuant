package org.dromara.quant.execution;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronization;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class TradeTimingTelemetryTest {
    @Test void noTransactionDoesNotInventCommittedEvent() {
        var fired=new AtomicInteger();
        TradeTimingTelemetry.afterCommit("TESTNET",fired::incrementAndGet);
        assertEquals(0,fired.get());
    }
    @Test void commitOnlyEventAndRollbackDoNotChangeTransactionOutcome() {
        var fired=new AtomicInteger();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();
        try {
            TradeTimingTelemetry.afterCommit("TESTNET",fired::incrementAndGet);
            TradeTimingTelemetry.afterCommit("TESTNET",() -> {throw new IllegalStateException("synthetic observer failure");});
            var callbacks=TransactionSynchronizationManager.getSynchronizations();
            assertEquals(0,fired.get());
            if (!TradeTimingTelemetry.enabled("TESTNET")) {
                assertTrue(callbacks.isEmpty());
                return;
            }
            assertEquals(2,callbacks.size());
            callbacks.forEach(x -> x.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            assertEquals(0,fired.get());
            assertDoesNotThrow(() -> callbacks.forEach(TransactionSynchronization::afterCommit));
            assertEquals(1,fired.get());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }
    @Test void realSpringTransactionLifecycleOnlyEmitsOnCommit() {
        var committed = new AtomicInteger();
        var rolledBack = new AtomicInteger();
        var observed = new AtomicInteger();
        var manager = new org.springframework.transaction.support.AbstractPlatformTransactionManager() {
            @Override protected Object doGetTransaction() { return new Object(); }
            @Override protected void doBegin(Object tx, org.springframework.transaction.TransactionDefinition def) { }
            @Override protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {
                committed.incrementAndGet();
            }
            @Override protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status) {
                rolledBack.incrementAndGet();
            }
        };
        var tx = new org.springframework.transaction.support.TransactionTemplate(manager);
        tx.executeWithoutResult(status -> {
            TradeTimingTelemetry.afterCommit("TESTNET",observed::incrementAndGet);
            assertEquals(0,observed.get());
            status.setRollbackOnly();
        });
        assertEquals(1,rolledBack.get());
        assertEquals(0,observed.get());
        tx.executeWithoutResult(status -> {
            TradeTimingTelemetry.afterCommit("TESTNET",observed::incrementAndGet);
            assertEquals(0,observed.get());
        });
        assertEquals(1,committed.get());
        assertEquals(TradeTimingTelemetry.enabled("TESTNET") ? 1 : 0,observed.get());
    }

    @Test void readObservationDoesNotRepeatOrAlterResultsAndExceptions() {
        var calls = new AtomicInteger();
        Object value = new Object();
        assertSame(value, TradeTimingTelemetry.observeRead("TESTNET","EXACT_ORDER","REQUEST","fixture",9L,
            () -> { calls.incrementAndGet(); return value; }));
        assertEquals(1,calls.get());
        var error = new IllegalStateException("fixture");
        assertSame(error,assertThrows(IllegalStateException.class,() ->
            TradeTimingTelemetry.observeRead("TESTNET","EXACT_TRADES","REQUEST","fixture",9L,() -> { calls.incrementAndGet(); throw error; })));
        assertNull(TradeTimingTelemetry.observeRead("TESTNET","OPENING_POSITIONS","SHARED_WAIT","fixture",null,() -> {calls.incrementAndGet();return null;}));
        assertEquals(3,calls.get());
    }

    @Test void onlyExplicitTestnetMayEnqueueStagesReadSpansAndAsyncCommitCallbacks() throws Exception {
        try(var capture=new TimingFixtureSupport.Events()) {
            var calls=new AtomicInteger();
            var callbacks=new AtomicInteger();
            for(String mode:new String[]{"LIVE","PAPER",null,"TESTNET"}) {
                String id="env-"+String.valueOf(mode);
                TradeTimingTelemetry.stage(mode,"ENV_FIXTURE",1L,2L,"LONG",3L,"cycle",1,id,4L,null);
                Object token=new Object();
                assertSame(token,TradeTimingTelemetry.observeRead(mode,"ENV_READ","REQUEST",id,4L,()->{
                    calls.incrementAndGet();return token;
                }));
                TransactionSynchronizationManager.setActualTransactionActive(true);
                TransactionSynchronizationManager.initSynchronization();
                try {
                    TradeTimingTelemetry.afterCommit(mode,()->{
                        callbacks.incrementAndGet();
                        TradeTimingTelemetry.stage(mode,"ENV_COMMIT",1L,2L,"LONG",3L,"cycle",1,id,4L,null);
                    });
                    var sync=TransactionSynchronizationManager.getSynchronizations();
                    assertEquals(TradeTimingTelemetry.enabled(mode)?1:0,sync.size());
                    try(var e=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                        e.submit(()->sync.forEach(TransactionSynchronization::afterCommit)).get();
                    }
                } finally {
                    TransactionSynchronizationManager.clearSynchronization();
                    TransactionSynchronizationManager.setActualTransactionActive(false);
                }
            }
            assertEquals(4,calls.get());
            assertEquals(TradeTimingTelemetry.enabled("TESTNET")?1:0,callbacks.get());
            if(TradeTimingTelemetry.enabled("TESTNET")) {
                capture.await("ENV_COMMIT","env-TESTNET");
                assertEquals(3,capture.lines().size());
                assertTrue(capture.lines().stream().allMatch(x->x.endsWith("runMode=TESTNET")));
                for(String mode:new String[]{"LIVE","PAPER","null"}) {
                    String key=TradeTimingTelemetry.key("env-"+mode);
                    assertFalse(capture.lines().stream().anyMatch(x->x.contains(key)));
                }
            } else assertTrue(capture.isEmpty());
        }
    }

    @Test void onlyExistingExactScopedCredentialFactsCanAuthorizeObservation() {
        assertNull(TradeTimingTelemetry.scopedMode(1L));
        try(var scope=TradeTimingTelemetry.credentialScope(1L)) {
            assertNull(TradeTimingTelemetry.scopedMode(1L));
            TradeTimingTelemetry.observeCredentialMode(2L,"TESTNET");
            assertNull(TradeTimingTelemetry.scopedMode(1L));
            TradeTimingTelemetry.observeCredentialMode(1L,"TESTNET");
            assertEquals(TradeTimingTelemetry.enabled("TESTNET")?"TESTNET":null,TradeTimingTelemetry.scopedMode(1L));
            try(var nested=TradeTimingTelemetry.credentialScope(1L)) {
                TradeTimingTelemetry.observeCredentialMode(1L,"LIVE");
                assertNull(TradeTimingTelemetry.scopedMode(1L));
            }
            TradeTimingTelemetry.observeCredentialMode(1L,"LIVE");
            TradeTimingTelemetry.observeCredentialMode(1L,"TESTNET");
            assertNull(TradeTimingTelemetry.scopedMode(1L),"Conflicting mode must fail closed");
        }
        assertNull(TradeTimingTelemetry.scopedMode(1L));
    }
    @Test void nestedReadAndSharedFutureWaitMustNotInheritTestnetEnvironment() throws Exception {
        var calls=new AtomicInteger();
        Object token=new Object();
        try(var events=new TimingFixtureSupport.Events();var e=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var shared=new java.util.concurrent.CompletableFuture<Object>();
            shared.complete(token);
            assertSame(token,TradeTimingTelemetry.observeRead("TESTNET","OUTER","REQUEST","outer-key",null,()->{
                calls.incrementAndGet();
                return TradeTimingTelemetry.observeRead("LIVE","NESTED","REQUEST","live-key",null,()->{
                    calls.incrementAndGet();return token;
                });
            }));
            try(var scope=TradeTimingTelemetry.credentialScope(1L)) {
                TradeTimingTelemetry.observeCredentialMode(1L,"TESTNET");
                assertSame(token,e.submit(()->{
                    assertNull(TradeTimingTelemetry.scopedMode(1L));
                    return TradeTimingTelemetry.observeRead("LIVE","WAIT","SHARED_WAIT","live-wait",null,()->{
                        calls.incrementAndGet();return shared.join();
                    });
                }).get());
                assertSame(token,e.submit(()->TradeTimingTelemetry.observeRead(null,"WAIT","SHARED_WAIT","unknown-wait",null,()->{
                    calls.incrementAndGet();return shared.join();
                })).get());
                assertSame(token,e.submit(()->TradeTimingTelemetry.observeRead("PAPER","WAIT","SHARED_WAIT","paper-wait",null,()->{
                    calls.incrementAndGet();return shared.join();
                })).get());
                assertSame(token,e.submit(()->TradeTimingTelemetry.observeRead("TESTNET","WAIT","SHARED_WAIT","testnet-wait",null,()->{
                    calls.incrementAndGet();return shared.join();
                })).get());
            }
            assertNull(TradeTimingTelemetry.scopedMode(1L));assertEquals(6,calls.get());
            if(TradeTimingTelemetry.enabled("TESTNET")) {
                long until=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
                while(events.lines().size()<2&&System.nanoTime()<until)Thread.sleep(10);
                assertEquals(2,events.lines().size());
                assertTrue(events.lines().stream().allMatch(x->x.endsWith("runMode=TESTNET")));
            } else assertTrue(events.isEmpty());
        }
    }

    @Test void correlationHashIsStableAndProcessIdentityStable() {
        assertEquals(TradeTimingTelemetry.key("a"),TradeTimingTelemetry.key("a"));
        assertNotEquals(TradeTimingTelemetry.key("a"),TradeTimingTelemetry.key("A"));
        assertNull(TradeTimingTelemetry.key(""));
        assertEquals(64,TradeTimingTelemetry.key("a").length());
        assertEquals(TradeTimingTelemetry.process(),TradeTimingTelemetry.process());
    }
}
