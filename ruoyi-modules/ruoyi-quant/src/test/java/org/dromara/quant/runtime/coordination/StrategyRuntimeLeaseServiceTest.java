package org.dromara.quant.runtime.coordination;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLeaseMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyRuntimeLeaseServiceTest {
    private static final Long CREDENTIAL_RUNTIME_VERSION = 11L;

    @Test
    void leaseStatementsSeparateTradeAndComputeScopes() throws Exception {
        try (var input = getClass().getResourceAsStream("/mapper/quant/StrategyRuntimeLeaseMapper.xml")) {
            assertNotNull(input);
            String mapperXml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(mapperXml.contains("INSERT IGNORE"));
            assertTrue(mapperXml.contains("lease_type=#{leaseType} AND scope_strategy_id=#{scopeStrategyId}"));
            assertTrue(mapperXml.contains("i.strategy_id=#{scopeStrategyId}"));
            assertTrue(mapperXml.contains("i.status='RUNNING'"));
            assertTrue(mapperXml.contains("status='RUNNING'"));
            String currentEpochSql = mapperXml.substring(mapperXml.indexOf("<select id=\"currentEpoch\""));
            assertTrue(currentEpochSql.contains("lease_type=#{leaseType} AND scope_strategy_id=#{scopeStrategyId}"));
            assertTrue(currentEpochSql.contains("owner_token=#{ownerToken} AND lease_until>NOW() AND lease_epoch>0"));
            assertTrue(mapperXml.contains("lease_until=DATE_ADD(NOW(), INTERVAL #{leaseSeconds} SECOND)"));
            assertTrue(mapperXml.contains("lease_epoch=CASE WHEN owner_token<>#{ownerToken} OR lease_until<=NOW()"));
            assertTrue(mapperXml.contains("lease_epoch+1"));
            assertTrue(mapperXml.contains("lease_until=DATE_SUB"));
            assertTrue(mapperXml.contains("c.credential_runtime_version=#{credentialRuntimeVersion}"));
            assertTrue(mapperXml.contains("timeout=\"3\""));
        }
        var type = StrategyRuntimeLeaseMapper.class;
        assertEquals(Long.class, type.getMethod("acquireOrRenew", Long.class, Long.class, String.class, String.class,
            Long.class, String.class, int.class, Long.class).getParameterTypes()[7]);
        assertEquals(Long.class, type.getMethod("currentEpoch", Long.class, Long.class, String.class, String.class,
            Long.class, String.class, Long.class).getParameterTypes()[6]);
    }

    @Test
    void stoppedInstanceCannotPassEntryAdmissionButProtectionLeaseChecksRemainSeparate() {
        var mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.countRunningInstance(1L, 99L, 2L)).thenReturn(0L, 1L);

        assertThrows(IllegalStateException.class, () -> service.requireEntryEnabled(1L, 99L, 2L));
        service.requireEntryEnabled(1L, 99L, 2L);

        verify(mapper, times(2)).countRunningInstance(1L, 99L, 2L);
    }

    @Test
    void acquireOnlySucceedsWhenConditionalUpdateSucceeds() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.acquireOrRenew(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(), anyInt(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(1, 0);
        assertTrue(service.acquireOrRenew(1L, 2L, "btcusdt", CREDENTIAL_RUNTIME_VERSION));
        assertFalse(service.acquireOrRenew(1L, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION));
        verify(mapper, times(2)).ensureRow(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(), anyInt());
    }

    @Test
    void rejectedStartupReleasesOnlyItsOwnTradeEpoch() throws Exception {
        var mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        var valid = new StrategyRuntimeLeaseService.LeaseSnapshot(17L, System.nanoTime() + 1_000_000_000L);
        when(mapper.releaseUnstartedTrade(eq(1L), eq(2L), eq("BTCUSDT"), anyString(), eq(17L))).thenReturn(1);
        assertTrue(service.releaseUnstartedTrade(1L, 2L, "btcusdt", valid));
        assertFalse(service.releaseUnstartedTrade(1L, 2L, "BTCUSDT",
            new StrategyRuntimeLeaseService.LeaseSnapshot(16L, System.nanoTime() - 1L)));
        verify(mapper).releaseUnstartedTrade(eq(1L), eq(2L), eq("BTCUSDT"), anyString(), eq(17L));
        verify(mapper, never()).release(anyLong(), anyString(), anyString(), anyLong(), anyString());
        try (var input = getClass().getResourceAsStream("/mapper/quant/StrategyRuntimeLeaseMapper.xml")) {
            String xml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            String sql = xml.substring(xml.indexOf("<update id=\"releaseUnstartedTrade\""), xml.indexOf("<update id=\"release\""));
            assertTrue(sql.contains("instance_id=#{instanceId}"));
            assertTrue(sql.contains("owner_token=#{ownerToken} AND lease_epoch=#{epoch}"));
            assertTrue(sql.contains("lease_type='TRADE' AND scope_strategy_id=0"));
        }
    }

    @Test
    void databaseErrorFailsClosed() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        doThrow(new IllegalStateException("database timeout")).when(mapper).ensureRow(anyLong(), anyLong(), anyString(),
            anyString(), anyLong(), anyString(), anyInt());
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        assertFalse(service.acquireOrRenew(1L, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION));
        verify(mapper, never()).acquireOrRenew(anyLong(), anyLong(), anyString(), anyString(), anyLong(), anyString(),
            anyInt(), anyLong());
    }

    @Test
    void acquireOrRenewSnapshotReturnsVerifiedEpochWithConservativeExpiry() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.acquireOrRenew(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(), anyInt(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(1);
        when(mapper.currentEpoch(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(9L);

        long before = System.nanoTime();
        var snapshot = service.acquireOrRenewSnapshot(1L, 2L, "btcusdt", CREDENTIAL_RUNTIME_VERSION);
        assertNotNull(snapshot);
        long remainingNanos = snapshot.validUntilNanos() - System.nanoTime();

        assertEquals(9L, snapshot.epoch());
        assertTrue(snapshot.validUntilNanos() > before);
        assertTrue(remainingNanos > 0L);
        assertTrue(remainingNanos <= java.util.concurrent.TimeUnit.SECONDS.toNanos(28));
        verify(mapper).currentEpoch(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION));
    }

    @Test
    void acquireOrRenewSnapshotFailsClosedWhenEpochCannotBeVerified() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.acquireOrRenew(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(), anyInt(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(1);
        when(mapper.currentEpoch(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(null);

        assertNull(service.acquireOrRenewSnapshot(1L, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION));
    }

    @Test
    void finalOwnerCheckUsesSameTokenAndRejectsExpiredOrStolenLease() {
        var mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.currentEpoch(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(1L, 0L);
        service.requireCurrentOwner(1L, 2L, "btcusdt", CREDENTIAL_RUNTIME_VERSION);
        assertThrows(IllegalStateException.class,
            () -> service.requireCurrentOwner(1L, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION));
        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mapper, times(2)).currentEpoch(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L),
            captor.capture(), eq(CREDENTIAL_RUNTIME_VERSION));
        assertEquals(captor.getAllValues().get(0), captor.getAllValues().get(1));
    }

    @Test
    void finalOwnerCheckFailsClosedOnDatabaseTimeout() {
        var mapper = mock(StrategyRuntimeLeaseMapper.class);
        doThrow(new IllegalStateException("db unavailable")).when(mapper).currentEpoch(anyLong(), anyLong(),
            anyString(), anyString(), anyLong(), anyString(), anyLong());
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        assertThrows(IllegalStateException.class,
            () -> service.requireCurrentOwner(1L, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION));
    }

    @Test
    void releaseOnlyUsesSameOwnerTokenAndNormalizedSymbol() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        service.acquireOrRenew(1L, 2L, "btcusdt", CREDENTIAL_RUNTIME_VERSION);
        service.release(1L, 2L, "btcusdt");
        var token = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mapper).ensureRow(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), token.capture(), anyInt());
        verify(mapper).release(2L, "BTCUSDT", "TRADE", 0L, token.getValue());
    }

    @Test
    void computeLeaseIsScopedToStrategyAndCannotBeUsedAsTradeLease() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.acquireOrRenew(eq(1L), eq(2L), eq("BTCUSDT"), eq("COMPUTE"), eq(99L), anyString(), anyInt(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(1);
        when(mapper.currentEpoch(eq(1L), eq(2L), eq("BTCUSDT"), eq("COMPUTE"), eq(99L), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(7L);

        assertTrue(service.acquireOrRenewCompute(1L, 99L, 2L, "btcusdt", CREDENTIAL_RUNTIME_VERSION));
        service.requireCurrentComputeOwner(1L, 99L, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION);
        service.releaseCompute(1L, 99L, 2L, "BTCUSDT");

        verify(mapper).ensureRow(eq(1L), eq(2L), eq("BTCUSDT"), eq("COMPUTE"), eq(99L), anyString(), anyInt());
        verify(mapper).currentEpoch(eq(1L), eq(2L), eq("BTCUSDT"), eq("COMPUTE"), eq(99L), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION));
        verify(mapper).release(eq(2L), eq("BTCUSDT"), eq("COMPUTE"), eq(99L), anyString());
        verify(mapper, never()).currentEpoch(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION));
    }

    @Test
    void computeEpochReturnsOnlyTheCurrentStrategyScopedGeneration() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.currentEpoch(eq(1L), eq(99L), eq("BTCUSDT"), eq("COMPUTE"), eq(77L), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(12L, 0L);

        assertEquals(12L, service.requireCurrentComputeEpoch(1L, 77L, 99L, "btcusdt", CREDENTIAL_RUNTIME_VERSION));
        assertThrows(IllegalStateException.class,
            () -> service.requireCurrentComputeEpoch(1L, 77L, 99L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION));

        verify(mapper, times(2)).currentEpoch(eq(1L), eq(99L), eq("BTCUSDT"), eq("COMPUTE"), eq(77L), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION));
        verify(mapper, never()).currentEpoch(eq(1L), eq(99L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION));
    }

    @Test
    void computeLeaseHandleRenewsAndFailsClosedWhenOwnershipIsLost() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.acquireOrRenew(eq(1L), eq(99L), eq("BTCUSDT"), eq("COMPUTE"), eq(77L),
            anyString(), anyInt(), eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(1, 1, 0);
        when(mapper.currentEpoch(eq(1L), eq(99L), eq("BTCUSDT"), eq("COMPUTE"), eq(77L),
            anyString(), eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(5L, 5L, 5L);

        var lease = service.acquireComputeLease(1L, 77L, 99L, "btcusdt", CREDENTIAL_RUNTIME_VERSION);
        assertNotNull(lease);
        assertTrue(lease.isValid());
        assertEquals(5L, lease.epoch());
        lease.requireCurrent();
        assertTrue(lease.renew());
        assertEquals(5L, lease.epoch());
        lease.requireCurrent();
        assertFalse(lease.renew());
        assertFalse(lease.isValid());
        assertThrows(IllegalStateException.class, lease::requireCurrent);
        lease.close();
        lease.close();

        verify(mapper).release(eq(99L), eq("BTCUSDT"), eq("COMPUTE"), eq(77L), anyString());
        verify(mapper, never()).currentEpoch(eq(1L), eq(99L), eq("BTCUSDT"), eq("TRADE"), eq(0L),
            anyString(), eq(CREDENTIAL_RUNTIME_VERSION));
    }

    @Test
    void computeLeaseCannotAdoptNewEpochAfterRenewal() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.acquireOrRenew(eq(1L), eq(99L), eq("BTCUSDT"), eq("COMPUTE"), eq(77L),
            anyString(), anyInt(), eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(1, 1);
        when(mapper.currentEpoch(eq(1L), eq(99L), eq("BTCUSDT"), eq("COMPUTE"), eq(77L),
            anyString(), eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(5L, 6L);

        var lease = service.acquireComputeLease(1L, 77L, 99L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION);
        assertNotNull(lease);
        assertEquals(5L, lease.epoch());
        assertFalse(lease.renew());
        assertFalse(lease.isValid());
        assertThrows(IllegalStateException.class, lease::epoch);
        assertThrows(IllegalStateException.class, lease::requireCurrent);
    }

    @Test
    void instanceContextRenewsComputeLeaseAndStopsEntryAdmissionOnLeaseLoss() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.acquireOrRenew(eq(1L), eq(99L), eq("BTCUSDT"), eq("COMPUTE"), eq(77L),
            anyString(), anyInt(), eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(1, 1, 0);
        when(mapper.currentEpoch(eq(1L), eq(99L), eq("BTCUSDT"), eq("COMPUTE"), eq(77L),
            anyString(), eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(5L, 5L, 5L);
        var context = new org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext(1L, 99L, 10L);
        var lease = service.acquireComputeLease(1L, 77L, 99L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION);
        assertNotNull(lease);
        context.registerEntryLease(lease);

        assertTrue(context.canOpenEntries());
        assertEquals(5L, context.requireCurrentComputeEpoch());
        assertTrue(context.renewEntryLeases());
        assertTrue(context.canOpenEntries());
        assertEquals(5L, context.requireCurrentComputeEpoch());
        assertFalse(context.renewEntryLeases());
        assertFalse(context.canOpenEntries());
        assertThrows(IllegalStateException.class, context::requireCurrentEntryLease);
        context.close();
        verify(mapper).release(eq(99L), eq("BTCUSDT"), eq("COMPUTE"), eq(77L), anyString());
    }

    @Test
    void computeLeaseRequiresPositiveStrategyId() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());

        assertThrows(IllegalArgumentException.class,
            () -> service.acquireOrRenewCompute(1L, null, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION));
        assertThrows(IllegalArgumentException.class,
            () -> service.acquireOrRenewCompute(1L, 0L, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION));
        verifyNoInteractions(mapper);
    }
}
