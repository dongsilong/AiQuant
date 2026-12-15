package org.dromara.quant.runtime;

import org.dromara.quant.exchange.ExchangeGateway;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 待执行订单恢复所需的成交事实证明计算。
 * 只计算给定交易所事实是否满足完整证明条件，不读取外部数据、不修改 Runtime 状态。
 */
final class StrategyPendingExecutionProofEvaluator {
    private StrategyPendingExecutionProofEvaluator() {
    }

    static Instant resolveCloseProofStartTime(LocalDateTime openedAt, Long pendingOrderTime,
                                                 LocalDateTime executionCreatedAt) {
        Instant openedAtInstant = openedAt == null ? null
            : openedAt.minusSeconds(60).atZone(ZoneId.of("Asia/Shanghai")).toInstant();
        Instant pendingInstant = pendingOrderTime == null || pendingOrderTime <= 0 ? null
            : Instant.ofEpochMilli(pendingOrderTime);
        if (openedAtInstant != null && pendingInstant != null) {
            return openedAtInstant.isBefore(pendingInstant) ? openedAtInstant : pendingInstant;
        }
        if (openedAtInstant != null) {
            return openedAtInstant;
        }
        if (pendingInstant != null) {
            return pendingInstant;
        }
        return executionCreatedAt == null ? null : executionCreatedAt.toInstant(java.time.ZoneOffset.UTC);
    }

    static Instant resolvePendingCloseAttemptStartTime(Long pendingOrderTime, LocalDateTime executionCreatedAt) {
        Instant pendingInstant = pendingOrderTime == null || pendingOrderTime <= 0 ? null
            : Instant.ofEpochMilli(pendingOrderTime);
        Instant executionInstant = executionCreatedAt == null ? null
            : executionCreatedAt.toInstant(java.time.ZoneOffset.UTC);
        if (pendingInstant == null) {
            return executionInstant;
        }
        if (executionInstant == null) {
            return pendingInstant;
        }
        return pendingInstant.isBefore(executionInstant) ? pendingInstant : executionInstant;
    }

    /**
     * 证明 TESTNET 的未知 CLOSE 请求没有产生任何成交。
     * 必须同时满足：普通活动委托完整为空、当前交易所持仓与发起前数量一致、
     * 从请求发起时间到核验时间没有该持仓方向的成交，且成交历史查询完整。
     */
    static CloseNotExecutedProofResult evaluatePendingCloseNotExecutedProof(
        String symbol, String direction, BigDecimal expectedRemainingQuantity,
        ExchangeGateway.PositionMode positionMode,
        List<ExchangeGateway.OrderSnapshot> openOrders,
        List<ExchangeGateway.TradeSnapshot> trades,
        List<ExchangeGateway.PositionSnapshot> snapshots,
        Instant attemptStartedAt, Instant from, Instant to) {
        if (symbol == null || symbol.isBlank()
            || !Set.of("LONG", "SHORT").contains(direction == null ? "" : direction.toUpperCase(java.util.Locale.ROOT))
            || expectedRemainingQuantity == null || expectedRemainingQuantity.signum() <= 0
            || positionMode == null || openOrders == null
            || attemptStartedAt == null || from == null || to == null
            || from.isAfter(attemptStartedAt) || attemptStartedAt.isAfter(to) || from.isAfter(to)) {
            return new CloseNotExecutedProofResult(false, "INVALID_INPUT", trades == null ? 0 : trades.size());
        }
        if (!openOrders.isEmpty()) {
            return new CloseNotExecutedProofResult(false, "OPEN_ORDERS_PRESENT", trades == null ? 0 : trades.size());
        }
        if (trades == null) {
            return new CloseNotExecutedProofResult(false, "TRADE_HISTORY_UNKNOWN", 0);
        }
        if (snapshots == null || snapshots.isEmpty()
            || snapshots.stream().anyMatch(snapshot -> snapshot == null || !symbol.equalsIgnoreCase(snapshot.symbol())
                || snapshot.quantity() == null || snapshot.side() == null || snapshot.side().isBlank())) {
            return new CloseNotExecutedProofResult(false, "POSITION_SNAPSHOT_INVALID", trades.size());
        }
        List<ExchangeGateway.PositionSnapshot> nonZeroPositions = snapshots.stream()
            .filter(snapshot -> snapshot.quantity().signum() != 0).toList();
        if (nonZeroPositions.size() != 1) {
            return new CloseNotExecutedProofResult(false, "POSITION_DIRECTION_AMBIGUOUS", trades.size());
        }
        ExchangeGateway.PositionSnapshot position = nonZeroPositions.get(0);
        boolean positionDirectionMatches = positionMode.hedgeMode()
            ? direction.equalsIgnoreCase(position.side())
            : "BOTH".equalsIgnoreCase(position.side())
                && ("LONG".equalsIgnoreCase(direction)
                    ? position.quantity().signum() > 0 : position.quantity().signum() < 0);
        if (!positionDirectionMatches
            || position.quantity().abs().compareTo(expectedRemainingQuantity) != 0) {
            return new CloseNotExecutedProofResult(false, "POSITION_QUANTITY_OR_DIRECTION_CHANGED", trades.size());
        }

        Set<Long> seenTradeIds = new HashSet<>();
        for (ExchangeGateway.TradeSnapshot trade : trades) {
            if (trade == null || trade.tradeId() == null || !seenTradeIds.add(trade.tradeId())
                || trade.orderId() == null || trade.time() == null
                || trade.time().isBefore(from) || trade.time().isAfter(to)
                || !symbol.equalsIgnoreCase(trade.symbol())
                || trade.quantity() == null || trade.quantity().signum() <= 0
                || !("BUY".equalsIgnoreCase(trade.side()) || "SELL".equalsIgnoreCase(trade.side()))) {
                return new CloseNotExecutedProofResult(false, "TRADE_HISTORY_INVALID_OR_DUPLICATE", trades.size());
            }
            if (positionMode.hedgeMode()) {
                if (trade.positionSide() == null || trade.positionSide().isBlank()) {
                    return new CloseNotExecutedProofResult(false, "HEDGE_TRADE_POSITION_SIDE_MISSING", trades.size());
                }
                if (!direction.equalsIgnoreCase(trade.positionSide())) {
                    continue;
                }
            } else if (trade.positionSide() != null && !trade.positionSide().isBlank()
                && !"BOTH".equalsIgnoreCase(trade.positionSide())) {
                return new CloseNotExecutedProofResult(false, "ONE_WAY_TRADE_POSITION_SIDE_MISMATCH", trades.size());
            }
            if (!trade.time().isBefore(attemptStartedAt)) {
                return new CloseNotExecutedProofResult(false, "TRADE_AFTER_CLOSE_ATTEMPT", trades.size());
            }
        }
        return new CloseNotExecutedProofResult(true, "NO_TRADE_AFTER_CLOSE_ATTEMPT", trades.size());
    }

