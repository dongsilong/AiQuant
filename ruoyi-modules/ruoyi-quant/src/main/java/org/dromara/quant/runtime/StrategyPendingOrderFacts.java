package org.dromara.quant.runtime;

import org.dromara.quant.exchange.ExchangeGateway;

import java.util.List;
import java.util.concurrent.TimeUnit;

/** 无副作用的待执行订单及交易所快照事实判定。 */
final class StrategyPendingOrderFacts {
    private StrategyPendingOrderFacts() {
    }

    static long elapsedMillis(long startedAt) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
    }

    static boolean isVerifiedFlatSnapshot(List<ExchangeGateway.PositionSnapshot> snapshots, String symbol) {
        return snapshots != null && snapshots.stream().allMatch(position -> position != null
            && symbol.equalsIgnoreCase(position.symbol()) && position.quantity() != null && position.quantity().signum() == 0);
    }

    static boolean hasExactOrderIdentity(ExchangeGateway.OrderSnapshot order, String symbol, Long expectedOrderId,
                                         String expectedClientOrderId) {
        return order != null && symbol.equalsIgnoreCase(order.symbol()) && order.orderId() != null
            && (expectedOrderId == null || expectedOrderId.equals(order.orderId()))
            && order.clientOrderId() != null && !order.clientOrderId().isBlank()
            && (expectedClientOrderId == null || expectedClientOrderId.isBlank()
                || expectedClientOrderId.equals(order.clientOrderId()));
    }

    static boolean matchesConfirmedOpenOrder(ExchangeGateway.OrderSnapshot order, String symbol, String direction,
                                             Long expectedOrderId, String expectedClientOrderId) {
        if (order == null || symbol == null || direction == null || order.orderId() == null
            || !symbol.equalsIgnoreCase(order.symbol())
            || expectedOrderId == null && (expectedClientOrderId == null || expectedClientOrderId.isBlank())
            || expectedOrderId != null && !expectedOrderId.equals(order.orderId())
            || expectedClientOrderId != null && !expectedClientOrderId.isBlank()
                && !expectedClientOrderId.equals(order.clientOrderId())) {
            return false;
        }
        String expectedSide = "LONG".equalsIgnoreCase(direction) ? "BUY"
            : "SHORT".equalsIgnoreCase(direction) ? "SELL" : null;
        return expectedSide != null && expectedSide.equalsIgnoreCase(order.side());
    }

    enum OrderStatus {
        ACTIVE,
        FILLED,
        TERMINAL,
        UNKNOWN
    }

    static OrderStatus classifyOrderStatus(String status) {
        if (isActiveOrder(status)) {
            return OrderStatus.ACTIVE;
        }
        if ("FILLED".equalsIgnoreCase(status)) {
            return OrderStatus.FILLED;
        }
        if (isTerminalOrder(status)) {
            return OrderStatus.TERMINAL;
        }
        return OrderStatus.UNKNOWN;
    }

    static boolean isActiveOrder(String status) {
        return "NEW".equalsIgnoreCase(status) || "PARTIALLY_FILLED".equalsIgnoreCase(status);
    }

    static boolean isTerminalOrder(String status) {
        return "FILLED".equalsIgnoreCase(status) || "CANCELED".equalsIgnoreCase(status)
            || "EXPIRED".equalsIgnoreCase(status) || "REJECTED".equalsIgnoreCase(status);
    }
}
