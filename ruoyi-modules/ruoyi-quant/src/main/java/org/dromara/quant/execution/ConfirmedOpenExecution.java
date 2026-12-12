package org.dromara.quant.execution;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 已确认的策略开仓事实。
 *
 * <p>订单维度事实与本地持仓维度事实分开表达。PAPER 仅有已结算持仓事实；
 * TESTNET/LIVE 必须确认订单进入终态且存在正成交量：FILLED 全部成交，或 CANCELED/EXPIRED/REJECTED 后保留的部分成交。
 * 订单均价允许未知，但不得使用委托价格代替。</p>
 *
 * @param credentialId 交易凭证 ID
 * @param strategyId 策略 ID
 * @param strategyInstanceId 策略实例 ID
 * @param positionId 已落库的持仓 ID
 * @param idempotencyKey 本次开仓幂等键
 * @param symbol 交易对
 * @param direction 持仓方向 LONG/SHORT
 * @param runMode 运行模式 PAPER/TESTNET/LIVE
 * @param orderExecutedQuantity 本次订单累计成交数量；PAPER 不存在
 * @param orderAveragePrice 本次订单累计成交均价；PAPER 不存在，交易所未返回时为空
 * @param positionQuantity 已确认的本地持仓数量
 * @param positionAveragePrice 已确认的本地持仓均价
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
    BigDecimal orderExecutedQuantity,
    BigDecimal orderAveragePrice,
    BigDecimal positionQuantity,
    BigDecimal positionAveragePrice,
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
        if (positionQuantity == null || positionQuantity.signum() <= 0
            || positionAveragePrice == null || positionAveragePrice.signum() <= 0
            || confirmedAt == null || source == null) {
            throw new IllegalArgumentException("已确认开仓事实的持仓数量、持仓均价、确认时间或来源无效");
        }
        if (orderAveragePrice != null && orderAveragePrice.signum() <= 0) {
            throw new IllegalArgumentException("订单累计成交均价必须为正数或为空");
        }
        if (source == Source.PAPER_SETTLEMENT) {
            if (!"PAPER".equalsIgnoreCase(runMode) || exchangeOrderId != null || clientOrderId != null
                || orderExecutedQuantity != null || orderAveragePrice != null) {
                throw new IllegalArgumentException("PAPER 成交事实不能携带交易所订单数据");
            }
        } else if ("PAPER".equalsIgnoreCase(runMode) || exchangeOrderId == null || exchangeOrderId <= 0
            || orderExecutedQuantity == null || orderExecutedQuantity.signum() <= 0) {
            throw new IllegalArgumentException("交易所成交事实必须来自 TESTNET/LIVE 且包含有效订单 ID 和成交数量");
        }
    }

    public enum Source {
        PAPER_SETTLEMENT,
        EXCHANGE_FILLED_ORDER,
        EXCHANGE_TERMINAL_PARTIAL_ORDER
    }
}
