package org.dromara.quant.runtime;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.decision.DecisionLogCursor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.runtime.coordination.EntryRetryGate;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.telemetry.SlopeContextSnapshot;
import org.dromara.quant.strategy.*;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 单个策略实例在当前 JVM 节点上的活动运行上下文。
 */
final class ActiveRuntime {
    final DecisionLogCursor decisionLogCursor = new DecisionLogCursor();
    /**
     * 交易对，例如 BTCUSDT。
     */
    final QuantSymbol symbol;
    /**
     * 当前实例对应的 StrategyPlugin。
     */
    final StrategyPlugin plugin;
    /**
     * 当前策略 Runtime 的实时市场状态。
     */
    final MarketRuntime market = new MarketRuntime();
    /** 独立维护 1 分钟 MA 状态，不参与 ActiveRuntime 主锁。 */
    final EntryMaState entryMa = new EntryMaState();
    volatile boolean entryMaEnabled;
    volatile ExchangeGateway.MarketEvent latestDecisionMarketEvent;
    volatile ExchangeGateway.MarketEvent latestMaBlockedEntryEvent;
    volatile ExchangeGateway.MarketEvent lastEntryMaRecoveryEvaluationEvent;
    final AtomicBoolean entryMaRecoveryEvaluationPending = new AtomicBoolean();
    volatile String lastEntryMaDiagnosticReason;
    volatile long nextEntryMaDiagnosticLogAt;
    final AtomicBoolean protectionSyncing = new AtomicBoolean();
    final AtomicBoolean exitCoordinating = new AtomicBoolean();
    final AtomicBoolean protectionRequested = new AtomicBoolean();
    final AtomicBoolean dynamicProtectionRequested = new AtomicBoolean();
    final AtomicBoolean reconciling = new AtomicBoolean();
    final AtomicBoolean leaseRenewing = new AtomicBoolean();
    /** Serializes database lease acquisition/renewal with the final release during shutdown. */
    final ReentrantLock leaseOperationLock = new ReentrantLock();
    final AtomicBoolean reconcileRequested = new AtomicBoolean();
    /** Next allowed WARN timestamp for repeated pending-action decisions. */
    volatile long nextPendingActionWarnAt;
    volatile String lastPendingOrderQueryFailure;
    /** Throttle repeated diagnostics when an UNKNOWN order query keeps failing. */
    volatile long lastPendingOrderQueryFailureLogAt;
    final EntryRetryGate entryRetryGate = new EntryRetryGate();
    /** 串行化交易对暂停操作与完整开仓决策/派单流程。 */
    final Object entryDispatchLock = new Object();
    /** 单个交易对运行开关；关闭时只禁止新开仓，不停止已有持仓管理。 */
    volatile boolean runtimeEnabled = true;
    /** 仅保存经数据库核验的租约 epoch 和保守有效期；行情路径只读该快照。 */
    volatile StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot;
    /**
     * FIXED: 仅保护模式；策略/凭证/交易对停用但仍有未平仓持仓时为 true。
     */
    volatile boolean protectionOnly;
    /** 开仓专用初始化失败时保留持仓管理，待下次监督成功准备后解除开仓阻断。 */
    volatile boolean entrySetupBlocked;
    /**
     * 当前策略运行实例定义。
     */
    QuantStrategyInstance instance;
    /**
     * 当前策略定义。
     */
    QuantStrategy strategy;
    /**
     * 当前策略交易对配置。
     */
    QuantStrategySymbol strategySymbol;
    /**
     * 当前运行上下文使用的交易凭证。
     */
    QuantCredential credential;
    /**
     * 当前实例合并后的策略参数。
     */
    Map<String, Object> params;
    /**
     * 当前交易对本地持仓事实。
     */
    volatile QuantPosition position;
    /**
     * 当前策略持仓运行状态。
     */
    volatile QuantStrategyPositionState state;
    /**
     * 当前 Runtime 持有的行情订阅句柄。
     */
    volatile AutoCloseable subscription;
    volatile AutoCloseable entryMaSubscription;
    volatile AutoCloseable userSubscription;
    volatile java.util.concurrent.Future<?> protectionTask;
    volatile java.util.concurrent.Future<?> manualCloseTask;
    long nextPreparationNoticeAt;
    volatile java.util.concurrent.Future<?> exitTask;
    ExchangeGateway.SymbolRule protectionRule;
    BigDecimal exitWindowHigh;
    BigDecimal exitWindowLow;
    String lastProtectionTarget;
    long lastProtectionRequestNanos;
    volatile boolean protectionCleanupPending;
    boolean extremaPersistencePending;
    boolean maximumReturnRatePersistencePending;
    boolean extremaPriceEventPending;
    /** 状态版本竞争后的重载屏障；行情仍接收，核实完成前不得按旧状态决策。 */
    volatile boolean stateRefreshRequired;
    volatile boolean positionReconciling;
    volatile boolean positionFactsReady;
    /** Invalidates an in-flight reconciliation when a newer private-stream or state-conflict fact arrives. */
    final java.util.concurrent.atomic.AtomicLong positionFactsInvalidationGeneration = new java.util.concurrent.atomic.AtomicLong();
    /** 最近一次未完成的持仓核验阶段，用于解释开仓门控并安排独立重试。 */
    volatile String positionReconciliationBlockReason = "NOT_STARTED";
    volatile long positionFactsVerifiedAt;
    volatile long nextPositionReconcilingLogAt;
    volatile long nextRecoveryRequiredLogAt;
    long nextProtectionSyncAt;
    volatile boolean protectionDegraded;
    volatile boolean entryProtectionCleanupReady;
    boolean entryProtectionCleanupRunning;
    final java.util.concurrent.atomic.AtomicLong entryProtectionCleanupGeneration = new java.util.concurrent.atomic.AtomicLong();
    long entryProtectionCleanupProofGeneration;
    long entryProtectionCleanupEpoch;
    Instant entryProtectionCleanupConfirmedAt;
    long nextEntryProtectionCleanupAt;
    java.util.concurrent.Future<?> entryProtectionCleanupTask;
    volatile long entryProtectionCleanupConfirmedAtNanos;
    boolean entryProtectionPostCleanupEventWaitLogged;
    long nextEntryProtectionMetricLogAt;
    boolean hardStopConfirmed;
    long hardStopUnprotectedSince;
    boolean hardStopConfirmationPending;
    boolean partialOpenProtectionVerified;
    BigDecimal latestTradePrice;
    Instant latestTradeEventAt;
    ExchangeGateway.MarketEvent latestMarkEvent;
    final Object slopeTelemetryLock = new Object();
    volatile SlopeContextSnapshot latestSlopeContext;
    final java.util.concurrent.atomic.AtomicLong slopeTelemetrySequence = new java.util.concurrent.atomic.AtomicLong();
    volatile String lastSlopeUnavailableReason;
    // 健康回调直接关闭决策，不能等待普通行情队列的断线通知。
    volatile boolean marketStreamReady;
    /** 最近收到的共享行情流状态事件，仅用于解释决策门禁，不参与健康判定。 */
    volatile String marketStreamStatus = "UNKNOWN";
    volatile long nextReconcileAt;
    /**
     * 最近一次参与开仓判断的 K 线开始时间。
     */
    volatile Instant lastEvaluatedKlineOpenTime;
    /**
     * 下一次运行租约续期时间。
     */
    /**
     * REST 账户余额查询失败后的下一次允许查询时间。
     */
    long nextLatencyLogAt;
    long nextPendingSlopeLogNanos;
    Instant lastEntryAttemptEventTime;
    BigDecimal lastEntryAttemptPrice;
    /**
     * 当前行情流是否健康。
     */
    volatile boolean marketHealthy;
    /**
     * 组件/Runtime 是否已经关闭。
     */
    volatile boolean closed;

