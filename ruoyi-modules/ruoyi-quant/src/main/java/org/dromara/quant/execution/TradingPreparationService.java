package org.dromara.quant.execution;

import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.ExchangeAccountPort;
import org.dromara.quant.exchange.ExchangeMarketPort;
import org.dromara.quant.exchange.ExchangeTradingPort;
import org.dromara.quant.market.AccountBalanceCache;
import org.dromara.quant.market.AccountPositionCache;
import org.dromara.quant.risk.LiveTradingGate;
import org.dromara.quant.risk.OpenCapacityService;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 启动/配置变化时异步准备；行情执行只读取准备令牌，不修改已有持仓的交易设置。
 */
@RequiredArgsConstructor
@Service
@Slf4j
public class TradingPreparationService {
    private final ExchangeGateway gateway;
    private final LiveTradingGate liveGate;
    private final AccountPositionCache positions;
    private final AccountBalanceCache balances;
    private static final long POSITION_MODE_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private final Map<String, State> states = new ConcurrentHashMap<>();
    private final Map<String, Set<Object>> runtimeOwners = new ConcurrentHashMap<>();
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    private final Map<Long, PositionModeCache> positionModes = new ConcurrentHashMap<>();
    private volatile LiveOrderDispatcher liveOrderDispatcher;

    private static String normalizeMode(String mode) {
        if (mode == null || "ISOLATED".equalsIgnoreCase(mode)) {
            return "ISOLATED";
        }
        if ("CROSSED".equalsIgnoreCase(mode) || "CROSS".equalsIgnoreCase(mode)) {
            return "CROSSED";
        }
        throw new IllegalArgumentException("不支持的保证金模式");
    }

    private static String key(Long id, String symbol) {
        return id + ":" + symbol.toUpperCase(java.util.Locale.ROOT);
    }

