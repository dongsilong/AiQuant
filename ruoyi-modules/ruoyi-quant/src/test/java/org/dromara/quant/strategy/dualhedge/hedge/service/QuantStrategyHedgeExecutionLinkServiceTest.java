package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.function.Consumer;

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
    void mapperOrderLinksRequireExactLegIdentityAndExpectedVersion() throws Exception {
        String longSql = String.join(" ", QuantStrategyHedgeRoundMapper.class
            .getDeclaredMethod("attachLongExecutionOrder", Long.class, Long.class, String.class, String.class,
                Integer.class, LocalDateTime.class).getAnnotation(Update.class).value());
        String shortSql = String.join(" ", QuantStrategyHedgeRoundMapper.class
            .getDeclaredMethod("attachShortExecutionOrder", Long.class, Long.class, String.class, String.class,
                Integer.class, LocalDateTime.class).getAnnotation(Update.class).value());

        assertTrue(longSql.contains("version = #{expectedVersion}"));
        assertTrue(longSql.contains("long_idempotency_key = #{idempotencyKey}"));
        assertTrue(longSql.contains("long_client_order_id = #{clientOrderId}"));
        assertTrue(longSql.contains("long_order_id IS NULL"));
        assertTrue(shortSql.contains("version = #{expectedVersion}"));
        assertTrue(shortSql.contains("short_idempotency_key = #{idempotencyKey}"));
        assertTrue(shortSql.contains("short_client_order_id = #{clientOrderId}"));
        assertTrue(shortSql.contains("short_order_id IS NULL"));
    }

    @Test
    void attachesOnlyExactConfirmedLongExecutionOrder() {
        QuantStrategyHedgeRound round = round();
        when(roundMapper.selectById(10L)).thenReturn(round);
        when(executionRecordService.find(3L, "long-key")).thenReturn(execution());
        when(roundMapper.attachLongExecutionOrder(eq(10L), eq(88L), eq("long-key"), eq("client-long"), eq(4), any()))
            .thenReturn(1);

        assertDoesNotThrow(() -> service.attachConfirmedOrder(10L, "LONG", 4));
        verify(roundMapper).attachLongExecutionOrder(eq(10L), eq(88L), eq("long-key"), eq("client-long"), eq(4), any());
        verify(roundMapper, never()).attachShortExecutionOrder(any(), any(), any(), any(), any(), any());
    }

    @Test
    void rejectsEveryMismatchedExecutionIdentity() {
        assertRejected(execution -> execution.setCredentialId(999L));
        assertRejected(execution -> execution.setStrategyId(999L));
        assertRejected(execution -> execution.setStrategyInstanceId(999L));
        assertRejected(execution -> execution.setSymbol("ETHUSDT"));
        assertRejected(execution -> execution.setOperationType("CLOSE"));
        assertRejected(execution -> execution.setIdempotencyKey("other-key"));
        assertRejected(execution -> execution.setClientOrderId("other-client"));
    }

    @Test
    void rejectsUnknownOrUnconfirmedExecutionWithoutLinking() {
        assertRejected(execution -> execution.setExecutionStatus("UNKNOWN"));
        assertRejected(execution -> execution.setExecutionStatus("PENDING"));
        assertRejected(execution -> execution.setExecutionStatus("FAILED"));
        assertRejected(execution -> execution.setExchangeOrderId(null));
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

    @Test
    void rejectsDifferentOrderWhenLegAlreadyLinked() {
        QuantStrategyHedgeRound round = round();
        round.setLongOrderId(89L);
        when(roundMapper.selectById(10L)).thenReturn(round);
        when(executionRecordService.find(3L, "long-key")).thenReturn(execution());

        assertThrows(QuantStrategyHedgeExecutionLinkService.ExecutionLinkConflictException.class,
            () -> service.attachConfirmedOrder(10L, "LONG", 4));
        verify(roundMapper, never()).attachLongExecutionOrder(any(), any(), any(), any(), any(), any());
    }

    private void assertRejected(Consumer<QuantExecutionRecord> mutation) {
        QuantStrategyHedgeRound round = round();
        QuantExecutionRecord execution = execution();
        mutation.accept(execution);
        when(roundMapper.selectById(10L)).thenReturn(round);
        when(executionRecordService.find(3L, "long-key")).thenReturn(execution);

        assertThrows(QuantStrategyHedgeExecutionLinkService.ExecutionLinkConflictException.class,
            () -> service.attachConfirmedOrder(10L, "LONG", 4));
        verify(roundMapper, never()).attachLongExecutionOrder(any(), any(), any(), any(), any(), any());
        reset(roundMapper, executionRecordService);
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
