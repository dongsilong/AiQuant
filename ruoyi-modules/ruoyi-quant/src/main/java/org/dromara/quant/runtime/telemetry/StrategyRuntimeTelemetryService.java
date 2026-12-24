package org.dromara.quant.runtime.telemetry;

import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.EntryMaSnapshot;
import org.dromara.quant.runtime.market.StrategyMarketDataReadinessService;
import org.dromara.quant.runtime.telemetry.SlopeContextSnapshot;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetry;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetryHub;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.decision.DecisionLogEvent;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.MarketEventFreshness;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyPlugin;
import org.dromara.quant.strategy.spi.telemetry.StrategySlopeEvaluation;
import org.dromara.quant.strategy.spi.telemetry.StrategySlopeTelemetryCapability;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * 发布策略实时斜率、均线状态和市场门禁遥测。
 */
@Slf4j
@Service
public class StrategyRuntimeTelemetryService {
    private final QuantProperties properties;
    private final ExchangeGateway gateway;
    private final StrategySlopeTelemetryHub slopeTelemetryHub;
    private final StrategyMarketDataReadinessService marketDataReadinessService;

    public StrategyRuntimeTelemetryService(QuantProperties properties, ExchangeGateway gateway,
            StrategySlopeTelemetryHub slopeTelemetryHub,
            StrategyMarketDataReadinessService marketDataReadinessService) {
        this.properties = properties;
        this.gateway = gateway;
        this.slopeTelemetryHub = slopeTelemetryHub;
        this.marketDataReadinessService = marketDataReadinessService;
    }

    public boolean supports(StrategyPlugin plugin) {
        return plugin instanceof StrategySlopeTelemetryCapability;
    }

    public StrategySlopeEvaluation evaluate(StrategyPlugin plugin, StrategyContext context,
            Map<String, Object> params) {
        if (context == null || !(plugin instanceof StrategySlopeTelemetryCapability telemetry)) {
            return null;
        }
        return telemetry.evaluateSlope(context, params);
    }

    public void publishSlopeTelemetry(ActiveRuntime runtime, StrategyContext context, Instant receivedAt, String eventType) {
        if (!supports(runtime.plugin)) {
            return;
        }
        publishSlopeTelemetry(runtime, context, receivedAt, eventType, runtime.entryMa.snapshot(),
            context == null ? null : evaluate(runtime.plugin, context, runtime.params));
    }

    public void publishSlopeTelemetry(ActiveRuntime runtime, StrategyContext context, Instant receivedAt, String eventType,
                                       EntryMaSnapshot maSnapshot, StrategySlopeEvaluation evaluation) {
        if (!supports(runtime.plugin)) {
            return;
        }
        synchronized (runtime.telemetry.slopeTelemetryLock) {
            SlopeContextSnapshot current = new SlopeContextSnapshot(context, receivedAt, "TRADE_KLINE", eventType);
            runtime.telemetry.latestSlopeContext = current;
            publishSlopeTelemetry(runtime, current, maSnapshot, evaluation);
        }
    }

    public void publishSlopeTelemetry(ActiveRuntime runtime, SlopeContextSnapshot slopeContext, EntryMaSnapshot maSnapshot) {
        publishSlopeTelemetry(runtime, slopeContext, maSnapshot, slopeContext);
    }

    public void publishSlopeTelemetry(ActiveRuntime runtime, SlopeContextSnapshot slopeContext, EntryMaSnapshot maSnapshot,
                                       SlopeContextSnapshot displayContext) {
        StrategyContext context = slopeContext == null ? null : slopeContext.context();
        StrategySlopeEvaluation evaluation = context == null ? null
            : evaluate(runtime.plugin, context, runtime.params);
        publishSlopeTelemetry(runtime, slopeContext, maSnapshot, displayContext, evaluation);
    }

    public void publishSlopeTelemetry(ActiveRuntime runtime, SlopeContextSnapshot slopeContext, EntryMaSnapshot maSnapshot,
                                       StrategySlopeEvaluation evaluation) {
        publishSlopeTelemetry(runtime, slopeContext, maSnapshot, slopeContext, evaluation);
    }

