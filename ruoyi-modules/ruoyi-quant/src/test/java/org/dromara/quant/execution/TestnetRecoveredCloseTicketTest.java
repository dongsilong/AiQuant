package org.dromara.quant.execution;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class TestnetRecoveredCloseTicketTest {
    @ParameterizedTest
    @ValueSource(strings={"short","long","boundary-60s","zero-duration","hedge-reduce-flag-false","disabled","no-candidate","live","deleted","no-version","zero-version","zero-target","missing-position","missing-cycle","network-error","missing","partial","id","client-case","symbol","qty","origQty","wrong-side","both","no-avg","close-position","limit","no-create","no-update","negative-time","over-60s","execution-state","operation","cas-contended"})
    void onlyFreshExactMarketCloseWithBoundedWindowMayReachAtomicCas(String scenario) {
        var mapper=mock(QuantExecutionRecordMapper.class); var credentials=mock(QuantCredentialMapper.class);
        var gateway=mock(ExchangeGateway.class); var records=mock(ExecutionRecordService.class); var ledger=mock(OrderLedgerService.class);
        var properties=new QuantProperties(); properties.getReconcile().setEnabled(!"disabled".equals(scenario));
        var service=new ExecutionRecoveryService(mapper,credentials,gateway,records,ledger,properties);
        var e=new QuantExecutionRecord(); e.setId(10L); e.setCredentialId(8L); e.setStrategyId(7L); e.setStrategyInstanceId(6L);
        e.setPositionId("missing-position".equals(scenario)?null:5L); e.setPositionCycleKey("missing-cycle".equals(scenario)?null:"cycle");
        e.setSymbol("FRAXUSDT"); e.setIdempotencyKey("key"); e.setClientOrderId("Client"); e.setExchangeOrderId(99L);
        e.setTargetQuantity(BigDecimal.valueOf("zero-target".equals(scenario)?0:4969)); e.setExecutionStatus("execution-state".equals(scenario)?"CONFIRMED":"RECOVERED");
        e.setExchangeOrderStatus("FILLED"); e.setOperationType("operation".equals(scenario)?"OPEN":"CLOSE");
        when(mapper.strandedRecoveredTestnetOpenTickets()).thenReturn(List.of());
        when(mapper.strandedRecoveredTestnetCloseTickets()).thenReturn("no-candidate".equals(scenario)?List.of():List.of(e));
        var c=new QuantCredential(); c.setId(8L); c.setRunMode("live".equals(scenario)?"LIVE":"TESTNET");
        c.setDelFlag("deleted".equals(scenario)?1:0); c.setCredentialRuntimeVersion("no-version".equals(scenario)?null:"zero-version".equals(scenario)?0L:4L);
        when(credentials.selectById(8L)).thenReturn(c);
        Instant create=Instant.parse("2026-12-26T09:39:16.967Z");
        Instant update=create.plusMillis(switch(scenario){case "boundary-60s" -> 60000; case "zero-duration" -> 0;case "negative-time" -> -1;case "over-60s" -> 60001;default -> 1;});
        String side="long".equals(scenario)?"SELL":"BUY", leg="long".equals(scenario)?"LONG":"SHORT";
        var snapshot=new ExchangeGateway.OrderSnapshot("symbol".equals(scenario)?"ETHUSDT":"FRAXUSDT", "id".equals(scenario)?100L:99L,
            "client-case".equals(scenario)?"client":"Client", "wrong-side".equals(scenario)?"SELL":side, "limit".equals(scenario)?"LIMIT":"MARKET",
            "partial".equals(scenario)?"PARTIALLY_FILLED":"FILLED", BigDecimal.ZERO,
            BigDecimal.valueOf("origQty".equals(scenario)?4970:4969), BigDecimal.valueOf("qty".equals(scenario)?4968:4969),
            "no-update".equals(scenario)?null:update, "no-avg".equals(scenario)?null:new BigDecimal("0.3823"), "both".equals(scenario)?"BOTH":leg,
            !"hedge-reduce-flag-false".equals(scenario), "no-create".equals(scenario)?null:create, "close-position".equals(scenario));
        if("network-error".equals(scenario))when(gateway.queryOrder(any(),eq("FRAXUSDT"),eq(99L),eq("Client"))).thenThrow(new IllegalStateException("network"));
        else when(gateway.queryOrder(any(),eq("FRAXUSDT"),eq(99L),eq("Client"))).thenReturn("missing".equals(scenario)?null:snapshot);
        when(mapper.recoverUnknownTestnetCloseTicket(eq(e),eq(4L),eq(side),eq(leg),eq(BigDecimal.valueOf(4969)),eq(new BigDecimal("0.3823000000000000")),
            eq(LocalDateTime.ofInstant(create,ZoneOffset.UTC)),eq(LocalDateTime.ofInstant(update,ZoneOffset.UTC))))
            .thenReturn("cas-contended".equals(scenario)?0:1);
        service.recoverStrandedUnknownTestnetTickets();
        boolean noQuery=List.of("disabled","no-candidate","live","deleted","no-version","zero-version","zero-target","missing-position","missing-cycle","execution-state","operation").contains(scenario);
        verify(gateway,times(noQuery?0:1)).queryOrder(any(),eq("FRAXUSDT"),eq(99L),eq("Client"));
        boolean success=List.of("short","long","boundary-60s","zero-duration","hedge-reduce-flag-false","cas-contended").contains(scenario);
        verify(mapper,times(success?1:0)).recoverUnknownTestnetCloseTicket(eq(e),eq(4L),eq(side),eq(leg),eq(BigDecimal.valueOf(4969)),eq(new BigDecimal("0.3823000000000000")),
            eq(LocalDateTime.ofInstant(create,ZoneOffset.UTC)),eq(LocalDateTime.ofInstant(update,ZoneOffset.UTC)));
        verify(mapper,never()).recoverUnknownTestnetOpenTicket(any(),any(),any(),any(),any(),any(),any());
        verifyNoInteractions(records,ledger); verifyNoMoreInteractions(gateway);
    }
}
