package org.dromara.quant.execution;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;

/** A verified strategy-owned exchange fill used by the shared notification lifecycle. */
public record ConfirmedTradeFill(
    Long credentialId,
    Long strategyId,
    Long strategyInstanceId,
    String strategyName,
    String runMode,
    String symbol,
    String side,
    String positionSide,
    String role,
    Long orderId,
    Long tradeId,
    BigDecimal quantity,
    BigDecimal cumulativeQuantity,
    BigDecimal price,
    Instant filledAt
) {
    public ConfirmedTradeFill {
        if (credentialId == null || credentialId <= 0 || strategyId == null || strategyId <= 0
            || strategyInstanceId == null || strategyInstanceId <= 0 || orderId == null || orderId <= 0
            || tradeId == null || tradeId <= 0 || symbol == null || symbol.isBlank()
            || !"BUY".equalsIgnoreCase(side) && !"SELL".equalsIgnoreCase(side)
            || !"LONG".equalsIgnoreCase(positionSide) && !"SHORT".equalsIgnoreCase(positionSide)
            || !"OPEN".equalsIgnoreCase(role) && !"CLOSE".equalsIgnoreCase(role)
            || quantity == null || quantity.signum() <= 0 || cumulativeQuantity == null
            || cumulativeQuantity.compareTo(quantity) < 0 || price == null || price.signum() <= 0 || filledAt == null) {
            throw new IllegalArgumentException("策略成交通知缺少有效的成交身份或数量");
        }
        symbol = symbol.trim().toUpperCase(Locale.ROOT);
        side = side.toUpperCase(Locale.ROOT);
        positionSide = positionSide.toUpperCase(Locale.ROOT);
        role = role.toUpperCase(Locale.ROOT);
    }

    public String eventKey() {
        return "FILL:" + credentialId + ":" + symbol + ":" + orderId + ":" + tradeId;
    }
}
