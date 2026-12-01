package org.dromara.quant.market;

import org.dromara.quant.exchange.ExchangeGateway;
import java.time.Instant;

/** 公共策略行情事件入口的新鲜度门禁。 */
public final class StrategyMarketEventGate {
    private StrategyMarketEventGate() {
    }

    /**
     * 返回实时策略行情事件的拒绝原因；返回 null 表示通过或该事件不参与实时决策。
     */
    public static String rejectionReason(ExchangeGateway.MarketEvent event, Instant localNow,
                                         long exchangeTimeOffsetMillis, long maxEventAgeMillis) {
        if (event == null || event.replay()) {
            return null;
        }
        String type = event.type();
        if (!("TRADE".equalsIgnoreCase(type) || "MARK".equalsIgnoreCase(type) || "KLINE".equalsIgnoreCase(type))) {
            return null;
        }
        if (event.stale()) {
            return "UPSTREAM_EVENT_STALE";
        }
        Instant exchangeNow = localNow.plusMillis(exchangeTimeOffsetMillis);
        return MarketEventFreshness.rejectionReason(event.eventTime(), event.receivedAt(), localNow, exchangeNow, maxEventAgeMillis);
    }

    /** 上游明确标记为过期的实时行情；回放数据不受该标记影响。 */
    public static boolean isStaleLiveEvent(ExchangeGateway.MarketEvent event) {
        return event != null && !event.replay() && event.stale();
    }
}