    private ExchangeGateway.PositionMode queryPositionMode(Long id, ExchangeGateway.Credential credential) {
        PositionModeCache cache = positionModes.compute(id, (ignored, current) ->
            current == null || !current.credential.equals(credential) ? new PositionModeCache(credential) : current);
        CompletableFuture<ExchangeGateway.PositionMode> future;
        boolean owner = false;
        synchronized (cache) {
            if (cache.mode != null && System.nanoTime() - cache.checkedAt < POSITION_MODE_CACHE_TTL_NANOS) {
                return cache.mode;
            }
            future = cache.loading;
            if (future == null) {
                future = new CompletableFuture<>();
                cache.loading = future;
                owner = true;
            }
        }
        if (owner) {
            try {
                ExchangeGateway.PositionMode mode = Objects.requireNonNull(gateway.queryPositionMode(credential), "Binance position mode is missing");
                synchronized (cache) {
                    cache.mode = mode;
                    cache.checkedAt = System.nanoTime();
                }
                future.complete(mode);
                return mode;
            } catch (RuntimeException | Error failure) {
                future.completeExceptionally(failure);
                throw failure;
            } finally {
                synchronized (cache) {
                    if (cache.loading == future) {
                        cache.loading = null;
                    }
                }
            }
        }
        try {
            return future.join();
        } catch (java.util.concurrent.CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException runtimeFailure) {
                throw runtimeFailure;
            }
            if (failure.getCause() instanceof Error error) {
                throw error;
            }
            throw failure;
        }
    }

    static long retryDelayMillis(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof ExchangeMarketPort.UnsupportedTradingSymbolException) {
                // 交易规则缓存 TTL 为 60 秒；缓存过期前重复请求不会得到新事实。
                return TimeUnit.MINUTES.toMillis(1);
            }
            if (current instanceof org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException deferred
                && deferred.retryAfterMillis() > 0L) {
                return Math.max(5_000L, deferred.retryAfterMillis());
            }
            if (current instanceof org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException rateLimited) {
                return Math.max(5_000L, rateLimited.retryAfterMillis());
            }
        }
        return 5_000L;
    }

    private static String safeFailureDetail(Exception failure) {
        if (failure instanceof OpenCapacityService.CapacityBlockedException
            || failure instanceof ExchangeMarketPort.UnsupportedTradingSymbolException
            || failure instanceof ExchangeAccountPort.SymbolTradingSettingsException
            || failure instanceof ExchangeTradingPort.ExchangeRequestException) {
            return failure.getMessage();
        }
        return failure.getClass().getSimpleName();
    }

    private static void updateLoadingStage(State state, String stage) {
        synchronized (state) {
            if (state.loading != null) {
                state.loadingStage = stage;
            }
        }
    }

    /**
     * 注入 LIVE 订单派发器，用于串行化账户交易配置请求。
     */
    @Autowired
    public void setLiveOrderDispatcher(LiveOrderDispatcher dispatcher) {
        this.liveOrderDispatcher = java.util.Objects.requireNonNull(dispatcher);
    }

    /**
     * 异步检查并准备交易对杠杆、保证金模式及交易规则。
     */
    public CompletableFuture<Void> request(Long id, ExchangeGateway.Credential credential, String symbol, int leverage, String marginMode, ExecutionSafetyContext safety) {
        if ("PAPER".equalsIgnoreCase(credential.runMode())) {
            return CompletableFuture.completedFuture(null);
        }
        String mode = normalizeMode(marginMode);
        String key = key(id, symbol);
        State state = states.compute(key,
            (ignored, current) -> current != null && current.credential.equals(credential) && current.leverage == leverage && current.marginMode.equals(mode) && Objects.equals(current.safety, safety) ? current : new State(id, credential, symbol, leverage, mode, safety));
        return refresh(key, state);
    }

    /**
     * 读取未过期且参数匹配的准备结果；否则拒绝下单。
     */
    public Prepared requireReady(Long id, String symbol, int leverage, String marginMode) {
        String normalizedMode = normalizeMode(marginMode);
        State state = states.get(key(id, symbol));
        if (state == null) {
            throw new OpenCapacityService.CapacityBlockedException("交易设置尚未初始化，等待后台首次校准: symbol=" + symbol + ", preparation={state=MISSING}");
        }
        if (state != null) {
            synchronized (state) {
                // 实盘拦截优先暴露
                if (state.liveFailures != null) {
                    throw new LiveTradingGate.LiveTradingBlockedException(state.liveFailures);
                }
                if (state.leverage == leverage && state.marginMode.equals(normalizedMode) && state.prepared != null && System.nanoTime() < state.prepared.expiresAtNanos()) {
                    return state.prepared;
                }
            }
        }
        String detail;
        boolean loadingExpectedSettings;
        synchronized (state) {
            loadingExpectedSettings = state.loading != null && state.leverage == leverage
                && state.marginMode.equals(normalizedMode);
            detail = "configured=" + state.configured
                + ", loading=" + (state.loading != null)
                + ", loadingStage=" + state.loadingStage
                + ", loadingElapsedMillis=" + (state.loading == null ? 0L : TimeUnit.NANOSECONDS.toMillis(Math.max(0L,
                    System.nanoTime() - state.loadingStartedAtNanos)))
                + ", lastAttemptAt=" + state.lastAttemptAt
                + ", lastSuccessAt=" + state.lastSuccessAt
                + ", lastFailureAt=" + state.lastFailureAt
                + ", lastFailureStage=" + state.lastFailureStage
                + ", lastFailureType=" + state.lastFailureType
                + ", lastFailureReasonCode=" + state.lastFailureReasonCode
                + ", lastFailureDetail=" + state.lastFailureDetail
                + ", retryRemainingMillis=" + TimeUnit.NANOSECONDS.toMillis(Math.max(0L, state.retryAt - System.nanoTime()));
        }
        String ex = "交易设置未准备好或已变化，等待后台校准及新的行情: symbol=" + symbol + ", leverage=" + leverage
            + ", marginMode=" + normalizedMode + ", preparation={" + detail + "}";
        if (loadingExpectedSettings) {
            throw new org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot.PreparationInProgressException(ex);
        }
        throw new OpenCapacityService.CapacityBlockedException(ex);
    }

    /**
     * 在创建轮次和派发前复核令牌，防止配置变化或过期后复用旧准备结果。
     */
    public void requireCurrent(Long id, String symbol, Prepared prepared) {
        if (id == null || symbol == null || prepared == null) {
            throw new OpenCapacityService.CapacityBlockedException("交易准备令牌缺失，拒绝双腿入场");
        }
        String preparationKey = key(id, symbol);
        State state = states.get(preparationKey);
        if (state == null) {
            throw new OpenCapacityService.CapacityBlockedException("交易准备状态已失效，拒绝双腿入场");
        }
        synchronized (state) {
            long now = System.nanoTime();
            Prepared current = state.prepared;
            if (states.get(preparationKey) != state || current == null
                || now >= current.expiresAtNanos() || now >= prepared.expiresAtNanos()
                || !(prepared.equals(current) || prepared.equals(state.previousEquivalentPreparation))) {
                throw new OpenCapacityService.CapacityBlockedException("交易准备令牌已失效或配置已变化，拒绝双腿入场");
            }
        }
    }

    private void requireBalanceAfterRefresh(Long id) {
        try {
            balances.requireSnapshot(id);
        } catch (OpenCapacityService.CapacityBlockedException unavailable) {
            // 后台准备共享同一账户的在途校准，完成后重新核实快照。
            CompletableFuture<Void> balanceRefresh = balances.refresh(id);
            if (balanceRefresh != null) {
                balanceRefresh.join();
            }
            balances.requireSnapshot(id);
        }
    }

    /**
     * TESTNET 后台准备等待账户级持仓校准，再读取可信事实；行情和派发线程仍只读快照。
     * 连接失效、校准失败或代次变化时 requirePositions 仍拒绝，绝不把未知持仓视为空仓。
     */
    private java.util.List<ExchangeGateway.PositionSnapshot> requirePositionsAfterRefresh(State state) {
        try {
            return positions.requirePositions(state.id);
        } catch (OpenCapacityService.CapacityBlockedException unavailable) {
            if (!"TESTNET".equalsIgnoreCase(state.credential.runMode())) {
                throw unavailable;
            }
            CompletableFuture<Void> positionRefresh = positions.refresh(state.id);
            if (positionRefresh != null) {
                try {
                    // 最多等待原重试周期，不取消其他消费者共享的校准任务。
                    positionRefresh.get(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw unavailable;
                } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException failed) {
                    throw unavailable;
                }
            }
            return positions.requirePositions(state.id);
        }
    }

    private CompletableFuture<Void> refresh(String key, State state) {
        synchronized (state) {
            if (state.loading != null) {
                return state.loading;
            }
            if (System.nanoTime() < state.retryAt || state.prepared != null && System.nanoTime() - state.checkedAt < TimeUnit.SECONDS.toNanos(30)) {
                return CompletableFuture.completedFuture(null);
            }
            long revision = state.revision;
            var future = new CompletableFuture<Void>();
            state.loading = future;
            state.loadingStage = "SCHEDULED";
            state.loadingStartedAtNanos = System.nanoTime();
            Thread.ofVirtual().name("quant-trading-preparation").start(() -> {
                long started = System.nanoTime();
                String stage = "ACCOUNT_FACTS";
                updateLoadingStage(state, stage);
                synchronized (state) {
                    state.lastAttemptAt = Instant.now();
                }
                try {
                    stage = "SYMBOL_CONFIGURATION_LOCK";
                    updateLoadingStage(state, stage);
                    // 同账户同交易对的旧/新配置任务串行，网络等待不占用行情线程或数据库事务。
                    synchronized (locks.computeIfAbsent(key, ignored -> new Object())) {
                        if (states.get(key) != state) {
                            return;
                        }
                        stage = "BALANCE_SNAPSHOT";
                        updateLoadingStage(state, stage);
                        requireBalanceAfterRefresh(state.id);
                        stage = "POSITION_SNAPSHOT";
                        updateLoadingStage(state, stage);
                        var active = requirePositionsAfterRefresh(state);
                        // 等待期间若策略/凭证准备代次已经变化，不继续发起规则或配置请求。
                        if ("TESTNET".equalsIgnoreCase(state.credential.runMode())) {
                            synchronized (state) {
                                if (states.get(key) != state || revision != state.revision) {
                                    return;
                                }
                            }
                        }
                        stage = "POSITION_MODE";
                        updateLoadingStage(state, stage);
                        var mode = queryPositionMode(state.id, state.credential);
                        stage = "TRADING_RULE";
                        updateLoadingStage(state, stage);
                        var rule = gateway.queryTradingRule(state.credential, state.symbol);
                        if (mode == null || rule == null || rule.minNotional() == null || rule.minNotional().signum() <= 0 || state.leverage <= 0) {
                            throw new IllegalStateException("交易准备缺少有效模式、规则或杠杆");
                        }
                        if (!state.configured) {
                            stage = "INITIAL_CONFIGURATION_CHECK";
                            updateLoadingStage(state, stage);
                            boolean hasOpenPosition = active.stream().anyMatch(position -> state.symbol.equalsIgnoreCase(position.symbol())
                                && position.quantity().signum() != 0);
                            if ("LIVE".equalsIgnoreCase(state.credential.runMode())) {
                                stage = "LIVE_SAFETY_GATE";
                                updateLoadingStage(state, stage);
                                var safety = state.safety;
                                if (safety == null) {
                                    throw new LiveTradingGate.LiveTradingBlockedException();
                                }
                                liveGate.check(new LiveTradingGate.Checkpoint(safety.systemLiveEnabled(), safety.accountLiveEnabled(), safety.futuresTradePermission(),
                                    safety.withdrawalDisabled(), safety.connectivityVerified(), safety.accountAuthorized(), safety.riskConfigured(), true,
                                    safety.approvedAndNotTripped()));
                            }
                            boolean existingPositionConfigurationMatches = false;
                            if (hasOpenPosition) {
                                stage = "VERIFY_EXISTING_POSITION_CONFIGURATION";
                                updateLoadingStage(state, stage);
                                var current = gateway.querySymbolTradingSettings(state.credential, state.symbol);
                                if (current == null || !state.symbol.equalsIgnoreCase(current.symbol())
                                    || current.marginMode() == null || current.leverage() < 1) {
                                    throw new OpenCapacityService.CapacityBlockedException(
                                        "已有持仓，且无法核实交易所当前保证金模式和杠杆；禁止修改交易设置");
                                }
                                if (state.marginMode.equalsIgnoreCase(current.marginMode()) && state.leverage == current.leverage()) {
                                    // 只读确认现有设置与目标一致时，可准备开仓；绝不在有仓时写入保证金或杠杆。
                                    synchronized (state) {
                                        if (states.get(key) != state || revision != state.revision) {
                                            return;
                                        }
                                    }
                                    balances.requireSnapshot(state.id);
                                    existingPositionConfigurationMatches = true;
                                } else if (positions.requirePositions(state.id).stream().anyMatch(position ->
                                    state.symbol.equalsIgnoreCase(position.symbol()) && position.quantity().signum() != 0)) {
                                    throw new OpenCapacityService.CapacityBlockedException(
                                        "已有持仓，交易所当前设置与策略目标不一致；拒绝自动修改保证金模式或杠杆: currentMarginMode=" + current.marginMode()
                                        + ", currentLeverage=" + current.leverage() + ", targetMarginMode=" + state.marginMode
                                        + ", targetLeverage=" + state.leverage);
                                }
                            }
                            LiveOrderDispatcher.Ticket configTicket = null;
                            LiveOrderDispatcher.ConfigurationReservation configReservation = null;
                            LiveOrderDispatcher dispatcher = null;
                            try {
                                if (!existingPositionConfigurationMatches) {
                                    // REST 读取期间发生外部配置变化/断线时不得继续设置。
                                    synchronized (state) {
                                        if (states.get(key) != state || revision != state.revision) {
                                            return;
                                        }
                                    }
                                    balances.requireSnapshot(state.id);
                                    if (positions.requirePositions(state.id).stream().anyMatch(position -> state.symbol.equalsIgnoreCase(position.symbol()) && position.quantity().signum() != 0)) {
                                        throw new IllegalStateException("准备期间出现持仓，禁止修改交易设置");
                                    }
                                    if ("LIVE".equalsIgnoreCase(state.credential.runMode())) {
                                        dispatcher = liveOrderDispatcher;
                                        if (dispatcher == null) {
                                            throw new IllegalStateException("LIVE 账户配置缺少跨节点调度器，拒绝直接修改 Binance");
                                        }
                                        String dispatchKey = "CFG:" + java.util.UUID.randomUUID();
                                        stage = "LIVE_CONFIGURATION_DISPATCH";
                                        updateLoadingStage(state, stage);
                                        configReservation = dispatcher.beginConfigurationChange(state.id, state.symbol, dispatchKey, state.marginMode, state.leverage);
                                        configTicket = configReservation.ticket();
                                        synchronized (state) {
                                            if (states.get(key) != state || revision != state.revision) {
                                                throw new IllegalStateException("配置等待调度锁期间发生版本变化，拒绝旧配置写入");
                                            }
                                        }
                                        balances.requireSnapshot(state.id);
                                        if (positions.requirePositions(state.id).stream().anyMatch(position -> state.symbol.equalsIgnoreCase(position.symbol()) && position.quantity().signum() != 0)) {
                                            throw new IllegalStateException("取得配置锁后出现持仓，禁止修改保证金或杠杆");
                                        }
                                        stage = "QUERY_LIVE_CONFIGURATION";
                                        updateLoadingStage(state, stage);
                                        var current = gateway.querySymbolTradingSettings(state.credential, state.symbol);
                                        if (current == null || !state.symbol.equalsIgnoreCase(current.symbol())
                                            || current.marginMode() == null || current.leverage() < 0) {
                                            throw new IllegalStateException("无法取得 Binance 当前交易对配置，保留调度阻断");
                                        }
                                        synchronized (state) {
                                            if (states.get(key) != state || revision != state.revision) {
                                                throw new IllegalStateException("查询 Binance 配置期间发生版本变化，拒绝旧配置写入");
                                            }
                                        }
                                        balances.requireSnapshot(state.id);
                                        if (positions.requirePositions(state.id).stream().anyMatch(position -> state.symbol.equalsIgnoreCase(position.symbol()) && position.quantity().signum() != 0)) {
                                            throw new IllegalStateException("查询 Binance 配置后出现持仓，禁止修改保证金或杠杆");
                                        }
                                        if (!state.marginMode.equalsIgnoreCase(current.marginMode())) {
                                            stage = "SET_MARGIN_TYPE";
                                            updateLoadingStage(state, stage);
                                            gateway.setMarginType(state.credential, state.symbol, state.marginMode);
                                        }
                                        synchronized (state) {
                                            if (states.get(key) != state || revision != state.revision) {
                                                throw new IllegalStateException("保证金设置后配置版本变化，拒绝继续修改杠杆");
                                            }
                                        }
                                        balances.requireSnapshot(state.id);
                                        if (positions.requirePositions(state.id).stream().anyMatch(position -> state.symbol.equalsIgnoreCase(position.symbol()) && position.quantity().signum() != 0)) {
                                            throw new IllegalStateException("准备期间出现持仓，禁止修改杠杆");
                                        }
                                        if (current.leverage() != state.leverage) {
                                            stage = "SET_LEVERAGE";
                                            updateLoadingStage(state, stage);
                                            gateway.setLeverage(state.credential, state.symbol, state.leverage);
                                        }
                                        stage = "VERIFY_LIVE_CONFIGURATION";
                                        updateLoadingStage(state, stage);
                                        var verified = gateway.querySymbolTradingSettings(state.credential, state.symbol);
                                        if (verified == null || !state.symbol.equalsIgnoreCase(verified.symbol())
                                            || !state.marginMode.equalsIgnoreCase(verified.marginMode()) || state.leverage != verified.leverage()) {
                                            throw new IllegalStateException("Binance 实际保证金或杠杆与目标配置不一致，保留调度阻断");
                                        }
                                        dispatcher.configurationIntentApplied(configReservation);
                                        dispatcher.configurationApplied(configTicket);
                                        configTicket = null;
                                    } else {
                                        stage = "QUERY_TESTNET_CONFIGURATION";
                                        updateLoadingStage(state, stage);
                                        var current = gateway.querySymbolTradingSettings(state.credential, state.symbol);
                                        if (current == null || !state.symbol.equalsIgnoreCase(current.symbol())
                                            || current.marginMode() == null || current.leverage() < 0) {
                                            throw new IllegalStateException("无法取得 TESTNET 当前交易对配置");
                                        }
                                        synchronized (state) {
                                            if (states.get(key) != state || revision != state.revision) {
                                                throw new IllegalStateException("查询 TESTNET 配置期间发生版本变化，拒绝旧配置写入");
                                            }
                                        }
                                        balances.requireSnapshot(state.id);
                                        if (positions.requirePositions(state.id).stream().anyMatch(position -> state.symbol.equalsIgnoreCase(position.symbol()) && position.quantity().signum() != 0)) {
                                            throw new IllegalStateException("查询 TESTNET 配置后出现持仓，禁止修改保证金或杠杆");
                                        }
                                        if (!state.marginMode.equalsIgnoreCase(current.marginMode())) {
                                            stage = "SET_MARGIN_TYPE";
                                            updateLoadingStage(state, stage);
                                            gateway.setMarginType(state.credential, state.symbol, state.marginMode);
                                        }
                                        synchronized (state) {
                                            if (states.get(key) != state || revision != state.revision) {
                                                throw new IllegalStateException("保证金设置后配置版本变化，拒绝继续修改杠杆");
                                            }
                                        }
                                        balances.requireSnapshot(state.id);
                                        if (positions.requirePositions(state.id).stream().anyMatch(position -> state.symbol.equalsIgnoreCase(position.symbol()) && position.quantity().signum() != 0)) {
                                            throw new IllegalStateException("准备期间出现持仓，禁止修改杠杆");
                                        }
                                        if (current.leverage() != state.leverage) {
                                            stage = "SET_LEVERAGE";
                                            updateLoadingStage(state, stage);
                                            gateway.setLeverage(state.credential, state.symbol, state.leverage);
                                        }
                                        stage = "VERIFY_TESTNET_CONFIGURATION";
                                        updateLoadingStage(state, stage);
                                        var verified = gateway.querySymbolTradingSettings(state.credential, state.symbol);
                                        if (verified == null || !state.symbol.equalsIgnoreCase(verified.symbol())
                                            || !state.marginMode.equalsIgnoreCase(verified.marginMode()) || state.leverage != verified.leverage()) {
                                            throw new IllegalStateException("TESTNET 实际保证金或杠杆与目标配置不一致");
                                        }
                                    }
                                }
                            } catch (RuntimeException ex) {
                                if (configTicket != null) {
                                    try {
                                        // No definitive exchange order ID exists for settings.
                                        // Even an early failure is quarantined until operator proof.
                                        dispatcher.unknown(configTicket);
                                    } catch (RuntimeException quarantineError) {
                                        ex.addSuppressed(quarantineError);
                                    }
                                }
                                throw ex;
                            }
                        }
                        // A previously configured account can drift out of band.
                        // Verify exchange facts before renewing the entry token.
                        if (state.configured && "LIVE".equalsIgnoreCase(state.credential.runMode())) {
                            stage = "VERIFY_CONFIG_DRIFT";
                            updateLoadingStage(state, stage);
                            var verified = gateway.querySymbolTradingSettings(state.credential, state.symbol);
                            if (verified == null || !state.symbol.equalsIgnoreCase(verified.symbol()) || !state.marginMode.equals(verified.marginMode()) || state.leverage != verified.leverage()) {
                                throw new IllegalStateException("Binance 账户配置漂移或无法核实，拒绝续期交易准备令牌");
                            }
                        }
                        stage = "FINAL_BALANCE_SNAPSHOT";
                        updateLoadingStage(state, stage);
                        requireBalanceAfterRefresh(state.id);
                        synchronized (state) {
                            if (states.get(key) == state && revision == state.revision) {
                                state.configured = true;
                                state.liveFailures = null;
                                state.checkedAt = System.nanoTime();
                                Prepared previous = state.prepared;
                                // 同一账户交易对配置的等价续期不让并发读者提前失效；
                                // 旧令牌仍使用自身期限，任何状态破坏或事实变化都不继承它。
                                state.previousEquivalentPreparation = previous != null
                                    && state.checkedAt < previous.expiresAtNanos()
                                    && mode.equals(previous.positionMode()) && rule.equals(previous.rule())
                                    ? previous : null;
                                state.prepared = new Prepared(mode, rule, state.checkedAt + TimeUnit.SECONDS.toNanos(60));
                                state.lastSuccessAt = Instant.now();
                                state.lastFailureAt = null;
                                state.lastFailureStage = null;
                                state.lastFailureType = null;
                                state.lastFailureReasonCode = null;
                                state.lastFailureDetail = null;
                            }
                        }
                    }
                    log.debug("交易后台准备 credentialId={} symbol={} elapsedMillis={}", state.id, state.symbol, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                } catch (Exception ex) {
                    long retryDelayMillis = retryDelayMillis(ex);
                    Throwable rootCause = ex;
                    while (rootCause.getCause() != null && rootCause.getCause() != rootCause) {
                        rootCause = rootCause.getCause();
                    }
                    String failureType = ex.getClass().getSimpleName();
                    String rootFailureType = rootCause.getClass().getSimpleName();
                    String failureSummary = failureType.equals(rootFailureType) ? failureType : failureType + "/" + rootFailureType;
                    String failureReasonCode = ex instanceof LiveOrderDispatcher.DispatchFailureException dispatchFailure
                        ? dispatchFailure.reason().name() : null;
                    String failureDetail = ex instanceof LiveOrderDispatcher.DispatchFailureException dispatchFailure
                        ? dispatchFailure.diagnosticDetail() : safeFailureDetail(ex);
                    boolean shouldLogFailure;
                    synchronized (state) {
                        state.clearPrepared();
                        if (states.get(key) == state && revision == state.revision) {
                            state.liveFailures = ex instanceof LiveTradingGate.LiveTradingBlockedException blocked ? blocked.getFailures() : null;
                            state.lastFailureAt = Instant.now();
                            state.lastFailureStage = stage;
                            state.lastFailureType = failureSummary;
                            state.lastFailureReasonCode = failureReasonCode;
                            state.lastFailureDetail = failureDetail;
                        }
                        state.retryAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(retryDelayMillis);
                        shouldLogFailure = System.nanoTime() >= state.nextFailureLogAt;
                        if (shouldLogFailure) {
                            state.nextFailureLogAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                        }
                    }
                    if (shouldLogFailure) {
                        log.warn("交易后台准备未就绪 credentialId={} symbol={} stage={} failureType={} failureReasonCode={} failureDetail={} configured={} revision={} elapsedMillis={} retryDelayMillis={}",
                            state.id, state.symbol, stage, failureSummary, failureReasonCode, failureDetail, state.configured, revision,
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), retryDelayMillis);
                    }
                } finally {
                    synchronized (state) {
                        if (state.loading == future) {
                            state.loading = null;
                            state.loadingStage = null;
                            state.loadingStartedAtNanos = 0L;
                        }
                    }
                    future.complete(null);
                }
            });
            return future;
        }
    }

    /**
     * 使账户准备状态失效，要求后续决策重新核验。
     */
    public void invalidate(Long id) {
        positionModes.remove(id);
        states.values().stream().filter(state -> state.id.equals(id)).forEach(state -> {
            synchronized (state) {
                state.clearPrepared();
                state.liveFailures = null;
                state.configured = false;
                state.revision++;
            }
        });
    }

    /**
     * 登记使用账户交易准备状态的 Runtime；同一账户交易对由多个策略共享。
     */
    public void retain(Long id, String symbol, Object runtimeOwner) {
        Objects.requireNonNull(runtimeOwner, "runtimeOwner");
        String key = key(id, symbol);
        runtimeOwners.compute(key, (ignored, owners) -> {
            Set<Object> current = owners == null ? Collections.newSetFromMap(new IdentityHashMap<>()) : owners;
            current.add(runtimeOwner);
            return current;
        });
    }

    /**
     * 释放单个 Runtime 的使用权；只有最后一个 Runtime 退出时才清除准备状态。
     */
    public void release(Long id, String symbol, Object runtimeOwner) {
        Objects.requireNonNull(runtimeOwner, "runtimeOwner");
        String key = key(id, symbol);
        runtimeOwners.compute(key, (ignored, owners) -> {
            if (owners == null || !owners.remove(runtimeOwner)) {
                return owners;
            }
            if (!owners.isEmpty()) {
                return owners;
            }
            releaseState(key);
            return null;
        });
    }

    /**
     * 兼容无 Runtime 所有权上下文的显式清理。
     */
    public void release(Long id, String symbol) {
        String key = key(id, symbol);
        runtimeOwners.remove(key);
        releaseState(key);
    }

    private void releaseState(String key) {
        State state = states.remove(key);
        if (state != null) {
            CompletableFuture<Void> loading;
            synchronized (state) {
                state.revision++;
                state.clearPrepared();
                loading = state.loading;
            }
            if (loading != null) {
                loading.join();
            }
        }
    }

    /**
     * 清除账户的本地准备状态。
     */
    public void remove(Long id) {
        invalidate(id);
        String ownerKeyPrefix = id + ":";
        runtimeOwners.keySet().stream().filter(key -> key.startsWith(ownerKeyPrefix))
            .forEach(key -> runtimeOwners.computeIfPresent(key, (ignored, owners) -> null));
        states.entrySet().removeIf(entry -> entry.getValue().id.equals(id));
    }

    /**
     * 在账户设置变更事件后使相关准备缓存失效。
     */
    public void onEvent(Long id, ExchangeGateway.UserDataEvent event) {
        if (event == null) {
            return;
        }
        if ("DISCONNECTED".equals(event.eventType()) || "listenKeyExpired".equals(event.eventType())) {
            invalidate(id);
            return;
        }
        if (!"ACCOUNT_CONFIG_UPDATE".equals(event.eventType()) && !"ACCOUNT_UPDATE".equals(event.eventType())) {
            return;
        }
        try {
            var json = QuantJsonMapper.readMap(event.rawJson());
            if ("ACCOUNT_CONFIG_UPDATE".equals(event.eventType())) {
                positionModes.remove(id);
                if (json.get("ac") instanceof Map<?, ?> config && config.get("l") instanceof Number leverage) {
                    String symbol = Objects.toString(config.get("s"), "");
                    if (symbol.isBlank()) {
                        invalidate(id);
                        return;
                    }
                    State state = states.get(key(id, symbol));
                    // 相同设置的回执不会废弃正在完成的准备，外部不同设置立即失效。
                    if (state != null && state.leverage != leverage.intValue()) {
                        invalidate(id);
                    }
                } else {
                    invalidate(id);
                }
            } else if (json.get("a") instanceof Map<?, ?> account && "MARGIN_TYPE_CHANGE".equals(account.get("m"))) {
                if (!(account.get("P") instanceof java.util.List<?> changes) || changes.isEmpty()) {
                    invalidate(id);
                    return;
                }
                for (Object change : changes) {
                    if (!(change instanceof Map<?, ?> row)) {
                        invalidate(id);
                        return;
                    }
                    State state = states.get(key(id, Objects.toString(row.get("s"), "")));
                    String rawMode = Objects.toString(row.get("mt"), "");
                    if (!"isolated".equalsIgnoreCase(rawMode) && !"cross".equalsIgnoreCase(rawMode)) {
                        invalidate(id);
                        return;
                    }
                    String actual = "isolated".equalsIgnoreCase(rawMode) ? "ISOLATED" : "CROSSED";
                    if (state != null && !state.marginMode.equals(actual)) {
                        invalidate(id);
                        return;
                    }
                }
            }
        } catch (Exception ex) {
            invalidate(id);
        }
    }

    /**
     * 周期性刷新过期或失效的账户准备状态。
     */
    @Scheduled(fixedDelay = 1000, initialDelay = 1000)
    public void reconcile() {
        states.forEach(this::refresh);
    }

    /**
     * 已校验的交易模式和交易对规则，以及本地有效期限。
     */
    public record Prepared(ExchangeGateway.PositionMode positionMode, ExchangeGateway.SymbolRule rule, long expiresAtNanos) {
    }

    private static final class PositionModeCache {
        private final ExchangeGateway.Credential credential;
        private ExchangeGateway.PositionMode mode;
        private long checkedAt;
        private CompletableFuture<ExchangeGateway.PositionMode> loading;

        private PositionModeCache(ExchangeGateway.Credential credential) {
            this.credential = credential;
        }
    }

    private static final class State {
        private final Long id;
        private final ExchangeGateway.Credential credential;
        private final String symbol;
        private final int leverage;
        private final String marginMode;
        private final ExecutionSafetyContext safety;
        private volatile boolean configured;
        private Prepared prepared;
        private Prepared previousEquivalentPreparation;
        private java.util.List<String> liveFailures;
        private long revision;
        private long checkedAt;
        private long retryAt;
        private Instant lastAttemptAt;
        private Instant lastSuccessAt;
        private Instant lastFailureAt;
        private String lastFailureStage;
        private String lastFailureType;
        private String lastFailureReasonCode;
        private String lastFailureDetail;
        private long nextFailureLogAt;
        private CompletableFuture<Void> loading;
        private String loadingStage;
        private long loadingStartedAtNanos;

        private void clearPrepared() {
            prepared = null;
            previousEquivalentPreparation = null;
        }

        private State(Long id, ExchangeGateway.Credential credential, String symbol, int leverage, String marginMode, ExecutionSafetyContext safety) {
            this.id = id;
            this.credential = credential;
            this.symbol = symbol;
            this.leverage = leverage;
            this.marginMode = marginMode;
            this.safety = safety;
        }
    }
}
