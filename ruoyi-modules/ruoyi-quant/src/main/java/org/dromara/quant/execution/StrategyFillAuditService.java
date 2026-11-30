package org.dromara.quant.execution;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.market.TradingSymbolValidator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Read-only totals computed exclusively from immutable exchange fill attribution.
 * This is NOT a per-cycle current-position calculation.
 */
@Service
@RequiredArgsConstructor
public class StrategyFillAuditService {
    private final StrategyFillAllocationMapper mapper;

    private static String decimal(Map<String, Object> values, String field) {
        Object obj = values.get(field);
        if (!(obj instanceof BigDecimal d)) {
            throw new IllegalStateException("无法核实策略成交金额字段: " + field);
        }
        return d.toPlainString();
    }

    private static String number(Map<String, Object> values, String field) {
        Object n = values.get(field);
        if (!(n instanceof Number)) {
            throw new IllegalStateException("无法核实策略成交数量字段: " + field);
        }
        return n.toString();
    }

    /**
     * 投影账本为可选能力：完全未安装时保持旧策略行为；部分安装或实例未 READY 时禁止新开仓。
     */
    public boolean isPositionProjectionReady(org.dromara.quant.strategy.domain.QuantStrategyInstance instance) {
        if (instance == null) {
            return false;
        }
        int schemaCount = mapper.countPositionProjectionTables();
        if (schemaCount < 0 || schemaCount > 3) {
            throw new IllegalStateException("持仓投影表结构检测返回无效结果");
        }
        if (schemaCount == 0) {
            return true;
        }
        if (schemaCount != 3 || !"READY".equals(instance.getFillProjectionStatus())) {
            return false;
        }
        int unprojectedFills = mapper.countUnprojectedStrategyFills(instance.getId());
        if (unprojectedFills < 0) {
            throw new IllegalStateException("策略实例未投影成交数量无效");
        }
        return unprojectedFills == 0;
    }

    /**
     * 新的策略来源成交进入账本后，使旧 READY 水位失效；可选投影表未安装时不影响原成交同步。
     */
    public void invalidateProjectionIfInstalled(Long instanceId) {
        if (instanceId == null || instanceId <= 0) {
            return;
        }
        int schemaCount = mapper.countPositionProjectionTables();
        if (schemaCount == 0) {
            return;
        }
        if (schemaCount != 3 || mapper.countInstanceProjectionColumns() != 3) {
            return;
        }
        mapper.invalidateInstanceProjection(instanceId);
    }

    /**
     * 汇总已分配、未分配及冲突隔离的成交事实。
     */
    public Summary summarize(Long credentialId, Long strategyId, Long instanceId, String symbol) {
        if (credentialId == null || credentialId <= 0 || strategyId == null || strategyId <= 0 || instanceId == null || instanceId <= 0) {
            throw new IllegalArgumentException("缺少可验证的策略成交汇总查询条件");
        }
        String normalized = TradingSymbolValidator.normalize(symbol);
        Map<String, Object> r = mapper.summarizeVerifiedFills(credentialId, strategyId, instanceId, normalized);
        if (r == null || r.get("fill_count") == null) {
            throw new IllegalStateException("策略成交归属数据不可用，拒绝返回伪造的持仓汇总");
        }
        List<FeeAmount> feeBreakdown = mapper.summarizeFeesByAsset(credentialId, strategyId, instanceId, normalized).stream()
            .map(row -> new FeeAmount(String.valueOf(row.get("fee_asset")), decimal(row, "total_fees")))
            .toList();
        FeeAmount singleFee = feeBreakdown.size() == 1 && !"UNKNOWN".equals(feeBreakdown.getFirst().asset()) ? feeBreakdown.getFirst() : null;
        return new Summary(credentialId.toString(), strategyId.toString(), instanceId.toString(), normalized, "LIFETIME_VERIFIED_FILLS_NOT_OPEN_POSITION", number(r,
            "fill_count"), decimal(r, "bought_qty"), decimal(r, "sold_qty"), decimal(r, "bought_notional"), decimal(r, "sold_notional"),
            singleFee == null ? null : singleFee.amount(), singleFee == null ? null : singleFee.asset(), feeBreakdown, decimal(r, "realized_pnl"));
    }

