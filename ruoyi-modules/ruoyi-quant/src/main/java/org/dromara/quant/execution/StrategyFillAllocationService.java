package org.dromara.quant.execution;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.TradingSymbolValidator;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Exactly-once, immutable attribution of REAL exchange fill facts.
 * Never manufactures a strategy share from an aggregated account position.
 *
 * <p>Call inside the reconciliation short transaction after precise order mapping.
 * A duplicate trade may only be replayed if every allocation fact agrees.
 */
@Service
@RequiredArgsConstructor
public class StrategyFillAllocationService {
    private final StrategyFillAllocationMapper mapper;
    private final StrategyPositionProjectionService projector;

    /** A durable order/fill identity contradiction must be quarantined, not retried as missing data. */
    public static class ConflictException extends IllegalStateException {
        public ConflictException(String message) {
            super(message);
        }
    }

    /** A failed ledger write is not a recoverable missing exchange fact. */
    public static class PersistenceException extends RuntimeException {
        public PersistenceException(String message) {
            super(message);
        }
    }

    /** Projection is not ready yet; the allocation may commit and be replayed later. */
    public static class ProjectionPendingException extends IllegalStateException {
        public ProjectionPendingException(String message) {
            super(message);
        }
    }

    /** A projection invariant failed inside the shared transaction; the whole fill transaction must roll back. */
    public static class ProjectionInvariantException extends IllegalStateException {
        public ProjectionInvariantException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * 检查已分配成交的关键字段未被后续事实覆盖或改写。
     */
    private static void verifyImmutable(Map<String, Object> row, ExchangeGateway.TradeSnapshot fill, QuantOrder order, BigDecimal fee, String feeAsset, BigDecimal pnl) {
        List<String> conflicts = new ArrayList<>();
        if (!sameLong(row.get("strategy_id"), order.getStrategyId())) {
            conflicts.add("strategy_id");
        }
        if (!sameLong(row.get("strategy_instance_id"), order.getStrategyInstanceId())) {
            conflicts.add("strategy_instance_id");
        }
        if (!sameLong(row.get("exchange_order_id"), fill.orderId())) {
            conflicts.add("exchange_order_id");
        }
        if (!Objects.equals(row.get("side"), fill.side().toUpperCase(Locale.ROOT))) {
            conflicts.add("side");
        }
        if (!sameTime(row.get("trade_time"), LocalDateTime.ofInstant(fill.time(), ZoneOffset.UTC))) {
            conflicts.add("trade_time");
        }
        if (!sameDecimal(row.get("allocated_qty"), fill.quantity())) {
            conflicts.add("allocated_qty");
        }
        if (!sameDecimal(row.get("allocated_price"), fill.price())) {
            conflicts.add("allocated_price");
        }
        if (!sameDecimal(row.get("allocated_fee"), fee)) {
            conflicts.add("allocated_fee");
        }
        if (!feeAsset.equals(row.get("allocated_fee_asset"))) {
            conflicts.add("allocated_fee_asset");
        }
        if (!sameDecimal(row.get("realized_pnl"), pnl)) {
            conflicts.add("realized_pnl");
        }
        if (!conflicts.isEmpty()) {
            throw new ConflictException("已分配的 Binance 成交归属与新事实冲突，禁止覆盖原始持仓份额" + " [exchangeTradeId=" + fill.tradeId() + ", symbol=" + fill.symbol() + ", exchangeOrderId=" + fill.orderId() + ", storedStrategyInstanceId=" + row.get("strategy_instance_id") + ", incomingStrategyInstanceId=" + order.getStrategyInstanceId() + ", conflictingFields=" + String.join(",", conflicts) + "]");
        }
    }

    private static boolean sameLong(Object actual, Long expected) {
        return actual instanceof Number n && Objects.equals(n.longValue(), expected);
    }

    private static boolean sameDecimal(Object actual, BigDecimal expected) {
        return actual instanceof BigDecimal b && b.compareTo(expected) == 0;
    }

