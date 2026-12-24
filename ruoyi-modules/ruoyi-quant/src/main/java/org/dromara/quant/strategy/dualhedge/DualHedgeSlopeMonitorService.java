package org.dromara.quant.strategy.dualhedge;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.MarketEventFreshness;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetry;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetryHub;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.strategy.spi.telemetry.StrategySlopeMonitor;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** 双向斜率只读监控，复用同周期 MARKET 数据和纯评估器，不创建 Runtime 或交易命令。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DualHedgeSlopeMonitorService implements StrategySlopeMonitor {
    private final DualHedgeMarketDataSubscription marketData;
    private final StrategySlopeTelemetryHub telemetryHub;
    private final QuantStrategySymbolMapper strategySymbolMapper;
    private final QuantSymbolMapper symbolMapper;
    private final QuantProperties properties;
    private final ExchangeGateway gateway;
    private final Map<Key, Session> sessions = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong(System.currentTimeMillis() * 1_000L);

    @Override
    public boolean supports(String pluginCode) {
        return DualHedgeSlopeSignalEvaluator.CODE.equals(pluginCode);
    }

    @Override
    public AutoCloseable subscribe(QuantStrategy strategy, RuntimeCredentialSnapshot credential, String fallbackInterval) {
        if (strategy == null || credential == null || !supports(strategy.getPluginCode())) return () -> {};
        Key key = new Key(strategy.getId(), credential.credentialId());
        Session session = sessions.compute(key, (ignored, current) -> {
            if (current == null) {
                current = new Session();
                start(current, strategy, credential);
            }
            current.references++;
            return current;
        });
        AtomicBoolean released = new AtomicBoolean();
        return () -> {
            if (released.compareAndSet(false, true)) {
                sessions.computeIfPresent(key, (ignored, current) -> {
                    if (current != session) return current;
                    if (--current.references == 0) {
                        current.close();
                        return null;
                    }
                    return current;
                });
            }
        };
    }

    private void start(Session session, QuantStrategy strategy, RuntimeCredentialSnapshot credential) {
        List<QuantStrategySymbol> bindings = strategySymbolMapper.selectList(new LambdaQueryWrapper<QuantStrategySymbol>()
            .eq(QuantStrategySymbol::getStrategyId, strategy.getId()));
        if (bindings == null) return;
        for (QuantStrategySymbol binding : bindings) {
            if ("1".equals(binding.getStatus()) || binding.getSymbolId() == null) continue;
            try {
                QuantSymbol symbol = symbolMapper.selectById(binding.getSymbolId());
                if (symbol == null || !"0".equals(symbol.getStatus())) continue;
                Map<String, Object> params = new HashMap<>();
                if (strategy.getParamsJson() != null && !strategy.getParamsJson().isBlank())
                    params.putAll(QuantJsonMapper.readMap(strategy.getParamsJson()));
                if (binding.getParamsJson() != null && !binding.getParamsJson().isBlank())
                    params.putAll(QuantJsonMapper.readMap(binding.getParamsJson()));
                BigDecimal threshold = DualHedgeSlopeSignalEvaluator.entryAngleDegrees(params);
                String name = symbol.getSymbol();
                AtomicBoolean active = new AtomicBoolean(true);
                publish(strategy.getId(), credential, name, threshold, null, "MONITOR_WAITING_FOR_EVENT");
                AutoCloseable subscription = marketData.subscribeMonitorSnapshots(credential.runMode(), name, snapshot -> {
                    if (active.get()) publish(strategy.getId(), credential, name, threshold, snapshot, null);
                }, healthy -> {
                    if (active.get() && !healthy) publish(strategy.getId(), credential, name, threshold, null, "STREAM_CONNECTING_OR_RECOVERING");
                });
                session.subscriptions.add(() -> {
                    if (active.compareAndSet(true, false)) subscription.close();
                });
            } catch (Exception ex) {
                log.warn("双向策略只读斜率订阅失败 strategyId={} symbolId={}", strategy.getId(), binding.getSymbolId(), ex);
            }
        }
        log.info("双向策略只读斜率监控 strategyId={} credentialId={} monitorCount={}",
            strategy.getId(), credential.credentialId(), session.subscriptions.size());
    }

    private void publish(Long strategyId, RuntimeCredentialSnapshot credential, String symbol, BigDecimal threshold,
                         DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot, String reason) {
        Instant now = Instant.now();
        long freshness = 0;
        DualHedgeSlopeSignalEvaluator.LiveEvaluation value = null;
        if (snapshot != null) {
            Instant exchangeNow = now.plusMillis(gateway.exchangeTimeOffsetMillis(credential.runMode()));
            long maxAge = Math.max(1L, properties.getMarket().getMaxEventAgeMillis());
            reason = MarketEventFreshness.rejectionReason(snapshot.markEventTime(), snapshot.markReceivedAt(), now, exchangeNow, maxAge);
            if (reason == null) {
                freshness = Math.max(0L, Math.min(maxAge - Duration.between(snapshot.markEventTime(), exchangeNow).toMillis(),
                    maxAge - Duration.between(snapshot.markReceivedAt(), now).toMillis()));
                if (freshness > 0) value = DualHedgeSlopeSignalEvaluator.evaluateLive(snapshot,
                    Map.of("entryAngleDegrees", threshold)).orElse(null);
                if (value == null) reason = "SLOPE_NOT_READY";
            }
        }
        boolean ready = value != null;
        BigDecimal price = ready ? value.currentPrice() : null;
        BigDecimal reference = ready ? value.referenceOpenPrice() : null;
        BigDecimal slope = ready ? value.slopePercent() : null;
        BigDecimal degrees = ready ? value.angleDegrees() : null;
        Instant event = ready ? snapshot.markEventTime() : null;
        Instant received = ready ? snapshot.markReceivedAt() : null;
        telemetryHub.publish(new StrategySlopeTelemetry(strategyId, null, credential.credentialId(), symbol, "15m",
            price, reference, slope, degrees, threshold, false, event, received, sequence.incrementAndGet(), ready,
            null, null, null, false, null, null, null, null, ready ? freshness : 0L, 0L, now,
            price, reference, slope, degrees, event, received, ready ? freshness : 0L, "MARK", "MONITOR", ready ? null : reason));
    }

    @PreDestroy
    public void close() {
        sessions.values().forEach(Session::close);
        sessions.clear();
    }

    private record Key(Long strategyId, Long credentialId) {}

    private static final class Session {
        private final List<AutoCloseable> subscriptions = new ArrayList<>();
        private int references;
        private void close() {
            for (AutoCloseable subscription : subscriptions) {
                try { subscription.close(); } catch (Exception ignored) { }
            }
            subscriptions.clear();
        }
    }
}
