package org.dromara.quant.market;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.ExchangeMarketPort;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 同一交易对和周期共享上游流，独立隔离每个下游订阅。
 */
@Component
@Slf4j
public class MarketStreamHub {
    private static final long MAX_FUTURE_CLOCK_SKEW_MILLIS = 10_000L;
    private static final long KLINE_BOUNDARY_WAIT_MILLIS = 3_000L;
    private static final long KLINE_BOUNDARY_INGRESS_DRAIN_INTERVAL_MILLIS = 250L;
    private final ExchangeGateway gateway;
    private final ScheduledExecutorService scheduler;
    private final QuantProperties properties;
    private final java.util.concurrent.Semaphore recoveryReads;
    private static final Duration PROTECTION_PRICE_SAMPLE_MAX_AGE = Duration.ofSeconds(5);
    private static final int MARK_SAMPLE_LIMIT = 600;
    private static final int TRADE_SAMPLE_LIMIT = 4096;
    private final Map<Key, SharedStream> streams = new ConcurrentHashMap<>();
    private final Map<AggregateTradeKey, CompletableFuture<List<ExchangeGateway.MarketEvent>>> aggregateTradeReads = new ConcurrentHashMap<>();
    private final Map<ProtectionPriceKey, ProtectionPriceHistory> protectionPriceHistories = new ConcurrentHashMap<>();
    private final java.util.concurrent.ExecutorService recoveryExecutor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

    public record ProtectionPriceSnapshot(BigDecimal markPrice, Instant markPriceTime,
                                          BigDecimal contractTradePrice, Instant contractTradeTime) {
    }

    private record ProtectionPriceKey(String runMode, String symbol) {
    }

    static final class ProtectionPriceHistory {
        private final NavigableMap<Instant, BigDecimal> markPrices = new TreeMap<>();
        private final NavigableMap<Instant, BigDecimal> contractTradePrices = new TreeMap<>();

        synchronized void record(String type, Instant eventTime, BigDecimal price) {
            if (eventTime == null || price == null || price.signum() <= 0) {
                return;
            }
            NavigableMap<Instant, BigDecimal> samples = switch (type) {
                case "MARK" -> markPrices;
                case "TRADE" -> contractTradePrices;
                default -> null;
            };
            if (samples == null) {
                return;
            }
            samples.put(eventTime, price);
            int limit = "MARK".equals(type) ? MARK_SAMPLE_LIMIT : TRADE_SAMPLE_LIMIT;
            while (samples.size() > limit) {
                samples.pollFirstEntry();
            }
        }

        synchronized ProtectionPriceSnapshot at(Instant triggerTime) {
            PricePoint mark = latestAtOrBefore(markPrices, triggerTime);
            PricePoint trade = latestAtOrBefore(contractTradePrices, triggerTime);
            if (mark == null && trade == null) {
                return null;
            }
            return new ProtectionPriceSnapshot(mark == null ? null : mark.price(), mark == null ? null : mark.time(),
                trade == null ? null : trade.price(), trade == null ? null : trade.time());
        }

        private static PricePoint latestAtOrBefore(NavigableMap<Instant, BigDecimal> samples, Instant target) {
            if (target == null || samples.isEmpty()) {
                return null;
            }
            Map.Entry<Instant, BigDecimal> entry = samples.floorEntry(target);
            if (entry == null || Duration.between(entry.getKey(), target).compareTo(PROTECTION_PRICE_SAMPLE_MAX_AGE) > 0) {
                return null;
            }
            return new PricePoint(entry.getKey(), entry.getValue());
        }

        private record PricePoint(Instant time, BigDecimal price) {
        }
    }

    /**
     * 返回指定 Binance Algo 触发时刻之前 5 秒内最近的实时价格样本；不使用触发后的价格或 REST 回放数据。
     */
    public ProtectionPriceSnapshot protectionPriceAt(String runMode, String symbol, Instant triggerTime) {
        if (symbol == null || symbol.isBlank() || triggerTime == null) {
            return null;
        }
        String mode = "TESTNET".equalsIgnoreCase(runMode) ? "TESTNET" : "LIVE";
        ProtectionPriceHistory history = protectionPriceHistories.get(new ProtectionPriceKey(mode, symbol.trim().toUpperCase(java.util.Locale.ROOT)));
        return history == null ? null : history.at(triggerTime);
    }

    private void recordProtectionPriceSample(String runMode, String symbol, ExchangeGateway.MarketEvent event) {
        if (event == null || event.replay() || event.stale() || event.eventTime() == null || event.price() == null) {
            return;
        }
        if (!"MARK".equals(event.type()) && !"TRADE".equals(event.type())) {
            return;
        }
        ProtectionPriceKey key = new ProtectionPriceKey(runMode, symbol);
        protectionPriceHistories.computeIfAbsent(key, ignored -> new ProtectionPriceHistory())
            .record(event.type(), event.eventTime(), event.price());
    }

    static long reconnectDelayMillis(int reconnectDelaySeconds, long jitterMillis) {
        long baseDelayMillis = TimeUnit.SECONDS.toMillis(Math.max(1, reconnectDelaySeconds));
        return baseDelayMillis + Math.min(baseDelayMillis, Math.max(0L, jitterMillis));
    }

    public MarketStreamHub(ExchangeGateway gateway, @Qualifier("quantScheduledExecutorService") ScheduledExecutorService scheduler, QuantProperties properties) {
        this.gateway = gateway;
        this.scheduler = scheduler;
        this.properties = properties;
        int recoveryReadConcurrency = Math.max(1, properties.getMarket().getRecoveryReadConcurrency());
        this.recoveryReads = new java.util.concurrent.Semaphore(recoveryReadConcurrency, true);
        log.info("行情恢复REST读取并发配置: concurrency={}", recoveryReadConcurrency);
    }

    /**
     * 订阅共享行情流，并返回用于释放本地订阅的句柄。
     */
    public AutoCloseable subscribe(String symbol, String interval, Consumer<ExchangeGateway.MarketEvent> listener) {
        return subscribe(symbol, interval, listener, ignored -> {
        });
    }

    /**
     * 健康回调只更新决策开关，不得阻塞网络线程或执行交易。
     */
    public AutoCloseable subscribe(String symbol, String interval, Consumer<ExchangeGateway.MarketEvent> listener, Consumer<Boolean> health) {
        return subscribe("LIVE", symbol, interval, listener, health);
    }

    /**
     * 按环境隔离上游、参考K线和恢复游标；PAPER沿用正式网公开行情。
     */
    public AutoCloseable subscribe(String runMode, String symbol, String interval, Consumer<ExchangeGateway.MarketEvent> listener, Consumer<Boolean> health) {
        return subscribe(runMode, symbol, interval, listener, health, ignored -> true);
    }

    /**
     * 订阅级过滤在事件进入独立消费者队列前执行，避免无关事件占用下游队列。
     */
    public AutoCloseable subscribe(String runMode, String symbol, String interval, Consumer<ExchangeGateway.MarketEvent> listener,
                                   Consumer<Boolean> health, Predicate<ExchangeGateway.MarketEvent> filter) {
        return subscribeInternal(runMode, symbol, interval, listener, health, filter, false);
    }

    /** Independent, fresh MARK-only protection channel sharing the existing upstream.
     * Neither KLINE recovery nor TRADE sequence gaps are entry permission for this channel. */
    public AutoCloseable subscribeProtectionMarks(String runMode, String symbol, String interval,
                                                  Consumer<ExchangeGateway.MarketEvent> listener) {
        return subscribeInternal(runMode, symbol, interval, listener, ignored -> {}, ignored -> false, true);
    }

    private AutoCloseable subscribeInternal(String runMode, String symbol, String interval,
                                            Consumer<ExchangeGateway.MarketEvent> listener, Consumer<Boolean> health,
                                            Predicate<ExchangeGateway.MarketEvent> filter, boolean protectionMarks) {
        Key key = new Key("TESTNET".equalsIgnoreCase(runMode) ? "TESTNET" : "LIVE", symbol.trim().toUpperCase(java.util.Locale.ROOT), interval.trim());
        UUID id = UUID.randomUUID();
        streams.compute(key, (ignored, current) -> {
            SharedStream stream = current == null ? new SharedStream(key) : current;
            stream.add(id, listener, health, filter, protectionMarks);
            return stream;
        });
        logStreamSnapshot("SUBSCRIBE");
        return () -> {
            streams.computeIfPresent(key, (ignored, stream) -> {
                stream.remove(id);
                if (stream.listeners.isEmpty()) {
                    stream.close();
                    return null;
                }
                return stream;
            });
            logStreamSnapshot("UNSUBSCRIBE");
        };
    }

    /**
     * 关闭上游流和补偿任务，释放模块持有的资源。
     */
    @PreDestroy
    public void close() {
        streams.values().forEach(SharedStream::close);
        streams.clear();
        protectionPriceHistories.clear();
        recoveryExecutor.shutdownNow();
    }