    long nextSlopeDiagLogAt;
    long nextSlopeCompareLogAt;
    long nextMarketUnreadyLogAt;
    volatile long nextExpiredMarketLogAt;
    volatile long nextSlowMarketCallbackLogAt;
    long marketUnreadySinceAt;
    long nextRestProtectionPollAt;
    volatile long nextRestProtectionPriceLogAt;

    /**
     * 创建单个策略实例的活动 Runtime 上下文。
     */
    ActiveRuntime(QuantStrategyInstance instance, QuantStrategy strategy, QuantStrategySymbol strategySymbol, QuantCredential credential, QuantSymbol symbol,
StrategyPlugin plugin, Map<String, Object> params, MarketRuntime initial) {
        this.instance = instance;
        this.strategy = strategy;
        this.strategySymbol = strategySymbol;
        this.runtimeEnabled = !Boolean.FALSE.equals(strategySymbol.getRuntimeEnabled());
        this.credential = credential;
        this.symbol = symbol;
        this.plugin = plugin;
        this.params = params;
        this.market.previousClosedClose = initial.previousClosedClose;
        this.market.previousKlineOpen = initial.previousKlineOpen;
        this.market.secondPreviousKlineOpen = initial.secondPreviousKlineOpen;
        this.market.thirdPreviousKlineOpen = initial.thirdPreviousKlineOpen;
        this.market.closedKlineCloses.addAll(initial.closedKlineCloses);
        this.market.lastClosedKlineOpenTime = initial.lastClosedKlineOpenTime;
        this.market.currentKline = initial.currentKline;
        this.market.lastKlineEventAt = initial.lastKlineEventAt;
    }

    /**
     * 判断事件是否匹配当前订阅。
     */
    boolean matches(String pluginCode, String symbolCode, String interval, Long credentialId) {
        return strategy.getPluginCode().equals(pluginCode) && symbol.getSymbol().equalsIgnoreCase(symbolCode) && strategySymbol.getIntervalCode().equals(interval) && credential.getId().equals(credentialId);
    }

    /**
     * 更新对应业务状态。
     */
    void updateKline(ExchangeGateway.Kline kline) {
        market.updateKline(kline);
    }

    /**
     * 返回策略决策使用的当前实时价格。
     */
    BigDecimal currentPrice(long maxEventAgeMillis) {
        Instant deadline = Instant.now().minusMillis(Math.max(1, maxEventAgeMillis));
        if (latestTradePrice != null && latestTradeEventAt != null && !latestTradeEventAt.isBefore(deadline) && (market.lastKlineEventAt == null || !latestTradeEventAt.isBefore(market.lastKlineEventAt))) {
            return latestTradePrice;
        }
        if (market.currentKline == null) {
            return null;
        }
        return market.currentKline.close();
    }

    /**
     * 判断当前策略持仓是否存在待确认交易动作。
     */
    boolean hasPendingAction() {
        // An incomplete persisted intent is still unresolved; missing time must not make it look safe to trade.
        return state != null && state.getPendingAction() != null;
    }
}
