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
import java.util.List;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class TestnetRecoveredOpenTicketTest {
    @ParameterizedTest
    @ValueSource(strings={"valid","disabled","no-candidate","live","deleted","no-version","zero-version","zero-target","network-error","missing","partial","id","client-case","symbol","qty","origQty","wrong-side","both","no-avg","reduce-only","close-position","execution-state","cas-contended"})
    void onlyFreshExactFilledUnknownTicketMayReachAtomicCas(String scenario) {
        var mapper=mock(QuantExecutionRecordMapper.class);
        var credentials=mock(QuantCredentialMapper.class);
        var gateway=mock(ExchangeGateway.class);
        var records=mock(ExecutionRecordService.class);
        var ledger=mock(OrderLedgerService.class);
        var properties=new QuantProperties();
        properties.getReconcile().setEnabled(!"disabled".equals(scenario));
        var service=new ExecutionRecoveryService(mapper,credentials,gateway,records,ledger,properties);
        var e=new QuantExecutionRecord();
        e.setId(10L); e.setCredentialId(8L); e.setStrategyId(7L); e.setStrategyInstanceId(6L);
        e.setSymbol("FRAXUSDT"); e.setIdempotencyKey("key"); e.setClientOrderId("Client"); e.setExchangeOrderId(99L);
        e.setPositionCycleKey("cycle"); e.setTargetQuantity(BigDecimal.valueOf("zero-target".equals(scenario)?0:5105));
        e.setExecutionStatus("execution-state".equals(scenario)?"CONFIRMED":"RECOVERED");
        e.setExchangeOrderStatus("FILLED"); e.setOperationType("OPEN");
        when(mapper.strandedRecoveredTestnetOpenTickets()).thenReturn("no-candidate".equals(scenario)?List.of():List.of(e));
        var c=new QuantCredential(); c.setId(8L); c.setRunMode("live".equals(scenario)?"LIVE":"TESTNET");
        c.setDelFlag("deleted".equals(scenario)?1:0); c.setCredentialRuntimeVersion("no-version".equals(scenario)?null:"zero-version".equals(scenario)?0L:4L);
        when(credentials.selectById(8L)).thenReturn(c);
        var snapshot=new ExchangeGateway.OrderSnapshot("symbol".equals(scenario)?"ETHUSDT":"FRAXUSDT", "id".equals(scenario)?100L:99L,
            "client-case".equals(scenario)?"client":"Client", "wrong-side".equals(scenario)?"SELL":"BUY", "MARKET",
            "partial".equals(scenario)?"PARTIALLY_FILLED":"FILLED", BigDecimal.ZERO,
            BigDecimal.valueOf("origQty".equals(scenario)?5106:5105), BigDecimal.valueOf("qty".equals(scenario)?5104:5105),
            Instant.now(), "no-avg".equals(scenario)?null:new BigDecimal("0.3721"), "both".equals(scenario)?"BOTH":"LONG",
            "reduce-only".equals(scenario), Instant.now(), "close-position".equals(scenario));
        if ("network-error".equals(scenario)) when(gateway.queryOrder(any(),eq("FRAXUSDT"),eq(99L),eq("Client"))).thenThrow(new IllegalStateException("network"));
        else when(gateway.queryOrder(any(),eq("FRAXUSDT"),eq(99L),eq("Client"))).thenReturn("missing".equals(scenario)?null:snapshot);
        when(mapper.recoverUnknownTestnetOpenTicket(eq(e),eq(4L),eq("BUY"),eq("LONG"),eq("MARKET"),eq(BigDecimal.valueOf(5105)),eq(new BigDecimal("0.3721000000000000"))))
            .thenReturn("cas-contended".equals(scenario)?0:1);
        service.recoverStrandedUnknownTestnetTickets();
        verify(mapper,times("disabled".equals(scenario)?0:1)).strandedRecoveredTestnetOpenTickets();
        boolean noQuery=List.of("disabled","no-candidate","live","deleted","no-version","zero-version","zero-target","execution-state").contains(scenario);
        verify(gateway,times(noQuery?0:1)).queryOrder(any(),eq("FRAXUSDT"),eq(99L),eq("Client"));
        verify(mapper,times(List.of("valid","cas-contended").contains(scenario)?1:0)).recoverUnknownTestnetOpenTicket(eq(e),eq(4L),eq("BUY"),eq("LONG"),eq("MARKET"),eq(BigDecimal.valueOf(5105)),eq(new BigDecimal("0.3721000000000000")));
        verifyNoInteractions(records,ledger);
        verifyNoMoreInteractions(gateway);
    }
}
