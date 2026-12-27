package org.dromara.quant.execution;

import org.dromara.quant.account.domain.QuantTrade;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.execution.mapper.StrategyFillJournalMapper;
import org.dromara.quant.execution.spi.VerifiedNativeCloseAllocations.*;
import org.dromara.quant.order.domain.QuantOrder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NativeProtectionChildAllocationReplayTest {
    final StrategyFillAllocationMapper allocations=mock(StrategyFillAllocationMapper.class);
    final QuantTradeMapper trades=mock(QuantTradeMapper.class);
    final StrategyFillJournalMapper raws=mock(StrategyFillJournalMapper.class);
    final StrategyFillJournalService journal=mock(StrategyFillJournalService.class);
    final StrategyOrderIntentMapper intents=mock(StrategyOrderIntentMapper.class);
    final StrategyOrderIntentService maker=mock(StrategyOrderIntentService.class);
    final NativeProtectionChildAllocationReplay service=new NativeProtectionChildAllocationReplay(allocations,trades,raws,journal,intents,maker);
    final BigDecimal qty=new BigDecimal("18260");
    final LocalDateTime opened=LocalDateTime.parse("2026-12-21T11:32:00");
    final Scope s=new Scope(1L,2L,3L,"FRAXUSDT","LONG",4L,"cycle",qty,opened,"independent-close");
    final QuantOrder order=new QuantOrder();
    final QuantTrade t=new QuantTrade();
    final StrategyFillJournalRecord r=new StrategyFillJournalRecord();
    NativeProtectionChildAllocationReplayTest() {
        order.setId(6L);order.setCredentialId(1L);order.setStrategyId(2L);order.setStrategyInstanceId(3L);
        order.setSymbol("FRAXUSDT");order.setPositionSide("LONG");order.setSide("SELL");order.setOrderType("MARKET");order.setStatus("FILLED");
        order.setExchangeOrderId(277646799L);order.setClientOrderId("verified-child");order.setOriginalQuantity(qty);order.setExecutedQuantity(qty);
        order.setIdempotencyKey("PROTECTION_CHILD:5:277646799");order.setExchangeCreatedAt(opened.plusMinutes(2));
        t.setCredentialId(1L);t.setSymbol("FRAXUSDT");t.setSide("SELL");t.setPositionSide("LONG");t.setExchangeOrderId(277646799L);
        t.setExchangeTradeId(7L);t.setQuantity(qty);t.setPrice(new BigDecimal(".4086"));t.setTradeTime(opened.plusMinutes(2).plusSeconds(1));
        t.setCommission(BigDecimal.ZERO);t.setCommissionAsset("USDT");t.setRealizedPnl(BigDecimal.ZERO);
        r.setCredentialId(1L);r.setSymbol("FRAXUSDT");r.setExchangeTradeId(7L);r.setExchangeOrderId(277646799L);r.setSide("SELL");r.setPositionSide("LONG");
        r.setQuantity(qty);r.setPrice(t.getPrice());r.setTradeTime(opened.plusMinutes(2).plusNanos(700000000));
        r.setCommission(BigDecimal.ZERO);r.setCommissionAsset("USDT");r.setRealizedPnl(BigDecimal.ZERO);
        when(allocations.findFullNativeCloseForReplay(s)).thenReturn(List.of(order));when(intents.find(1L,"FRAXUSDT",277646799L)).thenReturn(Map.of("bound",1));
        when(intents.countVerifiedTerminalProtectionChild(6L)).thenReturn(1);
        when(trades.selectList(any())).thenReturn(List.of(t));when(raws.selectByKeyForUpdate(1L,"FRAXUSDT",7L)).thenReturn(r);
        when(journal.attribute(any(),same(order),eq(1L))).thenReturn("ATTRIBUTED");
    }
    @Test void booksExactExchangeChildUsingOriginalMillisecondsNotRoundedLocalTradeTime() {
        assertEquals(new Result(1,null),service.replay(s));
        verify(journal).attribute(argThat(f->f.orderId().equals(277646799L)&&f.time().getNano()==700000000&&f.quantity().compareTo(qty)==0),same(order),eq(1L));
        verifyNoInteractions(maker);
    }
    @Test void verifiesWholeMultiFillBeforeAnyWriteAndRepeatsNoMoney() {
        QuantTrade t2=new QuantTrade();org.springframework.beans.BeanUtils.copyProperties(t,t2);t2.setExchangeTradeId(8L);t2.setQuantity(BigDecimal.TEN);
        var r2=new StrategyFillJournalRecord();org.springframework.beans.BeanUtils.copyProperties(r,r2);r2.setExchangeTradeId(8L);r2.setQuantity(BigDecimal.TEN);
        t.setQuantity(qty.subtract(BigDecimal.TEN));r.setQuantity(t.getQuantity());
        when(trades.selectList(any())).thenReturn(List.of(t,t2));when(raws.selectByKeyForUpdate(1L,"FRAXUSDT",8L)).thenReturn(r2);
        assertEquals(new Result(2,null),service.replay(s));
        for(var trade:List.of(t,t2)){
            trade.setStrategyId(2L);trade.setStrategyInstanceId(3L);
            var a=new HashMap<String,Object>();a.put("strategy_id",2L);a.put("strategy_instance_id",3L);a.put("exchange_order_id",277646799L);
            a.put("position_cycle_key","cycle");a.put("position_side","LONG");a.put("side","SELL");a.put("fill_role","CLOSE");
            a.put("allocated_qty",trade.getQuantity());a.put("allocated_price",trade.getPrice());a.put("allocated_fee",BigDecimal.ZERO);
            a.put("allocated_fee_asset","USDT");a.put("realized_pnl",BigDecimal.ZERO);a.put("trade_time","2026-12-21 11:34:01");
            when(allocations.getAllocation(1L,"FRAXUSDT",trade.getExchangeTradeId())).thenReturn(a);
        }
        r.setAttributionStatus("ATTRIBUTED");r2.setAttributionStatus("ATTRIBUTED");
        assertEquals(Result.NONE,service.replay(s));verify(journal,times(2)).attribute(any(),any(),any());
        when(raws.selectByKeyForUpdate(any(),any(),any())).thenReturn(null);
        assertEquals(Result.NONE,service.replay(s));verify(journal,times(2)).attribute(any(),any(),any());
    }
    @ParameterizedTest @ValueSource(strings={"wrongLeg","duplicate","otherOrder","excess","foreignStrategy","rawTimeConflict","wrongRawFee","missingIntentProof","ambiguous","localClient","staleCycle","rawConflict"})
    void contradictoryEvidenceNeverWritesOrQueriesForADifferentOrder(String type){
        switch(type){
        case "wrongLeg" -> t.setPositionSide("SHORT"); case "duplicate"->when(trades.selectList(any())).thenReturn(List.of(t,t));
        case "otherOrder"->t.setExchangeOrderId(133L);case "excess"->{t.setQuantity(qty.add(BigDecimal.ONE));r.setQuantity(t.getQuantity());}
        case "foreignStrategy"->t.setStrategyId(9L);case "rawTimeConflict"->r.setTradeTime(opened);
        case "wrongRawFee"->r.setCommissionAsset("BTC");case "missingIntentProof"->when(intents.countVerifiedTerminalProtectionChild(6L)).thenReturn(0);
        case "ambiguous"->when(allocations.findFullNativeCloseForReplay(s)).thenReturn(List.of(order,order));
        case "localClient"->order.setClientOrderId(s.localClientOrderId());case "staleCycle"->order.setExchangeCreatedAt(opened.minusSeconds(1));
        case "rawConflict"->r.setAttributionStatus("CONFLICT");}
        assertEquals(Result.NONE,service.replay(s));verifyNoInteractions(journal);
    }
    @ParameterizedTest @ValueSource(strings={"missingRaw","missingRawTimestamp","missingFee","missingPnl","missingTime","partial","noTrades"})
    void requiresExactChildFetchRatherThanInventingIncompleteFacts(String type){
        switch(type){case "missingRaw"->when(raws.selectByKeyForUpdate(1L,"FRAXUSDT",7L)).thenReturn(null);
        case "missingRawTimestamp"->r.setTradeTime(null);case "missingFee"->t.setCommissionAsset(null);case "missingPnl"->t.setRealizedPnl(null);
        case "missingTime"->t.setTradeTime(null);case "partial"->{t.setQuantity(BigDecimal.ONE);r.setQuantity(BigDecimal.ONE);}
        case "noTrades"->when(trades.selectList(any())).thenReturn(List.of());}
        assertEquals(new Result(0,277646799L),service.replay(s));verifyNoInteractions(journal);
    }
    @Test void canRebindAbsentIntentOnlyFromCanonicalParentAndThenUseExistingProof(){
        when(intents.find(1L,"FRAXUSDT",277646799L)).thenReturn(null);
        assertEquals(new Result(1,null),service.replay(s));verify(maker).recordVerifiedProtectionChild(1L,2L,3L,"FRAXUSDT","cycle","LONG","SELL",277646799L,"verified-child");
    }
    @Test void incompleteAttributionRollsBackRatherThanReportingSuccess(){
        when(journal.attribute(any(),any(),any())).thenReturn("PENDING_FACTS");assertThrows(IllegalStateException.class,()->service.replay(s));
    }
}
