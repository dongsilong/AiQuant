package org.dromara.quant.runtime;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;

/**
 * 为普通策略 Runtime 加载启动所需的主周期历史行情。
 */
@Service
@RequiredArgsConstructor
public class StrategyRuntimeMarketBootstrapService {
    private final ExchangeGateway gateway;

    StrategyRuntimeMarketState loadInitialMarket(String runMode, String symbol, String interval, int limit,
                                                  int minimumHistoryBars, boolean requirePrimaryReference) {
        List<ExchangeGateway.Kline> history = "TESTNET".equalsIgnoreCase(runMode)
            ? gateway.queryKlines(runMode, symbol, interval, limit)
            : gateway.queryKlines(symbol, interval, limit);
        if (requirePrimaryReference && (history == null || history.size() < minimumHistoryBars)) {
            throw new IllegalStateException("策略参考K线不足，等待历史预热: symbol=" + symbol + " interval=" + interval);
        }
        history = history.stream().sorted(Comparator.comparing(ExchangeGateway.Kline::openTime)).toList();
        StrategyRuntimeMarketState runtime = new StrategyRuntimeMarketState();
        ExchangeGateway.Kline previousClosed = null;
        for (ExchangeGateway.Kline kline : history) {
            runtime.updateKline(kline);
            if (kline.closed()) {
                previousClosed = kline;
            }
        }
        runtime.previousClosedClose = previousClosed == null ? null : previousClosed.close();
        if (requirePrimaryReference) {
            BigDecimal reference = runtime.previousKlineOpenPrice();
            if (reference == null || reference.signum() <= 0) {
                throw new IllegalStateException("策略参考K线价格无效，等待历史预热: symbol=" + symbol);
            }
            for (int i = history.size() - (minimumHistoryBars - 1); i < history.size(); i++) {
                if (!history.get(i - 1).closeTime().plusMillis(1).equals(history.get(i).openTime())) {
                    throw new IllegalStateException("策略参考K线不连续，等待历史补偿: symbol=" + symbol);
                }
            }
        }
        return runtime;
    }
}
