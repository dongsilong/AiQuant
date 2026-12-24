package org.dromara.quant.strategy.dualhedge;

import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.MarketEventFreshness;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgePositionExitMonitor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Independent of the entry COMPUTE lease and KLINE readiness; only generates close intents. */
@Slf4j
@Component
public final class DualHedgePositionMonitorSession {
    private final DualHedgeMarketDataSubscription marketDataSubscription;
    private final DualHedgePositionExitMonitor exitMonitor;
    private final ExchangeGateway gateway;
    private final QuantProperties properties;
    private final ScheduledExecutorService scheduler;

    public DualHedgePositionMonitorSession(DualHedgeMarketDataSubscription marketDataSubscription,
                                           DualHedgePositionExitMonitor exitMonitor,
                                           ExchangeGateway gateway, QuantProperties properties,
                                           @Qualifier("quantScheduledExecutorService") ScheduledExecutorService scheduler) {
        this.marketDataSubscription = marketDataSubscription;
        this.exitMonitor = exitMonitor;
        this.gateway = gateway;
        this.properties = properties;
        this.scheduler = scheduler;
    }

    public boolean hasOpenPositions(Long instanceId) {
        return exitMonitor.hasOpenPositions(instanceId);
    }

    public boolean start(StrategyRuntimeInstanceContext context, Long strategyId, Long credentialId,
                         String runMode, String symbol) {
        Objects.requireNonNull(context, "context");
        ProtectionFeed feed = new ProtectionFeed(context, strategyId, credentialId, runMode, symbol);
        AutoCloseable subscription = marketDataSubscription.subscribeProtectionMarks(context, runMode, symbol,
            event -> feed.accept(event, true));
        try {
            var task = scheduler.scheduleWithFixedDelay(feed::pollIfNeeded, 0, 2, TimeUnit.SECONDS);
            try {
                context.register(() -> {
                    feed.closed.set(true);
                    task.cancel(false);
                });
            } catch (RuntimeException ex) {
                task.cancel(false);
                throw ex;
            }
        } catch (RuntimeException ex) {
            feed.closed.set(true);
            try {
                subscription.close();
            } catch (Exception closeFailure) {
                ex.addSuppressed(closeFailure);
            }
            throw ex;
        }
        return true;
    }

    private final class ProtectionFeed {
        private final StrategyRuntimeInstanceContext context;
        private final Long strategyId;
        private final Long credentialId;
        private final String runMode;
        private final String symbol;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean querying = new AtomicBoolean();
        private volatile long lastWsReceiptNanos;
        private volatile long nextErrorLogAt;
        private Instant lastEventTime;

        private ProtectionFeed(StrategyRuntimeInstanceContext context, Long strategyId, Long credentialId,
                               String runMode, String symbol) {
            this.context = context;
            this.strategyId = strategyId;
            this.credentialId = credentialId;
            this.runMode = runMode;
            this.symbol = symbol;
        }

        private boolean active() {
            return !closed.get() && !context.isClosed();
        }

        private boolean wsFresh() {
            long receipt = lastWsReceiptNanos;
            return receipt != 0 && System.nanoTime() - receipt < TimeUnit.MILLISECONDS.toNanos(
                Math.max(1, properties.getMarket().getMaxEventAgeMillis()));
        }

        private synchronized void accept(ExchangeGateway.MarketEvent event, boolean websocket) {
            if (!active() || event == null || !"MARK".equals(event.type()) || !symbol.equalsIgnoreCase(event.symbol())
                || event.price() == null || event.price().signum() <= 0 || event.replay() || event.stale()) {
                return;
            }
            try {
                Instant now = Instant.now();
                long offset = gateway.exchangeTimeOffsetMillis(runMode);
                if (!MarketEventFreshness.isFresh(event.eventTime(), event.receivedAt(), now,
                    now.plusMillis(offset), properties.getMarket().getMaxEventAgeMillis())
                    || lastEventTime != null && !event.eventTime().isAfter(lastEventTime)
                    || !websocket && wsFresh()) {
                    return;
                }
                lastEventTime = event.eventTime();
                if (websocket) lastWsReceiptNanos = System.nanoTime();
                if (!active()) return;
                // No entry KLINE/angle required. Only the exit monitor receives this snapshot.
                exitMonitor.onMarketSnapshot(context.instanceId(), strategyId, credentialId, symbol,
                    new DualHedgeSlopeSignalEvaluator.MarketSnapshot(symbol, "15m", null, null,
                        event.price(), event.eventTime(), event.receivedAt(), false, false));
            } catch (RuntimeException ex) {
                warn(ex);
            }
        }

        private void pollIfNeeded() {
            if (!active() || wsFresh() || !querying.compareAndSet(false, true)) return;
            // A slow public REST read must not occupy the shared scheduler or queue more requests.
            Thread.startVirtualThread(() -> {
                try {
                    if (!active() || wsFresh() || !exitMonitor.hasOpenPositions(context.instanceId())) return;
                    long started = System.nanoTime();
                    var price = gateway.queryMarkPriceForProtection(runMode, symbol);
                    if (price == null || !symbol.equalsIgnoreCase(price.symbol())
                        || System.nanoTime() - started > TimeUnit.MILLISECONDS.toNanos(
                            Math.max(1, properties.getMarket().getMaxEventAgeMillis()))) return;
                    accept(new ExchangeGateway.MarketEvent("MARK", symbol, "15m", price.markPrice(), null,
                        price.observedAt(), null, Instant.now(), false), false);
                } catch (RuntimeException ex) {
                    warn(ex);
                } finally {
                    querying.set(false);
                }
            });
        }

        private void warn(RuntimeException ex) {
            long now = System.currentTimeMillis();
            if (now >= nextErrorLogAt) {
                nextErrorLogAt = now + 30_000L;
                log.warn("双向策略独立MARK保护暂无法核验 instanceId={} symbol={}", context.instanceId(), symbol, ex);
            }
        }
    }
}
