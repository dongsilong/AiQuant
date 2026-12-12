package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyManualCloseReservationServiceTest {
    private final QuantExecutionRecordMapper executionMapper = mock(QuantExecutionRecordMapper.class);
    private final QuantStrategyPositionStateMapper stateMapper = mock(QuantStrategyPositionStateMapper.class);
    private final StrategyManualCloseReservationService service =
        new StrategyManualCloseReservationService(executionMapper, stateMapper);

    @Test
    void persistsReservedExecutionAndAtomicallyMovesCurrentCycleToExitPending() {
        QuantStrategyPositionState state = openState();
        var eventPublisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        var reservationService = new StrategyManualCloseReservationService(executionMapper, stateMapper);
        reservationService.setEventPublisher(eventPublisher);
        when(executionMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(null);
        when(stateMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(state);
        when(executionMapper.insert(any(QuantExecutionRecord.class))).thenAnswer(invocation -> {
            QuantExecutionRecord record = invocation.getArgument(0);
            record.setId(91L);
            return 1;
        });
        when(stateMapper.reserveManualClose(eq(30L), eq(40L), eq("cycle-1"), eq(7),
            eq("manual-key"), anyString(), eq(new BigDecimal("0.4")), any())).thenReturn(1);

        QuantExecutionRecord record = reservationService.reserve(10L, 20L, 30L, "BTCUSDT",
            new BigDecimal("0.4"), "manual-key", 50L);

        assertEquals("RESERVED", record.getExecutionStatus());
        assertEquals(40L, record.getPositionId());
        assertEquals("cycle-1", record.getPositionCycleKey());
        assertEquals(new BigDecimal("0.4"), record.getTargetQuantity());
        assertEquals(50L, record.getRequestedBy());
        assertEquals(35, record.getClientOrderId().length());
        verify(eventPublisher).publishEvent(new StrategyManualCloseReservedEvent(91L));
        verify(stateMapper).reserveManualClose(eq(30L), eq(40L), eq("cycle-1"), eq(7),
            eq("manual-key"), eq(record.getClientOrderId()), eq(new BigDecimal("0.4")), any());
    }

    @Test
    void doesNotLeaveReservedExecutionWhenPositionStateCasFails() {
        when(executionMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(null);
        when(stateMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(openState());
        when(executionMapper.insert(any(QuantExecutionRecord.class))).thenReturn(1);
        when(stateMapper.reserveManualClose(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.reserve(10L, 20L, 30L, "BTCUSDT",
            new BigDecimal("0.4"), "manual-key", 50L));
    }

    @Test
    void returnsExistingIdenticalRequestWithoutReservingThePositionAgain() {
        QuantExecutionRecord existing = new QuantExecutionRecord();
        existing.setCredentialId(10L);
        existing.setStrategyId(20L);
        existing.setStrategyInstanceId(30L);
        existing.setOperationType("CLOSE");
        existing.setSymbol("BTCUSDT");
        existing.setTargetQuantity(new BigDecimal("0.4"));
        existing.setRequestedBy(50L);
        existing.setExecutionStatus("RESERVED");
        when(executionMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(existing);

        assertSame(existing, service.reserve(10L, 20L, 30L, "BTCUSDT",
            new BigDecimal("0.4"), "manual-key", 50L));
        verifyNoInteractions(stateMapper);
        verify(executionMapper, never()).insert(org.mockito.ArgumentMatchers.<QuantExecutionRecord>any());
    }

    private static QuantStrategyPositionState openState() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(30L);
        state.setPositionId(40L);
        state.setPositionCycleKey("cycle-1");
        state.setStatus("OPEN");
        state.setDirection("LONG");
        state.setPositionQty(new BigDecimal("1.0"));
        state.setVersion(7);
        state.setRecoveryRequired(false);
        state.setUnsafeRecovery(false);
        return state;
    }
}
