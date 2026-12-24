package org.dromara.quant.execution.spi;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** Book confirmed native fills only. Never settles an independent local execution or sends an order. */
public interface VerifiedNativeCloseAllocations {
    record Scope(Long credentialId, Long strategyId, Long instanceId, String symbol, String leg, Long positionId,
                 String cycleKey, BigDecimal quantity, LocalDateTime openedAt, String localClientOrderId) { }

    record Result(int allocated, Long needsExactOrderFills) {
        public static final Result NONE = new Result(0, null);
    }

    Result replay(Scope scope);
}
