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
    private static final long NON_LIVE_LEASE_EPOCH = 0L;

    private final LiveOrderDispatchMapper mapper;

    @Transactional(rollbackFor = Exception.class)
    public void recordTestnetOpenIntent(Long credentialId, Long strategyId, Long instanceId, String symbol,
                                        String idempotencyKey, String clientOrderId, String positionSide,
                                        String exchangeSide, String positionCycleKey) {
        recordTestnetStrategyOrderIntent(credentialId, strategyId, instanceId, symbol, idempotencyKey,
            clientOrderId, "OPEN", positionSide, exchangeSide, false, positionCycleKey);
    }

    @Transactional(rollbackFor = Exception.class)
    public void recordTestnetStrategyOrderIntent(Long credentialId, Long strategyId, Long instanceId, String symbol,
                                                 String idempotencyKey, String clientOrderId, String operation,
                                                 String positionSide, String exchangeSide, boolean reduceOnly,
                                                 String positionCycleKey) {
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
            || positionCycleKey == null || positionCycleKey.isBlank()
            || !(opening || closing)
            || normalizedPositionSide == null || !java.util.Set.of("LONG", "SHORT").contains(normalizedPositionSide)
            || !java.util.Objects.equals(expectedExchangeSide, normalizedExchangeSide)
            || reduceOnly != closing) {
            throw new IllegalArgumentException("TESTNET 策略预派发订单身份、持仓方向或开平仓标记不完整");
        }
        if (mapper.insertPreDispatchIntentWithCycle(credentialId, symbol.toUpperCase(java.util.Locale.ROOT),
            idempotencyKey, clientOrderId, strategyId, instanceId, normalizedOperation, normalizedPositionSide, normalizedExchangeSide,
            NON_LIVE_LEASE_EPOCH, positionCycleKey) != 1) {
            throw new IllegalStateException("TESTNET 策略预派发来源记录未能持久化，拒绝发送订单");
        }
    }
}
