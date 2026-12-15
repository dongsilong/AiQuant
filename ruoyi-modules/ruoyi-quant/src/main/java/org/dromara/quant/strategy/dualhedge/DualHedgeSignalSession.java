package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.runtime.StrategySlopeTelemetry;
import org.dromara.quant.runtime.StrategySlopeTelemetryHub;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 双向策略实例级实时信号会话。
 *
 * <p>会话只负责消费共享行情快照并计算双腿信号，不创建轮次、不派发订单，也不授予交易权限。</p>
 */
@Slf4j
@Component
public final class DualHedgeSignalSession {
    private static final long TELEMETRY_FRESHNESS_MILLIS = 5_000L;

    private final DualHedgeMarketDataSubscription marketDataSubscription;
    private final StrategySlopeTelemetryHub telemetryHub;
    private final Set<StrategyRuntimeInstanceContext> activeContexts =
        Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<StrategyRuntimeInstanceContext, SessionHandle> sessions = new IdentityHashMap<>();

    public DualHedgeSignalSession(DualHedgeMarketDataSubscription marketDataSubscription,
                                  StrategySlopeTelemetryHub telemetryHub) {
        this.marketDataSubscription = marketDataSubscription;
        this.telemetryHub = telemetryHub;
    }

    /**
     * 启动一个绑定实例上下文的实时信号会话。调用前必须先向 context 注册有效 COMPUTE 租约。
     */
    public void start(DualHedgeStrategyPlugin plugin, StrategyRuntimeInstanceContext context,
                      Long strategyId, String runMode, String symbol, Map<String, Object> params,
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

        synchronized (sessions) {
            if (!activeContexts.add(context)) {
                throw new IllegalStateException("双向策略信号会话已启动，拒绝重复订阅 instanceId="
                    + context.instanceId());
            }
        }

        AtomicBoolean active = new AtomicBoolean(true);
        AtomicLong telemetrySequence = new AtomicLong(System.currentTimeMillis() * 1_000L);
        String normalizedSymbol = symbol.trim().toUpperCase(java.util.Locale.ROOT);
        telemetryHub.registerRuntime(strategyId, context.credentialId(), normalizedSymbol, "15m", context.instanceId());
        AutoCloseable subscription;
        try {
            subscription = marketDataSubscription.subscribeSnapshots(context, runMode, normalizedSymbol, snapshot -> {
                if (!active.get() || !context.canOpenEntries()) {
                    return;
                }
                plugin.evaluateDualEntry(snapshot, params).ifPresent(evaluation -> {
                    if (!active.get()) {
                        return;
                    }
                    Instant publishedAt = Instant.now();
                    telemetryHub.publish(new StrategySlopeTelemetry(
                        strategyId, context.instanceId(), context.credentialId(), snapshot.symbol(), snapshot.interval(),
                        evaluation.currentPrice(), evaluation.referenceOpenPrice(), evaluation.slopePercent(),
                        evaluation.angleDegrees(), evaluation.entryThresholdDegrees(), evaluation.entryApproved(),
                        snapshot.markEventTime(), snapshot.markReceivedAt(), telemetrySequence.incrementAndGet(), true,
                        null, null, null, false, null, null, null, null,
                        TELEMETRY_FRESHNESS_MILLIS, 0L, publishedAt));
                    if (!context.canOpenEntries()) {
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
                if (active.get()) {
                    health.accept(healthy);
                }
            });
            SessionHandle handle = new SessionHandle(active, subscription, strategyId, normalizedSymbol);
            synchronized (sessions) {
                sessions.put(context, handle);
            }
            context.register((AutoCloseable) () -> stop(context));
        } catch (RuntimeException ex) {
            telemetryHub.unregisterRuntime(strategyId, context.credentialId(), normalizedSymbol, "15m", context.instanceId());
            stop(context);
            throw ex;
        }
    }

    /**
     * 只停止该实例的新信号订阅，不释放 COMPUTE 租约及持仓管理上下文。
     * 实例上下文最终关闭时会再次调用该方法；底层订阅句柄保证幂等关闭。
     */
    public void stop(StrategyRuntimeInstanceContext context) {
        if (context == null) {
            return;
        }
        SessionHandle handle;
        synchronized (sessions) {
            handle = sessions.remove(context);
            activeContexts.remove(context);
        }
        if (handle == null || !handle.active().compareAndSet(true, false)) {
            return;
        }
        try {
            handle.subscription().close();
        } catch (Exception ex) {
            throw new IllegalStateException("关闭双向策略行情订阅失败 instanceId=" + context.instanceId(), ex);
        } finally {
            telemetryHub.unregisterRuntime(handle.strategyId(), context.credentialId(),
                handle.symbol(), "15m", context.instanceId());
        }
    }

    public record EvaluatedSnapshot(DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot,
                                    DualHedgeSlopeSignalEvaluator.LiveEvaluation evaluation) {
    }

    private record SessionHandle(AtomicBoolean active, AutoCloseable subscription,
                                 Long strategyId, String symbol) {
    }
}
