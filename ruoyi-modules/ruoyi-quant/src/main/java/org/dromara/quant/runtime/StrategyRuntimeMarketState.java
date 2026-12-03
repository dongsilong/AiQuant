package org.dromara.quant.runtime;

import org.dromara.quant.exchange.ExchangeGateway;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 单个策略 Runtime 的行情缓存。仅保存已接收的行情事实，不负责策略决策。
 */
final class StrategyRuntimeMarketState {
    ExchangeGateway.Kline currentKline;
    BigDecimal previousClosedClose;
    BigDecimal previousKlineOpen;
    BigDecimal secondPreviousKlineOpen;
    BigDecimal thirdPreviousKlineOpen;
    Instant lastKlineEventAt;
    Instant lastKlineReceivedAt;
    final Deque<BigDecimal> closedKlineCloses = new ArrayDeque<>();
    Instant lastClosedKlineOpenTime;

    void clear() {
        currentKline = null;
        previousClosedClose = null;
        previousKlineOpen = null;
        secondPreviousKlineOpen = null;
        thirdPreviousKlineOpen = null;
        lastKlineEventAt = null;
        lastKlineReceivedAt = null;
        closedKlineCloses.clear();
        lastClosedKlineOpenTime = null;
    }

    void updateKline(ExchangeGateway.Kline kline) {
        if (kline == null) {
            return;
        }
        if (currentKline != null && kline.openTime().isBefore(currentKline.openTime())) {
            return;
        }
        if (kline.closed() && kline.close() != null && kline.close().signum() > 0
            && (lastClosedKlineOpenTime == null || kline.openTime().isAfter(lastClosedKlineOpenTime))) {
            closedKlineCloses.addLast(kline.close());
            while (closedKlineCloses.size() > 7) {
                closedKlineCloses.removeFirst();
            }
            lastClosedKlineOpenTime = kline.openTime();
        }
        if (currentKline != null && !currentKline.openTime().equals(kline.openTime())) {
            thirdPreviousKlineOpen = secondPreviousKlineOpen;
            secondPreviousKlineOpen = previousKlineOpen;
            previousKlineOpen = currentKline.open();
            if (currentKline.closed()) {
                previousClosedClose = currentKline.close();
            }
        }
        currentKline = kline;

        if (kline.closed()) {
            previousClosedClose = kline.close();
        }
    }

    BigDecimal referencePrice() {
        return previousClosedClose;
    }

    BigDecimal previousKlineOpenPrice() {
        return previousKlineOpen;
    }

    Instant currentKlineOpen() {
        return currentKline == null ? null : currentKline.openTime();
    }

    boolean currentKlineClosed() {
        return currentKline != null && currentKline.closed();
    }
}

/**
 * 1m MA输入状态，与 Runtime 主锁隔离；快照通过同一监视器保证一致性。
 */
final class StrategyEntryMaState {
    private final StrategyRuntimeMarketState market = new StrategyRuntimeMarketState();
    private boolean historyReady;
    private boolean streamReady;
    private BigDecimal ma5;
    private BigDecimal ma7;
    private Instant eventTime;
    private Instant receivedAt;

    synchronized void setHistoryReady(boolean value) {
        historyReady = value;
    }

    synchronized void markUnready() {
        // 断线或周期切换只撤销实时可用性；历史就绪由KLINE_READY/历史恢复维护，
        // 边界等待期间若新K线及时到达，Hub可能直接恢复连接而不再发布KLINE_READY。
        // streamReady=false及事件时间清空仍会阻断决策，且开仓前继续校验最新闭合K线时间。
        streamReady = false;
        eventTime = null;
        receivedAt = null;
    }

    synchronized void clear() {
        historyReady = false;
        streamReady = false;
        ma5 = null;
        ma7 = null;
        eventTime = null;
        receivedAt = null;
        market.clear();
    }

    synchronized EntryMaSnapshot update(ExchangeGateway.MarketEvent event) {
        if (event.kline() != null) {
            market.updateKline(event.kline());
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

    synchronized EntryMaSnapshot snapshot() {
        boolean ready = historyReady && streamReady && eventTime != null && receivedAt != null;
        return new EntryMaSnapshot(ready, historyReady, streamReady, ma5, ma7, eventTime, receivedAt,
            market.closedKlineCloses.size(), market.lastClosedKlineOpenTime);
    }
}

record EntryMaSnapshot(boolean ready, boolean historyReady, boolean streamReady, BigDecimal ma5, BigDecimal ma7,
                       Instant eventTime, Instant receivedAt, int closedKlines, Instant lastClosedKlineOpenTime) {
}
