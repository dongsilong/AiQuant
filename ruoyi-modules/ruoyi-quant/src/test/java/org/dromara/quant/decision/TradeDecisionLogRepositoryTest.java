package org.dromara.quant.decision;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.dromara.quant.decision.mapper.TradeDecisionLogMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class TradeDecisionLogRepositoryTest {
    @Test
    void persistsStrategyExtensionContextAsJson() throws Exception {
        TradeDecisionLogMapper mapper = mock(TradeDecisionLogMapper.class);
        when(mapper.selectByEventKey(anyString())).thenReturn(List.of());
        when(mapper.selectCredentialInfo(any())).thenReturn(List.of());
        when(mapper.selectExecutionRecord(any(), any(), any(), any())).thenReturn(List.of());
        when(mapper.selectOrderForExecution(any(), any(), any())).thenReturn(List.of());
        when(mapper.selectProtectionForOrder(any(), any(), any(), any())).thenReturn(List.of());

        TradeDecisionLogRepository repository = new TradeDecisionLogRepository(mapper);
        DecisionLogEvent event = DecisionLogEvent.builder().recordType("ORDER").credentialId(7L)
            .symbol("BTCUSDT").orderId(123L).clientOrderId("client-123")
            .eventTime(Instant.parse("2026-12-03T10:00:00Z"))
            .strategyContext(Map.of("hedgeRoundKey", "round-1", "leg", "LONG", "positionSide", "LONG"))
            .build();

        repository.writeBatch(List.of(event));

        var row = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(mapper).insertLog(row.capture());
        var json = new ObjectMapper().readTree(row.getValue().get("strategyContext").toString());
        assertEquals("round-1", json.path("hedgeRoundKey").asText());
        assertEquals("LONG", json.path("positionSide").asText());
    }
}
