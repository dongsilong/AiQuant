package org.dromara.quant.execution;

import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Durable attribution of a proven exchange-accepted strategy order.
 * Never infers position ownership from BUY/SELL or mutable order state.
 * Exchange BOTH is accepted only when the exact immutable pre-dispatch record
 * supplies its logical LONG/SHORT side and persisted position-cycle key.
 * Missing identifiers, missing cycle identity, and conflicting replays fail closed.
 * <p>
 * This operation must run after Binance acceptance plus local order-ledger
 * persistence. Schema V09 and the position-cycle migration are prerequisites.
 */
@Service
@RequiredArgsConstructor
public class StrategyOrderIntentService {
    @NonNull private final StrategyOrderIntentMapper mapper;



    private static boolean equalsId(Object actual, long expected) {
        return actual instanceof Number n && n.longValue() == expected;
    }

    /**
     * 持久化策略订单意图和幂等键，供崩溃恢复精确对账。
     */
    public void record(long credentialId, long strategyId, long instanceId, String operation, ExchangeGateway.OrderRequest request, ExchangeGateway.OrderResult accepted) {
        if (credentialId <= 0 || strategyId <= 0 || instanceId <= 0 || request == null || accepted == null || accepted.orderId() == null || accepted.orderId() <= 0
            || request.symbol() == null || request.symbol().isBlank() || request.clientOrderId() == null || request.clientOrderId().isBlank()
            || accepted.clientOrderId() == null || !request.clientOrderId().equals(accepted.clientOrderId()) || request.positionSide() == null
            || !java.util.Set.of("LONG", "SHORT", "BOTH").contains(request.positionSide().toUpperCase(Locale.ROOT))
            || operation == null || !java.util.Set.of("OPEN", "CLOSE").contains(operation.toUpperCase(Locale.ROOT))
            || request.side() == null || !java.util.Set.of("BUY", "SELL").contains(request.side().toUpperCase(Locale.ROOT))) {
            throw new IllegalStateException("Cannot establish unambiguous immutable strategy order intent");
        }
        String role = operation.toUpperCase(Locale.ROOT);
        String side = request.side().toUpperCase(Locale.ROOT);
        String requestedPositionSide = request.positionSide().toUpperCase(Locale.ROOT);
        String symbol = request.symbol().toUpperCase(Locale.ROOT);
        Map<String, Object> pre = mapper.pendingByClient(credentialId, symbol, request.clientOrderId());
        if (pre == null || !equalsId(pre.get("strategy_id"), strategyId) || !equalsId(pre.get("strategy_instance_id"), instanceId)
            || !symbol.equals(pre.get("symbol")) || !role.equals(pre.get("operation_type"))
            || !side.equals(pre.get("exchange_side")) || !request.clientOrderId().equals(pre.get("client_order_id"))
            || !(pre.get("position_cycle_key") instanceof String cycleKey) || cycleKey.isBlank()
            || !(pre.get("position_side") instanceof String positionSide)
            || !java.util.Set.of("LONG", "SHORT").contains(positionSide)) {
            throw new IllegalStateException("Missing or conflicting immutable pre-dispatch strategy cycle identity");
        }
        if (!"BOTH".equals(requestedPositionSide) && !requestedPositionSide.equals(positionSide)) {
            throw new IllegalStateException("Exchange order position side conflicts with immutable strategy intent");
        }
        String expected = ((positionSide.equals("LONG")) == role.equals("OPEN")) ? "BUY" : "SELL";
        if (!side.equals(expected) || role.equals("CLOSE") && !request.reduceOnly() || role.equals("OPEN") && request.reduceOnly()) {
            throw new IllegalStateException("Order role, position side and execution direction conflict");
        }
        try {
            if (mapper.insert(credentialId, symbol, accepted.orderId(), strategyId, instanceId, positionSide, role, cycleKey, side, request.clientOrderId()) != 1) {
                throw new IllegalStateException("Strategy order intent was not persisted");
            }
        } catch (DuplicateKeyException replay) {
            Map<String, Object> prior = mapper.find(credentialId, symbol, accepted.orderId());
            if (prior == null || !equalsId(prior.get("strategy_id"), strategyId)
                || !equalsId(prior.get("strategy_instance_id"), instanceId) || !role.equals(prior.get("fill_role"))
                || !positionSide.equals(prior.get("position_side")) || !cycleKey.equals(prior.get("position_cycle_key"))
                || !side.equals(prior.get("exchange_side")) || !request.clientOrderId().equals(prior.get("client_order_id"))) {
                throw new IllegalStateException("Conflicting immutable strategy order identity", replay);
            }
        }
    }

