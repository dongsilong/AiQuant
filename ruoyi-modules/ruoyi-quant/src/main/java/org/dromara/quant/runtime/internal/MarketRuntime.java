package org.dromara.quant.runtime.internal;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.strategy.spi.RealtimeCrossoverPolicy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * 单个策略 Runtime 维护的实时市场状态缓存。
 */
public final class MarketRuntime {
    /**
     * 当前实时 K 线快照。
     */
    ExchangeGateway.Kline currentKline;
    /**
     * 上一根已收盘 K 线收盘价。
     */
    BigDecimal previousClosedClose;
    /**
     * 斜率策略使用的上一根参考 K 线开盘价。
     */
    BigDecimal previousKlineOpen;
    /**
     * 往前第二根参考 K 线开盘价。
     */
    BigDecimal secondPreviousKlineOpen;
    /**
     * 往前第三根参考 K 线开盘价。
     */
    BigDecimal thirdPreviousKlineOpen;
    /**
     * 最近一次收到 K 线事件的时间。
     */
    Instant lastKlineEventAt;
    /** 最近 7 根已收盘 K 线的收盘价，用于确认均线窗口完整性。 */
    final Deque<BigDecimal> closedKlineCloses = new ArrayDeque<>();
    Instant lastClosedKlineOpenTime;
    BigDecimal latestTradePrice;
    Instant latestTradeEventAt;
    private ExchangeGateway.MarketEvent latestMarkEvent;
    RealtimeCrossoverPolicy.Window crossover;

    public RealtimeCrossoverPolicy.Window crossover() {
        return crossover;
    }

    /** 加载已排序的启动历史 K 线，保留最后一根收盘价作为参考。 */
    public static MarketRuntime fromHistory(List<ExchangeGateway.Kline> history) {
        return fromHistory(history, null);
    }

    public static MarketRuntime fromHistory(List<ExchangeGateway.Kline> history, RealtimeCrossoverPolicy.Window crossover) {
        MarketRuntime runtime = new MarketRuntime();
        runtime.crossover = crossover;
        ExchangeGateway.Kline previousClosed = null;
        for (ExchangeGateway.Kline kline : history) {
            runtime.updateKline(kline);
            if (kline.closed()) {
                previousClosed = kline;
            }
        }
        runtime.previousClosedClose = previousClosed == null ? null : previousClosed.close();
        return runtime;
    }

    /** 清空行情状态，等待订阅恢复后的历史回放重新预热。 */
    public void clear() {
        currentKline = null;
        previousClosedClose = null;
        previousKlineOpen = null;
        secondPreviousKlineOpen = null;
        thirdPreviousKlineOpen = null;
        lastKlineEventAt = null;
        closedKlineCloses.clear();
        lastClosedKlineOpenTime = null;
    }

    /**
     * 更新对应业务状态。
     */
    void updateKline(ExchangeGateway.Kline kline) {
        if (kline == null) {
            return;
        }
        if (currentKline != null && kline.openTime().isBefore(currentKline.openTime())) {
            return;
        }
        if (kline.closed() && kline.close() != null && kline.close().signum() > 0
            && (lastClosedKlineOpenTime == null || kline.openTime().isAfter(lastClosedKlineOpenTime))) {
            if (crossover != null) {
                crossover.close(kline.openTime(), kline.close());
            }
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

    /**
     * 返回当前策略参考价格。
     */
    public BigDecimal referencePrice() {
        return previousClosedClose;
    }

    /**
     * 返回斜率计算使用的上一根参考 K 线开盘价。
     */
    public BigDecimal previousKlineOpenPrice(int lookbackBars) {
        return switch (lookbackBars) {
            case 2 -> secondPreviousKlineOpen;
            case 3 -> thirdPreviousKlineOpen;
            default -> previousKlineOpen;
        };
    }

    /**
     * 返回当前 K 线开始时间。
     */
    public Instant currentKlineOpen() {
        return currentKline == null ? null : currentKline.openTime();
    }

    /**
     * 判断当前 K 线是否已收盘。
     */
    public boolean currentKlineClosed() {
        return currentKline != null && currentKline.closed();
    }

    public boolean inCurrentCandle(Instant time) {
        return currentKline != null && !currentKline.closed() && time != null
            && !time.isBefore(currentKline.openTime()) && !time.isAfter(currentKline.closeTime());
    }

    public void recordTrade(BigDecimal price, Instant eventTime) {
        latestTradePrice = price;
        latestTradeEventAt = eventTime;
    }

    public boolean recordMarkEvent(ExchangeGateway.MarketEvent event) {
        if (latestMarkEvent != null && event.eventTime().isBefore(latestMarkEvent.eventTime())) {
            return false;
        }
        latestMarkEvent = event;
        return true;
    }

    public void clearLivePrices() {
        if (crossover != null) {
            crossover.resetTrade();
        }
        latestTradePrice = null;
        latestTradeEventAt = null;
        latestMarkEvent = null;
    }

    public BigDecimal latestTradePrice() {
        return latestTradePrice;
    }

    public Instant latestTradeEventAt() {
        return latestTradeEventAt;
    }

    public ExchangeGateway.MarketEvent latestMarkEvent() {
        return latestMarkEvent;
    }
}
