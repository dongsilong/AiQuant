package org.dromara.quant.reconcile;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.order.domain.QuantOrder;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** A sealed native MARKET child cannot grow or change legs on a subsequent precise exchange query. */
final class NativeProtectionFillRefetchGuard {
    private NativeProtectionFillRefetchGuard() { }
    static boolean isBoundFullChild(QuantOrder q) {
        return "FILLED".equals(q.getStatus()) && q.getIdempotencyKey() != null
            && q.getIdempotencyKey().startsWith("PROTECTION_CHILD:");
    }
    static void verifyOrder(QuantOrder q, ExchangeGateway.OrderSnapshot x) {
        if (x==null || !Objects.equals(q.getExchangeOrderId(),x.orderId()) || !Objects.equals(q.getSymbol(),x.symbol())
            || q.getClientOrderId()==null || !q.getClientOrderId().equals(x.clientOrderId()) || !"FILLED".equals(x.status())
            || !"MARKET".equals(x.type()) || q.getSide()==null || !q.getSide().equals(x.side())
            || q.getPositionSide()==null || !(q.getPositionSide().equals(x.positionSide()) || "BOTH".equals(x.positionSide()) && Boolean.TRUE.equals(x.reduceOnly()))
            || "BOTH".equals(x.positionSide()) && !Boolean.TRUE.equals(x.reduceOnly())
            || Boolean.TRUE.equals(x.closePosition()) != Boolean.TRUE.equals(q.getClosePosition())
            || q.getExchangeCreatedAt()==null || x.createTime()==null || !q.getExchangeCreatedAt().toInstant(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS)
                .equals(x.createTime().truncatedTo(ChronoUnit.MILLIS)) || q.getOriginalQuantity()==null || q.getExecutedQuantity()==null
            || x.originalQuantity()==null || x.executedQuantity()==null || q.getOriginalQuantity().compareTo(q.getExecutedQuantity())!=0
            || q.getExecutedQuantity().signum()<=0 || q.getExecutedQuantity().compareTo(x.executedQuantity())!=0
            || q.getExecutedQuantity().compareTo(x.originalQuantity())!=0) throw new IllegalStateException("Terminal native protection child changed; refusing fill replay");
    }
    static void verifyTrades(ExchangeGateway.OrderSnapshot x, List<ExchangeGateway.TradeSnapshot> fills) {
        var seen=new HashSet<Long>();
        for(var f:fills) {
            if(f==null || f.tradeId()==null || f.tradeId()<=0 || !seen.add(f.tradeId()) || !Objects.equals(f.orderId(),x.orderId())
                || !Objects.equals(x.symbol(),f.symbol()) || !Objects.equals(x.side(),f.side())
                || !(Objects.equals(x.positionSide(),f.positionSide()) || "BOTH".equals(f.positionSide()) && Boolean.TRUE.equals(x.reduceOnly()))
                || f.quantity()==null || f.quantity().signum()<=0 || f.price()==null || f.price().signum()<=0
                || f.commission()==null || f.commissionAsset()==null || f.commissionAsset().isBlank() || f.realizedPnl()==null
                || f.time()==null || f.time().isBefore(x.createTime())) throw new IllegalStateException("Incomplete or conflicting native child trade; refusing fill replay");
        }
        // The caller also requires the sum to equal the exact immutable executed quantity before opening its transaction.
    }
}
