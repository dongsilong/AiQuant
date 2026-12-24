package org.dromara.quant.runtime.market;

import org.dromara.quant.decision.DecisionLogCursor;
import org.dromara.quant.exchange.ExchangeGateway;

import java.util.concurrent.atomic.AtomicBoolean;

/** 单个 Runtime 的行情决策及诊断状态，由行情包维护。 */
public final class RuntimeDecisionState {
    /** 最近收到的共享行情流状态事件，仅用于解释决策门禁。 */
    volatile String marketStreamStatus = "UNKNOWN";
    /** 健康回调直接关闭决策，不能等待普通行情队列的断线通知。 */
    volatile boolean marketStreamReady;
    volatile boolean marketHealthy;
    final DecisionLogCursor decisionLogCursor = new DecisionLogCursor();
    volatile boolean entryMaEnabled;
    volatile ExchangeGateway.MarketEvent latestDecisionMarketEvent;
    // A KLINE structure update may have no price; retain the original live quote and its owning candle.
    volatile ExchangeGateway.MarketEvent latestDecisionPriceEvent;
    volatile java.time.Instant latestDecisionPriceKlineOpen;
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

    public void onMarketStreamReadinessChanged(boolean ready) {
        marketStreamReady = ready;
        if (!ready && "CONNECTED".equals(marketStreamStatus)) {
            marketStreamStatus = "CONNECTING";
        }
    }

    public void markMarketUnhealthy() {
        marketHealthy = false;
    }

    public boolean isMarketReadyForDecision() {
        return marketHealthy && marketStreamReady;
    }

    public void resetDecisionLogCursor() {
        decisionLogCursor.reset();
    }

    public boolean isEntryMaEnabled() {
        return entryMaEnabled;
    }

    public ExchangeGateway.MarketEvent latestDecisionMarketEvent() {
        return latestDecisionMarketEvent;
    }
}
