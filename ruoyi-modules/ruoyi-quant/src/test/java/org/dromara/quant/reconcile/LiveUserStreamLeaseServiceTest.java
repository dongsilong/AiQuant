package org.dromara.quant.reconcile;

import org.dromara.quant.reconcile.mapper.LiveUserStreamLeaseMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LiveUserStreamLeaseServiceTest {
    @Test
    void remainingLeaseTimeIsReadFromDatabaseMapper() {
        var mapper = mock(LiveUserStreamLeaseMapper.class);
        when(mapper.remainingMillis(7L)).thenReturn(11234L);
        var service = new LiveUserStreamLeaseService(mapper);

        assertEquals(11234L, service.remainingMillis(7L));
        verify(mapper).remainingMillis(7L);
    }

    @Test
    void reacquisitionWithSameProcessTokenReturnsNewEpochAndFencesPreviousOne() {
        var mapper = mock(LiveUserStreamLeaseMapper.class);
        when(mapper.acquireOrRenew(eq(7L), anyString(), eq(75))).thenReturn(1);
        when(mapper.currentEpoch(eq(7L), anyString())).thenReturn(12L, 13L);
        when(mapper.ownsEpoch(eq(7L), anyString(), anyLong())).thenReturn(1L);
        var service = new LiveUserStreamLeaseService(mapper);

        assertEquals(12L, service.acquire(7L, 75));
        assertTrue(service.owns(7L, 12L));
        assertEquals(13L, service.acquire(7L, 75));

        assertFalse(service.owns(7L, 12L));
        assertTrue(service.owns(7L, 13L));
        verify(mapper, times(2)).ensure(eq(7L), anyString(), eq(75));
    }
    @Test
    void currentLeaseOwnershipRequiresLocallyAcquiredEpoch() {
        var mapper = mock(LiveUserStreamLeaseMapper.class);
        var service = new LiveUserStreamLeaseService(mapper);

        assertFalse(service.ownsCurrentLease(7L));
        assertThrows(IllegalStateException.class, () -> service.lockCurrentEpoch(7L));
        verifyNoInteractions(mapper);
    }

    @Test
    void lockCurrentEpochRequiresDatabaseToConfirmExactUnexpiredEpoch() {
        var mapper = mock(LiveUserStreamLeaseMapper.class);
        when(mapper.acquireOrRenew(eq(7L), anyString(), eq(75))).thenReturn(1);
        when(mapper.currentEpoch(eq(7L), anyString())).thenReturn(12L);
        when(mapper.lockOwnedEpoch(eq(7L), anyString(), eq(12L))).thenReturn(12L, 12L);
        when(mapper.ownsEpochAfterLock(eq(7L), anyString(), eq(12L))).thenReturn(1L, 0L);
        var service = new LiveUserStreamLeaseService(mapper);

        assertEquals(12L, service.acquire(7L, 75));
        var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
            "jdbc:h2:mem:live_lease_" + java.util.UUID.randomUUID() + ";MODE=MySQL", "sa", "");
        var transaction = new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(source));
        assertThrows(IllegalStateException.class, () -> service.lockCurrentEpoch(7L));
        transaction.executeWithoutResult(status -> assertDoesNotThrow(() -> service.lockCurrentEpoch(7L)));
        transaction.executeWithoutResult(status -> assertThrows(IllegalStateException.class, () -> service.lockCurrentEpoch(7L)));
        verify(mapper, times(2)).ownsEpochAfterLock(eq(7L), anyString(), eq(12L));
    }

}
