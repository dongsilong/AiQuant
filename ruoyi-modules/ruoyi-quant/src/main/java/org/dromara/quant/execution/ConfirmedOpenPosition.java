package org.dromara.quant.execution;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 已核验的开仓订单与持仓事实，不携带账户运行模式或凭证信息。
 * 由公共通知边界结合凭证上下文构造完整的 ConfirmedOpenExecution。
 */
public record ConfirmedOpenPosition(
    Long credentialId,
    Long strategyId,
    Long strategyInstanceId,
    Long positionId,
    String idempotencyKey,
    String symbol,
    String direction,
    BigDecimal orderExecutedQuantity,
    BigDecimal orderAveragePrice,
    BigDecimal positionQuantity,
    BigDecimal positionAveragePrice,
    Instant confirmedAt,
    Long exchangeOrderId,
    String clientOrderId,
    ConfirmedOpenExecution.Source source
) {
    public ConfirmedOpenPosition {
        if (credentialId == null || credentialId <= 0
            || strategyId == null || strategyId <= 0
            || strategyInstanceId == null || strategyInstanceId <= 0
            || positionId == null || positionId <= 0
            || idempotencyKey == null || idempotencyKey.isBlank()
            || symbol == null || symbol.isBlank()
            || !("LONG".equalsIgnoreCase(direction) || "SHORT".equalsIgnoreCase(direction))
            || positionQuantity == null || positionQuantity.signum() <= 0
            || positionAveragePrice == null || positionAveragePrice.signum() <= 0
            || confirmedAt == null || source == null) {
            throw new IllegalArgumentException("已核验开仓持仓事实身份或数量价格无效");
        }
        if (orderAveragePrice != null && orderAveragePrice.signum() <= 0) {
            throw new IllegalArgumentException("订单累计成交均价必须为正数或为空");
        }
        if (source == ConfirmedOpenExecution.Source.PAPER_SETTLEMENT) {
            if (exchangeOrderId != null || clientOrderId != null || orderExecutedQuantity != null || orderAveragePrice != null) {
                throw new IllegalArgumentException("PAPER 开仓事实不能携带交易所订单数据");
            }
        } else if (exchangeOrderId == null || exchangeOrderId <= 0
            || orderExecutedQuantity == null || orderExecutedQuantity.signum() <= 0
            || clientOrderId == null || clientOrderId.isBlank()) {
            throw new IllegalArgumentException("交易所开仓事实必须包含有效订单身份和成交数量");
        }
    }
}
