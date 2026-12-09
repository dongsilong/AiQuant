package org.dromara.quant.strategy.hedge.service;

import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.ProtectionOrderService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DualHedgeProtectionCoordinatorTest {

    private final DualHedgeProtectionPositionResolver resolver = mock(DualHedgeProtectionPositionResolver.class);
    private final ProtectionOrderService protectionService = mock(ProtectionOrderService.class);
    private final DualHedgeProtectionCoordinator coordinator =
        new DualHedgeProtectionCoordinator(resolver, protectionService);

    @Test
    void reportsReadyOnlyAfterBothLegsAreConfirmedUsingTheirFrozenRatios() {
        var longPosition = position(11L, "LONG");
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPosition(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(longPosition, new BigDecimal("0.03")));
        when(resolver.requireProtectionPosition(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(shortPosition, new BigDecimal("0.04")));
        when(protectionService.isHardStopWorking(3L, longPosition)).thenReturn(true);
        when(protectionService.isHardStopWorking(3L, shortPosition)).thenReturn(true);

        var result = coordinator.ensureBothHardStops(1L, true);

        assertTrue(result.ready());
        assertTrue(result.longProtected());
        assertTrue(result.shortProtected());
        verify(protectionService).ensureMarginHardStop(3L, longPosition, new BigDecimal("0.03"), true);
        verify(protectionService).ensureMarginHardStop(3L, shortPosition, new BigDecimal("0.04"), true);
    }

    @Test
    void keepsRoundBlockedWhenLongProtectionIsNotConfirmed() {
        var longPosition = position(11L, "LONG");
        when(resolver.requireProtectionPosition(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(longPosition, new BigDecimal("0.03")));
        when(protectionService.isHardStopWorking(3L, longPosition)).thenReturn(false);

        assertThrows(IllegalStateException.class, () -> coordinator.ensureBothHardStops(1L, true));

        verify(protectionService).ensureMarginHardStop(3L, longPosition, new BigDecimal("0.03"), true);
        verify(resolver, never()).requireProtectionPosition(1L, "SHORT");
    }

    @Test
    void keepsRoundBlockedWhenShortProtectionIsNotConfirmed() {
        var longPosition = position(11L, "LONG");
        var shortPosition = position(12L, "SHORT");
        when(resolver.requireProtectionPosition(1L, "LONG")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(longPosition, new BigDecimal("0.03")));
        when(resolver.requireProtectionPosition(1L, "SHORT")).thenReturn(
            new DualHedgeProtectionPositionResolver.ProtectionPosition(shortPosition, new BigDecimal("0.04")));
        when(protectionService.isHardStopWorking(3L, longPosition)).thenReturn(true);
        when(protectionService.isHardStopWorking(3L, shortPosition)).thenReturn(false);

        assertThrows(IllegalStateException.class, () -> coordinator.ensureBothHardStops(1L, true));

        verify(protectionService).ensureMarginHardStop(3L, longPosition, new BigDecimal("0.03"), true);
        verify(protectionService).ensureMarginHardStop(3L, shortPosition, new BigDecimal("0.04"), true);
    }

    @Test
    void rejectsPaperModeAndMissingRoundBeforeResolvingPositions() {
        assertThrows(IllegalArgumentException.class, () -> coordinator.ensureBothHardStops(1L, false));
        assertThrows(IllegalArgumentException.class, () -> coordinator.ensureBothHardStops(null, true));
        verifyNoInteractions(resolver, protectionService);
    }

    private QuantPosition position(Long id, String side) {
        var position = new QuantPosition();
        position.setId(id);
        position.setCredentialId(3L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide(side);
        position.setQuantity(BigDecimal.ONE);
        position.setEntryPrice(new BigDecimal("60000"));
        position.setProtectionCycleKey(side.toLowerCase() + "-cycle");
        return position;
    }
}
