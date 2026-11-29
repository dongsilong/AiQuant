package org.dromara.quant.execution;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.market.TradingSymbolValidator;
import org.springframework.stereotype.Service;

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
     * 对比原始交易所成交、策略成交分配和不可变订单意图。仅返回有限样本，不修改任何账本。
     */
    public LedgerReconciliation reconcile(Long credentialId, String symbol, int limit) {
        if (credentialId == null || credentialId <= 0) {
            throw new IllegalArgumentException("缺少可验证的成交对账凭证 ID");
        }
        String normalized = symbol == null || symbol.isBlank() ? null : TradingSymbolValidator.normalize(symbol);
        int boundedLimit = Math.max(1, Math.min(500, limit));
        List<Map<String, Object>> records = mapper.reconcileLedgers(credentialId, normalized, boundedLimit);
        Map<String, Long> statusCounts = records.stream().collect(java.util.stream.Collectors.groupingBy(
            row -> String.valueOf(row.get("reconciliation_status")), java.util.LinkedHashMap::new, java.util.stream.Collectors.counting()));
        return new LedgerReconciliation(credentialId.toString(), normalized, boundedLimit, records.size(), statusCounts, records,
            "LIMITED_SAMPLE_COUNTS_ONLY", "quant_trade 基础表未定义 commission_asset，commission 和 realized_pnl 默认 0，无法区分真实零值与未采集值；trade_time 为秒精度，不与毫秒级原始成交时间做跨账本比较");
    }

    public record LedgerReconciliation(String credentialId, String symbol, int sampleLimit, int sampledCount,
                                       Map<String, Long> sampledStatusCounts, List<Map<String, Object>> records, String countScope,
                                       String financialComparisonScope) {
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
