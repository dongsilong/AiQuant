package org.dromara.quant.runtime.internal;

import org.dromara.quant.exchange.ExchangeGateway;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * MA行情状态独立于ActiveRuntime主锁，更新和读取通过同一监视器形成一致快照。
 */
public final class EntryMaState {
    final MarketRuntime market = new MarketRuntime();
    boolean historyReady;
    boolean streamReady;
    BigDecimal ma5;
    BigDecimal ma7;
    Instant eventTime;
    Instant receivedAt;

    public synchronized void setHistoryReady(boolean value) {
        historyReady = value;
    }

    public synchronized void markUnready() {
        // 断线或周期切换只撤销实时可用性；历史就绪由KLINE_READY/历史恢复维护，
        // 边界等待期间若新K线及时到达，Hub可能直接恢复连接而不再发布KLINE_READY。
        // streamReady=false及事件时间清空仍会阻断决策，且开仓前继续校验最新闭合K线时间。
        streamReady = false;
        eventTime = null;
        receivedAt = null;
    }

    public synchronized void clear() {
        historyReady = false;
        streamReady = false;
        ma5 = null;
        ma7 = null;
        eventTime = null;
        receivedAt = null;
        market.clear();
    }

    public synchronized EntryMaSnapshot update(ExchangeGateway.MarketEvent event) {
        if (event.kline() != null) {
            market.updateKline(event.kline());
        }
        // Historical closure may repair the window but must not overwrite a newer live MA snapshot.
        if (eventTime != null && (event.replay() || event.eventTime() == null || event.eventTime().isBefore(eventTime))) {
            return snapshot();
        }
        if (event.kline() != null || "MARK".equalsIgnoreCase(event.type())) {
            ma5 = event.maReady() ? event.ma5() : null;
            ma7 = event.maReady() ? event.ma7() : null;
        }
        boolean freshLiveMarketEvent = !event.replay() && event.eventTime() != null && event.receivedAt() != null
            && ("KLINE".equalsIgnoreCase(event.type()) || "MARK".equalsIgnoreCase(event.type()));
        if (freshLiveMarketEvent || (!event.replay() && "CONNECTED".equals(event.type())
            && event.eventTime() != null && event.receivedAt() != null)) {
            // CONNECTED 可能在订阅建立时缺少MARK时间戳；首条新鲜实时KLINE/MARK同样可以确认数据流已恢复。
            streamReady = true;
        }
        if (!event.replay() && ("KLINE".equalsIgnoreCase(event.type()) || "MARK".equalsIgnoreCase(event.type())
            || "CONNECTED".equals(event.type())) && event.eventTime() != null && event.receivedAt() != null) {
            eventTime = event.eventTime();
            receivedAt = event.receivedAt();
        }
        return snapshot();
    }

    public synchronized EntryMaSnapshot snapshot() {
        boolean ready = historyReady && streamReady && eventTime != null && receivedAt != null;
        return new EntryMaSnapshot(ready, historyReady, streamReady, ma5, ma7, eventTime, receivedAt, market.closedKlineCloses.size(), market.lastClosedKlineOpenTime);
    }
}

