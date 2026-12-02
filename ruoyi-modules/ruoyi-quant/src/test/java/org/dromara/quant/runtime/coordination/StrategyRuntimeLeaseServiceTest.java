package org.dromara.quant.runtime.coordination;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLeaseMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyRuntimeLeaseServiceTest {
    private static final Long CREDENTIAL_RUNTIME_VERSION = 11L;

    @Test
    void mapperSqlScopesEveryLeaseOperationByTypeAndStrategy() throws Exception {
        try (var input = getClass().getResourceAsStream("/mapper/quant/StrategyRuntimeLeaseMapper.xml")) {
            assertNotNull(input);
            String xml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(xml.contains("lease_type=#{leaseType}"));
            assertTrue(xml.contains("scope_strategy_id=#{scopeStrategyId}"));
            assertTrue(xml.contains("INSERT IGNORE"));
            assertTrue(xml.contains("lease_epoch+1"));
            assertTrue(xml.contains("ownerTokenMatches"));
            assertTrue(xml.contains("lease_until=DATE_SUB"));
            assertTrue(xml.contains("timeout=\"3\""));
            for (String reason : java.util.List.of(
                "ACTIVE_TRADE_LEASE_OTHER_OWNER",
                "INSTANCE_MISSING_OR_CREDENTIAL_MISMATCH",
                "CREDENTIAL_DISABLED_OR_VERSION_MISMATCH",
                "ACTIVE_POSITION_OR_PENDING_ACTION",
                "CLOSED_POSITION_RECOVERY_FLAG",
                "UNRESOLVED_EXECUTION_RECORD",
                "FILLED_EXECUTION_ORDER_NOT_PROJECTED",
                "UNVERIFIED_LIVE_FILL_HISTORY",
                "UNATTRIBUTED_FILL_JOURNAL",
                "UNALLOCATED_FILL_JOURNAL",
                "INCOMPLETE_FILL_PROJECTION",
                "BLOCKED_INSTANCE_FILL_PROJECTION",
                "UNRESOLVED_HEDGE_ROUND")) {
                assertTrue(xml.contains(reason), "missing lease blocker diagnostic: " + reason);
            }
        }
    }

    @Test
    void legacyMethodsUseTradeScopeAndComputeMethodsUseStrategyScope() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.acquireOrRenew(anyLong(), anyLong(), anyString(), anyString(), anyLong(), anyString(), anyInt(), anyLong()))
            .thenReturn(1);

        assertTrue(service.acquireOrRenew(1L, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION));
        assertTrue(service.acquireOrRenewCompute(1L, 99L, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION));

        verify(mapper).ensureRow(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(), anyInt());
        verify(mapper).ensureRow(eq(1L), eq(2L), eq("BTCUSDT"), eq("COMPUTE"), eq(99L), anyString(), anyInt());
        verify(mapper).acquireOrRenew(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(), anyInt(), eq(CREDENTIAL_RUNTIME_VERSION));
        verify(mapper).acquireOrRenew(eq(1L), eq(2L), eq("BTCUSDT"), eq("COMPUTE"), eq(99L), anyString(), anyInt(), eq(CREDENTIAL_RUNTIME_VERSION));
    }

    @Test
    void computeLeaseRequiresPositiveStrategyId() {
        var service = new StrategyRuntimeLeaseService(mock(StrategyRuntimeLeaseMapper.class), new QuantProperties());
        assertThrows(IllegalArgumentException.class,
            () -> service.acquireOrRenewCompute(1L, null, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION));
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
    void databaseErrorFailsClosed() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        doThrow(new IllegalStateException("database timeout")).when(mapper)
            .ensureRow(anyLong(), anyLong(), anyString(), anyString(), anyLong(), anyString(), anyInt());
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        assertFalse(service.acquireOrRenew(1L, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION));
        verify(mapper, never()).acquireOrRenew(anyLong(), anyLong(), anyString(), anyString(), anyLong(), anyString(), anyInt(), anyLong());
    }

    @Test
    void snapshotReturnsVerifiedTradeEpoch() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.acquireOrRenew(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(), anyInt(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(1);
        when(mapper.currentEpoch(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(9L);

        var snapshot = service.acquireOrRenewSnapshot(1L, 2L, "btcusdt", CREDENTIAL_RUNTIME_VERSION);
        assertNotNull(snapshot);
        assertEquals(9L, snapshot.epoch());
        assertTrue(snapshot.validUntilNanos() > System.nanoTime());
    }

    @Test
    void computeOwnerCheckCannotAuthorizeTradeOwnerCheck() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.currentEpoch(eq(1L), eq(2L), eq("BTCUSDT"), eq("COMPUTE"), eq(99L), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(3L);
        when(mapper.currentEpoch(eq(1L), eq(2L), eq("BTCUSDT"), eq("TRADE"), eq(0L), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn(null);

        service.requireCurrentComputeOwner(1L, 99L, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION);
        assertThrows(IllegalStateException.class,
            () -> service.requireCurrentOwner(1L, 2L, "BTCUSDT", CREDENTIAL_RUNTIME_VERSION));
    }

    @Test
    void inspectActiveOwnerDoesNotReturnOwnerTokenAndSeparatesScopes() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        Map<String, Object> owner = Map.of(
            "ownerInstanceId", 99L,
            "leaseUntil", LocalDateTime.of(2026, 12, 1, 23, 10),
            "ownerTokenMatches", false);
        when(mapper.findActiveLeaseOwner(eq(2L), eq("BTCUSDT"), eq("COMPUTE"), eq(99L), anyString())).thenReturn(owner);

        assertSame(owner, service.inspectActiveComputeLeaseOwner(2L, "btcusdt", 1L, 99L));
        verify(mapper).findActiveLeaseOwner(eq(2L), eq("BTCUSDT"), eq("COMPUTE"), eq(99L), anyString());
    }
    @Test
    void tradeLeaseFailureDiagnosticsReturnSqlBlockerReasons() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        when(mapper.findTradeLeaseAcquireBlockers(eq(1L), eq(2L), eq("BTCUSDT"), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION))).thenReturn("ACTIVE_POSITION_OR_PENDING_ACTION,UNRESOLVED_HEDGE_ROUND");

        assertEquals("ACTIVE_POSITION_OR_PENDING_ACTION,UNRESOLVED_HEDGE_ROUND",
            service.inspectTradeLeaseAcquireBlockers(1L, 2L, "btcusdt", CREDENTIAL_RUNTIME_VERSION));
        verify(mapper).findTradeLeaseAcquireBlockers(eq(1L), eq(2L), eq("BTCUSDT"), anyString(),
            eq(CREDENTIAL_RUNTIME_VERSION));
    }


    @Test
    void releaseUsesExactLeaseTypeAndScope() {
        StrategyRuntimeLeaseMapper mapper = mock(StrategyRuntimeLeaseMapper.class);
        var service = new StrategyRuntimeLeaseService(mapper, new QuantProperties());
        service.releaseCompute(1L, 99L, 2L, "btcusdt");
        verify(mapper).release(eq(2L), eq("BTCUSDT"), eq("COMPUTE"), eq(99L), anyString());
    }
}
