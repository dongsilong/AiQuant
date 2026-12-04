package org.dromara.quant.runtime;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RuntimeStrategyPositionProjectionAdapterTest {

    @Test
    void updatesFillProjectionOnlyAgainstTheRuntimeVersionReadBeforeTheWrite() {
        var mapper = mock(QuantStrategyPositionStateMapper.class);
        var state = new QuantStrategyPositionState();
        state.setVersion(7);
        when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(state);
        when(mapper.updateFillProjection(3L, "LONG", "cycle-1", BigDecimal.ONE, BigDecimal.TEN,
            BigDecimal.ZERO, 7)).thenReturn(1);
        var adapter = new RuntimeStrategyPositionProjectionAdapter(mapper);

        assertTrue(adapter.updateFillProjection(3L, "LONG", "cycle-1", BigDecimal.ONE, BigDecimal.TEN,
            BigDecimal.ZERO));
        verify(mapper).updateFillProjection(3L, "LONG", "cycle-1", BigDecimal.ONE, BigDecimal.TEN,
            BigDecimal.ZERO, 7);
    }

    @Test
    void rejectsFillProjectionWhenRuntimeVersionChangedAfterRead() {
        var mapper = mock(QuantStrategyPositionStateMapper.class);
        var state = new QuantStrategyPositionState();
        state.setVersion(7);
        when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(state);
        when(mapper.updateFillProjection(3L, "LONG", "cycle-1", BigDecimal.ONE, BigDecimal.TEN,
            BigDecimal.ZERO, 7)).thenReturn(0);
        var adapter = new RuntimeStrategyPositionProjectionAdapter(mapper);

        assertFalse(adapter.updateFillProjection(3L, "LONG", "cycle-1", BigDecimal.ONE, BigDecimal.TEN,
            BigDecimal.ZERO));
    }

    @Test
    void returnsLegacyCycleOnlyWhenRuntimeQuantityAndEntryPriceMatchHistory() {
        var mapper = mock(QuantStrategyPositionStateMapper.class);
        var state = new QuantStrategyPositionState();
        state.setPositionCycleKey("current-cycle");
        state.setStatus("OPEN");
        state.setPositionQty(BigDecimal.ONE);
        state.setEntryPrice(BigDecimal.TEN.setScale(16));
        when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(state);
        var adapter = new RuntimeStrategyPositionProjectionAdapter(mapper);

        assertEquals("current-cycle", adapter.currentCycleKey(3L, "SINGLE", BigDecimal.ONE, BigDecimal.TEN));
        assertNull(adapter.currentCycleKey(3L, "SINGLE", BigDecimal.valueOf(2), BigDecimal.TEN));
        assertNull(adapter.currentCycleKey(3L, "SINGLE", BigDecimal.ONE, new BigDecimal("10.01")));
    }

    @Test
    void returnsClosedCycleOnlyWhenRuntimeIsFlat() {
        var mapper = mock(QuantStrategyPositionStateMapper.class);
        var state = new QuantStrategyPositionState();
        state.setPositionCycleKey("closed-cycle");
        state.setStatus("CLOSED");
        state.setPositionQty(BigDecimal.ZERO);
        when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(state);
        var adapter = new RuntimeStrategyPositionProjectionAdapter(mapper);

        assertNull(adapter.currentCycleKey(3L, "SINGLE", BigDecimal.ZERO, null));
        assertTrue(adapter.isFlat(3L, "SINGLE"));
        assertNull(adapter.currentCycleKey(3L, "SINGLE", BigDecimal.ONE, BigDecimal.TEN));
    }
}