    public void publishSlopeTelemetry(ActiveRuntime runtime, SlopeContextSnapshot slopeContext, EntryMaSnapshot maSnapshot,
                                       SlopeContextSnapshot displayContext, StrategySlopeEvaluation evaluation) {
        StrategyContext context = slopeContext == null ? null : slopeContext.context();
        Instant receivedAt = slopeContext == null ? null : slopeContext.receivedAt();
        if (runtime.hasPendingAction() && System.nanoTime() >= runtime.telemetry.nextPendingSlopeLogNanos) {
            runtime.telemetry.nextPendingSlopeLogNanos = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            if (evaluation == null) {
                log.warn("策略实时斜率无法计算 instanceId={} symbol={} currentPrice={} previousKlineOpenPrice={} pendingAction={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), context == null ? null : context.currentPrice(),
                    context == null ? null : context.previousKlineOpenPrice(), runtime.state.getPendingAction());
            } else {
                log.info("策略实时斜率 +++ 时间：{} 交易对：{} 上根K线开盘价：{} 当前价：{} 坡度百分：{} 度数：{}° 开仓暂停 pendingAction={} instanceId={}",
                    context.eventTime(), context.symbol(), evaluation.referenceOpenPrice(), evaluation.currentPrice(),
                    evaluation.slopePercent(), evaluation.degrees(), runtime.state.getPendingAction(), runtime.instance.getId());
            }
        }
        if (context != null && evaluation == null) {
            long logNow = System.currentTimeMillis();
            if (logNow - runtime.telemetry.nextSlopeDiagLogAt >= 30_000L) {
                runtime.telemetry.nextSlopeDiagLogAt = logNow;
                log.warn("斜率计算返回 null instanceId={} symbol={} currentPrice={} previousKlineOpen={} klineOpen={} klineClosed={}",
                    runtime.instance.getId(), context.symbol(), context.currentPrice(), context.previousKlineOpenPrice(),
                    context.klineOpenTime(), context.klineClosed());
            }
        }

        Instant now = Instant.now();
        Instant exchangeNow = now.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
        long maxEventAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
        long slopeFreshForMillis = remainingEventFreshnessMillis(
            context == null ? null : context.eventTime(), receivedAt, now, exchangeNow, maxEventAgeMillis);
        boolean slopeReady = evaluation != null && slopeFreshForMillis > 0;
        String slopeBlockReason = null;
        if (!slopeReady) {
            if (context == null) {
                slopeBlockReason = "DECISION_CONTEXT_MISSING";
            } else if (context.currentPrice() == null || context.currentPrice().signum() <= 0) {
                slopeBlockReason = "CURRENT_PRICE_MISSING";
            } else if (context.previousKlineOpenPrice() == null || context.previousKlineOpenPrice().signum() <= 0) {
                slopeBlockReason = "REFERENCE_KLINE_MISSING";
            } else if (evaluation == null) {
                slopeBlockReason = "SLOPE_INPUT_INVALID";
            } else if (context.eventTime() == null || receivedAt == null) {
                slopeBlockReason = "EVENT_TIME_MISSING";
            } else {
                slopeBlockReason = "STALE_EVENT";
            }
        }

        String maBlockReason = runtime.decision.isEntryMaEnabled()
            ? marketDataReadinessService.entryMaMarketBlockReason(runtime, maSnapshot)
            : "FILTER_DISABLED";
        boolean maReady = maBlockReason == null;
        long maFreshForMillis = maReady
            ? remainingEventFreshnessMillis(maSnapshot.eventTime(), maSnapshot.receivedAt(), now, exchangeNow, maxEventAgeMillis)
            : 0L;
        SlopeContextSnapshot effectiveDisplayContext = displayContext;
        StrategyContext display = effectiveDisplayContext == null ? null : effectiveDisplayContext.context();
        Instant displayReceivedAt = effectiveDisplayContext == null ? null : effectiveDisplayContext.receivedAt();
        StrategySlopeEvaluation displayEvaluation = display == null ? null
            : evaluate(runtime.plugin, display, runtime.params);
        long displayFreshForMillis = remainingEventFreshnessMillis(
            display == null ? null : display.eventTime(), displayReceivedAt, now, exchangeNow, maxEventAgeMillis);
        boolean displayReady = displayEvaluation != null && displayFreshForMillis > 0;
        // MARK 暂时失效时，仅回退到仍满足相同新鲜度约束的 TRADE/KLINE 决策快照。
        // 该回退只用于遥测展示，不修改 slopeContext 或任何交易决策输入。
        if (!displayReady && slopeReady) {
            effectiveDisplayContext = slopeContext;
            display = context;
            displayReceivedAt = receivedAt;
            displayEvaluation = evaluation;
            displayFreshForMillis = slopeFreshForMillis;
            displayReady = true;
        }

        long diagnosticNow = System.currentTimeMillis();
        if ((slopeContext != null || displayContext != null) && diagnosticNow >= runtime.telemetry.nextSlopeCompareLogAt) {
            runtime.telemetry.nextSlopeCompareLogAt = diagnosticNow + 30_000L;
            log.info("斜率输入对照 source=RUNTIME mode={} strategyId={} instanceId={} credentialId={} symbol={} interval={} "
                    + "decisionSource={} decisionEventType={} decisionEventTime={} decisionReceivedAt={} decisionCurrentPrice={} decisionPreviousKlineOpenPrice={} decisionKlineOpenTime={} decisionSlopePercent={} decisionDegrees={} decisionReady={} decisionFreshForMillis={} "
                    + "displaySource={} displayEventType={} displayEventTime={} displayReceivedAt={} displayCurrentPrice={} displayPreviousKlineOpenPrice={} displayKlineOpenTime={} displaySlopePercent={} displayDegrees={} displayReady={} displayFreshForMillis={}",
                runtime.credential.getRunMode(), runtime.strategy.getId(), runtime.instance.getId(), runtime.credential.getId(),
                runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(),
                slopeContext == null ? null : slopeContext.source(), slopeContext == null ? null : slopeContext.eventType(), context == null ? null : context.eventTime(), receivedAt,
                context == null ? null : context.currentPrice(), context == null ? null : context.previousKlineOpenPrice(),
                context == null ? null : context.klineOpenTime(), evaluation == null ? null : evaluation.slopePercent(),
                evaluation == null ? null : evaluation.degrees(), slopeReady, slopeFreshForMillis,
                effectiveDisplayContext == null || display == null ? null : effectiveDisplayContext.source(), effectiveDisplayContext == null ? null : effectiveDisplayContext.eventType(), display == null ? null : display.eventTime(),
                displayReceivedAt, display == null ? null : display.currentPrice(),
                display == null ? null : display.previousKlineOpenPrice(), display == null ? null : display.klineOpenTime(),
                displayEvaluation == null ? null : displayEvaluation.slopePercent(),
                displayEvaluation == null ? null : displayEvaluation.degrees(), displayReady, displayFreshForMillis);
        }

        // MA 快照不应在每个整分钟边界被人为提前过期。
        // 是否仍可用于决策由实时事件新鲜度和最近已收盘 K 线时间共同判定。

        BigDecimal ma5 = maReady ? maSnapshot.ma5() : null;
        BigDecimal ma7 = maReady ? maSnapshot.ma7() : null;
        String maTrend = maReady ? org.dromara.quant.market.OneMinuteMovingAverage.trend(ma5, ma7) : null;
        synchronized (runtime.telemetry.slopeTelemetryLock) {
            runtime.telemetry.lastSlopeUnavailableReason = null;
            slopeTelemetryHub.publish(new StrategySlopeTelemetry(
            runtime.strategy.getId(), runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
            runtime.strategySymbol.getIntervalCode(),
            slopeReady ? evaluation.currentPrice() : null,
            slopeReady ? evaluation.referenceOpenPrice() : null,
            slopeReady ? evaluation.slopePercent() : null,
            slopeReady ? evaluation.degrees() : null,
            evaluation == null ? null : evaluation.entryThreshold(),
            slopeReady && evaluation.entryApproved(),
            context == null ? null : context.eventTime(),
            receivedAt,
            runtime.telemetry.slopeTelemetrySequence.incrementAndGet(),
            slopeReady,
            ma5,
            ma7,
            maTrend,
            maReady,
            maBlockReason,
            maSnapshot.lastClosedKlineOpenTime(),
            maSnapshot.eventTime(),
            maSnapshot.receivedAt(),
            slopeFreshForMillis,
            maFreshForMillis,
            now,
            displayReady ? displayEvaluation.currentPrice() : null,
            displayReady ? displayEvaluation.referenceOpenPrice() : null,
            displayReady ? displayEvaluation.slopePercent() : null,
            displayReady ? displayEvaluation.degrees() : null,
            display == null ? null : display.eventTime(),
            displayReceivedAt,
            displayFreshForMillis,
            effectiveDisplayContext == null || display == null ? null : effectiveDisplayContext.source(),
            "RUNTIME",
            slopeBlockReason
            ));
        }
    }

