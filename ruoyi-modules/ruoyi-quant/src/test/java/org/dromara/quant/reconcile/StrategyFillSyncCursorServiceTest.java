package org.dromara.quant.reconcile;

import org.dromara.quant.reconcile.mapper.StrategyFillSyncCursorMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyFillSyncCursorServiceTest {
    private final StrategyFillSyncCursorMapper mapper = mock(StrategyFillSyncCursorMapper.class);
    private final StrategyFillSyncCursorService service = new StrategyFillSyncCursorService(mapper);
    private final LocalDateTime from = LocalDateTime.of(2026, 10, 10, 0, 0);
    private final LocalDateTime to = from.plusDays(6);

    @Test
    void completeHistoryRequiresTargetInsideBothPersistedIntervalBounds() {
        when(mapper.selectLastCompleteFrom(1L, "BTCUSDT")).thenReturn(from);
        when(mapper.selectLastCompleteTo(1L, "BTCUSDT")).thenReturn(to);

        assertTrue(service.isCompleteThrough(1L, " btcusdt ", from));
        assertTrue(service.isCompleteThrough(1L, "BTCUSDT", to));
        assertFalse(service.isCompleteThrough(1L, "BTCUSDT", from.minusNanos(1)));
        assertFalse(service.isCompleteThrough(1L, "BTCUSDT", to.plusNanos(1)));
    }

    @Test
    void legacyCursorWithoutIntervalStartCannotProveOlderHistory() {
        when(mapper.selectLastCompleteFrom(1L, "BTCUSDT")).thenReturn(null);
        when(mapper.selectLastCompleteTo(1L, "BTCUSDT")).thenReturn(to);

        assertFalse(service.isCompleteThrough(1L, "BTCUSDT", from));
    }

    @Test
    void insertsFirstCompleteIntervalWithItsActualStartAndEnd() {
        when(mapper.advanceIfContinuous(1L, "BTCUSDT", from, to)).thenReturn(0);
        when(mapper.selectLastCompleteTo(1L, "BTCUSDT")).thenReturn(null);
        when(mapper.insertCursor(1L, "BTCUSDT", from, to)).thenReturn(1);

        assertDoesNotThrow(() -> service.advanceInterval(1L, "BTCUSDT", from, to));

        verify(mapper).insertCursor(1L, "BTCUSDT", from, to);
    }

    @Test
    void concurrentFirstInsertFallsBackToContiguousUpdate() {
        when(mapper.advanceIfContinuous(1L, "BTCUSDT", from, to)).thenReturn(0, 1);
        when(mapper.selectLastCompleteTo(1L, "BTCUSDT")).thenReturn(null);
        when(mapper.insertCursor(1L, "BTCUSDT", from, to)).thenThrow(new DuplicateKeyException("concurrent insert"));

        assertDoesNotThrow(() -> service.advanceInterval(1L, "BTCUSDT", from, to));

        verify(mapper, times(2)).advanceIfContinuous(1L, "BTCUSDT", from, to);
    }

    @Test
    void refusesToBridgeAnUncollectedGap() {
        LocalDateTime gapStart = to.plusHours(1);
        LocalDateTime gapEnd = gapStart.plusDays(1);
        when(mapper.advanceIfContinuous(1L, "BTCUSDT", gapStart, gapEnd)).thenReturn(0);
        when(mapper.selectLastCompleteTo(1L, "BTCUSDT")).thenReturn(to);

        assertThrows(IllegalStateException.class,
            () -> service.advanceInterval(1L, "BTCUSDT", gapStart, gapEnd));

        verify(mapper, never()).insertCursor(anyLong(), anyString(), any(), any());
    }

    @Test
    void alreadyCoveredIntervalDoesNotRewindOrExpandCursor() {
        when(mapper.advanceIfContinuous(1L, "BTCUSDT", from, to)).thenReturn(0);
        when(mapper.selectLastCompleteTo(1L, "BTCUSDT")).thenReturn(to.plusHours(1));

        assertDoesNotThrow(() -> service.advanceInterval(1L, "BTCUSDT", from, to));

        verify(mapper, never()).insertCursor(anyLong(), anyString(), any(), any());
    }

    @Test
    void futureRepairRequiresExactCapturedValueAndCompleteInterval() {
        var end = LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(1);
        var future = end.plusHours(8);
        var start = end.minusDays(6);
        when(mapper.repairFuture(1L, "BTCUSDT", future, start, end)).thenReturn(1);
        assertDoesNotThrow(() -> service.repairFutureAfterCollection(1L, "BTCUSDT", future, start, end));
        when(mapper.repairFuture(1L, "BTCUSDT", future, start, end)).thenReturn(0);
        assertThrows(IllegalStateException.class,
            () -> service.repairFutureAfterCollection(1L, "BTCUSDT", future, start, end));
        assertThrows(IllegalStateException.class,
            () -> service.repairFutureAfterCollection(1L, "BTCUSDT", future, end, start));
        verify(mapper, never()).advanceIfContinuous(any(), any(), any(), any());
    }
}
