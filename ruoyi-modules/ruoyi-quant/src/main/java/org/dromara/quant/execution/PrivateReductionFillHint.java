package org.dromara.quant.execution;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.dromara.quant.exchange.ExchangeGateway;

/** An authenticated stream observation. Never proof of cycle ownership or permission to reduce. */
public record PrivateReductionFillHint(Long credentialId, String mode, String symbol, String leg, Long orderId, Instant at) {
    public static Optional<PrivateReductionFillHint> from(Long credentialId, String mode, ExchangeGateway.OrderFill fill) {
        if (credentialId == null || mode == null || !Set.of("LIVE", "TESTNET").contains(mode.toUpperCase(Locale.ROOT))
            || fill == null || fill.orderId() == null || fill.orderId() <= 0 || fill.tradeId() == null || fill.tradeId() <= 0
            || fill.time() == null || fill.symbol() == null || fill.symbol().isBlank()
            || fill.quantity() == null || fill.quantity().compareTo(BigDecimal.ZERO) <= 0) return Optional.empty();
        boolean longReduction = "LONG".equalsIgnoreCase(fill.positionSide()) && "SELL".equalsIgnoreCase(fill.side());
        boolean shortReduction = "SHORT".equalsIgnoreCase(fill.positionSide()) && "BUY".equalsIgnoreCase(fill.side());
        if (!longReduction && !shortReduction) return Optional.empty();
        return Optional.of(new PrivateReductionFillHint(credentialId, mode.toUpperCase(Locale.ROOT), fill.symbol().toUpperCase(Locale.ROOT),
            longReduction ? "LONG" : "SHORT", fill.orderId(), fill.time()));
    }
}
