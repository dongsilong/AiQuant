package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.strategy.StrategyRuntimeInstanceContext;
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

    public void subscribe(StrategyRuntimeInstanceContext context, String runMode, String symbol,
                          Consumer<ExchangeGateway.MarketEvent> listener, Consumer<Boolean> health) {
        Objects.requireNonNull(context, "context");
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
        try {
            context.register(subscription);
        } catch (RuntimeException ex) {
            try {
                subscription.close();
            } catch (Exception closeFailure) {
                ex.addSuppressed(closeFailure);
            }
            throw ex;
        }
    }
}
