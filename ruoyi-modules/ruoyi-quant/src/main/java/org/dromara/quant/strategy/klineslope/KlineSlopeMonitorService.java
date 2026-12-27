package org.dromara.quant.strategy.klineslope;


import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.MarketEventFreshness;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.market.OneMinuteMovingAverage;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetry;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetryHub;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.spi.telemetry.StrategySlopeMonitor;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * 交易终端只读斜率监控；复用共享行情流，不依赖策略 Runtime，也不执行任何交易动作。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KlineSlopeMonitorService implements StrategySlopeMonitor {
    private static final String MA_CROSS_CODE = "ma_cross_step";
    @Override
    public boolean supports(String pluginCode) {
        return KlineSlopeRateStrategy.CODE.equals(pluginCode) || MA_CROSS_CODE.equals(pluginCode);
    }
    private final StrategySlopeTelemetryHub telemetryHub;
    private final MarketStreamHub marketStreamHub;
    private final QuantStrategySymbolMapper strategySymbolMapper;
    private final QuantSymbolMapper symbolMapper;
    private final QuantProperties properties;
    private final ExchangeGateway gateway;
    private final Map<Key, Session> sessions = new ConcurrentHashMap<>();
    private final Map<MonitorKey, AtomicLong> sequences = new ConcurrentHashMap<>();

    /**
     * 为一个 SSE 客户端加入策略/账户监控会话；同一策略和账户的多个客户端共享行情订阅。
     */
    public AutoCloseable subscribe(QuantStrategy strategy, RuntimeCredentialSnapshot credential, String fallbackInterval) {
        if (strategy == null || credential == null || !supports(strategy.getPluginCode())) {
            return () -> {
            };
        }
        Key key = new Key(strategy.getId(), credential.credentialId(), fallbackInterval == null ? "" : fallbackInterval.trim());
        Session session = sessions.compute(key, (ignored, current) -> {
            if (current != null) {
                current.references++;
                log.info("实时斜率SSE监控会话 action=REUSE strategyId={} credentialId={} fallbackInterval={} references={} monitorCount={}",
                    strategy.getId(), credential.credentialId(), key.fallbackInterval(), current.references, current.monitors.size());
                return current;
            }
            Session created = new Session();
            startMonitors(created, strategy, credential, fallbackInterval);
            created.references = 1;
            log.info("实时斜率SSE监控会话 action=CREATE strategyId={} credentialId={} fallbackInterval={} references=1 monitorCount={}",
                strategy.getId(), credential.credentialId(), key.fallbackInterval(), created.monitors.size());
            return created;
        });
        AtomicBoolean released = new AtomicBoolean();
        return () -> {
            if (released.compareAndSet(false, true)) {
                sessions.computeIfPresent(key, (ignored, current) -> {
                    if (current != session) {
                        return current;
                    }
                    current.references--;
                    log.info("实时斜率SSE监控会话 action=RELEASE strategyId={} credentialId={} fallbackInterval={} references={} monitorCount={}",
                        strategy.getId(), credential.credentialId(), key.fallbackInterval(), current.references, current.monitors.size());
                    if (current.references == 0) {
                        log.info("实时斜率SSE监控会话 action=CLOSE strategyId={} credentialId={} fallbackInterval={} monitorCount={}",
                            strategy.getId(), credential.credentialId(), key.fallbackInterval(), current.monitors.size());
                        current.close();
                        return null;
                    }
                    return current;
                });
            }
        };
    }

    private void startMonitors(Session session, QuantStrategy strategy, RuntimeCredentialSnapshot credential, String fallbackInterval) {
        List<QuantStrategySymbol> bindings;
        try {
            bindings = strategySymbolMapper.selectList(new LambdaQueryWrapper<QuantStrategySymbol>()
                .eq(QuantStrategySymbol::getStrategyId, strategy.getId()));
        } catch (RuntimeException ex) {
            log.warn("实时斜率监控读取策略交易对失败 strategyId={}", strategy.getId(), ex);
            return;
        }
        if (bindings == null || bindings.isEmpty()) {
            return;
        }
        for (QuantStrategySymbol binding : bindings) {
            if ("1".equals(binding.getStatus())) {
                continue;
            }
            QuantSymbol symbol = null;
            String interval = binding.getIntervalCode();
            try {
                symbol = binding.getSymbolId() == null ? null : symbolMapper.selectById(binding.getSymbolId());
                if (symbol == null || !"0".equals(symbol.getStatus())) {
                    continue;
                }
                if (interval == null || interval.isBlank()) {
                    interval = fallbackInterval;
                }
                if (interval == null || interval.isBlank()) {
                    interval = strategy.getDefaultInterval();
                }
                if (interval == null || interval.isBlank()) {
                    log.warn("实时斜率监控缺少K线周期 strategyId={} symbol={}", strategy.getId(), symbol.getSymbol());
                    continue;
                }
                interval = interval.trim();
                Map<String, Object> params = new HashMap<>();
                if (strategy.getParamsJson() != null && !strategy.getParamsJson().isBlank()) {
                    params.putAll(QuantJsonMapper.readMap(strategy.getParamsJson()));
                }
                if (binding.getParamsJson() != null && !binding.getParamsJson().isBlank()) {
                    params.putAll(QuantJsonMapper.readMap(binding.getParamsJson()));
                }
                int leverage = binding.getLeverage() != null && binding.getLeverage() > 0
                    ? binding.getLeverage()
                    : strategy.getDefaultLeverage() == null || strategy.getDefaultLeverage() <= 0 ? 1 : strategy.getDefaultLeverage();
                Monitor monitor = new Monitor(strategy.getId(), credential.credentialId(), credential.runMode(),
                    symbol.getSymbol(), interval, leverage, params, MA_CROSS_CODE.equals(strategy.getPluginCode()));
                publish(monitor);
                try {
                    monitor.subscriptions.add(marketStreamHub.subscribe(
                        credential.runMode(), symbol.getSymbol(), interval, event -> {
                            try {
                                monitor.onMarketEvent(event);
                            } catch (RuntimeException ex) {
                                monitor.reportFailure(ex);
                            }
                        }, ignored -> {
                        }));
                    if (!monitor.marketOnly && !"1m".equalsIgnoreCase(interval)) {
                        Predicate<ExchangeGateway.MarketEvent> filter = event -> event != null
                            && ("KLINE".equalsIgnoreCase(event.type()) || "MARK".equalsIgnoreCase(event.type())
                            || "KLINE_READY".equals(event.type()) || "CONNECTED".equals(event.type())
                            || "CONNECTING".equals(event.type()) || "DISCONNECTED".equals(event.type())
                            || "ERROR".equals(event.type()));
                        monitor.subscriptions.add(marketStreamHub.subscribe(
                            credential.runMode(), symbol.getSymbol(), "1m", event -> {
                                try {
                                    monitor.onMaMarketEvent(event);
                                } catch (RuntimeException ex) {
                                    monitor.reportFailure(ex);
                                }
                            }, ignored -> {
                            }, filter));
                    }
                    session.monitors.add(monitor);
                } catch (RuntimeException ex) {
                    monitor.slopeBlockReason = "SUBSCRIPTION_FAILED";
                    publish(monitor);
                    monitor.close();
                    throw ex;
                }
            } catch (Exception ex) {
                log.warn("实时斜率监控订阅失败 strategyId={} credentialId={} symbol={} interval={}",
                    strategy.getId(), credential.credentialId(), symbol == null ? binding.getSymbolId() : symbol.getSymbol(), interval, ex);
            }
        }
    }

    @PreDestroy
    public void close() {
        sessions.values().forEach(Session::close);
        sessions.clear();
    }

    private void publish(Monitor monitor) {
        SlopeInput input = monitor.latestSlopeInput;
        Instant now = Instant.now();
        Instant exchangeNow = now.plusMillis(gateway.exchangeTimeOffsetMillis(monitor.runMode));
        long maxAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
        KlineSlopeRateStrategy.SlopeEvaluation evaluation = input == null ? null
            : KlineSlopeRateStrategy.calculateSlope(input.context(), monitor.params);
        SlopeInput displayInput = monitor.latestDisplaySlopeInput;
        KlineSlopeRateStrategy.SlopeEvaluation displayEvaluation = displayInput == null ? null
            : KlineSlopeRateStrategy.calculateSlope(displayInput.context(), monitor.params);
        long displayFreshForMillis = displayInput == null ? 0L : remainingFreshnessMillis(
            displayInput.context().eventTime(), displayInput.receivedAt(), now, exchangeNow, maxAgeMillis);
        boolean displayReady = displayEvaluation != null && displayFreshForMillis > 0;
        long slopeFreshForMillis = input == null ? 0L : remainingFreshnessMillis(
            input.context().eventTime(), input.receivedAt(), now, exchangeNow, maxAgeMillis);
        boolean slopeReady = evaluation != null && slopeFreshForMillis > 0;
        String slopeBlockReason = slopeReady ? null : monitor.slopeBlockReason;
        if (!slopeReady && (slopeBlockReason == null || slopeBlockReason.isBlank())) {
            if (input == null) {
                slopeBlockReason = "WAITING_FOR_MARKET";
            } else if (input.context().currentPrice() == null || input.context().currentPrice().signum() <= 0) {
                slopeBlockReason = "CURRENT_PRICE_MISSING";
            } else if (input.context().previousKlineOpenPrice() == null || input.context().previousKlineOpenPrice().signum() <= 0) {
                slopeBlockReason = "REFERENCE_KLINE_MISSING";
            } else if (evaluation == null) {
                slopeBlockReason = "SLOPE_INPUT_INVALID";
            } else {
                slopeBlockReason = "STALE_EVENT";
            }
        }
        // MARK 暂时失效时，回退到仍然新鲜的 TRADE/KLINE 输入；两者都过期则继续显示无效。
        if (!displayReady && slopeReady) {
            displayInput = input;
            displayEvaluation = evaluation;
            displayFreshForMillis = slopeFreshForMillis;
            displayReady = true;
        }

        long diagnosticNow = System.currentTimeMillis();
        if ((input != null || displayInput != null) && diagnosticNow >= monitor.nextSlopeCompareLogAt) {
            monitor.nextSlopeCompareLogAt = diagnosticNow + 30_000L;
            StrategyContext decisionContext = input == null ? null : input.context();
            StrategyContext displayContext = displayInput == null ? null : displayInput.context();
            log.info("斜率输入对照 source=MONITOR mode={} strategyId={} credentialId={} symbol={} interval={} "
                    + "decisionSource={} decisionEventType={} decisionEventTime={} decisionReceivedAt={} decisionCurrentPrice={} decisionPreviousKlineOpenPrice={} decisionKlineOpenTime={} decisionSlopePercent={} decisionDegrees={} decisionReady={} decisionFreshForMillis={} "
                    + "displaySource={} displayEventType={} displayEventTime={} displayReceivedAt={} displayCurrentPrice={} displayPreviousKlineOpenPrice={} displayKlineOpenTime={} displaySlopePercent={} displayDegrees={} displayReady={} displayFreshForMillis={}",
                monitor.runMode, monitor.strategyId, monitor.credentialId, monitor.symbol, monitor.interval,
                input == null ? null : input.source(), input == null ? null : input.eventType(), decisionContext == null ? null : decisionContext.eventTime(),
                input == null ? null : input.receivedAt(), decisionContext == null ? null : decisionContext.currentPrice(),
                decisionContext == null ? null : decisionContext.previousKlineOpenPrice(),
                decisionContext == null ? null : decisionContext.klineOpenTime(),
                evaluation == null ? null : evaluation.slopePercent(), evaluation == null ? null : evaluation.degrees(),
                slopeReady, slopeFreshForMillis,
                displayInput == null ? null : displayInput.source(), displayInput == null ? null : displayInput.eventType(), displayContext == null ? null : displayContext.eventTime(),
                displayInput == null ? null : displayInput.receivedAt(), displayContext == null ? null : displayContext.currentPrice(),
                displayContext == null ? null : displayContext.previousKlineOpenPrice(),
                displayContext == null ? null : displayContext.klineOpenTime(),
                displayEvaluation == null ? null : displayEvaluation.slopePercent(),
                displayEvaluation == null ? null : displayEvaluation.degrees(), displayReady, displayFreshForMillis);
        }

        String maBlockReason = monitor.marketOnly ? "FILTER_DISABLED" : maBlockReason(monitor.ma, now, exchangeNow, maxAgeMillis);
        boolean maReady = maBlockReason == null;
        long maFreshForMillis = maReady ? remainingFreshnessMillis(
            monitor.ma.eventTime, monitor.ma.receivedAt, now, exchangeNow, maxAgeMillis) : 0L;
        // MA 快照不应在每个整分钟边界被人为提前过期。
        // 是否仍可用于决策由实时事件新鲜度和最近已收盘 K 线时间共同判定。
        BigDecimal ma5 = maReady ? monitor.ma.ma5 : null;
        BigDecimal ma7 = maReady ? monitor.ma.ma7 : null;
        if (!monitor.marketOnly && diagnosticNow >= monitor.nextMaDiagnosticLogAt) {
            monitor.nextMaDiagnosticLogAt = diagnosticNow + 30_000L;
            Instant currentMinuteOpen = exchangeNow.truncatedTo(ChronoUnit.MINUTES);
            Instant expectedLastClosedKlineOpenTime = currentMinuteOpen.minusSeconds(60L);
            log.info("一分钟MA诊断 source=MONITOR mode={} strategyId={} credentialId={} symbol={} slopeInterval={} "
                    + "maReady={} maBlockReason={} historyReady={} streamReady={} ma5={} ma7={} maTrend={} "
                    + "lastClosedKlineOpenTime={} expectedLastClosedKlineOpenTime={} maEventTime={} maReceivedAt={} maFreshForMillis={}",
                monitor.runMode, monitor.strategyId, monitor.credentialId, monitor.symbol, monitor.interval,
                maReady, maBlockReason, monitor.ma.historyReady, monitor.ma.streamReady,
                monitor.ma.ma5, monitor.ma.ma7, OneMinuteMovingAverage.trend(monitor.ma.ma5, monitor.ma.ma7),
                monitor.ma.market.lastClosedKlineOpenTime, expectedLastClosedKlineOpenTime,
                monitor.ma.eventTime, monitor.ma.receivedAt, maFreshForMillis);
        }
        MonitorKey monitorKey = new MonitorKey(monitor.strategyId, monitor.credentialId, monitor.symbol, monitor.interval);
        telemetryHub.publish(new StrategySlopeTelemetry(
            monitor.strategyId, null, monitor.credentialId, monitor.symbol, monitor.interval,
            slopeReady ? evaluation.currentPrice() : null,
            slopeReady ? evaluation.referenceOpenPrice() : null,
            slopeReady ? evaluation.slopePercent() : null,
            slopeReady ? evaluation.degrees() : null,
            monitor.marketOnly || evaluation == null ? null : evaluation.entryThreshold(),
            !monitor.marketOnly && slopeReady && evaluation.entryApproved(),
            input == null ? null : input.context().eventTime(),
            input == null ? null : input.receivedAt(),
            sequences.computeIfAbsent(monitorKey, ignored -> new AtomicLong()).incrementAndGet(),
            slopeReady,
            ma5,
            ma7,
            maReady ? OneMinuteMovingAverage.trend(ma5, ma7) : null,
            maReady,
            maBlockReason,
            monitor.ma.market.lastClosedKlineOpenTime,
            monitor.ma.eventTime,
            monitor.ma.receivedAt,
            slopeFreshForMillis,
            maFreshForMillis,
            now,
            displayReady ? displayEvaluation.currentPrice() : null,
            displayReady ? displayEvaluation.referenceOpenPrice() : null,
            displayReady ? displayEvaluation.slopePercent() : null,
            displayReady ? displayEvaluation.degrees() : null,
            displayInput == null ? null : displayInput.context().eventTime(),
            displayInput == null ? null : displayInput.receivedAt(),
            displayFreshForMillis,
            displayInput == null ? null : displayInput.source(),
            "MONITOR",
            slopeBlockReason
        ));
    }

    private String maBlockReason(MaState ma, Instant now, Instant exchangeNow, long maxAgeMillis) {
        if (!ma.historyReady) {
            return "HISTORY_NOT_READY";
        }
        if (!ma.streamReady || ma.eventTime == null || ma.receivedAt == null) {
            return "STREAM_NOT_READY";
        }
        if (ma.ma5 == null || ma.ma7 == null) {
            return "INSUFFICIENT_CLOSED_KLINES";
        }
        if (!MarketEventFreshness.isFresh(ma.eventTime, ma.receivedAt, now, exchangeNow, maxAgeMillis)) {
            return "STALE_EVENT";
        }
        Instant lastClosedKlineOpenTime = ma.market.lastClosedKlineOpenTime;
        if (lastClosedKlineOpenTime == null) {
            return "LATEST_CLOSED_KLINE_MISSING";
        }
        Instant currentMinuteOpen = exchangeNow.truncatedTo(ChronoUnit.MINUTES);
        Instant expectedLastClosedKlineOpenTime = currentMinuteOpen.minusSeconds(60L);
        if (!lastClosedKlineOpenTime.equals(expectedLastClosedKlineOpenTime)) {
            Instant currentMinuteCloseTime = currentMinuteOpen.plusSeconds(60L).minusMillis(1L);
            boolean justClosedCurrentMinute = lastClosedKlineOpenTime.equals(currentMinuteOpen)
                && !exchangeNow.isBefore(currentMinuteCloseTime);
            if (!justClosedCurrentMinute) {
                return "LATEST_CLOSED_KLINE_STALE";
            }
        }
        return null;
    }

    private static long remainingFreshnessMillis(Instant eventTime, Instant receivedAt, Instant localNow,
                                                   Instant exchangeNow, long maxAgeMillis) {
        if (!MarketEventFreshness.isFresh(eventTime, receivedAt, localNow, exchangeNow, maxAgeMillis)) {
            return 0L;
        }
        long eventAgeMillis = java.time.Duration.between(eventTime, exchangeNow).toMillis();
        long receivedAgeMillis = java.time.Duration.between(receivedAt, localNow).toMillis();
        return Math.max(0L, Math.min(maxAgeMillis - eventAgeMillis, maxAgeMillis - receivedAgeMillis));
    }

    private final class Monitor {
        private final Long strategyId;
        private final Long credentialId;
        private final String runMode;
        private final String symbol;
        private final String interval;
        private final int leverage;
        private final Map<String, Object> params;
        private final boolean marketOnly;
        private final MarketState market = new MarketState();
        private final MaState ma = new MaState();
        private final List<AutoCloseable> subscriptions = new ArrayList<>();
        private volatile boolean closed;
        private BigDecimal latestTradePrice;
        private Instant latestTradeEventAt;
        private SlopeInput latestSlopeInput;
        private SlopeInput latestDisplaySlopeInput;
        private volatile String slopeBlockReason = "WAITING_FOR_MARKET";
        private volatile long nextErrorLogAt;
        private long nextSlopeCompareLogAt;
        private long nextMaDiagnosticLogAt;

        private Monitor(Long strategyId, Long credentialId, String runMode, String symbol,
                        String interval, int leverage, Map<String, Object> params, boolean marketOnly) {
            this.strategyId = strategyId;
            this.credentialId = credentialId;
            this.runMode = runMode;
            this.symbol = symbol;
            this.interval = interval;
            this.leverage = leverage;
            this.marketOnly = marketOnly;
            this.params = marketOnly ? Map.of() : params;
        }

        private synchronized void onMarketEvent(ExchangeGateway.MarketEvent event) {
            if (closed || event == null) {
                return;
            }
            if (!marketOnly && "1m".equalsIgnoreCase(interval)) {
                onMaMarketEvent(event, false);
            }
            if (event.kline() != null) {
                market.updateKline(event.kline());
                market.lastKlineEventAt = event.eventTime();
                market.lastKlineReceivedAt = event.receivedAt();
            }
            if ("TRADE".equalsIgnoreCase(event.type()) && event.price() != null && event.price().signum() > 0) {
                latestTradePrice = event.price();
                latestTradeEventAt = event.eventTime();
            }
            if ("CONNECTING".equals(event.type()) || "DISCONNECTED".equals(event.type()) || "ERROR".equals(event.type())) {
                latestTradePrice = null;
                latestTradeEventAt = null;
                latestSlopeInput = null;
                latestDisplaySlopeInput = null;
                slopeBlockReason = "CONNECTING".equals(event.type()) ? "STREAM_CONNECTING"
                    : "DISCONNECTED".equals(event.type()) ? "STREAM_DISCONNECTED" : "STREAM_ERROR";
                publish(Monitor.this);
                return;
            }
            if ("KLINE_READY".equals(event.type()) || "CONNECTED".equals(event.type())) {
                if (latestSlopeInput == null) {
                    slopeBlockReason = "WAITING_FOR_MARKET";
                }
                publish(Monitor.this);
                return;
            }
            boolean markEvent = "MARK".equalsIgnoreCase(event.type());
            if (event.stale()) {
                slopeBlockReason = "STALE_EVENT";
                publish(Monitor.this);
                return;
            }
            if (event.replay() || (!markEvent && !"TRADE".equalsIgnoreCase(event.type()) && !"KLINE".equalsIgnoreCase(event.type()))) {
                return;
            }
            Instant now = Instant.now();
            Instant exchangeNow = now.plusMillis(gateway.exchangeTimeOffsetMillis(runMode));
            long maxAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
            if (!MarketEventFreshness.isFresh(event.eventTime(), event.receivedAt(), now, exchangeNow, maxAgeMillis)
                || (markEvent && !MarketEventFreshness.isFresh(market.lastKlineEventAt, market.lastKlineReceivedAt,
                    now, exchangeNow, maxAgeMillis))) {
                slopeBlockReason = "STALE_EVENT";
                publish(Monitor.this);
                return;
            }
            BigDecimal price = markEvent ? event.price() : currentPrice(now, maxAgeMillis);
            if (price == null || price.signum() <= 0) {
                slopeBlockReason = "CURRENT_PRICE_MISSING";
                publish(Monitor.this);
                return;
            }
            if (market.previousKlineOpenPrice() == null || market.previousKlineOpenPrice().signum() <= 0) {
                slopeBlockReason = "REFERENCE_KLINE_MISSING";
                publish(Monitor.this);
                return;
            }
            StrategyContext context = new StrategyContext(
                symbol, null, null, price, market.referencePrice(), market.previousKlineOpenPrice(),
                market.currentKlineOpen(), market.currentKlineClosed(), event.eventTime(),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, leverage, null, null, false, 0, null
            );
            SlopeInput input = new SlopeInput(context, event.receivedAt(), markEvent ? "MARK" : "TRADE_KLINE", event.type());
            latestDisplaySlopeInput = input;
            // MA Cross has no slope entry rule: publish fresh market observations only.
            if (!markEvent || marketOnly) {
                latestSlopeInput = input;
            }
            slopeBlockReason = null;
            publish(Monitor.this);
        }

        private synchronized void onMaMarketEvent(ExchangeGateway.MarketEvent event) {
            onMaMarketEvent(event, true);
        }

        private synchronized void onMaMarketEvent(ExchangeGateway.MarketEvent event, boolean publishTelemetry) {
            if (closed || event == null || (!event.replay() && event.stale())) {
                return;
            }
            if (!event.replay() && ("KLINE".equalsIgnoreCase(event.type()) || "MARK".equalsIgnoreCase(event.type()))) {
                Instant now = Instant.now();
                Instant exchangeNow = now.plusMillis(gateway.exchangeTimeOffsetMillis(runMode));
                if (!MarketEventFreshness.isFresh(event.eventTime(), event.receivedAt(), now, exchangeNow,
                    Math.max(1, properties.getMarket().getMaxEventAgeMillis()))) {
                    return;
                }
            }
            if (event.kline() != null) {
                ma.market.updateKline(event.kline());
            }
            if ("CONNECTING".equals(event.type()) || "DISCONNECTED".equals(event.type()) || "ERROR".equals(event.type())) {
                ma.markUnready();
                if (publishTelemetry && !event.replay()) {
                    publish(Monitor.this);
                }
                return;
            }
            if ("KLINE_READY".equals(event.type())) {
                ma.historyReady = true;
                log.info("一分钟MA历史就绪事件已消费 mode={} strategyId={} credentialId={} symbol={} slopeInterval={} eventReplay={} lastClosedKlineOpenTime={} ma5={} ma7={}",
                    runMode, strategyId, credentialId, symbol, interval, event.replay(),
                    ma.market.lastClosedKlineOpenTime, ma.ma5, ma.ma7);
                if (publishTelemetry) {
                    publish(Monitor.this);
                }
                return;
            }
            if (event.kline() != null || "MARK".equalsIgnoreCase(event.type())) {
                ma.ma5 = event.maReady() ? event.ma5() : null;
                ma.ma7 = event.maReady() ? event.ma7() : null;
            }
            boolean freshMaEvent = !event.replay()
                && event.eventTime() != null && event.receivedAt() != null;
            if (freshMaEvent && ("CONNECTED".equals(event.type())
                || "KLINE".equalsIgnoreCase(event.type()) || "MARK".equalsIgnoreCase(event.type()))) {
                // 订阅时的 CONNECTED 可能没有可用 MARK 时间戳；后续第一条新鲜行情也必须完成就绪状态迁移。
                ma.streamReady = true;
            }
            if (freshMaEvent && ("KLINE".equalsIgnoreCase(event.type()) || "MARK".equalsIgnoreCase(event.type())
                || "CONNECTED".equals(event.type()))) {
                ma.eventTime = event.eventTime();
                ma.receivedAt = event.receivedAt();
            }
            if (publishTelemetry && !event.replay()
                && (event.kline() != null || "MARK".equalsIgnoreCase(event.type()) || "CONNECTED".equals(event.type()))) {
                publish(Monitor.this);
            }
        }

        private void reportFailure(RuntimeException ex) {
            long now = System.currentTimeMillis();
            if (now >= nextErrorLogAt) {
                nextErrorLogAt = now + 10_000L;
                log.warn("实时斜率只读监控事件处理失败 strategyId={} credentialId={} symbol={} interval={}",
                    strategyId, credentialId, symbol, interval, ex);
            }
            slopeBlockReason = "MONITOR_EVENT_ERROR";
            publish(this);
        }

        private BigDecimal currentPrice(Instant now, long maxAgeMillis) {
            Instant deadline = now.minusMillis(Math.max(1, maxAgeMillis));
            if (latestTradePrice != null && latestTradeEventAt != null && !latestTradeEventAt.isBefore(deadline)
                && (market.lastKlineEventAt == null || !latestTradeEventAt.isBefore(market.lastKlineEventAt))) {
                return latestTradePrice;
            }
            return market.currentKline == null ? null : market.currentKline.close();
        }

        private void close() {
            closed = true;
            for (AutoCloseable subscription : subscriptions) {
                try {
                    subscription.close();
                } catch (Exception ignored) {
                }
            }
            subscriptions.clear();
        }
    }

    private static final class MarketState {
        private ExchangeGateway.Kline currentKline;
        private BigDecimal previousClosedClose;
        private BigDecimal previousKlineOpen;
        private BigDecimal secondPreviousKlineOpen;
        private BigDecimal thirdPreviousKlineOpen;
        private Instant lastKlineEventAt;
        private Instant lastKlineReceivedAt;
        private Instant lastClosedKlineOpenTime;

        private void updateKline(ExchangeGateway.Kline kline) {
            if (kline == null || kline.openTime() == null) {
                return;
            }
            if (currentKline != null && kline.openTime().isBefore(currentKline.openTime())) {
                return;
            }
            if (kline.closed() && kline.close() != null && kline.close().signum() > 0
                && (lastClosedKlineOpenTime == null || kline.openTime().isAfter(lastClosedKlineOpenTime))) {
                lastClosedKlineOpenTime = kline.openTime();
            }
            if (currentKline != null && !currentKline.openTime().equals(kline.openTime())) {
                thirdPreviousKlineOpen = secondPreviousKlineOpen;
                secondPreviousKlineOpen = previousKlineOpen;
                previousKlineOpen = currentKline.open();
                if (currentKline.closed()) {
                    previousClosedClose = currentKline.close();
                }
            }
            currentKline = kline;
            if (kline.closed()) {
                previousClosedClose = kline.close();
            }
        }

        private BigDecimal referencePrice() {
            return previousClosedClose;
        }

        private BigDecimal previousKlineOpenPrice() {
            return switch (KlineSlopeRateStrategy.SLOPE_LOOKBACK_BARS) {
                case 2 -> secondPreviousKlineOpen;
                case 3 -> thirdPreviousKlineOpen;
                default -> previousKlineOpen;
            };
        }

        private Instant currentKlineOpen() {
            return currentKline == null ? null : currentKline.openTime();
        }

        private boolean currentKlineClosed() {
            return currentKline != null && currentKline.closed();
        }
    }

    private static final class MaState {
        private final MarketState market = new MarketState();
        private boolean historyReady;
        private boolean streamReady;
        private BigDecimal ma5;
        private BigDecimal ma7;
        private Instant eventTime;
        private Instant receivedAt;

        private void markUnready() {
            // 断线只撤销实时可用性，不销毁已计算的历史 MA；
            // 恢复期间 streamReady=false 会阻断决策，历史 K 线过期也会被周期校验拦截。
            streamReady = false;
            eventTime = null;
            receivedAt = null;
        }
    }

    private static final class Session {
        private final List<Monitor> monitors = new ArrayList<>();
        private int references;

        private void close() {
            monitors.forEach(Monitor::close);
            monitors.clear();
        }
    }

    private record Key(Long strategyId, Long credentialId, String fallbackInterval) {
    }

    private record MonitorKey(Long strategyId, Long credentialId, String symbol, String interval) {
    }

    private record SlopeInput(StrategyContext context, Instant receivedAt, String source, String eventType) {
    }
}
