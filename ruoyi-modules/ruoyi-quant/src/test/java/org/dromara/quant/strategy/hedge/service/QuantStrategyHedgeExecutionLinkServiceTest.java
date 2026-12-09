package org.dromara.quant.strategy.hedge.service;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.strategy.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("dev")
class QuantStrategyHedgeExecutionLinkServiceTest {

    private final QuantStrategyHedgeRoundMapper roundMapper = mock(QuantStrategyHedgeRoundMapper.class);
    private final ExecutionRecordService executionRecordService = mock(ExecutionRecordService.class);
    private final QuantStrategyHedgeExecutionLinkService service =
        new QuantStrategyHedgeExecutionLinkService(roundMapper, executionRecordService);

    @Test
    void attachesOnlyExactConfirmedLongExecutionOrder() {
        QuantStrategyHedgeRound round = round();
        QuantExecutionRecord execution = execution();
        when(roundMapper.selectById(10L)).thenReturn(round);
        when(executionRecordService.find(3L, "long-key")).thenReturn(execution);
        when(roundMapper.attachLongExecutionOrder(eq(10L), eq(88L), eq("long-key"), eq("client-long"), eq(4), any()))
            .thenReturn(1);

        assertDoesNotThrow(() -> service.attachConfirmedOrder(10L, "LONG", 4));
        verify(roundMapper).attachLongExecutionOrder(eq(10L), eq(88L), eq("long-key"), eq("client-long"), eq(4), any());
        verify(roundMapper, never()).attachShortExecutionOrder(any(), any(), any(), any(), any(), any());
    }

    @Test
    void rejectsExecutionRecordWithDifferentStrategyInstance() {
        QuantStrategyHedgeRound round = round();
        QuantExecutionRecord execution = execution();
        execution.setStrategyInstanceId(999L);
        when(roundMapper.selectById(10L)).thenReturn(round);
        when(executionRecordService.find(3L, "long-key")).thenReturn(execution);

        assertThrows(QuantStrategyHedgeExecutionLinkService.ExecutionLinkConflictException.class,
            () -> service.attachConfirmedOrder(10L, "LONG", 4));
        verify(roundMapper, never()).attachLongExecutionOrder(any(), any(), any(), any(), any(), any());
    }

    @Test
    void sameAlreadyLinkedOrderIsIdempotent() {
        QuantStrategyHedgeRound round = round();
        round.setLongOrderId(88L);
        when(roundMapper.selectById(10L)).thenReturn(round);
        when(executionRecordService.find(3L, "long-key")).thenReturn(execution());

        assertDoesNotThrow(() -> service.attachConfirmedOrder(10L, "LONG", 4));
        verify(roundMapper, never()).attachLongExecutionOrder(any(), any(), any(), any(), any(), any());
    }

    private QuantStrategyHedgeRound round() {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(10L);
        round.setCredentialId(3L);
        round.setStrategyId(2L);
        round.setInstanceId(1L);
        round.setSymbol("BTCUSDT");
        round.setVersion(4);
        round.setLongIdempotencyKey("long-key");
        round.setLongClientOrderId("client-long");
        round.setLongLegStatus("ACCEPTED");
        return round;
    }

    private QuantExecutionRecord execution() {
        QuantExecutionRecord execution = new QuantExecutionRecord();
        execution.setCredentialId(3L);
        execution.setStrategyId(2L);
        execution.setStrategyInstanceId(1L);
        execution.setSymbol("BTCUSDT");
        execution.setOperationType("OPEN");
        execution.setIdempotencyKey("long-key");
        execution.setClientOrderId("client-long");
        execution.setExchangeOrderId(88L);
        execution.setExecutionStatus("CONFIRMED");
        return execution;
    }
}