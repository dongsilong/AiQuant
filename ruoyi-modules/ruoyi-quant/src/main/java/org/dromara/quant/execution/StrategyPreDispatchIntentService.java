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
        String normalizedPositionSide = positionSide == null ? null : positionSide.toUpperCase(java.util.Locale.ROOT);
        String normalizedExchangeSide = exchangeSide == null ? null : exchangeSide.toUpperCase(java.util.Locale.ROOT);
        if (credentialId == null || credentialId <= 0 || strategyId == null || strategyId <= 0
            || instanceId == null || instanceId <= 0 || symbol == null || symbol.isBlank()
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()
            || positionCycleKey == null || positionCycleKey.isBlank()
            || normalizedPositionSide == null || !java.util.Set.of("LONG", "SHORT").contains(normalizedPositionSide)
            || normalizedExchangeSide == null
            || !("LONG".equals(normalizedPositionSide) && "BUY".equals(normalizedExchangeSide)
                || "SHORT".equals(normalizedPositionSide) && "SELL".equals(normalizedExchangeSide))) {
            throw new IllegalArgumentException("TESTNET 策略预派发订单身份或持仓方向不完整");
        }
        if (mapper.insertPreDispatchIntentWithCycle(credentialId, symbol.toUpperCase(java.util.Locale.ROOT),
            idempotencyKey, clientOrderId, strategyId, instanceId, "OPEN", normalizedPositionSide, normalizedExchangeSide,
            NON_LIVE_LEASE_EPOCH, positionCycleKey) != 1) {
            throw new IllegalStateException("TESTNET 策略预派发来源记录未能持久化，拒绝发送订单");
        }
    }
}