    private static boolean sameTime(Object actual, LocalDateTime expected) {
        // MySQL DATETIME stores this column at second precision; Binance fill times include milliseconds.
        if (actual instanceof CharSequence text) {
            try {
                return LocalDateTime.parse(text.toString().trim().replace(' ', 'T')).truncatedTo(ChronoUnit.SECONDS).equals(expected.truncatedTo(ChronoUnit.SECONDS));
            } catch (java.time.format.DateTimeParseException ignored) {
                return false;
            }
        }
        if (actual instanceof java.sql.Timestamp timestamp) {
            return timestamp.toLocalDateTime().truncatedTo(ChronoUnit.SECONDS).equals(expected.truncatedTo(ChronoUnit.SECONDS));
        }
        return actual instanceof LocalDateTime time && time.truncatedTo(ChronoUnit.SECONDS).equals(expected.truncatedTo(ChronoUnit.SECONDS));
    }

    /** 未能证明策略归属的交易所成交不得进入任何策略持仓账本。 */
    public void blockForUnattributedFill(Long credentialId, String symbol, java.time.Instant tradeTime) {
        if (credentialId == null || credentialId <= 0 || symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("Invalid unattributed exchange fill identity");
        }
        projector.blockForUnattributedFill(credentialId, symbol,
            tradeTime == null ? null : LocalDateTime.ofInstant(tradeTime, ZoneOffset.UTC));
    }

