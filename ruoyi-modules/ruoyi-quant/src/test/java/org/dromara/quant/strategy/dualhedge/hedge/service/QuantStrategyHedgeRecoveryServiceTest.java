package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.ConfirmedOpenExecution;
import org.dromara.quant.execution.ConfirmedOpenPosition;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.strategy.dualhedge.DualHedgeRuntimeAdmissionFactsService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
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
    private final QuantStrategyMapper strategyMapper = mock(QuantStrategyMapper.class);
    private final StrategyTradeNotificationCapability notificationService = mock(StrategyTradeNotificationCapability.class);
    private final QuantStrategyHedgeRecoveryService service =
        new QuantStrategyHedgeRecoveryService(roundMapper, executionLink, roundService, positionLink, strategyMapper, notificationService);

    @Test
    void recoveryRoundLookupMustUseTransactionalRowLock() throws Exception {
        String sql = MapperXmlTestSupport.statement("findByIdForUpdate");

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
    void confirmedOpenPositionEnqueuesOneLogicalOpenNotification() {
        var before = round(4, "LONG", "OPEN", 88L);
        before.setLeverage(10);
        before.setMarginRatio(new BigDecimal("0.10"));
        when(roundMapper.findByIdForUpdate(10L)).thenReturn(before);
        when(roundMapper.selectById(10L)).thenReturn(before);
        when(executionLink.attachConfirmedOrder(10L, "LONG", 4)).thenReturn(execution("RECOVERED", "FILLED"));
        var confirmed = new ConfirmedOpenPosition(3L, 2L, 1L, 101L, "long-key", "BTCUSDT", "LONG",
            new BigDecimal("1.25"), new BigDecimal("100"), new BigDecimal("1.25"),
            new BigDecimal("100"), Instant.parse("2026-12-16T00:00:00Z"), 88L, "open-long-client",
            ConfirmedOpenExecution.Source.EXCHANGE_FILLED_ORDER);
        when(positionLink.attachConfirmedPosition(10L, "LONG", 4)).thenReturn(confirmed);
        when(strategyMapper.selectById(2L)).thenReturn(new QuantStrategy());

        service.recoverConfirmedOpenLeg(10L, "LONG");

        verify(notificationService).notifyOpen(confirmed, strategyMapper.selectById(2L), 3L, 10,
            new BigDecimal("0.10"), "双向策略15m斜率信号开仓");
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

    @Test
    void runtimeRecoveryOnlyAdvancesLegWithRecoveredTerminalExecution() {
        ExecutionRecordService executions = mock(ExecutionRecordService.class);
        QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
        QuantStrategyHedgeRecoveryService recovery = mock(QuantStrategyHedgeRecoveryService.class);
        DualHedgeProtectionCoordinator protection = mock(DualHedgeProtectionCoordinator.class);
        QuantStrategyHedgeCloseSettlementCoordinator closeSettlement = mock(QuantStrategyHedgeCloseSettlementCoordinator.class);
        DualHedgeRuntimeAdmissionFactsService admissionFacts = mock(DualHedgeRuntimeAdmissionFactsService.class);
        var round = round(0, "LONG", "UNKNOWN", null);
        round.setLongIdempotencyKey("long-key");
        round.setShortLegStatus("UNKNOWN");
        round.setShortIdempotencyKey("short-key");
        var recovered = execution("RECOVERED", "FILLED");
        var unknown = execution("UNKNOWN", "NEW");
        when(executions.find(3L, "long-key")).thenReturn(recovered);
        when(executions.find(3L, "short-key")).thenReturn(unknown);
        when(rounds.findUnfinishedByInstance(1L)).thenReturn(java.util.List.of(round));
        var expected = new DualHedgeRuntimeAdmissionFactsService.Inspection(
            1L, DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED,
            null, null, java.util.List.of(round), java.util.List.of(unknown));
        when(admissionFacts.inspect(1L)).thenReturn(expected);
        var coordinator = new DualHedgeRuntimeRecoveryCoordinator(
            executions, mock(StrategyPositionStateService.class), mock(QuantOrderMapper.class), rounds, recovery, mock(QuantStrategyHedgePositionLinkService.class), closeSettlement, protection, mock(DualHedgeCloseReservationConsumer.class),
            mock(DualHedgeProtectionCloseRecoveryService.class),
            mock(QuantStrategyHedgeOpeningCoordinator.class), admissionFacts);
        coordinator.setExecutionCapability(mock(StrategyRuntimeExecutionCapability.class));

        var actual = coordinator.recoverBeforeAdmission(1L);

        assertSame(expected, actual);
        verify(recovery).recoverConfirmedOpenLeg(10L, "LONG");
        verify(recovery, never()).recoverConfirmedOpenLeg(10L, "SHORT");
        verifyNoInteractions(protection);
    }

    @Test
    void runtimeRecoveryNeverResendsOrPromotesUnknownExecution() {
        ExecutionRecordService executions = mock(ExecutionRecordService.class);
        QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
        QuantStrategyHedgeRecoveryService recovery = mock(QuantStrategyHedgeRecoveryService.class);
        DualHedgeProtectionCoordinator protection = mock(DualHedgeProtectionCoordinator.class);
        QuantStrategyHedgeCloseSettlementCoordinator closeSettlement = mock(QuantStrategyHedgeCloseSettlementCoordinator.class);
        DualHedgeRuntimeAdmissionFactsService admissionFacts = mock(DualHedgeRuntimeAdmissionFactsService.class);
        var round = round(0, "LONG", "UNKNOWN", null);
        round.setLongIdempotencyKey("unknown-key");
        var unknown = execution("UNKNOWN", "NEW");
        when(executions.find(3L, "unknown-key")).thenReturn(unknown);
        when(rounds.findUnfinishedByInstance(1L)).thenReturn(java.util.List.of(round));
        var expected = new DualHedgeRuntimeAdmissionFactsService.Inspection(
            1L, DualHedgeRuntimeAdmissionFactsService.Classification.RECOVERY_REQUIRED,
            null, null, java.util.List.of(round), java.util.List.of(unknown));
        when(admissionFacts.inspect(1L)).thenReturn(expected);
        var coordinator = new DualHedgeRuntimeRecoveryCoordinator(
            executions, mock(StrategyPositionStateService.class), mock(QuantOrderMapper.class), rounds, recovery, mock(QuantStrategyHedgePositionLinkService.class), closeSettlement, protection, mock(DualHedgeCloseReservationConsumer.class),
            mock(DualHedgeProtectionCloseRecoveryService.class),
            mock(QuantStrategyHedgeOpeningCoordinator.class), admissionFacts);
        coordinator.setExecutionCapability(mock(StrategyRuntimeExecutionCapability.class));

        assertSame(expected, coordinator.recoverBeforeAdmission(1L));

        verify(recovery, never()).recoverConfirmedOpenLeg(anyLong(), anyString());
        verifyNoInteractions(protection);
    }

    @Test
    void runtimeRecoverySettlesOnlyClosingLegsBeforeReconcilingRemainingProtection() {
        ExecutionRecordService executions = mock(ExecutionRecordService.class);
        QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
        QuantStrategyHedgeRecoveryService recovery = mock(QuantStrategyHedgeRecoveryService.class);
        QuantStrategyHedgeCloseSettlementCoordinator closeSettlement =
            mock(QuantStrategyHedgeCloseSettlementCoordinator.class);
        DualHedgeProtectionCoordinator protection = mock(DualHedgeProtectionCoordinator.class);
        DualHedgeRuntimeAdmissionFactsService admissionFacts = mock(DualHedgeRuntimeAdmissionFactsService.class);
        var round = round(0, "LONG", "CLOSING", 88L);
        round.setStatus("CLOSING");
        round.setShortLegStatus("OPEN");
        when(rounds.findUnfinishedByInstance(1L)).thenReturn(java.util.List.of(round));
        when(rounds.findById(10L)).thenReturn(round);
        doThrow(new IllegalStateException("平仓成交事实尚未完整"))
            .when(closeSettlement).settle(10L, "LONG");
        var expected = new DualHedgeRuntimeAdmissionFactsService.Inspection(
            1L, DualHedgeRuntimeAdmissionFactsService.Classification.POSITION_MANAGEMENT_REQUIRED,
            null, null, java.util.List.of(round), java.util.List.of());
        when(admissionFacts.inspect(1L)).thenReturn(expected);
        var coordinator = new DualHedgeRuntimeRecoveryCoordinator(
            executions, mock(StrategyPositionStateService.class), mock(QuantOrderMapper.class), rounds, recovery, mock(QuantStrategyHedgePositionLinkService.class), closeSettlement, protection, mock(DualHedgeCloseReservationConsumer.class),
            mock(DualHedgeProtectionCloseRecoveryService.class),
            mock(QuantStrategyHedgeOpeningCoordinator.class), admissionFacts);
        coordinator.setExecutionCapability(mock(StrategyRuntimeExecutionCapability.class));

        assertSame(expected, coordinator.recoverBeforeAdmission(1L));

        verify(closeSettlement).settle(10L, "LONG");
        verify(closeSettlement, never()).settle(10L, "SHORT");
        verify(protection).reconcileExistingHardStop(10L, "SHORT");
        verify(protection, never()).reconcileExistingHardStop(10L, "LONG");
    }

    @Test
    void runtimeRecoveryRejectsMissingInstanceBeforeReadingFacts() {
        ExecutionRecordService executions = mock(ExecutionRecordService.class);
        QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
        QuantStrategyHedgeRecoveryService recovery = mock(QuantStrategyHedgeRecoveryService.class);
        DualHedgeProtectionCoordinator protection = mock(DualHedgeProtectionCoordinator.class);
        QuantStrategyHedgeCloseSettlementCoordinator closeSettlement = mock(QuantStrategyHedgeCloseSettlementCoordinator.class);
        DualHedgeRuntimeAdmissionFactsService admissionFacts = mock(DualHedgeRuntimeAdmissionFactsService.class);
        var coordinator = new DualHedgeRuntimeRecoveryCoordinator(
            executions, mock(StrategyPositionStateService.class), mock(QuantOrderMapper.class), rounds, recovery, mock(QuantStrategyHedgePositionLinkService.class), closeSettlement, protection, mock(DualHedgeCloseReservationConsumer.class),
            mock(DualHedgeProtectionCloseRecoveryService.class),
            mock(QuantStrategyHedgeOpeningCoordinator.class), admissionFacts);
        coordinator.setExecutionCapability(mock(StrategyRuntimeExecutionCapability.class));

        assertThrows(IllegalArgumentException.class, () -> coordinator.recoverBeforeAdmission(null));

        verifyNoInteractions(executions, rounds, recovery, protection, admissionFacts);
    }

    private QuantStrategyHedgeRound round(int version, String legKey, String legStatus, Long orderId) {
        var round = new QuantStrategyHedgeRound();
        round.setId(10L);
        round.setCredentialId(3L);
        round.setStrategyId(2L);
        round.setInstanceId(1L);
        round.setSymbol("BTCUSDT");
        round.setLeverage(10);
        round.setMarginRatio(new BigDecimal("0.10"));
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
