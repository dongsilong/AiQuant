package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.MarketStreamHub;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 双向斜率策略共享 15m 实时行情订阅入口。
 *
 * <p>LONG/SHORT 两腿由同一个事件回调驱动，订阅句柄归属单个实例上下文。</p>
 */
@Component
public final class DualHedgeMarketDataSubscription {
    private static final String INTERVAL = "15m";

    private final MarketStreamHub marketStreamHub;

    public DualHedgeMarketDataSubscription(MarketStreamHub marketStreamHub) {
        this.marketStreamHub = marketStreamHub;
    }

    /**
     * 将共享流中的KLINE与MARK事件组合成同周期快照。
     * 新K线到达时丢弃旧MARK，避免跨周期拼接；MARK到达后只发布当前K线对应的快照。
     */
    public AutoCloseable subscribeSnapshots(StrategyRuntimeInstanceContext context, String runMode, String symbol,
                                              Consumer<DualHedgeSlopeSignalEvaluator.MarketSnapshot> listener,
                                              Consumer<Boolean> health) {
        Objects.requireNonNull(context, "context");
        return register(context, subscribeMonitorSnapshots(runMode, symbol, listener, health));
    }

    /** Public market data only; no Runtime context, lease or trading permission. */
    public AutoCloseable subscribeMonitorSnapshots(String runMode, String symbol,
                                              Consumer<DualHedgeSlopeSignalEvaluator.MarketSnapshot> listener,
                                              Consumer<Boolean> health) {
        Objects.requireNonNull(listener, "listener");
        final class SnapshotState {
            private ExchangeGateway.Kline kline;
            private ExchangeGateway.MarketEvent mark;

            synchronized void invalidate() {
                mark = null;
            }

            synchronized void accept(ExchangeGateway.MarketEvent event) {
                if (event == null || !symbol.trim().equalsIgnoreCase(event.symbol())
                    || !INTERVAL.equalsIgnoreCase(event.interval())) {
                    return;
                }
                if ("KLINE".equals(event.type()) && event.kline() != null) {
                    ExchangeGateway.Kline next = event.kline();
                    if (kline == null || next.openTime().isAfter(kline.openTime())) {
                        kline = next;
                        mark = null;
                    } else if (kline.openTime().equals(next.openTime())) {
                        kline = next;
                    } else {
                        return;
                    }
                } else if ("MARK".equals(event.type()) && event.price() != null
                    && event.price().signum() > 0 && event.eventTime() != null && event.receivedAt() != null) {
                    if (mark != null && !event.eventTime().isAfter(mark.eventTime())) {
                        return;
                    }
                    mark = event;
                } else {
                    return;
                }
                if (kline == null || mark == null || mark.eventTime().isBefore(kline.openTime())
                    || !mark.eventTime().isBefore(kline.openTime().plusSeconds(15 * 60L))) {
                    return;
                }
                listener.accept(new DualHedgeSlopeSignalEvaluator.MarketSnapshot(
                    symbol.trim().toUpperCase(Locale.ROOT), INTERVAL, kline.openTime(), kline.open(),
                    mark.price(), mark.eventTime(), mark.receivedAt(), false, false));
            }
        }
        SnapshotState state = new SnapshotState();
        return subscribeMarket(runMode, symbol, state::accept, healthy -> {
            if (!healthy) {
                state.invalidate();
            }
            health.accept(healthy);
        });
    }

    /** Only the protection monitor uses this independent MARK feed; entry still uses subscribeSnapshots. */
    public AutoCloseable subscribeProtectionMarks(StrategyRuntimeInstanceContext context, String runMode, String symbol,
                                                  Consumer<ExchangeGateway.MarketEvent> listener) {
        Objects.requireNonNull(context, "context");
        if (runMode == null || !("TESTNET".equalsIgnoreCase(runMode) || "LIVE".equalsIgnoreCase(runMode))
            || symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("双向策略保护行情缺少有效交易环境或交易对");
        }
        AutoCloseable subscription = marketStreamHub.subscribeProtectionMarks(
            runMode.toUpperCase(Locale.ROOT), symbol.trim().toUpperCase(Locale.ROOT), INTERVAL, listener);
        try {
            return context.register(subscription);
        } catch (RuntimeException ex) {
            try {
                subscription.close();
            } catch (Exception closeFailure) {
                ex.addSuppressed(closeFailure);
            }
            throw ex;
        }
    }

    public AutoCloseable subscribe(StrategyRuntimeInstanceContext context, String runMode, String symbol,
                                   Consumer<ExchangeGateway.MarketEvent> listener, Consumer<Boolean> health) {
        Objects.requireNonNull(context, "context");
        return register(context, subscribeMarket(runMode, symbol, listener, health));
    }

    private AutoCloseable subscribeMarket(String runMode, String symbol,
                                   Consumer<ExchangeGateway.MarketEvent> listener, Consumer<Boolean> health) {
        if (runMode == null || runMode.isBlank() || symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("双向策略行情订阅缺少运行环境或交易对");
        }
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(health, "health");

        String normalizedMode = switch (runMode.trim().toUpperCase(Locale.ROOT)) {
            case "TESTNET" -> "TESTNET";
            case "LIVE", "PAPER" -> "LIVE";
            default -> throw new IllegalArgumentException("双向策略行情订阅运行环境不受支持: " + runMode);
        };
        String normalizedSymbol = symbol.trim().toUpperCase(Locale.ROOT);
        AtomicBoolean streamHealthy = new AtomicBoolean();
        AutoCloseable subscription = marketStreamHub.subscribe(
            normalizedMode, normalizedSymbol, INTERVAL,
            event -> {
                if (streamHealthy.get() && event != null && !event.replay() && !event.stale()) {
                    listener.accept(event);
                }
            },
            healthy -> {
                streamHealthy.set(healthy);
                health.accept(healthy);
            });
        AtomicBoolean closed = new AtomicBoolean();
        return () -> {
            if (closed.compareAndSet(false, true)) {
                subscription.close();
            }
        };
    }

    private AutoCloseable register(StrategyRuntimeInstanceContext context, AutoCloseable managedSubscription) {
        try {
            context.register(managedSubscription);
            return managedSubscription;
        } catch (RuntimeException ex) {
            try {
                managedSubscription.close();
            } catch (Exception closeFailure) {
                ex.addSuppressed(closeFailure);
            }
            throw ex;
        }
    }
}
