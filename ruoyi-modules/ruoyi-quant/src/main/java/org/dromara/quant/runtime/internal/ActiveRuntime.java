package org.dromara.quant.runtime.internal;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.decision.DecisionLogCursor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.runtime.coordination.EntryRetryGate;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.market.RuntimeDecisionState;
import org.dromara.quant.runtime.protection.RuntimeProtectionState;
import org.dromara.quant.runtime.telemetry.RuntimeTelemetryState;
import org.dromara.quant.runtime.telemetry.SlopeContextSnapshot;
import org.dromara.quant.strategy.*;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 单个策略实例在当前 JVM 节点上的活动运行上下文。
 * 仅供 runtime 内部服务共享，状态所有权及同步方式由原运行时编排流程维护。
 */
public final class ActiveRuntime {
    public final DecisionLogCursor decisionLogCursor = new DecisionLogCursor();
    public final RuntimeDecisionState decision = new RuntimeDecisionState();
    public final RuntimeProtectionState protection = new RuntimeProtectionState();
    public final RuntimeTelemetryState telemetry = new RuntimeTelemetryState();
    /**
     * 交易对，例如 BTCUSDT。
     */
    public final QuantSymbol symbol;
    /**
     * 当前实例对应的 StrategyPlugin。
     */
    public final StrategyPlugin plugin;
    /**
     * 当前策略 Runtime 的实时市场状态。
     */
    public final MarketRuntime market = new MarketRuntime();
    /** 独立维护 1 分钟 MA 状态，不参与 ActiveRuntime 主锁。 */
    public final EntryMaState entryMa = new EntryMaState();
    private final AtomicBoolean exitCoordinating = new AtomicBoolean();
    private final AtomicBoolean reconciling = new AtomicBoolean();
    private final AtomicBoolean leaseRenewing = new AtomicBoolean();
    /** Serializes database lease acquisition/renewal with the final release during shutdown. */
    public final ReentrantLock leaseOperationLock = new ReentrantLock();
    private final AtomicBoolean reconcileRequested = new AtomicBoolean();
    private volatile String lastPendingOrderQueryFailure;
    /** Throttle repeated diagnostics when an UNKNOWN order query keeps failing. */
    private volatile long lastPendingOrderQueryFailureLogAt;
    public final EntryRetryGate entryRetryGate = new EntryRetryGate();
    /** 串行化交易对暂停操作与完整开仓决策/派单流程。 */
    public final Object entryDispatchLock = new Object();
    /** 单个交易对运行开关；关闭时只禁止新开仓，不停止已有持仓管理。 */
    public volatile boolean runtimeEnabled = true;
    /** 仅保存经数据库核验的租约 epoch 和保守有效期；行情路径只读该快照。 */
    private volatile StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot;
    /**
     * FIXED: 仅保护模式；策略/凭证/交易对停用但仍有未平仓持仓时为 true。
     */
    public volatile boolean protectionOnly;
    /** 开仓专用初始化失败时保留持仓管理，待下次监督成功准备后解除开仓阻断。 */
    public volatile boolean entrySetupBlocked;
    /**
     * 当前策略运行实例定义。
     */
    public QuantStrategyInstance instance;
    /**
     * 当前策略定义。
     */
    public QuantStrategy strategy;
    /**
     * 当前策略交易对配置。
     */
    public QuantStrategySymbol strategySymbol;
    /**
     * 当前运行上下文使用的交易凭证。
     */
    public QuantCredential credential;
    /**
     * 当前实例合并后的策略参数。
     */
    public Map<String, Object> params;
    /**
     * 当前交易对本地持仓事实。
     */
    public volatile QuantPosition position;
    /**
     * 当前策略持仓运行状态。
     */
    public volatile QuantStrategyPositionState state;
    /**
     * 当前 Runtime 持有的行情订阅句柄。
     */
    public volatile AutoCloseable subscription;
    public volatile AutoCloseable entryMaSubscription;
    public volatile AutoCloseable userSubscription;
    public volatile java.util.concurrent.Future<?> protectionTask;
    public volatile java.util.concurrent.Future<?> manualCloseTask;
    public volatile java.util.concurrent.Future<?> exitTask;
    public ExchangeGateway.SymbolRule protectionRule;
    private BigDecimal exitWindowHigh;
    private BigDecimal exitWindowLow;
    public volatile boolean protectionCleanupPending;
    public boolean extremaPersistencePending;
    public boolean maximumReturnRatePersistencePending;
    public boolean extremaPriceEventPending;
    /** 状态版本竞争后的重载屏障；行情仍接收，核实完成前不得按旧状态决策。 */
    public volatile boolean stateRefreshRequired;
    public volatile boolean positionReconciling;
    private volatile boolean positionFactsReady;
    /** Invalidates an in-flight reconciliation when a newer private-stream or state-conflict fact arrives. */
    private final java.util.concurrent.atomic.AtomicLong positionFactsInvalidationGeneration = new java.util.concurrent.atomic.AtomicLong();
    /** 最近一次未完成的持仓核验阶段，用于解释开仓门控并安排独立重试。 */
    public volatile String positionReconciliationBlockReason = "NOT_STARTED";
    private volatile long positionFactsVerifiedAt;
    public volatile boolean protectionDegraded;
    public boolean partialOpenProtectionVerified;
    public final Object slopeTelemetryLock = new Object();
    public volatile SlopeContextSnapshot latestSlopeContext;
    // 健康回调直接关闭决策，不能等待普通行情队列的断线通知。
    public volatile boolean marketStreamReady;
    /** 最近收到的共享行情流状态事件，仅用于解释决策门禁，不参与健康判定。 */
    public volatile String marketStreamStatus = "UNKNOWN";
    public volatile long nextReconcileAt;
    /**
     * 最近一次参与开仓判断的 K 线开始时间。
     */
    public volatile Instant lastEvaluatedKlineOpenTime;
    /**
     * 当前行情流是否健康。
     */
    public volatile boolean marketHealthy;
    /**
     * 组件/Runtime 是否已经关闭。
     */
    public volatile boolean closed;


