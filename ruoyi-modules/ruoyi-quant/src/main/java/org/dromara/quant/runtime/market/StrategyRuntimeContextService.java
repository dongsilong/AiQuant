package org.dromara.quant.runtime.market;

import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.EntryMaSnapshot;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionCalculations;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.strategy.*;
import org.dromara.quant.strategy.spi.StrategyMarketDataCapability;
import org.dromara.quant.strategy.spi.StrategyPositionLifecyclePolicy;
import org.dromara.quant.strategy.spi.StrategyPositionPerformancePolicy;
import org.dromara.quant.strategy.spi.StrategyProtectionPolicy;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/** 构建策略决策上下文并读取持仓周期冻结参数。 */
@RequiredArgsConstructor
@Service
public class StrategyRuntimeContextService {
    private final QuantProperties properties;
    private final ExchangeGateway gateway;

    static StrategyMarketDataCapability marketDataCapability(StrategyPlugin plugin) {
        return StrategyMarketDataCapability.resolve(plugin);
    }

    public static int referenceKlineLookbackBars(StrategyPlugin plugin, Map<String, Object> params) {
        StrategyMarketDataCapability capability = marketDataCapability(plugin);
        return capability == null ? 0 : capability.referenceKlineLookbackBars(params);
    }

    static boolean requiresEntryMarketData(StrategyPlugin plugin, Map<String, Object> params) {
        StrategyMarketDataCapability capability = marketDataCapability(plugin);
        return capability != null && capability.requiresEntryMarketData(params);
    }

    public static StrategyPositionLifecyclePolicy positionLifecyclePolicy(StrategyPlugin plugin) {
        return StrategyPositionLifecyclePolicy.resolve(plugin);
    }

    public static StrategyProtectionPolicy protectionPolicy(StrategyPlugin plugin) {
        return StrategyProtectionPolicy.resolve(plugin);
    }

