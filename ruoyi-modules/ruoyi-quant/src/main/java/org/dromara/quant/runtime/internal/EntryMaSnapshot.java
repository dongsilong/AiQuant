package org.dromara.quant.runtime.internal;

import java.math.BigDecimal;
import java.time.Instant;

public record EntryMaSnapshot(boolean ready, boolean historyReady, boolean streamReady, BigDecimal ma5, BigDecimal ma7, Instant eventTime, Instant receivedAt, int closedKlines, Instant lastClosedKlineOpenTime) {
}
