package org.dromara.quant.execution;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.mapper.LiveOrderDispatchMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persist TESTNET strategy-leg ownership before the first exchange side effect.
 * LIVE continues to persist the same fact atomically with its dispatch ticket.
 */
@Service
@RequiredArgsConstructor
public class StrategyPreDispatchIntentService {
    private final LiveOrderDispatchMapper mapper;

    @Transactional(rollbackFor = Exception.class)
    public void recordTestnetOpenIntent(Long credentialId, Long strategyId, Long instanceId, String symbol,
                                        String idempotencyKey, String clientOrderId, String positionSide,
                                        String exchangeSide, String positionCycleKey, long leaseEpoch) {
        recordTestnetStrategyOrderIntent(credentialId, strategyId, instanceId, symbol, idempotencyKey,
            clientOrderId, "OPEN", positionSide, exchangeSide, false, positionCycleKey, leaseEpoch);
    }

    @Transactional(rollbackFor = Exception.class)
    public void recordTestnetStrategyOrderIntent(Long credentialId, Long strategyId, Long instanceId, String symbol,
                                                 String idempotencyKey, String clientOrderId, String operation,
                                                 String positionSide, String exchangeSide, boolean reduceOnly,
                                                 String positionCycleKey, long leaseEpoch) {
        String normalizedOperation = operation == null ? null : operation.toUpperCase(java.util.Locale.ROOT);
        String normalizedPositionSide = positionSide == null ? null : positionSide.toUpperCase(java.util.Locale.ROOT);
        String normalizedExchangeSide = exchangeSide == null ? null : exchangeSide.toUpperCase(java.util.Locale.ROOT);
        boolean opening = "OPEN".equals(normalizedOperation);
        boolean closing = "CLOSE".equals(normalizedOperation);
        String expectedExchangeSide = normalizedPositionSide == null ? null
            : (("LONG".equals(normalizedPositionSide)) == opening ? "BUY" : "SELL");
        if (credentialId == null || credentialId <= 0 || strategyId == null || strategyId <= 0
            || instanceId == null || instanceId <= 0 || symbol == null || symbol.isBlank()
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()
            || positionCycleKey == null || positionCycleKey.isBlank() || leaseEpoch <= 0
            || !(opening || closing)
            || normalizedPositionSide == null || !java.util.Set.of("LONG", "SHORT").contains(normalizedPositionSide)
            || !java.util.Objects.equals(expectedExchangeSide, normalizedExchangeSide)
            || reduceOnly != closing) {
            throw new IllegalArgumentException("TESTNET 策略预派发订单身份、持仓方向或开平仓标记不完整");
        }
        if (mapper.insertTicket(credentialId, symbol.toUpperCase(java.util.Locale.ROOT), idempotencyKey,
            normalizedOperation, clientOrderId, instanceId, leaseEpoch) != 1) {
            throw new IllegalStateException("TESTNET 策略派发票据未能持久化，拒绝发送订单");
        }
        if (mapper.insertPreDispatchIntentWithCycle(credentialId, symbol.toUpperCase(java.util.Locale.ROOT),
            idempotencyKey, clientOrderId, strategyId, instanceId, normalizedOperation, normalizedPositionSide, normalizedExchangeSide,
            leaseEpoch, positionCycleKey) != 1) {
            throw new IllegalStateException("TESTNET 策略预派发来源记录未能持久化，拒绝发送订单");
        }
    }

    public void markTestnetAccepted(Long credentialId, String idempotencyKey, Long orderId) {
        if (orderId == null || orderId <= 0 || mapper.acknowledge(credentialId, idempotencyKey, orderId) != 1) {
            throw new IllegalStateException("TESTNET 策略派发票据未能确认交易所受理结果");
        }
    }

    public void markTestnetNotSent(Long credentialId, String idempotencyKey) {
        if (mapper.notSent(credentialId, idempotencyKey) != 1) {
            throw new IllegalStateException("TESTNET 策略派发票据未能确认请求未发送");
        }
    }

    public void markTestnetUnknown(Long credentialId, String idempotencyKey) {
        if (mapper.unknown(credentialId, idempotencyKey) != 1) {
            throw new IllegalStateException("TESTNET 策略派发票据未能转为待核查状态");
        }
    }
}