    /** 将均线阻断原因与同一版本的行情快照写入决策日志。 */
    String entryMaMarketDiagnostic(ActiveRuntime runtime, EntryMaSnapshot snapshot, String blockReason) {
        Instant now = Instant.now();
        return "1分钟均线行情不可用，禁止开仓；原因=" + blockReason
            + "；historyReady=" + snapshot.historyReady()
            + "；streamReady=" + snapshot.streamReady()
            + "；maReady=" + (snapshot.ma5() != null && snapshot.ma7() != null && snapshot.closedKlines() >= 7)
            + "；ma5=" + snapshot.ma5()
            + "；ma7=" + snapshot.ma7()
            + "；streamEventReady=" + snapshot.ready()
            + "；closedKlines=" + snapshot.closedKlines() + "/7"
            + "；lastClosedKlineOpenTime=" + snapshot.lastClosedKlineOpenTime()
            + "；eventTime=" + snapshot.eventTime()
            + "；receivedAt=" + snapshot.receivedAt()
            + "；eventAgeMillis=" + (snapshot.eventTime() == null ? null : java.time.Duration.between(snapshot.eventTime(), now.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()))).toMillis())
            + "；receivedAgeMillis=" + (snapshot.receivedAt() == null ? null : java.time.Duration.between(snapshot.receivedAt(), now).toMillis())
            + "；maxEventAgeMillis=" + Math.max(1, properties.getMarket().getMaxEventAgeMillis());
    }

    /**
     * 构建不暴露基础设施依赖的 StrategyContext 快照。
     */
    public StrategyContext buildContext(ActiveRuntime runtime, BigDecimal price, ExchangeGateway.MarketEvent event) {
        return buildContext(runtime, price, event, freshMarkPrice(runtime));
    }

    public StrategyContext buildContext(ActiveRuntime runtime, BigDecimal price, ExchangeGateway.MarketEvent event, BigDecimal mark) {
        return buildContext(runtime, price, event, mark, null);
    }

    public StrategyContext buildPositionContext(ActiveRuntime runtime, BigDecimal price, ExchangeGateway.MarketEvent event,
                                                Map<String, Object> frozen) {
        return buildContext(runtime, price, event, freshMarkPrice(runtime), frozen);
    }

    private StrategyContext buildContext(ActiveRuntime runtime, BigDecimal price, ExchangeGateway.MarketEvent event,
                                         BigDecimal mark, Map<String, Object> params) {
        QuantPosition position = runtime.position;
        int leverage = runtime.state != null && runtime.state.getFrozenLeverage() != null ? runtime.state.getFrozenLeverage() : runtime.strategySymbol.getLeverage() == null ?
         runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        int highestStep = runtime.state == null || runtime.state.getHighestStep() == null ? 0 : runtime.state.getHighestStep();
        if (position != null && runtime.state != null && runtime.state.getMaximumReturnRate() != null) {
            var frozen = params == null ? frozenParams(runtime) : params;
            if (usesMarkPricePeak(runtime, frozen)) {
                highestStep = Math.max(highestStep, protectionPolicy(runtime.plugin).stepFromMarkPeak(runtime.state.getMaximumReturnRate(), frozen));
            }
        }
        return new StrategyContext(runtime.symbol.getSymbol(), position == null ? null : position.getPositionSide(), position == null ? null :
 runtime.state != null && runtime.state.getEntryPrice() != null ? runtime.state.getEntryPrice() : position.getEntryPrice(), price, runtime.market.referencePrice(),
runtime.market.previousKlineOpenPrice(referenceKlineLookbackBars(runtime.plugin, runtime.params)), runtime.market.currentKlineOpen(), runtime.market.currentKlineClosed(), event.eventTime() == null ? Instant.now() :
           event.eventTime(), position == null ? BigDecimal.ZERO : position.getQuantity(), runtime.state == null || runtime.state.getInitialPositionQty() == null ?
            (position == null ? BigDecimal.ZERO : position.getQuantity()) : runtime.state.getInitialPositionQty(), position == null ? BigDecimal.ZERO : position.getMargin(),
             leverage, runtime.state == null ? null : runtime.state.getHighestPriceSinceEntry(), runtime.state == null ? null : runtime.state.getLowestPriceSinceEntry(),
            runtime.state != null && Boolean.TRUE.equals(runtime.state.getFirstTakeProfitTriggered()), highestStep, mark);
    }

    public boolean usesMarkPricePeak(ActiveRuntime runtime) {
        return usesMarkPricePeak(runtime, null);
    }

    public boolean usesMarkPricePeak(ActiveRuntime runtime, Map<String, Object> frozen) {
        return runtime.market.crossover() != null || StrategyPositionPerformancePolicy.resolve(runtime.plugin)
            .usesMarkPricePeak(frozen == null ? frozenParams(runtime) : frozen);
    }

    public boolean isPositionPriceAfterEntry(ActiveRuntime runtime, Instant observedAt) {
        if (runtime.state == null || runtime.position == null || runtime.state.getOpenedAt() == null) {
            return true; // Legacy state is still governed by existing ownership/protection checks.
        }
        return observedAt != null && !observedAt.isBefore(runtime.state.getOpenedAt().atZone(java.time.ZoneId.of("Asia/Shanghai")).toInstant());
    }

    private BigDecimal freshMarkPrice(ActiveRuntime runtime) {
        var event = runtime.market.latestMarkEvent();
        if (event == null || !isPositionPriceAfterEntry(runtime, event.eventTime())) {
            return null;
        }
        Instant now = Instant.now();
        return org.dromara.quant.market.MarketEventFreshness.isFresh(event.eventTime(), event.receivedAt(), now,
            now.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode())),
            properties.getMarket().getMaxEventAgeMillis()) ? event.price() : null;
    }

    /**
     * 读取开仓时冻结的策略参数。
     */
    public Map<String, Object> frozenParams(ActiveRuntime runtime) {
        if (runtime.state == null || runtime.state.getStrategyParamsSnapshot() == null || runtime.state.getStrategyParamsSnapshot().isBlank()) {
            return positionLifecyclePolicy(runtime.plugin).legacyPositionParams(runtime.params);
        }
        Map<String, Object> frozen = parseParams(runtime.state.getStrategyParamsSnapshot());
        positionLifecyclePolicy(runtime.plugin).protectionPolicyVersion(frozen);
        return frozen;
    }

    public StrategyContext recoveryContext(ActiveRuntime runtime) {
        BigDecimal mark = freshMarkPrice(runtime);
        BigDecimal current = runtime.currentPrice(properties.getMarket().getMaxEventAgeMillis());
        if (current == null || current.signum() <= 0) {
            current = mark != null ? mark : runtime.position == null ? null : runtime.position.getMarkPrice();
        }
        return current == null || current.signum() <= 0 ? null : buildContext(runtime, current,
            new ExchangeGateway.MarketEvent("RECOVERY", runtime.symbol.getSymbol(),
                runtime.strategySymbol.getIntervalCode(), current, null, Instant.now()), mark);
    }

    /**
     * 解析当前持仓应使用的固定硬止损比例。
     */
    public BigDecimal resolveHardStopRatio(ActiveRuntime runtime) {
        BigDecimal frozenRatio = null;
        BigDecimal snapshotRatio = null;
        if (runtime.position != null && runtime.state != null) {
            frozenRatio = runtime.state.getFrozenStopLossRatio();
            if (frozenRatio == null || frozenRatio.signum() <= 0) {
                snapshotRatio = positionLifecyclePolicy(runtime.plugin).frozenStopLossRatio(frozenParams(runtime));
            }
        }
        return StrategyRuntimeProtectionCalculations.resolveHardStopRatio(frozenRatio, snapshotRatio,
            runtime.strategy.getDefaultStopLossRatio(), runtime.strategy.getStopLossRatio(),
            runtime.strategySymbol.getHardStopMarginLossRatio(), runtime.strategy.getHardStopMarginLossRatio());
    }

    /**
     * 解析对应业务数据。
     */
    public Map<String, Object> parseParams(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return QuantJsonMapper.readMap(json);
        } catch (Exception ex) {
            throw new IllegalArgumentException("策略参数 JSON 无效", ex);
        }
    }

    /**
     * 序列化并保存策略参数 JSON。
     */
    public static String writeParams(Map<String, Object> params) {
        try {
            return QuantJsonMapper.writeMap(params);
        } catch (Exception ex) {
            throw new IllegalArgumentException("策略参数快照序列化失败", ex);
        }
    }
    public boolean hasFrozenProtectionFacts(ActiveRuntime runtime) {
        return !positionLifecyclePolicy(runtime.plugin).requiresFrozenProtectionFacts() || runtime.state != null && runtime.state.getPositionCycleKey() != null && runtime.state.getFrozenLeverage() != null && runtime.state.getEntryPrice() != null && runtime.state.getFirstTakeProfitTargetQty() != null;
    }
}
