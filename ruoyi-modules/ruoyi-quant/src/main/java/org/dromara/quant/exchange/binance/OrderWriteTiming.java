package org.dromara.quant.exchange.binance;

import okhttp3.Call;
import okhttp3.EventListener;
import okhttp3.Request;
import okhttp3.Response;
import org.dromara.quant.execution.TradeTimingTelemetry;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.concurrent.TimeUnit;

/**
 * One synchronous SDK order invocation. No request URL parameters or body are inspected.
 * Header-start is the client beginning to write headers, NOT proof of exchange acceptance.
 * A pre-existing non-default listener is preserved rather than replaced.
 */
final class OrderWriteTiming implements AutoCloseable {
    private static final ThreadLocal<OrderWriteTiming> CURRENT = new ThreadLocal<>();
    private static final AtomicLong INVOCATIONS = new AtomicLong();
    private final OrderWriteTiming previous;
    private final String path;
    private final String runMode;
    private final String clientKey;
    private final long invocation = INVOCATIONS.incrementAndGet();
    private final LongSupplier ticks;
    private final long start;
    private Long queueStart, queueGrant, deferredAt, headerStart, responseHeadersEnd, firstConnectStart, lastConnectEnd, requestHeadersEnd, requestBodyEnd, responseBodyEnd, sdkReturnTick;
    private Integer status;
    private String failureKind;
    private int headerStarts, connectAttempts, connectFailures;
    private boolean schedulerDeferred, listenerUnavailable, callFailed, sdkReturned;

    OrderWriteTiming(String runMode,String path, String clientId) {
        this(runMode,path, clientId, System::nanoTime);
    }

    OrderWriteTiming(String runMode,String path, String clientId, LongSupplier ticks) {
        this.runMode=runMode;
        this.previous = CURRENT.get();
        this.path = path;
        this.clientKey = TradeTimingTelemetry.key(clientId);
        this.ticks = ticks;
        this.start = ticks.getAsLong();
        if(TradeTimingTelemetry.enabled(runMode)) CURRENT.set(this); else CURRENT.remove();
    }

    static boolean observing() {
        var scope=CURRENT.get();
        return scope!=null && TradeTimingTelemetry.enabled(scope.runMode);
    }
    interface Suppression extends AutoCloseable { @Override void close(); }
    static Suppression suppress() {
        var previous=CURRENT.get();
        if(previous==null)return ()->{ };
        CURRENT.remove();
        return ()->CURRENT.set(previous);
    }

    static OrderWriteTiming forRequest(Request request) {
        var timing = CURRENT.get();
        if (timing == null || !TradeTimingTelemetry.enabled(timing.runMode) || !"POST".equals(request.method()) || !timing.path.equals(request.url().encodedPath())) return null;
        return timing;
    }

    static EventListener.Factory wrap(EventListener.Factory original) {
        Objects.requireNonNull(original);
        return call -> {
            var delegate = original.create(call);
            var observation = forRequest(call.request());
            if (observation == null) return delegate;
            if (delegate != EventListener.NONE) {
                observation.listenerUnavailable = true;
                return delegate;
            }
            return observation.listener();
        };
    }

    EventListener listener() {
        return new EventListener() {
            @Override public void connectStart(Call call, java.net.InetSocketAddress address, java.net.Proxy proxy) {
                connectAttempts++;
                if (firstConnectStart == null) firstConnectStart = ticks.getAsLong();
            }
            @Override public void connectEnd(Call call, java.net.InetSocketAddress address, java.net.Proxy proxy, okhttp3.Protocol protocol) {
                lastConnectEnd = ticks.getAsLong();
            }
            @Override public void connectFailed(Call call, java.net.InetSocketAddress address, java.net.Proxy proxy,
                                                okhttp3.Protocol protocol, IOException failure) {
                connectFailures++;
                lastConnectEnd = ticks.getAsLong();
            }
            @Override public void requestHeadersStart(Call call) {
                headerStarts++;
                if (headerStart == null) headerStart = ticks.getAsLong();
            }
            @Override public void requestHeadersEnd(Call call, Request request) {
                if (requestHeadersEnd == null) requestHeadersEnd = ticks.getAsLong();
            }
            @Override public void requestBodyEnd(Call call, long byteCount) {
                if (requestBodyEnd == null) requestBodyEnd = ticks.getAsLong();
            }
            @Override public void responseBodyEnd(Call call, long byteCount) {
                if (responseBodyEnd == null) responseBodyEnd = ticks.getAsLong();
            }
            @Override public void responseHeadersEnd(Call call, Response response) {
                if (responseHeadersEnd == null) {
                    responseHeadersEnd = ticks.getAsLong();
                    status = response.code();
                }
            }
            @Override public void callFailed(Call call, IOException failure) {
                callFailed = true;
            }
        };
    }

