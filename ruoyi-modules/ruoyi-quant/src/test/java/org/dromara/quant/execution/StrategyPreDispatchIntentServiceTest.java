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
            2L, 3L, "OPEN", "LONG", "BUY", 1L, cycleKey)).thenReturn(1);

        service.recordTestnetOpenIntent(1L, 2L, 3L, "btcusdt", "idempotency-1",
            "client-1", "LONG", "BUY", cycleKey, 1L);

        verify(mapper).insertPreDispatchIntentWithCycle(1L, "BTCUSDT", "idempotency-1", "client-1",
            2L, 3L, "OPEN", "LONG", "BUY", 1L, cycleKey);
    }

    @Test
    void persistsTestnetCloseIntentAgainstExistingPositionCycle() {
        when(mapper.insertPreDispatchIntentWithCycle(1L, "BTCUSDT", "close-key", "close-client",
            2L, 3L, "CLOSE", "LONG", "SELL", 1L, "cycle-1")).thenReturn(1);

        service.recordTestnetStrategyOrderIntent(1L, 2L, 3L, "BTCUSDT", "close-key", "close-client",
            "CLOSE", "LONG", "SELL", true, "cycle-1", 1L);

        verify(mapper).insertPreDispatchIntentWithCycle(1L, "BTCUSDT", "close-key", "close-client",
            2L, 3L, "CLOSE", "LONG", "SELL", 1L, "cycle-1");
    }

    @Test
    void invalidCloseDirectionOrReduceOnlyFlagIsRejectedBeforeDatabaseWrite() {
        assertThrows(IllegalArgumentException.class, () -> service.recordTestnetStrategyOrderIntent(
            1L, 2L, 3L, "BTCUSDT", "close-key", "close-client", "CLOSE", "LONG", "BUY", true, "cycle-1", 1L));
        assertThrows(IllegalArgumentException.class, () -> service.recordTestnetStrategyOrderIntent(
            1L, 2L, 3L, "BTCUSDT", "close-key", "close-client", "CLOSE", "LONG", "SELL", false, "cycle-1", 1L));
        verifyNoInteractions(mapper);
    }

    @Test
    void invalidCycleOrDirectionIsRejectedBeforeDatabaseWrite() {
        assertThrows(IllegalArgumentException.class, () -> service.recordTestnetOpenIntent(
            1L, 2L, 3L, "BTCUSDT", "idempotency-1", "client-1", "LONG", "BUY", " ", 1L));
        assertThrows(IllegalArgumentException.class, () -> service.recordTestnetOpenIntent(
            1L, 2L, 3L, "BTCUSDT", "idempotency-1", "client-1", "LONG", "SELL", "cycle-1", 1L));
        assertThrows(IllegalArgumentException.class, () -> service.recordTestnetOpenIntent(
            1L, 2L, 3L, "BTCUSDT", " ", "client-1", "LONG", "BUY", "cycle-1", 1L));
        verifyNoInteractions(mapper);
    }

    @Test
    void rejectsMissingLeaseEpochBeforeDatabaseWrite() {
        assertThrows(IllegalArgumentException.class, () -> service.recordTestnetOpenIntent(
            1L, 2L, 3L, "BTCUSDT", "idempotency-1", "client-1", "LONG", "BUY", "cycle-1", 0L));
        verifyNoInteractions(mapper);
    }

    @Test
    void failedPreDispatchWritePreventsCallerFromProceeding() {
        String cycleKey = "cycle-1";
        when(mapper.insertPreDispatchIntentWithCycle(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
            .thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.recordTestnetOpenIntent(
            1L, 2L, 3L, "BTCUSDT", "idempotency-1", "client-1", "LONG", "BUY", cycleKey, 1L));
    }
}
