package org.dromara.quant.exchange.binance;

import com.sun.net.httpserver.HttpServer;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.ExchangeTradingPort;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

/** Local mock only; no live or demo Binance requests. */
@Tag("dev")
class BinanceGatewayWholeLegStopPrototypeTest {
    @ParameterizedTest
    @ValueSource(strings={"LONG","SHORT"})
    void sdkSendsNativeCloseAllWithoutQuantityOrReduceOnly(String leg) throws Exception {
        var captured = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", e -> {
            try(e) {
                boolean clock=e.getRequestURI().getPath().endsWith("/time");
                if(!clock) captured.set(java.util.Objects.toString(e.getRequestURI().getRawQuery(),"")+"&"+new String(e.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
                byte[] json=(clock?"{\"serverTime\":"+System.currentTimeMillis()+"}":"{\"algoId\":987,\"clientAlgoId\":\"QHARD_whole\",\"algoStatus\":\"NEW\"}").getBytes(StandardCharsets.UTF_8);
                e.getResponseHeaders().set("Content-Type","application/json"); e.sendResponseHeaders(200,json.length); e.getResponseBody().write(json);
            }
        });server.start();
        try {
            var props=new QuantProperties();props.getProtection().setTestnetWholeLegHardStopEnabled(false); // already-frozen order remains recoverable
            props.getBinance().setTestnetUrl("http://127.0.0.1:"+server.getAddress().getPort());
            var gateway=new BinanceGatewayAdapter(props);
            var req=new ExchangeGateway.ProtectionOrderRequest(new ExchangeGateway.Credential("synthetic","synthetic","HMAC","TESTNET"),"ONDOUSDT",
                "LONG".equals(leg)?"SELL":"BUY",leg,"STOP_MARKET",null,new BigDecimal("0.1634"),"QHARD_whole",true,"MARK_PRICE",true);
            assertEquals(987L,gateway.placeProtectionOrder(req).orderId());
            String wire=java.net.URLDecoder.decode(captured.get(),StandardCharsets.UTF_8);
            assertTrue(wire.contains("closePosition=true")); assertTrue(wire.contains("positionSide="+leg));
            assertTrue(wire.contains("workingType=MARK_PRICE")); assertTrue(wire.contains("type=STOP_MARKET"));
            assertFalse(wire.contains("quantity=")); assertFalse(wire.contains("reduceOnly="));
        } finally {server.stop(0);}
    }

    @ParameterizedTest
    @ValueSource(strings={"LONG","SHORT"})
    void hybridWireUsesCloseAllOnlyForHardStopAndQuantityForStep(String leg) throws Exception {
        var captured = new java.util.ArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", e -> {
            try(e) {
                boolean clock=e.getRequestURI().getPath().endsWith("/time");
                String json;
                if(clock) json="{\"serverTime\":"+System.currentTimeMillis()+"}";
                else {
                    String wire=java.net.URLDecoder.decode(java.util.Objects.toString(e.getRequestURI().getRawQuery(),"")+"&"+new String(e.getRequestBody().readAllBytes(),StandardCharsets.UTF_8),StandardCharsets.UTF_8);
                    captured.add(wire);
                    boolean hard=wire.contains("clientAlgoId=QHARD_whole");
                    json="{\"algoId\":"+(hard?987:988)+",\"clientAlgoId\":\""+(hard?"QHARD_whole":"QSTOP_quantity")+"\",\"algoStatus\":\"NEW\"}";
                }
                byte[] data=json.getBytes(StandardCharsets.UTF_8);
                e.getResponseHeaders().set("Content-Type","application/json"); e.sendResponseHeaders(200,data.length); e.getResponseBody().write(data);
            }
        });server.start();
        try {
            var props=new QuantProperties(); props.getBinance().setTestnetUrl("http://127.0.0.1:"+server.getAddress().getPort());
            var gateway=new BinanceGatewayAdapter(props);
            var c=new ExchangeGateway.Credential("synthetic","synthetic","HMAC","TESTNET"); String side="LONG".equals(leg)?"SELL":"BUY";
            assertEquals(987L,gateway.placeProtectionOrder(new ExchangeGateway.ProtectionOrderRequest(c,"ENAUSDT",side,leg,"STOP_MARKET",null,new BigDecimal("0.1345"),"QHARD_whole",true,"MARK_PRICE",true)).orderId());
            assertEquals(988L,gateway.placeProtectionOrder(new ExchangeGateway.ProtectionOrderRequest(c,"ENAUSDT",side,leg,"STOP_MARKET",new BigDecimal("10032"),new BigDecimal("0.1334"),"QSTOP_quantity",true,"MARK_PRICE",false)).orderId());
            assertEquals(2,captured.size());
            assertTrue(captured.get(0).contains("closePosition=true")); assertFalse(captured.get(0).contains("quantity="));
            assertFalse(captured.get(1).contains("closePosition=true")); assertTrue(captured.get(1).contains("quantity=10032"));
            assertTrue(captured.stream().allMatch(w -> w.contains("positionSide="+leg)&&w.contains("workingType=MARK_PRICE")));
        } finally {server.stop(0);}
    }

    @ParameterizedTest
    @ValueSource(strings={"LIVE","PAPER","BOTH","wrongSide","quantity","FIRST_TP","CONTRACT_PRICE"})
    void refusesAnyOutOfScopeWholeLegRequestBeforeNetwork(String scenario) {
        var props=new QuantProperties(); props.getProtection().setTestnetWholeLegHardStopEnabled(!"disabled".equals(scenario));
        // Invalid localhost destinations deliberately ensure no real exchange can receive a request.
        props.getBinance().setTestnetUrl("http://127.0.0.1:1"); props.getBinance().setBaseUrl("http://127.0.0.1:1");
        var gateway=new BinanceGatewayAdapter(props);
        var credential=new ExchangeGateway.Credential("synthetic","synthetic","HMAC",scenario.equals("LIVE")||scenario.equals("PAPER")?scenario:"TESTNET");
        var request=new ExchangeGateway.ProtectionOrderRequest(credential,"ONDOUSDT",scenario.equals("wrongSide")?"BUY":"SELL",
            scenario.equals("BOTH")?"BOTH":"LONG",scenario.equals("FIRST_TP")?"TAKE_PROFIT_MARKET":"STOP_MARKET",
            scenario.equals("quantity")?BigDecimal.ONE:null,new BigDecimal("0.1634"),"QHARD_whole",true,
            scenario.equals("CONTRACT_PRICE")?"CONTRACT_PRICE":"MARK_PRICE",true);
        var ex=assertThrows(ExchangeTradingPort.OrderNotSentException.class,()->gateway.placeProtectionOrder(request));
        assertTrue(ex.getMessage().contains("TESTNET"));
    }
}
