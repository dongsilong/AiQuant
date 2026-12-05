package org.dromara.quant.execution;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 已确认的平仓事实。策略/手动退出决策与实际成交结果分离；
 * 外部持仓快照只表达数量变化，不伪造交易所成交价或已实现盈亏。
 *
 * @param credentialId 交易凭证 ID
 * @param strategyId 策略 ID；手动平仓为空
 * @param strategyInstanceId 策略实例 ID；手动平仓为空
 * @param positionId 本地持仓 ID
 * @param idempotencyKey 本次平仓或外部持仓变化的稳定幂等键
 * @param symbol 交易对
 * @param direction 原持仓方向 LONG/SHORT
 * @param runMode PAPER/TESTNET/LIVE
 * @param requestedQuantity 原请求平仓数量
 * @param closedQuantity 已确认实际关闭数量
 * @param remainingQuantity 确认后的剩余持仓数量
 * @param entryPrice 原持仓均价
 * @param closePrice 实际平仓均价；外部快照无法确认时为空
 * @param realizedPnl 已实现盈亏；外部快照无法确认时为空
 * @param orderExecutedQuantity 交易所订单累计成交数量；非交易所来源为空
 * @param orderAveragePrice 交易所订单累计成交均价；交易所未返回时为空
 * @param confirmedAt 本地确认该平仓事实的时间
 * @param exchangeOrderId 交易所订单 ID
 * @param clientOrderId 交易所客户端订单 ID
 * @param source 平仓事实来源
 */
public record ConfirmedCloseExecution(
    Long credentialId,
    Long strategyId,
    Long strategyInstanceId,
    Long positionId,
    String idempotencyKey,
    String symbol,
    String direction,
    String runMode,
    BigDecimal requestedQuantity,
    BigDecimal closedQuantity,
    BigDecimal remainingQuantity,
    BigDecimal entryPrice,
    BigDecimal closePrice,
    BigDecimal realizedPnl,
    BigDecimal orderExecutedQuantity,
    BigDecimal orderAveragePrice,
    Instant confirmedAt,
    Long exchangeOrderId,
    String clientOrderId,
    Source source
) {
    public ConfirmedCloseExecution {
        if (credentialId == null || credentialId <= 0 || positionId == null || positionId <= 0) {
            throw new IllegalArgumentException("已确认平仓事实缺少有效的账户或持仓标识");
        }
        if ((strategyId == null) != (strategyInstanceId == null)
            || strategyId != null && (strategyId <= 0 || strategyInstanceId <= 0)) {
            throw new IllegalArgumentException("策略平仓事实的策略和实例标识必须同时有效，手动平仓则同时为空");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank() || symbol == null || symbol.isBlank()
            || !("LONG".equalsIgnoreCase(direction) || "SHORT".equalsIgnoreCase(direction))
            || !("PAPER".equalsIgnoreCase(runMode) || "TESTNET".equalsIgnoreCase(runMode) || "LIVE".equalsIgnoreCase(runMode))) {
            throw new IllegalArgumentException("已确认平仓事实的幂等键、交易对、方向或运行模式无效");
        }
        if (requestedQuantity == null || requestedQuantity.signum() <= 0
            || closedQuantity == null || closedQuantity.signum() <= 0
            || remainingQuantity == null || remainingQuantity.signum() < 0
            || closedQuantity.compareTo(requestedQuantity) > 0
            || entryPrice == null || entryPrice.signum() <= 0
            || confirmedAt == null || source == null) {
            throw new IllegalArgumentException("已确认平仓事实的请求数量、实际关闭数量、剩余数量、开仓均价或确认时间无效");
        }
        if (closePrice != null && closePrice.signum() <= 0
            || orderAveragePrice != null && orderAveragePrice.signum() <= 0
            || orderExecutedQuantity != null && orderExecutedQuantity.signum() <= 0) {
            throw new IllegalArgumentException("平仓成交价格和数量必须为正数或为空");
        }
        if (source == Source.PAPER_SETTLEMENT) {
            if (!"PAPER".equalsIgnoreCase(runMode) || closePrice == null || realizedPnl == null
                || orderExecutedQuantity != null || orderAveragePrice != null
                || exchangeOrderId != null || clientOrderId != null) {
                throw new IllegalArgumentException("PAPER 平仓事实必须包含本地结算价格和盈亏，且不能携带交易所订单数据");
            }
        } else if (source == Source.EXCHANGE_ORDER_FILL) {
            if ("PAPER".equalsIgnoreCase(runMode) || exchangeOrderId == null || exchangeOrderId <= 0
                || orderExecutedQuantity == null || orderExecutedQuantity.compareTo(closedQuantity) != 0) {
                throw new IllegalArgumentException("交易所平仓事实必须包含订单身份，且订单成交数量必须与确认关闭数量一致");
            }
        } else if (source == Source.EXTERNAL_POSITION_SNAPSHOT) {
            if ("PAPER".equalsIgnoreCase(runMode) || exchangeOrderId != null || clientOrderId != null
                || orderExecutedQuantity != null || orderAveragePrice != null || closePrice != null || realizedPnl != null) {
                throw new IllegalArgumentException("外部持仓快照仅适用于交易所账户，且不得伪造订单成交价格或已实现盈亏");
            }
        } else {
            throw new IllegalArgumentException("未知平仓事实来源");
        }
        if (source != Source.EXTERNAL_POSITION_SNAPSHOT && "PAPER".equalsIgnoreCase(runMode) != (source == Source.PAPER_SETTLEMENT)) {
            throw new IllegalArgumentException("平仓事实来源与运行模式不匹配");
        }
    }

    public enum Source {
        PAPER_SETTLEMENT,
        EXCHANGE_ORDER_FILL,
        EXTERNAL_POSITION_SNAPSHOT
    }
}
