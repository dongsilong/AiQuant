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
    private Long latestTradeSequenceId;
    private volatile ExchangeGateway.MarketEvent latestMarkEvent;
    RealtimeCrossoverPolicy.Window crossover;
    final java.util.Map<String, CrossoverExit> lastCrossoverExits = new java.util.HashMap<>();

    public record CrossoverExit(org.dromara.quant.strategy.ExitSignal signal, Instant closeTime) {}

    public CrossoverExit crossoverExitAfter(String direction, Instant openedAt) {
        CrossoverExit exit = lastCrossoverExits.get(direction);
        return openedAt != null && exit != null && exit.closeTime().isAfter(openedAt) ? exit : null;
    }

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
        boolean olderThanCurrent = currentKline != null && kline.openTime().isBefore(currentKline.openTime());
        if (olderThanCurrent && crossover == null) {
            return;
        }
        if (kline.closed() && kline.close() != null && kline.close().signum() > 0
            && (lastClosedKlineOpenTime == null || kline.openTime().isAfter(lastClosedKlineOpenTime))) {
            if (crossover != null) {
                crossover.close(kline.openTime(), kline.close());
                for (String direction : java.util.List.of("LONG", "SHORT")) {
                    crossover.closeExit(direction).ifPresent(exit ->
                        lastCrossoverExits.put(direction, new CrossoverExit(exit, kline.closeTime())));
                }
            }
            closedKlineCloses.addLast(kline.close());
            while (closedKlineCloses.size() > 7) {
                closedKlineCloses.removeFirst();
            }
            lastClosedKlineOpenTime = kline.openTime();
        }
        if (olderThanCurrent) {
            return;
        }
        if (currentKline != null && currentKline.openTime().equals(kline.openTime())
            && currentKline.closed() && !kline.closed()) {
            return; // delayed forming candle must not reopen an already closed candle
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

    public boolean recordTrade(BigDecimal price, Instant eventTime) {
        return recordTrade(price, eventTime, null);
    }

    public boolean recordTrade(BigDecimal price, Instant eventTime, Long sequenceId) {
        if (price == null || price.signum() <= 0 || eventTime == null
            || latestTradeEventAt != null && (eventTime.isBefore(latestTradeEventAt)
                || eventTime.equals(latestTradeEventAt) && sequenceId != null && latestTradeSequenceId != null
                    && sequenceId <= latestTradeSequenceId)) {
            return false;
        }
        latestTradePrice = price;
        latestTradeEventAt = eventTime;
        latestTradeSequenceId = sequenceId;
        return true;
    }

    public Instant lastClosedKlineOpenTime() {
        return lastClosedKlineOpenTime;
    }

    /** Replace only the verified MA window; public quote and current candle stay live. */
    public void replaceCrossoverHistory(MarketRuntime verified) {
        if (verified == null || verified.crossover == null) {
            throw new IllegalArgumentException("Missing verified crossover history");
        }
        crossover = verified.crossover;
        crossover.resetTrade();
        verified.lastCrossoverExits.forEach((direction, latest) ->
            lastCrossoverExits.merge(direction, latest, (a, z) -> a.closeTime().isAfter(z.closeTime()) ? a : z));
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
        latestTradeSequenceId = null;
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
