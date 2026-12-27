package org.dromara.quant.exchange.binance;

import org.dromara.quant.exchange.ExchangeMarketPort;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RestRequestSchedulerTest {
    @Test
    void manualBlockReportsReasonAndDoesNotSuggestAutomaticRetry() {
        var scheduler = new RestRequestScheduler(1);
        scheduler.blockUntilManualReset();

        var failure = assertThrows(ExchangeMarketPort.RequestDeferredException.class,
            () -> scheduler.acquire(RestRequestScheduler.Kind.POSITION_VERIFY));

        assertEquals("MANUAL_BLOCK", failure.reason());
        assertEquals("POSITION_VERIFY", failure.kind());
        assertEquals(0L, failure.retryAfterMillis());
        assertEquals(5, failure.queueSizes().length);
    }

    @Test
    void cooldownReportsRemainingDelay() {
        var scheduler = new RestRequestScheduler(1);
        scheduler.deferFor(2_000L);

        var failure = assertThrows(ExchangeMarketPort.RequestDeferredException.class,
            () -> scheduler.acquire(RestRequestScheduler.Kind.ACCOUNT));

        assertEquals("BLOCKED_UNTIL", failure.reason());
        assertEquals("ACCOUNT", failure.kind());
        assertTrue(failure.retryAfterMillis() > 0L);
        assertEquals(0, failure.queueSize());
    }

    @Test
    void acceptsObservedBurstAndRejectsRequestsAboveTheBurstCapacity() {
        var scheduler = new RestRequestScheduler(1);

        assertThrows(IllegalArgumentException.class,
            () -> scheduler.acquire(RestRequestScheduler.Kind.BACKGROUND, 81));
    }


    @Test
    void admitsObservedAccountProtectionAndIncomeBurstWithinTheConfiguredCapacity() {
        var scheduler = new RestRequestScheduler(50);

        assertDoesNotThrow(() -> scheduler.acquire("demo-fapi.binance.com", RestRequestScheduler.Kind.PROTECTION_VERIFY, 40));
        assertDoesNotThrow(() -> scheduler.acquire("demo-fapi.binance.com", RestRequestScheduler.Kind.ACCOUNT, 5));
        assertDoesNotThrow(() -> scheduler.acquire("fapi.binance.com", RestRequestScheduler.Kind.ACCOUNT, 5));
        assertDoesNotThrow(() -> scheduler.acquire("demo-fapi.binance.com", RestRequestScheduler.Kind.BACKGROUND, 30));
    }

    @Test
    void accountWideConditionalListDoesNotShareExactProtectionFifoOrChangeRequestCost() throws InterruptedException {
        var bulk = new okhttp3.Request.Builder().url("https://fapi.binance.com/fapi/v1/openAlgoOrders").get().build();
        var scoped = new okhttp3.Request.Builder().url("https://fapi.binance.com/fapi/v1/openAlgoOrders?symbol=BTCUSDT").get().build();
        var exact = new okhttp3.Request.Builder().url("https://fapi.binance.com/fapi/v1/algoOrder?algoId=1").get().build();
        var original = RestRequestScheduler.Kind.PROTECTION_VERIFY;
        assertEquals(40, BinanceGatewayAdapter.restRequestWeight(bulk));
        assertEquals(RestRequestScheduler.Kind.ACCOUNT,BinanceGatewayAdapter.scheduledKind(bulk,original,40));
        assertEquals(1,BinanceGatewayAdapter.restRequestWeight(scoped));
        assertEquals(original,BinanceGatewayAdapter.scheduledKind(scoped,original,1));
        assertEquals(original,BinanceGatewayAdapter.scheduledKind(exact,original,1));
        var scheduler = new RestRequestScheduler(50);
        scheduler.acquire(RestRequestScheduler.Kind.TRADE,80);
        var bulkDone = new java.util.concurrent.CountDownLatch(1);
        var exactDone = new java.util.concurrent.CountDownLatch(1);
        var error = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread bulkWorker = Thread.startVirtualThread(() -> {
            try { scheduler.acquire("fapi.binance.com",BinanceGatewayAdapter.scheduledKind(bulk,original,40),40); }
            catch (Throwable ex) { error.compareAndSet(null,ex); }
            finally { bulkDone.countDown(); }
        });
        // Wait until bulk is actually queued before issuing the critical request.
        for (int i = 0; i < 100 && bulkWorker.getState() != Thread.State.TIMED_WAITING && bulkWorker.getState() != Thread.State.WAITING; i++) Thread.sleep(5);
        assertTrue(bulkWorker.getState() == Thread.State.TIMED_WAITING || bulkWorker.getState() == Thread.State.WAITING);
        Thread exactWorker = Thread.startVirtualThread(() -> {
            try { scheduler.acquire("fapi.binance.com",BinanceGatewayAdapter.scheduledKind(exact,original,1),1); }
            catch (Throwable ex) { error.compareAndSet(null,ex); }
            finally { exactDone.countDown(); }
        });
        try {
            assertTrue(exactDone.await(700,java.util.concurrent.TimeUnit.MILLISECONDS));
            assertEquals(1,bulkDone.getCount(),"40-weight account list may not block 1-weight exact protection");
            assertTrue(bulkDone.await(4,java.util.concurrent.TimeUnit.SECONDS));
            assertNull(error.get());
        } finally {
            bulkWorker.interrupt(); exactWorker.interrupt(); bulkWorker.join(1000); exactWorker.join(1000);
        }
    }

    @Test
    void protectionVerificationIsReservedAheadOfTradeRequests() throws InterruptedException {
        var scheduler = new RestRequestScheduler(200);
        scheduler.acquire(RestRequestScheduler.Kind.BACKGROUND, 80);

        var sequence = new java.util.concurrent.atomic.AtomicInteger();
        var tradeOrder = new java.util.concurrent.atomic.AtomicInteger();
        var protectionOrder = new java.util.concurrent.atomic.AtomicInteger();
        var requestFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var tradeDone = new java.util.concurrent.CountDownLatch(1);
        var protectionDone = new java.util.concurrent.CountDownLatch(1);
        Thread trade = new Thread(() -> {
            try {
                scheduler.acquire(RestRequestScheduler.Kind.TRADE, 1);
                tradeOrder.set(sequence.incrementAndGet());
            } catch (Throwable ex) {
                requestFailure.compareAndSet(null, ex);
            } finally {
                tradeDone.countDown();
            }
        });
        Thread protection = new Thread(() -> {
            try {
                scheduler.acquire(RestRequestScheduler.Kind.PROTECTION_VERIFY, 1);
                protectionOrder.set(sequence.incrementAndGet());
            } catch (Throwable ex) {
                requestFailure.compareAndSet(null, ex);
            } finally {
                protectionDone.countDown();
            }
        });
        try {
            trade.start();
            Thread.sleep(50L);
            protection.start();

            assertTrue(protectionDone.await(1, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(tradeDone.await(1, java.util.concurrent.TimeUnit.SECONDS));
            assertNull(requestFailure.get());
            assertTrue(protectionOrder.get() < tradeOrder.get(),
                "protection verification must receive the next available token before trade traffic");
        } finally {
            trade.interrupt();
            protection.interrupt();
            trade.join(1_000L);
            protection.join(1_000L);
        }
    }

    @Test
    void agedAccountRequestReservesItsWeightFromBackgroundReads() throws InterruptedException {
        var scheduler = new RestRequestScheduler(50);
        scheduler.acquire(RestRequestScheduler.Kind.TRADE, 80);

        var sequence = new java.util.concurrent.atomic.AtomicInteger();
        var accountOrder = new java.util.concurrent.atomic.AtomicInteger();
        var backgroundOrder = new java.util.concurrent.atomic.AtomicInteger();
        var requestFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var accountDone = new java.util.concurrent.CountDownLatch(1);
        var backgroundDone = new java.util.concurrent.CountDownLatch(1);
        Thread account = new Thread(() -> {
            try {
                scheduler.acquire(RestRequestScheduler.Kind.ACCOUNT, 20);
                accountOrder.set(sequence.incrementAndGet());
            } catch (Throwable ex) {
                requestFailure.compareAndSet(null, ex);
            } finally {
                accountDone.countDown();
            }
        });
        Thread background = new Thread(() -> {
            try {
                scheduler.acquire(RestRequestScheduler.Kind.BACKGROUND, 30);
                backgroundOrder.set(sequence.incrementAndGet());
            } catch (Throwable ex) {
                requestFailure.compareAndSet(null, ex);
            } finally {
                backgroundDone.countDown();
            }
        });
        try {
            account.start();
            Thread.sleep(300L);
            background.start();

            assertTrue(accountDone.await(2, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(backgroundDone.await(2, java.util.concurrent.TimeUnit.SECONDS));
            assertNull(requestFailure.get());
            assertTrue(accountOrder.get() < backgroundOrder.get(),
                "aged account request must reserve its remaining weight before background reads");
        } finally {
            account.interrupt();
            background.interrupt();
            account.join(1_000L);
            background.join(1_000L);
        }
    }

    @Test
    void agedBackgroundRequestCannotReserveWeightAheadOfAccountRequests() throws InterruptedException {
        var scheduler = new RestRequestScheduler(100);
        scheduler.acquire(RestRequestScheduler.Kind.TRADE, 80);

        var backgroundDone = new java.util.concurrent.CountDownLatch(1);
        var accountDone = new java.util.concurrent.CountDownLatch(1);
        var requestFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread background = new Thread(() -> {
            try {
                scheduler.acquire(RestRequestScheduler.Kind.BACKGROUND, 30);
            } catch (Throwable ex) {
                requestFailure.compareAndSet(null, ex);
            } finally {
                backgroundDone.countDown();
            }
        });
        Thread account = new Thread(() -> {
            try {
                scheduler.acquire(RestRequestScheduler.Kind.ACCOUNT, 20);
            } catch (Throwable ex) {
                requestFailure.compareAndSet(null, ex);
            } finally {
                accountDone.countDown();
            }
        });
        try {
            background.start();
            Thread.sleep(2_100L);
            account.start();

            assertTrue(accountDone.await(1, java.util.concurrent.TimeUnit.SECONDS),
                "account request must use available weight before an aged background read");
            assertFalse(backgroundDone.await(100, java.util.concurrent.TimeUnit.MILLISECONDS),
                "background read must not consume weight reserved for the account request");
            assertNull(requestFailure.get());
        } finally {
            background.interrupt();
            account.interrupt();
            background.join(1_000L);
            account.join(1_000L);
        }
    }

    @Test
    void liveAndTestnetRequestsShareTheSameGlobalTokenBudget() throws InterruptedException {
        var scheduler = new RestRequestScheduler(100);
        scheduler.acquire("fapi.binance.com", RestRequestScheduler.Kind.BACKGROUND, 80);

        var liveDone = new java.util.concurrent.CountDownLatch(1);
        var testnetDone = new java.util.concurrent.CountDownLatch(1);
        var requestFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread live = new Thread(() -> {
            try {
                scheduler.acquire("fapi.binance.com", RestRequestScheduler.Kind.BACKGROUND, 1);
            } catch (Throwable ex) {
                requestFailure.compareAndSet(null, ex);
            } finally {
                liveDone.countDown();
            }
        });
        Thread testnet = new Thread(() -> {
            try {
                scheduler.acquire("testnet.binancefuture.com", RestRequestScheduler.Kind.BACKGROUND, 1);
            } catch (Throwable ex) {
                requestFailure.compareAndSet(null, ex);
            } finally {
                testnetDone.countDown();
            }
        });
        try {
            live.start();
            Thread.sleep(30L);
            testnet.start();

            assertTrue(liveDone.await(2, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(testnetDone.await(2, java.util.concurrent.TimeUnit.SECONDS));
            assertNull(requestFailure.get());
        } finally {
            live.interrupt();
            testnet.interrupt();
            live.join(1_000L);
            testnet.join(1_000L);
        }
    }

    @Test
    void queueTimeoutIncludesTheWaitingTicketInQueueSnapshot() {
        var scheduler = new RestRequestScheduler(60_000L);
        scheduler.acquire(RestRequestScheduler.Kind.TRADE, 80);

        var failure = assertThrows(ExchangeMarketPort.RequestDeferredException.class,
            () -> scheduler.acquire(RestRequestScheduler.Kind.TRADE, 1));

        assertEquals("QUEUE_TIMEOUT", failure.reason());
        assertEquals(1, failure.queueSize());
        assertEquals(1, failure.queueSizes()[RestRequestScheduler.Kind.TRADE.ordinal()]);
    }

    @Test
    void diagnosticsExposeSharedBudgetAndPerEnvironmentQueueState() {
        var scheduler = new RestRequestScheduler(50);

        String diagnostics = scheduler.diagnostics();

        assertTrue(diagnostics.contains("availableTokens=80.00"));
        assertTrue(diagnostics.contains("ACCOUNT_LIVE=0(oldestWaitMs=0)"));
        assertTrue(diagnostics.contains("BACKGROUND_TESTNET=0(oldestWaitMs=0)"));
    }

    @Test
    void queueKindsKeepPositionVerificationAheadOfInformationalReads() {
        assertEquals(0, RestRequestScheduler.Kind.TRADE.ordinal());
        assertEquals(1, RestRequestScheduler.Kind.PROTECTION_VERIFY.ordinal());
        assertEquals(2, RestRequestScheduler.Kind.POSITION_VERIFY.ordinal());
        assertEquals(3, RestRequestScheduler.Kind.ACCOUNT.ordinal());
        assertEquals(4, RestRequestScheduler.Kind.BACKGROUND.ordinal());
    }
    @Test
    void liveQueueCapacityDoesNotRejectTestnetRequests() throws InterruptedException {
        var scheduler = new RestRequestScheduler(60_000L);
        scheduler.acquire("fapi.binance.com", RestRequestScheduler.Kind.BACKGROUND, 80);

        var liveWaiters = new java.util.ArrayList<Thread>();
        for (int i = 0; i < 16; i++) {
            Thread waiter = new Thread(() -> {
                try {
                    scheduler.acquire("fapi.binance.com", RestRequestScheduler.Kind.BACKGROUND, 1);
                } catch (ExchangeMarketPort.RequestDeferredException ignored) {
                    // The saturated test scheduler is expected to time out or be interrupted.
                }
            });
            liveWaiters.add(waiter);
            waiter.start();
        }

        Thread testnetWaiter = null;
        try {
            long liveQueueDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (!scheduler.diagnostics().contains("BACKGROUND_LIVE=16(") && System.nanoTime() < liveQueueDeadline) {
                Thread.sleep(5L);
            }
            assertTrue(scheduler.diagnostics().contains("BACKGROUND_LIVE=16("),
                "LIVE queue should reach its own capacity");

            testnetWaiter = new Thread(() -> {
                try {
                    scheduler.acquire("demo-fapi.binance.com", RestRequestScheduler.Kind.BACKGROUND, 1);
                } catch (ExchangeMarketPort.RequestDeferredException ignored) {
                    // The test only verifies that TESTNET can enter its independent queue.
                }
            });
            testnetWaiter.start();

            long testnetQueueDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(500L);
            while (!scheduler.diagnostics().contains("BACKGROUND_TESTNET=1(") && System.nanoTime() < testnetQueueDeadline) {
                Thread.sleep(5L);
            }
            assertTrue(scheduler.diagnostics().contains("BACKGROUND_LIVE=16(")
                    && scheduler.diagnostics().contains("BACKGROUND_TESTNET=1("),
                "TESTNET must be admitted while LIVE has reached its queue capacity");
        } finally {
            if (testnetWaiter != null) {
                testnetWaiter.interrupt();
                testnetWaiter.join(1_000L);
            }
            for (Thread waiter : liveWaiters) {
                waiter.interrupt();
            }
            for (Thread waiter : liveWaiters) {
                waiter.join(1_000L);
            }
        }
    }

    @Test
    void longTokenWaitDoesNotPollEveryTenMilliseconds() throws Exception {
        var scheduler = new RestRequestScheduler(50);
        scheduler.acquire(RestRequestScheduler.Kind.TRADE, 80);
        var acquired = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread worker = new Thread(() -> {
            try {
                scheduler.acquire(RestRequestScheduler.Kind.ACCOUNT, 40);
                acquired.countDown();
                release.await();
            } catch (Throwable ex) {
                failure.set(ex);
            }
        });
        worker.start();
        try {
            assertTrue(acquired.await(4, java.util.concurrent.TimeUnit.SECONDS));
            assertNull(failure.get());
            long waits = java.lang.management.ManagementFactory.getThreadMXBean()
                .getThreadInfo(worker.threadId()).getWaitedCount();
            System.out.println("40-weight token wait monitor count=" + waits);
            assertTrue(waits < 12, "long token wait should be event-driven, waits=" + waits);
        } finally {
            release.countDown();
            worker.join(1000);
        }
    }

    @Test
    void manualBlockWakesLongTokenWaitImmediately() throws Exception {
        var scheduler = new RestRequestScheduler(60_000);
        scheduler.acquire(RestRequestScheduler.Kind.TRADE, 80);
        var done = new java.util.concurrent.CountDownLatch(1);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread worker = new Thread(() -> {
            try {
                scheduler.acquire(RestRequestScheduler.Kind.ACCOUNT, 40);
            } catch (Throwable ex) {
                failure.set(ex);
            } finally {
                done.countDown();
            }
        });
        worker.start();
        try {
            long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (!scheduler.diagnostics().contains("ACCOUNT_LIVE=1(") && System.nanoTime() < until) {
                Thread.sleep(5);
            }
            assertTrue(scheduler.diagnostics().contains("ACCOUNT_LIVE=1("));
            scheduler.blockUntilManualReset();
            assertTrue(done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS));
            var deferred = assertInstanceOf(ExchangeMarketPort.RequestDeferredException.class, failure.get());
            assertEquals("MANUAL_BLOCK", deferred.reason());
        } finally {
            worker.interrupt();
            worker.join(1000);
        }
    }


    @Test
    void protectionCreateDoesNotWaitBehindAgedHeavyAccountRead() throws Exception {
        var scheduler = new RestRequestScheduler(200);
        scheduler.acquire(RestRequestScheduler.Kind.TRADE,80);
        var bulkDone=new java.util.concurrent.CountDownLatch(1);
        var createDone=new java.util.concurrent.CountDownLatch(1);
        var createError=new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var bulk=Thread.startVirtualThread(()->{
            try { scheduler.acquire("demo-fapi.binance.com",RestRequestScheduler.Kind.ACCOUNT,40); }
            catch (ExchangeMarketPort.RequestDeferredException ignored) {}
            finally { bulkDone.countDown(); }
        });
        try {
            Thread.sleep(2200);
            var post=new okhttp3.Request.Builder().url("https://demo-fapi.binance.com/fapi/v1/algoOrder")
                .post(okhttp3.RequestBody.create("",null)).build();
            var ordinary=new okhttp3.Request.Builder().url("https://demo-fapi.binance.com/fapi/v1/order")
                .post(okhttp3.RequestBody.create("",null)).build();
            assertEquals(RestRequestScheduler.Kind.TRADE,BinanceGatewayAdapter.scheduledKind(ordinary,RestRequestScheduler.Kind.TRADE,1));
            var kind=BinanceGatewayAdapter.scheduledKind(post,RestRequestScheduler.Kind.TRADE,1);
            assertEquals(RestRequestScheduler.Kind.PROTECTION_VERIFY,kind);
            var create=Thread.startVirtualThread(()->{
                try { scheduler.acquire("demo-fapi.binance.com",kind,1,true); }
                catch(Throwable ex) {createError.set(ex);}
                finally {createDone.countDown();}
            });
            try {
                assertTrue(createDone.await(750,java.util.concurrent.TimeUnit.MILLISECONDS),"protection create must not wait for an aged 40-weight account query");
                assertNull(createError.get());
                assertEquals(1,bulkDone.getCount());
            } finally {create.interrupt(); create.join(1000);}
        } finally {bulk.interrupt();bulk.join(1000);}
    }


    @Test
    void protectionWriteUsesOriginalTradeDeadlineAndHonorsGlobalBlock() {
        var scheduler=new RestRequestScheduler(3000);
        scheduler.acquire(RestRequestScheduler.Kind.TRADE,80);
        long started=System.nanoTime();
        var timeout=assertThrows(ExchangeMarketPort.RequestDeferredException.class,
            ()->scheduler.acquire("demo-fapi.binance.com",RestRequestScheduler.Kind.PROTECTION_VERIFY,1,true));
        assertEquals("QUEUE_TIMEOUT",timeout.reason());
        assertTrue(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started)<2800);
        scheduler.blockUntilManualReset();
        assertEquals("MANUAL_BLOCK",assertThrows(ExchangeMarketPort.RequestDeferredException.class,
            ()->scheduler.acquire("demo-fapi.binance.com",RestRequestScheduler.Kind.PROTECTION_VERIFY,1,true)).reason());
    }
}
