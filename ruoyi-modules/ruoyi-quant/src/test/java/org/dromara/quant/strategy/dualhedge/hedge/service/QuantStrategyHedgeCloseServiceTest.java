package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QuantStrategyHedgeCloseServiceTest {

    private final QuantStrategyHedgeRoundMapper roundMapper = mock(QuantStrategyHedgeRoundMapper.class);
    private final DualHedgePositionStateService stateService = mock(DualHedgePositionStateService.class);
    private final ExecutionRecordService executionRecordService = mock(ExecutionRecordService.class);
    private final StrategyPositionStateService positions = mock(StrategyPositionStateService.class);
    private final QuantStrategyHedgeCloseService service = new QuantStrategyHedgeCloseService(
        roundMapper, stateService, executionRecordService, positions);

    {
        when(executionRecordService.tryCreateReservedHedgeClose(anyLong(), anyLong(), anyLong(), anyString(),
            any(BigDecimal.class), anyString(), anyString(), anyLong(), anyString())).thenAnswer(invocation -> {
                QuantExecutionRecord record = new QuantExecutionRecord();
                record.setCredentialId(invocation.getArgument(0));
                record.setStrategyId(invocation.getArgument(1));
                record.setStrategyInstanceId(invocation.getArgument(2));
                record.setSymbol(invocation.getArgument(3));
                record.setTargetQuantity(invocation.getArgument(4));
                record.setIdempotencyKey(invocation.getArgument(5));
                record.setClientOrderId(invocation.getArgument(6));
                record.setPositionId(invocation.getArgument(7));
                record.setPositionCycleKey(invocation.getArgument(8));
                record.setOperationType("CLOSE");
                record.setExecutionStatus("RESERVED");
                return record;
            });
    }

    @Test
    void recognizesOnlyAnExistingFullCloseForTheSamePositionCycle() {
        var closing = round();
        closing.setStatus("CLOSING");
        closing.setLongLegStatus("CLOSING");
        var state = new QuantStrategyPositionState();
        state.setInstanceId(closing.getInstanceId());
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setPositionId(101L);
        state.setPositionCycleKey("cycle-a");
        state.setPositionQty(BigDecimal.ONE);
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("CLOSE");
        state.setPendingIdempotencyKey("market-close");
        state.setPendingClientOrderId("market-client");
        var record = new QuantExecutionRecord();
        record.setId(46L);
        record.setCredentialId(closing.getCredentialId());
        record.setStrategyId(closing.getStrategyId());
        record.setStrategyInstanceId(closing.getInstanceId());
        record.setSymbol(closing.getSymbol());
        record.setPositionId(101L);
        record.setPositionCycleKey("cycle-a");
        record.setOperationType("CLOSE");
        record.setIdempotencyKey("market-close");
        record.setClientOrderId("market-client");
        record.setExecutionStatus("RESERVED");
        record.setTargetQuantity(BigDecimal.ONE);
        when(roundMapper.selectById(1L)).thenReturn(closing);
        when(positions.findByInstance(closing.getInstanceId(), "LONG")).thenReturn(state);
        when(executionRecordService.find(closing.getCredentialId(), "market-close")).thenReturn(record);

        assertTrue(service.hasExistingFullClose(1L, "LONG", 101L, "cycle-a"));
        assertTrue(service.hasExistingReservedFullClose(1L, "LONG", 101L, "cycle-a"));
        assertFalse(service.hasExistingReservedFullClose(1L, "SHORT", 101L, "cycle-a"));
        assertFalse(service.hasExistingReservedFullClose(1L, "LONG", 101L, "old-cycle"));
        record.setExecutionStatus("UNKNOWN");
        assertTrue(service.hasExistingFullClose(1L, "LONG", 101L, "cycle-a"));
        assertFalse(service.hasExistingReservedFullClose(1L, "LONG", 101L, "cycle-a"));
        record.setExecutionStatus("RESERVED");
        record.setExchangeOrderId(987L);
        assertFalse(service.hasExistingReservedFullClose(1L, "LONG", 101L, "cycle-a"));
        record.setExchangeOrderId(null);
        state.setOtherUnsafeRecovery(true);
        assertFalse(service.hasExistingReservedFullClose(1L, "LONG", 101L, "cycle-a"));
        state.setOtherUnsafeRecovery(false);
        assertFalse(service.hasExistingFullClose(1L, "LONG", 101L, "old-cycle"));
        record.setTargetQuantity(new BigDecimal("0.5"));
        assertFalse(service.hasExistingReservedFullClose(1L, "LONG", 101L, "cycle-a"));
        assertFalse(service.hasExistingFullClose(1L, "LONG", 101L, "cycle-a"));
        verifyNoInteractions(stateService);
    }

    @Test
    void beginsLongCloseWithoutChangingShortLeg() {
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        service.setApplicationEventPublisher(publisher);
        var round = round();
        var closing = round();
        closing.setStatus("CLOSING");
        closing.setLongLegStatus("CLOSING");
        closing.setVersion(5);
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round);
        when(roundMapper.selectById(1L)).thenReturn(closing);
        when(roundMapper.beginLongLegClose(eq(1L), eq(101L), eq(4), any())).thenReturn(1);

        var result = service.beginLegClose(1L, "LONG", 101L, "long-cycle", new BigDecimal("0.5"),
            "close-long", "client-long", "CLOSE");

        verify(publisher).publishEvent(new QuantStrategyHedgeCloseService.HedgeCloseReserved(round.getInstanceId(), round.getId()));
        assertSame(closing, result);
        verify(stateService).reserveHedgeLegClose(2L, "LONG", 101L, "long-cycle", new BigDecimal("0.5"),
            "close-long", "client-long", "CLOSE");
        verify(roundMapper).beginLongLegClose(eq(1L), eq(101L), eq(4), any());
        verify(roundMapper, never()).beginShortLegClose(anyLong(), anyLong(), anyInt(), any());
    }

    @Test
    void beginsShortCloseWhenRoundIsAlreadyClosingForLongLeg() {
        var round = round();
        round.setStatus("CLOSING");
        round.setLongLegStatus("CLOSING");
        round.setVersion(5);
        var closing = round();
        closing.setStatus("CLOSING");
        closing.setShortLegStatus("CLOSING");
        closing.setVersion(6);
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round);
        when(roundMapper.selectById(1L)).thenReturn(closing);
        when(roundMapper.beginShortLegClose(eq(1L), eq(102L), eq(5), any())).thenReturn(1);

        var result = service.beginLegClose(1L, "SHORT", 102L, "short-cycle", BigDecimal.ONE,
            "close-short", "client-short", "CLOSE");

        assertSame(closing, result);
        verify(stateService).reserveHedgeLegClose(2L, "SHORT", 102L, "short-cycle", BigDecimal.ONE,
            "close-short", "client-short", "CLOSE");
        verify(roundMapper).beginShortLegClose(eq(1L), eq(102L), eq(5), any());
        verify(roundMapper, never()).beginLongLegClose(anyLong(), anyLong(), anyInt(), any());
    }

    @Test
    void sameLegCloseRetryReusesPendingIntentWithoutAdvancingRoundAgain() {
        var round = round();
        round.setStatus("CLOSING");
        round.setLongLegStatus("CLOSING");
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round);

        assertSame(round, service.beginLegClose(1L, "LONG", 101L, "long-cycle", BigDecimal.ONE,
            "close-long", "client-long"));

        verify(stateService).reserveHedgeLegClose(2L, "LONG", 101L, "long-cycle", BigDecimal.ONE,
            "close-long", "client-long", "CLOSE");
        verify(roundMapper, never()).beginLongLegClose(anyLong(), anyLong(), anyInt(), any());
        verify(roundMapper, never()).beginShortLegClose(anyLong(), anyLong(), anyInt(), any());
    }


    @Test
    void beginsFirstTakeProfitAsADistinctPendingAction() {
        var round = round();
        var closing = round();
        closing.setStatus("CLOSING");
        closing.setLongLegStatus("CLOSING");
        closing.setVersion(5);
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round);
        when(roundMapper.selectById(1L)).thenReturn(closing);
        when(roundMapper.beginLongLegClose(eq(1L), eq(101L), eq(4), any())).thenReturn(1);

        assertSame(closing, service.beginLegClose(1L, "LONG", 101L, "long-cycle", new BigDecimal("0.5"),
            "tp-long", "client-tp", "FIRST_TAKE_PROFIT"));

        verify(stateService).reserveHedgeLegClose(2L, "LONG", 101L, "long-cycle",
            new BigDecimal("0.5"), "tp-long", "client-tp", "FIRST_TAKE_PROFIT");
    }

    @Test
    void rejectsReusingPreviouslyConfirmedCloseIdentityAfterPartialSettlement() {
        var completed = new QuantExecutionRecord();
        completed.setCredentialId(3L);
        completed.setStrategyId(4L);
        completed.setStrategyInstanceId(2L);
        completed.setSymbol("BTCUSDT");
        completed.setTargetQuantity(new BigDecimal("0.5"));
        completed.setIdempotencyKey("close-long");
        completed.setClientOrderId("client-long");
        completed.setPositionId(101L);
        completed.setPositionCycleKey("long-cycle");
        completed.setOperationType("CLOSE");
        completed.setExecutionStatus("CONFIRMED");
        completed.setExchangeOrderId(900L);
        when(executionRecordService.tryCreateReservedHedgeClose(anyLong(), anyLong(), anyLong(), anyString(),
            any(BigDecimal.class), anyString(), anyString(), anyLong(), anyString())).thenReturn(null);
        when(executionRecordService.findForUpdate(3L, "close-long")).thenReturn(completed);
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round());

        assertThrows(IllegalStateException.class, () -> service.beginLegClose(1L, "LONG", 101L,
            "long-cycle", new BigDecimal("0.5"), "close-long", "client-long"));

        verifyNoInteractions(stateService);
        verify(roundMapper, never()).beginLongLegClose(anyLong(), anyLong(), anyInt(), any());
    }

    @Test
    void rejectsReusingPendingUnknownAndClaimedCloseReservations() {
        when(executionRecordService.tryCreateReservedHedgeClose(anyLong(), anyLong(), anyLong(), anyString(),
            any(BigDecimal.class), anyString(), anyString(), anyLong(), anyString())).thenReturn(null);
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round());

        for (String status : new String[] {"PENDING", "UNKNOWN", "RESERVED"}) {
            var existing = new QuantExecutionRecord();
            existing.setCredentialId(3L);
            existing.setStrategyId(4L);
            existing.setStrategyInstanceId(2L);
            existing.setSymbol("BTCUSDT");
            existing.setTargetQuantity(BigDecimal.ONE);
            existing.setIdempotencyKey("close-long");
            existing.setClientOrderId("client-long");
            existing.setPositionId(101L);
            existing.setPositionCycleKey("long-cycle");
            existing.setOperationType("CLOSE");
            existing.setExecutionStatus(status);
            if ("RESERVED".equals(status)) {
                existing.setClaimToken("active-claim");
                existing.setClaimUntil(LocalDateTime.now().plusMinutes(1));
            }
            when(executionRecordService.findForUpdate(3L, "close-long")).thenReturn(existing);

            assertThrows(IllegalStateException.class, () -> service.beginLegClose(1L, "LONG", 101L,
                "long-cycle", BigDecimal.ONE, "close-long", "client-long"));
        }

        verifyNoInteractions(stateService);
        verify(roundMapper, never()).beginLongLegClose(anyLong(), anyLong(), anyInt(), any());
        verify(roundMapper, never()).beginShortLegClose(anyLong(), anyLong(), anyInt(), any());
    }

    @Test
    void rejectsMismatchedPositionBeforeReservingClose() {
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round());

        assertThrows(IllegalStateException.class, () -> service.beginLegClose(1L, "SHORT", 101L, "long-cycle",
            BigDecimal.ONE, "close-short", "client-short"));

        verifyNoInteractions(stateService);
        verify(roundMapper, never()).beginLongLegClose(anyLong(), anyLong(), anyInt(), any());
        verify(roundMapper, never()).beginShortLegClose(anyLong(), anyLong(), anyInt(), any());
    }

    @Test
    void rejectsInvalidIdentityBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.beginLegClose(1L, "BOTH", 101L, "cycle",
            BigDecimal.ONE, "key", "client"));
        verifyNoInteractions(roundMapper, stateService);
    }

    @Test
    void mapperCloseTransitionsAreScopedToTheExactLegAndPosition() throws Exception {
        var longSql = MapperXmlTestSupport.statement("beginLongLegClose");
        var shortSql = MapperXmlTestSupport.statement("beginShortLegClose");

        assertTrue(longSql.contains("long_leg_status = 'CLOSING'"));
        assertTrue(longSql.contains("long_position_id = #{positionId}"));
        assertTrue(longSql.contains("long_leg_status = 'OPEN'"));
        assertTrue(longSql.contains("version = #{expectedVersion}"));
        assertTrue(shortSql.contains("short_leg_status = 'CLOSING'"));
        assertTrue(shortSql.contains("short_position_id = #{positionId}"));
        assertTrue(shortSql.contains("short_leg_status = 'OPEN'"));
        assertTrue(shortSql.contains("version = #{expectedVersion}"));
    }

    private QuantStrategyHedgeRound round() {
        var round = new QuantStrategyHedgeRound();
        round.setId(1L);
        round.setStrategyId(4L);
        round.setInstanceId(2L);
        round.setCredentialId(3L);
        round.setSymbol("BTCUSDT");
        round.setStatus("OPEN");
        round.setLongLegStatus("OPEN");
        round.setShortLegStatus("OPEN");
        round.setLongPositionId(101L);
        round.setShortPositionId(102L);
        round.setVersion(4);
        round.setUpdatedAt(LocalDateTime.now());
        return round;
    }
}
