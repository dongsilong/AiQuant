package org.dromara.quant.execution;

import org.dromara.quant.execution.mapper.LiveOrderDispatchMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class StrategyPreDispatchIntentServiceTest {
    private final LiveOrderDispatchMapper mapper = mock(LiveOrderDispatchMapper.class);
    private final StrategyPreDispatchIntentService service = new StrategyPreDispatchIntentService(mapper);

    @Test
    void persistsTestnetLegCycleBeforeOrderDispatch() {
        String cycleKey = "cycle-1";
        when(mapper.insertPreDispatchIntentWithCycle(1L, "BTCUSDT", "idempotency-1", "client-1",
            2L, 3L, "OPEN", "LONG", "BUY", 0L, cycleKey)).thenReturn(1);

        service.recordTestnetOpenIntent(1L, 2L, 3L, "btcusdt", "idempotency-1",
            "client-1", "LONG", "BUY", cycleKey);

        verify(mapper).insertPreDispatchIntentWithCycle(1L, "BTCUSDT", "idempotency-1", "client-1",
            2L, 3L, "OPEN", "LONG", "BUY", 0L, cycleKey);
    }

    @Test
    void invalidCycleOrDirectionIsRejectedBeforeDatabaseWrite() {
        assertThrows(IllegalArgumentException.class, () -> service.recordTestnetOpenIntent(
            1L, 2L, 3L, "BTCUSDT", "idempotency-1", "client-1", "LONG", "BUY", " "));
        assertThrows(IllegalArgumentException.class, () -> service.recordTestnetOpenIntent(
            1L, 2L, 3L, "BTCUSDT", "idempotency-1", "client-1", "LONG", "SELL", "cycle-1"));
        assertThrows(IllegalArgumentException.class, () -> service.recordTestnetOpenIntent(
            1L, 2L, 3L, "BTCUSDT", " ", "client-1", "LONG", "BUY", "cycle-1"));
        verifyNoInteractions(mapper);
    }

    @Test
    void failedPreDispatchWritePreventsCallerFromProceeding() {
        String cycleKey = "cycle-1";
        when(mapper.insertPreDispatchIntentWithCycle(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
            .thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.recordTestnetOpenIntent(
            1L, 2L, 3L, "BTCUSDT", "idempotency-1", "client-1", "LONG", "BUY", cycleKey));
    }
}
