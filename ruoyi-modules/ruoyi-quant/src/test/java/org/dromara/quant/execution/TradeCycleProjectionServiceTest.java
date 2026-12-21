package org.dromara.quant.execution;

import org.dromara.quant.account.domain.vo.TradeCycleSourceFill;
import org.dromara.quant.account.mapper.TradeCycleMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class TradeCycleProjectionServiceTest {
    private final TradeCycleMapper mapper = mock(TradeCycleMapper.class);

    private final LedgerChangeHub ledger = new LedgerChangeHub();

    private TradeCycleProjectionService service() {
        var source = new DriverManagerDataSource(
            "jdbc:h2:mem:trade_cycle_projection_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
            "sa", "");
        var service = new TradeCycleProjectionService(mapper, new DataSourceTransactionManager(source));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "ledgerChanges", ledger);
        return service;
    }

    private TradeCycleSourceFill sourceFill() {
        var fill = new TradeCycleSourceFill();
        fill.setId(1L);
        fill.setCredentialId(1L);
        fill.setSymbol("BTCUSDT");
        fill.setExchangeTradeId(101L);
        fill.setExchangeOrderId(201L);
        fill.setSide("BUY");
        fill.setPositionSide("LONG");
        fill.setExchangePositionSide("BOTH");
        fill.setFillRole("OPEN");
        fill.setReduceOnly(false);
        fill.setClosePosition(false);
        fill.setOrderExecutedQuantity(BigDecimal.ONE);
        fill.setQuantity(BigDecimal.ONE);
        fill.setPrice(BigDecimal.TEN);
        fill.setCommission(new BigDecimal("0.01"));
        fill.setCommissionAsset("USDT");
        fill.setRealizedPnl(BigDecimal.ZERO);
        fill.setTradeTime(LocalDateTime.of(2026, 12, 7, 12, 0));
        fill.setSourceConflict(false);
        return fill;
    }

    private void stubClaimedScope() {
        when(mapper.selectPendingScopes(20))
            .thenReturn(List.of(Map.of("credentialId", 1L, "symbol", "BTCUSDT")));
        when(mapper.lockScope(1L, "BTCUSDT")).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return Map.of("dirtyVersion", 2L, "projectedVersion", 1L, "nextGeneration", 1L);
        });
        when(mapper.claimProjectionBuild(eq(1L), eq("BTCUSDT"), anyString(), eq(180))).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1;
        });
        when(mapper.selectFirstInconsistentOrderFillId(1L, "BTCUSDT")).thenReturn(null);
    }

    private void stubTwoSourcePages(TradeCycleSourceFill fill) {
        var calls = new AtomicInteger();
        when(mapper.selectSourceFillsPage(eq(1L), eq("BTCUSDT"), any(), any(), any(), eq(200)))
            .thenAnswer(call -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                return calls.getAndIncrement() == 0 ? List.of(fill) : List.of();
            });
    }

    @Test
    void historyRefreshRequiresSuccessfulGenerationSwitch() {
        stubClaimedScope();
        when(mapper.selectSourceFillsPage(eq(1L), eq("BTCUSDT"), any(), any(), any(), eq(200)))
            .thenReturn(List.of());
        var signals = new AtomicInteger();
        ledger.subscribe(LedgerChangeHub.Kind.HISTORY, java.util.Set.of(1L), signals::incrementAndGet);
        when(mapper.completeGenerationProjection(eq(1L), eq("BTCUSDT"), eq(1L), eq(2L), anyString(), eq(0), eq(0)))
            .thenAnswer(call -> {
                assertEquals(0, signals.get());
                return 0;
            })
            .thenAnswer(call -> {
                assertEquals(0, signals.get());
                return 1;
            });
        var service = service();
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.projectNow(1L, "BTCUSDT"));
        assertEquals(0, signals.get());
        service.projectNow(1L, "BTCUSDT");
        assertEquals(1, signals.get());
    }

    @Test
    void writesKeysetPagesToStagingGenerationAndSwitchesAfterFinalPage() {
        stubClaimedScope();
        TradeCycleSourceFill fill = sourceFill();
        stubTwoSourcePages(fill);
        when(mapper.renewProjectionBuild(eq(1L), eq("BTCUSDT"), eq(1L), eq(2L), anyString(), eq(180))).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1;
        });
        when(mapper.upsertGenerationCyclesBatch(anyList(), eq(1L))).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1;
        });
        when(mapper.upsertGenerationCycleFillsBatch(anyList(), eq(1L))).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1;
        });
        when(mapper.completeGenerationProjection(eq(1L), eq("BTCUSDT"), eq(1L), eq(2L), anyString(), eq(0), eq(0)))
            .thenAnswer(call -> {
                assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                return 1;
            });

        service().projectPendingScopes();

        verify(mapper, times(2)).selectSourceFillsPage(eq(1L), eq("BTCUSDT"), any(), any(), any(), eq(200));
        verify(mapper).selectSourceFillsPage(1L, "BTCUSDT", null, null, null, 200);
        verify(mapper).selectSourceFillsPage(1L, "BTCUSDT", fill.getTradeTime(), 101L, 1L, 200);
        verify(mapper).renewProjectionBuild(eq(1L), eq("BTCUSDT"), eq(1L), eq(2L), anyString(), eq(180));
        verify(mapper).upsertGenerationCyclesBatch(anyList(), eq(1L));
        verify(mapper).upsertGenerationCycleFillsBatch(anyList(), eq(1L));
        verify(mapper).completeGenerationProjection(eq(1L), eq("BTCUSDT"), eq(1L), eq(2L), anyString(), eq(0), eq(0));
        verify(mapper, never()).releaseProjectionBuild(anyLong(), anyString(), anyLong(), anyString(), anyString());
    }

    @Test
    void lostLeaseStopsBeforeWritingPageAndReleasesOnlyItsOwnToken() {
        stubClaimedScope();
        stubTwoSourcePages(sourceFill());
        when(mapper.renewProjectionBuild(eq(1L), eq("BTCUSDT"), eq(1L), eq(2L), anyString(), eq(180)))
            .thenReturn(0);
        when(mapper.releaseProjectionBuild(eq(1L), eq("BTCUSDT"), eq(1L), anyString(), anyString()))
            .thenAnswer(call -> {
                assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                return 0;
            });

        service().projectPendingScopes();

        verify(mapper, never()).completeGenerationProjection(anyLong(), anyString(), anyLong(), anyLong(),
            anyString(), anyInt(), anyInt());
        verify(mapper).releaseProjectionBuild(eq(1L), eq("BTCUSDT"), eq(1L), anyString(), anyString());
    }

    @Test
    void stagingWriteFailureDoesNotSwitchActiveGeneration() {
        stubClaimedScope();
        stubTwoSourcePages(sourceFill());
        when(mapper.renewProjectionBuild(eq(1L), eq("BTCUSDT"), eq(1L), eq(2L), anyString(), eq(180))).thenReturn(1);
        when(mapper.upsertGenerationCyclesBatch(anyList(), eq(1L)))
            .thenThrow(new IllegalStateException("staging database write failed"));
        when(mapper.releaseProjectionBuild(eq(1L), eq("BTCUSDT"), eq(1L), anyString(), anyString()))
            .thenReturn(1);

        service().projectPendingScopes();

        verify(mapper).releaseProjectionBuild(eq(1L), eq("BTCUSDT"), eq(1L), anyString(),
            argThat(reason -> reason.contains("staging database write failed")));
        verify(mapper, never()).upsertGenerationCycleFillsBatch(anyList(), anyLong());
        verify(mapper, never()).completeGenerationProjection(anyLong(), anyString(), anyLong(), anyLong(),
            anyString(), anyInt(), anyInt());
    }

    @Test
    void cleansInactiveGenerationsUnderScopeLockInBoundedBatches() {
        when(mapper.selectScopesWithInactiveGenerations(20))
            .thenReturn(List.of(Map.of("credentialId", 1L, "symbol", "BTCUSDT")));
        when(mapper.lockScope(1L, "BTCUSDT")).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return Map.of("activeGeneration", 3L, "buildGeneration", 4L);
        });
        when(mapper.deleteInactiveCycleFillsBatch(1L, "BTCUSDT", 1000)).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1000;
        });
        when(mapper.deleteInactiveCyclesBatch(1L, "BTCUSDT", 1000)).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1000;
        });

        service().cleanupInactiveGenerations();

        verify(mapper).selectScopesWithInactiveGenerations(20);
        verify(mapper).lockScope(1L, "BTCUSDT");
        verify(mapper).deleteInactiveCycleFillsBatch(1L, "BTCUSDT", 1000);
        verify(mapper).deleteInactiveCyclesBatch(1L, "BTCUSDT", 1000);
    }

    @Test
    void skipsBuildWhenDirtyVersionIsAlreadyProjected() {
        when(mapper.selectPendingScopes(20))
            .thenReturn(List.of(Map.of("credentialId", 1L, "symbol", "BTCUSDT")));
        when(mapper.lockScope(1L, "BTCUSDT"))
            .thenReturn(Map.of("dirtyVersion", 3L, "projectedVersion", 3L));

        service().projectPendingScopes();

        verify(mapper, never()).claimProjectionBuild(anyLong(), anyString(), anyString(), anyInt());
        verify(mapper, never()).selectFirstInconsistentOrderFillId(anyLong(), anyString());
        verify(mapper, never()).selectSourceFillsPage(anyLong(), anyString(), any(), any(), any(), anyInt());
    }
}
