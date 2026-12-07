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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class TradeCycleProjectionServiceTest {
    private final TradeCycleMapper mapper = mock(TradeCycleMapper.class);

    private TradeCycleProjectionService service() {
        var source = new DriverManagerDataSource(
            "jdbc:h2:mem:trade_cycle_projection_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
            "sa", "");
        return new TradeCycleProjectionService(mapper, new DataSourceTransactionManager(source));
    }

    private void stubPendingScope() {
        when(mapper.selectPendingScopes(20)).thenReturn(List.of(Map.of("credentialId", 1L, "symbol", "BTCUSDT")));
        when(mapper.lockScope(1L, "BTCUSDT")).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return Map.of("dirtyVersion", 2L, "projectedVersion", 1L);
        });
        when(mapper.countSourceFills(1L, "BTCUSDT")).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1L;
        });
        when(mapper.selectSourceFills(1L, "BTCUSDT")).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return List.of(sourceFill());
        });
        when(mapper.deleteCycleFills(1L, "BTCUSDT")).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1;
        });
        when(mapper.deleteCycles(1L, "BTCUSDT")).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1;
        });
    }

    @Test
    void replacesCycleAndFillProjectionAndAdvancesVersionInOneTransaction() {
        stubPendingScope();
        when(mapper.insertCycle(any())).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1;
        });
        when(mapper.insertCycleFill(any())).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1;
        });
        when(mapper.completeProjection(eq(1L), eq("BTCUSDT"), eq(2L), eq(0), eq(0))).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 1;
        });

        service().projectPendingScopes();

        verify(mapper).deleteCycleFills(1L, "BTCUSDT");
        verify(mapper).deleteCycles(1L, "BTCUSDT");
        verify(mapper).insertCycle(any());
        verify(mapper).insertCycleFill(any());
        verify(mapper).completeProjection(1L, "BTCUSDT", 2L, 0, 0);
        verify(mapper, never()).markFailed(anyLong(), anyString(), anyString());
    }

    @Test
    void failedProjectionDoesNotAdvanceVersionAndMarksScopeFailedAfterRollback() {
        stubPendingScope();
        when(mapper.insertCycle(any())).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 0;
        });
        when(mapper.markFailed(eq(1L), eq("BTCUSDT"), anyString())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return 1;
        });

        service().projectPendingScopes();

        verify(mapper, never()).insertCycleFill(any());
        verify(mapper, never()).completeProjection(anyLong(), anyString(), anyLong(), anyInt(), anyInt());
        verify(mapper).markFailed(eq(1L), eq("BTCUSDT"), anyString());
    }

    @Test
    void rejectsOversizedProjectionBeforeDeletingExistingProjection() {
        stubPendingScope();
        when(mapper.countSourceFills(1L, "BTCUSDT")).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return 100_001L;
        });
        when(mapper.markFailed(eq(1L), eq("BTCUSDT"), anyString())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertTrue(((String) call.getArgument(2)).contains("100000"));
            return 1;
        });

        service().projectPendingScopes();

        verify(mapper).countSourceFills(1L, "BTCUSDT");
        verify(mapper, never()).selectSourceFills(anyLong(), anyString());
        verify(mapper, never()).deleteCycleFills(anyLong(), anyString());
        verify(mapper, never()).deleteCycles(anyLong(), anyString());
        verify(mapper, never()).insertCycle(any());
        verify(mapper, never()).insertCycleFill(any());
        verify(mapper, never()).completeProjection(anyLong(), anyString(), anyLong(), anyInt(), anyInt());
        verify(mapper).markFailed(eq(1L), eq("BTCUSDT"), argThat(reason -> reason.contains("100000")));
    }

    @Test
    void skipsRebuildWhenDirtyVersionIsAlreadyProjected() {
        when(mapper.selectPendingScopes(20)).thenReturn(List.of(Map.of("credentialId", 1L, "symbol", "BTCUSDT")));
        when(mapper.lockScope(1L, "BTCUSDT")).thenReturn(Map.of("dirtyVersion", 3L, "projectedVersion", 3L));

        service().projectPendingScopes();

        verify(mapper, never()).countSourceFills(anyLong(), anyString());
        verify(mapper, never()).deleteCycleFills(anyLong(), anyString());
        verify(mapper, never()).deleteCycles(anyLong(), anyString());
    }

    private static TradeCycleSourceFill sourceFill() {
        var fill = new TradeCycleSourceFill();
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
}
