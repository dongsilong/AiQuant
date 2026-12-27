package org.dromara.quant.protection;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import java.math.BigDecimal;
import java.util.Objects;
import java.util.Set;

/** Exact parent and child evidence for a frozen TESTNET close-all order. */
final class WholeLegHardStopEvidence {
    private WholeLegHardStopEvidence() { }

    private static boolean positive(BigDecimal value) { return value != null && value.signum() > 0; }
    private static boolean equal(BigDecimal a, BigDecimal b) { return a != null && b != null && a.compareTo(b) == 0; }

    private static boolean exactAlgo(QuantProtectionOrder local, ExchangeGateway.ProtectionOrderSnapshot actual) {
        return actual != null && actual.algoId() != null && actual.algoId() > 0
            && (local.getExchangeOrderId() == null || local.getExchangeOrderId().equals(actual.algoId()))
            && local.getClientOrderId() != null && !local.getClientOrderId().isBlank() && local.getClientOrderId().equals(actual.clientAlgoId())
            && local.getSymbol().equals(actual.symbol()) && local.getPositionSide().equals(actual.positionSide())
            && ("LONG".equals(local.getPositionSide()) ? "SELL" : "BUY").equals(actual.side())
            && "STOP_MARKET".equals(actual.type()) && "MARK_PRICE".equals(actual.workingType())
            && Boolean.TRUE.equals(actual.closePosition()) && positive(local.getStopPrice()) && equal(local.getStopPrice(), actual.triggerPrice());
    }

    private static BigDecimal expectedRemaining(QuantProtectionOrder order, BigDecimal provenReduction) {
        if (provenReduction == null || provenReduction.signum() < 0 || provenReduction.compareTo(order.getQuantity()) >= 0) return null;
        return order.getQuantity().subtract(provenReduction);
    }

    /** Exact durable mode, never inferred from the exchange response or a mutable config switch. */
    static boolean terminalParent(QuantProtectionOrder local, ExchangeGateway.ProtectionOrderSnapshot actual, String runMode) {
        return local != null && Boolean.TRUE.equals(local.getClosePosition()) && "TESTNET".equals(runMode)
            && local.getId() != null && local.getCredentialId() != null && local.getStrategyId() != null
            && local.getStrategyInstanceId() != null && local.getPositionId() != null
            && local.getPositionCycleKey() != null && !local.getPositionCycleKey().isBlank()
            && ("HARD_STOP".equals(local.getProtectionType()) || "DUAL_HEDGE_STEP_SL".equals(local.getProtectionType())) && "STOP_MARKET".equals(local.getOrderType())
            && "MARK_PRICE".equals(local.getWorkingType()) && positive(local.getQuantity())
            && ("LONG".equals(local.getPositionSide()) || "SHORT".equals(local.getPositionSide()))
            && exactAlgo(local, actual) && "FINISHED".equals(actual.status())
            && actual.createTime() != null && actual.triggerTime() != null && !actual.triggerTime().isBefore(actual.createTime());
    }

    static boolean terminalChild(QuantProtectionOrder local, ExchangeGateway.ProtectionOrderSnapshot actual,
                                 ExchangeGateway.OrderSnapshot child, BigDecimal priorReduction) {
        BigDecimal remaining = expectedRemaining(local, priorReduction);
        if (!positive(remaining) || child == null || actual.actualOrderId() == null || actual.actualOrderId() <= 0
            || !actual.actualOrderId().equals(child.orderId()) || child.clientOrderId() == null || child.clientOrderId().isBlank()
            || !local.getSymbol().equals(child.symbol()) || !actual.side().equals(child.side())
            || !local.getPositionSide().equals(child.positionSide()) || !"MARKET".equals(child.type())
            || child.createTime() == null || actual.triggerTime() == null || child.createTime().isBefore(actual.triggerTime())
            || !positive(child.averagePrice()) || !equal(remaining, child.originalQuantity())
            || (actual.quantity() != null && actual.quantity().signum() != 0 && !equal(actual.quantity(), remaining))
            || !positive(child.executedQuantity()) || child.executedQuantity().compareTo(remaining) > 0
            || !equal(actual.executedQuantity(), child.executedQuantity())) return false;
        return "FILLED".equals(child.status()) && equal(remaining, child.executedQuantity())
            || Set.of("CANCELED", "EXPIRED").contains(Objects.toString(child.status(), ""));
    }
}
