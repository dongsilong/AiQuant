package org.dromara.quant.execution;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 平仓通知统一入口使用的事件事实。
 *
 * <p>PAPER 事件携带本地原子结算结果；交易所订单事件只携带订单身份，
 * 实际成交均价、盈亏和时间仍由通知服务从交易所成交明细核验；
 * 外部持仓变化事件只声明已确认的持仓数量变化，不伪造订单成交价格。</p>
 */
public record CloseNotificationEvent(
    Long credentialId,
    Long strategyInstanceId,
    Long positionId,
    String positionCycleKey,
    String eventKey,
    String symbol,
    String direction,
    String runMode,
    BigDecimal requestedQuantity,
    BigDecimal closedQuantity,
    BigDecimal entryPrice,
    BigDecimal closePrice,
    BigDecimal realizedPnl,
    Long exchangeOrderId,
    String clientOrderId,
    String quoteAsset,
    BigDecimal maximumReturnRate,
    Instant openTime,
    Instant closeTime,
    BigDecimal triggerReturnRate,
    String closeType,
    String reason,
    Source source
) {
    public CloseNotificationEvent {
        if (credentialId == null || credentialId <= 0
            || strategyInstanceId != null && strategyInstanceId <= 0
            || positionId != null && positionId <= 0) {
            throw new IllegalArgumentException("平仓通知事件缺少有效的账户、实例或持仓标识");
        }
        if (eventKey == null || eventKey.isBlank() || eventKey.length() > 128
            || symbol == null || symbol.isBlank()
            || !("LONG".equalsIgnoreCase(direction) || "SHORT".equalsIgnoreCase(direction))
            || !("PAPER".equalsIgnoreCase(runMode) || "TESTNET".equalsIgnoreCase(runMode) || "LIVE".equalsIgnoreCase(runMode))) {
            throw new IllegalArgumentException("平仓通知事件的幂等键、交易对、方向或运行模式无效");
        }
        if (requestedQuantity == null || requestedQuantity.signum() <= 0
            || entryPrice == null || entryPrice.signum() <= 0 || source == null) {
            throw new IllegalArgumentException("平仓通知事件的请求数量、开仓均价或来源无效");
        }
        if (closedQuantity != null && closedQuantity.signum() <= 0) {
            throw new IllegalArgumentException("已确认平仓数量必须为正数或为空");
        }
        if (closePrice != null && closePrice.signum() <= 0) {
            throw new IllegalArgumentException("平仓均价必须为正数或为空");
        }
        if (exchangeOrderId != null && exchangeOrderId <= 0) {
            throw new IllegalArgumentException("交易所平仓订单 ID 必须为正数或为空");
        }
        if (clientOrderId != null && clientOrderId.isBlank()) {
            throw new IllegalArgumentException("客户端平仓订单 ID 不能是空字符串");
        }
        if (source == Source.PAPER_SETTLEMENT) {
            if (!"PAPER".equalsIgnoreCase(runMode) || closedQuantity == null || closePrice == null || realizedPnl == null
                || closeTime == null || exchangeOrderId != null || clientOrderId != null) {
                throw new IllegalArgumentException("PAPER 平仓通知必须携带完整本地结算事实且不能携带交易所订单身份");
            }
        } else if ("PAPER".equalsIgnoreCase(runMode) || closePrice != null || realizedPnl != null) {
            throw new IllegalArgumentException("交易所平仓通知不能使用 PAPER 结算价格或盈亏");
        } else if (source == Source.EXCHANGE_ORDER) {
            if (exchangeOrderId == null) {
                throw new IllegalArgumentException("交易所订单平仓通知必须包含订单 ID");
            }
        } else if (source == Source.POSITION_RECONCILIATION) {
            if (strategyInstanceId == null || positionCycleKey == null || positionCycleKey.isBlank()
                || closedQuantity == null || exchangeOrderId != null) {
                throw new IllegalArgumentException("外部持仓变化通知必须包含策略周期和已确认的持仓减少数量");
            }
        }
    }

    public enum Source {
        PAPER_SETTLEMENT,
        EXCHANGE_ORDER,
        POSITION_RECONCILIATION
    }
}