    /**
     * 将已确认成交归属到产生它的策略订单和持仓周期。
     */
    public void allocate(ExchangeGateway.TradeSnapshot fill, QuantOrder order, Long credentialId) {
        if (fill == null || order == null || credentialId == null || fill.tradeId() == null || fill.tradeId() <= 0 || fill.orderId() == null || fill.orderId() <= 0 || fill.quantity() == null || fill.quantity().signum() <= 0 || fill.price() == null || fill.price().signum() <= 0 || order.getStrategyId() == null || order.getStrategyInstanceId() == null || !credentialId.equals(order.getCredentialId()) || !fill.orderId().equals(order.getExchangeOrderId())
            || fill.symbol() == null || order.getSymbol() == null) {
            throw new IllegalStateException("缺少交易所成交或可证明的策略订单归属，不得分配成交");
        }
        String symbol = TradingSymbolValidator.normalize(fill.symbol());
        if (!symbol.equals(TradingSymbolValidator.normalize(order.getSymbol()))) {
            throw new IllegalStateException("成交与策略订单交易对不一致");
        }
        if (order.getSide() == null || order.getClientOrderId() == null || order.getClientOrderId().isBlank()) {
            throw new IllegalStateException("策略订单缺少与成交匹配的买卖方向或客户端订单号");
        }
        if (!order.getSide().equalsIgnoreCase(fill.side())) {
            throw new ConflictException("本地策略订单买卖方向与交易所成交方向冲突");
        }
        Map<String, Object> intent = mapper.verifiedIntent(credentialId, symbol, fill.orderId());
        if (intent == null) {
            throw new IllegalStateException("成交尚无可用的不可变策略订单意图，等待事实补齐");
        }
        if (!sameLong(intent.get("strategy_id"), order.getStrategyId())
            || !sameLong(intent.get("strategy_instance_id"), order.getStrategyInstanceId())
            || !Objects.equals(order.getClientOrderId(), intent.get("client_order_id"))
            || !fill.side().equalsIgnoreCase(String.valueOf(intent.get("exchange_side")))) {
            throw new ConflictException("成交与不可变策略订单意图的策略、实例、客户端订单号或交易方向冲突");
        }
        String intentPositionSide = String.valueOf(intent.get("position_side"));
        String intentRole = String.valueOf(intent.get("fill_role"));
        String intentExchangeSide = String.valueOf(intent.get("exchange_side"));
        if (!Set.of("LONG", "SHORT").contains(intentPositionSide)
            || !Set.of("OPEN", "CLOSE").contains(intentRole)
            || !Set.of("BUY", "SELL").contains(intentExchangeSide)) {
            throw new ConflictException("不可变策略订单意图缺少有效的持仓方向或开平仓角色");
        }
        String expectedExchangeSide = ("LONG".equals(intentPositionSide)) == ("OPEN".equals(intentRole)) ? "BUY" : "SELL";
        String orderPositionSide = order.getPositionSide() == null ? null : order.getPositionSide().toUpperCase(Locale.ROOT);
        String fillPositionSide = fill.positionSide() == null ? null : fill.positionSide().toUpperCase(Locale.ROOT);
        if (!expectedExchangeSide.equalsIgnoreCase(intentExchangeSide)
            || orderPositionSide != null && !Set.of("BOTH", intentPositionSide).contains(orderPositionSide)
            || fillPositionSide != null && !Set.of("BOTH", intentPositionSide).contains(fillPositionSide)
            || fillPositionSide != null && orderPositionSide != null && !fillPositionSide.equals(orderPositionSide)) {
            throw new ConflictException("不可变策略订单意图、本地订单与交易所成交的持仓方向冲突");
        }
        // A missing commission/PnL is UNKNOWN, not zero: silent coercion
        // corrupts the immutable per-strategy financial allocation.
        if (fill.commission() == null || fill.realizedPnl() == null || !java.util.Set.of("BUY", "SELL").contains(fill.side() == null ? "" : fill.side().toUpperCase(Locale.ROOT))) {
            throw new IllegalStateException("Binance 成交手续费、盈亏或买卖方向缺失，不得写入不可变分账");
        }
        String feeAsset = fill.commissionAsset() == null ? "" : fill.commissionAsset().toUpperCase(Locale.ROOT);
        if (!feeAsset.matches("[A-Z0-9]{2,20}")) {
            throw new IllegalStateException("缺少 Binance 手续费币种，不得将不同资产费用合并");
        }
        BigDecimal fee = fill.commission();
        BigDecimal pnl = fill.realizedPnl();
        LocalDateTime when = fill.time() == null ? null : LocalDateTime.ofInstant(fill.time(), ZoneOffset.UTC);
        if (when == null || fill.side() == null || fill.side().isBlank()) {
            throw new IllegalStateException("交易所成交缺少方向或成交时间");
        }
        Map<String, Object> existing = mapper.getAllocation(credentialId, symbol, fill.tradeId());
        if (existing != null) {
            verifyImmutable(existing, fill, order, fee, feeAsset, pnl);
        } else {
            try {
                if (mapper.insertAllocation(credentialId, symbol, fill.tradeId(), fill.orderId(), order.getStrategyId(), order.getStrategyInstanceId(),
                    fill.side().toUpperCase(Locale.ROOT), fill.quantity(), fill.price(), fee, feeAsset, pnl, when) != 1) {
                    throw new PersistenceException("策略成交分账未能持久化");
                }
            } catch (DuplicateKeyException race) {
                // A second reconciler may have committed the same exchange fill.
                existing = mapper.getAllocation(credentialId, symbol, fill.tradeId());
                if (existing == null) {
                    throw race;
                }
                verifyImmutable(existing, fill, order, fee, feeAsset, pnl);
            }
        }
        projector.blockSiblingInstancesForStrategyFill(credentialId, symbol, when, order.getStrategyInstanceId());
        try {
            if (!projector.projectLive(credentialId, order, fill,
                StrategyPositionAccounting.PositionSide.valueOf(intentPositionSide),
                StrategyPositionAccounting.Role.valueOf(intentRole))) {
                throw new ProjectionPendingException("策略实例历史投影尚未就绪，成交归属已保存并等待后续投影");
            }
        } catch (ProjectionPendingException pending) {
            throw pending;
        } catch (IllegalStateException invariantFailure) {
            throw new ProjectionInvariantException("策略成交持仓投影不变量失败", invariantFailure);
        }
    }
}
