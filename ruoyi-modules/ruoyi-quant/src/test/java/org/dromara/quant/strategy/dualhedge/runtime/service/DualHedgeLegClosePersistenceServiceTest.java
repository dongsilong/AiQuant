package org.dromara.quant.strategy.dualhedge.runtime.service;

import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class DualHedgeLegClosePersistenceServiceTest {
    private final QuantPositionMapper positionMapper = mock(QuantPositionMapper.class);
    private final StrategyHedgeRoundService roundService = mock(StrategyHedgeRoundService.class);
    private final StrategyPositionStateService stateService = mock(StrategyPositionStateService.class);
    private final DualHedgeLegClosePersistenceService service =
        new DualHedgeLegClosePersistenceService(positionMapper, roundService, stateService);

    @Test
    void persistsPositionRoundAndStrategyStateAsOneCloseTransition() {
        QuantStrategyPositionState state = state();
        QuantPosition position = position();
        when(positionMapper.updateById(position)).thenReturn(1);

        service.persistClosed(state, position);

        verify(positionMapper).updateById(argThat(item -> item.getQuantity().signum() == 0));
        verify(roundService).markLegClosed("round-1", "LONG");
        verify(stateService).markClosed(state);
        InOrder order = inOrder(positionMapper, roundService, stateService);
        order.verify(positionMapper).updateById(position);
        order.verify(roundService).markLegClosed("round-1", "LONG");
        order.verify(stateService).markClosed(state);
    }

    @Test
    void refusesMismatchedPositionCycleBeforeWritingAnyCloseState() {
        QuantStrategyPositionState state = state();
        state.setPositionCycleKey(DualHedgePositionCycleKey.of("previous-round", "LONG"));

        assertThrows(IllegalStateException.class, () -> service.persistClosed(state, position()));

        verifyNoInteractions(positionMapper, roundService, stateService);
    }

    @Test
    void refusesToAdvanceRoundWhenLocalPositionUpdateFails() {
        when(positionMapper.updateById(any(QuantPosition.class))).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.persistClosed(state(), position()));

        verifyNoInteractions(roundService, stateService);
    }

    private static QuantStrategyPositionState state() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(2L);
        state.setPositionId(201L);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setStrategyCycleKey("round-1");
        state.setPositionCycleKey(DualHedgePositionCycleKey.of("round-1", "LONG"));
        state.setPositionQty(new BigDecimal("2"));
        state.setStatus("OPEN");
        return state;
    }

    private static QuantPosition position() {
        QuantPosition position = new QuantPosition();
        position.setId(201L);
        position.setCredentialId(3L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        position.setQuantity(new BigDecimal("2"));
        return position;
    }
}
