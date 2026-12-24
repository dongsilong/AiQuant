package org.dromara.quant.runtime.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.ExchangeHistoryCollector;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 查询并严格匹配待确认执行对应的交易所订单事实。
 * 不负责解释订单状态，也不修改运行时恢复状态。
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyPendingOrderFactsReader {
    private final ExchangeGateway gateway;

    public ExchangeGateway.OrderSnapshot findInOpenOrders(ExchangeGateway.Credential credential, String symbol,
                                                            Long orderId, String clientOrderId) {
        if (orderId == null && (clientOrderId == null || clientOrderId.isBlank())) {
            return null;
        }
        List<ExchangeGateway.OrderSnapshot> openOrders = gateway.queryOrders(credential, symbol);
        if (openOrders == null || openOrders.isEmpty()) {
            return null;
        }
        List<ExchangeGateway.OrderSnapshot> matches = openOrders.stream()
            .filter(Objects::nonNull)
            .filter(candidate -> candidate.symbol() != null && candidate.symbol().equalsIgnoreCase(symbol))
            .filter(candidate -> candidate.orderId() != null)
            .filter(candidate -> orderId == null || orderId.equals(candidate.orderId()))
            .filter(candidate -> clientOrderId == null || clientOrderId.isBlank()
                || clientOrderId.equals(candidate.clientOrderId()))
            .toList();
        if (matches.size() != 1) {
            if (!matches.isEmpty()) {
                log.warn("待确认订单备用发现结果不唯一，继续保持 UNKNOWN symbol={} orderId={} clientOrderId={} matches={}",
                    symbol, orderId, clientOrderId, matches.size());
            }
            return null;
        }
        ExchangeGateway.OrderSnapshot matched = matches.get(0);
        log.info("待确认订单通过活动订单列表精确发现 symbol={} orderId={} clientOrderId={} status={}",
            symbol, matched.orderId(), matched.clientOrderId(), matched.status());
        return matched;
    }

    public ExchangeGateway.OrderSnapshot findInHistory(ExchangeGateway.Credential credential, String symbol,
                                                         Long orderId, String clientOrderId, Long pendingOrderTime) {
        if (orderId == null && (clientOrderId == null || clientOrderId.isBlank())) {
            return null;
        }
        Instant now = Instant.now();
        Instant from = pendingOrderTime == null
            ? now.minusSeconds(24 * 3600L)
            : Instant.ofEpochMilli(pendingOrderTime).minusSeconds(60L);
        // Binance 历史订单查询窗口有上限；超出可查询范围时不能将“未找到”解释成终态。
        if (from.isBefore(now.minusSeconds(6 * 24 * 3600L))) {
            from = now.minusSeconds(6 * 24 * 3600L);
        }
        List<ExchangeGateway.OrderSnapshot> history = ExchangeHistoryCollector.collect(from, now, range ->
            gateway.queryOrderHistory(credential, symbol, range, 1000L));
        if (history == null || history.isEmpty()) {
            return null;
        }
        List<ExchangeGateway.OrderSnapshot> matches = history.stream()
            .filter(Objects::nonNull)
            .filter(candidate -> candidate.symbol() != null && candidate.symbol().equalsIgnoreCase(symbol))
            .filter(candidate -> candidate.orderId() != null)
            .filter(candidate -> orderId == null || orderId.equals(candidate.orderId()))
            .filter(candidate -> clientOrderId == null || clientOrderId.isBlank()
                || clientOrderId.equals(candidate.clientOrderId()))
            .toList();
        if (matches.size() != 1) {
            if (!matches.isEmpty()) {
                log.warn("待确认订单历史发现结果不唯一，继续保持 UNKNOWN symbol={} orderId={} clientOrderId={} matches={}",
                    symbol, orderId, clientOrderId, matches.size());
            }
            return null;
        }
        ExchangeGateway.OrderSnapshot matched = matches.get(0);
        log.info("待确认订单通过历史订单精确发现 symbol={} orderId={} clientOrderId={} status={}",
            symbol, matched.orderId(), matched.clientOrderId(), matched.status());
        return matched;
    }
}
