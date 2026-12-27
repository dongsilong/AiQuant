package org.dromara.quant.reconcile;

import org.dromara.quant.exchange.ExchangeGateway.*;
import org.dromara.quant.order.domain.QuantOrder;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeProtectionFillRefetchGuardTest {
    private static final Instant TIME=Instant.parse("2026-12-21T11:34:00.700Z");
    final BigDecimal qty=new BigDecimal("18260");
    QuantOrder q(){
        var q=new QuantOrder();q.setStatus("FILLED");q.setIdempotencyKey("PROTECTION_CHILD:5:277646799");
        q.setExchangeOrderId(277646799L);q.setClientOrderId("child");q.setSymbol("FRAXUSDT");q.setSide("SELL");q.setPositionSide("LONG");
        q.setOriginalQuantity(qty);q.setExecutedQuantity(qty);q.setExchangeCreatedAt(LocalDateTime.ofInstant(TIME,ZoneOffset.UTC));
        return q;
    }
    OrderSnapshot x(String leg,BigDecimal total,Instant time){
        return new OrderSnapshot("FRAXUSDT",277646799L,"child","SELL","MARKET","FILLED",BigDecimal.ZERO,total,total,TIME,null,leg,false,time,false);
    }
    TradeSnapshot f(String leg){return new TradeSnapshot("FRAXUSDT",7L,277646799L,"SELL",qty,BigDecimal.ONE,BigDecimal.ZERO,BigDecimal.ZERO,TIME,"USDT",leg);}
    @Test void changingTerminalCumulativeQuantityIdentityOrLegIsNotAnOrdinaryMonotoneUpdate() {
        var q=q(); assertTrue(NativeProtectionFillRefetchGuard.isBoundFullChild(q));
        assertDoesNotThrow(()->NativeProtectionFillRefetchGuard.verifyOrder(q,x("LONG",qty,TIME)));
        for(var wrong:List.of(x("SHORT",qty,TIME),x("LONG",qty.add(BigDecimal.ONE),TIME),x("LONG",qty,TIME.minusMillis(1)),x("BOTH",qty,TIME)))
            assertThrows(IllegalStateException.class,()->NativeProtectionFillRefetchGuard.verifyOrder(q,wrong));
        q.setIdempotencyKey("unrelated-local-close");assertFalse(NativeProtectionFillRefetchGuard.isBoundFullChild(q));
    }
    @Test void rejectsRepeatedExchangeTradeIdAndWrongLegBeforeSyncing() {
        var x=x("LONG",qty,TIME); var f=f("LONG");assertDoesNotThrow(()->NativeProtectionFillRefetchGuard.verifyTrades(x,List.of(f)));
        assertThrows(IllegalStateException.class,()->NativeProtectionFillRefetchGuard.verifyTrades(x,List.of(f,f)));
        assertThrows(IllegalStateException.class,()->NativeProtectionFillRefetchGuard.verifyTrades(x,List.of(f("SHORT"))));
    }
}
