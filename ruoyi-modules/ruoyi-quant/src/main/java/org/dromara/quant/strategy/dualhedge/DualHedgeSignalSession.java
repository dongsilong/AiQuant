package org.dromara.quant.strategy.dualhedge;

import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.strategy.StrategyRuntimeInstanceContext;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 双向策略实例级实时信号会话。
 *
 * <p>会话只负责消费共享行情快照并计算双腿信号，不创建轮次、不派发订单，也不授予交易权限。</p>
 */
@Slf4j
@Component
public final class DualHedgeSignalSession {
    private final DualHedgeMarketDataSubscription marketDataSubscription;

    public DualHedgeSignalSession(DualHedgeMarketDataSubscription marketDataSubscription) {
        this.marketDataSubscription = marketDataSubscription;
    }

    /**
     * 启动一个绑定实例上下文的实时信号会话。调用前必须先向 context 注册有效 COMPUTE 租约。
     */
    public void start(DualHedgeStrategyPlugin plugin, StrategyRuntimeInstanceContext context,
                      String runMode, String symbol, Map<String, Object> params,
                      Consumer<EvaluatedSnapshot> listener, Consumer<Boolean> health) {
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(health, "health");
        context.requireCurrentEntryLease();
        if (!context.canOpenEntries()) {
            throw new IllegalStateException("双向策略 COMPUTE 租约无效，不能启动信号会话 instanceId="
                + context.instanceId());
        }

        AtomicBoolean streamHealthy = new AtomicBoolean();
        marketDataSubscription.subscribeSnapshots(context, runMode, symbol, snapshot -> {
            if (!streamHealthy.get() || !context.canOpenEntries()) {
                return;
            }
            plugin.evaluateDualEntry(snapshot, params).ifPresent(evaluation -> {
                if (!streamHealthy.get() || !context.canOpenEntries()) {
                    return;
                }
                try {
                    listener.accept(new EvaluatedSnapshot(snapshot, evaluation));
                } catch (RuntimeException ex) {
                    log.error("双向策略信号回调执行失败，已隔离本次快照 instanceId={} symbol={}",
                        context.instanceId(), snapshot.symbol(), ex);
                }
            });
        }, healthy -> {
            streamHealthy.set(healthy);
            health.accept(healthy);
        });
    }

    public record EvaluatedSnapshot(DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot,
                                    DualHedgeSlopeSignalEvaluator.LiveEvaluation evaluation) {
    }
}