    /**
     * Runtime 早退时发布仅含状态的遥测，确保实时斜率面板能显示真实门禁原因。
     * 该快照不携带价格/角度，不进入策略计算或交易流程。
     */
    public void publishSlopeUnavailable(ActiveRuntime runtime, String reason, Instant eventTime, Instant receivedAt) {
        if (runtime == null || runtime.isClosed() || !supports(runtime.plugin)) {
            return;
        }
        String unavailableReason = reason == null ? "MARKET_UNREADY" : reason;
        EntryMaSnapshot maSnapshot = runtime.entryMa.snapshot();
        Instant now = Instant.now();
        long maxEventAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
        String maBlockReason = runtime.decision.isEntryMaEnabled() ? "CLOCK_TIME_MISSING" : "FILTER_DISABLED";
        long maFreshForMillis = 0L;
        if (runtime.decision.isEntryMaEnabled()) {
            try {
                Instant exchangeNow = now.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
                maBlockReason = marketDataReadinessService.entryMaMarketBlockReason(runtime, maSnapshot);
                if (maBlockReason == null) {
                    maFreshForMillis = remainingEventFreshnessMillis(
                        maSnapshot.eventTime(), maSnapshot.receivedAt(), now, exchangeNow, maxEventAgeMillis);
                    if (maFreshForMillis <= 0) {
                        maBlockReason = "STALE_EVENT";
                    }
                }
            } catch (RuntimeException ex) {
                // 斜率诊断不得因交易所时钟不可用而中断行情消费者；交易门禁仍由原决策路径独立执行。
                maBlockReason = "CLOCK_TIME_MISSING";
                maFreshForMillis = 0L;
            }
        }
        boolean maReady = maBlockReason == null;
        BigDecimal ma5 = maReady ? maSnapshot.ma5() : null;
        BigDecimal ma7 = maReady ? maSnapshot.ma7() : null;
        synchronized (runtime.telemetry.slopeTelemetryLock) {
            if (runtime.isClosed() || Objects.equals(runtime.telemetry.lastSlopeUnavailableReason, unavailableReason)) {
                return;
            }
            runtime.telemetry.lastSlopeUnavailableReason = unavailableReason;
            slopeTelemetryHub.publish(new StrategySlopeTelemetry(
                runtime.strategy.getId(), runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                runtime.strategySymbol.getIntervalCode(),
                null, null, null, null, null, false, eventTime, receivedAt,
                runtime.telemetry.slopeTelemetrySequence.incrementAndGet(), false,
                ma5, ma7, maReady ? org.dromara.quant.market.OneMinuteMovingAverage.trend(ma5, ma7) : null,
                maReady, maReady ? null : maBlockReason,
                maSnapshot.lastClosedKlineOpenTime(), maSnapshot.eventTime(), maSnapshot.receivedAt(),
                0L, maFreshForMillis, now,
                null, null, null, null, null, null, 0L, null,
                "RUNTIME", unavailableReason
            ));
        }
    }

