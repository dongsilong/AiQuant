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

    static boolean isActiveOrder(String status) {
        return "NEW".equalsIgnoreCase(status) || "PARTIALLY_FILLED".equalsIgnoreCase(status);
    }

    static boolean isTerminalOrder(String status) {
        return "FILLED".equalsIgnoreCase(status) || "CANCELED".equalsIgnoreCase(status)
            || "EXPIRED".equalsIgnoreCase(status) || "REJECTED".equalsIgnoreCase(status);
    }
}
