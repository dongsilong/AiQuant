package org.dromara.quant.market;

import org.dromara.quant.exchange.ExchangeGateway;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StrategyMarketEventGateTest {
    @Test
    void rejectsUpstreamStaleLiveMarketEvents() {
        Instant now=Instant.parse("2026-12-01T08:00:00Z");
        ExchangeGateway.MarketEvent event=new ExchangeGateway.MarketEvent("TRADE","BTCUSDT","1m",null,null,now,null,now,false).withStale(true);
        assertEquals("UPSTREAM_EVENT_STALE",StrategyMarketEventGate.rejectionReason(event,now,0,3_000));
        assertTrue(StrategyMarketEventGate.isStaleLiveEvent(event));
    }

    @Test
    void replayAndConnectionEventsBypassLiveDecisionFreshnessGate() {
        Instant old=Instant.parse("2026-12-01T07:00:00Z"), now=Instant.parse("2026-12-01T08:00:00Z");
        ExchangeGateway.MarketEvent replay=new ExchangeGateway.MarketEvent("TRADE","BTCUSDT","1m",null,null,old,null,old,true).withStale(true);
        ExchangeGateway.MarketEvent connected=new ExchangeGateway.MarketEvent("CONNECTED","BTCUSDT","1m",null,null,old,null,old,false);
        assertNull(StrategyMarketEventGate.rejectionReason(replay,now,0,3_000));
        assertNull(StrategyMarketEventGate.rejectionReason(connected,now,0,3_000));
        assertTrue(!StrategyMarketEventGate.isStaleLiveEvent(replay));
    }

    @Test
    void rejectsExchangeStaleEvents() {
        Instant now=Instant.parse("2026-12-01T08:00:00Z");
        ExchangeGateway.MarketEvent stale=new ExchangeGateway.MarketEvent("KLINE","BTCUSDT","1m",null,null,now.minusSeconds(10),null,now,false);
        assertEquals("EXCHANGE_EVENT_STALE",StrategyMarketEventGate.rejectionReason(stale,now,0,3_000));
    }
}
