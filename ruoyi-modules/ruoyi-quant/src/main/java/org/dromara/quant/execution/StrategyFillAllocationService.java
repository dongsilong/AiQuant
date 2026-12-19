package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
    private final StrategyOrderIntentMapper orderIntents;
    private final QuantOrderMapper orders;

    /**
     * 检查已分配成交的关键字段未被后续事实覆盖或改写。
     */
    private static void verifyImmutable(Map<String, Object> row, ExchangeGateway.TradeSnapshot fill, QuantOrder order, Map<String, Object> intent, BigDecimal fee, String feeAsset, BigDecimal pnl) {
        List<String> conflicts = new ArrayList<>();
        if (!sameLong(row.get("strategy_id"), order.getStrategyId())) {
            conflicts.add("strategy_id");
        }
        if (!sameLong(row.get("strategy_instance_id"), order.getStrategyInstanceId())) {
            conflicts.add("strategy_instance_id");
        }
        if (!Objects.equals(row.get("fill_role"), intent.get("fill_role"))) {
            conflicts.add("fill_role");
        }
        if (!Objects.equals(row.get("position_side"), intent.get("position_side"))) {
            conflicts.add("position_side");
        }
        if (!Objects.equals(row.get("position_cycle_key"), intent.get("position_cycle_key"))) {
            conflicts.add("position_cycle_key");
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
            throw new StrategyFillConflictException("已分配的 Binance 成交归属与新事实冲突，禁止覆盖原始持仓份额" + " [exchangeTradeId=" + fill.tradeId() + ", symbol=" + fill.symbol() + ", exchangeOrderId=" + fill.orderId() + ", storedStrategyInstanceId=" + row.get("strategy_instance_id") + ", incomingStrategyInstanceId=" + order.getStrategyInstanceId() + ", conflictingFields=" + String.join(",", conflicts) + "]");
        }
    }

    private static boolean sameLong(Object actual, Long expected) {
        return actual instanceof Number n && Objects.equals(n.longValue(), expected);
    }

    private static boolean sameDecimal(Object actual, BigDecimal expected) {
        return actual instanceof BigDecimal b && b.compareTo(expected) == 0;
    }

    private static boolean sameTime(Object actual, LocalDateTime expected) {
        // MySQL DATETIME stores this column at second precision and rounds fractional seconds.
        LocalDateTime stored;
        if (actual instanceof CharSequence text) {
            try {
                stored = LocalDateTime.parse(text.toString().trim().replace(' ', 'T'));
            } catch (java.time.format.DateTimeParseException ignored) {
                return false;
            }
        } else if (actual instanceof java.sql.Timestamp timestamp) {
            stored = timestamp.toLocalDateTime();
        } else if (actual instanceof LocalDateTime time) {
            stored = time;
        } else {
            return false;
        }
        LocalDateTime persistedPrecision = expected.truncatedTo(ChronoUnit.SECONDS);
        if (expected.getNano() >= 500_000_000) {
            persistedPrecision = persistedPrecision.plusSeconds(1);
        }
        return stored.truncatedTo(ChronoUnit.SECONDS).equals(persistedPrecision);
    }

    /**
     * 将已确认成交归属到产生它的策略订单和持仓周期。
     */
    @Transactional(rollbackFor = Exception.class, noRollbackFor = {StrategyFillConflictException.class, IllegalStateException.class})
    public void allocate(ExchangeGateway.TradeSnapshot fill, QuantOrder order, Long credentialId) {
        if (fill == null || order == null || credentialId == null || fill.tradeId() == null || fill.tradeId() <= 0
            || fill.orderId() == null || fill.orderId() <= 0 || fill.quantity() == null || fill.quantity().signum() <= 0
            || fill.price() == null || fill.price().signum() <= 0 || fill.symbol() == null || fill.symbol().isBlank()
            || order.getStrategyId() == null || order.getStrategyInstanceId() == null || order.getCredentialId() == null
            || order.getExchangeOrderId() == null || order.getSymbol() == null || order.getSymbol().isBlank()) {
            throw new IllegalStateException("缺少交易所成交或可证明的策略订单归属，不得分配成交");
        }
        if (!credentialId.equals(order.getCredentialId()) || !fill.orderId().equals(order.getExchangeOrderId())
            || !fill.symbol().equalsIgnoreCase(order.getSymbol())) {
            throw new StrategyFillConflictException("交易所成交与本地策略订单的账户、交易对或交易所订单 ID 冲突，不得分配成交");
        }
        String symbol = fill.symbol().toUpperCase(Locale.ROOT);
        QuantOrder lockedOrder = orders.selectOne(new LambdaQueryWrapper<QuantOrder>()
            .eq(QuantOrder::getCredentialId, credentialId)
            .eq(QuantOrder::getSymbol, symbol)
            .eq(QuantOrder::getExchangeOrderId, fill.orderId())
            .eq(QuantOrder::getStrategyId, order.getStrategyId())
            .eq(QuantOrder::getStrategyInstanceId, order.getStrategyInstanceId())
            .last("FOR UPDATE"));
        if (lockedOrder == null || !credentialId.equals(lockedOrder.getCredentialId())
            || !symbol.equalsIgnoreCase(lockedOrder.getSymbol())
            || !Objects.equals(fill.orderId(), lockedOrder.getExchangeOrderId())
            || !Objects.equals(order.getStrategyId(), lockedOrder.getStrategyId())
            || !Objects.equals(order.getStrategyInstanceId(), lockedOrder.getStrategyInstanceId())
            || !Objects.equals(lockedOrder.getClientOrderId(), order.getClientOrderId())) {
            throw new StrategyFillConflictException("成交分配无法锁定并确认对应的本地策略订单");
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
        Map<String, Object> intent = orderIntents.find(credentialId, symbol, fill.orderId());
        if (intent == null || intent.get("strategy_id") == null || intent.get("strategy_instance_id") == null
            || !(intent.get("position_cycle_key") instanceof String cycleKey) || cycleKey.isBlank()
            || !(intent.get("position_side") instanceof String positionSide) || positionSide.isBlank()
            || !(intent.get("fill_role") instanceof String role) || role.isBlank()
            || !(intent.get("exchange_side") instanceof String intentSide) || intentSide.isBlank()
            || (order.getClientOrderId() == null) != (intent.get("client_order_id") == null)) {
            throw new IllegalStateException("缺少与策略订单一致的持仓周期及开平仓意图，不得分配成交");
        }
        if (!Set.of("LONG", "SHORT").contains(positionSide) || !Set.of("OPEN", "CLOSE").contains(role)
            || !Set.of("BUY", "SELL").contains(intentSide)) {
            throw new StrategyFillConflictException("策略订单意图包含非法持仓方向、开平仓角色或交易方向");
        }
        if (!sameLong(intent.get("strategy_id"), order.getStrategyId())
            || !sameLong(intent.get("strategy_instance_id"), order.getStrategyInstanceId())
            || !Objects.equals(order.getClientOrderId(), intent.get("client_order_id"))
            || !Objects.equals(fill.side().toUpperCase(Locale.ROOT), intentSide)
            || fill.positionSide() != null && !Set.of(positionSide, "BOTH").contains(fill.positionSide().toUpperCase(Locale.ROOT))) {
            throw new StrategyFillConflictException("成交与不可变策略订单意图的策略实例、方向或订单身份冲突");
        }
        String expectedSide = ("LONG".equals(positionSide) == "OPEN".equals(role)) ? "BUY" : "SELL";
        if (!expectedSide.equals(fill.side().toUpperCase(Locale.ROOT))) {
            throw new StrategyFillConflictException("成交方向与不可变策略订单意图冲突，不得分配成交");
        }
        Map<String, Object> existing = mapper.getAllocation(credentialId, symbol, fill.tradeId());
        if (existing != null) {
            verifyImmutable(existing, fill, order, intent, fee, feeAsset, pnl);
            return;
        }
        try {
            mapper.insertAllocation(credentialId, symbol, fill.tradeId(), fill.orderId(), order.getStrategyId(), order.getStrategyInstanceId(),
                fill.side().toUpperCase(Locale.ROOT), positionSide, role, cycleKey, fill.quantity(), fill.price(), fee, feeAsset, pnl, when);
        } catch (DuplicateKeyException race) {
            // A second reconciler may have committed the same exchange fill.
            existing = mapper.getAllocationForUpdate(credentialId, symbol, fill.tradeId());
            if (existing == null) {
                throw race;
            }
            verifyImmutable(existing, fill, order, intent, fee, feeAsset, pnl);
        }
    }
}