    /**
     * 创建单个策略实例的活动 Runtime 上下文。
     */
    public ActiveRuntime(QuantStrategyInstance instance, QuantStrategy strategy, QuantStrategySymbol strategySymbol, QuantCredential credential, QuantSymbol symbol,
StrategyPlugin plugin, Map<String, Object> params, MarketRuntime initial) {
        this.instance = instance;
        this.strategy = strategy;
        this.strategySymbol = strategySymbol;
        this.runtimeEnabled = !Boolean.FALSE.equals(strategySymbol.getRuntimeEnabled());
        this.credential = credential;
        this.symbol = symbol;
        this.plugin = plugin;
        this.params = params;
        this.market.crossover = initial.crossover;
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
    public boolean matches(String pluginCode, String symbolCode, String interval, Long credentialId) {
        return strategy.getPluginCode().equals(pluginCode) && symbol.getSymbol().equalsIgnoreCase(symbolCode) && strategySymbol.getIntervalCode().equals(interval) && credential.getId().equals(credentialId);
    }

    /**
     * 更新对应业务状态。
     */
    public void updateKline(ExchangeGateway.Kline kline, Instant eventTime) {
        market.updateKline(kline);
        market.lastKlineEventAt = eventTime;
    }

    /**
     * 返回策略决策使用的当前实时价格。
     */
    public BigDecimal currentPrice(long maxEventAgeMillis) {
        Instant deadline = Instant.now().minusMillis(Math.max(1, maxEventAgeMillis));
        if (market.latestTradePrice != null && market.latestTradeEventAt != null && !market.latestTradeEventAt.isBefore(deadline) && (market.lastKlineEventAt == null || !market.latestTradeEventAt.isBefore(market.lastKlineEventAt))) {
            return market.latestTradePrice;
        }
        if (market.currentKline == null) {
            return null;
        }
        return market.currentKline.close();
    }

    public StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot() {
        return leaseSnapshot;
    }

    public void updateLeaseSnapshot(StrategyRuntimeLeaseService.LeaseSnapshot snapshot) {
        leaseSnapshot = snapshot;
    }

    /** 行情回调只读本地已核验租约，最终派单仍实时核验数据库所有权。 */
    public boolean ensureEventLease() {
        if ("PAPER".equalsIgnoreCase(credential.getRunMode())) {
            return true;
        }
        StrategyRuntimeLeaseService.LeaseSnapshot snapshot = leaseSnapshot;
        return snapshot != null && snapshot.isValid();
    }

    public boolean tryBeginLeaseRenewal() {
        return leaseRenewing.compareAndSet(false, true);
    }

    public void finishLeaseRenewal() {
        leaseRenewing.set(false);
    }

    public boolean isExitCoordinating() {
        return exitCoordinating.get();
    }

    public boolean tryBeginExit() {
        return exitCoordinating.compareAndSet(false, true);
    }

    public void finishExit() {
        exitCoordinating.set(false);
    }

    public boolean tryBeginReconciliation() {
        return reconciling.compareAndSet(false, true);
    }

    public void finishReconciliation() {
        reconciling.set(false);
    }

    public void requestReconciliation() {
        reconcileRequested.set(true);
    }

    public void clearReconciliationRequest() {
        reconcileRequested.set(false);
    }

    public boolean isReconciliationRequested() {
        return reconcileRequested.get();
    }

    public void recordPendingOrderQueryFailure(String failure) {
        lastPendingOrderQueryFailure = failure;
    }

    public String pendingOrderQueryFailure() {
        return lastPendingOrderQueryFailure;
    }

    public boolean shouldLogPendingOrderQueryFailure(long now) {
        if (now - lastPendingOrderQueryFailureLogAt < 60_000L) {
            return false;
        }
        lastPendingOrderQueryFailureLogAt = now;
        return true;
    }

    /** Invalidate cached facts atomically with the in-flight reconciliation fence. */
    public synchronized void invalidatePositionFacts() {
        positionFactsInvalidationGeneration.incrementAndGet();
        positionFactsReady = false;
    }

    public long positionFactsGeneration() {
        return positionFactsInvalidationGeneration.get();
    }

    /** Called after startup or successful reconciliation has verified the position facts. */
    public void markPositionFactsVerified() {
        positionFactsReady = true;
        positionFactsVerifiedAt = System.currentTimeMillis();
    }

    public boolean isPositionFactsReady() {
        return positionFactsReady;
    }

    public long positionFactsVerifiedAt() {
        return positionFactsVerifiedAt;
    }

    public void recordExitWindowPrice(BigDecimal price) {
        exitWindowHigh = exitWindowHigh == null ? price : exitWindowHigh.max(price);
        exitWindowLow = exitWindowLow == null ? price : exitWindowLow.min(price);
    }

    public BigDecimal exitWindowHigh() {
        return exitWindowHigh;
    }

    public BigDecimal exitWindowLow() {
        return exitWindowLow;
    }

    public void clearExitWindow() {
        exitWindowHigh = null;
        exitWindowLow = null;
    }

    /**
     * 判断当前策略持仓是否存在待确认交易动作。
     */
    public boolean hasPendingAction() {
        // An incomplete persisted intent is still unresolved; missing time must not make it look safe to trade.
        return state != null && state.getPendingAction() != null;
    }
}
