package org.dromara.quant.reconcile;

import org.dromara.quant.reconcile.mapper.FinancialEventSyncCursorMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class FinancialEventSyncCursorServiceTest {
    private final FinancialEventSyncCursorMapper mapper = mock(FinancialEventSyncCursorMapper.class);
    private final FinancialEventSyncCursorService service = new FinancialEventSyncCursorService(mapper);
    private final LocalDateTime cursor = LocalDateTime.of(2026, 12, 8, 10, 0);

    @Test
    void advancesExistingCursorWithMonotonicUpdate() {
        when(mapper.advanceIfBehind(1L, cursor)).thenReturn(1);

        assertDoesNotThrow(() -> service.advance(1L, cursor));

        verify(mapper).advanceIfBehind(1L, cursor);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void insertsFirstCursorWhenNoRowExists() {
        when(mapper.advanceIfBehind(1L, cursor)).thenReturn(0);
        when(mapper.selectLastCompleteTo(1L)).thenReturn(null);
        when(mapper.insertCursor(1L, cursor)).thenReturn(1);

        assertDoesNotThrow(() -> service.advance(1L, cursor));

        verify(mapper).insertCursor(1L, cursor);
    }

    @Test
    void concurrentFirstInsertFallsBackToMonotonicUpdate() {
        when(mapper.advanceIfBehind(1L, cursor)).thenReturn(0, 1);
        when(mapper.selectLastCompleteTo(1L)).thenReturn(null);
        when(mapper.insertCursor(1L, cursor)).thenThrow(new DuplicateKeyException("concurrent insert"));

        assertDoesNotThrow(() -> service.advance(1L, cursor));

        verify(mapper, times(2)).advanceIfBehind(1L, cursor);
    }

    @Test
    void neverRewindsAnAlreadyNewerCursor() {
        when(mapper.advanceIfBehind(1L, cursor)).thenReturn(0);
        when(mapper.selectLastCompleteTo(1L)).thenReturn(cursor.plusMinutes(1));

        assertDoesNotThrow(() -> service.advance(1L, cursor));

        verify(mapper, never()).insertCursor(anyLong(), any());
        verify(mapper, times(1)).advanceIfBehind(1L, cursor);
    }

    @Test
    void failsClosedWhenCursorCannotBeInsertedOrAdvanced() {
        when(mapper.advanceIfBehind(1L, cursor)).thenReturn(0, 0);
        when(mapper.selectLastCompleteTo(1L)).thenReturn(null);
        when(mapper.insertCursor(1L, cursor)).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.advance(1L, cursor));
    }

    @Test
    void rejectsInvalidCredentialOrMissingWatermark() {
        assertThrows(IllegalArgumentException.class, () -> service.advance(0L, cursor));
        assertThrows(IllegalArgumentException.class, () -> service.advance(1L, null));
        verifyNoInteractions(mapper);
    }
}
