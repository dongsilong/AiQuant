package org.dromara.quant.runtime.market;

import org.dromara.quant.exchange.ExchangeGateway;

import java.util.concurrent.atomic.AtomicBoolean;

/** 单个 Runtime 的行情决策及诊断状态，由行情包维护。 */
public final class RuntimeDecisionState {
    volatile boolean entryMaEnabled;
    volatile ExchangeGateway.MarketEvent latestDecisionMarketEvent;
    volatile ExchangeGateway.MarketEvent latestMaBlockedEntryEvent;
    volatile ExchangeGateway.MarketEvent lastEntryMaRecoveryEvaluationEvent;
    final AtomicBoolean entryMaRecoveryEvaluationPending = new AtomicBoolean();
    volatile String lastEntryMaDiagnosticReason;
    volatile long nextEntryMaDiagnosticLogAt;
    /** Next allowed WARN timestamp for repeated pending-action decisions. */
    volatile long nextPendingActionWarnAt;
    long nextPreparationNoticeAt;
    volatile long nextPositionReconcilingLogAt;
    volatile long nextRecoveryRequiredLogAt;
    long nextProtectionSyncAt;
    long nextLatencyLogAt;
    long nextEntryProtectionMetricLogAt;
    long nextMarketUnreadyLogAt;
    volatile long nextExpiredMarketLogAt;
    volatile long nextSlowMarketCallbackLogAt;
    long marketUnreadySinceAt;
    long nextRestProtectionPollAt;
    volatile long nextRestProtectionPriceLogAt;

    public boolean isEntryMaEnabled() {
        return entryMaEnabled;
    }

    public ExchangeGateway.MarketEvent latestDecisionMarketEvent() {
        return latestDecisionMarketEvent;
    }
}
