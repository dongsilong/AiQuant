package org.dromara.quant.execution;

import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.TradingSymbolValidator;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.order.domain.QuantOrder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.Map;

/**
 * Durable attribution of a proven exchange-accepted strategy order.
 * Normal dispatch requires the immutable pre-dispatch record to supply logical side and cycle identity.
 * Legacy reconstruction additionally requires an exact confirmed execution record, a matching order-ledger row,
 * and a complete ordered fill sequence; ambiguous or conflicting facts fail closed.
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
        record(credentialId, strategyId, instanceId, operation, request, accepted, null, null);
    }

    public void record(long credentialId, long strategyId, long instanceId, String operation, ExchangeGateway.OrderRequest request,
                       ExchangeGateway.OrderResult accepted, String expectedPositionCycleKey) {
        record(credentialId, strategyId, instanceId, operation, request, accepted, expectedPositionCycleKey, null);
    }

    public void record(long credentialId, long strategyId, long instanceId, String operation, ExchangeGateway.OrderRequest request,
                       ExchangeGateway.OrderResult accepted, String expectedPositionCycleKey, String expectedIdempotencyKey) {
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
            || expectedPositionCycleKey != null && !expectedPositionCycleKey.equals(cycleKey)
            || expectedIdempotencyKey != null && !expectedIdempotencyKey.equals(pre.get("idempotency_key"))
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
     * 从迁移前 TESTNET 的订单账本与执行幂等记录重建可证明的策略订单来源。
     * 持仓周期键由完整成交时间序列确定，不从当前持仓或订单方向单独推测。
     */
    @Transactional(rollbackFor = Exception.class)
    public void recordLegacyVerified(QuantOrder order, QuantExecutionRecord execution,
                                     StrategyPositionAccounting.PositionSide positionSide,
                                     StrategyPositionAccounting.Role role, String positionCycleKey) {
        if (order == null || execution == null || positionSide == null || role == null
            || order.getCredentialId() == null || order.getCredentialId() <= 0
            || order.getStrategyId() == null || order.getStrategyId() <= 0
            || order.getStrategyInstanceId() == null || order.getStrategyInstanceId() <= 0
            || order.getExchangeOrderId() == null || order.getExchangeOrderId() <= 0
            || order.getClientOrderId() == null || order.getClientOrderId().isBlank()
            || order.getSymbol() == null || execution.getSymbol() == null
            || positionCycleKey == null || positionCycleKey.isBlank() || execution.getExecutionStatus() == null
            || !java.util.Set.of("CONFIRMED", "RECOVERED").contains(execution.getExecutionStatus())
            || !java.util.Objects.equals(order.getCredentialId(), execution.getCredentialId())
            || !java.util.Objects.equals(order.getStrategyId(), execution.getStrategyId())
            || !java.util.Objects.equals(order.getStrategyInstanceId(), execution.getStrategyInstanceId())
            || !java.util.Objects.equals(order.getExchangeOrderId(), execution.getExchangeOrderId())
            || !java.util.Objects.equals(order.getClientOrderId(), execution.getClientOrderId())
            || !role.name().equalsIgnoreCase(execution.getOperationType())
            || !TradingSymbolValidator.normalize(order.getSymbol()).equals(TradingSymbolValidator.normalize(execution.getSymbol()))
            || !java.util.Objects.equals(order.getReduceOnly(), role == StrategyPositionAccounting.Role.CLOSE)) {
            throw new IllegalStateException("历史 TESTNET 订单缺少可核验的执行来源或持仓周期事实");
        }
        String symbol = TradingSymbolValidator.normalize(order.getSymbol());
        String side = order.getSide() == null ? null : order.getSide().toUpperCase(Locale.ROOT);
        String logicalPositionSide = positionSide.name();
        String expectedSide = (positionSide == StrategyPositionAccounting.PositionSide.LONG)
            == (role == StrategyPositionAccounting.Role.OPEN) ? "BUY" : "SELL";
        String exchangePositionSide = order.getPositionSide() == null ? null : order.getPositionSide().toUpperCase(Locale.ROOT);
        if (!expectedSide.equals(side) || exchangePositionSide == null
            || !java.util.Set.of("BOTH", logicalPositionSide).contains(exchangePositionSide)) {
            throw new IllegalStateException("历史 TESTNET 订单方向与持仓方向冲突，拒绝重建来源");
        }
        try {
            if (mapper.insert(order.getCredentialId(), symbol, order.getExchangeOrderId(), order.getStrategyId(),
                order.getStrategyInstanceId(), logicalPositionSide, role.name(), positionCycleKey, side,
                order.getClientOrderId()) != 1) {
                throw new IllegalStateException("历史 TESTNET 策略订单来源未能持久化");
            }
        } catch (DuplicateKeyException replay) {
            Map<String, Object> prior = mapper.find(order.getCredentialId(), symbol, order.getExchangeOrderId());
            if (prior == null || !equalsId(prior.get("strategy_id"), order.getStrategyId())
                || !equalsId(prior.get("strategy_instance_id"), order.getStrategyInstanceId())
                || !role.name().equals(prior.get("fill_role"))
                || !logicalPositionSide.equals(prior.get("position_side"))
                || !side.equals(prior.get("exchange_side"))
                || !order.getClientOrderId().equals(prior.get("client_order_id"))) {
                throw new IllegalStateException("历史 TESTNET 策略订单来源与既有不可变记录冲突", replay);
            }
            if (prior.get("position_cycle_key") == null) {
                int updated = mapper.backfillLegacyPositionCycleKey(order.getCredentialId(), symbol, order.getExchangeOrderId(),
                    order.getStrategyId(), order.getStrategyInstanceId(), logicalPositionSide, role.name(), side,
                    order.getClientOrderId(), positionCycleKey);
                if (updated != 1) {
                    Map<String, Object> latest = mapper.find(order.getCredentialId(), symbol, order.getExchangeOrderId());
                    if (latest == null || !positionCycleKey.equals(latest.get("position_cycle_key"))) {
                        throw new IllegalStateException("旧策略订单周期键回填失败或发生并发冲突", replay);
                    }
                }
            } else if (!positionCycleKey.equals(prior.get("position_cycle_key"))) {
                throw new IllegalStateException("历史 TESTNET 策略订单周期键与既有记录冲突", replay);
            }
        }
    }

    /**
     * TESTNET 策略订单接受后，只能绑定到发送前已持久化的持仓周期来源。
     * 不允许在接受后凭订单方向补造预派发归属。
     */
    public void recordAccepted(long credentialId, long strategyId, long instanceId, String operation,
                               ExchangeGateway.OrderRequest request, ExchangeGateway.OrderResult accepted,
                               String positionCycleKey, String idempotencyKey) {
        String role = operation == null ? null : operation.toUpperCase(Locale.ROOT);
        if (credentialId <= 0 || strategyId <= 0 || instanceId <= 0 || request == null || accepted == null
            || accepted.orderId() == null || accepted.orderId() <= 0
            || request.symbol() == null || request.symbol().isBlank() || request.clientOrderId() == null || request.clientOrderId().isBlank()
            || accepted.clientOrderId() == null || !request.clientOrderId().equals(accepted.clientOrderId())
            || positionCycleKey == null || positionCycleKey.isBlank() || request.positionSide() == null
            || !java.util.Set.of("OPEN", "CLOSE").contains(role)
            || request.side() == null || !java.util.Set.of("BUY", "SELL").contains(request.side().toUpperCase(Locale.ROOT))) {
            throw new IllegalStateException("缺少 TESTNET 策略订单的确定身份或持仓周期键");
        }
        String side = request.side().toUpperCase(Locale.ROOT);
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalStateException("TESTNET 策略订单的幂等标识无效");
        }
        String positionSide = role.equals("OPEN")
            ? ("BUY".equals(side) ? "LONG" : "SHORT")
            : ("SELL".equals(side) ? "LONG" : "SHORT");
        String expected = (positionSide.equals("LONG") == role.equals("OPEN")) ? "BUY" : "SELL";
        if (!expected.equals(side) || role.equals("OPEN") && request.reduceOnly()
            || role.equals("CLOSE") && !request.reduceOnly()) {
            throw new IllegalStateException("TESTNET 策略订单开平仓方向与持仓方向冲突");
        }
        record(credentialId, strategyId, instanceId, role, request, accepted, positionCycleKey, idempotencyKey);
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
