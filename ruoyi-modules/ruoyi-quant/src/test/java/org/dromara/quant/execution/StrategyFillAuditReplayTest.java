package org.dromara.quant.execution;

import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyFillAuditReplayTest {

    private static BigDecimal d(String value) {
        return new BigDecimal(value);
    }

    private static Map<String, Object> projectionRow(long tradeId) {
        Map<String, Object> row = new HashMap<>();
        row.put("symbol", "BTCUSDT");
        row.put("exchange_trade_id", tradeId);
        row.put("projection_instance_id", 8L);
        row.put("projection_position_side", "LONG");
        row.put("latest_cycle_id", 301L);
        row.put("inventory_open_quantity", d("0.75"));
        row.put("inventory_cost_basis", d("11.25"));
        row.put("inventory_realized_pnl", d("2.5"));
        row.put("inventory_commissions", d("0.04"));
        row.put("inventory_commission_asset", "USDT");
        row.put("inventory_reconciliation_status", "INVENTORY_COST_BASIS_UNVERIFIABLE");
        row.put("runtime_reconciliation_status", "RUNTIME_STATE_CONSISTENT");
        row.put("projection_reconciliation_status", "PROJECTION_CONSISTENT");
        return row;
    }

    private static Map<String, Object> event(long tradeId, String time, String role, String side,
                                              String quantity, String price, String fee, String pnl) {
        return Map.of(
            "exchange_trade_id", tradeId,
            "trade_time", Timestamp.valueOf(time),
            "fill_role", role,
            "position_side", "LONG",
            "exchange_side", side,
            "quantity", d(quantity),
            "fill_price", d(price),
            "commission", d(fee),
            "commission_asset", "USDT",
            "realized_pnl", d(pnl));
    }

    private static StrategyFillAuditService audit(StrategyFillAllocationMapper mapper, List<Map<String, Object>> rows) {
        when(mapper.countPositionProjectionTables()).thenReturn(3);
        when(mapper.selectProjectionAuditUpperBound(1L, null))
            .thenReturn(Map.of("symbol", "BTCUSDT", "exchange_trade_id", 11L));
        when(mapper.reconcileLedgersPage(eq(1L), isNull(), isNull(), isNull(), eq("BTCUSDT"), eq(11L), eq(501)))
            .thenReturn(List.of());
        when(mapper.reconcilePositionProjectionPage(eq(1L), isNull(), isNull(), isNull(), eq("BTCUSDT"), eq(11L), eq(501)))
            .thenReturn(rows);
        when(mapper.summarizePositionProjectionCoverage(1L, null, "BTCUSDT", 11L)).thenReturn(Map.of());
        when(mapper.summarizeLedgerCoverage(1L, null, "BTCUSDT", 11L)).thenReturn(Map.of());
        return new StrategyFillAuditService(mapper);
    }

    @Test
    void orderedReplayCachesOneQueryPerInventoryCycleAndCountsFinalStatus() {
        var mapper = mock(StrategyFillAllocationMapper.class);
        var rows = new ArrayList<>(List.of(projectionRow(10), projectionRow(11)));
        when(mapper.selectInventoryCycleFillEvents(1L, "BTCUSDT", 8L, "LONG", 301L)).thenReturn(List.of(
            event(1, "2026-11-30 10:00:00.001", "OPEN", "BUY", "1", "10", "0.01", "0"),
            event(2, "2026-11-30 10:00:00.002", "CLOSE", "SELL", "0.5", "12", "0.01", "1"),
            event(3, "2026-11-30 10:00:00.003", "OPEN", "BUY", "0.5", "20", "0.01", "0"),
            event(4, "2026-11-30 10:00:00.004", "CLOSE", "SELL", "0.25", "22", "0.01", "1.5")
        ));
        var result = audit(mapper, rows).reconcile(1L, null, 500);

        assertEquals("INVENTORY_COST_BASIS_REPLAY_CONSISTENT",
            result.projectionRecords().getFirst().get("inventory_reconciliation_status"));
        assertEquals("11.25", result.projectionRecords().getFirst().get("inventory_replayed_cost_basis"));
        assertEquals("2.5", result.projectionRecords().getFirst().get("inventory_replayed_realized_pnl"));
        assertEquals("0.04", result.projectionRecords().getFirst().get("inventory_replayed_commissions"));
        assertEquals(1L, result.inventoryStatusCounts().get("INVENTORY_COST_BASIS_REPLAY_CONSISTENT"));
        assertEquals(2L, result.projectionStatusCounts().get("PROJECTION_CONSISTENT"));
        verify(mapper, times(1)).selectInventoryCycleFillEvents(1L, "BTCUSDT", 8L, "LONG", 301L);
    }

    @Test
    void sameTimestampEventsAreNotPresentedAsReliablyOrdered() {
        var mapper = mock(StrategyFillAllocationMapper.class);
        var rows = new ArrayList<>(List.of(projectionRow(10)));
        when(mapper.selectInventoryCycleFillEvents(1L, "BTCUSDT", 8L, "LONG", 301L)).thenReturn(List.of(
            event(1, "2026-11-30 10:00:00.001", "OPEN", "BUY", "1", "10", "0.01", "0"),
            event(2, "2026-11-30 10:00:00.001", "CLOSE", "SELL", "0.5", "12", "0.01", "1")
        ));
        var result = audit(mapper, rows).reconcile(1L, null, 500);

        assertEquals("INVENTORY_EVENT_ORDER_UNVERIFIABLE",
            result.projectionRecords().getFirst().get("inventory_reconciliation_status"));
        assertEquals(1L, result.inventoryStatusCounts().get("INVENTORY_EVENT_ORDER_UNVERIFIABLE"));
    }

    @Test
    void unknownFinancialFactsAreNotOverwrittenByCostBasisReplay() {
        var mapper = mock(StrategyFillAllocationMapper.class);
        var row = projectionRow(10);
        row.put("inventory_reconciliation_status", "INVENTORY_UNKNOWN_FINANCIAL_FACT");
        row.put("inventory_realized_pnl", null);
        row.put("inventory_commissions", null);
        var result = audit(mapper, new ArrayList<>(List.of(row))).reconcile(1L, null, 500);

        assertEquals("INVENTORY_UNKNOWN_FINANCIAL_FACT",
            result.projectionRecords().getFirst().get("inventory_reconciliation_status"));
        assertEquals(1L, result.inventoryStatusCounts().get("INVENTORY_UNKNOWN_FINANCIAL_FACT"));
        verify(mapper, never()).selectInventoryCycleFillEvents(anyLong(), anyString(), anyLong(), anyString(), anyLong());
    }
}
