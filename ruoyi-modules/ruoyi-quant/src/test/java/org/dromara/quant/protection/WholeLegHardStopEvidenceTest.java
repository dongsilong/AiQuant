package org.dromara.quant.protection;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.math.BigDecimal;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class WholeLegHardStopEvidenceTest {
    private static final BigDecimal INITIAL=new BigDecimal("18456"), HALF=new BigDecimal("9228"), STOP=new BigDecimal("0.1634");
    private static final Instant ARM=Instant.parse("2026-12-24T05:00:00Z"), TRIGGER=ARM.plusSeconds(60);
    private final QuantProtectionOrder order=new QuantProtectionOrder();
    private void fixture(String leg) {
        order.setId(11L); order.setStrategyId(9L); order.setClosePosition(true);
        order.setCredentialId(3L);order.setPositionId(5L);order.setStrategyInstanceId(7L);order.setPositionCycleKey("cycle-a");order.setSymbol("ONDOUSDT");order.setPositionSide(leg);
        order.setProtectionType("HARD_STOP");order.setOrderType("STOP_MARKET");order.setWorkingType("MARK_PRICE");order.setClientOrderId("QHARD_whole");order.setExchangeOrderId(987L);order.setQuantity(INITIAL);order.setStopPrice(STOP);
    }
    private ExchangeGateway.ProtectionOrderSnapshot algo(String leg,String status,boolean close,String client,BigDecimal algoQty,BigDecimal fill,Long childId) {
        return new ExchangeGateway.ProtectionOrderSnapshot("ONDOUSDT",987L,client,status,"LONG".equals(leg)?"SELL":"BUY",leg,"STOP_MARKET",algoQty,STOP,TRIGGER,fill,false,close,childId,STOP,ARM,childId==null?null:TRIGGER,"MARK_PRICE");
    }
    private ExchangeGateway.OrderSnapshot child(String leg,Long childId,BigDecimal original,BigDecimal filled,String status) {
        return new ExchangeGateway.OrderSnapshot("ONDOUSDT",childId,"child-id","LONG".equals(leg)?"SELL":"BUY","MARKET",status,BigDecimal.ZERO,original,filled,TRIGGER.plusMillis(5),STOP,leg,false,TRIGGER.plusMillis(1),true);
    }
    @ParameterizedTest @ValueSource(strings={"LONG","SHORT"})
    void realSdkMockLifecycleRetainsOneNativeStopAcrossFirstProfit(String leg) throws Exception {
        var writes=new java.util.concurrent.atomic.AtomicInteger();var deletes=new java.util.concurrent.atomic.AtomicInteger();
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",e->{
            try(e){
                String payload;
                if(e.getRequestURI().getPath().endsWith("/time")) payload="{\"serverTime\":"+System.currentTimeMillis()+"}";
                else if("POST".equals(e.getRequestMethod())) {writes.incrementAndGet();e.getRequestBody().readAllBytes();payload="{\"algoId\":987,\"clientAlgoId\":\"QHARD_whole\",\"algoStatus\":\"NEW\"}";}
                else if("DELETE".equals(e.getRequestMethod())){deletes.incrementAndGet();payload="{}";}
                else payload="""
                    {"algoId":987,"clientAlgoId":"QHARD_whole","algoStatus":"NEW","symbol":"ONDOUSDT","side":"%s","positionSide":"%s",
                    "orderType":"STOP_MARKET","quantity":"0","triggerPrice":"0.1634","workingType":"MARK_PRICE","closePosition":true,"reduceOnly":false,"actualQty":"0","updateTime":%d}
                    """.formatted("LONG".equals(leg)?"SELL":"BUY",leg,System.currentTimeMillis());
                byte[] bytes=payload.getBytes(java.nio.charset.StandardCharsets.UTF_8);e.getResponseHeaders().set("Content-Type","application/json");e.sendResponseHeaders(200,bytes.length);e.getResponseBody().write(bytes);
            }
        });server.start();
        try {
            var props=new org.dromara.quant.config.QuantProperties();props.getProtection().setTestnetWholeLegHardStopEnabled(true);
            props.getBinance().setTestnetUrl("http://127.0.0.1:"+server.getAddress().getPort());
            var gateway=new org.dromara.quant.exchange.binance.BinanceGatewayAdapter(props);
            var credential=new ExchangeGateway.Credential("synthetic","synthetic","HMAC","TESTNET");
            var request=new ExchangeGateway.ProtectionOrderRequest(credential,"ONDOUSDT","LONG".equals(leg)?"SELL":"BUY",leg,"STOP_MARKET",null,STOP,"QHARD_whole",true,"MARK_PRICE",true);
            assertEquals(987L,gateway.placeProtectionOrder(request).orderId());
            var original=gateway.queryProtectionOrder(credential,987L,"QHARD_whole","ONDOUSDT");
            var remaining=gateway.queryProtectionOrder(credential,987L,"QHARD_whole","ONDOUSDT");
            for (var snapshot : java.util.List.of(original, remaining)) {
                assertEquals(987L, snapshot.algoId());
                assertEquals("QHARD_whole", snapshot.clientAlgoId());
                assertEquals("NEW", snapshot.status());
                assertTrue(snapshot.closePosition());
                assertEquals("ONDOUSDT", snapshot.symbol());
                assertEquals("MARK_PRICE", snapshot.workingType());
                assertEquals("STOP_MARKET", snapshot.type());
                assertEquals(leg, snapshot.positionSide());
                assertEquals("LONG".equals(leg) ? "SELL" : "BUY", snapshot.side());
                assertEquals(0, STOP.compareTo(snapshot.triggerPrice()));
                assertEquals(0, snapshot.quantity().signum());
                assertNull(snapshot.actualOrderId());
            }
            assertEquals(1,writes.get());assertEquals(0,deletes.get());
        } finally {server.stop(0);}
    }

    @ParameterizedTest @ValueSource(strings={"LONG","SHORT"})
    void actualChildMustCloseIndependentlyProvenRemainingQuantity(String leg) {
        fixture(leg);
        var terminal=algo(leg,"FINISHED",true,"QHARD_whole",BigDecimal.ZERO,HALF,222L);
        var exact=child(leg,222L,HALF,HALF,"FILLED");
        assertTrue(WholeLegHardStopEvidence.terminalParent(order, terminal, "TESTNET"));
        assertFalse(WholeLegHardStopEvidence.terminalParent(order, terminal, "LIVE"));
        assertFalse(WholeLegHardStopEvidence.terminalParent(order, algo(leg,"FINISHED",false,"QHARD_whole",HALF,HALF,222L), "TESTNET"));
        assertTrue(WholeLegHardStopEvidence.terminalChild(order, terminal, exact, HALF));
        assertFalse(WholeLegHardStopEvidence.terminalChild(order,terminal,exact,BigDecimal.ZERO));
        assertFalse(WholeLegHardStopEvidence.terminalChild(order,terminal,child(leg,223L,HALF,HALF,"FILLED"),HALF));
        assertFalse(WholeLegHardStopEvidence.terminalChild(order,terminal,child("LONG".equals(leg)?"SHORT":"LONG",222L,HALF,HALF,"FILLED"),HALF));
        assertFalse(WholeLegHardStopEvidence.terminalChild(order,terminal,child(leg,222L,HALF,HALF,"PARTIALLY_FILLED"),HALF));
        var partialQty=new BigDecimal("1000");var partly=algo(leg,"FINISHED",true,"QHARD_whole",BigDecimal.ZERO,partialQty,222L);
        assertTrue(WholeLegHardStopEvidence.terminalChild(order, partly, child(leg,222L,HALF,partialQty,"EXPIRED"), HALF));
        order.setClosePosition(false);
        assertFalse(WholeLegHardStopEvidence.terminalParent(order, terminal, "TESTNET"));
    }
    @ParameterizedTest @ValueSource(strings={"LONG","SHORT"})
    void wholeLegLadderTerminalRequiresExactChildAndNeverAcceptsFirstProfitAsWholeLeg(String leg) {
        fixture(leg); order.setProtectionType("DUAL_HEDGE_STEP_SL"); order.setQuantity(HALF);
        var actual=algo(leg,"FINISHED",true,"QHARD_whole",BigDecimal.ZERO,HALF,222L);
        var exact=child(leg,222L,HALF,HALF,"FILLED");
        assertTrue(WholeLegHardStopEvidence.terminalParent(order,actual,"TESTNET"));
        assertTrue(WholeLegHardStopEvidence.terminalChild(order,actual,exact,BigDecimal.ZERO));
        assertFalse(WholeLegHardStopEvidence.terminalChild(order,actual,exact,HALF));
        order.setProtectionType("FIRST_TP");
        assertFalse(WholeLegHardStopEvidence.terminalParent(order,actual,"TESTNET"));
    }
}
