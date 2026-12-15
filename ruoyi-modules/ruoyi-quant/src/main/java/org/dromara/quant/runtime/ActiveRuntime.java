package org.dromara.quant.runtime;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.decision.DecisionLogCursor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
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
        final long maxEventAgeMillis;
        private final DecisionLogCursor decisionLogCursor = new DecisionLogCursor();
        /**
         * 交易对，例如 BTCUSDT。
         */
        private final QuantSymbol symbol;
        /**
         * 当前实例对应的 StrategyPlugin。
         */
        private final StrategyPlugin plugin;
        /**
         * 当前策略 Runtime 的实时市场状态。
         */
        private final MarketRuntime market = new MarketRuntime();
        /** 独立维护 1 分钟 MA 状态，不参与 ActiveRuntime 主锁。 */
        private final EntryMaState entryMa = new EntryMaState();
        private volatile boolean entryMaEnabled;
        private volatile ExchangeGateway.MarketEvent latestDecisionMarketEvent;
        private volatile ExchangeGateway.MarketEvent latestMaBlockedEntryEvent;
        private volatile ExchangeGateway.MarketEvent lastEntryMaRecoveryEvaluationEvent;
        private final AtomicBoolean entryMaRecoveryEvaluationPending = new AtomicBoolean();
        private volatile String lastEntryMaDiagnosticReason;
        private volatile long nextEntryMaDiagnosticLogAt;
        private final AtomicBoolean protectionSyncing = new AtomicBoolean();
        private final AtomicBoolean exitCoordinating = new AtomicBoolean();
        private final AtomicBoolean protectionRequested = new AtomicBoolean();
        private final AtomicBoolean dynamicProtectionRequested = new AtomicBoolean();
        private final AtomicBoolean reconciling = new AtomicBoolean();
        private final AtomicBoolean leaseRenewing = new AtomicBoolean();
        /** Serializes database lease acquisition/renewal with the final release during shutdown. */
        private final ReentrantLock leaseOperationLock = new ReentrantLock();
        private final AtomicBoolean reconcileRequested = new AtomicBoolean();
        /** Next allowed WARN timestamp for repeated pending-action decisions. */
        private volatile long nextPendingActionWarnAt;
        private volatile String lastPendingOrderQueryFailure;
        /** Throttle repeated diagnostics when an UNKNOWN order query keeps failing. */
        private volatile long lastPendingOrderQueryFailureLogAt;
        private final EntryRetryGate entryRetryGate = new EntryRetryGate();
        /** 串行化交易对暂停操作与完整开仓决策/派单流程。 */
        private final Object entryDispatchLock = new Object();
        /** 单个交易对运行开关；关闭时只禁止新开仓，不停止已有持仓管理。 */
        private volatile boolean runtimeEnabled = true;
        /** 仅保存经数据库核验的租约 epoch 和保守有效期；行情路径只读该快照。 */
        private volatile StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot;
        /**
         * FIXED: 仅保护模式；策略/凭证/交易对停用但仍有未平仓持仓时为 true。
         */
        private volatile boolean protectionOnly;
        /**
         * 当前策略运行实例定义。
         */
        private QuantStrategyInstance instance;
        /**
         * 当前策略定义。
         */
        private QuantStrategy strategy;
        /**
         * 当前策略交易对配置。
         */
        private QuantStrategySymbol strategySymbol;
        /**
         * 当前运行上下文使用的交易凭证。
         */
        private QuantCredential credential;
        /**
         * 当前实例合并后的策略参数。
         */
        private Map<String, Object> params;
        /**
         * 当前交易对本地持仓事实。
         */
        private volatile QuantPosition position;
        /**
         * 当前策略持仓运行状态。
         */
        private volatile QuantStrategyPositionState state;
        /**
         * 当前 Runtime 持有的行情订阅句柄。
         */
        private volatile AutoCloseable subscription;
        private volatile AutoCloseable entryMaSubscription;
        private volatile AutoCloseable userSubscription;
        private volatile java.util.concurrent.Future<?> protectionTask;
        private volatile java.util.concurrent.Future<?> manualCloseTask;
        private long nextPreparationNoticeAt;
        private volatile java.util.concurrent.Future<?> exitTask;
        private ExchangeGateway.SymbolRule protectionRule;
        private BigDecimal exitWindowHigh;
        private BigDecimal exitWindowLow;
        private String lastProtectionTarget;
        private long lastProtectionRequestNanos;
        private volatile boolean protectionCleanupPending;
        private boolean extremaPersistencePending;
        private boolean maximumReturnRatePersistencePending;
        private boolean extremaPriceEventPending;
        /** 状态版本竞争后的重载屏障；行情仍接收，核实完成前不得按旧状态决策。 */
        private volatile boolean stateRefreshRequired;
        private volatile boolean positionReconciling;
        private volatile boolean positionFactsReady;
        /** Invalidates an in-flight reconciliation when a newer private-stream or state-conflict fact arrives. */
        private final java.util.concurrent.atomic.AtomicLong positionFactsInvalidationGeneration = new java.util.concurrent.atomic.AtomicLong();
        /** 最近一次未完成的持仓核验阶段，用于解释开仓门控并安排独立重试。 */
        private volatile String positionReconciliationBlockReason = "NOT_STARTED";
        private volatile long positionFactsVerifiedAt;
        private volatile long nextPositionReconcilingLogAt;
        private volatile long nextRecoveryRequiredLogAt;
        private long nextProtectionSyncAt;
        private volatile boolean protectionDegraded;
        private volatile boolean entryProtectionCleanupReady;
        private boolean entryProtectionCleanupRunning;
        private final java.util.concurrent.atomic.AtomicLong entryProtectionCleanupGeneration = new java.util.concurrent.atomic.AtomicLong();
        private long entryProtectionCleanupProofGeneration;
        private long entryProtectionCleanupEpoch;
        private Instant entryProtectionCleanupConfirmedAt;
        private long nextEntryProtectionCleanupAt;
        private java.util.concurrent.Future<?> entryProtectionCleanupTask;
        private volatile long entryProtectionCleanupConfirmedAtNanos;
        private boolean entryProtectionPostCleanupEventWaitLogged;
        private long nextEntryProtectionMetricLogAt;
        private boolean hardStopConfirmed;
        private long hardStopUnprotectedSince;
        private boolean hardStopConfirmationPending;
        private boolean partialOpenProtectionVerified;
        private BigDecimal latestTradePrice;
        private Instant latestTradeEventAt;
        private BigDecimal latestMarkPrice;
        private final Object slopeTelemetryLock = new Object();
        private volatile SlopeContextSnapshot latestSlopeContext;
        private final java.util.concurrent.atomic.AtomicLong slopeTelemetrySequence = new java.util.concurrent.atomic.AtomicLong();
        private volatile String lastSlopeUnavailableReason;
        // 健康回调直接关闭决策，不能等待普通行情队列的断线通知。
        private volatile boolean marketStreamReady;
        /** 最近收到的共享行情流状态事件，仅用于解释决策门禁，不参与健康判定。 */
        private volatile String marketStreamStatus = "UNKNOWN";
        private volatile long nextReconcileAt;
        /**
         * 最近一次参与开仓判断的 K 线开始时间。
         */
        private volatile Instant lastEvaluatedKlineOpenTime;
        /**
         * 下一次运行租约续期时间。
         */
        /**
         * REST 账户余额查询失败后的下一次允许查询时间。
         */
        private long nextLatencyLogAt;
        private long nextPendingSlopeLogNanos;
        private Instant lastEntryAttemptEventTime;
        private BigDecimal lastEntryAttemptPrice;
        /**
         * 当前行情流是否健康。
         */
        private volatile boolean marketHealthy;
        /**
         * 组件/Runtime 是否已经关闭。
         */
        private volatile boolean closed;

        private long nextSlopeDiagLogAt;
        private long nextSlopeCompareLogAt;
        private long nextMarketUnreadyLogAt;
        private volatile long nextExpiredMarketLogAt;
        private volatile long nextSlowMarketCallbackLogAt;
        private long marketUnreadySinceAt;
        private long nextRestProtectionPollAt;
        private volatile long nextRestProtectionPriceLogAt;

        /**
         * 创建单个策略实例的活动 Runtime 上下文。
         */
        private ActiveRuntime(QuantStrategyInstance instance, QuantStrategy strategy, QuantStrategySymbol strategySymbol, QuantCredential credential, QuantSymbol symbol,
StrategyPlugin plugin, Map<String, Object> params) {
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
        private boolean matches(String pluginCode, String symbolCode, String interval, Long credentialId) {
            return strategy.getPluginCode().equals(pluginCode) && symbol.getSymbol().equalsIgnoreCase(symbolCode) && strategySymbol.getIntervalCode().equals(interval) && credential.getId().equals(credentialId);
        }

        /**
         * 更新对应业务状态。
         */
        private void updateKline(ExchangeGateway.Kline kline) {
            market.updateKline(kline);
        }

        /**
         * 返回策略决策使用的当前实时价格。
         */
        private BigDecimal currentPrice() {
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
        private boolean hasPendingAction() {
            // An incomplete persisted intent is still unresolved; missing time must not make it look safe to trade.
            return state != null && state.getPendingAction() != null;
        }
    }
