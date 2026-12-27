package org.dromara.quant.execution;

import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.execution.mapper.StrategyFillJournalMapper;
import org.dromara.quant.execution.spi.ExternalManualCloseEvidence;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExternalManualCloseEvidenceServiceTest {
    final TradeExecutionApplicationService execution=mock(TradeExecutionApplicationService.class);
    final ExchangeGateway gateway=mock(ExchangeGateway.class);
    final StrategyFillJournalMapper journal=mock(StrategyFillJournalMapper.class);
    final StrategyFillAllocationMapper allocations=mock(StrategyFillAllocationMapper.class);
    final QuantOrderMapper orders=mock(QuantOrderMapper.class);
    final JdbcTemplate jdbc=mock(JdbcTemplate.class);
    final ExternalManualCloseEvidenceService service=new ExternalManualCloseEvidenceService(execution,gateway,journal,allocations,orders,jdbc);
    final Instant opened=Instant.now().minusSeconds(120).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    final BigDecimal Q=new BigDecimal("10"), HALF=new BigDecimal("5"), price=new BigDecimal("100"), fee=new BigDecimal("0.05"), pnl=BigDecimal.ZERO;
    final ExternalManualCloseEvidence.Scope scope=new ExternalManualCloseEvidence.Scope(1L,2L,3L,4L,5L,"cycle-a","BTCUSDT","LONG",10L,opened,Q,HALF,"failed-key","failed-client");
    @Test
    void batchEvidenceReadsOnlyTheExactAccountSymbolAndTradeIds() throws Exception {
        var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
            "jdbc:h2:mem:manualProof;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var database = new JdbcTemplate(source);
        database.execute("CREATE TABLE quant_strategy_fill_journal (id BIGINT, credential_id BIGINT, symbol VARCHAR(20), exchange_trade_id BIGINT)");
        database.execute("""
            CREATE TABLE quant_strategy_fill_allocation (
              credential_id BIGINT, symbol VARCHAR(20), exchange_trade_id BIGINT, strategy_id BIGINT,
              strategy_instance_id BIGINT, exchange_order_id BIGINT, allocated_qty DECIMAL, allocated_price DECIMAL,
              allocated_fee DECIMAL, allocated_fee_asset VARCHAR(10), realized_pnl DECIMAL, side VARCHAR(10),
              position_side VARCHAR(10), fill_role VARCHAR(10), position_cycle_key VARCHAR(40), trade_time TIMESTAMP)
            """);
        database.execute("""
            INSERT INTO quant_strategy_fill_journal VALUES
            (1,1,'BTCUSDT',11),(2,1,'BTCUSDT',12),(3,2,'BTCUSDT',11),(4,1,'ETHUSDT',12),(5,1,'BTCUSDT',13)
            """);
        database.execute("""
            INSERT INTO quant_strategy_fill_allocation(credential_id,symbol,exchange_trade_id)
            SELECT credential_id,symbol,exchange_trade_id FROM quant_strategy_fill_journal
            """);
        var factory = new org.mybatis.spring.SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setMapperLocations(new org.springframework.core.io.ClassPathResource("mapper/quant/StrategyFillJournalMapper.xml"),
            new org.springframework.core.io.ClassPathResource("mapper/quant/StrategyFillAllocationMapper.xml"));
        try (var session = factory.getObject().openSession()) {
            var ids = List.of(12L, 11L);
            var journalRows = session.getMapper(StrategyFillJournalMapper.class).selectByTradeIds(1L, "BTCUSDT", ids);
            var allocationRows = session.getMapper(StrategyFillAllocationMapper.class).getAllocations(1L, "BTCUSDT", ids);
            assertEquals(List.of(11L,12L), journalRows.stream().map(StrategyFillJournalRecord::getExchangeTradeId).sorted().toList());
            assertEquals(List.of(11L,12L), allocationRows.stream().map(row -> (Long) row.get("exchange_trade_id")).sorted().toList());
        }
    }

    ExchangeGateway.TradeSnapshot fill(long id,long order,String side,BigDecimal qty,Instant time) {
        return new ExchangeGateway.TradeSnapshot("BTCUSDT",id,order,side,qty,price,fee,pnl,time,"USDT","LONG");
    }
    StrategyFillJournalRecord raw(ExchangeGateway.TradeSnapshot f,String status) {
        var r=new StrategyFillJournalRecord();r.setCredentialId(1L);r.setSymbol(f.symbol());r.setExchangeTradeId(f.tradeId());r.setExchangeOrderId(f.orderId());
        r.setSide(f.side());r.setPositionSide(f.positionSide());r.setQuantity(f.quantity());r.setPrice(f.price());r.setCommission(f.commission());
        r.setCommissionAsset(f.commissionAsset());r.setRealizedPnl(f.realizedPnl());r.setTradeTime(LocalDateTime.ofInstant(f.time(),ZoneOffset.UTC));r.setAttributionStatus(status);return r;
    }
    Map<String,Object> allocation(ExchangeGateway.TradeSnapshot f,String role) {
        var a=new HashMap<String,Object>();a.put("exchange_trade_id",f.tradeId());a.put("strategy_id",2L);a.put("strategy_instance_id",3L);a.put("exchange_order_id",f.orderId());a.put("position_side","LONG");
        a.put("side",f.side());a.put("fill_role",role);a.put("position_cycle_key","cycle-a");a.put("allocated_qty",f.quantity());a.put("allocated_price",price);
        a.put("allocated_fee",fee);a.put("allocated_fee_asset","USDT");a.put("realized_pnl",pnl);return a;
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"safe","live","bad-owner","partial","more-trades","unknown-manual","not-reduce","venue-open","active-local","pre-dispatch-intent","bad-order","incomplete-order-history","new-fill-after-flat","missing-complete-fill"})
    void completeCycleProofDoesNotAttributeManualOrdersToStrategy(String scenario) {
        var cred=new ExchangeGateway.Credential("test","test","HMAC","live".equals(scenario)?"LIVE":"TESTNET");
        when(execution.requireExchangeCredential(1L)).thenReturn(cred);
        when(jdbc.queryForObject(anyString(),eq(Long.class),any(Object[].class))).thenAnswer(inv->"active-local".equals(scenario)||"pre-dispatch-intent".equals(scenario)&&inv.getArgument(0,String.class).contains("quant_strategy_pre_dispatch_intent")?1L:0L);
        var open=fill(11L,10L,"BUY",Q,opened);
        var close=fill(12L,20L,"SELL",HALF,opened.plusSeconds(10));
        var manual=fill(13L,30L,"SELL","partial".equals(scenario)?new BigDecimal("4"):HALF,opened.plusSeconds(30));
        var extra=fill(14L,40L,"BUY",BigDecimal.ONE,opened.plusSeconds(40));
        when(gateway.queryTrades(eq(cred),eq("BTCUSDT"),any())).thenReturn("more-trades".equals(scenario)?List.of(open,close,manual,extra):List.of(open,close,manual),
            "new-fill-after-flat".equals(scenario)?List.of(open,close,manual,extra):List.of(open,close,manual));
        var rows = new java.util.ArrayList<StrategyFillJournalRecord>();
        for(var f:List.of(open,close,manual,extra)){
            var row=raw(f,f==manual?"WAITING_ORDER":"ATTRIBUTED");
            if(f==manual && "unknown-manual".equals(scenario))row.setAttributionStatus("CONFLICT");
            rows.add(row);
            when(journal.selectByKeyForUpdate(1L,"BTCUSDT",f.tradeId())).thenReturn(row);
        }
        var a=allocation(open,"OPEN");if("bad-owner".equals(scenario))a.put("strategy_id",999L);
        when(journal.selectByTradeIds(eq(1L),eq("BTCUSDT"),anyCollection())).thenAnswer(call -> {
            java.util.Collection<Long> ids = call.getArgument(2);
            return rows.stream().filter(row -> ids.contains(row.getExchangeTradeId())).toList();
        });
        when(allocations.getAllocations(eq(1L),eq("BTCUSDT"),anyCollection())).thenReturn(List.of(a,allocation(close,"CLOSE")));
        when(allocations.getAllocationForUpdate(1L,"BTCUSDT",11L)).thenReturn(a);
        when(allocations.getAllocationForUpdate(1L,"BTCUSDT",12L)).thenReturn(allocation(close,"CLOSE"));
        when(allocations.summarizeHedgePositionCycleFills(1L,2L,3L,"BTCUSDT","LONG","cycle-a")).thenReturn(Map.of("open_qty",Q,"close_qty",HALF,"invalid_role_count",0L));
        var o=new QuantOrder();o.setCredentialId(1L);o.setSymbol("BTCUSDT");o.setExchangeOrderId(30L);o.setClientOrderId("terminal:abc");o.setIdempotencyKey("terminal:abc");
        o.setSide("SELL");o.setPositionSide("LONG");o.setStatus("FILLED");o.setOrderType("MARKET");o.setReduceOnly(true);o.setClosePosition(false);
        o.setOriginalQuantity(HALF);o.setExecutedQuantity(HALF);o.setExchangeCreatedAt(LocalDateTime.ofInstant(manual.time(),ZoneOffset.UTC));
        if("bad-order".equals(scenario))o.setStrategyId(2L);
        when(orders.selectOne(any())).thenReturn(o);
        when(gateway.queryOrder(eq(cred),eq("BTCUSDT"),eq(30L),isNull())).thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT",30L,"terminal:abc","SELL","MARKET","FILLED",BigDecimal.ZERO,HALF,HALF,manual.time(),price,"LONG",!"not-reduce".equals(scenario),manual.time(),false));
        when(gateway.queryTradesByOrderComplete(eq(cred),eq("BTCUSDT"),eq(30L),any())).thenReturn("incomplete-order-history".equals(scenario)?List.of():
            "missing-complete-fill".equals(scenario)?java.util.Collections.singletonList(null):List.of(manual));
        when(gateway.queryPositions(eq(cred),eq("BTCUSDT"))).thenReturn("venue-open".equals(scenario)?List.of(mock(ExchangeGateway.PositionSnapshot.class)):List.of());
        when(gateway.queryOrders(eq(cred),eq("BTCUSDT"))).thenReturn(List.of());when(gateway.queryProtectionOrders(eq(cred),eq("BTCUSDT"))).thenReturn(List.of());
        var proof=service.prove(scope);
        if ("safe".equals(scenario)) {
            assertNotNull(proof);assertEquals(List.of(13L),proof.externalTradeIds());
            assertFalse(service.record(proof)); // cannot write outside joint state/round transaction
            TransactionSynchronizationManager.setActualTransactionActive(true);
            try {
                when(jdbc.update(anyString(),any(Object[].class))).thenReturn(1);
                assertTrue(service.record(proof));
                verify(jdbc,times(1)).update(contains("attribution_status='EXTERNAL_CLOSE'"),any(Object[].class));
                when(journal.selectByKeyForUpdate(1L,"BTCUSDT",13L)).thenReturn(raw(manual,"EXTERNAL_CLOSE"));
                assertFalse(service.record(proof)); // immutable receipt, no second write
            } finally {TransactionSynchronizationManager.setActualTransactionActive(false);}
        } else assertNull(proof);
        verify(gateway,never()).placeOrder(any());verify(gateway,never()).cancelOrder(any());
        verify(gateway,never()).placeProtectionOrder(any());verify(gateway,never()).cancelProtectionOrder(any());
        verify(orders,never()).updateById(any(QuantOrder.class));
    }
}
