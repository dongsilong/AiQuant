package org.dromara.quant.execution;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 已确认的策略开仓成交事实。
 *
 * <p>该类型只能在 PAPER 模拟成交结算完成，或 TESTNET/LIVE 订单已核实为 FILLED、
 * 且持仓快照与成交数量/方向一致后创建。订单 ACCEPTED、部分成交、查询失败和 UNKNOWN
 * 均不得转换为该事实。</p>
 *
 * @param credentialId 交易凭证 ID
 * @param strategyId 策略 ID
 * @param strategyInstanceId 策略实例 ID
 * @param positionId 已落库的持仓 ID
 * @param idempotencyKey 本次开仓幂等键
 * @param symbol 交易对
 * @param direction 持仓方向 LONG/SHORT
 * @param runMode 运行模式 PAPER/TESTNET/LIVE
 * @param executedQuantity 已确认成交数量
 * @param averagePrice 已确认持仓均价
 * @param confirmedAt 本地确认该成交事实的时间，不代表交易所首笔成交时间
 * @param exchangeOrderId 交易所订单 ID；PAPER 不提供
 * @param clientOrderId 交易所客户端订单 ID；PAPER 不提供
 * @param source 成交事实来源
 */
public record ConfirmedOpenExecution(
    Long credentialId,
    Long strategyId,
    Long strategyInstanceId,
    Long positionId,
    String idempotencyKey,
    String symbol,
    String direction,
    String runMode,
    BigDecimal executedQuantity,
    BigDecimal averagePrice,
    Instant confirmedAt,
    Long exchangeOrderId,
    String clientOrderId,
    Source source
) {
    public ConfirmedOpenExecution {
        if (credentialId == null || credentialId <= 0
            || strategyId == null || strategyId <= 0
            || strategyInstanceId == null || strategyInstanceId <= 0
            || positionId == null || positionId <= 0) {
            throw new IllegalArgumentException("已确认开仓事实缺少有效的账户、策略、实例或持仓标识");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()
            || symbol == null || symbol.isBlank()
            || !("LONG".equalsIgnoreCase(direction) || "SHORT".equalsIgnoreCase(direction))
            || !("PAPER".equalsIgnoreCase(runMode) || "TESTNET".equalsIgnoreCase(runMode) || "LIVE".equalsIgnoreCase(runMode))) {
            throw new IllegalArgumentException("已确认开仓事实的幂等键、交易对、方向或运行模式无效");
        }
        if (executedQuantity == null || executedQuantity.signum() <= 0
            || averagePrice == null || averagePrice.signum() <= 0
            || confirmedAt == null || source == null) {
            throw new IllegalArgumentException("已确认开仓事实的成交数量、均价、确认时间或来源无效");
        }
        if (source == Source.PAPER_SETTLEMENT) {
            if (!"PAPER".equalsIgnoreCase(runMode) || exchangeOrderId != null || clientOrderId != null) {
                throw new IllegalArgumentException("PAPER 成交事实不能携带交易所订单身份");
            }
        } else if ("PAPER".equalsIgnoreCase(runMode) || exchangeOrderId == null || exchangeOrderId <= 0) {
            throw new IllegalArgumentException("交易所成交事实必须来自 TESTNET/LIVE 且包含有效订单 ID");
        }
    }

    public enum Source {
        PAPER_SETTLEMENT,
        EXCHANGE_FILLED_ORDER
    }
}
