package org.dromara.quant.execution.spi;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.risk.OpenCapacityService;

/**
 * 公共交易准备结果的稳定快照。
 *
 * <p>只暴露策略准入和执行计划需要的交易模式、交易规则及过期时间；
 * 交易准备服务的缓存、刷新和校验实现不泄漏到策略层。</p>
 */
public record RuntimeTradingPreparationSnapshot(
    ExchangeGateway.PositionMode positionMode,
    ExchangeGateway.SymbolRule rule,
    long expiresAtNanos
) {
    public static final class PreparationInProgressException extends OpenCapacityService.CapacityBlockedException {
        public PreparationInProgressException(String message) {
            super(message);
        }
    }
}
