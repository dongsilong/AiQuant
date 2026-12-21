package org.dromara.quant.runtime.market;

import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.EntryMaSnapshot;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.MarketEventFreshness;
import org.dromara.quant.strategy.StrategyMarketDataRequirement;
import org.dromara.quant.strategy.spi.StrategyMarketDataCapability;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * 评估策略附加行情数据是否满足开仓新鲜度和完整性要求。
 */
@Service
public class StrategyMarketDataReadinessService {
    private final QuantProperties properties;
    private final ExchangeGateway gateway;

    public StrategyMarketDataReadinessService(QuantProperties properties, ExchangeGateway gateway) {
        this.properties = properties;
        this.gateway = gateway;
    }

    public StrategyMarketDataRequirement marketDataRequirement(ActiveRuntime runtime) {
        StrategyMarketDataCapability capability = StrategyMarketDataCapability.resolve(runtime.plugin);
        return capability == null ? StrategyMarketDataRequirement.NONE
            : capability.marketDataRequirement(runtime.params);
    }

    public String marketEventFreshnessFailure(ActiveRuntime runtime, ExchangeGateway.MarketEvent event) {
        String type = event.type();
        if (event.replay() || !("TRADE".equalsIgnoreCase(type) || "MARK".equalsIgnoreCase(type)
            || "KLINE".equalsIgnoreCase(type))) {
            return null;
        }
        if (isStaleLiveMarketEvent(event)) {
            return "UPSTREAM_EVENT_STALE";
        }
        long offsetMillis = gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode());
        Instant localNow = Instant.now();
        Instant exchangeNow = localNow.plusMillis(offsetMillis);
        return MarketEventFreshness.rejectionReason(event.eventTime(), event.receivedAt(), localNow, exchangeNow,
            properties.getMarket().getMaxEventAgeMillis());
    }

    public static boolean isStaleLiveMarketEvent(ExchangeGateway.MarketEvent event) {
        return event != null && !event.replay() && event.stale();
    }

    public String entryMaMarketBlockReason(ActiveRuntime runtime, EntryMaSnapshot snapshot) {
        StrategyMarketDataRequirement requirement = marketDataRequirement(runtime);
        if (!requirement.supportedByCurrentMarketProvider()) {
            return "UNSUPPORTED_MARKET_DATA_REQUIREMENT";
        }
        if (!snapshot.historyReady()) {
            return "HISTORY_NOT_READY";
        }
        if (!snapshot.streamReady()) {
            return "STREAM_NOT_READY";
        }
        if (snapshot.closedKlines() < requirement.minimumClosedKlines()) {
            return "INSUFFICIENT_CLOSED_KLINES";
        }
        if ((requirement.movingAveragePeriods().contains(5) && snapshot.ma5() == null)
            || (requirement.movingAveragePeriods().contains(7) && snapshot.ma7() == null)) {
            return "REQUIRED_MOVING_AVERAGE_MISSING";
        }
        if (snapshot.eventTime() == null) {
            return "EVENT_TIME_MISSING";
        }
        if (snapshot.receivedAt() == null) {
            return "RECEIVED_AT_MISSING";
        }
        Instant now = Instant.now();
        Instant exchangeNow = now.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
        if (!MarketEventFreshness.isFresh(snapshot.eventTime(), snapshot.receivedAt(), now, exchangeNow,
            Math.max(1, properties.getMarket().getMaxEventAgeMillis()))) {
            return "STALE_EVENT";
        }
        Instant lastClosedKlineOpenTime = snapshot.lastClosedKlineOpenTime();
        if (lastClosedKlineOpenTime == null) {
            return "LATEST_CLOSED_KLINE_MISSING";
        }
        Instant currentMinuteOpen = exchangeNow.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        Instant expectedLastClosedKlineOpenTime = currentMinuteOpen.minusSeconds(60L);
        if (!lastClosedKlineOpenTime.equals(expectedLastClosedKlineOpenTime)) {
            // Binance 1m K线的 closeTime 是开盘时间后 59.999 秒；兼容刚好处于分钟结束边界的最终收盘事件。
            Instant currentMinuteCloseTime = currentMinuteOpen.plusSeconds(60L).minusMillis(1L);
            boolean justClosedCurrentMinute = lastClosedKlineOpenTime.equals(currentMinuteOpen)
                && !exchangeNow.isBefore(currentMinuteCloseTime);
            if (!justClosedCurrentMinute) {
                return "LATEST_CLOSED_KLINE_STALE";
            }
        }
        return null;
    }
}
