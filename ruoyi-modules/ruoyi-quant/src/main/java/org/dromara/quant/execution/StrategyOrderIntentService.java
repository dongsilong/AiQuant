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
     * 从精确恢复的本地订单补齐不可变策略订单意图和本地订单归属。
     *
     * <p>只允许使用相同 clientOrderId 对应的预派发意图或已有不可变订单意图，
     * 不会根据方向或账户聚合持仓推断策略归属。
     */
    public boolean promoteRecoveredOrder(long credentialId, org.dromara.quant.order.domain.QuantOrder order) {
        if (credentialId <= 0 || order == null || order.getId() == null || order.getExchangeOrderId() == null
            || order.getExchangeOrderId() <= 0 || order.getSymbol() == null || order.getSymbol().isBlank()
            || order.getClientOrderId() == null || order.getClientOrderId().isBlank()
            || order.getSide() == null || order.getSide().isBlank()) {
            return false;
        }
        String symbol = order.getSymbol().trim().toUpperCase(Locale.ROOT);
        String side = order.getSide().trim().toUpperCase(Locale.ROOT);
        Map<String, Object> pre = mapper.pendingByClient(credentialId, symbol, order.getClientOrderId());
        Map<String, Object> intent = mapper.find(credentialId, symbol, order.getExchangeOrderId());
        if (pre == null && intent == null) {
            try {
                mapper.promoteRecoveredHedgeOpen(order.getId(), credentialId, symbol,
                    order.getExchangeOrderId(), order.getClientOrderId());
            } catch (DuplicateKeyException replay) {
                // A concurrent recovery may have inserted the same immutable round-derived intent.
            }
            intent = mapper.find(credentialId, symbol, order.getExchangeOrderId());
            if (intent == null) {
                return false;
            }
        }
        if (pre != null && (!equalsId(pre.get("credential_id"), credentialId)
            || !symbol.equalsIgnoreCase(String.valueOf(pre.get("symbol")))
            || !order.getClientOrderId().equals(pre.get("client_order_id")))) {
            throw new IllegalStateException("恢复订单与预派发意图的账户、交易对或客户端订单号冲突");
        }

        boolean protectionChild = order.getIdempotencyKey() != null && order.getIdempotencyKey().startsWith("PROTECTION_CHILD:");
        String role = text(pre == null ? intent.get("fill_role") : pre.get("operation_type"));
        String positionSide = text(pre == null ? intent.get("position_side") : pre.get("position_side"));
        String exchangeSide = text(pre == null ? intent.get("exchange_side") : pre.get("exchange_side"));
        Object cycleValue = pre == null ? intent.get("position_cycle_key") : pre.get("position_cycle_key");
        Object keyValue = pre == null ? null : pre.get("idempotency_key");
        Long strategyId = numericId(pre == null ? intent.get("strategy_id") : pre.get("strategy_id"));
        Long instanceId = numericId(pre == null ? intent.get("strategy_instance_id") : pre.get("strategy_instance_id"));
        if (!("OPEN".equals(role) || "CLOSE".equals(role))
            || !("LONG".equals(positionSide) || "SHORT".equals(positionSide))
            || !side.equals(exchangeSide)
            || !(cycleValue instanceof String cycleKey) || cycleKey.isBlank()
            || strategyId == null || instanceId == null
            || order.getStrategyId() != null && !strategyId.equals(order.getStrategyId())
            || order.getStrategyInstanceId() != null && !instanceId.equals(order.getStrategyInstanceId())
            || order.getPositionSide() != null && !("BOTH".equalsIgnoreCase(order.getPositionSide())
                || positionSide.equalsIgnoreCase(order.getPositionSide()))
            || !protectionChild && order.getReduceOnly() != null && order.getReduceOnly() != "CLOSE".equals(role)
            || !expectedExchangeSide(positionSide, role).equals(side)) {
            throw new IllegalStateException("恢复订单与不可变策略意图的策略、方向、角色或持仓周期冲突");
        }

        if (intent == null) {
            if (!(keyValue instanceof String key) || key.isBlank()) {
                return false;
            }
            try {
                mapper.promote(credentialId, symbol, key, order.getClientOrderId(), order.getExchangeOrderId());
            } catch (DuplicateKeyException replay) {
                // Another recovery worker may have promoted the same exact intent.
            }
            intent = mapper.find(credentialId, symbol, order.getExchangeOrderId());
            if (intent == null) {
                return false;
            }
        }

        String intentRole = text(intent.get("fill_role"));
        String intentPositionSide = text(intent.get("position_side"));
        if (!equalsId(intent.get("strategy_id"), strategyId)
            || !equalsId(intent.get("strategy_instance_id"), instanceId)
            || !Objects.equals(intentRole, role)
            || !Objects.equals(intentPositionSide, positionSide)
            || !Objects.equals(text(intent.get("exchange_side")), side)
            || !Objects.equals(stringValue(intent.get("client_order_id")), order.getClientOrderId())
            || !Objects.equals(stringValue(intent.get("position_cycle_key")), cycleKey)) {
            throw new IllegalStateException("恢复订单的不可变策略订单意图与预派发来源冲突");
        }

        if (protectionChild) {
            // An exact hedge-side BUY/SHORT or SELL/LONG child can legitimately carry Binance reduceOnly=false.
            // Do not rewrite the venue flag or bypass the durable algo-to-child binding.
            if (pre != null || !Objects.equals(order.getCredentialId(), credentialId) || !"CLOSE".equals(role)
                || mapper.countVerifiedTerminalProtectionChild(order.getId()) != 1) {
                throw new IllegalStateException("保护子订单缺少已核实的终态 Algo 绑定，不得恢复成交归属");
            }
            return true;
        }

        boolean reduceOnly = "CLOSE".equals(role);
        int bound = mapper.bindRecoveredOrder(order.getId(), credentialId, symbol, order.getExchangeOrderId(),
            order.getClientOrderId(), strategyId, instanceId, positionSide, reduceOnly);
        if (bound != 1 && mapper.countExactRecoveredBinding(order.getId(), credentialId, symbol,
            order.getExchangeOrderId(), order.getClientOrderId(), strategyId, instanceId,
            positionSide, reduceOnly) != 1) {
            throw new IllegalStateException("精确恢复订单无法绑定到不可变策略实例身份");
        }
        order.setStrategyId(strategyId);
        order.setStrategyInstanceId(instanceId);
        if (order.getPositionSide() == null) {
            order.setPositionSide(positionSide);
        }
        order.setReduceOnly(reduceOnly);
        return true;
    }

    private static Long numericId(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof CharSequence text) {
            try {
                return Long.valueOf(text.toString());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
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
        // The same FINISHED algo is commonly verified again during recovery.
        // Avoid a failed INSERT for an already recorded immutable child.
        Map<String, Object> prior = mapper.find(credentialId, normalizedSymbol, orderId);
        if (prior != null) {
            requireMatchingProtectionChild(prior, strategyId, instanceId, positionCycleKey,
                normalizedPositionSide, normalizedExchangeSide, clientOrderId, null);
            return;
        }
        try {
            if (mapper.insert(credentialId, normalizedSymbol, orderId, strategyId, instanceId,
                normalizedPositionSide, "CLOSE", positionCycleKey, normalizedExchangeSide, clientOrderId) != 1) {
                throw new IllegalStateException("Verified protection child close intent was not persisted");
            }
        } catch (DuplicateKeyException replay) {
            // Preserve the unique-key race safety: another node might insert after our read.
            requireMatchingProtectionChild(mapper.find(credentialId, normalizedSymbol, orderId),
                strategyId, instanceId, positionCycleKey, normalizedPositionSide, normalizedExchangeSide, clientOrderId, replay);
        }
    }

    private static void requireMatchingProtectionChild(Map<String, Object> prior, long strategyId, long instanceId,
            String positionCycleKey, String positionSide, String exchangeSide, String clientOrderId,
            DuplicateKeyException replay) {
        if (prior == null || !equalsId(prior.get("strategy_id"), strategyId)
            || !equalsId(prior.get("strategy_instance_id"), instanceId)
            || !"CLOSE".equals(prior.get("fill_role"))
            || !positionSide.equals(prior.get("position_side"))
            || !positionCycleKey.equals(prior.get("position_cycle_key"))
            || !exchangeSide.equals(prior.get("exchange_side"))
            || !clientOrderId.equals(prior.get("client_order_id"))) {
            throw new IllegalStateException("Conflicting immutable protection child order identity", replay);
        }
    }

}