    void queueStarted() { if (queueStart == null) queueStart = ticks.getAsLong(); }
    void queueGranted() { if (queueGrant == null) queueGrant = ticks.getAsLong(); }
    void queueDeferred() { schedulerDeferred = true; if (deferredAt == null) deferredAt = ticks.getAsLong(); }
    void failed(String kind) { failureKind = kind; }
    void returned() { sdkReturned = true; sdkReturnTick = ticks.getAsLong(); }

    private static Long elapsed(Long from, Long to) {
        return from == null || to == null || to < from ? null : TimeUnit.NANOSECONDS.toMillis(to - from);
    }

    record Sample(Long toQueueMs, Long queueMs, Long grantToHeaderMs, Long toHeaderMs,
                  Long headerToResponseMs, Long headerTickNs, Long responseTickNs, int headerStarts,
                  Integer status, boolean deferred, boolean listenerUnavailable,
                  boolean callFailed, boolean sdkReturned, Long deferredWaitMs,
                  int connectAttempts, int connectFailures, Long connectSpanMs, Long headerWriteMs, Long requestBodyWriteEndMs, Long responseReadMs, Long sdkAfterResponseMs) { }

    Sample sample() {
        // Reject a multi-write measurement as ambiguous; never merge its timings with another attempt.
        return new Sample(elapsed(start, queueStart), elapsed(queueStart, queueGrant),
            headerStarts == 1 ? elapsed(queueGrant, headerStart) : null,
            headerStarts == 1 ? elapsed(start, headerStart) : null,
            headerStarts == 1 ? elapsed(headerStart, responseHeadersEnd) : null,
            headerStarts == 1 ? headerStart : null, headerStarts == 1 ? responseHeadersEnd : null,
            headerStarts, status, schedulerDeferred, listenerUnavailable, callFailed, sdkReturned,
            elapsed(queueStart, deferredAt), connectAttempts, connectFailures, elapsed(firstConnectStart, lastConnectEnd),
            headerStarts == 1 ? elapsed(headerStart, requestHeadersEnd) : null,
            headerStarts == 1 ? elapsed(headerStart, requestBodyEnd) : null,
            headerStarts == 1 ? elapsed(responseHeadersEnd, responseBodyEnd) : null,
            headerStarts == 1 ? elapsed(responseBodyEnd, sdkReturnTick) : null);
    }

    @Override public void close() {
        try {
            var s = sample();
            TradeTimingTelemetry.emit(runMode,"TRADE_TIMING stage=ORDER_HTTP node={} epochMs={} invocation={} path={} clientKey={} gatewayStartTickNs={} queueBeforeMs={} restQueueMs={} grantToHeaderMs={} gatewayToHeaderMs={} headerToResponseMs={} headerTickNs={} responseTickNs={} headerStarts={} httpStatus={} schedulerDeferred={} listenerUnavailable={} callFailed={} sdkReturned={} deferredWaitMs={} connectAttempts={} connectFailures={} connectSpanMs={} headerWriteMs={} requestBodyWriteEndMs={} responseReadMs={} sdkAfterResponseMs={} failureKind={}",
                TradeTimingTelemetry.process(), System.currentTimeMillis(), invocation, path, clientKey, start,
                s.toQueueMs(), s.queueMs(), s.grantToHeaderMs(), s.toHeaderMs(), s.headerToResponseMs(), s.headerTickNs(),
                s.responseTickNs(), s.headerStarts(), s.status(), s.deferred(), s.listenerUnavailable(), s.callFailed(), s.sdkReturned(),
                s.deferredWaitMs(), s.connectAttempts(), s.connectFailures(), s.connectSpanMs(), s.headerWriteMs(), s.requestBodyWriteEndMs(), s.responseReadMs(), s.sdkAfterResponseMs(), failureKind);
        } catch (RuntimeException ignored) {
            // Do not replace any original return or exception.
        } finally {
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
        }
    }
}
