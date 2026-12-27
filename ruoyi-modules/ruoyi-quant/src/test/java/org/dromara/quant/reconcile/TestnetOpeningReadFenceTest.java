package org.dromara.quant.reconcile;

import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TestnetOpeningReadFenceTest {
    @Test void disconnectAndPositionEventsInvalidateOnlyTheExactCredentialGeneration() {
        var fence = new TestnetOpeningReadFence();
        assertNull(fence.capture(1L));
        fence.connection(1L, true);
        fence.connection(2L, true);
        var before = fence.capture(1L);
        var separate = fence.capture(2L);
        fence.changed(1L);
        assertFalse(fence.runIfCurrent(1L,before,() -> fail("old proof accepted")));
        assertTrue(fence.runIfCurrent(2L,separate,() -> {}));
        fence.connection(1L,false);
        assertNull(fence.capture(1L));
        fence.connection(1L,true);
        assertFalse(fence.runIfCurrent(1L,before,() -> fail("old connection accepted")));
    }

    @Test void eventAndCommitHaveOneOrderingWithoutChangingOrdinaryPositionPaths() throws Exception {
        var fence = new TestnetOpeningReadFence(); fence.connection(1L,true);
        var proof = fence.capture(1L);
        var committing = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var eventStarted = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var commit = workers.submit(() -> fence.runIfCurrent(1L,proof,() -> {
                committing.countDown();
                try { assertTrue(finish.await(2,TimeUnit.SECONDS)); }
                catch (InterruptedException ex) { throw new AssertionError(ex); }
            }));
            assertTrue(committing.await(2,TimeUnit.SECONDS));
            var event = workers.submit(() -> {eventStarted.countDown();fence.changed(1L);});
            assertTrue(eventStarted.await(2,TimeUnit.SECONDS));
            try { assertFalse(event.isDone()); } finally { finish.countDown(); }
            assertTrue(commit.get(2,TimeUnit.SECONDS));
            event.get(2,TimeUnit.SECONDS);
            assertFalse(fence.runIfCurrent(1L,proof,() -> fail("old generation")));
        }
    }
}
