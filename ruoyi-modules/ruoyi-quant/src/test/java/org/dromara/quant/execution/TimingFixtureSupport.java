package org.dromara.quant.execution;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.binance.BinanceGatewayAdapter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** Loopback-only fixtures for automatic production observations; all exchange credentials are synthetic. */
public final class TimingFixtureSupport {
    private TimingFixtureSupport() { }
    public static final class Events implements AutoCloseable {
        private final ch.qos.logback.classic.Logger logger=(ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(TradeTimingTelemetry.class);
        private final ConcurrentLinkedQueue<String> lines=new ConcurrentLinkedQueue<>();
        private final ch.qos.logback.core.AppenderBase<ch.qos.logback.classic.spi.ILoggingEvent> appender=
            new ch.qos.logback.core.AppenderBase<>() {
                @Override protected void append(ch.qos.logback.classic.spi.ILoggingEvent event) {
                    lines.add(event.getFormattedMessage());
                }
            };
        public Events() { appender.start();logger.addAppender(appender); }
        public String await(String stage,String client) throws InterruptedException {
            String key="clientKey="+TradeTimingTelemetry.key(client);
            long until=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
            while(System.nanoTime()<until) {
                var found=lines.stream().filter(x->x.contains("stage="+stage+" ")&&x.contains(key)).findFirst();
                if(found.isPresent())return found.get();
                Thread.sleep(10);
            }
            throw new AssertionError("Missing automatic "+stage+" fixture observation");
        }
        public boolean isEmpty() { return lines.isEmpty(); }
        public java.util.List<String> lines() { return java.util.List.copyOf(lines); }
        @Override public void close() {logger.detachAppender(appender);appender.stop();}
    }

    public static long value(String line,String field) {
        var m=java.util.regex.Pattern.compile("(?:^| )"+field+"=(\\d+)(?: |$)").matcher(line);
        if(!m.find())throw new AssertionError("Missing timing field "+field);
        return Long.parseLong(m.group(1));
    }

    public static final class Venue implements AutoCloseable {
        public final AtomicReference<String> openClient=new AtomicReference<>(),protectionClient=new AtomicReference<>();
        public final AtomicInteger orderWrites=new AtomicInteger(),protectionWrites=new AtomicInteger();
        private final com.sun.net.httpserver.HttpServer server;
        public final BinanceGatewayAdapter gateway;
        public Venue() throws Exception {
            server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/",exchange->{
                try(exchange) {
                    String path=exchange.getRequestURI().getPath();
                    String body;
                    if(path.endsWith("/time"))body="{\"serverTime\":"+System.currentTimeMillis()+"}";
                    else if(path.equals("/fapi/v1/order")&&"POST".equals(exchange.getRequestMethod())) {
                        exchange.getRequestBody().readAllBytes();orderWrites.incrementAndGet();
                        body="{\"orderId\":901,\"clientOrderId\":\""+openClient.get()+"\",\"status\":\"FILLED\"}";
                    } else if(path.equals("/fapi/v1/algoOrder")&&"POST".equals(exchange.getRequestMethod())) {
                        exchange.getRequestBody().readAllBytes();protectionWrites.incrementAndGet();
                        body="{\"algoId\":55,\"clientAlgoId\":\""+protectionClient.get()+"\",\"algoStatus\":\"NEW\"}";
                    } else {exchange.sendResponseHeaders(404,0);return;}
                    byte[] bytes=body.getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(200,bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();var properties=new QuantProperties();
            String url="http://127.0.0.1:"+server.getAddress().getPort();
            properties.getBinance().setBaseUrl(url);properties.getBinance().setTestnetUrl(url);
            gateway=new BinanceGatewayAdapter(properties);
        }
        @Override public void close() {gateway.shutdownClockOffsetRefreshExecutor();server.stop(0);}
    }
}