    /**
     * 按稳定成交身份游标分页核对完整账本；覆盖统计始终针对全量身份，不随当前页变化。
     */
    public LedgerReconciliation reconcile(Long credentialId, String symbol, int limit) {
        return reconcile(credentialId, symbol, limit, null, null, null, null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LedgerReconciliation reconcile(Long credentialId, String symbol, int limit, String cursorSymbol, Long cursorTradeId,
                                          String snapshotSymbol, Long snapshotTradeId) {
        if (credentialId == null || credentialId <= 0) {
            throw new IllegalArgumentException("缺少可验证的成交对账凭证 ID");
        }
        String normalized = symbol == null || symbol.isBlank() ? null : TradingSymbolValidator.normalize(symbol);
        String normalizedCursorSymbol = cursorSymbol == null || cursorSymbol.isBlank() ? null : TradingSymbolValidator.normalize(cursorSymbol);
        String normalizedSnapshotSymbol = snapshotSymbol == null || snapshotSymbol.isBlank() ? null : TradingSymbolValidator.normalize(snapshotSymbol);
        if ((normalizedCursorSymbol == null) != (cursorTradeId == null) || (cursorTradeId != null && cursorTradeId <= 0)) {
            throw new IllegalArgumentException("成交对账游标必须同时提供有效交易对和成交 ID");
        }
        if ((normalizedSnapshotSymbol == null) != (snapshotTradeId == null) || (snapshotTradeId != null && snapshotTradeId <= 0)) {
            throw new IllegalArgumentException("成交审计上界必须同时提供有效交易对和成交 ID");
        }
        if (normalized != null && normalizedCursorSymbol != null && !normalized.equals(normalizedCursorSymbol)) {
            throw new IllegalArgumentException("指定交易对时，分页游标必须属于同一交易对");
        }
        if (normalized != null && normalizedSnapshotSymbol != null && !normalized.equals(normalizedSnapshotSymbol)) {
            throw new IllegalArgumentException("指定交易对时，审计上界必须属于同一交易对");
        }
        if (normalizedCursorSymbol != null && normalizedCursorSymbol.equals(normalizedSnapshotSymbol)
            && cursorTradeId > snapshotTradeId) {
            throw new IllegalArgumentException("成交分页游标不能超过本次审计固定上界");
        }
        if (normalizedCursorSymbol != null && normalizedSnapshotSymbol == null) {
            throw new IllegalArgumentException("后续成交审计分页必须携带首屏返回的固定上界");
        }
        int projectionSchemaCount = mapper.countPositionProjectionTables();
        if (projectionSchemaCount < 0 || projectionSchemaCount > 3) {
            throw new IllegalStateException("持仓投影表结构检测返回无效结果");
        }
        if (normalizedCursorSymbol == null && normalizedSnapshotSymbol == null) {
            Map<String, Object> upperBound = projectionSchemaCount == 3
                ? mapper.selectProjectionAuditUpperBound(credentialId, normalized)
                : mapper.selectAuditUpperBound(credentialId, normalized);
            if (upperBound != null) {
                normalizedSnapshotSymbol = TradingSymbolValidator.normalize(String.valueOf(upperBound.get("symbol")));
                Object upperTradeId = upperBound.get("exchange_trade_id");
                if (!(upperTradeId instanceof Number number) || number.longValue() <= 0) {
                    throw new IllegalStateException("成交审计上界身份无效");
                }
                snapshotTradeId = number.longValue();
            }
        }
        int boundedLimit = Math.max(1, Math.min(500, limit));
        List<Map<String, Object>> fetched = new java.util.ArrayList<>(mapper.reconcileLedgersPage(
            credentialId, normalized, normalizedCursorSymbol, cursorTradeId, normalizedSnapshotSymbol, snapshotTradeId, boundedLimit + 1));
        boolean hasMore = fetched.size() > boundedLimit;
        if (hasMore) {
            fetched.removeLast();
        }
        Map<String, Long> statusCounts = fetched.stream().collect(java.util.stream.Collectors.groupingBy(
            row -> String.valueOf(row.get("reconciliation_status")), java.util.LinkedHashMap::new, java.util.stream.Collectors.counting()));
        List<Map<String, Object>> projectionFetched = List.of();
        Map<String, Long> projectionStatusCounts = Map.of();
        Map<String, Long> inventoryStatusCounts = Map.of();
        Map<String, Long> runtimeStatusCounts = Map.of();
        Map<String, String> projectionCoverage = new java.util.LinkedHashMap<>();
        String projectionStatus = projectionSchemaCount == 3 ? "INSTALLED" : projectionSchemaCount == 0 ? "NOT_INSTALLED" : "PARTIAL_SCHEMA";
        boolean projectionHasMore = false;
        if (projectionSchemaCount == 3) {
            projectionFetched = new java.util.ArrayList<>(mapper.reconcilePositionProjectionPage(
                credentialId, normalized, normalizedCursorSymbol, cursorTradeId, normalizedSnapshotSymbol, snapshotTradeId, boundedLimit + 1));
            projectionHasMore = projectionFetched.size() > boundedLimit;
            if (projectionHasMore) {
                projectionFetched.removeLast();
            }
            if (!projectionFetched.isEmpty()) {
                Map<String, Object> lastProjection = projectionFetched.getLast();
                String lastSymbol = String.valueOf(lastProjection.get("symbol"));
                long lastTradeId = ((Number) lastProjection.get("exchange_trade_id")).longValue();
                fetched.removeIf(row -> {
                    int symbolOrder = String.valueOf(row.get("symbol")).compareTo(lastSymbol);
                    return symbolOrder > 0 || symbolOrder == 0
                        && ((Number) row.get("exchange_trade_id")).longValue() > lastTradeId;
                });
            }
            statusCounts = fetched.stream().collect(java.util.stream.Collectors.groupingBy(
                row -> String.valueOf(row.get("reconciliation_status")), java.util.LinkedHashMap::new, java.util.stream.Collectors.counting()));
            projectionStatusCounts = projectionFetched.stream().collect(java.util.stream.Collectors.groupingBy(
                row -> String.valueOf(row.get("projection_reconciliation_status")), java.util.LinkedHashMap::new, java.util.stream.Collectors.counting()));
            Map<String, String> inventoryStatuses = new java.util.LinkedHashMap<>();
            Map<String, String> runtimeStatuses = new java.util.LinkedHashMap<>();
            for (Map<String, Object> row : projectionFetched) {
                Object instance = row.get("projection_instance_id");
                Object side = row.get("projection_position_side");
                if (instance != null && side != null) {
                    String inventoryKey = row.get("symbol") + "|" + instance + "|" + side;
                    String inventoryStatus = String.valueOf(row.get("inventory_reconciliation_status"));
                    String runtimeStatus = String.valueOf(row.get("runtime_reconciliation_status"));
                    if (!"NOT_CURRENT_INVENTORY_CYCLE".equals(inventoryStatus)) {
                        inventoryStatuses.put(inventoryKey, inventoryStatus);
                        runtimeStatuses.put(inventoryKey, runtimeStatus);
                    }
                }
            }
            inventoryStatusCounts = inventoryStatuses.values().stream().collect(java.util.stream.Collectors.groupingBy(
                value -> value, java.util.LinkedHashMap::new, java.util.stream.Collectors.counting()));
            runtimeStatusCounts = runtimeStatuses.values().stream().collect(java.util.stream.Collectors.groupingBy(
                value -> value, java.util.LinkedHashMap::new, java.util.stream.Collectors.counting()));
            if (normalizedCursorSymbol == null) {
                Map<String, Object> rawProjectionCoverage = mapper.summarizePositionProjectionCoverage(
                    credentialId, normalized, normalizedSnapshotSymbol, snapshotTradeId);
                if (rawProjectionCoverage == null) {
                    throw new IllegalStateException("持仓投影全量覆盖统计不可用，拒绝返回不完整审计结果");
                }
                rawProjectionCoverage.forEach((key, value) -> projectionCoverage.put(key, value == null ? null : value.toString()));
            }
        }
        String nextCursorSymbol = null;
        String nextCursorTradeId = null;
        List<Map<String, Object>> cursorRows = projectionSchemaCount == 3 ? projectionFetched : fetched;
        hasMore = projectionSchemaCount == 3 ? projectionHasMore : hasMore;
        if (hasMore && !cursorRows.isEmpty()) {
            Map<String, Object> last = cursorRows.getLast();
            nextCursorSymbol = String.valueOf(last.get("symbol"));
            nextCursorTradeId = String.valueOf(last.get("exchange_trade_id"));
        }
        Map<String, String> coverage = new java.util.LinkedHashMap<>();
        if (normalizedCursorSymbol == null) {
            Map<String, Object> rawCoverage = mapper.summarizeLedgerCoverage(credentialId, normalized, normalizedSnapshotSymbol, snapshotTradeId);
            if (rawCoverage == null) {
                throw new IllegalStateException("成交账本全量覆盖统计不可用，拒绝返回不完整审计结果");
            }
            rawCoverage.forEach((key, value) -> coverage.put(key, value == null ? null : value.toString()));
        }
        return new LedgerReconciliation(credentialId.toString(), normalized, boundedLimit, fetched.size(), statusCounts, fetched,
            "SNAPSHOT_BOUNDED_LEDGER_IDENTITY_COUNTS", "CURRENT_PAGE_ONLY", "PER_RECORD_COLLECTION_WATERMARK_STATUS",
            "FIXED_IDENTITY_UPPER_BOUND_PER_REQUEST_REPEATABLE_READ_NOT_CROSS_PAGE_SNAPSHOT",
            normalizedCursorSymbol == null ? "FIRST_PAGE_ONLY_BOUNDED_LEDGER" : "NOT_REPEATED_AFTER_FIRST_PAGE",
            coverage, hasMore, nextCursorSymbol, nextCursorTradeId, normalizedSnapshotSymbol,
            snapshotTradeId == null ? null : snapshotTradeId.toString(),
            "quant_trade 基础表未定义 commission_asset，commission 和 realized_pnl 默认 0，无法区分真实零值与未采集值；原始成交时间与采集水位按 UTC 毫秒比较，账户成交时间仅秒精度，同秒边界无法确定先后时标记精度未知",
            projectionStatus, projectionFetched.size(), projectionStatusCounts, inventoryStatusCounts, runtimeStatusCounts, projectionFetched, projectionCoverage);
    }

    public record LedgerReconciliation(String credentialId, String symbol, int sampleLimit, int sampledCount,
                                       Map<String, Long> sampledStatusCounts, List<Map<String, Object>> records, String countScope,
                                       String statusCountScope, String gapClassificationScope, String scanConsistencyScope, String coverageScope, Map<String, String> coverage,
                                       boolean hasMore, String nextCursorSymbol, String nextCursorTradeId, String snapshotSymbol, String snapshotTradeId, String financialComparisonScope,
                                       String projectionStatus, int projectionSampledCount, Map<String, Long> projectionStatusCounts,
                                       Map<String, Long> inventoryStatusCounts, Map<String, Long> runtimeStatusCounts,
                                       List<Map<String, Object>> projectionRecords, Map<String, String> projectionCoverage) {
    }

    /**
     * Return decimal and identifier values as strings for lossless JSON clients.
     */
    public record FeeAmount(String asset, String amount) {
    }

    public record Summary(String credentialId, String strategyId, String instanceId, String symbol, String allocationScope, String fillCount, String boughtQty, String soldQty,
                          String boughtNotional, String soldNotional, String totalFees, String feeAsset, List<FeeAmount> feeBreakdown, String realizedPnl) {
    }
}