    record CloseNotExecutedProofResult(boolean proven, String reason, int tradeCount) {
    }

    static boolean closedPendingCloseProven(String symbol, String direction, BigDecimal expectedCycleQuantity,
                                            ExchangeGateway.PositionMode positionMode,
                                            List<ExchangeGateway.TradeSnapshot> trades, Instant from, Instant to) {
        return evaluatePendingCloseProof(symbol, direction, expectedCycleQuantity, positionMode, trades, from, to).proven();
    }

    /**
     * 证明未知退出订单对应的仓位已由交易所成交记录完全平掉。
     * Binance 成交接口单次最多返回 1000 条；达到上限视为可能截断，不作为恢复依据。
     */
    static CloseProofResult evaluatePendingCloseProof(String symbol, String direction, BigDecimal expectedCycleQuantity,
                                                       ExchangeGateway.PositionMode positionMode,
                                                       List<ExchangeGateway.TradeSnapshot> trades, Instant from, Instant to) {
        if (symbol == null || symbol.isBlank() || !Set.of("LONG", "SHORT").contains(direction == null ? "" : direction)
            || expectedCycleQuantity == null || expectedCycleQuantity.signum() <= 0 || positionMode == null
            || from == null || to == null || from.isAfter(to)) {
            return new CloseProofResult(false, "INVALID_INPUT", trades == null ? 0 : trades.size(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        if (trades == null) {
            return new CloseProofResult(false, "TRADE_HISTORY_NULL", 0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        if (trades.isEmpty()) {
            return new CloseProofResult(false, "TRADE_HISTORY_EMPTY", 0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        if (trades.size() >= 1000) {
            return new CloseProofResult(false, "TRADE_HISTORY_SATURATED", trades.size(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        Set<Long> seen = new HashSet<>();
        List<ExchangeGateway.TradeSnapshot> relevant = new ArrayList<>();
        for (ExchangeGateway.TradeSnapshot trade : trades) {
            if (trade == null || trade.tradeId() == null || !seen.add(trade.tradeId()) || trade.orderId() == null
                || trade.time() == null || trade.time().isBefore(from) || trade.time().isAfter(to)
                || !symbol.equalsIgnoreCase(trade.symbol()) || trade.quantity() == null || trade.quantity().signum() <= 0
                || !("BUY".equalsIgnoreCase(trade.side()) || "SELL".equalsIgnoreCase(trade.side()))) {
                return new CloseProofResult(false, "INVALID_OR_DUPLICATE_TRADE", trades.size(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
            }
            if (positionMode.hedgeMode()) {
                if (trade.positionSide() == null || trade.positionSide().isBlank()) {
                    return new CloseProofResult(false, "HEDGE_POSITION_SIDE_MISSING", trades.size(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
                }
                if (!direction.equalsIgnoreCase(trade.positionSide())) {
                    continue;
                }
            } else if (trade.positionSide() != null && !trade.positionSide().isBlank()
                && !"BOTH".equalsIgnoreCase(trade.positionSide())) {
                return new CloseProofResult(false, "ONE_WAY_POSITION_SIDE_MISMATCH", trades.size(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
            }
            relevant.add(trade);
        }
        if (relevant.isEmpty()) {
            return new CloseProofResult(false, "NO_RELEVANT_TRADES", trades.size(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        String increaseSide = "LONG".equals(direction) ? "BUY" : "SELL";
        BigDecimal closeQuantity = BigDecimal.ZERO;
        BigDecimal increaseQuantity = BigDecimal.ZERO;
        BigDecimal remaining = BigDecimal.ZERO;
        BigDecimal maximumExposure = BigDecimal.ZERO;
        List<ExchangeGateway.TradeSnapshot> ordered = relevant.stream()
            .sorted(Comparator.comparing(ExchangeGateway.TradeSnapshot::time).thenComparing(ExchangeGateway.TradeSnapshot::tradeId)).toList();
        for (ExchangeGateway.TradeSnapshot trade : ordered) {
            if (increaseSide.equalsIgnoreCase(trade.side())) {
                increaseQuantity = increaseQuantity.add(trade.quantity());
                remaining = remaining.add(trade.quantity());
                maximumExposure = maximumExposure.max(remaining);
            } else {
                closeQuantity = closeQuantity.add(trade.quantity());
                remaining = remaining.subtract(trade.quantity());
                if (remaining.signum() < 0) {
                    return new CloseProofResult(false, "CLOSE_QUANTITY_EXCEEDS_POSITION", trades.size(),
                        closeQuantity, increaseQuantity, remaining);
                }
            }
        }
        if (remaining.signum() != 0) {
            return new CloseProofResult(false, "NET_POSITION_NOT_ZERO", trades.size(),
                closeQuantity, increaseQuantity, remaining);
        }
        if (maximumExposure.compareTo(expectedCycleQuantity) < 0) {
            return new CloseProofResult(false, "OPEN_QUANTITY_NOT_REACHED", trades.size(),
                closeQuantity, increaseQuantity, remaining);
        }
        return new CloseProofResult(true, "PROVEN", trades.size(), closeQuantity, increaseQuantity, remaining);
    }

    record CloseProofResult(boolean proven, String reason, int tradeCount, BigDecimal closeQuantity,
                            BigDecimal increaseQuantity, BigDecimal remainingQuantity) {
    }
    /**
     * 完整单向开平仓成交证明；不接受缺失、截断或其他开仓订单混入的历史。
     */
    static boolean closedPendingOpenProven(ExchangeGateway.OrderSnapshot order, String direction, List<ExchangeGateway.TradeSnapshot> trades) {
        if (order.orderId() == null || order.executedQuantity() == null || order.executedQuantity().signum() <= 0 || !Set.of("LONG", "SHORT").contains(direction == null ? "" :
         direction) || trades == null || trades.isEmpty() || trades.size() >= 1000) {
            return false;
        }
        String openingSide = "LONG".equals(direction) ? "BUY" : "SELL";
        if (!openingSide.equalsIgnoreCase(order.side())) {
            return false;
        }
        Set<Long> seen = new HashSet<>();
        for (var trade : trades) {
            if (trade == null || trade.tradeId() == null || !seen.add(trade.tradeId()) || trade.orderId() == null || trade.time() == null || !order.symbol().equalsIgnoreCase(trade.symbol()) || trade.quantity() == null || trade.quantity().signum() <= 0 || !("BUY".equalsIgnoreCase(trade.side()) || "SELL".equalsIgnoreCase(trade.side()))) {
                return false;
            }
        }
        var ordered = trades.stream().sorted(Comparator.comparing(ExchangeGateway.TradeSnapshot::time).thenComparing(ExchangeGateway.TradeSnapshot::tradeId)).toList();
        BigDecimal opened = BigDecimal.ZERO;
        BigDecimal remaining = BigDecimal.ZERO;
        for (var trade : ordered) {
            if (openingSide.equalsIgnoreCase(trade.side())) {
                if (!order.orderId().equals(trade.orderId())) {
                    return false;
                }
                opened = opened.add(trade.quantity());
                remaining = remaining.add(trade.quantity());
            } else {
                if (order.orderId().equals(trade.orderId())) {
                    return false;
                }
                remaining = remaining.subtract(trade.quantity());
                if (remaining.signum() < 0) {
                    return false;
                }
            }
        }
        return opened.compareTo(order.executedQuantity()) == 0 && remaining.signum() == 0;
    }
}
