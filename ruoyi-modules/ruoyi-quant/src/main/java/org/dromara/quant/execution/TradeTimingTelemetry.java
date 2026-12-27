package org.dromara.quant.execution;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/** Observational only. Ticks can only be subtracted within the same process identifier. */
public final class TradeTimingTelemetry {
    private static final Logger LOG = LoggerFactory.getLogger(TradeTimingTelemetry.class);
    private static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("aiquant.trade.timing.enabled", "false"));
    private static final String PROCESS = UUID.randomUUID().toString();

    private static final int MAX_PENDING = 4096;
    private record Entry(String format, Object[] fields) { }
    private static final java.util.concurrent.ConcurrentLinkedQueue<Entry> PENDING = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger QUEUED = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicLong DROPPED = new java.util.concurrent.atomic.AtomicLong();
    private static final Thread WRITER = ENABLED ? Thread.ofPlatform().daemon(true)
        .name("quant-trade-timing").start(TradeTimingTelemetry::drain) : null;

    private TradeTimingTelemetry() { }

    /** No synchronous logging or blocked queue put on the trading thread. */
    public static void emit(String runMode, String format, Object... fields) {
        if (!enabled(runMode)) return;
        try {
            int pending = QUEUED.incrementAndGet();
            if (pending > MAX_PENDING) {
                QUEUED.decrementAndGet();
                DROPPED.incrementAndGet();
                return;
            }
            PENDING.offer(new Entry(format + " runMode=TESTNET", fields));
            java.util.concurrent.locks.LockSupport.unpark(WRITER);
        } catch (RuntimeException ignored) { DROPPED.incrementAndGet(); }
    }

    private static void drain() {
        while (true) {
            Entry entry = PENDING.poll();
            if (entry == null) {
                long dropped = DROPPED.getAndSet(0);
                if (dropped > 0) {
                    try { LOG.warn("TRADE_TIMING stage=DROPPED node={} count={} runMode=TESTNET", PROCESS, dropped); }
                    catch (RuntimeException ignored) { }
                }
                java.util.concurrent.locks.LockSupport.parkNanos(100_000_000L);
                continue;
            }
            QUEUED.decrementAndGet();
            try { LOG.info(entry.format(), entry.fields()); }
            catch (RuntimeException ignored) { DROPPED.incrementAndGet(); }
        }
    }

    public static boolean enabled(String runMode) {
        return ENABLED && "TESTNET".equalsIgnoreCase(runMode);
    }

    // Exact lexical scope only; never look up credentials or infer an environment from an ID.
    private static final ThreadLocal<CredentialObservation> CREDENTIAL_SCOPE = new ThreadLocal<>();
    private static final class CredentialObservation {
        private final Long credentialId;
        private boolean seen;
        private boolean testnet;
        CredentialObservation(Long id) { credentialId=id; }
        void observe(String mode) {
            boolean candidate="TESTNET".equalsIgnoreCase(mode);
            testnet=seen ? testnet && candidate : candidate;
            seen=true;
        }
    }
    @FunctionalInterface public interface Scope extends AutoCloseable { @Override void close(); }
    private static final Scope NOOP=()->{ };
    public static Scope credentialScope(Long credentialId) {
        if (!ENABLED) return NOOP;
        CredentialObservation previous=CREDENTIAL_SCOPE.get();
        CREDENTIAL_SCOPE.set(new CredentialObservation(credentialId));
        return ()->{if(previous==null) CREDENTIAL_SCOPE.remove(); else CREDENTIAL_SCOPE.set(previous);};
    }
    /** Only call with a mode already obtained by the original business path. */
    public static void observeCredentialMode(Long credentialId,String mode) {
        if (!ENABLED || credentialId==null) return;
        CredentialObservation scope=CREDENTIAL_SCOPE.get();
        if(scope!=null && java.util.Objects.equals(credentialId,scope.credentialId)) scope.observe(mode);
    }
    public static String scopedMode(Long credentialId) {
        if(!ENABLED || credentialId==null)return null;
        CredentialObservation scope=CREDENTIAL_SCOPE.get();
        return scope!=null && java.util.Objects.equals(credentialId,scope.credentialId) && scope.seen && scope.testnet ? "TESTNET":null;
    }

    public static String process() { return PROCESS; }

    /** Opaque correlation key; never serialize request parameters, credentials or signature. */
    public static String key(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | RuntimeException ignored) {
            return null;
        }
    }

    private static final java.util.concurrent.atomic.AtomicLong READ_IDS = new java.util.concurrent.atomic.AtomicLong();

    /** Measure the existing invocation exactly once; return/throw semantics are untouched. */
    public static <T> T observeRead(String runMode, String phase, String source, String correlation, Long orderId,
                                    java.util.function.Supplier<T> operation) {
        if (!enabled(runMode)) return operation.get();
        long id = READ_IDS.incrementAndGet();
        long start = System.nanoTime();
        String result = "THREW";
        try {
            T value = operation.get();
            result = value == null ? "RETURNED_NULL" : "RETURNED";
            return value;
        } finally {
            try {
                long end = System.nanoTime();
                emit(runMode,"TRADE_TIMING stage=READ_SPAN node={} spanId={} phase={} source={} correlationKey={} orderId={} startTickNs={} endTickNs={} elapsedMs={} result={}",
                    PROCESS, id, phase, source, key(correlation), orderId, start, end,
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(end-start), result);
            } catch (RuntimeException ignored) { }
        }
    }

    /** Do not invent a committed event on rollback or if transaction synchronization is unavailable. */
    public static void afterCommit(String runMode, Runnable observer) {
        if (!enabled(runMode)) return;
        try {
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                && org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { 
                            try { observer.run(); } catch (RuntimeException ignored) { }
                        }
                    });
            }
        } catch (RuntimeException ignored) { }
    }

    public static void stage(String runMode, String stage, Long instanceId, Long roundId, String leg,
                             Long positionId, String cycle, Integer step, String clientId, Long orderId,
                             String protectionType) {
        if (!enabled(runMode)) return;
        try {
            emit(runMode,"TRADE_TIMING stage={} node={} epochMs={} tickNs={} instanceId={} roundId={} leg={} positionId={} cycleKey={} step={} clientKey={} orderId={} protectionType={}",
                stage, PROCESS, System.currentTimeMillis(), System.nanoTime(), instanceId, roundId, leg,
                positionId, key(cycle), step, key(clientId), orderId, protectionType);
        } catch (RuntimeException ignored) {
            // Telemetry never changes the outcome of the trading action.
        }
    }
}
