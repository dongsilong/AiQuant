package org.dromara.quant.reconcile;

import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/** Only fences the optional exact TESTNET opening read-ahead, not ordinary reconciliation. */
@Component
public class TestnetOpeningReadFence {
    private static final class Stream {
        boolean connected;
        long generation;
    }
    private final ConcurrentHashMap<Long, Stream> streams = new ConcurrentHashMap<>();

    public void connection(Long credentialId, boolean connected) {
        if (credentialId == null) return;
        Stream stream = streams.computeIfAbsent(credentialId, ignored -> new Stream());
        synchronized (stream) {
            stream.connected = connected;
            stream.generation++;
        }
    }

    public void changed(Long credentialId) {
        if (credentialId == null) return;
        Stream stream = streams.get(credentialId);
        if (stream == null) return;
        synchronized (stream) { stream.generation++; }
    }

    public Long capture(Long credentialId) {
        if (credentialId == null) return null;
        Stream stream = streams.get(credentialId);
        if (stream == null) return null;
        synchronized (stream) { return stream.connected ? stream.generation : null; }
    }

    /** The original DB-only commit runs before or after an observed private-stream event, never across it. */
    public boolean runIfCurrent(Long credentialId, Long generation, Runnable action) {
        if (credentialId == null || generation == null) return false;
        Stream stream = streams.get(credentialId);
        if (stream == null) return false;
        synchronized (stream) {
            if (!stream.connected || stream.generation != generation) return false;
            action.run();
            return true;
        }
    }
}
