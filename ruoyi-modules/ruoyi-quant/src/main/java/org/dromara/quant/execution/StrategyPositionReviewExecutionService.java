package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.execution.mapper.StrategyFillJournalMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Executes only approved STRATEGY_FILL review cases against complete exchange facts.
 * It never places or cancels exchange orders and never clears a recovery gate.
 */
@Service
@RequiredArgsConstructor
public class StrategyPositionReviewExecutionService {
    private final StrategyPositionReviewService reviews;
    private final QuantCredentialMapper credentials;
    private final QuantOrderMapper orders;
    private final ExchangeGateway exchange;
    private final StrategyFillJournalService journal;
    private final StrategyFillJournalMapper journalMapper;
    private final StrategyFillAllocationMapper allocations;

    public ExecutionResult execute(long caseId, long actorId, int leaseSeconds, String evidenceHash, String detailHash) {
        StrategyPositionReviewService.CaseDetails details = reviews.findCase(caseId, actorId);
        if (!"STRATEGY_FILL".equals(details.reviewType())) {
            throw new IllegalStateException("当前核实工单不是策略成交类型，不能执行成交归属");
        }
        StrategyPositionReviewService.ExecutionClaim claim =
            reviews.claimExecution(caseId, actorId, leaseSeconds, evidenceHash, detailHash);
        try {
            long credentialId = positiveLong(details.credentialId(), "credentialId");
            long strategyId = positiveLong(details.strategyId(), "strategyId");
            long instanceId = positiveLong(details.instanceId(), "strategyInstanceId");
            long exchangeOrderId = positiveLong(details.exchangeOrderId(), "exchangeOrderId");
            long exchangeTradeId = positiveLong(details.exchangeTradeId(), "exchangeTradeId");
            String symbol = normalizeSymbol(details.symbol());
            QuantCredential credential = credentials.selectById(credentialId);
            if (credential == null || !"0".equals(credential.getStatus())
                || credential.getApiKey() == null || credential.getApiKey().isBlank()
                || credential.getSecretKey() == null || credential.getSecretKey().isBlank()
                || credential.getSignatureType() == null || credential.getSignatureType().isBlank()
                || !("LIVE".equalsIgnoreCase(credential.getRunMode()) || "TESTNET".equalsIgnoreCase(credential.getRunMode()))) {
                throw new IllegalStateException("交易凭证不存在、未启用或不具备安全的真实交易查询配置");
            }

            QuantOrder order = orders.selectOne(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, credentialId)
                .eq(QuantOrder::getSymbol, symbol)
                .eq(QuantOrder::getExchangeOrderId, exchangeOrderId));
            if (order == null || !Objects.equals(order.getStrategyId(), strategyId)
                || !Objects.equals(order.getStrategyInstanceId(), instanceId)
                || order.getExchangeOrderId() == null || order.getExchangeOrderId() != exchangeOrderId) {
                throw new IllegalStateException("本地订单不存在或策略实例归属与核实工单不一致");
            }
            LocalDateTime orderCreatedAt = order.getExchangeCreatedAt() == null ? order.getCreatedAt() : order.getExchangeCreatedAt();
            if (orderCreatedAt == null) {
                throw new IllegalStateException("本地订单缺少交易所创建时间，无法证明成交查询窗口完整");
            }
            Instant from = orderCreatedAt.toInstant(ZoneOffset.UTC).minusSeconds(300);
            Instant to = Instant.now();
            if (from.isAfter(to)) {
                throw new IllegalStateException("本地订单创建时间晚于当前时间，拒绝执行成交核实");
            }

            ExchangeGateway.Credential exchangeCredential = new ExchangeGateway.Credential(
                credential.getApiKey(), credential.getSecretKey(), credential.getSignatureType(), credential.getRunMode());
            List<ExchangeGateway.TradeSnapshot> fills = exchange.queryTradesByOrderComplete(
                exchangeCredential, symbol, exchangeOrderId, new ExchangeGateway.TimeRange(from, to));
            List<ExchangeGateway.TradeSnapshot> matched = fills.stream()
                .filter(fill -> fill != null && Objects.equals(fill.tradeId(), exchangeTradeId)).toList();
            if (matched.size() != 1) {
                throw new IllegalStateException("完整订单成交历史中未能唯一找到工单指定的交易所成交");
            }
            ExchangeGateway.TradeSnapshot fill = matched.getFirst();
            verifyExchangeFact(fill, symbol, exchangeOrderId, exchangeTradeId, details.positionSide());
            BigDecimal positionQuantity = new BigDecimal(details.positionQuantitySnapshot());
            if (positionQuantity.signum() <= 0 || fill.quantity().compareTo(positionQuantity) > 0) {
                throw new IllegalStateException("成交数量超过工单记录的持仓数量快照，拒绝完成成交核实");
            }

            String attribution = journal.attribute(fill, order, credentialId);
            if (!"ATTRIBUTED".equals(attribution)) {
                throw new IllegalStateException("成交事实已记录但未完成策略归属，当前状态=" + attribution);
            }
            StrategyFillJournalRecord raw = journalMapper.selectByKey(credentialId, symbol, exchangeTradeId);
            if (raw == null || !"ATTRIBUTED".equals(raw.getAttributionStatus())
                || !Objects.equals(raw.getExchangeOrderId(), exchangeOrderId)) {
                throw new IllegalStateException("成交 Journal 未能证明指定成交已完成归属");
            }
            Map<String, Object> allocation = allocations.getAllocation(credentialId, symbol, exchangeTradeId);
            verifyAllocation(allocation, fill, details, strategyId, instanceId, exchangeOrderId);

            String resultHash = resultHash(details, fill, allocation);
            reviews.completeExecution(caseId, actorId, claim.claimToken(), resultHash, evidenceHash, detailHash);
            return new ExecutionResult(Long.toString(caseId), Long.toString(exchangeTradeId),
                Long.toString(exchangeOrderId), resultHash);
        } catch (RuntimeException failure) {
            try {
                reviews.failExecution(caseId, actorId, claim.claimToken(), failure.getMessage() == null
                    ? failure.getClass().getSimpleName() : failure.getMessage(), evidenceHash, detailHash);
            } catch (RuntimeException leaseOrAuditFailure) {
                failure.addSuppressed(leaseOrAuditFailure);
            }
            throw failure;
        }
    }

    private static void verifyExchangeFact(ExchangeGateway.TradeSnapshot fill, String symbol, long orderId,
                                           long tradeId, String positionSide) {
        if (!symbol.equalsIgnoreCase(fill.symbol()) || !Objects.equals(fill.orderId(), orderId)
            || !Objects.equals(fill.tradeId(), tradeId) || fill.quantity() == null || fill.quantity().signum() <= 0
            || fill.price() == null || fill.price().signum() <= 0 || fill.commission() == null
            || fill.realizedPnl() == null || fill.commissionAsset() == null || fill.commissionAsset().isBlank()
            || fill.side() == null || fill.time() == null
            || !("LONG".equals(positionSide) && "SELL".equalsIgnoreCase(fill.side())
                || "SHORT".equals(positionSide) && "BUY".equalsIgnoreCase(fill.side()))
            || fill.positionSide() != null && !positionSide.equalsIgnoreCase(fill.positionSide())
                && !"BOTH".equalsIgnoreCase(fill.positionSide())) {
            throw new IllegalStateException("交易所成交字段缺失或与工单持仓方向不一致");
        }
    }

    private static void verifyAllocation(Map<String, Object> row, ExchangeGateway.TradeSnapshot fill,
                                         StrategyPositionReviewService.CaseDetails details,
                                         long strategyId, long instanceId, long orderId) {
        if (row == null || !numberEquals(row.get("strategy_id"), strategyId)
            || !numberEquals(row.get("strategy_instance_id"), instanceId)
            || !numberEquals(row.get("exchange_order_id"), orderId)
            || !decimalEquals(row.get("allocated_qty"), fill.quantity())
            || !decimalEquals(row.get("allocated_price"), fill.price())
            || !decimalEquals(row.get("allocated_fee"), fill.commission())
            || !decimalEquals(row.get("realized_pnl"), fill.realizedPnl())
            || !textEquals(row.get("allocated_fee_asset"), fill.commissionAsset())
            || !textEquals(row.get("side"), fill.side())
            || !textEquals(row.get("position_side"), details.positionSide())
            || !"CLOSE".equals(row.get("fill_role"))
            || !textEquals(row.get("position_cycle_key"), details.positionCycleKey())) {
            throw new IllegalStateException("成交分配账本与交易所原始成交或核实工单不完全一致");
        }
    }

    private static boolean numberEquals(Object actual, long expected) {
        return actual instanceof Number number && number.longValue() == expected;
    }

    private static boolean decimalEquals(Object actual, BigDecimal expected) {
        if (actual == null || expected == null) return false;
        try {
            return new BigDecimal(actual.toString()).compareTo(expected) == 0;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static boolean textEquals(Object actual, String expected) {
        return actual != null && expected != null && actual.toString().equalsIgnoreCase(expected);
    }

    private static long positiveLong(String value, String field) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed > 0) return parsed;
        } catch (RuntimeException ignored) {
            // Convert malformed persisted case identity into a domain validation failure.
        }
        throw new IllegalStateException("核实工单缺少有效的 " + field);
    }

    private static String normalizeSymbol(String value) {
        if (value == null || !value.trim().matches("[A-Za-z0-9]{2,32}")) {
            throw new IllegalStateException("核实工单交易对格式无效");
        }
        return value.trim().toUpperCase(Locale.ROOT);
    }

    private static String resultHash(StrategyPositionReviewService.CaseDetails details,
                                     ExchangeGateway.TradeSnapshot fill, Map<String, Object> allocation) {
        String canonical = String.join("|", details.credentialId(), details.strategyId(), details.instanceId(),
            details.positionId(), details.positionCycleKey(), fill.symbol(), fill.tradeId().toString(),
            fill.orderId().toString(), fill.side(), fill.positionSide() == null ? "" : fill.positionSide(),
            fill.quantity().toPlainString(), fill.price().toPlainString(), fill.commission().toPlainString(),
            fill.commissionAsset(), fill.realizedPnl().toPlainString(), fill.time().toString(),
            String.valueOf(allocation.get("fill_role")));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("当前运行环境不支持 SHA-256", impossible);
        }
    }

    public record ExecutionResult(String caseId, String exchangeTradeId, String exchangeOrderId, String resultSha256) {
    }
}
