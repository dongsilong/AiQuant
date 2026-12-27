package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DualHedgeProtectionPositionResolverTest {

    private final QuantStrategyHedgeRoundMapper roundMapper = mock(QuantStrategyHedgeRoundMapper.class);
    private final StrategyPositionStateService stateService = mock(StrategyPositionStateService.class);
    private final QuantPositionMapper positionMapper = mock(QuantPositionMapper.class);
    private final DualHedgeProtectionPositionResolver resolver =
        new DualHedgeProtectionPositionResolver(roundMapper, stateService, positionMapper);

    @Test
    void resolvesLongPositionAndCarriesItsExactCycleKey() {
        var round = round();
        var state = state("LONG", 101L, "long-cycle");
        var position = position("LONG");
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state);
        when(positionMapper.selectById(101L)).thenReturn(position);

        QuantPosition resolved = resolver.requirePosition(1L, "LONG");

        assertSame(position, resolved);
        assertEquals("long-cycle", resolved.getProtectionCycleKey());
        assertEquals(3, resolved.getProtectionPolicyVersion());
        assertEquals(10, resolved.getLeverage());
        verify(positionMapper).selectById(101L);
    }

    @Test
    void resolvesShortLegIndependently() {
        var round = round();
        round.setLongLegStatus("OPEN");
        round.setLongPositionId(101L);
        round.setShortLegStatus("OPEN");
        round.setShortPositionId(102L);
        var state = state("SHORT", 102L, "short-cycle");
        var position = position("SHORT");
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "SHORT")).thenReturn(state);
        when(positionMapper.selectById(102L)).thenReturn(position);

        QuantPosition resolved = resolver.requirePosition(1L, "SHORT");

        assertEquals("SHORT", resolved.getPositionSide());
        assertEquals("short-cycle", resolved.getProtectionCycleKey());
        verify(stateService).findByInstanceForUpdate(2L, "SHORT");
    }

    @Test
    void rejectsMissingRoundPositionBindingBeforeReadingPosition() {
        var round = round();
        round.setLongPositionId(null);
        when(roundMapper.selectById(1L)).thenReturn(round);

        var failure = assertThrows(DualHedgeProtectionPositionResolver.PositionConflictException.class,
            () -> resolver.requirePosition(1L, "LONG"));
        assertEquals(3L, failure.credentialId());
        assertNull(failure.positionId());
        assertEquals("BTCUSDT", failure.symbol());
        verifyNoInteractions(stateService, positionMapper);
    }

    @Test
    void rejectsRecoveryRequiredPositionState() {
        when(roundMapper.selectById(1L)).thenReturn(round());
        var state = state("LONG", 101L, "long-cycle");
        state.setProtectionRecoveryRequired(true);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state);

        assertThrows(DualHedgeProtectionPositionResolver.PositionConflictException.class,
            () -> resolver.requirePosition(1L, "LONG"));
        verifyNoInteractions(positionMapper);
    }

    @Test
    void recoveryResolverAllowsProtectionRecoveryButRejectsUnsafeRecovery() {
        when(roundMapper.selectById(1L)).thenReturn(round());
        var state = state("LONG", 101L, "long-cycle");
        state.setProtectionRecoveryRequired(true);
        state.setRecoveryRequired(true);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state);
        when(positionMapper.selectById(101L)).thenReturn(position("LONG"));

        assertNotNull(resolver.requireProtectionPositionForRecovery(1L, "LONG"));

        state.setProtectionUnsafeRecovery(true);
        state.setUnsafeRecovery(true);
        assertThrows(DualHedgeProtectionPositionResolver.PositionConflictException.class,
            () -> resolver.requireProtectionPositionForRecovery(1L, "LONG"));
    }

    @Test
    void initializesMissingFrozenMarginLossRatioForConfirmedOpenPosition() {
        when(roundMapper.selectById(1L)).thenReturn(round());
        var state = state("LONG", 101L, "long-cycle");
        state.setFrozenStopLossRatio(null);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state);
        when(positionMapper.selectById(101L)).thenReturn(position("LONG"));

        DualHedgeProtectionPositionResolver.ProtectionPosition resolved =
            resolver.requireProtectionPosition(1L, "LONG");

        assertNotNull(resolved);
        assertEquals(new BigDecimal("0.03"), resolved.marginLossRatio());
        assertSame(state, resolved.state());
        assertNotNull(resolved.position());
        verify(stateService).save(state);
    }

    @Test
    void rejectsMismatchedCredentialSymbolOrPositionSide() {
        when(roundMapper.selectById(1L)).thenReturn(round());
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state("LONG", 101L, "long-cycle"));
        var wrongCredential = position("LONG");
        wrongCredential.setCredentialId(999L);
        when(positionMapper.selectById(101L)).thenReturn(wrongCredential);

        assertThrows(DualHedgeProtectionPositionResolver.PositionConflictException.class,
            () -> resolver.requirePosition(1L, "LONG"));

        var wrongSide = position("SHORT");
        when(positionMapper.selectById(101L)).thenReturn(wrongSide);
        assertThrows(DualHedgeProtectionPositionResolver.PositionConflictException.class,
            () -> resolver.requirePosition(1L, "LONG"));
    }

    @Test
    void settledFirstTakeProfitQuantityMismatchRequiresFreshSnapshotWithoutAcceptingStalePosition() {
        when(roundMapper.selectById(1L)).thenReturn(round());
        var state = state("LONG", 101L, "long-cycle");
        state.setFirstTakeProfitTriggered(true);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state);
        var stale = position("LONG");
        stale.setQuantity(state.getPositionQty().multiply(BigDecimal.valueOf(2)));
        when(positionMapper.selectById(101L)).thenReturn(stale);

        var pending = assertThrows(DualHedgeProtectionPositionResolver.RemainingQuantityNotConfirmedException.class,
            () -> resolver.requireProtectionPositionForRecovery(1L, "LONG"));
        assertEquals(state.getPositionQty(), pending.expectedQuantity());
        assertEquals(101L, pending.positionId());
        assertEquals("long-cycle", pending.positionCycleKey());
        stale.setCredentialId(999L);
        assertThrowsExactly(DualHedgeProtectionPositionResolver.PositionConflictException.class,
            () -> resolver.requireProtectionPositionForRecovery(1L, "LONG"));
    }

    @Test
    void unsettledReductionOnlyRequestsExactEvidenceAfterIdentityChecks() {
        when(roundMapper.selectById(1L)).thenReturn(round());
        var state = state("LONG", 101L, "long-cycle");
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state);
        var reduced = position("LONG"); reduced.setQuantity(new BigDecimal("0.5"));
        when(positionMapper.selectById(101L)).thenReturn(reduced);
        var pending = assertThrows(DualHedgeProtectionPositionResolver.UnsettledReductionException.class,
            () -> resolver.requireProtectionPositionForRecovery(1L, "LONG"));
        assertEquals("long-cycle", pending.positionCycleKey());
        assertEquals(101L, pending.positionId());
        assertThrowsExactly(DualHedgeProtectionPositionResolver.PositionConflictException.class,
            () -> resolver.requireProtectionPosition(1L, "LONG"));
        reduced.setCredentialId(999L);
        assertThrowsExactly(DualHedgeProtectionPositionResolver.PositionConflictException.class,
            () -> resolver.requireProtectionPositionForRecovery(1L, "LONG"));
        reduced.setCredentialId(3L); reduced.setQuantity(new BigDecimal("2"));
        assertThrowsExactly(DualHedgeProtectionPositionResolver.PositionConflictException.class,
            () -> resolver.requireProtectionPositionForRecovery(1L, "LONG"));
    }

    @Test
    void rejectsProtectionWhenLocalPositionQuantityHasNotCaughtUpWithSettledLegQuantity() {
        when(roundMapper.selectById(1L)).thenReturn(round());
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state("LONG", 101L, "long-cycle"));
        QuantPosition stalePosition = position("LONG");
        stalePosition.setQuantity(new BigDecimal("2.00"));
        when(positionMapper.selectById(101L)).thenReturn(stalePosition);

        assertThrows(DualHedgeProtectionPositionResolver.PositionConflictException.class,
            () -> resolver.requireProtectionPosition(1L, "LONG"));
    }

    private QuantStrategyHedgeRound round() {
        var round = new QuantStrategyHedgeRound();
        round.setId(1L);
        round.setInstanceId(2L);
        round.setCredentialId(3L);
        round.setSymbol("BTCUSDT");
        round.setLongLegStatus("OPEN");
        round.setLongPositionId(101L);
        return round;
    }

    private QuantStrategyPositionState state(String leg, Long positionId, String cycleKey) {
        var state = new QuantStrategyPositionState();
        state.setId(leg.equals("LONG") ? 21L : 22L);
        state.setInstanceId(2L);
        state.setLegKey(leg);
        state.setPositionId(positionId);
        state.setPositionCycleKey(cycleKey);
        state.setDirection(leg);
        state.setStatus("OPEN");
        state.setPositionQty(new BigDecimal("1.25"));
        state.setFrozenLeverage(10);
        state.setFrozenStopLossRatio(new BigDecimal("0.03"));
        return state;
    }

    private QuantPosition position(String side) {
        var position = new QuantPosition();
        position.setId("SHORT".equals(side) ? 102L : 101L);
        position.setCredentialId(3L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide(side);
        position.setQuantity(new BigDecimal("1.25"));
        position.setEntryPrice(new BigDecimal("60000"));
        return position;
    }
}