    /**
     * 从精确恢复的本地订单补齐不可变策略订单意图。
     *
     * <p>只允许提升此前已持久化的预派发意图；不会根据订单方向或当前账户持仓推断策略归属。
     */
    public boolean promoteRecoveredOrder(long credentialId, org.dromara.quant.order.domain.QuantOrder order) {
        if (credentialId <= 0 || order == null || order.getExchangeOrderId() == null
            || order.getExchangeOrderId() <= 0 || order.getStrategyId() == null
            || order.getStrategyInstanceId() == null || order.getSymbol() == null || order.getSymbol().isBlank()
            || order.getClientOrderId() == null || order.getClientOrderId().isBlank()
            || order.getSide() == null || order.getSide().isBlank()) {
            return false;
        }
        String symbol = order.getSymbol().trim().toUpperCase(Locale.ROOT);
        String side = order.getSide().trim().toUpperCase(Locale.ROOT);
        Map<String, Object> existing = mapper.find(credentialId, symbol, order.getExchangeOrderId());
        if (existing != null) {
            if (!matchesRecoveredIntent(existing, order, side)) {
                throw new IllegalStateException("已存在的策略订单意图与恢复订单身份冲突");
            }
            return true;
        }

        Map<String, Object> pre = mapper.pendingByClient(credentialId, symbol, order.getClientOrderId());
        if (pre == null || !equalsId(pre.get("credential_id"), credentialId)
            || !symbol.equalsIgnoreCase(String.valueOf(pre.get("symbol")))
            || !equalsId(pre.get("strategy_id"), order.getStrategyId())
            || !equalsId(pre.get("strategy_instance_id"), order.getStrategyInstanceId())
            || !order.getClientOrderId().equals(pre.get("client_order_id"))) {
            return false;
        }
        String role = text(pre.get("operation_type"));
        String positionSide = text(pre.get("position_side"));
        String exchangeSide = text(pre.get("exchange_side"));
        Object cycleValue = pre.get("position_cycle_key");
        Object keyValue = pre.get("idempotency_key");
        if (!("OPEN".equals(role) || "CLOSE".equals(role))
            || !("LONG".equals(positionSide) || "SHORT".equals(positionSide))
            || !side.equals(exchangeSide)
            || !(cycleValue instanceof String cycleKey) || cycleKey.isBlank()
            || !(keyValue instanceof String key) || key.isBlank()
            || order.getPositionSide() != null && !("BOTH".equalsIgnoreCase(order.getPositionSide())
                || positionSide.equalsIgnoreCase(order.getPositionSide()))
            || order.getReduceOnly() != null && order.getReduceOnly() != "CLOSE".equals(role)) {
            throw new IllegalStateException("恢复订单与不可变预派发意图的方向、角色或持仓周期冲突");
        }
        if (!expectedExchangeSide(positionSide, role).equals(side)) {
            throw new IllegalStateException("恢复订单买卖方向与不可变预派发意图冲突");
        }
        try {
            int inserted = mapper.promote(credentialId, symbol, key, order.getClientOrderId(), order.getExchangeOrderId());
            if (inserted == 1) {
                return true;
            }
        } catch (DuplicateKeyException replay) {
            // Another recovery worker may have promoted the same exact intent.
        }
        existing = mapper.find(credentialId, symbol, order.getExchangeOrderId());
        if (existing != null && matchesRecoveredIntent(existing, order, side)) {
            return true;
        }
        return false;
    }

