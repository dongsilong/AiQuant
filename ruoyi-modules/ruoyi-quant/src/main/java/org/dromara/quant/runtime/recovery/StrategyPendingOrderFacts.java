package org.dromara.quant.runtime.recovery;

import org.dromara.quant.exchange.ExchangeGateway;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 无副作用的待执行订单及交易所快照事实判定。 */
public final class StrategyPendingOrderFacts {
    private StrategyPendingOrderFacts() {
    }

    public static long elapsedMillis(long startedAt) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
    }

    public static boolean isVerifiedFlatSnapshot(List<ExchangeGateway.PositionSnapshot> snapshots, String symbol) {
        return snapshots != null && snapshots.stream().allMatch(position -> position != null
            && symbol.equalsIgnoreCase(position.symbol()) && position.quantity() != null && position.quantity().signum() == 0);
    }

    public static boolean hasExactOrderIdentity(ExchangeGateway.OrderSnapshot order, String symbol, Long expectedOrderId,
                                         String expectedClientOrderId) {
        return order != null && symbol.equalsIgnoreCase(order.symbol()) && order.orderId() != null
            && (expectedOrderId == null || expectedOrderId.equals(order.orderId()))
            && order.clientOrderId() != null && !order.clientOrderId().isBlank()
            && (expectedClientOrderId == null || expectedClientOrderId.isBlank()
                || expectedClientOrderId.equals(order.clientOrderId()));
    }

    public static boolean isConfirmedOpenFill(ExchangeGateway.OrderSnapshot order, String symbol, String direction,
            Long expectedOrderId, String expectedClientOrderId, String positionSide, BigDecimal positionQuantity) {
        return matchesConfirmedOpenOrder(order, symbol, direction, expectedOrderId, expectedClientOrderId)
            && order.executedQuantity() != null && order.executedQuantity().signum() > 0
            && direction.equalsIgnoreCase(positionSide)
            && positionQuantity.compareTo(order.executedQuantity()) <= 0;
    }

    public static boolean matchesConfirmedOpenOrder(ExchangeGateway.OrderSnapshot order, String symbol, String direction,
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


    public record CloseFillQuantities(BigDecimal expectedRemaining, BigDecimal actualRemaining,
                               BigDecimal additionalProtectedClose) {
    }

    public static CloseFillQuantities calculateConfirmedCloseFillQuantities(BigDecimal beforeQuantity,
            BigDecimal executedQuantity, BigDecimal actualRemaining, String direction, String positionSide,
            boolean positionSnapshotConfirmedFlat) {
        if (direction == null || direction.isBlank()
            || positionSide == null && !positionSnapshotConfirmedFlat
            || positionSide != null && !direction.equalsIgnoreCase(positionSide)
            || executedQuantity == null || executedQuantity.signum() <= 0) {
            return null;
        }
        return calculateCloseFillQuantities(beforeQuantity, executedQuantity, actualRemaining);
    }
    public static CloseFillQuantities calculateCloseFillQuantities(BigDecimal beforeQuantity,
            BigDecimal executedQuantity, BigDecimal actualRemaining) {
        if (beforeQuantity == null || executedQuantity == null || actualRemaining == null
            || beforeQuantity.signum() < 0 || executedQuantity.signum() < 0
            || actualRemaining.signum() < 0 || executedQuantity.compareTo(beforeQuantity) > 0) {
            return null;
        }
        BigDecimal expectedRemaining = beforeQuantity.subtract(executedQuantity);
        if (actualRemaining.compareTo(expectedRemaining) > 0) {
            return null;
        }
        return new CloseFillQuantities(expectedRemaining, actualRemaining,
            expectedRemaining.subtract(actualRemaining));
    }

    public enum OrderStatus {
        ACTIVE,
        FILLED,
        TERMINAL,
        UNKNOWN
    }

    public static OrderStatus classifyOrderStatus(String status) {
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

    public static boolean isActiveOrder(String status) {
        return "NEW".equalsIgnoreCase(status) || "PARTIALLY_FILLED".equalsIgnoreCase(status);
    }

    public static boolean isTerminalOrder(String status) {
        return "FILLED".equalsIgnoreCase(status) || "CANCELED".equalsIgnoreCase(status)
            || "EXPIRED".equalsIgnoreCase(status) || "REJECTED".equalsIgnoreCase(status);
    }
}
