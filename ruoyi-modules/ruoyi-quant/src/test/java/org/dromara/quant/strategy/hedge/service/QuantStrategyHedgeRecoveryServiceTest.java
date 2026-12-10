package org.dromara.quant.strategy.hedge.service;

import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.strategy.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("dev")
class QuantStrategyHedgeRecoveryServiceTest {

    private final QuantStrategyHedgeRoundMapper roundMapper = mock(QuantStrategyHedgeRoundMapper.class);
    private final QuantStrategyHedgeExecutionLinkService executionLink = mock(QuantStrategyHedgeExecutionLinkService.class);
    private final QuantStrategyHedgeRoundService roundService = mock(QuantStrategyHedgeRoundService.class);
    private final QuantStrategyHedgePositionLinkService positionLink = mock(QuantStrategyHedgePositionLinkService.class);
    private final QuantStrategyHedgeRecoveryService service =
        new QuantStrategyHedgeRecoveryService(roundMapper, executionLink, roundService, positionLink);

    @Test
    void recoveryRoundLookupMustUseTransactionalRowLock() throws Exception {
        String sql = String.join(" ", QuantStrategyHedgeRoundMapper.class
            .getDeclaredMethod("findByIdForUpdate", Long.class).getAnnotation(Select.class).value());

        assertTrue(sql.toUpperCase(java.util.Locale.ROOT).contains("FOR UPDATE"));
    }

    @Test
    void rejectsPartiallyFilledExchangeOrderWithoutAdvancingLegOrBindingPosition() {
        var before = round(4, "LONG", "UNKNOWN", null);
        when(roundMapper.findByIdForUpdate(10L)).thenReturn(before);
        when(executionLink.attachConfirmedOrder(10L, "LONG", 4))
            .thenReturn(execution("RECOVERED", "PARTIALLY_FILLED"));

        assertThrows(QuantStrategyHedgeRecoveryService.RecoveryConflictException.class,
            () -> service.recoverConfirmedOpenLeg(10L, "LONG"));

        verify(roundService, never()).updateLegStatus(anyLong(), anyString(), anyString(), anyInt());
        verify(roundMapper, never()).recoverLongLegOpen(anyLong(), anyLong(), anyInt(), any());
        verify(positionLink, never()).attachConfirmedPosition(anyLong(), anyString(), anyInt());
    }

    @Test
    void recoveredUnknownLongLegMustPassExactTerminalExecutionAndPositionBinding() {
        var before = round(4, "LONG", "UNKNOWN", null);
        var linked = round(5, "LONG", "UNKNOWN", 88L);
        var opened = round(6, "LONG", "OPEN", 88L);
        when(roundMapper.findByIdForUpdate(10L)).thenReturn(before);
        when(roundMapper.selectById(10L)).thenReturn(linked, opened);
        when(executionLink.attachConfirmedOrder(10L, "LONG", 4)).thenReturn(execution("RECOVERED", "FILLED"));
        when(roundMapper.recoverLongLegOpen(eq(10L), eq(88L), eq(5), any(LocalDateTime.class))).thenReturn(1);

        service.recoverConfirmedOpenLeg(10L, "LONG");

        verify(roundMapper).recoverLongLegOpen(eq(10L), eq(88L), eq(5), any(LocalDateTime.class));
        verify(roundService, never()).updateLegStatus(anyLong(), anyString(), anyString(), anyInt());
        verify(roundMapper).findByIdForUpdate(10L);
        verify(positionLink).attachConfirmedPosition(10L, "LONG", 6);
    }

    @Test
    void recoveredAcceptedShortLegUsesNormalMonotonicTransitionBeforeBinding() {
        var before = round(4, "SHORT", "ACCEPTED", null);
        var linked = round(5, "SHORT", "ACCEPTED", 89L);
        var opened = round(6, "SHORT", "OPEN", 89L);
        when(roundMapper.findByIdForUpdate(10L)).thenReturn(before);
        when(roundMapper.selectById(10L)).thenReturn(linked, opened);
        var shortExecution = execution("RECOVERED", "CANCELED");
        shortExecution.setExchangeOrderId(89L);
        when(executionLink.attachConfirmedOrder(10L, "SHORT", 4)).thenReturn(shortExecution);

        service.recoverConfirmedOpenLeg(10L, "SHORT");

        verify(roundService).updateLegStatus(10L, "SHORT", "OPEN", 5);
        verify(roundMapper, never()).recoverShortLegOpen(anyLong(), anyLong(), anyInt(), any());
        verify(roundMapper).findByIdForUpdate(10L);
        verify(positionLink).attachConfirmedPosition(10L, "SHORT", 6);
    }

    @Test
    void alreadyOpenLegStillRunsIdempotentPositionBinding() {
        var opened = round(4, "LONG", "OPEN", 88L);
        when(roundMapper.findByIdForUpdate(10L)).thenReturn(opened);
        when(roundMapper.selectById(10L)).thenReturn(opened);
        when(executionLink.attachConfirmedOrder(10L, "LONG", 4)).thenReturn(execution("RECOVERED", "EXPIRED"));

        service.recoverConfirmedOpenLeg(10L, "LONG");

        verify(roundService, never()).updateLegStatus(anyLong(), anyString(), anyString(), anyInt());
        verify(roundMapper, never()).recoverLongLegOpen(anyLong(), anyLong(), anyInt(), any());
        verify(roundMapper).findByIdForUpdate(10L);
        verify(positionLink).attachConfirmedPosition(10L, "LONG", 4);
    }

    @Test
    void rejectsNonRecoveredOrNonTerminalExecutionWithoutAdvancingLeg() {
        var before = round(4, "LONG", "UNKNOWN", null);
        when(roundMapper.findByIdForUpdate(10L)).thenReturn(before);
        when(executionLink.attachConfirmedOrder(10L, "LONG", 4)).thenReturn(execution("CONFIRMED", "NEW"));

        assertThrows(QuantStrategyHedgeRecoveryService.RecoveryConflictException.class,
            () -> service.recoverConfirmedOpenLeg(10L, "LONG"));

        verify(roundMapper, never()).recoverLongLegOpen(anyLong(), anyLong(), anyInt(), any());
        verify(roundService, never()).updateLegStatus(anyLong(), anyString(), anyString(), anyInt());
        verify(positionLink, never()).attachConfirmedPosition(anyLong(), anyString(), anyInt());
    }

    private QuantStrategyHedgeRound round(int version, String legKey, String legStatus, Long orderId) {
        var round = new QuantStrategyHedgeRound();
        round.setId(10L);
        round.setCredentialId(3L);
        round.setStrategyId(2L);
        round.setInstanceId(1L);
        round.setSymbol("BTCUSDT");
        round.setVersion(version);
        round.setStatus("DEGRADED");
        round.setLongLegStatus("LONG".equals(legKey) ? legStatus : "FAILED");
        round.setLongOrderId("LONG".equals(legKey) ? orderId : null);
        round.setShortLegStatus("SHORT".equals(legKey) ? legStatus : "FAILED");
        round.setShortOrderId("SHORT".equals(legKey) ? orderId : null);
        return round;
    }

    private QuantExecutionRecord execution(String executionStatus, String exchangeStatus) {
        var execution = new QuantExecutionRecord();
        execution.setExchangeOrderId(88L);
        execution.setExecutionStatus(executionStatus);
        execution.setExchangeOrderStatus(exchangeStatus);
        return execution;
    }
}