    private static boolean matchesRecoveredIntent(Map<String, Object> intent,
                                                  org.dromara.quant.order.domain.QuantOrder order,
                                                  String side) {
        String positionSide = text(intent.get("position_side"));
        String role = text(intent.get("fill_role"));
        return equalsId(intent.get("strategy_id"), order.getStrategyId())
            && equalsId(intent.get("strategy_instance_id"), order.getStrategyInstanceId())
            && Objects.equals(text(intent.get("exchange_side")), side)
            && Objects.equals(stringValue(intent.get("client_order_id")), order.getClientOrderId())
            && ("LONG".equals(positionSide) || "SHORT".equals(positionSide))
            && ("OPEN".equals(role) || "CLOSE".equals(role))
            && expectedExchangeSide(positionSide, role).equals(side)
            && (order.getPositionSide() == null || "BOTH".equalsIgnoreCase(order.getPositionSide())
                || positionSide.equalsIgnoreCase(order.getPositionSide()))
            && (order.getReduceOnly() == null || order.getReduceOnly() == "CLOSE".equals(role));
    }

    private static String expectedExchangeSide(String positionSide, String role) {
        return (("LONG".equals(positionSide)) == "OPEN".equals(role)) ? "BUY" : "SELL";
    }

    private static String text(Object value) {
        return value == null ? null : value.toString().trim().toUpperCase(Locale.ROOT);
    }

    private static String stringValue(Object value) {
        return value == null ? null : value.toString();
    }

    /**
     * Persist a protection child only after ProtectionOrderJournalService has verified
     * the exact algo-to-child relationship and frozen cycle owner.
     */
    public void recordVerifiedProtectionChild(long credentialId, long strategyId, long instanceId,
                                              String symbol, String positionCycleKey, String positionSide,
                                              String exchangeSide, long orderId, String clientOrderId) {
        String normalizedSymbol = symbol == null ? null : symbol.toUpperCase(Locale.ROOT);
        String normalizedPositionSide = positionSide == null ? null : positionSide.toUpperCase(Locale.ROOT);
        String normalizedExchangeSide = exchangeSide == null ? null : exchangeSide.toUpperCase(Locale.ROOT);
        String expectedSide = "LONG".equals(normalizedPositionSide) ? "SELL"
            : "SHORT".equals(normalizedPositionSide) ? "BUY" : null;
        if (credentialId <= 0 || strategyId <= 0 || instanceId <= 0 || normalizedSymbol == null || normalizedSymbol.isBlank()
            || positionCycleKey == null || positionCycleKey.isBlank()
            || expectedSide == null || !expectedSide.equals(normalizedExchangeSide)
            || orderId <= 0 || clientOrderId == null || clientOrderId.isBlank()) {
            throw new IllegalStateException("Cannot persist a protection child without an exact verified strategy-cycle identity");
        }
        try {
            if (mapper.insert(credentialId, normalizedSymbol, orderId, strategyId, instanceId,
                normalizedPositionSide, "CLOSE", positionCycleKey, normalizedExchangeSide, clientOrderId) != 1) {
                throw new IllegalStateException("Verified protection child close intent was not persisted");
            }
        } catch (DuplicateKeyException replay) {
            Map<String, Object> prior = mapper.find(credentialId, normalizedSymbol, orderId);
            if (prior == null || !equalsId(prior.get("strategy_id"), strategyId)
                || !equalsId(prior.get("strategy_instance_id"), instanceId)
                || !"CLOSE".equals(prior.get("fill_role"))
                || !normalizedPositionSide.equals(prior.get("position_side"))
                || !positionCycleKey.equals(prior.get("position_cycle_key"))
                || !normalizedExchangeSide.equals(prior.get("exchange_side"))
                || !clientOrderId.equals(prior.get("client_order_id"))) {
                throw new IllegalStateException("Conflicting immutable protection child order identity", replay);
            }
        }
    }

}