    static long remainingEventFreshnessMillis(Instant eventTime, Instant receivedAt, Instant localNow,
            Instant exchangeNow, long maxEventAgeMillis) {
        if (!MarketEventFreshness.isFresh(eventTime, receivedAt, localNow, exchangeNow, maxEventAgeMillis)) {
            return 0L;
        }
        long eventAgeMillis = java.time.Duration.between(eventTime, exchangeNow).toMillis();
        long receivedAgeMillis = java.time.Duration.between(receivedAt, localNow).toMillis();
        return Math.max(0L, Math.min(maxEventAgeMillis - eventAgeMillis, maxEventAgeMillis - receivedAgeMillis));
    }

    /**
     * 构造决策日志快照，只保存本次判断所需的行情与策略上下文。
     */
    public DecisionLogEvent.DecisionLogEventBuilder decisionSnapshot(ActiveRuntime runtime, StrategyContext context) {
        return decisionSnapshot(runtime, context, evaluate(runtime.plugin, context, runtime.params));
    }

    /** Reuse only the exact, already evaluated event context; no cross-event caching. */
    public DecisionLogEvent.DecisionLogEventBuilder decisionSnapshot(ActiveRuntime runtime, StrategyContext context,
            StrategySlopeEvaluation slope) {
        return DecisionLogEvent.builder().credentialId(runtime.credential.getId()).accountName(runtime.credential.getAccountName()).runMode(runtime.credential.getRunMode()).strategyId(runtime.strategy.getId()).strategyInstanceId(runtime.instance.getId()).strategyName(runtime.strategy.getStrategyName()).symbol(runtime.symbol.getSymbol()).klineTime(context.klineOpenTime()).eventTime(context.eventTime() == null ? Instant.now() : context.eventTime()).price(context.currentPrice()).angle(slope == null ? null : slope.degrees()).threshold(slope == null ? null : slope.entryThreshold());
    }
}
