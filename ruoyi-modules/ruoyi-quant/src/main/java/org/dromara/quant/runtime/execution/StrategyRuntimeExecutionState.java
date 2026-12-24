package org.dromara.quant.runtime.execution;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.ConfirmedOpenExecution;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.strategy.*;

import java.time.Instant;
import java.util.*;

public final class StrategyRuntimeExecutionState {
    private StrategyRuntimeExecutionState() {
    }

    public static void clearPending(QuantStrategyPositionState state) {
        state.setPendingAction(null);
        state.setPendingClientOrderId(null);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(null);
        state.setPendingIdempotencyKey(null);
        state.setPendingNotFoundConfirmations(0);
    }

    public static ConfirmedOpenExecution.Source confirmedOpenSource(boolean paper, ExchangeGateway.OrderSnapshot order) {
        if (paper) {
            return ConfirmedOpenExecution.Source.PAPER_SETTLEMENT;
        }
        if (order == null) {
            throw new IllegalArgumentException("交易所开仓成交事实缺少订单快照");
        }
        if ("FILLED".equalsIgnoreCase(order.status())) {
            return ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER;
        }
        if (Set.of("CANCELED", "EXPIRED", "REJECTED").contains(order.status() == null ? "" : order.status().toUpperCase(Locale.ROOT))) {
            return ConfirmedOpenExecution.Source.EXCHANGE_TERMINAL_PARTIAL_ORDER;
        }
        throw new IllegalArgumentException("开仓成交事实必须来自交易所终态订单");
    }

    public static ConfirmedOpenExecution createConfirmedOpenExecution(ActiveRuntime runtime, String idempotencyKey,
                                                                           ExchangeGateway.OrderSnapshot order, Instant confirmedAt) {
        boolean paper = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        return new ConfirmedOpenExecution(
            runtime.credential.getId(),
            runtime.strategy.getId(),
            runtime.instance.getId(),
            runtime.position.getId(),
            idempotencyKey,
            runtime.symbol.getSymbol(),
            runtime.position.getPositionSide(),
            runtime.credential.getRunMode(),
            paper ? null : order.executedQuantity(),
            paper ? null : order.averagePrice(),
            runtime.position.getQuantity(),
            runtime.position.getEntryPrice(),
            confirmedAt,
            paper ? null : order.orderId(),
            paper ? null : order.clientOrderId(),
            confirmedOpenSource(paper, order)
        );
    }

    public static void freezeOrderEntryPrice(QuantStrategyPositionState state, ExchangeGateway.OrderSnapshot order) {
        freezeOrderEntryPrice(state, order, false);
    }

    public static void freezeOrderEntryPrice(QuantStrategyPositionState state, ExchangeGateway.OrderSnapshot order, boolean preserveExtrema) {
        if (order != null && order.averagePrice() != null && order.averagePrice().signum() > 0) {
            state.setEntryPrice(order.averagePrice());
            state.setHighestPriceSinceEntry(preserveExtrema && state.getHighestPriceSinceEntry() != null
                ? state.getHighestPriceSinceEntry().max(order.averagePrice()) : order.averagePrice());
            state.setLowestPriceSinceEntry(preserveExtrema && state.getLowestPriceSinceEntry() != null
                ? state.getLowestPriceSinceEntry().min(order.averagePrice()) : order.averagePrice());
        }
    }
}
