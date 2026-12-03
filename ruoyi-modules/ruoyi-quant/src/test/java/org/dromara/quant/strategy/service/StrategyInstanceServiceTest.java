package org.dromara.quant.strategy.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.runtime.StrategyRuntimeService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.mapper.QuantStrategyAccountMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyInstanceServiceTest {
    private final QuantStrategyAccountMapper accountMapper = mock(QuantStrategyAccountMapper.class);
    private final QuantStrategySymbolMapper symbolMapper = mock(QuantStrategySymbolMapper.class);
    private final QuantStrategyInstanceMapper instanceMapper = mock(QuantStrategyInstanceMapper.class);
    private final StrategyRuntimeService runtimeService = mock(StrategyRuntimeService.class);
    private final StrategyPositionStateService positionStateService = mock(StrategyPositionStateService.class);
    private final ExecutionRecordService executionRecordService = mock(ExecutionRecordService.class);
    private final StrategyInstanceService service = new StrategyInstanceService(accountMapper, symbolMapper,
        instanceMapper, runtimeService, positionStateService, executionRecordService);

    @Test
    void unresolvedExecutionRecordBlocksStrategyRemovalBeforeInstanceLookup() {
        when(executionRecordService.hasUnresolvedForStrategy(5L)).thenReturn(true);

        assertThrows(org.dromara.common.core.exception.ServiceException.class,
            () -> service.assertNoUnresolvedPositions(5L));

        verify(runtimeService).assertNoUnresolvedPluginState(5L);
        verify(executionRecordService).hasUnresolvedForStrategy(5L);
        verifyNoInteractions(instanceMapper, positionStateService);
    }

    @Test
    void cleanExecutionAndNoInstancesAllowRemoval() {
        when(executionRecordService.hasUnresolvedForStrategy(5L)).thenReturn(false);
        when(instanceMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());

        assertDoesNotThrow(() -> service.assertNoUnresolvedPositions(5L));

        verify(positionStateService, never()).findUnclosedAllLegs();
        verify(positionStateService, never()).findClosedProtectionCleanupPendingAllLegs();
    }

    @Test
    void closedPositionWithPendingProtectionCleanupBlocksStrategyRemoval() {
        when(executionRecordService.hasUnresolvedForStrategy(5L)).thenReturn(false);
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(9L);
        when(instanceMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(instance));
        QuantStrategyPositionState cleanupPending = new QuantStrategyPositionState();
        cleanupPending.setInstanceId(9L);
        when(positionStateService.findUnclosedAllLegs()).thenReturn(List.of());
        when(positionStateService.findClosedProtectionCleanupPendingAllLegs()).thenReturn(List.of(cleanupPending));

        assertThrows(org.dromara.common.core.exception.ServiceException.class,
            () -> service.assertNoUnresolvedPositions(5L));
    }

    @Test
    void unresolvedPositionStateBlocksStrategyRemoval() {
        when(executionRecordService.hasUnresolvedForStrategy(5L)).thenReturn(false);
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(9L);
        when(instanceMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(instance));
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(9L);
        when(positionStateService.findUnclosedAllLegs()).thenReturn(List.of(state));
        when(positionStateService.findClosedProtectionCleanupPendingAllLegs()).thenReturn(List.of());

        assertThrows(org.dromara.common.core.exception.ServiceException.class,
            () -> service.assertNoUnresolvedPositions(5L));
    }
}
