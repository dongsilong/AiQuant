package org.dromara.quant.execution.spi;

import org.dromara.quant.exchange.ExchangeGateway;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Evidence-only recovery. Never allocates a manual order to the strategy or sends a trade. */
public interface ExternalManualCloseEvidence {
    record Scope(Long credentialId, Long strategyId, Long instanceId, Long roundId, Long positionId,
                 String cycleKey, String symbol, String leg, Long openingOrderId, Instant openedAt,
                 BigDecimal initialQuantity, BigDecimal expectedManualQuantity, String failedCloseKey, String failedCloseClient) { }
    record Proof(Scope scope, List<ExchangeGateway.TradeSnapshot> legFills, Long manualOrderId,
                 List<Long> externalTradeIds, Instant checkedAt) {
        public Proof { legFills=List.copyOf(legFills); externalTradeIds=List.copyOf(externalTradeIds); }
    }
    Proof prove(Scope scope);
    /** Must be called in the same transaction as the position and round closure. */
    boolean record(Proof proof);
}
