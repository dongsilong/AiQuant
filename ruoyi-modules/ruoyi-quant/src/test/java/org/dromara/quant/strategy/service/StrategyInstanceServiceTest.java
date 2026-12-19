package org.dromara.quant.strategy.service;

import org.dromara.common.core.exception.ServiceException;
import org.dromara.quant.runtime.StrategyRuntimeService;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.mapper.QuantStrategyAccountMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StrategyInstanceServiceTest {
    @Mock
    private QuantStrategyAccountMapper accountMapper;
    @Mock
    private QuantStrategySymbolMapper symbolMapper;
    @Mock
    private QuantStrategyInstanceMapper instanceMapper;
    @Mock
    private StrategyRuntimeService runtimeService;
    @InjectMocks
    private StrategyInstanceService service;

    @Test
    void deletionGuardRejectsInstancesWithUnresolvedPositionFacts() {
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        when(instanceMapper.selectList(any())).thenReturn(List.of(instance));
        when(runtimeService.hasUnresolvedPositionFacts(Set.of(10L), "kline_slope_rate", 20L)).thenReturn(true);

        assertThrows(ServiceException.class, () -> service.assertNoOpenPositionFacts(20L, "kline_slope_rate"));

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(runtimeService);
        order.verify(runtimeService).invalidateInstance(10L);
        order.verify(runtimeService).hasUnresolvedPositionFacts(Set.of(10L), "kline_slope_rate", 20L);
    }

    @Test
    void deletionGuardAllowsInstancesWithoutUnresolvedPositionFacts() {
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(10L);
        when(instanceMapper.selectList(any())).thenReturn(List.of(instance));
        when(runtimeService.hasUnresolvedPositionFacts(Set.of(10L), "kline_slope_rate", 20L)).thenReturn(false);

        assertDoesNotThrow(() -> service.assertNoOpenPositionFacts(20L, "kline_slope_rate"));

        verify(runtimeService).hasUnresolvedPositionFacts(Set.of(10L), "kline_slope_rate", 20L);
    }
}