    private List<ExchangeGateway.MarketEvent> queryAggregateTradesShared(Key key, long fromId, int limit,
                                                                             java.util.function.Supplier<List<ExchangeGateway.MarketEvent>> query) {
        AggregateTradeKey queryKey = new AggregateTradeKey(key.runMode(), key.symbol(), fromId, limit);
        CompletableFuture<List<ExchangeGateway.MarketEvent>> created = new CompletableFuture<>();
        CompletableFuture<List<ExchangeGateway.MarketEvent>> existing = aggregateTradeReads.putIfAbsent(queryKey, created);
        if (existing != null) {
            try {
                return existing.join();
            } catch (CompletionException ex) {
                if (ex.getCause() instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                throw ex;
            }
        }
        try {
            List<ExchangeGateway.MarketEvent> queried = query.get();
            List<ExchangeGateway.MarketEvent> result = queried == null ? List.of() : List.copyOf(queried);
            created.complete(result);
            return result;
        } catch (RuntimeException ex) {
            created.completeExceptionally(ex);
            throw ex;
        } finally {
            aggregateTradeReads.remove(queryKey, created);
        }
    }

    private void logStreamSnapshot(String action) {
        Map<String, Long> streamsByMode = streams.keySet().stream()
            .collect(java.util.stream.Collectors.groupingBy(Key::runMode, java.util.stream.Collectors.counting()));
        Map<String, Long> streamsByInterval = streams.keySet().stream()
            .collect(java.util.stream.Collectors.groupingBy(Key::interval, java.util.stream.Collectors.counting()));
        int subscriberCount = streams.values().stream().mapToInt(stream -> stream.listeners.size()).sum();
        log.info("行情订阅规模变化 action={} managedUpstreamStreamCount={} managedSubscriberCount={} streamsByMode={} streamsByInterval={}",
            action, streams.size(), subscriberCount, streamsByMode, streamsByInterval);
    }

    static boolean isEventTimeWithinKlinePeriod(Instant eventTime, Instant openTime, Instant nextOpen) {
        return eventTime != null && openTime != null && nextOpen != null
            && !eventTime.isBefore(openTime) && eventTime.isBefore(nextOpen);
    }

    static boolean isTradeInNextKlinePeriod(Instant eventTime, Instant nextOpen, Instant nextPeriodOpen) {
        return eventTime != null && nextOpen != null && nextPeriodOpen != null
            && !eventTime.isBefore(nextOpen) && eventTime.isBefore(nextPeriodOpen);
    }

    private record Key(String runMode, String symbol, String interval) {
    }

    private record AggregateTradeKey(String runMode, String symbol, long fromId, int limit) {
    }

    private record KlineHistoryReadKey(long generation, Instant from, int limit) {
    }

    private record Incoming(long generation, ExchangeGateway.MarketEvent event, long enqueuedAtNanos, long dequeuedAtNanos) {
        private Incoming(long generation, ExchangeGateway.MarketEvent event) {
            this(generation, event, System.nanoTime(), -1L);
        }
    }

    private final class SharedStream {
        private final Key key;
        private final Map<UUID, StreamEventConsumer<Incoming>> listeners = new ConcurrentHashMap<>();
        private final Set<UUID> protectionMarkListeners = ConcurrentHashMap.newKeySet();
        // At most one actual raw MARK per upstream generation, never a synthetic or recovered KLINE sample.
        private final java.util.concurrent.atomic.AtomicReference<Incoming> latestRawProtectionMark =
            new java.util.concurrent.atomic.AtomicReference<>();
        private final Map<UUID, Predicate<ExchangeGateway.MarketEvent>> listenerFilters = new ConcurrentHashMap<>();
        private final Map<UUID, Long> nextSubscriberDiagnosticAt = new ConcurrentHashMap<>();
        private final Map<UUID, Long> consumedTradeIds = new ConcurrentHashMap<>();
        private final Map<UUID, Instant> consumedKlineOpens = new ConcurrentHashMap<>();
        private final StreamEventConsumer<Incoming> ingress;
        private final Map<String, Instant> lastReceived = new ConcurrentHashMap<>();
        private final Map<String, Instant> lastEventTime = new ConcurrentHashMap<>();
        private final java.util.NavigableMap<Instant, ExchangeGateway.Kline> referenceKlines = new java.util.TreeMap<>();
        /**
         * Holds live events while REST recovery is running without blocking the ingress consumer.
         * Bounded independently; overflow invalidates this stream and triggers the existing safe replay.
         */
        private final java.util.ArrayDeque<Incoming> recoveryBuffer = new java.util.ArrayDeque<>();
        private final Map<KlineHistoryReadKey, CompletableFuture<List<ExchangeGateway.Kline>>> klineHistoryReads = new ConcurrentHashMap<>();
        private final Map<UUID, Consumer<Boolean>> healthListeners = new ConcurrentHashMap<>();
        private final java.util.concurrent.atomic.LongAccumulator maxNetworkLag = new java.util.concurrent.atomic.LongAccumulator(Long::max, 0);
        private final java.util.concurrent.atomic.LongAccumulator maxQueueLag = new java.util.concurrent.atomic.LongAccumulator(Long::max, 0);
        private ExchangeGateway.MarketStreamSession upstream;
        private ScheduledFuture<?> watchdog;
        private ScheduledFuture<?> reconnect;
        private ScheduledFuture<?> boundaryRecoveryTask;
        private volatile Instant boundaryRecoveryOpen;
        private volatile Instant boundaryKlineIngressAt;
        private volatile Instant latestKlineIngressOpen;
        private volatile Instant latestKlineIngressAt;
        private long boundaryRecoveryDeadlineNanos;
        private Instant lastKlineOpen;
        private boolean lastKlineClosed;
        private Long lastTradeId;
        private volatile long generation;
        private volatile boolean closed;
        private volatile boolean connected;
        private volatile boolean recovering;
        private boolean terminalFailure;
        private Long requiredTradeId;
        private Instant connectionStarted;
        private Instant recoveryStarted;
        // 同一K线周期重复进入补偿时仅首次告警；实际校验及交易门控不受影响。
        private Instant lastRecoveryWarningPeriod;
        private long nextMetricsAt;
        private long nextClockSkewWarningAt;
        private long nextClockSyncWarningAt;
        private long nextQueueLagWarningAt;
        private long nextStaleEventLogAt;
        /**
         * MARK freshness measured at event consumption, not at the watchdog sample.
         */
        private volatile long lastMarkProcessingLagMs = -1;
        private volatile boolean lastMarkFreshAtProcessing;
        private java.util.concurrent.Future<?> recoveryTask;
        private java.util.concurrent.Future<?> quietCheckTask;
        private long nextQuietCheckAt;

        private SharedStream(Key key) {
            this.key = key;
            ingress = new StreamEventConsumer<>(properties.getMarket().getQueueCapacity(), incoming -> {
                long dequeuedAtNanos = System.nanoTime();
                onEvent(incoming.generation(), incoming.event(), incoming.enqueuedAtNanos(), dequeuedAtNanos, 0L, null);
            }, ex -> disconnect(ex), () -> scheduleDisconnect("上游消费队列溢出，行情存在缺口"));
        }

        private synchronized void add(UUID id, Consumer<ExchangeGateway.MarketEvent> listener, Consumer<Boolean> health,
                                      Predicate<ExchangeGateway.MarketEvent> filter, boolean protectionMarks) {
            healthListeners.put(id, health);
            listenerFilters.put(id, filter);
            health.accept(false);
            StreamEventConsumer<Incoming> consumer = new StreamEventConsumer<>(properties.getMarket().getQueueCapacity(), delivery -> {
                if (closed || delivery.generation() != generation) {
                    return;
                }
                ExchangeGateway.MarketEvent event = delivery.event();
                if (protectionMarks) {
                    if (!"MARK".equals(event.type()) || event.replay() || event.stale()
                        || !key.symbol().equalsIgnoreCase(event.symbol()) || !key.interval().equalsIgnoreCase(event.interval())
                        || event.price() == null || event.price().signum() <= 0) {
                        return;
                    }
                    Instant now = Instant.now();
                    if (MarketEventFreshness.isFresh(event.eventTime(), event.receivedAt(), now,
                        now.plusMillis(gateway.exchangeTimeOffsetMillis(key.runMode())), properties.getMarket().getMaxEventAgeMillis())
                        && !closed && delivery.generation() == generation) {
                        listener.accept(event);
                    }
                    return;
                }
                if ("TRADE_CURSOR".equals(event.type())) {
                    if (event.sequenceId() != null) {
                        consumedTradeIds.merge(id, event.sequenceId(), Math::max);
                    }
                    return;
                }
                if ("CONNECTED".equals(event.type())) {
                    synchronized (this) {
                        if (closed || delivery.generation() != generation || !connected) {
                            return;
                        }
                        health.accept(true);
                    }
                }
                long subscriberQueueWaitMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - delivery.enqueuedAtNanos()));
                long listenerStartedNanos = System.nanoTime();
                try {
                    listener.accept(event);
                } catch (RuntimeException ex) {
                    if (delivery.generation() != generation) {
                        return;
                    }
                    throw ex;
                } finally {
                    long listenerProcessingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - listenerStartedNanos);
                    if (subscriberQueueWaitMs >= 1_000L || listenerProcessingMs >= 1_000L) {
                        long now = System.currentTimeMillis();
                        Long nextLogAt = nextSubscriberDiagnosticAt.get(id);
                        if (nextLogAt == null || now >= nextLogAt) {
                            nextSubscriberDiagnosticAt.put(id, now + 10_000L);
                            log.warn("下游行情消费者延迟拆分 mode={} symbol={} interval={} listenerId={} type={} subscriberQueueWaitMs={} listenerProcessingMs={}",
                                key.runMode(), key.symbol(), key.interval(), id, event.type(), subscriberQueueWaitMs, listenerProcessingMs);
                        }
                    }
                }
                if (delivery.generation() != generation) {
                    return;
                }
                if ("TRADE".equals(event.type()) && event.sequenceId() != null) {
                    consumedTradeIds.computeIfPresent(id, (ignored, consumed) -> event.sequenceId() == consumed + 1 ? event.sequenceId() : consumed);
                }
                if (event.kline() != null) {
                    consumedKlineOpens.computeIfPresent(id, (ignored, consumed) -> event.kline().openTime().isAfter(consumed) ? event.kline().openTime() : consumed);
                }
            }, ex -> {
                if (protectionMarks) {
                    log.warn("独立保护MARK核验失败，保持入场流隔离 symbol={}", key.symbol(), ex);
                } else {
                    log.error("行情消费者失败，暂停决策并从成功游标恢复: symbol={}, interval={}, listenerId={}", key.symbol(), key.interval(), id, ex);
                    scheduleDisconnect("行情消费者处理失败");
                }
            }, () -> {
                if (protectionMarks) log.warn("独立保护MARK消费队列溢出，等待新鲜MARK或REST兜底 symbol={}", key.symbol());
                else scheduleDisconnect("下游消费队列溢出，暂停决策并恢复行情");
            });
            if (protectionMarks) {
                // MARK-only consumers never acknowledge TRADE/KLINE. Do not let their
                // frozen cursors participate in ordinary subscribers' recovery watermark.
                protectionMarkListeners.add(id);
            } else {
                if (lastTradeId != null) {
                    consumedTradeIds.put(id, lastTradeId);
                }
                if (lastKlineOpen != null) {
                    consumedKlineOpens.put(id, lastKlineOpen);
                }
            }
            listeners.put(id, consumer);
            if (listeners.size() == 1) {
                start();
                watchdog = scheduler.scheduleAtFixedRate(this::checkHealth, 5, 5, TimeUnit.SECONDS);
            } else if (protectionMarks) {
                // A newly linked position need not wait for the next WS tick. The normal protection
                // consumer still verifies generation, source, exchange time and original reception time.
                Incoming latest = latestRawProtectionMark.get();
                if (latest != null && latest.generation() == generation) consumer.accept(latest);
            } else {
                // 持有共享流锁，保证参考回放先于该订阅者的实时事件和就绪通知入队。
                for (ExchangeGateway.Kline kline : referenceKlines.values()) {
                    ExchangeGateway.MarketEvent event = withOneMinuteMa(new ExchangeGateway.MarketEvent("KLINE", key.symbol(), key.interval(), null, kline, Instant.now(), null,
                        Instant.now(), true));
                    if (filter.test(event)) {
                        consumer.accept(new Incoming(generation, event));
                    }
                }
                ExchangeGateway.MarketEvent statusEvent = connected
                    ? status("CONNECTED", lastEventTime.get("MARK"), lastReceived.get("MARK"))
                    : status(terminalFailure ? "ERROR" : "CONNECTING");
                if (filter.test(statusEvent)) {
                    consumer.accept(new Incoming(generation, statusEvent));
                }
                if (!terminalFailure && !recovering && lastKlineOpen != null) {
                    ExchangeGateway.MarketEvent klineReadyEvent = status("KLINE_READY");
                    if (filter.test(klineReadyEvent)) {
                        consumer.accept(new Incoming(generation, klineReadyEvent));
                    }
                }
            }
        }

        private List<ExchangeGateway.Kline> history(Instant from, int limit) {
            if ("TESTNET".equals(key.runMode())) {
                return from == null ? gateway.queryKlines(key.runMode(), key.symbol(), key.interval(), limit) : gateway.queryKlinesFrom(key.runMode(), key.symbol(),
                    key.interval(), from, limit);            }            return from == null ? gateway.queryKlines(key.symbol(), key.interval(), limit) : gateway.queryKlinesFrom(key.symbol(), key.interval(), from, limit);
        }

        private Instant exchangeNow() {            long offsetMillis = gateway.exchangeTimeOffsetMillis(key.runMode());
            return Instant.now().plusMillis(offsetMillis);
        }

        /**
         * 同一连接代次、同一K线游标的恢复与静默校验共用在途REST读取，不缓存已完成结果。
         */
        private List<ExchangeGateway.Kline> queryHistoryShared(long attempt, Instant from, int limit) {
            KlineHistoryReadKey readKey = new KlineHistoryReadKey(attempt, from, limit);
            CompletableFuture<List<ExchangeGateway.Kline>> created = new CompletableFuture<>();
            CompletableFuture<List<ExchangeGateway.Kline>> existing = klineHistoryReads.putIfAbsent(readKey, created);
            if (existing != null) {
                try {
                    return existing.join();
                } catch (CompletionException ex) {
                    if (ex.getCause() instanceof RuntimeException runtimeException) {
                        throw runtimeException;
                    }
                    throw ex;
                }
            }
            try {
                List<ExchangeGateway.Kline> queried = recoveryRead(attempt, "KLINE", () -> from == null ? history(null, limit) : history(from, limit));
                List<ExchangeGateway.Kline> result = queried == null ? List.of() : List.copyOf(queried);
                created.complete(result);
                return result;
            } catch (RuntimeException ex) {
                created.completeExceptionally(ex);
                throw ex;
            } finally {
                klineHistoryReads.remove(readKey, created);
            }
        }

        private void remove(UUID id) {
            StreamEventConsumer<Incoming> listener = listeners.remove(id);
            protectionMarkListeners.remove(id);
            if (listener != null) {
                listener.close();
            }
            healthListeners.remove(id);
            listenerFilters.remove(id);
            nextSubscriberDiagnosticAt.remove(id);
            consumedTradeIds.remove(id);
            consumedKlineOpens.remove(id);
        }

        /**
         * 建立上游订阅并初始化新鲜度、事件游标和补偿状态。
         */
        private synchronized void start() {
            if (closed || terminalFailure || listeners.isEmpty()) {
                return;
            }
            long attempt = ++generation;
            latestRawProtectionMark.set(null);
            connected = false;
            recovering = true;
            lastEventTime.clear();
            lastMarkProcessingLagMs = -1;
            lastMarkFreshAtProcessing = false;
            connectionStarted = Instant.now();
            recoveryStarted = connectionStarted;
            lastReceived.put("KLINE", connectionStarted);
            lastReceived.put("MARK", connectionStarted);
            signalUnhealthy();
            publish(status("CONNECTING"));
            try {
                Consumer<ExchangeGateway.MarketEvent> listener = event -> {
                    if ("DISCONNECTED".equals(event.type()) || "ERROR".equals(event.type())) {
                        if (attempt == generation) {
                            scheduleDisconnect("上游行情流断开");
                        }
                    } else {
                        if ("KLINE".equals(event.type()) && event.kline() != null) {
                            Instant ingressAt = event.receivedAt() == null ? Instant.now() : event.receivedAt();
                            Instant ingressOpen = event.kline().openTime();
                            Instant latestIngressOpen = latestKlineIngressOpen;
                            if (latestIngressOpen == null || !ingressOpen.isBefore(latestIngressOpen)) {
                                latestKlineIngressAt = ingressAt;
                                latestKlineIngressOpen = ingressOpen;
                            }
                            Instant expectedOpen = boundaryRecoveryOpen;
                            if (expectedOpen != null && expectedOpen.equals(event.kline().openTime())) {
                                boundaryKlineIngressAt = ingressAt;
                            }
                        }
                        if ("MARK".equals(event.type()) && !closed && attempt == generation) {
                            // Preserve the original event and clocks; never advance freshness by resubscription.
                            if (!event.replay() && !event.stale() && event.eventTime() != null && event.receivedAt() != null
                                && event.price() != null && event.price().signum() > 0
                                && key.symbol().equalsIgnoreCase(event.symbol()) && key.interval().equalsIgnoreCase(event.interval())) {
                                var incoming = new Incoming(attempt, event);
                                latestRawProtectionMark.accumulateAndGet(incoming, (old, next) ->
                                    old == null || next.generation() > old.generation()
                                        || next.generation() == old.generation() && next.event().eventTime().isAfter(old.event().eventTime())
                                        ? next : old);
                            }
                            // Raw MARK is evaluated by the dedicated consumer with its own exchange/local freshness checks.
                            for (UUID id : protectionMarkListeners) {
                                StreamEventConsumer<Incoming> protection = listeners.get(id);
                                if (protection != null) protection.accept(new Incoming(attempt, event));
                            }
                        }
                        ingress.accept(new Incoming(attempt, event));
                    }
                };
                upstream = "TESTNET".equals(key.runMode()) ? gateway.subscribeMarket(key.runMode(), key.symbol(), key.interval(), listener) :
                    gateway.subscribeMarket(key.symbol(), key.interval(), listener);
                recoveryTask = recoveryExecutor.submit(() -> restoreHistory(attempt));
            } catch (RuntimeException ex) {
                disconnect(ex);
            }
        }

        /**
         * REST 在独立线程执行；实时事件由 ingress 消费后进入有界恢复缓冲区，避免阻塞上游入口。
         */
        private void restoreHistory(long attempt) {
            try {
                Instant cursor;
                synchronized (this) {
                    if (closed || attempt != generation) {
                        return;
                    }
                    cursor = lastKlineOpen;
                }
                do {
                    Instant from = cursor;
                    List<ExchangeGateway.Kline> history = queryHistoryShared(attempt, from, from == null ? 8 : 1000);
                    if (history == null || history.isEmpty()) {
                        throw new IllegalStateException("K线历史为空，不能确认行情已就绪");
                    }
                    if (cursor == null && history.size() < 2) {
                        throw new IllegalStateException("K线历史不足两根，无法建立策略参考价格");
                    }
                    for (ExchangeGateway.Kline kline : history) {
                        synchronized (this) {
                            if (closed || attempt != generation) {
                                return;
                            }
                            validateKline(kline);
                            if (lastKlineOpen != null && kline.openTime().isBefore(lastKlineOpen)) {
                                continue;
                            }
                            if (lastKlineOpen != null && kline.openTime().isAfter(nextOpen(lastKlineOpen))) {
                                throw new IllegalStateException("REST K线仍存在时间缺口");
                            }
                            if (lastKlineOpen != null && kline.openTime().equals(lastKlineOpen) && lastKlineClosed && !kline.closed()) {
                                continue;
                            }
                            if (lastKlineOpen != null && kline.openTime().isAfter(lastKlineOpen) && !lastKlineClosed) {
                                throw new IllegalStateException("REST未确认上一根K线最终收盘");
                            }
                            rememberReference(kline);
                            lastKlineOpen = kline.openTime();
                            lastKlineClosed = kline.closed();
                        }
                        publishReplay(attempt, new ExchangeGateway.MarketEvent("KLINE", key.symbol(), key.interval(), null, kline, Instant.now(), null, Instant.now(), true));
                    }
                    if (history.size() < 1000) {
                        break;
                    }
                    Instant next = nextOpen(history.get(history.size() - 1).openTime());
                    if (cursor != null && !next.isAfter(cursor)) {
                        throw new IllegalStateException("K线补偿游标未前进");
                    }
                    cursor = next;
                } while (!closed && attempt == generation);
                Instant exchangeNow = exchangeNow();
                synchronized (this) {
                    if (closed || attempt != generation) {
                        return;
                    }
                    // REST可能在周期切换瞬间只返回刚收盘的一根；新周期由已缓冲的WS补齐。
                    if (lastKlineOpen == null || nextOpen(nextOpen(lastKlineOpen)).isBefore(exchangeNow)) {
                        throw new IllegalStateException("REST K线未补齐到当前周期");
                    }
                }
                recoverTrades(attempt);
                // 在持有共享流锁之前完成时间偏移读取，避免恢复重放期间阻塞行情入口。
                long replayExchangeOffsetMillis = gateway.exchangeTimeOffsetMillis(key.runMode());
                synchronized (this) {
                    if (closed || attempt != generation) {
                        return;
                    }
                    if (requiredTradeId != null && (lastTradeId == null || lastTradeId < requiredTradeId)) {
                        throw new IllegalStateException("REST成交补偿尚未覆盖检测到的缺口");
                    }
                    requiredTradeId = null;
                    recovering = false;
                    // REST只确认K线状态，不能刷新WS的MARK心跳。
                    lastReceived.put("KLINE", Instant.now());
                    notifyAll();
                    // Keep the lock while draining so newer ingress events cannot overtake the buffer.
                    while (!recoveryBuffer.isEmpty() && !closed && attempt == generation && !recovering) {
                        Incoming buffered = recoveryBuffer.removeFirst();
                        long recoveryBufferWaitNanos = Math.max(0L, System.nanoTime() - buffered.dequeuedAtNanos());
                        onEvent(buffered.generation(), buffered.event(), buffered.enqueuedAtNanos(), buffered.dequeuedAtNanos(),
                            recoveryBufferWaitNanos, replayExchangeOffsetMillis);
                    }
                    if (!closed && attempt == generation && !recovering && lastKlineOpen != null) {
                        publish(status("KLINE_READY"));
                    }
                }
                log.info("行情历史恢复完成，等待当前周期K线有效和新鲜MARK: symbol={}, interval={}, lastOpen={}", key.symbol(), key.interval(), lastKlineOpen);
            } catch (RuntimeException ex) {
                synchronized (this) {
                    if (!closed && attempt == generation) {
                        if (unsupportedSymbol(ex)) {
                            failPermanently(ex);
                        } else if (networkFailure(ex)) {
                            // REST不稳定不能连带拆掉健康WS；保持缓冲和决策暂停，继续精确补偿。
                            log.warn("行情REST补偿网络失败，保留WS并退避重试: symbol={}, interval={}, errorType={}", key.symbol(), key.interval(), ex.getClass().getSimpleName());
                            long retryDelayMillis = recoveryRetryDelayMillis(ex);
                            recoveryTask = scheduler.schedule(() -> {
                                synchronized (this) {
                                    if (!closed && attempt == generation) {
                                        recoveryTask = recoveryExecutor.submit(() -> restoreHistory(attempt));
                                    }
                                }
                            }, retryDelayMillis, TimeUnit.MILLISECONDS);
                        } else {
                            disconnect(ex);
                        }
                    }
                }
            }
        }

        /**
         * 识别可通过延迟重连恢复的网络故障，不吞掉协议或数据错误。
         */
        private boolean networkFailure(Throwable error) {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof java.io.IOException || cause instanceof ExchangeMarketPort.RequestDeferredException ||
                    cause instanceof ExchangeMarketPort.RateLimitException) {
                    return true;
                }
                if (!Thread.currentThread().isInterrupted() && cause instanceof org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException request) {
                    String rootCauseType = request.rootCauseType();
                    if ("java.io.IOException".equals(rootCauseType) || "java.io.EOFException".equals(rootCauseType)
                        || "java.io.InterruptedIOException".equals(rootCauseType) || "java.net.SocketException".equals(rootCauseType)
                        || "java.net.SocketTimeoutException".equals(rootCauseType) || "java.net.ConnectException".equals(rootCauseType)
                        || "java.net.UnknownHostException".equals(rootCauseType) || "javax.net.ssl.SSLException".equals(rootCauseType)
                        || "javax.net.ssl.SSLHandshakeException".equals(rootCauseType)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private long recoveryRetryDelayMillis(Throwable error) {
            long delay = TimeUnit.SECONDS.toMillis(Math.max(1, properties.getMarket().getReconnectDelaySeconds()));
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof ExchangeMarketPort.RequestDeferredException deferred) {
                    delay = Math.max(delay, deferred.retryAfterMillis());
                    delay += java.util.concurrent.ThreadLocalRandom.current().nextLong(0, 1_001L);
                } else if (cause instanceof ExchangeMarketPort.RateLimitException rateLimit) {
                    delay = Math.max(delay, rateLimit.retryAfterMillis());
                    delay += java.util.concurrent.ThreadLocalRandom.current().nextLong(0, 1_001L);
                }
            }
            return delay;
        }

        private boolean rateLimited(Throwable error) {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof ExchangeMarketPort.RateLimitException) {
                    return true;
                }
            }
            return false;
        }

        private boolean requestDeferred(Throwable error) {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof ExchangeMarketPort.RequestDeferredException) {
                    return true;
                }
            }
            return false;
        }

        private boolean clockUnavailable(Throwable error) {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof ExchangeMarketPort.RequestDeferredException ||
                    cause instanceof ExchangeMarketPort.RateLimitException) {
                    return true;
                }
            }
            return false;
        }

        private boolean unsupportedSymbol(Throwable error) {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof ExchangeMarketPort.UnsupportedMarketSymbolException) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 仅重试公共只读查询，绝不重试交易副作用。
         */
        private <T> T recoveryRead(long attempt, String queryType, java.util.function.Supplier<T> query) {
            for (int retry = 0; ; retry++) {
                if (closed || attempt != generation) {
                    throw new java.util.concurrent.CancellationException("行情恢复代次失效");
                }
                long waitStartedNanos = System.nanoTime();
                int queuedReaders = recoveryReads.getQueueLength();
                try {
                    recoveryReads.acquire();
                    long acquiredAtNanos = System.nanoTime();
                    long semaphoreWaitMillis = TimeUnit.NANOSECONDS.toMillis(acquiredAtNanos - waitStartedNanos);
                    try {
                        if (closed || attempt != generation) {
                            throw new java.util.concurrent.CancellationException("行情恢复代次失效");
                        }
                        long queryStartedNanos = System.nanoTime();
                        try {
                            return query.get();
                        } finally {
                            long restQueryMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - queryStartedNanos);
                            if (semaphoreWaitMillis >= 100L || restQueryMillis >= 1_000L) {
                                log.warn("行情恢复REST读取耗时拆分: mode={} symbol={} interval={} queryType={} attempt={} retry={} semaphoreWaitMs={} restQueryMs={} queuedReaders={} queueLengthAfterAcquire={}",
                                    key.runMode(), key.symbol(), key.interval(), queryType, attempt, retry, semaphoreWaitMillis, restQueryMillis,
                                    queuedReaders, recoveryReads.getQueueLength());
                            }
                        }
                    } finally {
                        recoveryReads.release();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.util.concurrent.CancellationException("行情恢复已取消");
                } catch (RuntimeException ex) {
                    if (retry >= 2 || !networkFailure(ex) || rateLimited(ex) || requestDeferred(ex)) {
                        throw ex;
                    }
                    log.warn("行情REST只读重试: symbol={}, interval={}, attempt={}, errorType={}", key.symbol(), key.interval(), retry + 1, ex.getClass().getSimpleName());
                    try {
                        Thread.sleep(500L << retry);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new java.util.concurrent.CancellationException("行情恢复已取消");
                    }
                }
            }
        }

        /**
         * 发布历史补偿事件并忽略过期恢复轮次产生的结果。
         */
        private void publishReplay(long attempt, ExchangeGateway.MarketEvent event) {
            if (closed || attempt != generation) {
                return;
            }
            ExchangeGateway.MarketEvent replayEvent = withOneMinuteMa(event);
            listeners.forEach((id, consumer) -> {
                Predicate<ExchangeGateway.MarketEvent> filter = listenerFilters.get(id);
                if (filter == null || !filter.test(replayEvent)) {
                    return;
                }
                if (replayEvent.kline() != null) {
                    consumedKlineOpens.putIfAbsent(id, replayEvent.kline().openTime());
                }
                if (replayEvent.sequenceId() != null) {
                    consumedTradeIds.putIfAbsent(id, replayEvent.sequenceId() - 1);
                }
                consumer.acceptReplay(new Incoming(attempt, replayEvent));
            });
        }

        private ExchangeGateway.MarketEvent withOneMinuteMa(ExchangeGateway.MarketEvent event) {
            if (!"1m".equals(key.interval()) || (!"KLINE".equals(event.type()) && !"MARK".equals(event.type()))) {
                return event;
            }
            synchronized (this) {
                OneMinuteMovingAverage.Snapshot snapshot = OneMinuteMovingAverage.calculate(referenceKlines.values());
                return event.withOneMinuteMa(snapshot.ma5(), snapshot.ma7(), snapshot.trend(), snapshot.ready());
            }
        }

        /**
         * 保留当前K线及最近7根已收盘K线，供晚加入的订阅者计算MA7等指标；
         * 不另发REST，也不回放交易信号。
         */
        private void rememberReference(ExchangeGateway.Kline kline) {
            referenceKlines.put(kline.openTime(), kline);
            while (referenceKlines.size() > 8) {
                referenceKlines.pollFirstEntry();
            }
        }

        /**
         * 校验补偿 K 线时间边界和连续性；不完整时保持流未就绪。
         */
        private void validateKline(ExchangeGateway.Kline kline) {
            if (kline == null || kline.openTime() == null || kline.closeTime() == null || kline.open() == null || kline.high() == null || kline.low() == null || kline.close() == null || kline.volume() == null || kline.open().signum() <= 0 || kline.low().signum() <= 0 || kline.close().signum() <= 0 || kline.volume().signum() < 0 || kline.high().compareTo(kline.open().max(kline.close())) < 0 || kline.low().compareTo(kline.open().min(kline.close())) > 0 || kline.closeTime().isBefore(kline.openTime())) {
                throw new IllegalStateException("K线OHLCV或时间字段无效");
            }
        }

        /**
         * 按聚合成交游标补偿断线区间并验证补偿完整性。
         */
        private void recoverTrades(long attempt) {
            if (lastTradeId == null) {
                return;
            }
            for (int page = 0; page < 100 && !closed && attempt == generation; page++) {
                long fromId = lastTradeId + 1;
                List<ExchangeGateway.MarketEvent> trades = queryAggregateTradesShared(key, fromId, 1000,
                    () -> recoveryRead(attempt, "AGGREGATE_TRADES", () -> "TESTNET".equals(key.runMode())
                        ? gateway.queryAggregateTradesFrom(key.runMode(), key.symbol(), key.interval(), fromId, 1000)
                        : gateway.queryAggregateTradesFrom(key.symbol(), key.interval(), fromId, 1000)));
                if (trades.isEmpty()) {
                    return;
                }
                trades = trades.stream().map(trade -> new ExchangeGateway.MarketEvent(trade.type(), trade.symbol(), key.interval(),
                    trade.price(), trade.kline(), trade.eventTime(), trade.sequenceId(), trade.receivedAt(), trade.replay())).toList();
                for (ExchangeGateway.MarketEvent trade : trades) {
                    if (trade.sequenceId() == null || trade.sequenceId() != lastTradeId + 1) {
                        throw new IllegalStateException("REST 成交补偿仍存在序号缺口");
                    }
                    synchronized (this) {
                        if (closed || attempt != generation) {
                            return;
                        }
                        lastTradeId = trade.sequenceId();
                    }
                    publishReplay(attempt, trade);
                }
                if (trades.size() < 1000) {
                    return;
                }
            }
            throw new IllegalStateException("成交补偿超过100页，继续保持断线状态，禁止静默跳过历史");
        }

        private Instant nextOpen(Instant open) {
            String interval = key.interval();
            int count = Integer.parseInt(interval.substring(0, interval.length() - 1));
            return switch (interval.charAt(interval.length() - 1)) {
                case 'm' -> open.plusSeconds(count * 60L);
                case 'h' -> open.plusSeconds(count * 3600L);
                case 'd' -> open.plusSeconds(count * 86400L);
                case 'w' -> open.plusSeconds(count * 604800L);
                case 'M' -> open.atZone(ZoneOffset.UTC).plusMonths(count).toInstant();
                default -> throw new IllegalArgumentException("不支持的K线周期: " + interval);
            };
        }

        private void onEvent(long attempt, ExchangeGateway.MarketEvent event, long enqueuedAtNanos, long dequeuedAtNanos,
                             long recoveryBufferWaitNanos, Long resolvedExchangeOffsetMillis) {
            long processingStartedNanos = System.nanoTime();
            long ingressQueueWaitMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(dequeuedAtNanos - enqueuedAtNanos));
            long recoveryBufferWaitMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(recoveryBufferWaitNanos));
            long monitorWaitNanos = 0L;
            if (closed || attempt != generation || event == null) {
                return;
            }
            if (recovering) {
                long recoveryLockRequestedAtNanos = System.nanoTime();                synchronized (this) {
                    monitorWaitNanos += Math.max(0L, System.nanoTime() - recoveryLockRequestedAtNanos);                    if (closed || attempt != generation || event == null) {
                        return;                    }
                    if (recovering) {
                        bufferRecoveryEvent(attempt, event, enqueuedAtNanos, dequeuedAtNanos);
                        return;
                    }
                }
            }
            if ("DISCONNECTED".equals(event.type()) || "ERROR".equals(event.type())) {
                synchronized (this) {
                    if (!closed && attempt == generation) {
                        disconnect(new IllegalStateException("上游行情流断开"));
                    }
                }
                return;
            }
            if (!List.of("TRADE", "MARK", "KLINE").contains(event.type())) {
                return;
            }
            long exchangeOffsetMillis;
            try {
                exchangeOffsetMillis = resolvedExchangeOffsetMillis == null
                    ? gateway.exchangeTimeOffsetMillis(key.runMode()) : resolvedExchangeOffsetMillis;
            } catch (RuntimeException ex) {
                synchronized (this) {
                    if (closed || attempt != generation) {
                        return;
                    }
                    if (recovering) {
                        bufferRecoveryEvent(attempt, event, enqueuedAtNanos, dequeuedAtNanos);
                    } else if (!clockUnavailable(ex)) {
                        disconnect(ex);
                    } else {
                        connected = false;
                        signalUnhealthy();
                        warnClockUnavailable(ex);
                    }
                }
                return;
            }
            long lockRequestedAtNanos = System.nanoTime();
            synchronized (this) {
                monitorWaitNanos += Math.max(0L, System.nanoTime() - lockRequestedAtNanos);
                if (closed || attempt != generation || event == null) {
                    return;
                }
                if (recovering) {
                    bufferRecoveryEvent(attempt, event, enqueuedAtNanos, dequeuedAtNanos);
                    return;
                }
                Instant now = Instant.now();
                Instant exchangeNow = now.plusMillis(exchangeOffsetMillis);
                if (event.eventTime() == null) {
                    disconnect(new IllegalStateException("Binance事件时间缺失: type=" + event.type() + ", symbol=" + key.symbol()));
                    return;
                }
                long futureSkewMillis = java.time.Duration.between(exchangeNow, event.eventTime()).toMillis();
                if (futureSkewMillis > MAX_FUTURE_CLOCK_SKEW_MILLIS) {
                    disconnect(new IllegalStateException("Binance事件时间超前过大: symbol=" + key.symbol() + ", type=" + event.type() + ", futureSkewMs=" + futureSkewMillis + ", eventTime=" + event.eventTime() + ", exchangeNow=" + exchangeNow));
                    return;
                }
                Instant receivedAt = event.receivedAt() == null ? now : event.receivedAt();
                Instant processingEventTime = futureSkewMillis > 0 ? receivedAt.plusMillis(exchangeOffsetMillis) : event.eventTime();
                if (futureSkewMillis > 1_000L && System.currentTimeMillis() >= nextClockSkewWarningAt) {
                    nextClockSkewWarningAt = System.currentTimeMillis() + 30_000L;
                    log.warn("Binance行情时间领先服务端校准时钟，按校准后的接收时间处理: mode={} symbol={} type={} futureSkewMs={} eventTime={} receivedAt={}", key.runMode(), key.symbol(), event.type(),
                        futureSkewMillis, event.eventTime(), receivedAt);
                }
                long networkLag = Math.max(0, java.time.Duration.between(event.eventTime(), receivedAt.plusMillis(exchangeOffsetMillis)).toMillis());
                long queueLag = Math.max(0, java.time.Duration.between(receivedAt, now).toMillis());
                long preProcessNanos = Math.max(0L, System.nanoTime() - processingStartedNanos - monitorWaitNanos);
                long preProcessMs = TimeUnit.NANOSECONDS.toMillis(preProcessNanos);
                maxNetworkLag.accumulate(networkLag);
                maxQueueLag.accumulate(queueLag);
                if (queueLag >= 1_000L && System.currentTimeMillis() >= nextQueueLagWarningAt) {
                    nextQueueLagWarningAt = System.currentTimeMillis() + 10_000L;
                    log.warn("行情入口处理延迟拆分: mode={} symbol={} interval={} type={} queueLagMs={} ingressQueueWaitMs={} monitorWaitMs={} preProcessMs={} recoveryBufferWaitMs={} recovering={}",
                        key.runMode(), key.symbol(), key.interval(), event.type(), queueLag, ingressQueueWaitMs,
                        TimeUnit.NANOSECONDS.toMillis(monitorWaitNanos), preProcessMs, recoveryBufferWaitMs, recovering);
                }
                lastReceived.put(event.type(), receivedAt);
                long maxEventAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
                String freshnessFailure = MarketEventFreshness.rejectionReason(
                    processingEventTime, receivedAt, now, exchangeNow, maxEventAgeMillis);
                boolean fresh = freshnessFailure == null;
                if ("MARK".equals(event.type())) {
                    lastMarkProcessingLagMs = java.time.Duration.between(processingEventTime, exchangeNow).toMillis();
                    lastMarkFreshAtProcessing = fresh;
                }
                if (!fresh && !event.replay() && System.currentTimeMillis() >= nextStaleEventLogAt) {
                    nextStaleEventLogAt = System.currentTimeMillis() + 10_000L;
                    log.warn("行情入口发现过期实时行情，保留实时事件来源并交由订阅者拒绝 mode={} symbol={} interval={} type={} reason={} eventAgeMillis={} localReceiveAgeMillis={} networkLagMs={} queueLagMs={} ingressQueueWaitMs={} recoveryBufferWaitMs={} maxEventAgeMillis={}",
                        key.runMode(), key.symbol(), key.interval(), event.type(), freshnessFailure,
                        Math.max(0L, java.time.Duration.between(processingEventTime, exchangeNow).toMillis()),
                        Math.max(0L, java.time.Duration.between(receivedAt, now).toMillis()), networkLag, queueLag,
                        ingressQueueWaitMs, recoveryBufferWaitMs, maxEventAgeMillis);
                }
                Instant previous = lastEventTime.get(event.type());
                if (previous != null && processingEventTime.isBefore(previous)) {
                    return;
                }
                if (event.kline() != null) {
                    ExchangeGateway.Kline kline = event.kline();
                    validateKline(kline);
                    if (lastKlineOpen != null && kline.openTime().isBefore(lastKlineOpen)) {
                        return;
                    }
                    if (lastKlineOpen != null && kline.openTime().equals(lastKlineOpen) && lastKlineClosed && !kline.closed()) {
                        return;
                    }
                    if (lastKlineOpen != null && kline.openTime().isAfter(nextOpen(lastKlineOpen))) {
                        beginRecovery("检测到K线时间缺口", null);
                        return;
                    }
                    if (lastKlineOpen != null && kline.openTime().isAfter(lastKlineOpen) && !lastKlineClosed) {
                        beginRecovery("上一根K线收盘状态未确认", null);
                        return;
                    }
                    Instant candleEnd = nextOpen(kline.openTime());
                    if (!kline.closed() && !isEventTimeWithinKlinePeriod(event.eventTime(), kline.openTime(), candleEnd)) {
                        Instant followingEnd = nextOpen(candleEnd);
                        if (!event.replay() && !event.stale() && fresh && kline.openTime().equals(lastKlineOpen)
                            && isEventTimeWithinKlinePeriod(event.eventTime(), candleEnd, followingEnd)
                            && isEventTimeWithinKlinePeriod(exchangeNow, candleEnd, followingEnd)) {
                            // A trailing update for the previous candle is not current-period data.
                            // Drop it without changing the KLINE cursor; the final old candle and
                            // the real new candle may still arrive in order on this connection.
                            scheduleBoundaryRecovery(candleEnd);
                        } else {
                            beginRecovery("形成中K线与事件周期不一致，校验当前周期", null);
                        }
                        return;
                    }
                    rememberReference(kline);
                    lastKlineOpen = kline.openTime();
                    lastKlineClosed = kline.closed();
                    if (boundaryRecoveryOpen != null && !kline.openTime().isBefore(boundaryRecoveryOpen)) {
                        cancelBoundaryRecovery();
                    }
                }
                event = new ExchangeGateway.MarketEvent(event.type(), event.symbol(), event.interval(), event.price(), event.kline(), processingEventTime, event.sequenceId(),
                    receivedAt, event.replay()).withStale(event.stale() || !fresh);
                lastEventTime.put(event.type(), processingEventTime);
                if ("MARK".equals(event.type()) && fresh && !currentKlineValid(exchangeNow)) {
                    // MARK仍新鲜但当前周期K线已失效时，不能继续向订阅者刷新行情就绪状态。
                    // 与TRADE边界保护保持一致：相邻周期等待KLINE，跨过多个周期则立即REST补偿。
                    Instant expectedNextOpen = lastKlineOpen == null ? null : nextOpen(lastKlineOpen);
                    Instant expectedNextPeriodOpen = expectedNextOpen == null ? null : nextOpen(expectedNextOpen);
                    if (expectedNextOpen != null && isEventTimeWithinKlinePeriod(exchangeNow, expectedNextOpen, expectedNextPeriodOpen)) {
                        scheduleBoundaryRecovery(expectedNextOpen);
                    } else {
                        beginRecovery("新鲜MARK到达时当前K线已过期，REST校验当前状态", null);
                    }
                    return;
                }
                if (event.sequenceId() != null && "TRADE".equals(event.type())) {
                    if (lastTradeId != null && event.sequenceId() <= lastTradeId) {
                        return;
                    }
                    if (lastTradeId != null && event.sequenceId() > lastTradeId + 1) {
                        log.warn("成交事件序号缺口: symbol={}, previous={}, current={}，保留WS并精确补偿", key.symbol(), lastTradeId, event.sequenceId());
                        beginRecovery("成交事件序号缺口", event.sequenceId());
                        return;
                    }
                    if (!currentKlineValid(exchangeNow)) {
                        // The boundary/recovery branch below closes the gate under this same lock before publishing any cursor.
                        if (lastTradeId == null) {
                            lastTradeId = event.sequenceId() - 1;
                        }
                        if (fresh && lastKlineOpen != null && (
                            isEventTimeWithinKlinePeriod(processingEventTime, lastKlineOpen, nextOpen(lastKlineOpen))
                                || isTradeInNextKlinePeriod(processingEventTime, nextOpen(lastKlineOpen), nextOpen(nextOpen(lastKlineOpen))))) {
                            Instant expectedNextOpen = nextOpen(lastKlineOpen);
                            Instant expectedNextPeriodOpen = nextOpen(expectedNextOpen);
                            if (isEventTimeWithinKlinePeriod(exchangeNow, expectedNextOpen, expectedNextPeriodOpen)) {
                                // 仅跨入紧邻下一周期时等待KLINE；若交易所时间已跨越多个周期，必须立即补偿。
                                scheduleBoundaryRecovery(expectedNextOpen);
                                lastTradeId = event.sequenceId();
                                publishTradeCursor(attempt, event);
                                return;
                            }
                        }
                        Instant expectedNextOpen = lastKlineOpen == null ? null : nextOpen(lastKlineOpen);
                        Instant expectedNextPeriodOpen = expectedNextOpen == null ? null : nextOpen(expectedNextOpen);
                        String recoveryReason = "成交到达非相邻周期，先确认K线状态"
                            + " tradeEventTime=" + processingEventTime
                            + " exchangeNow=" + exchangeNow
                            + " lastKlineOpen=" + lastKlineOpen
                            + " expectedNextOpen=" + expectedNextOpen
                            + " expectedNextPeriodOpen=" + expectedNextPeriodOpen;
                        beginRecovery(recoveryReason, event.sequenceId());
                        return;
                    }
                    lastTradeId = event.sequenceId();
                }
                recordProtectionPriceSample(key.runMode(), key.symbol(), event);
                boolean becameConnected = !connected && currentKlineValid(exchangeNow) && lastMarkFreshAtProcessing
                    && lastEventTime.get("MARK") != null
                    && !lastEventTime.get("MARK").isBefore(exchangeNow.minusMillis(Math.max(1, properties.getMarket().getMaxEventAgeMillis())));
                if (becameConnected) {
                    connected = true;
                    log.info("行情已就绪: symbol={}, interval={}, klineOpen={}, networkLagMs={}, queueLagMs={}", key.symbol(), key.interval(), lastKlineOpen, networkLag, queueLag);
                }
                // 先按序交付建立健康状态的实时行情，再通知下游打开健康门禁。
                publish(event);
                if (becameConnected) {
                    publish(status("CONNECTED", lastEventTime.get("MARK"), lastReceived.get("MARK")));
                }
            }
        }

        /**
         * 必须在共享流锁内调用；保留事件最初的入口时间，供恢复完成后的延迟拆分使用。
         */
        private void bufferRecoveryEvent(long attempt, ExchangeGateway.MarketEvent event, long enqueuedAtNanos, long dequeuedAtNanos) {
            int capacity = Math.max(1, properties.getMarket().getQueueCapacity());
            if (recoveryBuffer.size() >= capacity) {
                scheduleDisconnect("行情恢复期间实时事件缓冲区溢出，必须重新补偿");
                return;
            }
            recoveryBuffer.addLast(new Incoming(attempt, event, enqueuedAtNanos, dequeuedAtNanos));
        }

        /**
         * K线可以由REST或WS确认；不把低活跃交易对的静默当成断线。
         */
        private boolean currentKlineValid(Instant exchangeNow) {
            return lastKlineOpen != null && !lastKlineClosed && !lastKlineOpen.isAfter(exchangeNow) && nextOpen(lastKlineOpen).isAfter(exchangeNow);
        }

        /**
         * 暂停决策并保留上游连接；补偿事件只恢复状态，不触发回溯交易。
         */
        private void beginRecovery(String reason, Long tradeId) {
            if (closed || recovering) {
                return;
            }
            cancelBoundaryRecovery();
            connected = false;
            recovering = true;
            requiredTradeId = tradeId;
            recoveryStarted = Instant.now();
            signalUnhealthy();
            // 同一周期可能先后由watchdog、TRADE和KLINE触发校验；避免刷屏误报为多次断线。
            Instant warningPeriod = lastKlineOpen == null ? null : nextOpen(lastKlineOpen);
            if (warningPeriod == null || !warningPeriod.equals(lastRecoveryWarningPeriod)) {
                lastRecoveryWarningPeriod = warningPeriod;
                log.warn("行情暂停决策并校验补偿，保留WS: symbol={}, interval={}, reason={}", key.symbol(), key.interval(), reason);
            } else {
                log.debug("同周期再次触发K线REST校验: symbol={}, interval={}, reason={}", key.symbol(), key.interval(), reason);
            }
            publish(status("CONNECTING"));
            long attempt = generation;
            if ("K线周期已切换，REST校验当前状态".equals(reason)
                || "K线周期切换等待超时，REST校验当前状态".equals(reason)) {
                // 周期边界附近多个交易对可能同时触发恢复；先暂停决策并缓冲WS，
                // 再按流标识错峰启动REST，避免集中争抢全局请求预算。
                long delayMillis = 250L + Math.floorMod(key.hashCode(), 2_001);
                recoveryTask = scheduler.schedule(() -> {
                    synchronized (this) {
                        if (!closed && attempt == generation && recovering) {
                            recoveryTask = recoveryExecutor.submit(() -> restoreHistory(attempt));
                        }
                    }
                }, delayMillis, TimeUnit.MILLISECONDS);
            } else {
                recoveryTask = recoveryExecutor.submit(() -> restoreHistory(attempt));
            }
        }

        /**
         * 紧邻周期切换时先关闭决策门禁，给独立KLINE流一个有界到达窗口；超时后才启动REST补偿。
         * 必须在共享流锁内调用。
         */
        private void scheduleBoundaryRecovery(Instant expectedOpen) {
            if (closed || recovering || expectedOpen == null) {
                return;
            }
            if (boundaryRecoveryTask != null && !boundaryRecoveryTask.isDone() && expectedOpen.equals(boundaryRecoveryOpen)) {
                // Retain the fail-closed transition even if a caller observes a re-opened health gate.
                if (connected) {
                    connected = false;
                    signalUnhealthy();
                    publish(status("CONNECTING"));
                }
                return;
            }
            cancelBoundaryRecovery();
            connected = false;
            signalUnhealthy();
            publish(status("CONNECTING"));
            log.info("行情周期边界暂缓REST恢复，等待新周期K线: symbol={} interval={} expectedOpen={} waitMs={}",
                key.symbol(), key.interval(), expectedOpen, KLINE_BOUNDARY_WAIT_MILLIS);
            boundaryRecoveryOpen = expectedOpen;
            boundaryKlineIngressAt = expectedOpen.equals(latestKlineIngressOpen) ? latestKlineIngressAt : null;
            long attempt = generation;
            boundaryRecoveryDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                KLINE_BOUNDARY_WAIT_MILLIS + Math.max(1L, properties.getMarket().getMaxEventAgeMillis()));
            boundaryRecoveryTask = scheduler.schedule(() -> checkBoundaryRecovery(expectedOpen, attempt),
                KLINE_BOUNDARY_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        }

        /**
         * 入口已收到目标K线但Ingress尚未消费时，短暂等待队列排空；总等待时间有上限。
         */
        private void checkBoundaryRecovery(Instant expectedOpen, long attempt) {
            synchronized (this) {
                if (closed || attempt != generation || recovering || !expectedOpen.equals(boundaryRecoveryOpen)) {
                    return;
                }
                if (lastKlineOpen != null && !lastKlineOpen.isBefore(expectedOpen)) {
                    cancelBoundaryRecovery();
                    return;
                }
                Instant ingressAt = boundaryKlineIngressAt;
                if (ingressAt != null
                    && Duration.between(ingressAt, Instant.now()).toMillis() <= Math.max(1L, properties.getMarket().getMaxEventAgeMillis())
                    && System.nanoTime() < boundaryRecoveryDeadlineNanos) {
                    boundaryRecoveryTask = scheduler.schedule(() -> checkBoundaryRecovery(expectedOpen, attempt),
                        KLINE_BOUNDARY_INGRESS_DRAIN_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
                    return;
                }
                boundaryRecoveryTask = null;
                boundaryRecoveryOpen = null;
                boundaryKlineIngressAt = null;
                beginRecovery("K线周期切换等待超时，REST校验当前状态", null);
            }
        }

        private void cancelBoundaryRecovery() {
            if (boundaryRecoveryTask != null) {
                boundaryRecoveryTask.cancel(false);
                boundaryRecoveryTask = null;
            }
            boundaryRecoveryOpen = null;
            boundaryKlineIngressAt = null;
            boundaryRecoveryDeadlineNanos = 0L;
        }

        /**
         * 构造携带当前连接代次与健康状态的内部流事件。
         */
        private ExchangeGateway.MarketEvent status(String type) {
            return new ExchangeGateway.MarketEvent(type, key.symbol(), key.interval(), null, null, Instant.now());
        }

        private ExchangeGateway.MarketEvent status(String type, Instant eventTime, Instant receivedAt) {
            return new ExchangeGateway.MarketEvent(type, key.symbol(), key.interval(), null, null, eventTime, null, receivedAt, false);
        }

        /**
         * 向订阅者分发事件，并隔离单个监听器抛出的异常。
         */
        private void publish(ExchangeGateway.MarketEvent event) {
            ExchangeGateway.MarketEvent publishedEvent = withOneMinuteMa(event);
            listeners.forEach((id, listener) -> {
                Predicate<ExchangeGateway.MarketEvent> filter = listenerFilters.get(id);
                if (filter == null || !filter.test(publishedEvent)) {
                    return;
                }
                if ("TRADE".equals(publishedEvent.type()) && publishedEvent.sequenceId() != null) {
                    consumedTradeIds.putIfAbsent(id, publishedEvent.sequenceId() - 1);
                }
                if (publishedEvent.kline() != null) {
                    consumedKlineOpens.putIfAbsent(id, publishedEvent.kline().openTime());
                }
                listener.accept(new Incoming(generation, publishedEvent));
            });
        }

        /**
         * 标记行情暂不可用并触发异步重连与缺口恢复。
         */
        /**
         * 按订阅者队列顺序推进被边界保护丢弃的成交游标，不把该成交暴露给策略。
         */
        private void publishTradeCursor(long attempt, ExchangeGateway.MarketEvent trade) {
            ExchangeGateway.MarketEvent cursorEvent = new ExchangeGateway.MarketEvent("TRADE_CURSOR", key.symbol(), key.interval(),
                null, null, trade.eventTime(), trade.sequenceId(), trade.receivedAt(), true);
            listeners.forEach((id, listener) -> {
                // Ordinary filtered listeners still need the ordered cursor marker;
                // protection subscribers consume only raw MARK and cannot acknowledge it.
                if (!protectionMarkListeners.contains(id)) {
                    listener.accept(new Incoming(attempt, cursorEvent));
                }
            });
        }

        private synchronized void scheduleDisconnect(String message) {
            connected = false;
            signalUnhealthy();
            if (!closed) {
                scheduler.execute(() -> disconnect(new IllegalStateException(message)));
            }
        }

        /**
         * 通知订阅者暂停决策，直到流恢复并完成补偿。
         */
        private void signalUnhealthy() {
            healthListeners.values().forEach(health -> health.accept(false));
        }

        /**
         * 定时检查流事件年龄、补偿状态和下游健康回调。
         */
        private void checkHealth() {
            synchronized (this) {
                if (closed || terminalFailure || reconnect != null) {
                    return;
                }
            }
            long exchangeOffsetMillis;
            try {
                exchangeOffsetMillis = gateway.exchangeTimeOffsetMillis(key.runMode());
            } catch (RuntimeException ex) {
                synchronized (this) {
                    if (closed || terminalFailure || reconnect != null || recovering) {
                        return;
                    }
                    if (clockUnavailable(ex)) {
                        connected = false;
                        signalUnhealthy();
                        warnClockUnavailable(ex);
                    } else {
                        disconnect(ex);
                    }
                }
                return;
            }
            Instant localNow = Instant.now();
            Instant exchangeNow = localNow.plusMillis(exchangeOffsetMillis);
            synchronized (this) {
                if (closed || terminalFailure || reconnect != null) {
                    return;
                }
                if (!connected && System.currentTimeMillis() >= nextMetricsAt) {
                    nextMetricsAt = System.currentTimeMillis() + 60_000L;
                    Instant markTime = lastEventTime.get("MARK");
                    Instant markReceived = lastReceived.get("MARK");
                    long maxAge = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
                    log.warn("行情未就绪诊断 mode={} symbol={} interval={} recovering={} wsMarkSeen={} markAgeMs={} markReceiveAgeMs={} maxEventAgeMs={} markFresh={} markProcessLagMs={} " +
                        "markFreshAtProcessing={} klineOpen={} klineClosed={} currentKlineValid={} listeners={} ingress={}", key.runMode(), key.symbol(), key.interval(), recovering,
                        markTime != null, markTime == null ? null : java.time.Duration.between(markTime, exchangeNow).toMillis(), markReceived == null ? null :
                            java.time.Duration.between(markReceived, localNow).toMillis(), maxAge, markTime != null && !markTime.isBefore(exchangeNow.minusMillis(maxAge)),
                        lastMarkProcessingLagMs, lastMarkFreshAtProcessing, lastKlineOpen, lastKlineClosed, currentKlineValid(exchangeNow), listeners.size(), ingress.statistics());
                }
                if (connectionStarted != null && connectionStarted.isBefore(Instant.now().minusSeconds(23 * 3600 + 55 * 60))) {
                    disconnect(new IllegalStateException("连接接近24小时有效期，主动轮换并补偿"));
                    return;
                }
                if (recovering) {
                    if ((recoveryTask == null || recoveryTask.isDone()) && recoveryStarted != null && recoveryStarted.isBefore(Instant.now().minusSeconds(120))) {
                        disconnect(new IllegalStateException("行情历史恢复超时"));
                    }
                    return;
                }
                Instant deadline = Instant.now().minusSeconds(Math.max(1, properties.getMarket().getIdleTimeoutSeconds()));
                // MARK按固定频率推送，用于检测连接存活；KLINE是数据更新流。
                if (lastReceived.getOrDefault("MARK", Instant.EPOCH).isBefore(deadline)) {
                    disconnect(new IllegalStateException("MARK流超时未收到事件"));
                    return;
                }
                if (!currentKlineValid(exchangeNow)) {
                    Instant expectedOpen = lastKlineOpen == null ? null : nextOpen(lastKlineOpen);
                    Instant expectedPeriodOpen = expectedOpen == null ? null : nextOpen(expectedOpen);
                    if (expectedOpen != null && isEventTimeWithinKlinePeriod(exchangeNow, expectedOpen, expectedPeriodOpen)) {
                        scheduleBoundaryRecovery(expectedOpen);
                    } else {
                        beginRecovery("K线周期已切换，REST校验当前状态", null);
                    }
                } else if (lastReceived.getOrDefault("KLINE", Instant.EPOCH).isBefore(deadline)) {
                    checkQuietKline();
                }
            }
        }

        private void warnClockUnavailable(RuntimeException error) {
            long now = System.currentTimeMillis();
            if (now >= nextClockSyncWarningAt) {
                nextClockSyncWarningAt = now + 30_000L;
                log.warn("Binance时间校准受限，保留WebSocket但暂停行情决策: symbol={} interval={} errorType={}", key.symbol(), key.interval(), error.getClass().getSimpleName());
            }
        }

        /**
         * 周期仍有效且 MARK 存活时，静默只触发合并的后台校验，不暂停健康行情。
         */
        private synchronized void checkQuietKline() {
            if (System.currentTimeMillis() < nextQuietCheckAt || quietCheckTask != null && !quietCheckTask.isDone()) {
                return;
            }
            long attempt = generation;
            Instant expectedOpen = lastKlineOpen;
            Instant expectedReceived = lastReceived.get("KLINE");
            nextQuietCheckAt = System.currentTimeMillis() + 60_000L;
            quietCheckTask = recoveryExecutor.submit(() -> {
                try {
                    List<ExchangeGateway.Kline> history = queryHistoryShared(attempt, expectedOpen, 1000);
                    Instant exchangeNow = exchangeNow();
                    synchronized (this) {
                        if (closed || attempt != generation || recovering || !expectedOpen.equals(lastKlineOpen) || !java.util.Objects.equals(expectedReceived, lastReceived.get(
                            "KLINE"))) {
                            return;
                        }
                        if (history == null || history.isEmpty()) {
                            throw new IllegalStateException("静默校验K线为空");
                        }
                        for (ExchangeGateway.Kline kline : history) {
                            validateKline(kline);
                        }
                        ExchangeGateway.Kline latest = history.get(history.size() - 1);
                        if (!latest.openTime().equals(expectedOpen) || latest.closed() || !currentKlineValid(exchangeNow)) {
                            beginRecovery("静默校验发现K线周期状态变化", null);
                            return;
                        }
                        // 不刷新 MARK 心跳；REST 事件只恢复K线状态，不生成回溯交易。
                        rememberReference(latest);
                        publishReplay(attempt, new ExchangeGateway.MarketEvent("KLINE", key.symbol(), key.interval(), null, latest, Instant.now(), null, Instant.now(), true));
                    }
                } catch (RuntimeException ex) {
                    synchronized (this) {
                        if (!closed && attempt == generation && !recovering) {
                            beginRecovery("静默校验未能确认K线状态", null);
                        }
                    }
                }
            });
        }

        /**
         * 使当前连接代次失效并安排受控重连和历史补偿。
         */
        private synchronized void disconnect(Throwable cause) {
            if (closed || terminalFailure || reconnect != null) {
                return;
            }
            log.warn("行情中断，暂停决策并重建: symbol={}, interval={}", key.symbol(), key.interval(), cause);
            signalUnhealthy();
            cancelBoundaryRecovery();
            ++generation;
            connected = false;
            recovering = false;
            notifyAll();
            if (recoveryTask != null) {
                recoveryTask.cancel(true);
            }
            if (quietCheckTask != null) {
                quietCheckTask.cancel(true);
            }
            nextQuietCheckAt = 0L;
            log.warn("行情恢复队列统计 symbol={}, interval={}, {}", key.symbol(), key.interval(), ingress.statistics());
            // 收到并不等于处理完成；从最慢消费者的提交游标补偿被清空的事件。
            lastTradeId = consumedTradeIds.values().stream().min(Long::compareTo).orElse(lastTradeId);
            lastKlineOpen = consumedKlineOpens.values().stream().min(Instant::compareTo).orElse(lastKlineOpen);
            lastKlineClosed = false;
            ingress.clear();
            recoveryBuffer.clear();
            listeners.values().forEach(StreamEventConsumer::clear);
            publish(status("DISCONNECTED"));            ExchangeGateway.MarketStreamSession old = upstream;
            upstream = null;
            int baseReconnectDelay = Math.max(1, properties.getMarket().getReconnectDelaySeconds());            long jitterMillis = ThreadLocalRandom.current().nextLong(0, TimeUnit.SECONDS.toMillis(baseReconnectDelay) + 1L);
            long reconnectDelay = reconnectDelayMillis(baseReconnectDelay, jitterMillis);
            reconnect = scheduler.schedule(() -> {
                synchronized (this) {
                    reconnect = null;
                    start();
                }            }, reconnectDelay, TimeUnit.MILLISECONDS);
            if (old != null) {
                try {
                    old.close();
                } catch (RuntimeException ex) {
                    log.warn("关闭旧行情连接失败", ex);
                }
            }
        }

        private synchronized void close() {
            closed = true;
            signalUnhealthy();
            cancelBoundaryRecovery();
            ++generation;
            recovering = false;
            notifyAll();
            if (recoveryTask != null) {
                recoveryTask.cancel(true);
            }
            if (quietCheckTask != null) {
                quietCheckTask.cancel(true);
            }
            nextQuietCheckAt = 0L;
            if (watchdog != null) {
                watchdog.cancel(false);
            }
            if (reconnect != null) {
                reconnect.cancel(false);
            }
            if (upstream != null) {
                upstream.close();
                upstream = null;
            }
            ingress.close();
            recoveryBuffer.clear();
            listeners.values().forEach(StreamEventConsumer::close);
            listeners.clear();
            protectionMarkListeners.clear();
        }

        /**
         * 将交易环境明确拒绝的标的隔离为终态，避免循环重建同一行情连接。
         */
        private synchronized void failPermanently(Throwable cause) {
            if (closed || terminalFailure) {
                return;
            }
            terminalFailure = true;
            signalUnhealthy();
            cancelBoundaryRecovery();
            ++generation;
            connected = false;
            recovering = false;
            notifyAll();
            if (recoveryTask != null) {
                recoveryTask.cancel(true);
            }
            if (quietCheckTask != null) {
                quietCheckTask.cancel(true);
            }
            nextQuietCheckAt = 0L;
            ingress.clear();
            recoveryBuffer.clear();
            listeners.values().forEach(StreamEventConsumer::clear);
            log.error("交易环境拒绝该行情交易对，已暂停该标的并停止自动重连: mode={} symbol={} interval={}", key.runMode(), key.symbol(), key.interval(), cause);
            publish(status("ERROR"));
            ExchangeGateway.MarketStreamSession old = upstream;
            upstream = null;
            if (old != null) {
                try {
                    old.close();
                } catch (RuntimeException ex) {
                    log.warn("关闭不支持标的的行情连接失败: mode={} symbol={}", key.runMode(), key.symbol(), ex);
                }
            }
        }
    }
}