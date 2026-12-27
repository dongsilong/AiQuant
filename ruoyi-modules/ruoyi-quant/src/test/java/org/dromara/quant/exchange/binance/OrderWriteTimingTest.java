package org.dromara.quant.exchange.binance;

import okhttp3.Call;
import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Executors;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class OrderWriteTimingTest {
    private static Request post(String path) {
        return new Request.Builder().url("http://127.0.0.1:1" + path)
            .post(RequestBody.create((okhttp3.MediaType)null, new byte[0])).build();
    }
    private static final String PATH = "/fapi/v1/order";
    private static long ms(long n) { return n * 1_000_000L; }

    @Test void injectedDelaySeparatesQueueGrantAndHeaderFromResponse() {
        var clock = new AtomicLong(ms(1000));
        try (var scope = new OrderWriteTiming("TESTNET",PATH, "synthetic-id", clock::get)) {
            assertSame(org.dromara.quant.execution.TradeTimingTelemetry.enabled("TESTNET")?scope:null, OrderWriteTiming.forRequest(post(PATH)));
            assertNull(OrderWriteTiming.forRequest(post("/fapi/v1/algoOrder")));
            var event = scope.listener(); var call = mock(Call.class);
            clock.set(ms(1007)); scope.queueStarted();
            clock.set(ms(1027)); scope.queueGranted();
            clock.set(ms(1030)); event.requestHeadersStart(call);
            clock.set(ms(1060));
            event.responseHeadersEnd(call, new Response.Builder().request(post(PATH))
                .code(503).message("synthetic").protocol(Protocol.HTTP_1_1).build());
            var s = scope.sample();
            assertEquals(7L,s.toQueueMs()); assertEquals(20L,s.queueMs());
            assertEquals(3L,s.grantToHeaderMs()); assertEquals(30L,s.toHeaderMs());
            assertEquals(30L,s.headerToResponseMs()); assertEquals(503,s.status());
            assertFalse(s.sdkReturned());
        }
        assertNull(OrderWriteTiming.forRequest(post(PATH)));
    }

    @Test void deferredAndFailedBeforeHeadersNeverClaimSend() {
        var clock = new AtomicLong(ms(1000));
        try (var scope = new OrderWriteTiming("TESTNET",PATH, "synthetic-deferred", clock::get)) {
            scope.queueStarted(); clock.set(ms(1050)); scope.queueDeferred();
            scope.listener().callFailed(mock(Call.class),new IOException("synthetic"));
            var s = scope.sample();
            assertTrue(s.deferred()); assertEquals(50L,s.deferredWaitMs()); assertNull(s.headerTickNs()); assertNull(s.queueMs());
            assertNull(s.toHeaderMs()); assertEquals(0,s.headerStarts());
        }
    }

    @Test void aSecondHeaderStartInvalidatesSingleAttemptTiming() {
        var clock = new AtomicLong(ms(1000));
        try (var scope = new OrderWriteTiming("TESTNET",PATH,"synthetic-replay",clock::get)) {
            scope.queueStarted(); scope.queueGranted();
            var listener = scope.listener(); var call = mock(Call.class);
            listener.requestHeadersStart(call); clock.incrementAndGet(); listener.requestHeadersStart(call);
            assertEquals(2,scope.sample().headerStarts());
            assertNull(scope.sample().headerTickNs()); assertNull(scope.sample().toHeaderMs());
        }
    }

    @Test void parallelAndNestedScopesAreIndependent() throws Exception {
        try(var outer = new OrderWriteTiming("TESTNET",PATH,"outer"); var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var futures=java.util.stream.IntStream.range(0,8).mapToObj(i -> executor.submit(() -> {
                assertNull(OrderWriteTiming.forRequest(post(PATH)));
                try(var inner = new OrderWriteTiming("TESTNET",PATH,"worker"+i)) {
                    assertSame(org.dromara.quant.execution.TradeTimingTelemetry.enabled("TESTNET")?inner:null,OrderWriteTiming.forRequest(post(PATH)));
                    return inner.sample().headerStarts();
                }
            })).toList();
            for(var f:futures) assertEquals(0,f.get());
            try(var nested=new OrderWriteTiming("TESTNET",PATH,"nested")) {
                assertSame(org.dromara.quant.execution.TradeTimingTelemetry.enabled("TESTNET")?nested:null,OrderWriteTiming.forRequest(post(PATH)));
            }
            assertSame(org.dromara.quant.execution.TradeTimingTelemetry.enabled("TESTNET")?outer:null,OrderWriteTiming.forRequest(post(PATH)));
        }
    }

    @Test void existingCustomListenerIsNotReplaced() {
        var custom = new EventListener() {};
        var call=mock(Call.class);
        org.mockito.Mockito.when(call.request()).thenReturn(post(PATH));
        try(var scope=new OrderWriteTiming("TESTNET",PATH,"custom")) {
            assertSame(custom,OrderWriteTiming.wrap(c -> custom).create(call));
            assertEquals(org.dromara.quant.execution.TradeTimingTelemetry.enabled("TESTNET"),scope.sample().listenerUnavailable());
            assertEquals(0,scope.sample().headerStarts());
        }
    }

    @Test void physicalHeadersCallbackOnLoopbackOnly() throws Exception {
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        server.createContext(PATH, ex -> {
            try(ex) { ex.getRequestBody().readAllBytes(); ex.sendResponseHeaders(200,0); }
        });
        server.start();
        try(var scope=new OrderWriteTiming("TESTNET",PATH,"loopback")) {
            var client=new OkHttpClient.Builder().eventListenerFactory(OrderWriteTiming.wrap(c -> EventListener.NONE))
                .addInterceptor(chain -> {
                    var t=OrderWriteTiming.forRequest(chain.request());
                    if(org.dromara.quant.execution.TradeTimingTelemetry.enabled("TESTNET")) {
                        assertNotNull(t); t.queueStarted();t.queueGranted();
                    } else assertNull(t);
                    return chain.proceed(chain.request());
                }).build();
            var req=new Request.Builder().url("http://127.0.0.1:"+server.getAddress().getPort()+PATH)
                .post(RequestBody.create((okhttp3.MediaType)null,new byte[0])).build();
            try(var response=client.newCall(req).execute()) { assertEquals(200,response.code()); }
            if(org.dromara.quant.execution.TradeTimingTelemetry.enabled("TESTNET")) {
                assertEquals(1,scope.sample().headerStarts()); assertNotNull(scope.sample().headerTickNs());
                assertEquals(200,scope.sample().status()); assertNotNull(scope.sample().grantToHeaderMs());
            } else {assertEquals(0,scope.sample().headerStarts());assertNull(scope.sample().headerTickNs());}
        } finally { server.stop(0); }
    }
    @Test void sameThreadTestnetLiveUnknownAndExceptionRestoreOnlyOriginalScope() {
        try(var outer=new OrderWriteTiming("TESTNET",PATH,"outer-mode")) {
            var expected=org.dromara.quant.execution.TradeTimingTelemetry.enabled("TESTNET")?outer:null;
            assertSame(expected,OrderWriteTiming.forRequest(post(PATH)));
            for(String mode:new String[]{"LIVE","PAPER",null,"UNKNOWN"}) {
                try(var inner=new OrderWriteTiming(mode,PATH,"other-mode")) {
                    assertNull(OrderWriteTiming.forRequest(post(PATH)));
                    assertFalse(OrderWriteTiming.observing());
                }
                assertSame(expected,OrderWriteTiming.forRequest(post(PATH)));
            }
            assertThrows(IllegalStateException.class,()-> {
                try(var suppressed=OrderWriteTiming.suppress()) {
                    assertNull(OrderWriteTiming.forRequest(post(PATH)));
                    throw new IllegalStateException("synthetic");
                }
            });
            assertSame(expected,OrderWriteTiming.forRequest(post(PATH)));
        }
        assertNull(OrderWriteTiming.forRequest(post(PATH)));
    }

    @Test void actualMixedModeLoopbackWritesStayUnchangedButOnlyTestnetHasHeaderLogs() throws Exception {
        try(var venue=new org.dromara.quant.execution.TimingFixtureSupport.Venue();
            var events=new org.dromara.quant.execution.TimingFixtureSupport.Events()) {
            String[] modes={"TESTNET","LIVE","PAPER","UNKNOWN","TESTNET"};
            int external=0;
            for(int i=0;i<modes.length;i++) {
                String mode=modes[i];boolean live=!"PAPER".equals(mode);
                String open="mixed-open-"+i;String protective="mixed-protect-"+i;
                var credential=new org.dromara.quant.exchange.ExchangeGateway.Credential("synthetic","synthetic","HMAC",mode);
                venue.openClient.set(open);venue.protectionClient.set(protective);
                var order=venue.gateway.placeOrder(new org.dromara.quant.exchange.ExchangeGateway.OrderRequest(
                    credential,"BTCUSDT","BUY","MARKET",java.math.BigDecimal.ONE,null,false,"BOTH",open,live,java.time.Instant.now().plusSeconds(30)));
                var protection=venue.gateway.placeProtectionOrder(new org.dromara.quant.exchange.ExchangeGateway.ProtectionOrderRequest(
                    credential,"BTCUSDT","SELL","BOTH","STOP_MARKET",java.math.BigDecimal.ONE,new java.math.BigDecimal("90"),protective,live,"MARK_PRICE"));
                assertEquals("FILLED",order.status());assertEquals(open,order.clientOrderId());
                assertEquals(live?"NEW":"PAPER_ACCEPTED",protection.status());assertEquals(protective,protection.clientOrderId());
                if(live)external++;
                assertEquals(external,venue.orderWrites.get());assertEquals(external,venue.protectionWrites.get());
            }
            if(org.dromara.quant.execution.TradeTimingTelemetry.enabled("TESTNET")) {
                events.await("ORDER_HTTP","mixed-protect-4");
                assertEquals(4,events.lines().size());
                for(int i:new int[]{1,2,3}) {
                    assertFalse(events.lines().stream().anyMatch(x->x.contains(org.dromara.quant.execution.TradeTimingTelemetry.key("mixed-open-"+i))
                        || x.contains(org.dromara.quant.execution.TradeTimingTelemetry.key("mixed-protect-"+i))));
                }
            } else assertTrue(events.isEmpty());
        }
    }
}
