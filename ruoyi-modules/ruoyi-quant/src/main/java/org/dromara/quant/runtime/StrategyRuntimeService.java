package org.dromara.quant.runtime;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.decision.DecisionLogCursor;
import org.dromara.quant.decision.DecisionLogEvent;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.ExchangeHistoryCollector;
import org.dromara.quant.exchange.ExchangeTradingPort;
import org.dromara.quant.exchange.ExchangeMarketPort;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.ExecutionResult;
import org.dromara.quant.execution.StrategyFillReplayService;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.market.MarketEventFreshness;
import org.dromara.quant.market.StrategyMarketEventGate;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.market.UserDataStreamHub;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.notification.QuantTradeNotificationService;
import org.dromara.quant.paper.PaperTradingService;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.protection.ProtectionOrderService;
import org.dromara.quant.protection.ProtectionTargetCoordinator;
import org.dromara.quant.reconcile.TradingReconciliationService;
import org.dromara.quant.risk.LiveTradingGate;
import org.dromara.quant.risk.OpenCapacityService;
import org.dromara.quant.runtime.coordination.StrategyEntryGuardService;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLedgerMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.*;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.util.QuantJsonMapper;
import org.redisson.api.RLock;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 事件驱动策略运行时。
 * <p>运行时通过 MarketStreamHub 接收实时行情；仅在行情流不健康或成交价过期时，定时任务才低频查询最新成交价执行本地持仓保护。
 */
@Slf4j
@RequiredArgsConstructor
@Component
public class StrategyRuntimeService {
    /**
     * 量化模块配置。
     */
    private final QuantProperties properties;
    /** 用于跨节点串行化交易对暂停操作与开仓派单。 */
    private final RedissonClient redissonClient;
    /** 凭证身份变化的跨节点即时失效通知；数据库版本轮询作为消息丢失兜底。 */
    private RTopic credentialInvalidationTopic;
    private RTopic credentialDisableTopic;
    private int credentialInvalidationListenerId = -1;
    private int credentialDisableListenerId = -1;
    private final Set<Long> credentialLifecyclePending = ConcurrentHashMap.newKeySet();
    /**
     * 策略实例 Mapper。
     */
    private final QuantStrategyInstanceMapper instanceMapper;
    /**
     * 策略定义 Mapper。
     */
    private final QuantStrategyMapper strategyMapper;
    /**
     * 策略交易对 Mapper。
     */
    private final QuantStrategySymbolMapper strategySymbolMapper;
    /**
     * 交易凭证 Mapper。
     */
    private final QuantCredentialMapper credentialMapper;
    /**
     * 交易对 Mapper。
     */
    private final QuantSymbolMapper symbolMapper;
    /**
     * 持仓 Mapper。
     */
    private final QuantPositionMapper positionMapper;
    /**
     * 策略插件注册表。
     */
    private final StrategyPluginRegistry pluginRegistry;
    private final StrategyRuntimeExtensionCoordinator runtimeExtensionCoordinator;
    /**
     * 交易所统一网关。
     */
    private final ExchangeGateway gateway;
    /** 同环境、同交易对共享的交易规则缓存；缓存失效不改变开仓风控判定。 */
    private final org.dromara.quant.exchange.ExchangeTradingRuleCache tradingRuleCache;
    /**
     * 公共行情流中心。
     */
    private final MarketStreamHub marketStreamHub;
    private final UserDataStreamHub userDataStreamHub;
    private final org.dromara.quant.market.AccountBalanceCache balanceCache;
    private final org.dromara.quant.risk.OpenCapacityService openCapacityService;
    private final org.dromara.quant.execution.TradingPreparationService preparationService;
    private final TradingReconciliationService reconciliationService;
    private final ExecutorService recoveryExecutor = Executors.newVirtualThreadPerTaskExecutor();
    /** 插件开仓信号计算专用执行器；避免在 Runtime 行情锁内运行插件代码。 */
    private final ExecutorService entryEvaluationExecutor = Executors.newVirtualThreadPerTaskExecutor();
    /** Dedicated executor prevents slow account renewals from serializing unrelated strategy leases. */
    private final ExecutorService leaseRenewalExecutor = Executors.newVirtualThreadPerTaskExecutor();
    /**
     * 策略斜率结果 SSE 事件中心。
     */
    private final StrategyMarketTelemetryPublisher slopeTelemetryHub;
    /**
     * 策略运行租约服务。
     */
    private final StrategyRuntimeLeaseService leaseService;
    /**
     * 同 K 线开仓保护服务。
     */
    private final StrategyEntryGuardService entryGuardService;
    /**
     * 策略持仓状态服务。
     */
    private final StrategyPositionStateService stateService;
    /**
     * 交易执行应用服务。
     */
    private final TradeExecutionApplicationService executionService;
    /**
     * 保护单服务。
     */
    private final ProtectionOrderService protectionOrderService;
    /**
     * PAPER 模拟交易服务。
     */
    private final PaperTradingService paperTradingService;
    /**
     * 执行记录服务。
     */
    private final ExecutionRecordService executionRecordService;
    /**
     * 交易通知服务。
     */
    private final QuantTradeNotificationService notificationService;
    @Autowired
    private org.dromara.quant.runtime.service.StrategyCloseLifecycleService closeLifecycleService;
    @Autowired
    private org.dromara.quant.runtime.service.StrategyOpenLifecycleService openLifecycleService;
    @Autowired
    private StrategyRuntimeMarketBootstrapService marketBootstrapService;
    /**
     * 用于执行需要数据库原子语义的 SQL 操作。
     */
    private final StrategyRuntimeLedgerMapper runtimeLedgerMapper;
    /**
     * 当前 JVM 节点正在运行的策略实例上下文。
     */
    private final Map<Long, ActiveRuntime> activeRuntimes = new ConcurrentHashMap<>();
    /** Prevents overlapping durable protection-cleanup recovery attempts for one strategy instance. */
    private final Set<Long> protectionCleanupRecoveries = ConcurrentHashMap.newKeySet();
    private final Set<Long> fillProjectionBootstraps = ConcurrentHashMap.newKeySet();
    /** 同一凭证/交易对的 REST 本地保护价格查询单飞门禁。 */
    private final Set<String> restProtectionPriceQueries = ConcurrentHashMap.newKeySet();
    /** 同一策略交易对的实例初始化与运行开关更新使用同一把锁。 */
    private final ConcurrentHashMap<Long, Object> strategySymbolLocks = new ConcurrentHashMap<>();
    /**
     * Limit repeated blocked LIVE startup diagnostics to one per strategy per minute.
     */
    private final Map<Long, Long> nextLiveStreamOwnershipLogAt = new ConcurrentHashMap<>();
    private final Map<Long, Long> nextTradeLeaseDiagnosticLogAt = new ConcurrentHashMap<>();
    /**
     * Limit detailed stale-exposure diagnostics while the strategy is blocked.
     */
    private final Map<Long, Long> nextExposureDiagnosticLogAt = new ConcurrentHashMap<>();
    private final Map<Long, Long> nextFillProjectionDiagnosticLogAt = new ConcurrentHashMap<>();
    private final Map<Long, Long> nextEntryProtectionGateLogAt = new ConcurrentHashMap<>();
    /** Persist one trade-decision record per continuous protection-cleanup blocked period. */
    private final Set<Long> entryProtectionGateDecisionLogged = ConcurrentHashMap.newKeySet();
    @Autowired
    private org.dromara.quant.decision.TradeDecisionLogService decisionLogs;
    @Autowired
    private org.dromara.quant.execution.StrategyFillAuditService fillAudit;
    @Autowired(required = false)
    private StrategyFillReplayService fillReplay;
    @Autowired
    private StrategyPositionPerformanceHub positionPerformanceHub;

    /**
     * 返回运行时生效的保证金模式；交易对覆盖优先于策略默认值。
     */
    private static String effectiveMarginMode(ActiveRuntime runtime) {
        return effectiveMarginMode(runtime.strategySymbol, runtime.strategy);
    }

    private static String effectiveMarginMode(QuantStrategySymbol strategySymbol, QuantStrategy strategy) {
        String mode = strategySymbol.getMarginMode();
        if (mode == null || mode.isBlank()) {
            mode = strategy.getDefaultMarginMode();
        }
        return mode == null || mode.isBlank() ? "ISOLATED" : mode.toUpperCase(java.util.Locale.ROOT);
    }

    /**
     * 计算基础价格收益率。
     */
    private static BigDecimal calculateReturnRate(String direction, BigDecimal closePrice, BigDecimal entryPrice) {
        if (closePrice == null || entryPrice == null || entryPrice.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal delta = "SHORT".equalsIgnoreCase(direction) ? entryPrice.subtract(closePrice) : closePrice.subtract(entryPrice);
        return delta.divide(entryPrice, 12, RoundingMode.HALF_UP);
    }

    /**
     * 计算包含杠杆后的策略回报率。
     */
    private static BigDecimal leveragedReturnRate(ActiveRuntime runtime, String direction, BigDecimal closePrice, BigDecimal entryPrice) {
        BigDecimal raw = calculateReturnRate(direction, closePrice, entryPrice);
        int leverage = runtime == null || runtime.strategySymbol == null || runtime.strategySymbol.getLeverage() == null ? (runtime == null || runtime.strategy == null ? 1 :
         Math.max(1, runtime.strategy.getDefaultLeverage())) : Math.max(1, runtime.strategySymbol.getLeverage());
        if (runtime != null && runtime.state != null && runtime.state.getFrozenLeverage() != null) {
            leverage = runtime.state.getFrozenLeverage();
        }
        return raw.multiply(BigDecimal.valueOf(leverage));
    }

    /**
     * 根据价格变化和数量计算盈亏金额。
     */
    private static BigDecimal calculateProfitAmount(String direction, BigDecimal closePrice, BigDecimal entryPrice, BigDecimal quantity) {
        if (closePrice == null || entryPrice == null || quantity == null) {
            return null;
        }
        BigDecimal delta = "SHORT".equalsIgnoreCase(direction) ? entryPrice.subtract(closePrice) : closePrice.subtract(entryPrice);
        return delta.multiply(quantity);
    }

    /**
     * 持仓减仓或平仓事实已确认后再入队通知；通知设施异常不能回滚或阻断交易状态恢复。
     */
    private void notifyCloseSafely(ActiveRuntime runtime, String direction, BigDecimal quantity, BigDecimal entryPrice, BigDecimal closePrice,
                                   BigDecimal profitAmount, BigDecimal profitRate, String closeType, String reason) {
        try {
            BigDecimal maximumReturnRate = runtime.state == null ? null : runtime.state.getMaximumReturnRate();
            Instant openTime = runtime.state == null || runtime.state.getOpenedAt() == null ? null
                : runtime.state.getOpenedAt().atZone(ZoneId.of("Asia/Shanghai")).toInstant();
            if ("PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                String executionKey = runtime.state == null ? null : runtime.state.getPendingIdempotencyKey();
                if ((executionKey == null || executionKey.isBlank())
                    && runtime.state != null && runtime.state.getPendingOrderId() != null) {
                    executionKey = "ORDER:" + runtime.state.getPendingOrderId();
                }
                if (executionKey == null || executionKey.isBlank()) {
                    log.error("PAPER 平仓已确认，但缺少持久化执行幂等键，通知无法安全入队 instanceId={} symbol={} closeType={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), closeType);
                    return;
                }
                var account = paperTradingService.find(runtime.credential.getId());
                closeLifecycleService.notifyPaperClose(runtime.strategy, runtime.credential, runtime.symbol.getSymbol(),
                    direction, quantity, entryPrice, closePrice, profitAmount, runtime.symbol.getQuoteAsset(),
                    account == null ? null : account.getBalance(), account == null ? null : account.getAvailableBalance(),
                    account == null ? null : account.getUnrealizedPnl(), maximumReturnRate, openTime,
                    Instant.now(), profitRate, closeType, reason, executionKey);
            } else {
                Long orderId = runtime.state == null ? null : runtime.state.getPendingOrderId();
                closeLifecycleService.notifyLiveClose(runtime.strategy, runtime.credential, runtime.instance.getId(),
                    runtime.state == null ? null : runtime.state.getPositionCycleKey(), runtime.symbol.getSymbol(),
                    direction, quantity, entryPrice, orderId, runtime.symbol.getQuoteAsset(), maximumReturnRate,
                    openTime, profitRate, closeType, reason);
            }
        } catch (RuntimeException ex) {
            log.error("已确认平仓通知处理失败 instanceId={} symbol={} closeType={}", runtime.instance.getId(), runtime.symbol.getSymbol(), closeType, ex);
        }
    }

    /**
     * 清理已确认完成的待执行动作。
     */
    /**
     * 生成带业务语义的交易执行幂等键。
     */
    private static String buildIdempotencyKey(ActiveRuntime runtime, String action, Instant time) {
        return "STRATEGY:" + runtime.instance.getId() + ":" + action + ":" + time.toEpochMilli();
    }

    /**
     * 判断是否启用 1 分钟 MA5/MA7 开仓方向过滤；未显式配置时保持插件默认启用。
     */
    private static boolean entryMaDirectionFilterEnabled(StrategyPlugin plugin, Map<String, Object> params) {
        return plugin.requiresEntryMarketData(params);
    }

    /**
     * 读取正整数配置，非法时使用默认值。
     */
    private static int positiveInt(Object value, int fallback) {
        if (value instanceof Number number && number.intValue() > 0) {
            return number.intValue();
        }
        if (value != null) {
            try {
                int parsed = Integer.parseInt(String.valueOf(value));
                if (parsed > 0) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    /**
     * 在策略启动时校验保护参数范围，阻止非法比例进入下单链路。
     */
    private static void validateProtectionRatios(QuantStrategy strategy, QuantStrategySymbol symbol) {
        for (BigDecimal ratio : Arrays.asList(strategy.getDefaultStopLossRatio(), symbol.getStopLossRatio())) {
            if (ratio != null && (ratio.signum() <= 0 || ratio.compareTo(BigDecimal.ONE) >= 0)) {
                throw new IllegalArgumentException("默认/绑定止损比例必须 > 0 且 < 1");
            }
        }
    }

    private static void freezeOrderEntryPrice(QuantStrategyPositionState state, ExchangeGateway.OrderSnapshot order) {
        freezeOrderEntryPrice(state, order, false);
    }

    private static void freezeOrderEntryPrice(QuantStrategyPositionState state, ExchangeGateway.OrderSnapshot order, boolean preserveExtrema) {
        if (order != null && order.averagePrice() != null && order.averagePrice().signum() > 0) {
            state.setEntryPrice(order.averagePrice());
            state.setHighestPriceSinceEntry(preserveExtrema && state.getHighestPriceSinceEntry() != null
                ? state.getHighestPriceSinceEntry().max(order.averagePrice()) : order.averagePrice());
            state.setLowestPriceSinceEntry(preserveExtrema && state.getLowestPriceSinceEntry() != null
                ? state.getLowestPriceSinceEntry().min(order.averagePrice()) : order.averagePrice());
        }
    }

    /**
     * 合并交易所侧完全相同的条件单目标。策略退出判断仍保留全部信号，
     * 这里只避免硬止损、策略止损和交易对止损重复创建相同的 Binance 单。
     */
    static List<ProtectionSignal> deduplicateExchangeProtectionSignals(List<ProtectionSignal> signals, QuantPosition position, BigDecimal initialQuantity,
     BigDecimal hardStopRatio, ExchangeGateway.SymbolRule rule, int leverage) {
        if (signals == null || signals.isEmpty() || position == null || position.getQuantity() == null) {
            return List.of();
        }
        Set<String> targets = new HashSet<>();
        if (hardStopRatio != null && hardStopRatio.signum() > 0 && hardStopRatio.compareTo(BigDecimal.ONE) < 0 && position.getEntryPrice() != null && position.getEntryPrice().signum() > 0) {
            BigDecimal priceRate = hardStopRatio.negate().divide(BigDecimal.valueOf(Math.max(1, leverage)), 12, RoundingMode.HALF_UP);
            BigDecimal stop = "SHORT".equalsIgnoreCase(position.getPositionSide())
                ? position.getEntryPrice().multiply(BigDecimal.ONE.subtract(priceRate))
                : position.getEntryPrice().multiply(BigDecimal.ONE.add(priceRate));
            addProtectionTarget(targets, "STOP_MARKET", position.getQuantity(), stop, rule);
        }
        List<ProtectionSignal> result = new ArrayList<>();
        for (ProtectionSignal signal : signals) {
            if (signal == null) {
                continue;
            }
            if (signal.triggerPrice() == null) {
                result.add(signal);
                continue;
            }
            if (!Set.of("LOCAL_STOP", "SYMBOL_STOP").contains(signal.type())) {
                result.add(signal);
                continue;
            }
            BigDecimal base = signal.quantityBase() == ProtectionSignal.QuantityBase.INITIAL && initialQuantity != null ? initialQuantity : position.getQuantity();
            BigDecimal quantity = base.multiply(signal.quantityRate() == null ? BigDecimal.ONE : signal.quantityRate()).min(position.getQuantity());
            if (addProtectionTarget(targets, signal.orderType(), quantity, signal.triggerPrice(), rule)) {
                result.add(signal);
            }
        }
        return List.copyOf(result);
    }

    private static boolean addProtectionTarget(Set<String> targets, String orderType, BigDecimal quantity, BigDecimal triggerPrice, ExchangeGateway.SymbolRule rule) {
        if (quantity == null || quantity.signum() <= 0 || triggerPrice == null || triggerPrice.signum() <= 0) {
            return true;
        }
        if (rule != null) {
            quantity = org.dromara.quant.exchange.QuantityNormalizer.quantity(quantity, rule, "MARKET");
            triggerPrice = org.dromara.quant.exchange.QuantityNormalizer.price(triggerPrice, rule);
        }
        String key =
         (orderType == null ? "STOP_MARKET" : orderType.toUpperCase(Locale.ROOT)) + ":" + quantity.stripTrailingZeros().toPlainString() + ":" + triggerPrice.stripTrailingZeros().toPlainString();
        return targets.add(key);
    }

    /**
     * 确保指定策略实例拥有有效运行上下文和租约。
     */

    /**
     * 更新指定策略交易对的独立运行开关。等待当前开仓决策/派单临界区结束后再返回。
     */
    public void setStrategySymbolRuntimeEnabled(Long strategySymbolId, boolean enabled) {
        if (strategySymbolId == null) {
            throw new org.dromara.common.core.exception.ServiceException("策略交易对绑定标识不能为空");
        }
        // 分布式锁让暂停接口等待其他节点正在执行的开仓决策/派单结束后再返回。
        RLock distributedLock = redissonClient.getLock(strategySymbolRuntimeLockKey(strategySymbolId));
        distributedLock.lock();
        try {
            QuantStrategySymbol binding = strategySymbolMapper.selectById(strategySymbolId);
            if (binding == null) {
                throw new org.dromara.common.core.exception.ServiceException("策略交易对绑定不存在");
            }
            boolean stateChanged = !Objects.equals(binding.getRuntimeEnabled(), enabled);
            binding.setRuntimeEnabled(enabled);
            // 相同状态的重复请求直接视为成功，避免受 JDBC affected-rows 配置影响。
            if (stateChanged && strategySymbolMapper.updateById(binding) != 1) {
                throw new org.dromara.common.core.exception.ServiceException("保存策略交易对运行状态失败");
            }
            runtimeExtensionCoordinator.setStrategySymbolRuntimeEnabled(strategySymbolId, enabled);
            activeRuntimes.values().stream()
                .filter(runtime -> runtime.strategySymbol != null && strategySymbolId.equals(runtime.strategySymbol.getId()))
                .forEach(runtime -> {
                    runtime.entryDispatchLock.lock();
                    try {
                        runtime.runtimeEnabled = enabled;
                        runtime.strategySymbol.setRuntimeEnabled(enabled);
                    } finally {
                        runtime.entryDispatchLock.unlock();
                    }
                });
        } finally {
            if (distributedLock.isHeldByCurrentThread()) distributedLock.unlock();
        }
    }

    private static String strategySymbolRuntimeLockKey(Long strategySymbolId) {
        return "quant:strategy-symbol-runtime:" + strategySymbolId;
    }

    @PostConstruct
    public void subscribeCredentialLifecycleEvents() {
        credentialInvalidationTopic = redissonClient.getTopic("quant:credential-runtime-invalidation");
        credentialInvalidationListenerId = credentialInvalidationTopic.addListener(Long.class,
            (channel, credentialId) -> scheduleCredentialLifecycleAction(credentialId, false));
        credentialDisableTopic = redissonClient.getTopic("quant:credential-runtime-disable");
        credentialDisableListenerId = credentialDisableTopic.addListener(Long.class,
            (channel, credentialId) -> scheduleCredentialLifecycleAction(credentialId, true));
    }

    /** 在凭证变更事务提交后广播给所有 JVM，并立即处理当前节点。 */
    public void invalidateCredentialAcrossNodes(Long credentialId) {
        if (credentialId == null) {
            return;
        }
        publishCredentialLifecycleEvent(credentialInvalidationTopic, credentialId);
        scheduleCredentialLifecycleAction(credentialId, false);
    }

    /** 禁用凭证时广播保护模式切换，避免其他 JVM 继续使用旧凭证。 */
    public void disableCredentialAcrossNodes(Long credentialId) {
        if (credentialId == null) {
            return;
        }
        publishCredentialLifecycleEvent(credentialDisableTopic, credentialId);
        scheduleCredentialLifecycleAction(credentialId, true);
    }

    private void scheduleCredentialLifecycleAction(Long credentialId, boolean disabled) {
        if (credentialId == null || !credentialLifecyclePending.add(credentialId)) {
            return;
        }
        try {
            recoveryExecutor.execute(() -> {
                try {
                    if (disabled) {
                        disableCredential(credentialId);
                    } else {
                        invalidateCredential(credentialId);
                    }
                } finally {
                    credentialLifecyclePending.remove(credentialId);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            credentialLifecyclePending.remove(credentialId);
            log.warn("凭证生命周期失效任务未能提交 credentialId={} executorShutdown={}", credentialId, recoveryExecutor.isShutdown());
        }
    }

    private void publishCredentialLifecycleEvent(RTopic topic, Long credentialId) {
        try {
            if (topic != null) {
                topic.publish(credentialId);
            }
        } catch (RuntimeException ex) {
            log.error("凭证生命周期跨节点通知发送失败 credentialId={}；数据库版本轮询将负责兜底", credentialId, ex);
        }
    }

    /**
     * Redis Pub/Sub 消息可能在节点断连期间丢失；每秒按凭证 Runtime 版本核对本地 Runtime。
     * 只查询 ID、Runtime 版本和状态，不读取或加载 API Key/Secret。
     */
    public void refreshActiveRuntimeCredentialVersions() {
        Map<Long, Set<Long>> runtimeVersions = new HashMap<>();
        for (ActiveRuntime runtime : activeRuntimes.values()) {
            if (runtime != null && !runtime.closed && runtime.credential.getId() != null) {
                runtimeVersions.computeIfAbsent(runtime.credential.getId(), ignored -> new HashSet<>())
                    .add(runtime.credential.getCredentialRuntimeVersion());
            }
        }
        runtimeExtensionCoordinator.refreshCredentialVersions();
        if (runtimeVersions.isEmpty()) {
            return;
        }
        List<QuantCredential> credentials = credentialMapper.selectList(new LambdaQueryWrapper<QuantCredential>()
            .select(QuantCredential::getId, QuantCredential::getCredentialRuntimeVersion, QuantCredential::getStatus)
            .in(QuantCredential::getId, runtimeVersions.keySet()));
        Map<Long, QuantCredential> latestById = new HashMap<>();
        credentials.forEach(credential -> latestById.put(credential.getId(), credential));
        runtimeVersions.forEach((credentialId, versions) -> {
            QuantCredential latest = latestById.get(credentialId);
            if (latest == null || !versions.contains(latest.getCredentialRuntimeVersion())) {
                if (latest != null && "1".equals(latest.getStatus())) {
                    scheduleCredentialLifecycleAction(credentialId, true);
                } else {
                    scheduleCredentialLifecycleAction(credentialId, false);
                }
            }
        });
    }

    /**
     * 按配置周期发现/停止实例，并同步一次真实持仓；实时价格不在这里轮询。
     */
    public void supervise() {
        log.debug("策略运行时监督任务开始 runtimeEnabled={}", properties.getRuntime().isEnabled());
        if (!properties.getRuntime().isEnabled()) {
            stopAll();
            recoverClosedProtectionCleanup();
            return;
        }
        List<QuantStrategyInstance> instances = instanceMapper.selectList(new LambdaQueryWrapper<QuantStrategyInstance>().eq(QuantStrategyInstance::getStatus, "RUNNING"));
        // 停止开仓不等于停止已有持仓的保护，重启后仍恢复未平仓实例。
        Set<Long> discovered = new HashSet<>();
        instances.forEach(instance -> discovered.add(instance.getId()));
        for (QuantStrategyPositionState state : stateService.findUnclosedSingle()) {
            if (discovered.add(state.getInstanceId())) {
                QuantStrategyInstance instance = instanceMapper.selectById(state.getInstanceId());
                if (instance != null && "STOPPED".equals(instance.getStatus())) {
                    instances.add(instance);
                }
            }
        }
        log.debug("策略运行时监督任务发现运行/持仓保护实例数量={}", instances.size());
        Set<Long> activeIds = new HashSet<>();
        for (QuantStrategyInstance instance : instances) {
            try {
                if (ensureRuntime(instance)) {
                    activeIds.add(instance.getId());
                }
            } catch (TradingReconciliationService.SnapshotSupersededException ex) {
                // 快照被更新的私有流事实作废时，协调服务已安排只读重试；这不是策略执行故障。
                // 保留实例，避免 retainOnly 将本轮暂时无法核验的持仓/保护运行时误判为失效。
                activeIds.add(instance.getId());
                log.warn("账户持仓快照已被更新事件覆盖，等待只读重试 instanceId={} credentialId={} message={}",
                    instance.getId(), instance.getCredentialId(), ex.getMessage());
            } catch (RuntimeException ex) {
                // 初始化/刷新异常不等于实例已失效；保留本轮实例，由下一次监督重试。
                // 这也覆盖不在普通 activeRuntimes 中的独立策略扩展运行时。
                activeIds.add(instance.getId());
                recordError(instance, ex);
            }
        }
        activeRuntimes.keySet().removeIf(id -> {
            if (!activeIds.contains(id)) {
                ActiveRuntime runtime = activeRuntimes.remove(id);
                closeRuntime(runtime);
                return true;
            }
            return false;
        });
        runtimeExtensionCoordinator.retainOnly(activeIds);
        recoverClosedProtectionCleanup();
    }

    /**
     * 删除策略或切换插件版本前，确认各独立策略插件没有未完成的专属持久化事实。
     */
    public void assertNoUnresolvedPluginState(Long strategyId) {
        if (strategyId == null) {
            return;
        }
        QuantStrategy strategy = strategyMapper.selectById(strategyId);
        if (strategy == null || strategy.getPluginCode() == null || strategy.getPluginCode().isBlank()
            || strategy.getPluginVersion() == null || strategy.getPluginVersion().isBlank()
            || !pluginRegistry.isRegistered(strategy.getPluginCode(), strategy.getPluginVersion())) {
            throw new org.dromara.common.core.exception.ServiceException(
                "策略绑定的插件版本未部署或身份不完整，无法核实插件专属交易事实，禁止删除或切换插件版本");
        }
        StrategyPlugin plugin = pluginRegistry.require(strategy.getPluginCode(), strategy.getPluginVersion());
        if (runtimeExtensionCoordinator.hasUnresolvedRuntimeState(plugin, strategyId)) {
            throw new org.dromara.common.core.exception.ServiceException(
                "策略仍存在插件专属的未完成交易轮次或恢复事实，禁止删除或切换插件版本");
        }
    }

    /**
     * 凭证被删除或交易身份发生变化后，立即关闭本节点引用旧凭证的 Runtime。
     * 关闭流程会等待已提交的保护/平仓任务，不会取消可能已发送的交易请求。
     */
    public void invalidateCredential(Long credentialId) {
        if (credentialId == null) {
            return;
        }
        runtimeExtensionCoordinator.invalidateCredential(credentialId);
        for (Map.Entry<Long, ActiveRuntime> entry : activeRuntimes.entrySet()) {
            ActiveRuntime runtime = entry.getValue();
            if (runtime != null && Objects.equals(runtime.credential.getId(), credentialId)
                && activeRuntimes.remove(entry.getKey(), runtime)) {
                if (runtime.position != null || runtime.hasPendingAction()) {
                    log.error("交易凭证已变更/删除，旧 Runtime 停止继续访问交易所；现有持仓需由新凭证核实 instanceId={} credentialId={} symbol={}",
                        runtime.instance.getId(), credentialId, runtime.symbol.getSymbol());
                }
                closeRuntime(runtime);
            }
        }
    }

    /**
     * 凭证被禁用时停止开仓，但不丢弃仍有持仓或未决动作的本地保护上下文。
     */
    public void disableCredential(Long credentialId) {
        if (credentialId == null) {
            return;
        }
        runtimeExtensionCoordinator.disableCredential(credentialId);
        QuantCredential latestCredential = credentialMapper.selectById(credentialId);
        for (Map.Entry<Long, ActiveRuntime> entry : activeRuntimes.entrySet()) {
            ActiveRuntime runtime = entry.getValue();
            if (runtime == null || !Objects.equals(runtime.credential.getId(), credentialId)) {
                continue;
            }
            boolean retainForRecovery;
            synchronized (runtime) {
                if (latestCredential != null) {
                    runtime.credential = latestCredential;
                }
                runtime.runtimeEnabled = false;
                runtime.protectionOnly = true;
                retainForRecovery = runtime.position != null || runtime.hasPendingAction()
                    || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired())
                        || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery())
                        || "PROTECTION_CLEANUP".equals(runtime.state.getStatus()));
            }
            if (!retainForRecovery && activeRuntimes.remove(entry.getKey(), runtime)) {
                closeRuntime(runtime);
            }
        }
    }

    /**
     * 策略实例停止或绑定失效时立即禁止新开仓；已有持仓和未决动作继续保留保护 Runtime。
     */
    public void invalidateInstance(Long instanceId) {
        if (instanceId == null) {
            return;
        }
        runtimeExtensionCoordinator.stopInstance(instanceId);
        QuantStrategyInstance instance = instanceMapper.selectById(instanceId);
        if (instance == null || instance.getStrategySymbolId() == null) {
            invalidateInstanceRuntime(instanceId);
            return;
        }
        Object symbolLock = strategySymbolLocks.computeIfAbsent(instance.getStrategySymbolId(), ignored -> new Object());
        synchronized (symbolLock) {
            invalidateInstanceRuntime(instanceId);
        }
    }

    private void invalidateInstanceRuntime(Long instanceId) {
        ActiveRuntime runtime = activeRuntimes.get(instanceId);
        if (runtime == null) {
            return;
        }
        boolean retainForRecovery;
        synchronized (runtime) {
            runtime.runtimeEnabled = false;
            runtime.protectionOnly = true;
            retainForRecovery = runtime.position != null || runtime.hasPendingAction()
                || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired())
                    || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery())
                    || "PROTECTION_CLEANUP".equals(runtime.state.getStatus()));
        }
        if (!retainForRecovery && activeRuntimes.remove(instanceId, runtime)) {
            closeRuntime(runtime);
        }
    }
    /**
     * 已关闭周期的保护单清理不能依赖 ActiveRuntime；STOPPED 实例也必须能够从持久化状态恢复。
     */
    private void recoverClosedProtectionCleanup() {
        for (QuantStrategyPositionState state : stateService.findClosedProtectionCleanupPending()) {
            Long instanceId = state.getInstanceId();
            if (instanceId == null || activeRuntimes.containsKey(instanceId) || !protectionCleanupRecoveries.add(instanceId)) {
                continue;
            }
            try {
                recoveryExecutor.execute(() -> {
                    try {
                        QuantStrategyPositionState latest = stateService.findByInstance(instanceId);
                        if (latest == null || !Objects.equals(latest.getId(), state.getId())
                            || !"CLOSED".equals(latest.getStatus())
                            || latest.getPositionQty() == null || latest.getPositionQty().signum() != 0
                            || latest.getPositionId() == null || latest.getPositionCycleKey() == null
                            || latest.getPendingAction() != null
                            || !Boolean.TRUE.equals(latest.getRecoveryRequired()) && !Boolean.TRUE.equals(latest.getUnsafeRecovery())) {
                            return;
                        }

                        QuantStrategyInstance instance = instanceMapper.selectById(instanceId);
                        if (instance == null || !"STOPPED".equals(instance.getStatus())) {
                            return;
                        }
                        QuantCredential credential = credentialMapper.selectById(instance.getCredentialId());
                        QuantStrategySymbol binding = strategySymbolMapper.selectById(instance.getStrategySymbolId());
                        QuantSymbol symbol = binding == null ? null : symbolMapper.selectById(binding.getSymbolId());
                        if (credential == null || symbol == null || credential.getId() == null) {
                            return;
                        }

                        boolean live = !"PAPER".equalsIgnoreCase(credential.getRunMode());
                        if (live) {
                            List<ExchangeGateway.PositionSnapshot> snapshots =
                                gateway.queryPositions(executionService.toCredential(credential), symbol.getSymbol());
                            if (snapshots == null || snapshots.stream().anyMatch(snapshot ->
                                snapshot == null || !symbol.getSymbol().equalsIgnoreCase(snapshot.symbol())
                                    || snapshot.quantity() == null || snapshot.quantity().signum() != 0)) {
                                log.warn("已关闭周期保护清理暂缓：交易所空仓未得到完整确认 instanceId={} positionId={} symbol={}",
                                    instanceId, latest.getPositionId(), symbol.getSymbol());
                                return;
                            }
                        }

                        boolean cleaned = protectionOrderService.cancelActiveProtectionOrders(
                            credential.getId(), latest.getPositionId(), latest.getPositionCycleKey(), live);
                        if (!cleaned) {
                            log.warn("已关闭周期保护单撤销未全部确认，保留恢复标记 instanceId={} positionId={} cycle={}",
                                instanceId, latest.getPositionId(), latest.getPositionCycleKey());
                            return;
                        }

                        QuantStrategyPositionState confirmed = stateService.findByInstance(instanceId);
                        if (confirmed == null || !Objects.equals(confirmed.getId(), latest.getId())
                            || !Objects.equals(confirmed.getPositionId(), latest.getPositionId())
                            || !Objects.equals(confirmed.getPositionCycleKey(), latest.getPositionCycleKey())
                            || !"CLOSED".equals(confirmed.getStatus())
                            || confirmed.getPositionQty() == null || confirmed.getPositionQty().signum() != 0
                            || confirmed.getPendingAction() != null) {
                            return;
                        }
                        confirmed.setRecoveryRequired(false);
                        confirmed.setUnsafeRecovery(false);
                        stateService.save(confirmed);
                        log.info("已关闭周期保护单清理恢复完成 instanceId={} positionId={} cycle={}",
                            instanceId, confirmed.getPositionId(), confirmed.getPositionCycleKey());
                    } catch (RuntimeException ex) {
                        log.warn("已关闭周期保护单清理恢复失败，保留恢复标记 instanceId={} errorType={}",
                            instanceId, ex.getClass().getSimpleName());
                    } finally {
                        protectionCleanupRecoveries.remove(instanceId);
                    }
                });
            } catch (RuntimeException ex) {
                protectionCleanupRecoveries.remove(instanceId);
                throw ex;
            }
        }
    }

    /**
     * 按配置间隔恢复运行实例的持仓事实；同一凭证的实例共享账户级快照。
     */
    public void reconcileRunningPositions() {
        activeRuntimes.values().forEach(this::requestReconciliation);
    }
    /**
     * 行情流断开或成交价过期时，低频查询最新成交价，仅驱动已有持仓的本地保护退出。
     */
    public void checkStaleMarketProtectionPrices() {
        long nowMillis = System.currentTimeMillis();
        long maxEventAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
        for (ActiveRuntime runtime : activeRuntimes.values()) {
            if (runtime == null || !canEvaluateRestProtection(runtime) || !isMarketPriceStale(runtime, Instant.now(), maxEventAgeMillis)) {
                continue;
            }
            synchronized (runtime) {
                if (!canEvaluateRestProtection(runtime) || !isMarketPriceStale(runtime, Instant.now(), maxEventAgeMillis)
                    || nowMillis < runtime.nextRestProtectionPollAt) {
                    continue;
                }
                runtime.nextRestProtectionPollAt = nowMillis + 2_000L;
            }
            String queryKey = runtime.credential.getId() + ":" + runtime.symbol.getSymbol().toUpperCase(Locale.ROOT);
            if (!restProtectionPriceQueries.add(queryKey)) {
                continue;
            }
            try {
                recoveryExecutor.execute(() -> {
                    try {
                        QuantPosition expectedPosition;
                        QuantStrategyPositionState expectedState;
                        synchronized (runtime) {
                            if (!canEvaluateRestProtection(runtime)) {
                                return;
                            }
                            expectedPosition = runtime.position;
                            expectedState = runtime.state;
                        }
                        long requestStartedAt = System.nanoTime();
                        ExchangeGateway.PriceSnapshot snapshot = gateway.queryLastTradePrice(runtime.credential.getRunMode(), runtime.symbol.getSymbol());
                        long requestDurationMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - requestStartedAt);
                        Instant observedAt = snapshot == null ? null : snapshot.observedAt();
                        BigDecimal price = snapshot == null ? null : snapshot.lastTradePrice();
                        Instant completedAt = Instant.now();
                        Instant exchangeNow = completedAt.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
                        long snapshotAgeMillis = observedAt == null ? Long.MAX_VALUE
                            : java.time.Duration.between(observedAt, exchangeNow).toMillis();
                        if (snapshot == null || !runtime.symbol.getSymbol().equalsIgnoreCase(snapshot.symbol())
                            || price == null || price.signum() <= 0 || observedAt == null
                            || requestDurationMillis > maxEventAgeMillis || snapshotAgeMillis < 0 || snapshotAgeMillis > maxEventAgeMillis) {
                            return;
                        }
                        StrategyContext context;
                        synchronized (runtime) {
                            if (runtime.position != expectedPosition || runtime.state != expectedState
                                || !canEvaluateRestProtection(runtime)
                                || !isMarketPriceStale(runtime, Instant.now(), maxEventAgeMillis)) {
                                return;
                            }
                            if (!updateRuntimeExtrema(runtime, price)) {
                                return;
                            }
                            ExchangeGateway.MarketEvent event = new ExchangeGateway.MarketEvent("TRADE", runtime.symbol.getSymbol(),
                                runtime.strategySymbol.getIntervalCode(), price, null, observedAt);
                            context = buildContext(runtime, price, event);
                        }
                        // 只调用退出判断，不进入 evaluate()，因此不会触发开仓或普通策略信号。
                        evaluateExit(runtime, context);
                    } catch (RuntimeException ex) {
                        long logNow = System.currentTimeMillis();
                        if (logNow >= runtime.nextRestProtectionPriceLogAt) {
                            runtime.nextRestProtectionPriceLogAt = logNow + 60_000L;
                            log.warn("行情流不可用时 REST 本地保护价格查询失败 instanceId={} credentialId={} symbol={} errorType={}",
                                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName());
                        }
                    } finally {
                        restProtectionPriceQueries.remove(queryKey);
                    }
                });
            } catch (RuntimeException ex) {
                restProtectionPriceQueries.remove(queryKey);
                log.warn("REST 本地保护价格查询任务无法提交 instanceId={} symbol={} errorType={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName());
            }
        }
    }

    private boolean canEvaluateRestProtection(ActiveRuntime runtime) {
        return runtime != null && !runtime.closed && runtime.position != null && runtime.state != null
            && runtime.positionFactsReady && !runtime.positionReconciling && !runtime.stateRefreshRequired
            && !runtime.hasPendingAction() && !runtime.exitCoordinating.get() && ensureEventLease(runtime);
    }

    private boolean isMarketPriceStale(ActiveRuntime runtime, Instant localNow, long maxAgeMillis) {
        Instant exchangeNow = localNow.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
        return isMarketPriceStale(runtime.marketHealthy, runtime.marketStreamReady, runtime.latestTradeEventAt, exchangeNow, maxAgeMillis);
    }

    static boolean isMarketPriceStale(boolean marketHealthy, boolean marketStreamReady, Instant latestTradeEventAt, Instant exchangeNow,
                                      long maxAgeMillis) {
        if (!marketHealthy || !marketStreamReady || latestTradeEventAt == null) {
            return true;
        }
        java.time.Duration age = java.time.Duration.between(latestTradeEventAt, exchangeNow);
        return age.isNegative() || age.toMillis() > Math.max(1, maxAgeMillis);
    }


    /**
     * 独立续期任务维护本地 epoch 缓存。续期期间继续使用尚未到期的旧证明；
     * 续期失败或结果不明确时不延长有效期，到期后行情决策自动 fail closed。
     */
    public void renewActiveRuntimeLeases() {
        runtimeExtensionCoordinator.renewActiveRuntimeLeases();
        for (ActiveRuntime runtime : activeRuntimes.values()) {
            if (runtime == null || runtime.closed || "PAPER".equalsIgnoreCase(runtime.credential.getRunMode())
                || !runtime.leaseRenewing.compareAndSet(false, true)) {
                continue;
            }
            try {
                leaseRenewalExecutor.execute(() -> {
                    try {
                        StrategyRuntimeLeaseService.LeaseSnapshot snapshot = null;
                        runtime.leaseOperationLock.lock();
                        try {
                            if (!runtime.closed) snapshot = leaseService.acquireOrRenewSnapshot(
                                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion());
                            synchronized (runtime) {
                                if (runtime.closed) invalidateLeaseSnapshot(runtime);
                                else if (snapshot != null) updateLeaseSnapshot(runtime, snapshot);
                            }
                        } finally {
                            runtime.leaseOperationLock.unlock();
                        }
                        if (snapshot == null && !runtime.closed) {
                            log.error("策略运行租约续期未能确认 epoch，缓存仅保持至原有效期 instanceId={} credentialId={} symbol={}",
                                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                        }
                    } catch (RuntimeException ex) {
                        log.error("策略运行租约续期异常，缓存仅保持至原有效期 instanceId={} credentialId={} symbol={}",
                            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), ex);
                    } finally {
                        runtime.leaseRenewing.set(false);
                    }
                });
            } catch (RuntimeException ex) {
                runtime.leaseRenewing.set(false);
                log.error("策略运行租约续期任务无法提交，缓存仅保持至原有效期 instanceId={}", runtime.instance.getId(), ex);
            }
        }
    }

    /** Invalidate cached position facts atomically with the in-flight reconciliation fence. */
    private void invalidatePositionFacts(ActiveRuntime runtime) {
        synchronized (runtime) {
            runtime.positionFactsInvalidationGeneration.incrementAndGet();
            runtime.positionFactsReady = false;
        }
    }

    /**
     * 将账户事实刷新请求合并排队，避免每条行情事件都发起 REST 查询。
     */
    private void requestReconciliation(ActiveRuntime runtime) {
        requestReconciliation(runtime, false);
    }

    /**
     * 成交私有流事件需要绕过普通对账节流，尽快核实累计成交量并建立/更新硬止损。
     */
    private void requestReconciliation(ActiveRuntime runtime, boolean immediate) {
        synchronized (runtime) {
            if (runtime.closed) {
                return;
            }
            if (immediate) {
                runtime.nextReconcileAt = 0L;
            } else if (System.currentTimeMillis() < runtime.nextReconcileAt) {
                return;
            }
            runtime.reconcileRequested.set(true);
            if (runtime.exitCoordinating.get() || !runtime.reconciling.compareAndSet(false, true)) {
                return;
            }
        }
        try {
            recoveryExecutor.execute(() -> {
                try {
                    do {
                        runtime.reconcileRequested.set(false);
                        reconcilePosition(runtime);
                    } while (!runtime.closed && runtime.reconcileRequested.get() && System.currentTimeMillis() >= runtime.nextReconcileAt);
                } finally {
                    runtime.reconciling.set(false);
                    if (!runtime.closed && runtime.reconcileRequested.get()) {
                        requestReconciliation(runtime);
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            // 提交任务失败时必须释放 in-flight 标志；否则该 Runtime 会永久表现为正在对账。
            // Executor 已关闭时不在这里递归重试，保留请求标志供存活期监督/事件恢复。
            runtime.reconciling.set(false);
            synchronized (runtime) {
                if (!runtime.closed) {
                    runtime.reconcileRequested.set(true);
                    runtime.nextReconcileAt = Math.max(runtime.nextReconcileAt, System.currentTimeMillis() + 5_000L);
                }
            }
            log.warn("策略对账任务未能提交，已释放对账占用标志 instanceId={} credentialId={} symbol={} executorShutdown={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), recoveryExecutor.isShutdown());
        }
    }

    /**
     * Schedule a real retry rather than only storing a throttle timestamp. Otherwise a failed
     * lease check or stale snapshot can leave entry facts unverified until an unrelated event
     * or the next full reconciliation interval.
     */
    private void scheduleReconciliationRetry(ActiveRuntime runtime) {
        long now = System.currentTimeMillis();
        long retryAt;
        synchronized (runtime) {
            if (runtime.closed || runtime.exitCoordinating.get()) {
                return;
            }
            if (runtime.nextReconcileAt <= now) {
                runtime.nextReconcileAt = now + 5_000L;
            }
            retryAt = runtime.nextReconcileAt;
        }
        // Add a small margin so the callback cannot run before requestReconciliation's throttle expires.
        long delayMillis = Math.max(1L, retryAt - now) + 25L;
        log.debug("策略持仓核验/恢复尚未解除开仓阻断，安排自动重试 instanceId={} credentialId={} symbol={} runMode={} reason={} retryAfterMillis={}",
            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
            runtime.positionReconciliationBlockReason, delayMillis);
        try {
            // 定时等待使用默认延迟调度器；到期后再由 requestReconciliation 提交到 recoveryExecutor。
            // 若直接把 recoveryExecutor 作为 delayedExecutor 的目标，目标执行器在延迟期间关闭时，
            // 拒绝发生在异步触发阶段，外层 try/catch 捕获不到。
            java.util.concurrent.CompletableFuture.delayedExecutor(delayMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
                .execute(() -> {
                    if (!runtime.closed) {
                        requestReconciliation(runtime);
                    }
                });
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            // 关闭阶段不再安排新任务；Runtime 仍保持事实未核实，不能因调度失败而放开开仓。
            log.debug("策略对账延迟重试未能提交，通常表示运行时正在关闭 instanceId={} symbol={} executorShutdown={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), recoveryExecutor.isShutdown());
        }
    }

    /**
     * 仅在持仓事实完成核验后同步策略状态；失败时保留暂停决策状态。
     */
    private void reconcilePosition(ActiveRuntime runtime) {
        boolean reconciliationCompleted = false;
        long reconcileStartedAt = System.nanoTime();
        long positionFactsInvalidationGeneration = runtime.positionFactsInvalidationGeneration.get();
        long pendingExecutionMs = 0L;
        long protectionCleanupMs = 0L;
        long leaseAcquireMs = 0L;
        long baselineQueryMs = 0L;
        long accountSnapshotMs = 0L;
        long stateQueryMs = 0L;
        long firstTakeProfitQueryMs = 0L;
        long finalLeaseCheckMs = 0L;
        long phaseStartedAt;
        synchronized (runtime) {
            if (runtime.closed || runtime.exitCoordinating.get()) {
                return;
            }
            runtime.positionReconciling = true;
            runtime.positionReconciliationBlockReason = "IN_PROGRESS";
        }
        try {
            phaseStartedAt = System.nanoTime();
            boolean pendingExecution = reconcilePendingExecution(runtime);
            pendingExecutionMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            if (pendingExecution) {
                synchronized (runtime) {
                    runtime.positionReconciliationBlockReason = "PENDING_EXECUTION";
                    if (!runtime.closed && runtime.position != null) {
                        ensureHardStop(runtime);
                    }
                    // UNKNOWN 长时间未决时逐步拉长只读核查间隔，降低 REST 限流压力；
                    // 最长 30 秒仍持续核查，期间继续保留开仓阻断和已有持仓保护。
                    if (!runtime.closed) {
                        int confirmations = runtime.state == null || runtime.state.getPendingNotFoundConfirmations() == null
                            ? 0 : runtime.state.getPendingNotFoundConfirmations();
                        runtime.nextReconcileAt = System.currentTimeMillis() + pendingExecutionRetryDelayMillis(confirmations);
                    }
                }
                return;
            }
            phaseStartedAt = System.nanoTime();
            boolean protectionCleanupPending = retryProtectionCleanupIfNeeded(runtime);
            protectionCleanupMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            if (protectionCleanupPending) {
                runtime.positionReconciliationBlockReason = "PROTECTION_CLEANUP_PENDING";
                return;
            }
            QuantStrategyPositionState expectedState;
            boolean expectedPending;
            List<Object> expectedPendingIdentity;
            QuantPosition expectedPosition;
            BigDecimal expectedQuantity;
            synchronized (runtime) {
                if (runtime.closed) {
                    return;
                }
                if (runtime.hasPendingAction()) {
                    runtime.positionReconciliationBlockReason = "PENDING_ACTION";
                    runtime.nextReconcileAt = System.currentTimeMillis() + 5_000L;
                    runtime.reconcileRequested.set(true);
                    return;
                }
                expectedState = runtime.state;
                expectedPending = runtime.hasPendingAction();
                expectedPendingIdentity = expectedState == null ? List.of() : pendingIdentity(expectedState);
                expectedPosition = runtime.position;
                expectedQuantity = expectedPosition == null ? null : expectedPosition.getQuantity();
            }
            phaseStartedAt = System.nanoTime();
            boolean leaseAcquired = leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion());
            leaseAcquireMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            if (!leaseAcquired) {
                runtime.positionReconciliationBlockReason = "STRATEGY_LEASE_NOT_HELD";
                runtime.nextReconcileAt = System.currentTimeMillis() + 5_000L;
                log.warn("策略持仓核验因租约未确认而延期 instanceId={} credentialId={} symbol={} retryAfterSeconds=5",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                return;
            }
            // 在REST前捕获数据库基线；慢查询或并发平仓后只能条件更新，不能覆盖新账本。
            phaseStartedAt = System.nanoTime();
            List<QuantPosition> baseline =
        positionMapper.selectList(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, runtime.credential.getId()).eq(QuantPosition::getSymbol,
            runtime.symbol.getSymbol())).stream().map(position -> {
                QuantPosition copy = new QuantPosition();
                BeanUtils.copyProperties(position, copy);
                return copy;
            }).toList();
            baselineQueryMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            phaseStartedAt = System.nanoTime();
            List<ExchangeGateway.PositionSnapshot> snapshots = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode()) ? null :
                reconciliationService.runtimePositionSnapshot(runtime.credential).stream()
                    .filter(snapshot -> snapshot != null && runtime.symbol.getSymbol().equalsIgnoreCase(snapshot.symbol())).toList();
            accountSnapshotMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            synchronized (runtime) {
                if (runtime.closed) {
                    return;
                }
                if (runtime.exitCoordinating.get() || runtime.state != expectedState || runtime.hasPendingAction() != expectedPending || !Objects.equals(expectedPendingIdentity, runtime.state == null ?
List.of() : pendingIdentity(runtime.state)) || runtime.position != expectedPosition || runtime.position != null && !Objects.equals(runtime.position.getQuantity(), expectedQuantity)) {
                    runtime.positionReconciliationBlockReason = "RUNTIME_STATE_CHANGED_DURING_SNAPSHOT";
                    runtime.reconcileRequested.set(true);
                    return;
                }
            }
            phaseStartedAt = System.nanoTime();
            QuantStrategyPositionState latestState = stateService.findByInstance(runtime.instance.getId());
            stateQueryMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            if (hasStateVersionChanged(expectedState, latestState)) {
                synchronized (runtime) {
                    if (!runtime.closed) {
                        if (runtime.state == expectedState) {
                            replaceRuntimeStatePreservingExtrema(runtime, latestState);
                        }
                        runtime.stateRefreshRequired = true;
                        runtime.positionReconciliationBlockReason = "STATE_CHANGED_DURING_RECONCILIATION";
                        // 持久化状态在本次核验期间发生变化；退避后重新读取，避免连续发起快照请求。
                        runtime.nextReconcileAt = System.currentTimeMillis() + 5_000L;
                        runtime.reconcileRequested.set(true);
                    }
                }
                return;
            }
            QuantPosition refreshed = loadReconciledPosition(runtime, baseline, snapshots);
            BigDecimal firstExecuted = null;
            if (refreshed != null && expectedState != null && expectedState.getPositionCycleKey() != null && !Boolean.TRUE.equals(expectedState.getFirstTakeProfitTriggered()) && !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                refreshed.setProtectionCycleKey(expectedState.getPositionCycleKey());
                phaseStartedAt = System.nanoTime();
                firstExecuted = protectionOrderService.firstTakeProfitExecutedQuantity(runtime.credential.getId(), refreshed);
                firstTakeProfitQueryMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            }
            if (firstExecuted != null && expectedState.getInitialPositionQty() != null && refreshed.getQuantity().compareTo(expectedState.getInitialPositionQty().subtract(firstExecuted).subtract(expectedState.getFirstTakeProfitLocalExecutedQty() == null ? BigDecimal.ZERO : expectedState.getFirstTakeProfitLocalExecutedQty()).max(BigDecimal.ZERO)) > 0) {
                throw new ProtectionOrderService.ProtectionExecutionPendingException();
            }
            boolean firstTpFilled =
             firstExecuted != null && expectedState.getFirstTakeProfitTargetQty() != null && firstExecuted.add(expectedState.getFirstTakeProfitLocalExecutedQty() == null ?
            BigDecimal.ZERO : expectedState.getFirstTakeProfitLocalExecutedQty()).compareTo(expectedState.getFirstTakeProfitTargetQty()) >= 0;
            phaseStartedAt = System.nanoTime();
            boolean leaseHeld = leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion());
            finalLeaseCheckMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            synchronized (runtime) {
                if (runtime.exitCoordinating.get() || runtime.state != expectedState || runtime.hasPendingAction() != expectedPending || !Objects.equals(expectedPendingIdentity, runtime.state == null ?
List.of() : pendingIdentity(runtime.state)) || runtime.position != expectedPosition || runtime.position != null && !Objects.equals(runtime.position.getQuantity(), expectedQuantity)) {
                    runtime.positionReconciliationBlockReason = "RUNTIME_STATE_CHANGED_DURING_SNAPSHOT";
                    runtime.reconcileRequested.set(true);
                    return;
                }
                if (runtime.closed) {
                    return;
                }
                if (!leaseHeld) {
                    runtime.positionReconciliationBlockReason = "STRATEGY_LEASE_LOST_AFTER_SNAPSHOT";
                    runtime.nextReconcileAt = System.currentTimeMillis() + 5_000L;
                    log.warn("策略持仓核验快照完成后租约未确认，保持开仓阻断 instanceId={} credentialId={} symbol={} retryAfterSeconds=5",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                    return;
                }
                QuantPosition previousPosition = runtime.position;
                runtime.position = refreshed;
                if (runtime.position != null) {
                    // 交易所确认当前仍有持仓时，不能继续沿用“空仓后的保护单清理”状态。
                    runtime.protectionCleanupPending = false;
                    if (previousPosition != null && previousPosition.getQuantity() != null && runtime.position.getQuantity() != null && runtime.position.getQuantity().compareTo(previousPosition.getQuantity()) < 0) {
                        BigDecimal closedQty = previousPosition.getQuantity().subtract(runtime.position.getQuantity());
                        recordPositionDecrease(runtime, previousPosition, closedQty, firstTpFilled ? "交易所首次止盈保护已确认减仓" : "交易所保护单或外部操作导致部分减仓，具体触发原因待确认");
                        BigDecimal closePrice = runtime.currentPrice() != null ? runtime.currentPrice() : runtime.position.getMarkPrice();
                        BigDecimal profitRate = leveragedReturnRate(runtime, previousPosition.getPositionSide(), closePrice, previousPosition.getEntryPrice());
                        BigDecimal profitAmount = calculateProfitAmount(previousPosition.getPositionSide(), closePrice, previousPosition.getEntryPrice(), closedQty);
                        notifyCloseSafely(runtime, previousPosition.getPositionSide(), closedQty, previousPosition.getEntryPrice(), closePrice, profitAmount, null,
                            "EXCHANGE_PARTIAL_CLOSE", "交易所保护单/外部操作导致部分减仓，经 REST 对账确认");
                    }
                    if (firstExecuted != null) {
                        PositionProtectionState.confirmExchangeFirstProfit(runtime.state, firstExecuted);
                    }
                    syncRuntimeStateWithPosition(runtime, firstTpFilled);
                } else if (runtime.state != null && !runtime.hasPendingAction() && (!"CLOSED".equals(runtime.state.getStatus())
                    || Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
                    // FIXED: 交易所已确认空仓。无论保护单清理成功与否，state 都必须归零，
                    // 否则残留的 status=OPEN/EXIT_PENDING + position_qty>0 会永远占用策略最大持仓数名额，
                    // 尤其在 LIVE 模式（真实挂过 STOP/TP 条件单，撤销可能失败）反复出现。
                    // 清理失败时改用 protectionCleanupPending 独立阻断开新仓，不再锁住 state。
                    // 先持久化本次确认空仓所在 K 线的封锁，再清理保护单或释放恢复状态。
                    // 全账户快照可能已把状态标记为待封锁，而运行时本地尚无旧持仓对象。
                    blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime);
                    boolean flatPositionConfirmed = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode())
                        || snapshots != null && snapshots.stream().allMatch(snapshot -> snapshot != null
                            && runtime.symbol.getSymbol().equalsIgnoreCase(snapshot.symbol())
                            && snapshot.quantity() != null && snapshot.quantity().signum() == 0);
                    if (!flatPositionConfirmed) {
                        runtime.protectionCleanupPending = true;
                        runtime.positionReconciliationBlockReason = "EXCHANGE_FLAT_SNAPSHOT_INCOMPLETE";
                        runtime.nextReconcileAt = System.currentTimeMillis() + 5_000L;
                        log.warn("交易所空仓快照不完整，保留策略恢复状态并等待重试 instanceId={} symbol={} state={}",
                            runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.state.getStatus());
                        return;
                    }
                    if (previousPosition != null) {
                        recordPositionDecrease(runtime, previousPosition, previousPosition.getQuantity(), "交易所保护单或外部操作导致持仓关闭，具体触发原因待确认");
                        BigDecimal closePrice = runtime.currentPrice() != null ? runtime.currentPrice() : previousPosition.getMarkPrice();
                        BigDecimal profitRate = leveragedReturnRate(runtime, previousPosition.getPositionSide(), closePrice, previousPosition.getEntryPrice());
                        BigDecimal profitAmount = calculateProfitAmount(previousPosition.getPositionSide(), closePrice, previousPosition.getEntryPrice(),
                         previousPosition.getQuantity());
                        notifyCloseSafely(runtime, previousPosition.getPositionSide(), previousPosition.getQuantity(), previousPosition.getEntryPrice(), closePrice,
                            profitAmount, null, "EXCHANGE_PROTECTION_OR_EXTERNAL", "交易所保护单/外部操作导致持仓关闭，经 REST 对账确认");
                    } else if (runtime.state.getPositionQty() != null && runtime.state.getPositionQty().signum() > 0
                        && runtime.state.getEntryPrice() != null && runtime.state.getDirection() != null) {
                        BigDecimal closePrice = runtime.currentPrice() != null ? runtime.currentPrice() : runtime.state.getEntryPrice();
                        BigDecimal qty = runtime.state.getPositionQty();
                        BigDecimal profitRate = leveragedReturnRate(runtime, runtime.state.getDirection(), closePrice, runtime.state.getEntryPrice());
                        BigDecimal profitAmount = calculateProfitAmount(runtime.state.getDirection(), closePrice, runtime.state.getEntryPrice(), qty);
                        notifyCloseSafely(runtime, runtime.state.getDirection(), qty, runtime.state.getEntryPrice(), closePrice, profitAmount, null,
                            "EXCHANGE_PROTECTION_OR_EXTERNAL", "策略恢复时经账户快照确认持仓已关闭");
                    }
                    boolean protectionCleaned = cancelStaleProtection(runtime);
                    // 账户快照已确认空仓；公共状态迁移按保护单清理结果保留或解除恢复阻断。
                    QuantStrategyPositionState closedState = runtime.state;
                    closedState.setPendingTargetQuantity(null);
                    closedState.setStatus("CLOSED");
                    closedState.setPositionQty(BigDecimal.ZERO);
                    stateService.updateClosedProtectionCleanup(closedState, protectionCleaned);
                    // 正常情况下可从持久层重载关闭状态；若并发删除/测试替身返回 null，保留已标记关闭的对象。
                    QuantStrategyPositionState reloadedClosedState = stateService.findByInstance(runtime.instance.getId());
                    runtime.state = reloadedClosedState != null ? reloadedClosedState : closedState;
                    runtime.protectionCleanupPending = !protectionCleaned;
                    if (!protectionCleaned) {
                        log.warn("交易所持仓快照已确认空仓，但保护单终态尚未确认；已将策略持仓归零并继续阻断开仓 instanceId={} positionId={} symbol={}",
                            runtime.instance.getId(), runtime.state.getPositionId(), runtime.symbol.getSymbol());
                    } else {
                        // 已确认空仓且本持仓保护已确认清理，旧持仓期间的保护降级不应永久阻断新周期。
                        runtime.protectionDegraded = false;
                    }
                }
                if (runtime.position != null && runtime.state == null) {
                    runtime.state = recoverState(runtime);
                }
                if (runtime.position != null && runtime.state != null) {
                    ensureHardStop(runtime);
                    BigDecimal current = runtime.currentPrice() != null ? runtime.currentPrice() : runtime.position.getMarkPrice();
                    if (current != null && current.signum() > 0) {
                        syncPluginProtections(runtime, buildContext(runtime, current, new ExchangeGateway.MarketEvent("RECONCILE", runtime.symbol.getSymbol(),
 runtime.strategySymbol.getIntervalCode(), current, null, Instant.now())));
                    }
                }
            }
            boolean recoveryStillRequired = runtime.state != null
                && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired())
                    || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery())
                    || "PROTECTION_CLEANUP".equals(runtime.state.getStatus())
                    || runtime.protectionCleanupPending);
            runtime.nextReconcileAt = recoveryStillRequired ? System.currentTimeMillis() + 5_000L : 0L;
            if (runtime.instance.getLastError() != null && runtime.instance.getLastError().startsWith("Binance REST 请求排队")) {
                runtime.instance.setLastError("");
                instanceMapper.updateById(runtime.instance);
            }
            runtime.positionReconciliationBlockReason = recoveryStillRequired ? "RECOVERY_OR_PROTECTION_STILL_REQUIRED" : "COMPLETE";
            reconciliationCompleted = true;
        } catch (TradingReconciliationService.SnapshotSupersededException ex) {
            runtime.positionReconciliationBlockReason = "SNAPSHOT_SUPERSEDED";
            runtime.nextReconcileAt = System.currentTimeMillis() + 5_000L;
            log.debug("较早发起的交易对持仓快照已被新快照取代，等待后续对账 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
        } catch (ProtectionOrderService.ProtectionExecutionPendingException ex) {
            // Binance 已报告保护单正在触发或成交尚未完成；这是等待成交/持仓事实收敛的暂态，不记作运行错误。
            runtime.positionReconciliationBlockReason = "PROTECTION_EXECUTION_PENDING";
            runtime.nextReconcileAt = System.currentTimeMillis() + 5_000L;
            log.debug("保护单执行事实尚未收敛，保持决策阻断并等待重核 instanceId={} symbol={} runMode={} retryAfterSeconds=5", runtime.instance.getId(),
                runtime.symbol.getSymbol(), runtime.credential.getRunMode());
        } catch (RuntimeException ex) {
            runtime.positionReconciliationBlockReason = "RECONCILIATION_ERROR:" + ex.getClass().getSimpleName();
            boolean stateConflict = containsMessage(ex, "策略持仓状态乐观锁冲突");
            log.warn("策略持仓事实核实失败 instanceId={} credentialId={} symbol={} runMode={} elapsedMs={} error={}", runtime.instance.getId(), runtime.credential.getId(),
                runtime.symbol.getSymbol(), runtime.credential.getRunMode(), java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reconcileStartedAt), ex.getMessage());
            if (stateConflict) {
                QuantStrategyPositionState latestState = stateService.findByInstance(runtime.instance.getId());
                synchronized (runtime) {
                    if (!runtime.closed) {
                        if (latestState != null) {
                            replaceRuntimeStatePreservingExtrema(runtime, latestState);
                        } else if (runtime.state != null) {
                            // 状态行缺失时不能把本地旧状态当作空仓事实；留存阻断并等待人工/后续恢复。
                            runtime.state.setRecoveryRequired(true);
                            runtime.state.setUnsafeRecovery(true);
                        }
                        // 先刷新持久化状态，再退避重试，避免乐观锁冲突时在同一工作线程内热循环。
                        runtime.nextReconcileAt = System.currentTimeMillis() + 5_000L;
                        runtime.reconcileRequested.set(true);
                    }
                }
            }
            if (!stateConflict) {
                long exchangeRetryDelay = exchangeRetryAfterMillis(ex);
                runtime.nextReconcileAt = System.currentTimeMillis() + Math.max(5_000L, exchangeRetryDelay);
            }
            recordError(runtime.instance, ex);
        } finally {
            synchronized (runtime) {
                boolean positionFactsStillCurrent = positionFactsInvalidationGeneration == runtime.positionFactsInvalidationGeneration.get();
                if (reconciliationCompleted && !positionFactsStillCurrent) {
                    reconciliationCompleted = false;
                    runtime.positionReconciliationBlockReason = "POSITION_FACTS_INVALIDATED_DURING_RECONCILIATION";
                }
                runtime.positionReconciling = false;
                if (reconciliationCompleted) {
                    runtime.stateRefreshRequired = false;
                    runtime.positionFactsReady = true;
                    runtime.positionFactsVerifiedAt = System.currentTimeMillis();
                    String entryReadiness;
                    if (runtime.position != null) {
                        entryReadiness = "持仓仍存在，继续持仓管理";
                    } else if (!"RUNNING".equals(runtime.instance.getStatus())) {
                        entryReadiness = "实例未运行，禁止开仓";
                    } else if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired())
                        || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()) || !"CLOSED".equals(runtime.state.getStatus()))
                        || runtime.protectionCleanupPending || runtime.protectionDegraded) {
                        entryReadiness = "恢复或保护阻断仍在，禁止开仓";
                    } else {
                        entryReadiness = "恢复阻断已解除，等待新鲜行情进入开仓评估（不代表信号通过或已下单）";
                    }
                    log.debug("持仓核实完成 instanceId={} credentialId={} symbol={} runMode={} position={} elapsedMs={} entryReadiness={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
                        runtime.position == null ? "FLAT" : runtime.position.getQuantity(), java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reconcileStartedAt), entryReadiness);
                }
            }
            long totalElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reconcileStartedAt);
            if (totalElapsedMs >= 1_000L) {
                log.warn("策略持仓核实阶段耗时偏高 instanceId={} credentialId={} symbol={} runMode={} totalMs={} pendingExecutionMs={} protectionCleanupMs={} leaseAcquireMs={} baselineQueryMs={} accountSnapshotMs={} stateQueryMs={} firstTakeProfitQueryMs={} finalLeaseCheckMs={} completed={} blockReason={} positionFactsReady={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(), totalElapsedMs,
                    pendingExecutionMs, protectionCleanupMs, leaseAcquireMs, baselineQueryMs, accountSnapshotMs, stateQueryMs,
                    firstTakeProfitQueryMs, finalLeaseCheckMs, reconciliationCompleted, runtime.positionReconciliationBlockReason, runtime.positionFactsReady);
            }
            if (reconciliationCompleted) {
                schedulePositionFactsRefresh(runtime, runtime.positionFactsVerifiedAt);
                warmEntryProtectionCleanupIfReady(runtime);
            }
            if (!reconciliationCompleted || "RECOVERY_OR_PROTECTION_STILL_REQUIRED".equals(runtime.positionReconciliationBlockReason)) {
                scheduleReconciliationRetry(runtime);
            }
        }
    }

    /**
     * 在快照有效期结束前主动核验，避免策略先进入过期阻断再等待 REST 刷新。
     * 同一 Runtime 的旧定时任务通过 verifiedAt 比较自动失效。
     */
    private void schedulePositionFactsRefresh(ActiveRuntime runtime, long verifiedAt) {
        long maxAgeMillis = Math.max(1, properties.getReconcile().getIntervalSeconds()) * 1_000L + 15_000L;
        long refreshAfterMillis = Math.max(1_000L, maxAgeMillis - Math.min(10_000L, maxAgeMillis / 4));
        java.util.concurrent.CompletableFuture.delayedExecutor(refreshAfterMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
            .execute(() -> {
                if (!runtime.closed && runtime.positionFactsReady && runtime.positionFactsVerifiedAt == verifiedAt) {
                    log.debug("策略账户持仓事实即将过期，提前触发核验 instanceId={} credentialId={} symbol={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                    requestReconciliation(runtime);
                }
            });
    }

    /**
     * 确保指定策略实例拥有有效运行上下文和租约。
     * FIXED: 策略/凭证/交易对被停用但存在未平仓持仓时，进入保护模式而不是完全停止。
     */
    private boolean ensureRuntime(QuantStrategyInstance instance) {
        Long strategySymbolId = instance.getStrategySymbolId();
        if (strategySymbolId == null) return ensureRuntimeLocked(instance);
        Object symbolLock = strategySymbolLocks.computeIfAbsent(strategySymbolId, ignored -> new Object());
        synchronized (symbolLock) {
            return ensureRuntimeLocked(instance);
        }
    }

    private void scheduleFillProjectionBootstrap(QuantStrategyInstance instance, QuantCredential credential,
                                                 QuantSymbol symbol, boolean projectionReady) {
        if (projectionReady || fillAudit == null || fillReplay == null
            || "PAPER".equalsIgnoreCase(credential.getRunMode())
            || !fillProjectionBootstraps.add(instance.getId())) {
            return;
        }
        try {
            if (!fillAudit.isPositionProjectionBootstrapPending(instance)) {
                fillProjectionBootstraps.remove(instance.getId());
                return;
            }
            ExchangeGateway.Credential exchangeCredential = new ExchangeGateway.Credential(
                credential.getApiKey(), credential.getSecretKey(), credential.getSignatureType(), credential.getRunMode());
            recoveryExecutor.submit(() -> {
                try {
                    var result = fillReplay.bootstrapInstance(credential.getId(), instance.getId(), exchangeCredential);
                    if (result.quarantined() > 0) {
                        log.warn("策略实例成交历史存在未归属成交，投影保持阻断 instanceId={} credentialId={} symbol={} quarantined={}",
                            instance.getId(), credential.getId(), symbol.getSymbol(), result.quarantined());
                    } else {
                        log.info("策略实例成交历史 Bootstrap 完成 instanceId={} credentialId={} symbol={} projected={}",
                            instance.getId(), credential.getId(), symbol.getSymbol(), result.projected());
                    }
                } catch (RuntimeException ex) {
                    log.error("策略实例成交历史 Bootstrap 未完成，暂停新开仓 instanceId={} credentialId={} symbol={}",
                        instance.getId(), credential.getId(), symbol.getSymbol(), ex);
                } finally {
                    fillProjectionBootstraps.remove(instance.getId());
                }
            });
        } catch (RuntimeException ex) {
            fillProjectionBootstraps.remove(instance.getId());
            log.error("无法调度策略实例成交历史 Bootstrap instanceId={} credentialId={} symbol={}",
                instance.getId(), credential.getId(), symbol.getSymbol(), ex);
        }
    }

    private boolean ensureRuntimeLocked(QuantStrategyInstance instance) {
        boolean fillProjectionReady = true;
        if (fillAudit != null) {
            try {
                fillProjectionReady = fillAudit.isPositionProjectionStatusReady(instance);
            } catch (RuntimeException ex) {
                fillProjectionReady = false;
                long now = System.currentTimeMillis();
                Long nextLogAt = nextFillProjectionDiagnosticLogAt.get(instance.getId());
                if (nextLogAt == null || now >= nextLogAt) {
                    nextFillProjectionDiagnosticLogAt.put(instance.getId(), now + 60_000L);
                    log.error("策略持仓投影结构或状态不可核实，暂停新开仓 instanceId={}", instance.getId(), ex);
                }
            }
        }
        QuantStrategy strategy = strategyMapper.selectById(instance.getStrategyId());
        QuantStrategySymbol strategySymbol = strategySymbolMapper.selectById(instance.getStrategySymbolId());
        QuantCredential credential = credentialMapper.selectById(instance.getCredentialId());
        if (strategy == null || strategySymbol == null || credential == null) {
            stopInactiveRuntime(instance.getId());
            return false;
        }
        QuantSymbol symbol = symbolMapper.selectById(strategySymbol.getSymbolId());
        if (symbol == null) {
            stopInactiveRuntime(instance.getId());
            return false;
        }

        // 必须精确解析策略定义固定的插件版本；缺少历史实现时由监督循环记录该实例错误，不回退到新版本。
        StrategyPlugin plugin = pluginRegistry.require(strategy.getPluginCode(), strategy.getPluginVersion());
        if (runtimeExtensionCoordinator.isRuntimeExtension(plugin)) {
            // 扩展 Runtime 不进入普通 ActiveRuntime，但仍统一执行所属插件声明的参数 Schema 校验。
            Map<String, Object> extensionParams = mergedParams(strategy, strategySymbol);
            runtimeExtensionCoordinator.validateRuntimeExtension(plugin, extensionParams);
            ActiveRuntime previous = activeRuntimes.remove(instance.getId());
            if (previous != null) {
                closeRuntime(previous);
            }
            if (!runtimeExtensionCoordinator.stopOtherExtensions(instance.getId(), plugin)) {
                throw new org.dromara.common.core.exception.ServiceException(
                    "切换策略运行时失败：旧策略扩展未能确认停止，拒绝启动新运行时 instanceId=" + instance.getId());
            }
            return runtimeExtensionCoordinator.ensureRuntime(plugin, instance, strategy, extensionParams);
        }
        if (!runtimeExtensionCoordinator.stopInstance(instance.getId())) {
            throw new org.dromara.common.core.exception.ServiceException(
                "切换策略运行时失败：策略扩展未能确认停止，拒绝启动普通运行时 instanceId=" + instance.getId());
        }
        QuantStrategyPositionState existingState = stateService.findByInstance(instance.getId());
        boolean hasOpenPosition =
                            existingState != null && !"CLOSED".equals(existingState.getStatus()) && ((existingState.getPositionQty() != null && existingState.getPositionQty().signum() > 0) || existingState.getPendingAction() != null || "PROTECTION_CLEANUP".equals(existingState.getStatus()));

        boolean tradingAllowed =
         "RUNNING".equals(instance.getStatus()) && "1".equals(strategy.getStatus()) && "0".equals(strategySymbol.getStatus()) && !Boolean.FALSE.equals(strategySymbol.getRuntimeEnabled()) && "0".equals(credential.getStatus()) && "0".equals(symbol.getStatus()) && (!"PAPER".equalsIgnoreCase(credential.getRunMode()) || properties.getPaper().isEnabled());

        if (!hasOpenPosition && !tradingAllowed) {
            stopInactiveRuntime(instance.getId());
            return false;
        }
        boolean protectionOnly = !tradingAllowed && hasOpenPosition;

        // The account-level private-stream lease is established independently by the LIVE
        // supervisor. A strategy on a non-owner node must not start or hold a position lease.
        // During startup the owner may not exist yet; retry at the next supervision tick.
        if ("LIVE".equalsIgnoreCase(credential.getRunMode()) && !userDataStreamHub.hasLiveStreamOwnership(credential.getId())) {
            long now = System.currentTimeMillis();
            Long nextLogAt = nextLiveStreamOwnershipLogAt.get(instance.getId());
            if (nextLogAt == null || now >= nextLogAt) {
                nextLiveStreamOwnershipLogAt.put(instance.getId(), now + 60_000L);
                log.warn("LIVE策略尚未建立本节点私有数据流租约，暂不启动行情订阅 instanceId={} credentialId={} symbol={}：请检查LivePositionStreamTriggers租约与私有WS连接", instance.getId(), credential.getId(),
                 symbol.getSymbol());
            }
            return false;
        }
        nextLiveStreamOwnershipLogAt.remove(instance.getId());

        ActiveRuntime existingRuntime = activeRuntimes.get(instance.getId());
        boolean runtimeAlreadyActive = existingRuntime != null
            && existingRuntime.matches(strategy.getPluginCode(), symbol.getSymbol(), strategySymbol.getIntervalCode(), credential.getId())
            && Objects.equals(existingRuntime.plugin.descriptor().version(), strategy.getPluginVersion());
        // Check only before creating a runtime. Existing runtimes must remain alive to recover pending exchange actions.
        if (!runtimeAlreadyActive && !"PAPER".equalsIgnoreCase(credential.getRunMode())
            && !protectionOrderService.recoverDispatchBeforeStrategyStart(credential.getId(), symbol.getSymbol())) {
            return false;
        }

        StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot = leaseService.acquireOrRenewSnapshot(
            instance.getId(), credential.getId(), symbol.getSymbol(), credential.getCredentialRuntimeVersion());
        if (leaseSnapshot == null) {
            long now = System.currentTimeMillis();
            Long nextLogAt = nextTradeLeaseDiagnosticLogAt.get(instance.getId());
            if (nextLogAt == null || now >= nextLogAt) {
                nextTradeLeaseDiagnosticLogAt.put(instance.getId(), now + 60_000L);
                var activeLeaseOwner = leaseService.inspectActiveLeaseOwner(credential.getId(), symbol.getSymbol(), instance.getId());
                String blockerReasons = leaseService.inspectTradeLeaseAcquireBlockers(instance.getId(), credential.getId(),
                    symbol.getSymbol(), credential.getCredentialRuntimeVersion());
                log.warn("策略运行时未取得账户交易租约，按安全门禁保持阻断 instanceId={} credentialId={} symbol={} activeTradeLeaseOwner={} blockerReasons={} nextDiagnosticAfterSeconds=60",
                    instance.getId(), credential.getId(), symbol.getSymbol(), activeLeaseOwner, blockerReasons);
            }
            stopInactiveRuntime(instance.getId());
            return false;
        }
        nextTradeLeaseDiagnosticLogAt.remove(instance.getId());
        scheduleFillProjectionBootstrap(instance, credential, symbol, fillProjectionReady);

        ActiveRuntime current = activeRuntimes.get(instance.getId());
        if (current != null && current.matches(strategy.getPluginCode(), symbol.getSymbol(), strategySymbol.getIntervalCode(), credential.getId())
            && Objects.equals(current.plugin.descriptor().version(), strategy.getPluginVersion())) {
            synchronized (current) {
                Map<String, Object> refreshed = mergedParams(strategy, strategySymbol);
                org.dromara.quant.strategy.StrategyParameterValidator.validate(current.plugin, refreshed);
                validateProtectionRatios(strategy, strategySymbol);
                current.instance = instance;
                current.fillProjectionReady = fillProjectionReady;
                current.strategy = strategy;
                current.strategySymbol = strategySymbol;
                current.runtimeEnabled = !Boolean.FALSE.equals(strategySymbol.getRuntimeEnabled());
                current.credential = credential;
                current.params = refreshed;
                current.protectionOnly = protectionOnly;
                    updateLeaseSnapshot(current, leaseSnapshot);
            }
            configureEntryMaMarket(current);
            prepareTrading(current);
            resumeRecoveryIfNeeded(current);
            return true;
        }
        if (current != null) {
            closeRuntime(current);
            activeRuntimes.remove(instance.getId(), current);
            leaseSnapshot = leaseService.acquireOrRenewSnapshot(instance.getId(), credential.getId(), symbol.getSymbol(), credential.getCredentialRuntimeVersion());
            if (leaseSnapshot == null) return false;
        }

        Map<String, Object> params = mergedParams(strategy, strategySymbol);
        org.dromara.quant.strategy.StrategyParameterValidator.validate(plugin, params);
        validateProtectionRatios(strategy, strategySymbol);
        ActiveRuntime runtime = new ActiveRuntime(instance, strategy, strategySymbol, credential, symbol, plugin, params);
        runtime.fillProjectionReady = fillProjectionReady;
        runtime.protectionOnly = protectionOnly;
        updateLeaseSnapshot(runtime, leaseSnapshot);
        runtime.protectionRule = "PAPER".equalsIgnoreCase(credential.getRunMode()) ? null :
            tradingRuleCache.get(credential.getRunMode(), executionService.toCredential(credential), symbol.getSymbol());
        if (!"PAPER".equalsIgnoreCase(credential.getRunMode()) && runtime.protectionRule == null) {
            throw new IllegalStateException("交易规则未就绪，拒绝启动策略");
        }
        runtime.state = stateService.findByInstance(instance.getId());
        List<ExchangeGateway.PositionSnapshot> startupPositionSnapshot = "PAPER".equalsIgnoreCase(credential.getRunMode()) ? null :
            reconciliationService.runtimePositionSnapshot(credential).stream()
                .filter(snapshot -> snapshot != null && symbol.getSymbol().equalsIgnoreCase(snapshot.symbol())).toList();
        runtime.position = loadPosition(credential, symbol.getSymbol(), executionService.toCredential(credential), startupPositionSnapshot);
        runtime.positionFactsReady = true;
        runtime.positionFactsVerifiedAt = System.currentTimeMillis();
        schedulePositionFactsRefresh(runtime, runtime.positionFactsVerifiedAt);
        if (runtime.position == null && runtime.state != null && !runtime.hasPendingAction()
            && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery())
                || "PROTECTION_CLEANUP".equals(runtime.state.getStatus()))) {
            // protectionCleanupPending 是内存字段；从持久化状态重建，防止重启后丢失保护单清理重试。
            runtime.protectionCleanupPending = true;
        }
        if (runtime.position != null && runtime.state == null) {
            runtime.state = recoverState(runtime);
        }
        if (runtime.position != null && !hasFrozenProtectionFacts(runtime)) {
            runtime.state.setRecoveryRequired(true);
            runtime.state.setUnsafeRecovery(true);
            stateService.save(runtime.state);
            runtime.instance.setLastError("既有持仓冻结参数/首次止盈事实不完整，保留现有委托，需人工核查");
            instanceMapper.updateById(runtime.instance);
            log.error("既有持仓保护事实不完整，保留现有委托，需人工核查 instanceId={}", instance.getId());
        }
        AutoCloseable marketSubscription = null;
        AutoCloseable userSubscription = null;
        boolean telemetryRegistered = false;
        try {
            synchronized (runtime) {
                activeRuntimes.put(instance.getId(), runtime);
            }
            if (runtime.plugin.supportsMarketTelemetry()) {
                slopeTelemetryHub.registerRuntime(runtime.strategy.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                    runtime.strategySymbol.getIntervalCode(), runtime.instance.getId());
                telemetryRegistered = true;
                synchronized (runtime) {
                    if (!runtime.closed) {
                        runtime.telemetryRegistered = true;
                        telemetryRegistered = false;
                    }
                }
                if (telemetryRegistered) {
                    slopeTelemetryHub.unregisterRuntime(runtime.strategy.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                        runtime.strategySymbol.getIntervalCode(), runtime.instance.getId());
                    throw new IllegalStateException("策略 Runtime 已关闭，取消遥测注册");
                }
            }
            if (runtime.position != null) {
                ensureHardStop(runtime);
            }
            marketSubscription = marketStreamHub.subscribe(credential.getRunMode(), symbol.getSymbol(), strategySymbol.getIntervalCode(),
                event -> onMarketEvent(runtime, event), ready -> {
                    runtime.marketStreamReady = ready;
                    if (!ready && "CONNECTED".equals(runtime.marketStreamStatus)) {
                        runtime.marketStreamStatus = "CONNECTING";
                    }
                });
            synchronized (runtime) {
                if (!runtime.closed) {
                    runtime.subscription = marketSubscription;
                    marketSubscription = null;
                }
            }
            if (marketSubscription != null) {
                marketSubscription.close();
                marketSubscription = null;
                throw new IllegalStateException("策略 Runtime 已关闭，取消主行情订阅");
            }
            configureEntryMaMarket(runtime);
            if (!"PAPER".equalsIgnoreCase(credential.getRunMode())) {
                userSubscription = userDataStreamHub.subscribe(credential, event -> {
                    if (event != null && affectsRuntimePositionFacts(runtime, event)) {
                        synchronized (runtime) {
                            invalidatePositionFacts(runtime);
                            invalidateEntryProtectionCleanup(runtime);
                        }
                        reconciliationService.invalidateRuntimePositionSnapshot(credential.getId());
                        requestReconciliation(runtime, "ORDER_TRADE_UPDATE".equalsIgnoreCase(event.eventType()));
                    }
                });
                synchronized (runtime) {
                    if (!runtime.closed) {
                        runtime.userSubscription = userSubscription;
                        userSubscription = null;
                    }
                }
                if (userSubscription != null) {
                    userSubscription.close();
                    userSubscription = null;
                    throw new IllegalStateException("策略 Runtime 已关闭，取消用户数据订阅");
                }
            }
            // 与关闭流程共用派单栅栏，确保交易准备不会越过 Runtime 租约释放。
            runtime.entryDispatchLock.lock();
            try {
                if (!runtime.closed) {
                    prepareTrading(runtime);
                }
            } finally {
                runtime.entryDispatchLock.unlock();
            }
        } catch (Exception ex) {
            // 初始化尚未安装到 Runtime 字段的订阅由当前线程负责释放；已安装的资源由 closeRuntime 统一回收。
            if (marketSubscription != null) {
                try {
                    marketSubscription.close();
                } catch (Exception cleanupError) {
                    ex.addSuppressed(cleanupError);
                }
            }
            if (userSubscription != null) {
                try {
                    userSubscription.close();
                } catch (Exception cleanupError) {
                    ex.addSuppressed(cleanupError);
                }
            }
            if (telemetryRegistered) {
                try {
                    slopeTelemetryHub.unregisterRuntime(runtime.strategy.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                        runtime.strategySymbol.getIntervalCode(), runtime.instance.getId());
                } catch (RuntimeException cleanupError) {
                    ex.addSuppressed(cleanupError);
                }
            }
            activeRuntimes.remove(instance.getId(), runtime);
            try {
                closeRuntime(runtime);
            } catch (RuntimeException cleanupError) {
                ex.addSuppressed(cleanupError);
            }
            if (ex instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException("策略 Runtime 初始化失败", ex);
        }
        resumeRecoveryIfNeeded(runtime);
        warmEntryProtectionCleanupIfReady(runtime);
        log.info("策略运行时已启动 instanceId={} strategy={} plugin={} symbol={} interval={} mode={} protectionOnly={}", instance.getId(), strategy.getStrategyName(),
                strategy.getPluginCode(), symbol.getSymbol(), strategySymbol.getIntervalCode(), credential.getRunMode(), protectionOnly);
        return true;
    }

    /**
     * 对持久化的恢复阻断立即触发账户事实对账，不能只等待后续行情事件。
     * 空仓时恢复内存中的保护单清理重试标志；真正解除阻断仍须通过交易所核实。
     */
    private void resumeRecoveryIfNeeded(ActiveRuntime runtime) {
        boolean recoveryNeeded;
        synchronized (runtime) {
            if (runtime.closed || runtime.state == null) {
                return;
            }
            recoveryNeeded = runtime.hasPendingAction()
                || Boolean.TRUE.equals(runtime.state.getRecoveryRequired())
                || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery())
                || "PROTECTION_CLEANUP".equals(runtime.state.getStatus());
            if (recoveryNeeded && runtime.position == null && !runtime.hasPendingAction()) {
                runtime.protectionCleanupPending = true;
            }
        }
        if (recoveryNeeded) {
            requestReconciliation(runtime);
        }
    }

    /**
     * 在首次决策前确认账户模式、杠杆和交易对规则均已准备完成。
     */
    private void prepareTrading(ActiveRuntime runtime) {
        // FIXED: 保护模式不准备新交易设置。
        if (runtime.protectionOnly) {
            return;
        }
        if (!"PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
            int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
            executionService.prepareOpenForRuntime(runtime.credential.getId(), runtime.symbol.getSymbol(), leverage, effectiveMarginMode(runtime));
        }
    }

    /**
     * 停止禁用、失效或失去租约的策略 Runtime。
     */
    private void stopInactiveRuntime(Long instanceId) {
        ActiveRuntime runtime = activeRuntimes.remove(instanceId);
        if (runtime != null) {
            closeRuntime(runtime);
        }
        runtimeExtensionCoordinator.stopInstance(instanceId);
    }

    /**
     * 处理实时事件前确认当前节点仍持有有效租约。
     */
    private static void updateLeaseSnapshot(ActiveRuntime runtime, StrategyRuntimeLeaseService.LeaseSnapshot snapshot) {
        runtime.leaseSnapshot = snapshot;
    }

    private static void invalidateLeaseSnapshot(ActiveRuntime runtime) {
        runtime.leaseSnapshot = null;
    }

    private static boolean isLeaseSnapshotValid(StrategyRuntimeLeaseService.LeaseSnapshot snapshot) {
        return snapshot != null && snapshot.epoch() > 0L && System.nanoTime() - snapshot.validUntilNanos() < 0L;
    }

    private static boolean hasValidLeaseSnapshot(ActiveRuntime runtime) {
        return isLeaseSnapshotValid(runtime.leaseSnapshot);
    }

    private boolean ensureEventLease(ActiveRuntime runtime) {
        // 行情回调只读取本地验证过的租约快照；最终派单仍实时核验数据库所有权。
        return "PAPER".equalsIgnoreCase(runtime.credential.getRunMode()) || hasValidLeaseSnapshot(runtime);
    }

    /**
     * 将行情流状态事件映射为仅用于斜率面板的阻断原因；不改变行情健康状态。
     */
    static boolean shouldInvalidateSlopeForExpiredEvent(String eventType) {
        return "TRADE".equalsIgnoreCase(eventType) || "KLINE".equalsIgnoreCase(eventType);
    }

    static String slopeBlockReasonForStreamStatus(String eventType) {
        return switch (eventType == null ? "" : eventType.toUpperCase(Locale.ROOT)) {
            case "CONNECTING" -> "STREAM_CONNECTING_OR_RECOVERING";
            case "DISCONNECTED" -> "STREAM_DISCONNECTED";
            case "ERROR" -> "STREAM_TERMINAL_ERROR";
            case "CONNECTED" -> "WAITING_FOR_LIVE_MARKET_EVENT";
            default -> "STREAM_READINESS_NOT_CONFIRMED";
        };
    }

    /**
     * A fresh live trade/kline proves data is flowing only after the shared stream has
     * completed its own recovery handshake. Replay and status events cannot reopen the gate.
     */
    static boolean shouldRestoreMarketHealth(boolean marketStreamReady, boolean replay, String eventType) {
        return marketStreamReady && !replay && eventType != null
            && ("TRADE".equalsIgnoreCase(eventType) || "KLINE".equalsIgnoreCase(eventType));
    }

    /**
     * 为斜率面板持续采集 1 分钟均线行情；开仓是否使用均线过滤仍由 entryMaDirectionFilterEnabled 单独控制。
     */
    private void configureEntryMaMarket(ActiveRuntime runtime) {
        boolean required;
        AutoCloseable staleSubscription = null;
        synchronized (runtime) {
            required = runtime.plugin.requiredAdditionalMarketIntervals(runtime.params).contains("1m");
            runtime.entryMaEnabled = required;
            if (!required) {
                staleSubscription = runtime.entryMaSubscription;
                runtime.entryMaSubscription = null;
                runtime.entryMa.clear();
            } else if (runtime.entryMaSubscription != null) {
                return;
            }
        }
        if (staleSubscription != null) {
            try {
                staleSubscription.close();
            } catch (Exception ignored) {
            }
        }
        if (!required) {
            return;
        }

        AutoCloseable subscription = marketStreamHub.subscribe(runtime.credential.getRunMode(), runtime.symbol.getSymbol(), "1m",
            event -> onEntryMaMarketEvent(runtime, event), ready -> {
                // Hub 仅在历史恢复完成且当前K线与MARK通过新鲜度校验后才报告健康；
                // 该握手也可补足订阅队列中被旧连接代次丢弃的KLINE_READY通知。
                if (ready) {
                    runtime.entryMa.setHistoryReady(true);
                }
            }, event -> event != null && ("KLINE".equalsIgnoreCase(event.type()) || "MARK".equalsIgnoreCase(event.type())
                || "KLINE_READY".equals(event.type()) || "CONNECTED".equals(event.type())
                || "CONNECTING".equals(event.type()) || "DISCONNECTED".equals(event.type())
                || "ERROR".equals(event.type())));
        synchronized (runtime) {
            if (!runtime.closed && runtime.entryMaEnabled && runtime.entryMaSubscription == null) {
                runtime.entryMaSubscription = subscription;
                return;
            }
        }
        try {
            subscription.close();
        } catch (Exception ignored) {
        }
    }

    /** 只更新 1 分钟均线行情，不驱动策略开平仓。 */
    private void onEntryMaMarketEvent(ActiveRuntime runtime, ExchangeGateway.MarketEvent event) {
        if (runtime == null || event == null || runtime.closed || !runtime.entryMaEnabled) return;
        if (marketEventFreshnessFailure(runtime, event) != null) {
            return;
        }
        if ("CONNECTING".equals(event.type()) || "DISCONNECTED".equals(event.type()) || "ERROR".equals(event.type())) {
            EntryMaSnapshot previous = runtime.entryMa.snapshot();
            runtime.entryMa.markUnready();
            EntryMaSnapshot current = runtime.entryMa.snapshot();
            if (previous.ready()) {
                log.warn("策略1分钟MA K线恢复状态关闭行情门禁 instanceId={} mode={} symbol={} eventType={} eventReplay={} closedKlines={}/7",
                    runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), event.type(), event.replay(),
                    previous.closedKlines());
            }
            logEntryMaMarketEventDiagnostic(runtime, event, current);
            publishSlopeTelemetryForMaUpdate(runtime);
            // 保留已收盘K线缓存，恢复期间继续从当前游标补偿。
            return;
        }
        if ("KLINE_READY".equals(event.type())) {
            EntryMaSnapshot previous = runtime.entryMa.snapshot();
            String previousBlockReason = entryMaMarketBlockReason(runtime, previous);
            runtime.entryMa.setHistoryReady(true);
            EntryMaSnapshot current = runtime.entryMa.snapshot();
            log.info("策略1分钟MA K线历史恢复完成 instanceId={} mode={} symbol={} closedKlines={}/7 ma5={} ma7={} liveMarketEventSeen={}",
                runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), current.closedKlines(),
                current.ma5(), current.ma7(), current.eventTime() != null && current.receivedAt() != null);
            logEntryMaMarketEventDiagnostic(runtime, event, current);
            publishSlopeTelemetryForMaUpdate(runtime);
            if (previousBlockReason != null && entryMaMarketBlockReason(runtime, current) == null) {
                scheduleEntryMaRecoveryEvaluation(runtime);
            }
            return;
        }
        if (event.kline() != null || "MARK".equalsIgnoreCase(event.type()) || "CONNECTED".equals(event.type())) {
            EntryMaSnapshot previous = runtime.entryMa.snapshot();
            String previousBlockReason = entryMaMarketBlockReason(runtime, previous);
            EntryMaSnapshot current = runtime.entryMa.update(event);
            logEntryMaMarketEventDiagnostic(runtime, event, current);
            if (!event.replay()) {
                publishSlopeTelemetryForMaUpdate(runtime);
            }
            if (previousBlockReason != null && entryMaMarketBlockReason(runtime, current) == null) {
                scheduleEntryMaRecoveryEvaluation(runtime);
            }
        }
    }

    /** Runtime订阅者消费事件后的低频诊断；不参与行情状态或开仓门禁判定。 */
    private void logEntryMaMarketEventDiagnostic(ActiveRuntime runtime, ExchangeGateway.MarketEvent event, EntryMaSnapshot snapshot) {
        String reason = entryMaMarketBlockReason(runtime, snapshot);
        if (reason == null) {
            reason = "READY";
        }
        boolean readinessEventAccepted = !event.replay() && event.eventTime() != null && event.receivedAt() != null
            && ("KLINE".equalsIgnoreCase(event.type()) || "MARK".equalsIgnoreCase(event.type())
                || "CONNECTED".equalsIgnoreCase(event.type()));
        long now = System.currentTimeMillis();
        if (reason.equals(runtime.lastEntryMaDiagnosticReason) && now < runtime.nextEntryMaDiagnosticLogAt) {
            return;
        }
        runtime.lastEntryMaDiagnosticReason = reason;
        runtime.nextEntryMaDiagnosticLogAt = now + 30_000L;
        log.info("策略Runtime一分钟MA事件消费诊断 instanceId={} mode={} symbol={} eventType={} eventReplay={} readinessEventAccepted={} eventTime={} receivedAt={} historyReady={} streamReady={} ready={} blockReason={} closedKlines={}/7 lastClosedKlineOpenTime={} klineOpenTime={} ma5={} ma7={}",
            runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), event.type(), event.replay(), readinessEventAccepted,
            event.eventTime(), event.receivedAt(), snapshot.historyReady(), snapshot.streamReady(), snapshot.ready(), reason,
            snapshot.closedKlines(), snapshot.lastClosedKlineOpenTime(), event.kline() == null ? null : event.kline().openTime(),
            snapshot.ma5(), snapshot.ma7());
    }

    private void publishSlopeTelemetryForMaUpdate(ActiveRuntime runtime) {
        if (runtime.plugin.supportsMarketTelemetry()) {
            EntryMaSnapshot snapshot = runtime.entryMa.snapshot();
            // 新鲜 MA 只有在主策略下一次评估时才发布，避免终端提前显示策略尚未消费的 MA。
            if (snapshot.ready()) {
                return;
            }
            synchronized (runtime.slopeTelemetryLock) {
                publishSlopeTelemetry(runtime, runtime.latestSlopeContext, snapshot);
            }
        }
    }

    /**
     * MA门禁从阻断恢复后，仅重新评估最近一次因MA被阻断的原始行情事件。
     * 重新进入主行情入口，重新执行新鲜度、租约、持仓和全部开仓门禁。
     */
    private void scheduleEntryMaRecoveryEvaluation(ActiveRuntime runtime) {
        if (runtime == null || !entryMaDirectionFilterEnabled(runtime.plugin, runtime.params)
            || runtime.closed || !runtime.entryMaEnabled) {
            return;
        }
        ExchangeGateway.MarketEvent candidate;
        synchronized (runtime) {
            candidate = runtime.latestMaBlockedEntryEvent;
            if (candidate == null || candidate.replay() || !runtime.marketHealthy || !runtime.marketStreamReady
                || !("TRADE".equalsIgnoreCase(candidate.type()) || "KLINE".equalsIgnoreCase(candidate.type()))
                || candidate != runtime.latestDecisionMarketEvent
                || runtime.lastEntryMaRecoveryEvaluationEvent == candidate
                || !runtime.entryMaRecoveryEvaluationPending.compareAndSet(false, true)) {
                return;
            }
            runtime.lastEntryMaRecoveryEvaluationEvent = candidate;
        }
        Thread.ofVirtual().name("quant-entry-ma-recovery").start(() -> {
            try {
                synchronized (runtime) {
                    if (!runtime.closed && runtime.latestDecisionMarketEvent == candidate) {
                        onMarketEvent(runtime, candidate);
                        if (runtime.latestMaBlockedEntryEvent == candidate
                            && marketEventFreshnessFailure(runtime, candidate) == null) {
                            // 若评估期间恰逢1m收盘边界，允许该事件在闭合K线水位补齐后再尝试一次。
                            runtime.lastEntryMaRecoveryEvaluationEvent = null;
                        }
                    }
                }
            } finally {
                runtime.entryMaRecoveryEvaluationPending.set(false);
            }
        });
    }

    /** 返回 1 分钟均线行情门禁的具体阻断原因；不改变原有 fail-closed 条件。 */
    private String entryMaMarketBlockReason(ActiveRuntime runtime, EntryMaSnapshot snapshot) {
        return entryMaMarketBlockReason(runtime.credential, snapshot);
    }

    private String entryMaMarketBlockReason(QuantCredential credential, EntryMaSnapshot snapshot) {
        if (!snapshot.historyReady()) {
            return "HISTORY_NOT_READY";
        }
        if (!snapshot.streamReady()) {
            return "STREAM_NOT_READY";
        }
        if (snapshot.ma5() == null || snapshot.ma7() == null) {
            return "INSUFFICIENT_CLOSED_KLINES";
        }
        if (snapshot.eventTime() == null) {
            return "EVENT_TIME_MISSING";
        }
        if (snapshot.receivedAt() == null) {
            return "RECEIVED_AT_MISSING";
        }
        Instant now = Instant.now();
        Instant exchangeNow = now.plusMillis(gateway.exchangeTimeOffsetMillis(credential.getRunMode()));
        if (!MarketEventFreshness.isFresh(snapshot.eventTime(), snapshot.receivedAt(), now, exchangeNow,
            Math.max(1, properties.getMarket().getMaxEventAgeMillis()))) {
            return "STALE_EVENT";
        }
        Instant lastClosedKlineOpenTime = snapshot.lastClosedKlineOpenTime();
        if (lastClosedKlineOpenTime == null) {
            return "LATEST_CLOSED_KLINE_MISSING";
        }
        Instant currentMinuteOpen = exchangeNow.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        Instant expectedLastClosedKlineOpenTime = currentMinuteOpen.minusSeconds(60L);
        if (!lastClosedKlineOpenTime.equals(expectedLastClosedKlineOpenTime)) {
            // Binance 1m K线的 closeTime 是开盘时间后 59.999 秒；兼容刚好处于分钟结束边界的最终收盘事件。
            Instant currentMinuteCloseTime = currentMinuteOpen.plusSeconds(60L).minusMillis(1L);
            boolean justClosedCurrentMinute = lastClosedKlineOpenTime.equals(currentMinuteOpen)
                && !exchangeNow.isBefore(currentMinuteCloseTime);
            if (!justClosedCurrentMinute) {
                return "LATEST_CLOSED_KLINE_STALE";
            }
        }
        return null;
    }

    /** 将均线阻断原因与同一版本的行情快照写入决策日志。 */
    private String entryMaMarketDiagnostic(ActiveRuntime runtime, EntryMaSnapshot snapshot, String blockReason) {
        Instant now = Instant.now();
        return "1分钟均线行情不可用，禁止开仓；原因=" + blockReason
            + "；historyReady=" + snapshot.historyReady()
            + "；streamReady=" + snapshot.streamReady()
            + "；maReady=" + (snapshot.ma5() != null && snapshot.ma7() != null && snapshot.closedKlines() >= 7)
            + "；streamEventReady=" + snapshot.ready()
            + "；closedKlines=" + snapshot.closedKlines() + "/7"
            + "；lastClosedKlineOpenTime=" + snapshot.lastClosedKlineOpenTime()
            + "；eventTime=" + snapshot.eventTime()
            + "；receivedAt=" + snapshot.receivedAt()
            + "；eventAgeMillis=" + (snapshot.eventTime() == null ? null : java.time.Duration.between(snapshot.eventTime(), now.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()))).toMillis())
            + "；receivedAgeMillis=" + (snapshot.receivedAt() == null ? null : java.time.Duration.between(snapshot.receivedAt(), now).toMillis())
            + "；maxEventAgeMillis=" + Math.max(1, properties.getMarket().getMaxEventAgeMillis());
    }

    /**
     * 处理实时行情事件并驱动策略计算。
     */
    private void onMarketEvent(ActiveRuntime runtime, ExchangeGateway.MarketEvent event) {
        if (runtime == null || event == null) {
            return;
        }
        long callbackStartedNanos = System.nanoTime();
        String freshnessFailure = marketEventFreshnessFailure(runtime, event);
        if (freshnessFailure != null) {
            reportExpiredMarketEvent(runtime, event, freshnessFailure, "STRATEGY_ENTRY", callbackStartedNanos, -1L, -1L);
            return;
        }
        long runtimeLockRequestedNanos = System.nanoTime();
        long runtimeLockAcquiredNanos = -1L;
        Long paperMarkPositionId = null;
        BigDecimal paperMarkPrice = null;
        boolean paperMarkLockAcquired = false;
        try {
            synchronized (runtime) {
                runtimeLockAcquiredNanos = System.nanoTime();
                if (runtime.closed) {
                    return;
                }
                String lockFreshnessFailure = marketEventFreshnessFailure(runtime, event);
                if (lockFreshnessFailure != null) {
                    reportExpiredMarketEvent(runtime, event, lockFreshnessFailure, "RUNTIME_LOCK", callbackStartedNanos,
                        runtimeLockRequestedNanos, runtimeLockAcquiredNanos);
                    return;
                }
                if ("CONNECTING".equals(event.type()) || "DISCONNECTED".equals(event.type())
                    || "ERROR".equals(event.type()) || "CONNECTED".equals(event.type())) {
                    runtime.marketStreamStatus = event.type();
                }
                if (!ensureEventLease(runtime)) {
                    // 租约失效继续阻断策略事件，只发布状态，不更新交易决策输入。
                    publishSlopeUnavailable(runtime, "RUNTIME_LEASE_NOT_READY", event.eventTime(), event.receivedAt());
                    return;
                }
                if ("CONNECTING".equals(event.type())) {
                    // 包括K线换周期后的REST校验；WS仍可能保持连接，不能报告为断线。
                    // 必须保留交易门控，直到MarketStreamHub重新确认行情就绪。
                    runtime.marketHealthy = false;
                    runtime.latestTradePrice = null;
                    runtime.latestTradeEventAt = null;
                    runtime.latestMarkPrice = null;
                    publishSlopeUnavailable(runtime, slopeBlockReasonForStreamStatus(event.type()), event.eventTime(), event.receivedAt());
                    return;
                }
                if ("DISCONNECTED".equals(event.type()) || "ERROR".equals(event.type())) {
                    log.warn("策略行情流断开 instanceId={} symbol={} status={}", runtime.instance.getId(), runtime.symbol.getSymbol(), event.type());
                    runtime.marketHealthy = false;
                    runtime.latestTradePrice = null;
                    runtime.latestTradeEventAt = null;
                    runtime.latestMarkPrice = null;
                    publishSlopeUnavailable(runtime, slopeBlockReasonForStreamStatus(event.type()), event.eventTime(), event.receivedAt());
                    return;
                }
                if ("CONNECTED".equals(event.type())) {
                    runtime.marketHealthy = true;
                    // CONNECTED 只证明流已恢复；仍需等待首条通过新鲜度门禁的实时 TRADE/KLINE。
                    publishSlopeUnavailable(runtime, slopeBlockReasonForStreamStatus(event.type()), event.eventTime(), event.receivedAt());
                    return;
                }
                // CONNECTED may have reached this runtime while its strategy lease was temporarily
                // fenced. Once the hub reports ready, the next fresh live data event is also a safe
                // recovery signal; otherwise this runtime could remain marketHealthy=false forever.
                if (shouldRestoreMarketHealth(runtime.marketStreamReady, event.replay(), event.type())) {
                    if (!runtime.marketHealthy) {
                        log.info("策略行情健康门控随实时行情恢复 instanceId={} mode={} symbol={} eventType={}",
                            runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), event.type());
                    }
                    runtime.marketHealthy = true;
                }
                if (event.kline() != null) {
                    runtime.updateKline(event.kline());
                    runtime.market.lastKlineEventAt = event.eventTime();
                    runtime.market.lastKlineReceivedAt = event.receivedAt();
                    runtime.lastEvaluatedKlineOpenTime = event.kline().openTime();
                }
                if (!event.replay() && "MARK".equalsIgnoreCase(event.type()) && event.price() != null && event.price().signum() > 0) {
                    runtime.latestMarkPrice = event.price();
                    if (runtime.marketHealthy && runtime.marketStreamReady && runtime.plugin.supportsMarketTelemetry()) {
                        // MARK 仅刷新终端展示快照；决策斜率仍使用最近一次 TRADE/KLINE 输入。
                        SlopeContextSnapshot displaySnapshot = new SlopeContextSnapshot(
                            buildContext(runtime, event.price(), event), event.receivedAt(), "MARK", "MARK");
                        synchronized (runtime.slopeTelemetryLock) {
                            publishSlopeTelemetry(runtime, runtime.latestSlopeContext, runtime.entryMa.snapshot(), displaySnapshot);
                        }
                    }
                    if (runtime.position != null && !runtime.exitCoordinating.get()
                        && !updateRuntimeMaximumReturnRate(runtime, event.price())) {
                        return;
                    }
                }
                if (event.replay()) {
                    // 成交补偿仅恢复开仓后的峰值，不产生回溯下单。
                    Instant localEventTime = event.eventTime() == null ? null : event.eventTime().minusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
                    if (!runtime.exitCoordinating.get() && event.price() != null && runtime.state != null && runtime.state.getOpenedAt() != null && localEventTime != null &&
                        !localEventTime.isBefore(runtime.state.getOpenedAt().atZone(java.time.ZoneId.systemDefault()).toInstant())) {
                        updateRuntimeExtrema(runtime, event.price());
                    }
                    publishSlopeUnavailable(runtime, "REPLAY_EVENT", event.eventTime(), event.receivedAt());
                    return;
                }
                if (event.price() != null && "TRADE".equals(event.type())) {
                    runtime.latestTradePrice = event.price();
                    runtime.latestTradeEventAt = event.eventTime();
                    if (runtime.position != null && !runtime.exitCoordinating.get()) {
                        int previousHighestStep = runtime.state == null || runtime.state.getHighestStep() == null ? 0 : runtime.state.getHighestStep();
                        if (!updateRuntimeExtrema(runtime, event.price())) {
                            return;
                        }
                        int currentHighestStep = runtime.state == null || runtime.state.getHighestStep() == null ? 0 : runtime.state.getHighestStep();
                        if (runtime.plugin.syncProtectionsOnStepAdvance() && currentHighestStep > previousHighestStep) {
                            syncPluginProtections(runtime, buildContext(runtime, event.price(), event));
                        }
                    }
                    if (runtime.exitCoordinating.get()) {
                        runtime.exitWindowHigh = runtime.exitWindowHigh == null ? event.price() : runtime.exitWindowHigh.max(event.price());
                        runtime.exitWindowLow = runtime.exitWindowLow == null ? event.price() : runtime.exitWindowLow.min(event.price());
                    }
                }
                if (event.price() != null || event.kline() != null) {
                    if (runtime.position != null && !runtime.exitCoordinating.get() && "PAPER".equalsIgnoreCase(runtime.credential.getRunMode()) && event.price() != null
                        && runtime.paperMarkPriceLock.tryLock()) {
                        paperMarkLockAcquired = true;
                        paperMarkPositionId = runtime.position.getId();
                        paperMarkPrice = event.price();
                    }
                    runtime.latestDecisionMarketEvent = event;
                    runtime.latestMaBlockedEntryEvent = null;
                    evaluate(runtime, event, callbackStartedNanos, runtimeLockRequestedNanos, runtimeLockAcquiredNanos);
                }
            }
        } finally {
            // PAPER 标记盈亏更新在数据库行锁内读取最新持仓，避免持有 Runtime 监视器执行事务。
            try {
                if (paperMarkPositionId != null) {
                    paperTradingService.updateMarkPrice(paperMarkPositionId, paperMarkPrice);
                }
            } finally {
                if (paperMarkLockAcquired) {
                    runtime.paperMarkPriceLock.unlock();
                }
            }
            long callbackElapsedMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - callbackStartedNanos);
            if (runtimeLockAcquiredNanos >= 0 && callbackElapsedMillis >= 1_000L) {
                long now = System.currentTimeMillis();
                if (now >= runtime.nextSlowMarketCallbackLogAt) {
                    runtime.nextSlowMarketCallbackLogAt = now + 10_000L;
                    log.warn("策略Runtime行情消费者耗时拆分 instanceId={} mode={} symbol={} interval={} eventType={} replay={} stale={} callbackElapsedMs={} runtimeLockWaitMs={} runtimeLockProcessingMs={}",
                        runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(),
                        event.type(), event.replay(), event.stale(), callbackElapsedMillis,
                        java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(runtimeLockAcquiredNanos - runtimeLockRequestedNanos),
                        java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - runtimeLockAcquiredNanos));
                }
            }
        }
    }

    /**
     * 根据共享行情流状态区分主行情决策门禁的阻断原因；只用于诊断，不改变门禁条件。
     */
    private static String marketDecisionBlockReason(ActiveRuntime runtime, ExchangeGateway.MarketEvent event) {
        if (event.replay()) {
            return "REPLAY_EVENT";
        }
        if (!runtime.marketStreamReady) {
            return switch (runtime.marketStreamStatus == null ? "" : runtime.marketStreamStatus) {
                case "DISCONNECTED" -> "STREAM_DISCONNECTED";
                case "ERROR" -> "STREAM_TERMINAL_ERROR";
                case "CONNECTING" -> "STREAM_CONNECTING_OR_RECOVERING";
                default -> "STREAM_READINESS_NOT_CONFIRMED";
            };
        }
        if (!runtime.marketHealthy) {
            return "RUNTIME_HEALTH_NOT_RESTORED";
        }
        return "MARKET_UNREADY";
    }

    /**
     * 基于最新行情、持仓和策略状态执行一次决策。
     */
    private void evaluate(ActiveRuntime runtime, ExchangeGateway.MarketEvent event, long callbackStartedNanos, long runtimeLockRequestedNanos, long runtimeLockAcquiredNanos) {
        long nowMillis = System.currentTimeMillis();
        long exchangeOffsetMillis = gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode());
        Instant localNow = Instant.now();
        Instant exchangeNow = localNow.plusMillis(exchangeOffsetMillis);
        long maxEventAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
        if (!event.replay()) {
            if (runtime.marketHealthy && runtime.marketStreamReady) {
                runtime.marketUnreadySinceAt = 0;
            } else if (runtime.marketUnreadySinceAt == 0) {
                runtime.marketUnreadySinceAt = nowMillis;
            }
        }
        if (!runtime.marketHealthy || !runtime.marketStreamReady || event.replay()) {
            String marketBlockReason = marketDecisionBlockReason(runtime, event);
            // 只发布阻断原因，不携带价格/角度，避免把未通过行情门禁的数据展示成决策输入。
            if (!event.replay()) {
                publishSlopeUnavailable(runtime, marketBlockReason, event.eventTime(), event.receivedAt());
                logUnavailableEntry(runtime, event, marketBlockReason,
                    "行情尚未就绪，暂停策略决策；阻断原因=" + marketBlockReason
                        + "；streamStatus=" + runtime.marketStreamStatus
                        + "；marketHealthy=" + runtime.marketHealthy
                        + "；marketStreamReady=" + runtime.marketStreamReady);
            }
            // 所有交易环境共用该门控；斜率遥测可更新不代表行情已满足交易决策条件。
            long unreadyGraceMillis = Math.max(1, properties.getMarket().getIdleTimeoutSeconds()) * 1_000L;
            if (!event.replay() && ("TRADE".equals(event.type()) || "KLINE".equals(event.type())) && runtime.marketUnreadySinceAt > 0 &&
                nowMillis - runtime.marketUnreadySinceAt >= unreadyGraceMillis && nowMillis >= runtime.nextMarketUnreadyLogAt) {
                runtime.nextMarketUnreadyLogAt = nowMillis + 60_000L;
                Instant lastTradeAt = runtime.latestTradeEventAt;
                long lastTradeAgeMillis = lastTradeAt == null ? -1L
                    : java.time.Duration.between(lastTradeAt, exchangeNow).toMillis();
                log.warn("策略行情门控持续未就绪 instanceId={} mode={} symbol={} eventType={} blockReason={} streamStatus={} marketHealthy={} marketStreamReady={} unreadyDurationMillis={} lastTradeEventAt={} lastTradeAgeMillis={} maxEventAgeMillis={} eventTime={}",
                    runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), event.type(), marketBlockReason,
                    runtime.marketStreamStatus, runtime.marketHealthy, runtime.marketStreamReady,
                    nowMillis - runtime.marketUnreadySinceAt, lastTradeAt, lastTradeAgeMillis, maxEventAgeMillis, event.eventTime());
            }
            // 限频输出行情未就绪的调试信息，避免高频行情事件刷屏。
            if (log.isDebugEnabled() && System.currentTimeMillis() >= runtime.nextLatencyLogAt) {
                runtime.nextLatencyLogAt = System.currentTimeMillis() + 5_000L;
                log.debug("evaluate 早退[MARKET_UNREADY] instanceId={} symbol={} marketHealthy={} marketStreamReady={} replay={} eventType={}", runtime.instance.getId(),
                 runtime.symbol.getSymbol(), runtime.marketHealthy, runtime.marketStreamReady, event.replay(), event.type());
            }
            return;
        }
        exchangeOffsetMillis = gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode());
        Instant decisionAt = Instant.now();
        exchangeNow = decisionAt.plusMillis(exchangeOffsetMillis);
        if (log.isDebugEnabled() && System.currentTimeMillis() >= runtime.nextLatencyLogAt) {
            runtime.nextLatencyLogAt = System.currentTimeMillis() + 5_000L;
            log.debug("策略行情分段延迟 instanceId={} symbol={} receiveDelayMillis={} queueWaitMillis={} eventAgeMillis={}", runtime.instance.getId(), runtime.symbol.getSymbol(),
                event.eventTime() == null || event.receivedAt() == null ? null : java.time.Duration.between(event.eventTime(), event.receivedAt().plusMillis(exchangeOffsetMillis)).toMillis(),
                java.time.Duration.between(event.receivedAt(), decisionAt).toMillis(), event.eventTime() == null ? null : java.time.Duration.between(event.eventTime(), exchangeNow).toMillis());
        }
        String freshnessFailure = org.dromara.quant.market.MarketEventFreshness.rejectionReason(event.eventTime(), event.receivedAt(), decisionAt, exchangeNow, maxEventAgeMillis);
        if (freshnessFailure != null) {
            if (!event.replay() && shouldInvalidateSlopeForExpiredEvent(event.type())) {
                publishSlopeUnavailable(runtime, freshnessFailure, event.eventTime(), event.receivedAt());
            }
            reportExpiredMarketEvent(runtime, event, freshnessFailure, "EVALUATE", callbackStartedNanos, runtimeLockRequestedNanos, runtimeLockAcquiredNanos);
            return;
        }
        // 策略开平仓判断使用成交价或 K 线价；MARK 价格不直接触发策略开平仓。
        if (!"TRADE".equalsIgnoreCase(event.type()) && !"KLINE".equalsIgnoreCase(event.type())) {
            return;
        }
        BigDecimal price = event.price() != null ? event.price() : runtime.currentPrice();
        if (price == null || price.signum() <= 0) {
            publishSlopeUnavailable(runtime, "CURRENT_PRICE_MISSING", event.eventTime(), event.receivedAt());
            return;
        }
        if (runtime.position != null && !runtime.exitCoordinating.get()) {
            if (!updateRuntimeExtrema(runtime, price)) {
                return;
            }
        }
        if (runtime.stateRefreshRequired) {
            publishSlopeUnavailable(runtime, "STRATEGY_STATE_REFRESH_REQUIRED", event.eventTime(), event.receivedAt());
            return;
        }
        StrategyContext context = buildContext(runtime, price, event);
        EntryMaSnapshot decisionMaSnapshot = runtime.entryMa.snapshot();
        StrategyMarketTelemetry decisionSlope = runtime.plugin.evaluateMarketTelemetry(context, runtime.params);
        if (decisionLogs != null && runtime.plugin.supportsMarketTelemetry()) {
            if (decisionSlope == null || !decisionSlope.entryApproved()) {
                runtime.decisionLogCursor.reset();
            }
        }
        if (log.isDebugEnabled() && System.currentTimeMillis() >= runtime.nextLatencyLogAt) {
            log.debug("evaluate 到达遥测 instanceId={} symbol={} eventType={} price={} prevKlineOpen={} klineOpen={} klineClosed={}", runtime.instance.getId(),
            runtime.symbol.getSymbol(), event.type(), price, context.previousKlineOpenPrice(), context.klineOpenTime(), context.klineClosed());
        }
        publishSlopeTelemetry(runtime, context, event.receivedAt(), event.type(), decisionMaSnapshot, decisionSlope);
        fenceSnapshotClosedCandle(runtime, context);
        clearProtectionDegradedAfterConfirmedFlat(runtime);
        // 待确认交易或退出协调会暂停本轮开仓、退出和保护同步；实时斜率仍随有效行情更新。
        if (runtime.hasPendingAction() || runtime.exitCoordinating.get()) {
            logEntryDecision(runtime, context, "PENDING_ACTION", "存在待确认交易或退出协调尚未完成，等待状态恢复");
            long now = System.currentTimeMillis();
            if (now >= runtime.nextPendingActionWarnAt) {
                runtime.nextPendingActionWarnAt = now + 30_000L;
                log.warn("策略决策暂停：存在待确认交易或退出协调尚未完成 instanceId={} credentialId={} symbol={} runMode={} pendingAction={} pendingOrderId={} pendingClientOrderId={} idempotencyKey={} exitCoordinating={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
                    runtime.state == null ? null : runtime.state.getPendingAction(),
                    runtime.state == null ? null : runtime.state.getPendingOrderId(),
                    runtime.state == null ? null : runtime.state.getPendingClientOrderId(),
                    runtime.state == null ? null : runtime.state.getPendingIdempotencyKey(), runtime.exitCoordinating.get());
            }
            return;
        }
        if (runtime.position == null) {
            if (runtime.positionReconciling && !runtime.positionFactsReady) {
                logEntryDecision(runtime, context, "POSITION_RECONCILING", "正在核实交易所持仓");
                long now = System.currentTimeMillis();
                if (now >= runtime.nextPositionReconcilingLogAt) {
                    runtime.nextPositionReconcilingLogAt = now + 30_000L;
                    log.warn("开仓暂停：正在核实交易所持仓 instanceId={} credentialId={} symbol={} runMode={} reason={} reconcileRequested={} nextRetryAt={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
                        runtime.positionReconciliationBlockReason, runtime.reconcileRequested.get(), runtime.nextReconcileAt);
                }
                return;
            }
            if (!runtime.positionFactsReady) {
                logEntryDecision(runtime, context, "POSITION_FACTS_UNVERIFIED", "账户持仓事实核验未完成，暂停开仓");
                long now = System.currentTimeMillis();
                if (now >= runtime.nextPositionReconcilingLogAt) {
                    runtime.nextPositionReconcilingLogAt = now + 30_000L;
                    log.info("开仓暂停：账户持仓事实尚未完成核验 instanceId={} credentialId={} symbol={}", runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                }
                return;
            }
            // Allow bounded scheduler/network jitter while retaining fail-closed behavior for sustained staleness.
            long positionFactsMaxAgeMillis = Math.max(1, properties.getReconcile().getIntervalSeconds()) * 1_000L + 15_000L;
            if (System.currentTimeMillis() - runtime.positionFactsVerifiedAt > positionFactsMaxAgeMillis) {
                logEntryDecision(runtime, context, "POSITION_FACTS_STALE", "账户持仓事实已过期，等待新快照后再开仓");
                // Staleness must actively trigger reconciliation; otherwise an idle or low-volume
                // symbol can remain blocked indefinitely because no later event requests a refresh.
                // requestReconciliation is bounded by nextReconcileAt and coalesces concurrent requests.
                requestReconciliation(runtime);
                long now = System.currentTimeMillis();
                if (now >= runtime.nextPositionReconcilingLogAt) {
                    runtime.nextPositionReconcilingLogAt = now + 30_000L;
                    log.warn("开仓暂停：账户级持仓快照已过期 instanceId={} credentialId={} symbol={} ageMs={} maxAgeMs={}", runtime.instance.getId(), runtime.credential.getId(),
                        runtime.symbol.getSymbol(), now - runtime.positionFactsVerifiedAt, positionFactsMaxAgeMillis);
                }
                return;
            }
            if (!"RUNNING".equals(runtime.instance.getStatus())) {
                logEntryDecision(runtime, context, "INSTANCE_NOT_RUNNING", "策略实例未处于 RUNNING 状态，是：" + runtime.instance.getStatus());
                log.warn("开仓暂停：策略实例状态不是 RUNNING instanceId={} symbol={} status={}", runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.instance.getStatus());
                return;
            }
            if (!runtime.fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交历史尚未完成实例级归属与持仓投影核验");
                long now = System.currentTimeMillis();
                if (now >= runtime.nextFillProjectionLogAt) {
                    runtime.nextFillProjectionLogAt = now + 30_000L;
                    log.warn("开仓暂停：策略成交投影未 READY instanceId={} credentialId={} symbol={} projectionStatus={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.instance.getFillProjectionStatus());
                }
                return;
            }
            if (runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
                logEntryDecision(runtime, context, "RECOVERY_REQUIRED", "遗留交易状态尚未恢复核实");
                long now = System.currentTimeMillis();
                if (now >= runtime.nextRecoveryRequiredLogAt) {
                    runtime.nextRecoveryRequiredLogAt = now + 30_000L;
                    if (runtime.protectionCleanupPending && "CLOSED".equals(runtime.state.getStatus())) {
                        log.warn("开仓暂停：交易所持仓已确认归零，但保护单清理尚未确认 instanceId={} credentialId={} symbol={} positionId={}",
                            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.state.getPositionId());
                    } else {
                        log.warn("开仓暂停：遗留交易状态尚未恢复核实 instanceId={} credentialId={} symbol={} recoveryRequired={} unsafeRecovery={} positionState={} positionQty={}",
                            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.state.getRecoveryRequired(), runtime.state.getUnsafeRecovery(), runtime.state.getStatus(),
                            runtime.state.getPositionQty());
                    }
                }
                return;
            }
            if (runtime.state != null && !"CLOSED".equals(runtime.state.getStatus()) && runtime.state.getPositionQty() != null && runtime.state.getPositionQty().signum() > 0) {
                logEntryDecision(runtime, context, "LOCAL_POSITION_PENDING", "本地存在尚未确认关闭的持仓");
                log.warn("计算是否产生开仓信号前判断问题4：{}，交易对：{}", "本地存在尚未确认关闭的持仓", runtime.symbol);
                return;
            }
            evaluateEntry(runtime, context, decisionMaSnapshot, decisionSlope);
        } else {
            logEntryDecision(runtime, context, "POSITION_OPEN", "该策略实例已有持仓，不重复开仓");
            log.debug("持仓处理：跳过开仓并检查退出条件和保护单 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            // 先处理已经越过阈值的本地退出，避免先挂已穿价的条件单。
            evaluateExit(runtime, context);
            if (runtime.position != null && !runtime.hasPendingAction() && System.currentTimeMillis() >= runtime.nextProtectionSyncAt) {
                runtime.nextProtectionSyncAt = System.currentTimeMillis() + 2000;
                syncPluginProtections(runtime, context);
            }
        }
    }

    /**
     * 全账户快照可能在运行时未活跃时确认平仓；首次收到新鲜行情时封锁当前 K 线并重启保护清理对账。
     */
    private void fenceSnapshotClosedCandle(ActiveRuntime runtime, StrategyContext context) {
        QuantStrategyPositionState state = runtime.state;
        if (runtime.position != null || state == null || !"CLOSED".equals(state.getStatus()) || context.klineOpenTime() == null
            || !Boolean.TRUE.equals(state.getRecoveryRequired()) && !Boolean.TRUE.equals(state.getUnsafeRecovery())) {
            return;
        }
        blockCloseCandle(runtime, context.klineOpenTime());
        runtime.nextReconcileAt = 0L;
        requestReconciliation(runtime);
    }

    private void clearProtectionDegradedAfterConfirmedFlat(ActiveRuntime runtime) {
        QuantStrategyPositionState state = runtime.state;
        if (runtime.position == null && state != null && "CLOSED".equals(state.getStatus()) && !runtime.hasPendingAction()
            && !Boolean.TRUE.equals(state.getRecoveryRequired()) && !Boolean.TRUE.equals(state.getUnsafeRecovery())
            && !runtime.protectionCleanupPending && !runtime.protectionSyncing.get()) {
            runtime.protectionDegraded = false;
        }
    }

    private boolean hasStateVersionChanged(QuantStrategyPositionState expected, QuantStrategyPositionState latest) {
        if (expected == null) {
            return expected != latest;
        }
        if (latest == null) {
            return false;
        }
        return !Objects.equals(expected.getVersion(), latest.getVersion());
    }

    /**
     * Preserve exchange/scheduler retry windows during reconciliation. Retrying at the generic
     * five-second interval while Binance has explicitly deferred requests only creates a local
     * retry loop; entry remains blocked until facts are verified.
     */
    /**
     * 待确认交易持续无法从交易所核实时采用有界退避，避免每个策略每 5 秒重复打 REST。
     * 不清除 pending、不放开开仓；30 秒上限确保仍会持续进行只读恢复核查。
     */
    static long pendingExecutionRetryDelayMillis(int notFoundConfirmations) {
        if (notFoundConfirmations < 0) {
            return 5_000L;
        }
        if (notFoundConfirmations < 6) {
            return 5_000L;
        }
        if (notFoundConfirmations < 18) {
            return 10_000L;
        }
        if (notFoundConfirmations < 36) {
            return 15_000L;
        }
        return 30_000L;
    }

    static long exchangeRetryAfterMillis(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof ExchangeMarketPort.RequestDeferredException deferred) {
                return deferred.retryAfterMillis();
            }
            if (current instanceof ExchangeMarketPort.RateLimitException rateLimited) {
                return rateLimited.retryAfterMillis();
            }
        }
        return 0L;
    }

    private boolean containsMessage(Throwable error, String message) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current.getMessage() != null && current.getMessage().contains(message)) {
                return true;
            }
        }
        return false;
    }

    static boolean isStaleLiveMarketEvent(ExchangeGateway.MarketEvent event) {
        return StrategyMarketEventGate.isStaleLiveEvent(event);
    }

    private String marketEventFreshnessFailure(ActiveRuntime runtime, ExchangeGateway.MarketEvent event) {
        return StrategyMarketEventGate.rejectionReason(event, Instant.now(),
            gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()), properties.getMarket().getMaxEventAgeMillis());
    }

    private void reportExpiredMarketEvent(ActiveRuntime runtime, ExchangeGateway.MarketEvent event, String reason, String stage, long callbackStartedNanos,
                                          long runtimeLockRequestedNanos, long runtimeLockAcquiredNanos) {
        synchronized (runtime) {
            if (runtime.closed) {
                return;
            }
            if (shouldInvalidateSlopeForExpiredEvent(event.type())) {
                publishSlopeUnavailable(runtime, reason, event.eventTime(), event.receivedAt());
            }
        }
        long now = System.currentTimeMillis();
        if (now < runtime.nextExpiredMarketLogAt) {
            return;
        }
        runtime.nextExpiredMarketLogAt = now + 10_000L;
        long observedNanos = System.nanoTime();
        Instant observedAt = Instant.now();
        long offsetMillis = gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode());
        Instant observedExchangeTime = observedAt.plusMillis(offsetMillis);
        long callbackElapsedMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(observedNanos - callbackStartedNanos);
        Long runtimeLockWaitMillis = runtimeLockRequestedNanos < 0 ? null
            : java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(runtimeLockAcquiredNanos - runtimeLockRequestedNanos);
        Long preEvaluateMillis = runtimeLockAcquiredNanos < 0 ? null
            : java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(observedNanos - runtimeLockAcquiredNanos);
        synchronized (runtime) {
            if (runtime.closed) {
                return;
            }
            logUnavailableEntry(runtime, event, "STALE_MARKET", "行情事件过期或时间异常，已丢弃本次决策；原因=" + reason);
        }
        log.warn("策略丢弃过期或时间异常行情，未更新本地行情状态 instanceId={} mode={} symbol={} eventType={} stage={} reason={} eventTime={} receivedAt={} observedAt={} exchangeOffsetMillis={} exchangeNow={} eventAgeMillis={} localReceiveAgeMillis={} callbackElapsedMillis={} runtimeLockWaitMillis={} preEvaluateMillis={} maxEventAgeMillis={}",
            runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), event.type(), stage, reason, event.eventTime(), event.receivedAt(), observedAt,
            offsetMillis, observedExchangeTime, event.eventTime() == null ? null : java.time.Duration.between(event.eventTime(), observedExchangeTime).toMillis(),
            event.receivedAt() == null ? null : java.time.Duration.between(event.receivedAt(), observedAt).toMillis(), callbackElapsedMillis, runtimeLockWaitMillis,
            preEvaluateMillis, Math.max(1, properties.getMarket().getMaxEventAgeMillis()));
    }

    /** 仅影响当前交易对仓位或保护单的私有事件才使空仓清理证明失效。 */
    private boolean affectsRuntimePositionFacts(ActiveRuntime runtime, ExchangeGateway.UserDataEvent event) {
        String eventType = event.eventType();
        if (eventType == null || "DISCONNECTED".equalsIgnoreCase(eventType) || "listenKeyExpired".equalsIgnoreCase(eventType)) {
            return true;
        }
        if (!Set.of("ORDER_TRADE_UPDATE", "ACCOUNT_UPDATE", "ALGO_UPDATE", "ALGO_ORDER_TRADE_UPDATE",
            "CONDITIONAL_ORDER_TRADE_UPDATE").contains(eventType)) {
            return false;
        }
        if (event.rawJson() == null || event.rawJson().isBlank()) {
            return true;
        }
        try {
            Object payload = QuantJsonMapper.readMap(event.rawJson());
            if (containsPrivateEventSymbol(payload, runtime.symbol.getSymbol())) {
                return true;
            }
            // ACCOUNT_UPDATE 可能只是余额变化；没有目标交易对持仓项时不影响该交易对的保护清理证明。
            return !"ACCOUNT_UPDATE".equals(eventType) && !containsAnyPrivateEventSymbol(payload);
        } catch (Exception ex) {
            // 相关事件无法解析时按相关事件处理，不能因格式异常沿用旧清理证明。
            return true;
        }
    }

    private static boolean containsPrivateEventSymbol(Object value, String symbol) {
        if (value instanceof Map<?, ?> map) {
            Object eventSymbol = map.get("s");
            if (eventSymbol != null && symbol.equalsIgnoreCase(String.valueOf(eventSymbol))) {
                return true;
            }
            for (Object nested : map.values()) {
                if (containsPrivateEventSymbol(nested, symbol)) {
                    return true;
                }
            }
        } else if (value instanceof Collection<?> values) {
            for (Object nested : values) {
                if (containsPrivateEventSymbol(nested, symbol)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsAnyPrivateEventSymbol(Object value) {
        if (value instanceof Map<?, ?> map) {
            if (map.containsKey("s") && map.get("s") != null) {
                return true;
            }
            for (Object nested : map.values()) {
                if (containsAnyPrivateEventSymbol(nested)) {
                    return true;
                }
            }
        } else if (value instanceof Collection<?> values) {
            for (Object nested : values) {
                if (containsAnyPrivateEventSymbol(nested)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Runtime 启动或确认平仓后提前准备清理证明，避免等到开仓信号出现才启动交易所核验。 */
    private void warmEntryProtectionCleanupIfReady(ActiveRuntime runtime) {
        if (!runtime.plugin.requiresEntryProtectionCleanup()) {
            return;
        }
        synchronized (runtime) {
            if (runtime.closed || runtime.protectionOnly || runtime.position != null || runtime.hasPendingAction()
                || !runtime.positionFactsReady || runtime.protectionCleanupPending || runtime.protectionDegraded
                || runtime.state != null && (!"CLOSED".equals(runtime.state.getStatus())
                    || Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
                return;
            }
        }
        entryProtectionReady(runtime);
    }

    /** 私有事件或新周期准备使旧清理证明失效；在途清理只能完成核实，不能放行开仓。 */
    private void invalidateEntryProtectionCleanup(ActiveRuntime runtime) {
        synchronized (runtime) {
            runtime.entryProtectionCleanupGeneration.incrementAndGet();
            runtime.entryProtectionCleanupReady = false;
        }
    }

    /** 清理线程获取租约时与 Runtime 关闭释放使用同一把锁，禁止关闭后重新获取并遗留租约。 */
    private StrategyRuntimeLeaseService.LeaseSnapshot acquireEntryProtectionCleanupLeaseSnapshot(ActiveRuntime runtime) {
        runtime.leaseOperationLock.lock();
        try {
            if (runtime.closed) {
                return null;
            }
            StrategyRuntimeLeaseService.LeaseSnapshot snapshot = leaseService.acquireOrRenewSnapshot(
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                runtime.credential.getCredentialRuntimeVersion());
            synchronized (runtime) {
                if (runtime.closed || snapshot == null) {
                    return null;
                }
                updateLeaseSnapshot(runtime, snapshot);
            }
            return snapshot;
        } finally {
            runtime.leaseOperationLock.unlock();
        }
    }

    /** 清理只在恢复线程执行；证明绑定旧周期、私有事件代次和租约代次，不把清理前的信号重放成开仓。 */
    private boolean entryProtectionReady(ActiveRuntime runtime) {
        if (!runtime.plugin.requiresEntryProtectionCleanup()) {
            return true;
        }
        synchronized (runtime) {
            if (runtime.closed || runtime.position != null || runtime.hasPendingAction() || !runtime.positionFactsReady) {
                return false;
            }
            StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot = runtime.leaseSnapshot;
            if (runtime.entryProtectionCleanupReady && runtime.entryProtectionCleanupProofGeneration == runtime.entryProtectionCleanupGeneration.get()
                && isLeaseSnapshotValid(leaseSnapshot) && runtime.entryProtectionCleanupEpoch == leaseSnapshot.epoch()) return true;
            if (System.currentTimeMillis() < runtime.nextEntryProtectionCleanupAt || runtime.entryProtectionCleanupRunning) {
                return false;
            }
            runtime.entryProtectionCleanupReady = false;
            runtime.entryProtectionCleanupRunning = true;
            long generation = runtime.entryProtectionCleanupGeneration.get();
            String cycle = runtime.state == null ? null : runtime.state.getPositionCycleKey();
            long submittedAt = System.nanoTime();
            runtime.entryProtectionPostCleanupEventWaitLogged = false;
            try {
                runtime.entryProtectionCleanupTask = recoveryExecutor.submit(() -> {
                long startedAt = System.nanoTime();
                long cleanupStartedAt = 0L;
                long cleanupElapsedMs = -1L;
                boolean leaseAcquired = false;
                boolean cleaned = false;
                boolean proofEstablished = false;
                String result = "NOT_STARTED";
                String proofFailureReason = null;
                long currentGeneration = -1L;
                String currentCycle = null;
                Long currentEpoch = null;
                Long cleanupEpoch = null;
                String errorType = null;
                try {
                    StrategyRuntimeLeaseService.LeaseSnapshot cleanupLeaseSnapshot = acquireEntryProtectionCleanupLeaseSnapshot(runtime);
                    if (cleanupLeaseSnapshot == null) {
                        result = "LEASE_NOT_ACQUIRED";
                        return;
                    }
                    leaseAcquired = true;
                    long epoch = cleanupLeaseSnapshot.epoch();
                    cleanupEpoch = epoch;
                    cleanupStartedAt = System.nanoTime();
                    cleaned = protectionOrderService.prepareEntryProtectionCleanup(runtime.credential.getId(), runtime.symbol.getSymbol(),
                        !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode()));
                    cleanupElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cleanupStartedAt);
                    if (!cleaned) {
                        synchronized (runtime) {
                            currentGeneration = runtime.entryProtectionCleanupGeneration.get();
                            currentCycle = runtime.state == null ? null : runtime.state.getPositionCycleKey();
                        }
                        proofFailureReason = "CLEANUP_NOT_CONFIRMED";
                        result = "CLEANUP_NOT_CONFIRMED";
                        return;
                    }
                    synchronized (runtime) {
                        currentGeneration = runtime.entryProtectionCleanupGeneration.get();
                        currentCycle = runtime.state == null ? null : runtime.state.getPositionCycleKey();
                        proofFailureReason = entryProtectionProofStateFailureReason(runtime.closed, runtime.position != null,
                            runtime.hasPendingAction(), runtime.positionFactsReady, generation, currentGeneration, cycle, currentCycle);
                    }
                    if (proofFailureReason == null) {
                        // 结束续租必须在 runtime 锁外执行，避免与定时续租的 leaseOperationLock -> runtime 锁顺序形成死锁。
                        StrategyRuntimeLeaseService.LeaseSnapshot verifiedLeaseSnapshot = acquireEntryProtectionCleanupLeaseSnapshot(runtime);
                        if (verifiedLeaseSnapshot == null) {
                            proofFailureReason = "LEASE_RENEWAL_FAILED_AFTER_CLEANUP";
                        } else {
                            currentEpoch = verifiedLeaseSnapshot.epoch();
                            synchronized (runtime) {
                                currentGeneration = runtime.entryProtectionCleanupGeneration.get();
                                currentCycle = runtime.state == null ? null : runtime.state.getPositionCycleKey();
                                proofFailureReason = entryProtectionProofStateFailureReason(runtime.closed, runtime.position != null,
                                    runtime.hasPendingAction(), runtime.positionFactsReady, generation, currentGeneration, cycle, currentCycle);
                                if (proofFailureReason == null) {
                                    proofFailureReason = entryProtectionProofLeaseFailureReason(epoch, currentEpoch);
                                }
                                if (proofFailureReason == null) {
                                    runtime.entryProtectionCleanupEpoch = epoch;
                                    runtime.entryProtectionCleanupProofGeneration = generation;
                                    runtime.entryProtectionCleanupConfirmedAt = Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
                                    runtime.entryProtectionCleanupConfirmedAtNanos = System.nanoTime();
                                    runtime.entryProtectionCleanupReady = true;
                                    proofEstablished = true;
                                    result = "PROOF_ESTABLISHED";
                                } else {
                                    result = "PROOF_NOT_ESTABLISHED";
                                }
                            }
                        }
                    }
                    if (!proofEstablished) {
                        result = "PROOF_NOT_ESTABLISHED";
                    }
                } catch (RuntimeException ex) {
                    result = "EXCEPTION";
                    errorType = ex.getClass().getSimpleName();
                } finally {
                    synchronized (runtime) {
                        if (currentGeneration < 0L) {
                            currentGeneration = runtime.entryProtectionCleanupGeneration.get();
                            currentCycle = runtime.state == null ? null : runtime.state.getPositionCycleKey();
                        }
                        runtime.nextEntryProtectionCleanupAt = System.currentTimeMillis() + 2000L;
                        runtime.entryProtectionCleanupRunning = false;
                    }
                    long finishedAt = System.nanoTime();
                    long queueWaitMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(startedAt - submittedAt);
                    long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(finishedAt - startedAt);
                    long leaseWaitMs = cleanupStartedAt == 0L
                        ? elapsedMs : java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(cleanupStartedAt - startedAt);
                    if (proofEstablished) {
                        log.info("开仓前保护清理完成 instanceId={} credentialId={} symbol={} cycle={} generation={} leaseAcquired={} cleanupResult={} proofEstablished={} executorQueueWaitMs={} leaseWaitMs={} cleanupExecutionMs={} totalExecutionMs={}",
                            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), cycle, generation, leaseAcquired, cleaned, true,
                            queueWaitMs, leaseWaitMs, cleanupElapsedMs, elapsedMs);
                    } else {
                        log.warn("开仓前保护清理未建立有效证明 instanceId={} credentialId={} symbol={} cycle={} generation={} currentGeneration={} currentCycle={} cleanupEpoch={} currentEpoch={} leaseAcquired={} cleanupResult={} proofEstablished={} result={} proofFailureReason={} errorType={} executorQueueWaitMs={} leaseWaitMs={} cleanupExecutionMs={} totalExecutionMs={}",
                            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), cycle, generation, currentGeneration, currentCycle, cleanupEpoch,
                            currentEpoch, leaseAcquired, cleaned, false, result, proofFailureReason == null ? result : proofFailureReason, errorType,
                            queueWaitMs, leaseWaitMs, cleanupElapsedMs, elapsedMs);
                    }
                }
                });
            } catch (java.util.concurrent.RejectedExecutionException ex) {
                runtime.entryProtectionCleanupRunning = false;
                runtime.nextEntryProtectionCleanupAt = System.currentTimeMillis() + 2000L;
                log.warn("开仓前保护清理任务未能提交，保留开仓门禁并等待重试 instanceId={} credentialId={} symbol={} generation={} errorType={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), generation, ex.getClass().getSimpleName());
            }
            return false;
        }
    }

    /** 清理期间排队的行情不能作为清理完成后的新信号；时间口径与既有行情新鲜度门禁一致。 */
    private boolean entryProtectionReadyForEvent(ActiveRuntime runtime, StrategyContext context) {
        if (!runtime.plugin.requiresEntryProtectionCleanup()) {
            return true;
        }
        if (!entryProtectionReady(runtime) || runtime.entryProtectionCleanupConfirmedAt == null
            || context.eventTime() == null || !context.eventTime().isAfter(runtime.entryProtectionCleanupConfirmedAt)) {
            return false;
        }
        synchronized (runtime) {
            if (!runtime.entryProtectionPostCleanupEventWaitLogged && runtime.entryProtectionCleanupConfirmedAtNanos > 0L) {
                runtime.entryProtectionPostCleanupEventWaitLogged = true;
                long waitMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - runtime.entryProtectionCleanupConfirmedAtNanos);
                log.info("保护清理后收到首个有效行情 instanceId={} credentialId={} symbol={} eventTime={} marketWaitMs={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), waitMs);
            }
        }
        return true;
    }

    /** 仅比较清理证明建立所需的本地状态；返回首个失败原因，不改变原有准入条件。 */
    static String entryProtectionProofStateFailureReason(boolean runtimeClosed, boolean positionExists, boolean pendingAction,
                                                          boolean positionFactsReady, long expectedGeneration, long currentGeneration,
                                                          String expectedCycle, String currentCycle) {
        if (runtimeClosed) return "RUNTIME_CLOSED";
        if (positionExists) return "POSITION_EXISTS";
        if (pendingAction) return "PENDING_ACTION";
        if (!positionFactsReady) return "POSITION_FACTS_NOT_READY";
        if (expectedGeneration != currentGeneration) return "GENERATION_CHANGED";
        if (!Objects.equals(expectedCycle, currentCycle)) return "CYCLE_CHANGED";
        return null;
    }

    /** 返回租约 fencing epoch 的证明失败原因。 */
    static String entryProtectionProofLeaseFailureReason(long expectedEpoch, Long currentEpoch) {
        if (currentEpoch == null) return "LEASE_EPOCH_UNAVAILABLE";
        return expectedEpoch == currentEpoch ? null : "LEASE_EPOCH_CHANGED";
    }

    /** 返回历史保护清理门禁的具体阻塞原因；仅读取本地状态，不触发 REST 或状态变更。 */
    private String entryProtectionBlockReason(ActiveRuntime runtime, StrategyContext context) {
        synchronized (runtime) {
            if (runtime.closed) {
                return "RUNTIME_CLOSED";
            }
            if (runtime.position != null) {
                return "POSITION_EXISTS";
            }
            if (runtime.hasPendingAction()) {
                return "PENDING_ACTION";
            }
            if (!runtime.positionFactsReady) {
                return "POSITION_FACTS_NOT_READY";
            }
            if (runtime.entryProtectionCleanupConfirmedAt != null) {
                if (runtime.entryProtectionCleanupProofGeneration != runtime.entryProtectionCleanupGeneration.get()) {
                    return "CLEANUP_GENERATION_CHANGED";
                }
                StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot = runtime.leaseSnapshot;
                if (!isLeaseSnapshotValid(leaseSnapshot)) {
                    return "CLEANUP_LEASE_EXPIRED";
                }
                if (runtime.entryProtectionCleanupEpoch != leaseSnapshot.epoch()) {
                    return "CLEANUP_LEASE_EPOCH_CHANGED";
                }
            }
            if (runtime.entryProtectionCleanupRunning) {
                return "CLEANUP_PENDING";
            }
            if (!runtime.entryProtectionCleanupReady) {
                return System.currentTimeMillis() < runtime.nextEntryProtectionCleanupAt
                    ? "CLEANUP_RETRY_BACKOFF" : "CLEANUP_REQUIRED";
            }
            if (runtime.entryProtectionCleanupConfirmedAt == null) {
                return "CLEANUP_CONFIRMATION_MISSING";
            }
            if (context.eventTime() == null) {
                return "EVENT_TIME_MISSING";
            }
            if (!context.eventTime().isAfter(runtime.entryProtectionCleanupConfirmedAt)) {
                return "WAITING_POST_CLEANUP_MARKET_EVENT";
            }
            return "CLEANUP_PROOF_INVALID";
        }
    }

    /** 捕获不可变决策输入并异步计算插件信号；行情回调不等待派单锁或插件执行。 */
    private void evaluateEntry(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot, StrategyMarketTelemetry decisionTelemetry) {
        if (!runtime.entryEvaluationPending.compareAndSet(false, true)) {
            return;
        }
        try {
            StrategyPlugin plugin = runtime.plugin;
            Map<String, Object> params = runtime.params;
            Map<String, Object> paramsSnapshot = java.util.Collections.unmodifiableMap(new HashMap<>(params));
            QuantStrategy strategy = runtime.strategy;
            QuantCredential credential = runtime.credential;
            QuantStrategySymbol strategySymbol = runtime.strategySymbol;
            ExchangeGateway.MarketEvent event = runtime.latestDecisionMarketEvent;
            entryEvaluationExecutor.execute(() -> {
                RLock distributedLock = null;
                boolean distributedLockAcquired = false;
                boolean dispatchLockAcquired = false;
                try {
                    Long strategySymbolId = strategySymbol == null ? null : strategySymbol.getId();
                    if (strategySymbolId != null) {
                        distributedLock = redissonClient.getLock(strategySymbolRuntimeLockKey(strategySymbolId));
                        distributedLockAcquired = distributedLock.tryLock();
                        if (!distributedLockAcquired) {
                            return;
                        }
                    }
                    dispatchLockAcquired = runtime.entryDispatchLock.tryLock();
                    if (!dispatchLockAcquired) {
                        return;
                    }
                    long strategyEvaluationStartedAt = System.nanoTime();
                    boolean entryMarketDataRequired = plugin.requiresEntryMarketData(paramsSnapshot);
                    String entryMarketDataBlockReason = entryMarketDataRequired
                        ? entryMaMarketBlockReason(credential, decisionMaSnapshot) : null;
                    EntryMarketData entryMarketData = !entryMarketDataRequired
                        ? EntryMarketData.ready(Map.of()).withTelemetry(decisionTelemetry)
                        : entryMarketDataBlockReason == null
                            ? EntryMarketData.ready(Map.of("ma5", decisionMaSnapshot.ma5(), "ma7", decisionMaSnapshot.ma7())).withTelemetry(decisionTelemetry)
                            : EntryMarketData.unavailable(entryMarketDataBlockReason).withTelemetry(decisionTelemetry);
                    // 插件只接收事件、参数和行情快照；此处不持有 Runtime 状态锁。
                    EntryEvaluation evaluation = plugin.evaluateEntry(context, paramsSnapshot, entryMarketData);
                    boolean fillProjectionReady = runtime.fillProjectionReady;
                    if (evaluation.signal().isPresent() && fillAudit != null) {
                        try {
                            fillProjectionReady = fillAudit.isPositionProjectionReady(runtime.instance);
                        } catch (RuntimeException ex) {
                            fillProjectionReady = false;
                            log.error("开仓前无法实时核实策略成交投影，拒绝派单 instanceId={} symbol={}",
                                runtime.instance.getId(), runtime.symbol.getSymbol(), ex);
                        }
                    }
                    Integer maxOpenCount = strategy.getMaxOpenCount();
                    EntryExposureSnapshot exposureSnapshot = EntryExposureSnapshot.notRequired(maxOpenCount);
                    if (evaluation.signal().isPresent() && maxOpenCount != null && maxOpenCount > 0) {
                        try {
                            Long openCount = runtimeLedgerMapper.countStrategyExposures(strategy.getId(), credential.getId());
                            if (openCount == null) {
                                throw new org.springframework.dao.DataRetrievalFailureException("无法获取策略敞口数量");
                            }
                            List<Map<String, Object>> exposures = null;
                            if (openCount >= maxOpenCount) {
                                try {
                                    exposures = runtimeLedgerMapper.findStrategyExposures(strategy.getId(), credential.getId());
                                } catch (RuntimeException ex) {
                                    log.warn("策略最大持仓占用明细查询失败 instanceId={} strategyId={} credentialId={} error={}",
                                        runtime.instance.getId(), strategy.getId(), credential.getId(), ex.getMessage());
                                }
                            }
                            exposureSnapshot = new EntryExposureSnapshot(maxOpenCount, openCount, exposures, false);
                        } catch (org.springframework.dao.DataAccessException ex) {
                            exposureSnapshot = new EntryExposureSnapshot(maxOpenCount, null, null, true);
                        }
                    }
                    Integer leverage = strategySymbol.getLeverage() == null ? strategy.getDefaultLeverage() : strategySymbol.getLeverage();
                    String marginMode = effectiveMarginMode(strategySymbol, strategy);
                    EntryAccountSnapshot accountSnapshot = EntryAccountSnapshot.notRequired(leverage, marginMode);
                    if (evaluation.signal().isPresent() && !exposureSnapshot.unavailable()
                        && (maxOpenCount == null || maxOpenCount <= 0
                            || exposureSnapshot.openCount() != null && exposureSnapshot.openCount() < maxOpenCount)) {
                        try {
                            boolean paper = "PAPER".equalsIgnoreCase(credential.getRunMode());
                            if (paper) {
                                accountSnapshot = new EntryAccountSnapshot(paperTradingService.availableBalance(credential.getId()),
                                    null, leverage, marginMode, null);
                            } else {
                                org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot = balanceCache.requireSnapshot(credential.getId());
                                BigDecimal availableBalance = openCapacityService.availableBalance(credential.getId(), balanceSnapshot);
                                preparationService.requireReady(credential.getId(), runtime.symbol.getSymbol(), leverage, marginMode);
                                accountSnapshot = new EntryAccountSnapshot(availableBalance, balanceSnapshot, leverage, marginMode, null);
                            }
                        } catch (RuntimeException ex) {
                            accountSnapshot = new EntryAccountSnapshot(null, null, leverage, marginMode, ex);
                        }
                    }
                    long exchangeOffsetMillis = evaluation.signal().isPresent()
                        ? gateway.exchangeTimeOffsetMillis(credential.getRunMode()) : 0L;
                    EntryBindingSnapshot bindingSnapshot = EntryBindingSnapshot.notRequired(strategySymbol.getId());
                    if (evaluation.signal().isPresent() && strategySymbol.getId() != null) {
                        try {
                            QuantStrategySymbol latestBinding = strategySymbolMapper.selectById(strategySymbol.getId());
                            bindingSnapshot = new EntryBindingSnapshot(strategySymbol.getId(), true, latestBinding != null,
                                latestBinding != null && !Boolean.FALSE.equals(latestBinding.getRuntimeEnabled()), null);
                        } catch (RuntimeException ex) {
                            bindingSnapshot = new EntryBindingSnapshot(strategySymbol.getId(), true, false, false, ex);
                        }
                    }
                    boolean closedReservationCleanupRequired;
                    synchronized (runtime) {
                        closedReservationCleanupRequired = runtime.state != null && "CLOSED".equals(runtime.state.getStatus())
                            && !runtime.hasPendingAction();
                    }
                    RuntimeException closedReservationCleanupFailure = null;
                    if (closedReservationCleanupRequired) {
                        try {
                            executionService.releaseClosedOpenReservationsForRuntime(credential.getId(), runtime.instance.getId(),
                                runtime.symbol.getSymbol(), credential.getRunMode());
                        } catch (RuntimeException ex) {
                            closedReservationCleanupFailure = ex;
                        }
                    }
                    synchronized (runtime) {
                        if (runtime.closed || runtime.latestDecisionMarketEvent != event || runtime.params != params
                            || runtime.plugin != plugin || runtime.strategy != strategy || runtime.credential != credential
                            || runtime.strategySymbol != strategySymbol) {
                            return;
                        }
                        if (closedReservationCleanupFailure != null) {
                            logEntryDecision(runtime, context, "CLOSED_RESERVATION_UNAVAILABLE",
                                org.dromara.quant.decision.TradeDecisionLogService.safeReason(closedReservationCleanupFailure));
                            log.warn("策略开仓等待历史预留核实 instanceId={} symbol={} reason={}",
                                runtime.instance.getId(), runtime.symbol.getSymbol(), closedReservationCleanupFailure.getMessage());
                            return;
                        }
                        if (!Objects.equals(runtime.strategy.getMaxOpenCount(), exposureSnapshot.maxOpenCount())
                            || !Objects.equals(runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage(), accountSnapshot.leverage())
                            || !Objects.equals(effectiveMarginMode(runtime), accountSnapshot.marginMode())) {
                            return;
                        }
                        evaluateEntryLocked(runtime, context, decisionMaSnapshot, decisionTelemetry, evaluation, strategyEvaluationStartedAt,
                            fillProjectionReady, exposureSnapshot, accountSnapshot, bindingSnapshot, exchangeOffsetMillis);
                    }
                } catch (RuntimeException ex) {
                    log.warn("策略插件开仓信号计算或派单任务失败 instanceId={} symbol={} errorType={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName(), ex);
                } finally {
                    try {
                        if (dispatchLockAcquired) {
                            runtime.entryDispatchLock.unlock();
                        }
                    } catch (RuntimeException ex) {
                        log.warn("策略开仓本地派单锁释放失败 instanceId={} symbol={} errorType={}",
                            runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName(), ex);
                    }
                    try {
                        if (distributedLockAcquired && distributedLock != null && distributedLock.isHeldByCurrentThread()) {
                            distributedLock.unlock();
                        }
                    } catch (RuntimeException ex) {
                        log.warn("策略开仓分布式派单锁释放失败 instanceId={} symbol={} errorType={}",
                            runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName(), ex);
                    }
                    runtime.entryEvaluationPending.set(false);
                    synchronized (runtime) {
                        ExchangeGateway.MarketEvent latestEvent = runtime.latestDecisionMarketEvent;
                        if (!runtime.closed && latestEvent != null && latestEvent != event
                            && marketEventFreshnessFailure(runtime, latestEvent) == null) {
                            try {
                                // 事件已在行情入口更新过 Runtime 状态；只重跑决策，不重复消费/回写旧事件。
                                evaluate(runtime, latestEvent, System.nanoTime(), -1L, -1L);
                            } catch (RuntimeException ex) {
                                log.warn("最新行情事件补充开仓评估失败 instanceId={} symbol={} errorType={}",
                                    runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName(), ex);
                            }
                        }
                    }
                }
            });
        } catch (RuntimeException ex) {
            runtime.entryEvaluationPending.set(false);
            log.warn("策略插件开仓信号计算任务无法提交 instanceId={} symbol={} errorType={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName(), ex);
        }
    }

    /**
     * 容量等待状态下，将只读容量事务移出 Runtime 监视器。
     * 完成后重新取得与常规派单相同顺序的分布式锁和本地派单锁，并复核原始决策输入。
     */
    private void scheduleEntryCapacityRecheck(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                              StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                              EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                              EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis,
                                              BigDecimal quantity, int leverage, EntrySignal signal) {
        ExchangeGateway.MarketEvent event = runtime.latestDecisionMarketEvent;
        StrategyPlugin plugin = runtime.plugin;
        Map<String, Object> params = runtime.params;
        QuantStrategy strategy = runtime.strategy;
        QuantCredential credential = runtime.credential;
        QuantStrategySymbol strategySymbol = runtime.strategySymbol;
        try {
            entryEvaluationExecutor.execute(() -> {
                RLock distributedLock = null;
                boolean distributedLockAcquired = false;
                boolean dispatchLockAcquired = false;
                try {
                    executionService.requireOpenCapacityForRuntime(credential.getId(), strategy.getId(), runtime.instance.getId(),
                        runtime.symbol.getSymbol(), signal.direction() == EntrySignal.Direction.LONG ? "BUY" : "SELL",
                        quantity, context.currentPrice(), leverage, accountSnapshot.marginMode(), credential.getRunMode(),
                        accountSnapshot.balanceSnapshot());

                    Long strategySymbolId = strategySymbol == null ? null : strategySymbol.getId();
                    if (strategySymbolId != null) {
                        distributedLock = redissonClient.getLock(strategySymbolRuntimeLockKey(strategySymbolId));
                        distributedLock.lock();
                        distributedLockAcquired = true;
                    }
                    runtime.entryDispatchLock.lock();
                    dispatchLockAcquired = true;
                    synchronized (runtime) {
                        if (runtime.closed || runtime.latestDecisionMarketEvent != event || runtime.params != params
                            || runtime.plugin != plugin || runtime.strategy != strategy || runtime.credential != credential
                            || runtime.strategySymbol != strategySymbol) {
                            runtime.entryRetryGate.capacityCheckFailed();
                            return;
                        }
                        if (!Objects.equals(runtime.strategy.getMaxOpenCount(), exposureSnapshot.maxOpenCount())
                            || !Objects.equals(runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage(),
                                accountSnapshot.leverage())
                            || !Objects.equals(effectiveMarginMode(runtime), accountSnapshot.marginMode())) {
                            runtime.entryRetryGate.capacityCheckFailed();
                            return;
                        }
                        runtime.entryRetryGate.capacityCheckSucceeded();
                        evaluateEntryLocked(runtime, context, decisionMaSnapshot, decisionTelemetry, evaluation, strategyEvaluationStartedAt,
                            fillProjectionReady, exposureSnapshot, accountSnapshot, bindingSnapshot, exchangeOffsetMillis);
                    }
                } catch (RuntimeException ex) {
                    runtime.entryRetryGate.capacityCheckFailed();
                    log.warn("开仓容量锁外复核失败 instanceId={} symbol={} errorType={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName(), ex);
                } finally {
                    if (dispatchLockAcquired) {
                        runtime.entryDispatchLock.unlock();
                    }
                    if (distributedLockAcquired && distributedLock != null && distributedLock.isHeldByCurrentThread()) {
                        distributedLock.unlock();
                    }
                }
            });
        } catch (RuntimeException ex) {
            runtime.entryRetryGate.capacityCheckFailed();
            log.warn("开仓容量复核任务无法提交 instanceId={} symbol={} errorType={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName(), ex);
        }
    }

    /** 开仓准入与派单仍由 Runtime 锁和派单锁保护；插件信号已在锁外计算。 */
    private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()), decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = exposureSnapshot.maxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            if (exposureSnapshot.unavailable()) {
                // 持仓事实不可读时必须停止本次开仓，不能因数据库暂时不可读而放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = exposureSnapshot.maxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            if (exposureSnapshot.unavailable()) {
                // 持仓事实不可读时必须停止本次开仓，不能因数据库暂时不可读而放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行");
                log.warn("策略开仓跳过：最大持仓数查询失败 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
                return;
            }
            Long openCount = exposureSnapshot.openCount();
            if (openCount != null && openCount >= maxOpenCount) {
                List<Map<String, Object>> exposures = exposureSnapshot.exposures();
                String reason = "达到策略最大持仓数" + (exposures == null ? "；占用持仓明细查询失败" : formatStrategyExposureDetails(exposures));
                logEntryDecision(runtime, context, "MAX_POSITIONS", reason, decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = exposureSnapshot.maxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            if (exposureSnapshot.unavailable()) {
                // 持仓事实不可读时必须停止本次开仓，不能因数据库暂时不可读而放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行");
                log.warn("策略开仓跳过：最大持仓数查询失败 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
                return;
            }
            Long openCount = exposureSnapshot.openCount();
            if (openCount != null && openCount >= maxOpenCount) {
                List<Map<String, Object>> exposures = exposureSnapshot.exposures();
                String reason = "达到策略最大持仓数" + (exposures == null ? "；占用持仓明细查询失败" : formatStrategyExposureDetails(exposures));
                logEntryDecision(runtime, context, "MAX_POSITIONS", reason);
                log.warn("策略开仓跳过：达到最大持仓数 instanceId={} symbol={} openCount={} maxOpenCount={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), openCount, maxOpenCount, reason);
                logExposureDiagnostic(runtime, openCount, maxOpenCount, exposures);
                return;
            }
        }

        boolean paper = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        BigDecimal availableBalance = accountSnapshot.availableBalance();
        org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot = accountSnapshot.balanceSnapshot();
        if (accountSnapshot.failure() != null) {
            RuntimeException ex = accountSnapshot.failure();
            logEntryDecision(runtime, context, "ACCOUNT_NOT_READY", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex), decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = exposureSnapshot.maxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            if (exposureSnapshot.unavailable()) {
                // 持仓事实不可读时必须停止本次开仓，不能因数据库暂时不可读而放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行");
                log.warn("策略开仓跳过：最大持仓数查询失败 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
                return;
            }
            Long openCount = exposureSnapshot.openCount();
            if (openCount != null && openCount >= maxOpenCount) {
                List<Map<String, Object>> exposures = exposureSnapshot.exposures();
                String reason = "达到策略最大持仓数" + (exposures == null ? "；占用持仓明细查询失败" : formatStrategyExposureDetails(exposures));
                logEntryDecision(runtime, context, "MAX_POSITIONS", reason);
                log.warn("策略开仓跳过：达到最大持仓数 instanceId={} symbol={} openCount={} maxOpenCount={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), openCount, maxOpenCount, reason);
                logExposureDiagnostic(runtime, openCount, maxOpenCount, exposures);
                return;
            }
        }

        boolean paper = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        BigDecimal availableBalance = accountSnapshot.availableBalance();
        org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot = accountSnapshot.balanceSnapshot();
        if (accountSnapshot.failure() != null) {
            RuntimeException ex = accountSnapshot.failure();
            logEntryDecision(runtime, context, "ACCOUNT_NOT_READY", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            log.debug("策略开仓等待账户余额或交易设置校准 instanceId={} symbol={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
            if (ex instanceof LiveTradingGate.LiveTradingBlockedException) {
                notifyPreparationBlocked(runtime, ex.getMessage());
            }
            return;
        }
        if (availableBalance == null || availableBalance.signum() <= 0) {
            logEntryDecision(runtime, context, "INSUFFICIENT_BALANCE", "可用余额不足", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = exposureSnapshot.maxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            if (exposureSnapshot.unavailable()) {
                // 持仓事实不可读时必须停止本次开仓，不能因数据库暂时不可读而放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行");
                log.warn("策略开仓跳过：最大持仓数查询失败 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
                return;
            }
            Long openCount = exposureSnapshot.openCount();
            if (openCount != null && openCount >= maxOpenCount) {
                List<Map<String, Object>> exposures = exposureSnapshot.exposures();
                String reason = "达到策略最大持仓数" + (exposures == null ? "；占用持仓明细查询失败" : formatStrategyExposureDetails(exposures));
                logEntryDecision(runtime, context, "MAX_POSITIONS", reason);
                log.warn("策略开仓跳过：达到最大持仓数 instanceId={} symbol={} openCount={} maxOpenCount={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), openCount, maxOpenCount, reason);
                logExposureDiagnostic(runtime, openCount, maxOpenCount, exposures);
                return;
            }
        }

        boolean paper = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        BigDecimal availableBalance = accountSnapshot.availableBalance();
        org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot = accountSnapshot.balanceSnapshot();
        if (accountSnapshot.failure() != null) {
            RuntimeException ex = accountSnapshot.failure();
            logEntryDecision(runtime, context, "ACCOUNT_NOT_READY", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            log.debug("策略开仓等待账户余额或交易设置校准 instanceId={} symbol={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
            if (ex instanceof LiveTradingGate.LiveTradingBlockedException) {
                notifyPreparationBlocked(runtime, ex.getMessage());
            }
            return;
        }
        if (availableBalance == null || availableBalance.signum() <= 0) {
            logEntryDecision(runtime, context, "INSUFFICIENT_BALANCE", "可用余额不足");
            log.debug("策略开仓跳过：可用余额不足 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        BigDecimal targetMargin = availableBalance.multiply(openRatio);
        BigDecimal targetNotional = targetMargin.multiply(BigDecimal.valueOf(leverage));
        BigDecimal quantity = targetNotional.divide(context.currentPrice(), 16, RoundingMode.DOWN);
        if (quantity.signum() <= 0) {
            logEntryDecision(runtime, context, "ZERO_QUANTITY", "下单数量为零", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = exposureSnapshot.maxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            if (exposureSnapshot.unavailable()) {
                // 持仓事实不可读时必须停止本次开仓，不能因数据库暂时不可读而放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行");
                log.warn("策略开仓跳过：最大持仓数查询失败 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
                return;
            }
            Long openCount = exposureSnapshot.openCount();
            if (openCount != null && openCount >= maxOpenCount) {
                List<Map<String, Object>> exposures = exposureSnapshot.exposures();
                String reason = "达到策略最大持仓数" + (exposures == null ? "；占用持仓明细查询失败" : formatStrategyExposureDetails(exposures));
                logEntryDecision(runtime, context, "MAX_POSITIONS", reason);
                log.warn("策略开仓跳过：达到最大持仓数 instanceId={} symbol={} openCount={} maxOpenCount={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), openCount, maxOpenCount, reason);
                logExposureDiagnostic(runtime, openCount, maxOpenCount, exposures);
                return;
            }
        }

        boolean paper = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        BigDecimal availableBalance = accountSnapshot.availableBalance();
        org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot = accountSnapshot.balanceSnapshot();
        if (accountSnapshot.failure() != null) {
            RuntimeException ex = accountSnapshot.failure();
            logEntryDecision(runtime, context, "ACCOUNT_NOT_READY", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            log.debug("策略开仓等待账户余额或交易设置校准 instanceId={} symbol={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
            if (ex instanceof LiveTradingGate.LiveTradingBlockedException) {
                notifyPreparationBlocked(runtime, ex.getMessage());
            }
            return;
        }
        if (availableBalance == null || availableBalance.signum() <= 0) {
            logEntryDecision(runtime, context, "INSUFFICIENT_BALANCE", "可用余额不足");
            log.debug("策略开仓跳过：可用余额不足 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        BigDecimal targetMargin = availableBalance.multiply(openRatio);
        BigDecimal targetNotional = targetMargin.multiply(BigDecimal.valueOf(leverage));
        BigDecimal quantity = targetNotional.divide(context.currentPrice(), 16, RoundingMode.DOWN);
        if (quantity.signum() <= 0) {
            logEntryDecision(runtime, context, "ZERO_QUANTITY", "下单数量为零");
            log.debug("策略开仓跳过：下单数量为零 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }
        if (runtime.protectionRule != null) {
            BigDecimal firstCloseQuantity = null;
            try {
                quantity = org.dromara.quant.exchange.QuantityNormalizer.quantity(quantity, runtime.protectionRule, "MARKET");
                BigDecimal firstCloseRate = runtime.plugin.initialTakeProfitQuantityRate(runtime.params);
                if (firstCloseRate != null) {
                    firstCloseQuantity = quantity.multiply(firstCloseRate);
                    org.dromara.quant.exchange.QuantityNormalizer.quantity(firstCloseQuantity, runtime.protectionRule, "MARKET");
                }
            } catch (IllegalArgumentException ex) {
                String reason = "开仓或首次止盈数量不满足交易规则：" + ex.getMessage();
                logEntryDecision(runtime, context, "PROTECTION_QUANTITY_INVALID", reason + "；计划开仓数量=" + quantity.toPlainString()
                    + "；首次止盈计划数量=" + (firstCloseQuantity == null ? "N/A" : firstCloseQuantity.toPlainString()), decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = exposureSnapshot.maxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            if (exposureSnapshot.unavailable()) {
                // 持仓事实不可读时必须停止本次开仓，不能因数据库暂时不可读而放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行");
                log.warn("策略开仓跳过：最大持仓数查询失败 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
                return;
            }
            Long openCount = exposureSnapshot.openCount();
            if (openCount != null && openCount >= maxOpenCount) {
                List<Map<String, Object>> exposures = exposureSnapshot.exposures();
                String reason = "达到策略最大持仓数" + (exposures == null ? "；占用持仓明细查询失败" : formatStrategyExposureDetails(exposures));
                logEntryDecision(runtime, context, "MAX_POSITIONS", reason);
                log.warn("策略开仓跳过：达到最大持仓数 instanceId={} symbol={} openCount={} maxOpenCount={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), openCount, maxOpenCount, reason);
                logExposureDiagnostic(runtime, openCount, maxOpenCount, exposures);
                return;
            }
        }

        boolean paper = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        BigDecimal availableBalance = accountSnapshot.availableBalance();
        org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot = accountSnapshot.balanceSnapshot();
        if (accountSnapshot.failure() != null) {
            RuntimeException ex = accountSnapshot.failure();
            logEntryDecision(runtime, context, "ACCOUNT_NOT_READY", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            log.debug("策略开仓等待账户余额或交易设置校准 instanceId={} symbol={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
            if (ex instanceof LiveTradingGate.LiveTradingBlockedException) {
                notifyPreparationBlocked(runtime, ex.getMessage());
            }
            return;
        }
        if (availableBalance == null || availableBalance.signum() <= 0) {
            logEntryDecision(runtime, context, "INSUFFICIENT_BALANCE", "可用余额不足");
            log.debug("策略开仓跳过：可用余额不足 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        BigDecimal targetMargin = availableBalance.multiply(openRatio);
        BigDecimal targetNotional = targetMargin.multiply(BigDecimal.valueOf(leverage));
        BigDecimal quantity = targetNotional.divide(context.currentPrice(), 16, RoundingMode.DOWN);
        if (quantity.signum() <= 0) {
            logEntryDecision(runtime, context, "ZERO_QUANTITY", "下单数量为零");
            log.debug("策略开仓跳过：下单数量为零 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }
        if (runtime.protectionRule != null) {
            BigDecimal firstCloseQuantity = null;
            try {
                quantity = org.dromara.quant.exchange.QuantityNormalizer.quantity(quantity, runtime.protectionRule, "MARKET");
                BigDecimal firstCloseRate = runtime.plugin.initialTakeProfitQuantityRate(runtime.params);
                if (firstCloseRate != null) {
                    firstCloseQuantity = quantity.multiply(firstCloseRate);
                    org.dromara.quant.exchange.QuantityNormalizer.quantity(firstCloseQuantity, runtime.protectionRule, "MARKET");
                }
            } catch (IllegalArgumentException ex) {
                String reason = "开仓或首次止盈数量不满足交易规则：" + ex.getMessage();
                logEntryDecision(runtime, context, "PROTECTION_QUANTITY_INVALID", reason + "；计划开仓数量=" + quantity.toPlainString()
                    + "；首次止盈计划数量=" + (firstCloseQuantity == null ? "N/A" : firstCloseQuantity.toPlainString()));
                log.warn("策略开仓数量不符合交易所过滤器 instanceId={} symbol={} plannedQuantity={} firstCloseQuantity={} lotMaxQty={} marketMaxQty={} reason={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), quantity, firstCloseQuantity, runtime.protectionRule.maxQuantity(),
                    runtime.protectionRule.marketMaxQuantity(), ex.getMessage());
                return;
            }
        }
        BigDecimal margin = quantity.multiply(context.currentPrice()).divide(BigDecimal.valueOf(leverage), 16, RoundingMode.HALF_UP);
        if (margin.signum() <= 0) {
            logEntryDecision(runtime, context, "INVALID_MARGIN", "计算保证金非正数", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = exposureSnapshot.maxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            if (exposureSnapshot.unavailable()) {
                // 持仓事实不可读时必须停止本次开仓，不能因数据库暂时不可读而放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行");
                log.warn("策略开仓跳过：最大持仓数查询失败 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
                return;
            }
            Long openCount = exposureSnapshot.openCount();
            if (openCount != null && openCount >= maxOpenCount) {
                List<Map<String, Object>> exposures = exposureSnapshot.exposures();
                String reason = "达到策略最大持仓数" + (exposures == null ? "；占用持仓明细查询失败" : formatStrategyExposureDetails(exposures));
                logEntryDecision(runtime, context, "MAX_POSITIONS", reason);
                log.warn("策略开仓跳过：达到最大持仓数 instanceId={} symbol={} openCount={} maxOpenCount={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), openCount, maxOpenCount, reason);
                logExposureDiagnostic(runtime, openCount, maxOpenCount, exposures);
                return;
            }
        }

        boolean paper = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        BigDecimal availableBalance = accountSnapshot.availableBalance();
        org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot = accountSnapshot.balanceSnapshot();
        if (accountSnapshot.failure() != null) {
            RuntimeException ex = accountSnapshot.failure();
            logEntryDecision(runtime, context, "ACCOUNT_NOT_READY", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            log.debug("策略开仓等待账户余额或交易设置校准 instanceId={} symbol={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
            if (ex instanceof LiveTradingGate.LiveTradingBlockedException) {
                notifyPreparationBlocked(runtime, ex.getMessage());
            }
            return;
        }
        if (availableBalance == null || availableBalance.signum() <= 0) {
            logEntryDecision(runtime, context, "INSUFFICIENT_BALANCE", "可用余额不足");
            log.debug("策略开仓跳过：可用余额不足 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        BigDecimal targetMargin = availableBalance.multiply(openRatio);
        BigDecimal targetNotional = targetMargin.multiply(BigDecimal.valueOf(leverage));
        BigDecimal quantity = targetNotional.divide(context.currentPrice(), 16, RoundingMode.DOWN);
        if (quantity.signum() <= 0) {
            logEntryDecision(runtime, context, "ZERO_QUANTITY", "下单数量为零");
            log.debug("策略开仓跳过：下单数量为零 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }
        if (runtime.protectionRule != null) {
            BigDecimal firstCloseQuantity = null;
            try {
                quantity = org.dromara.quant.exchange.QuantityNormalizer.quantity(quantity, runtime.protectionRule, "MARKET");
                BigDecimal firstCloseRate = runtime.plugin.initialTakeProfitQuantityRate(runtime.params);
                if (firstCloseRate != null) {
                    firstCloseQuantity = quantity.multiply(firstCloseRate);
                    org.dromara.quant.exchange.QuantityNormalizer.quantity(firstCloseQuantity, runtime.protectionRule, "MARKET");
                }
            } catch (IllegalArgumentException ex) {
                String reason = "开仓或首次止盈数量不满足交易规则：" + ex.getMessage();
                logEntryDecision(runtime, context, "PROTECTION_QUANTITY_INVALID", reason + "；计划开仓数量=" + quantity.toPlainString()
                    + "；首次止盈计划数量=" + (firstCloseQuantity == null ? "N/A" : firstCloseQuantity.toPlainString()));
                log.warn("策略开仓数量不符合交易所过滤器 instanceId={} symbol={} plannedQuantity={} firstCloseQuantity={} lotMaxQty={} marketMaxQty={} reason={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), quantity, firstCloseQuantity, runtime.protectionRule.maxQuantity(),
                    runtime.protectionRule.marketMaxQuantity(), ex.getMessage());
                return;
            }
        }
        BigDecimal margin = quantity.multiply(context.currentPrice()).divide(BigDecimal.valueOf(leverage), 16, RoundingMode.HALF_UP);
        if (margin.signum() <= 0) {
            logEntryDecision(runtime, context, "INVALID_MARGIN", "计算保证金非正数");
            log.warn("策略开仓跳过：计算保证金非正数 instanceId={} symbol={} margin={} quantity={} currentPrice={} leverage={}", runtime.instance.getId(), runtime.symbol.getSymbol(), margin,
             quantity, context.currentPrice(), leverage);
            return;
        }
        BigDecimal retryQuantity = quantity;
        long retryCheckAt = System.currentTimeMillis();
        if (runtime.entryRetryGate.beginCapacityCheck(retryCheckAt)) {
            scheduleEntryCapacityRecheck(runtime, context, decisionMaSnapshot, decisionTelemetry, evaluation, strategyEvaluationStartedAt, fillProjectionReady,
                exposureSnapshot, accountSnapshot, bindingSnapshot, exchangeOffsetMillis, retryQuantity, leverage, signal.get());
            return;
        }
        try {
            if (!runtime.entryRetryGate.allow(retryCheckAt, () -> executionService.requireOpenCapacityForRuntime(runtime.credential.getId(),
             runtime.strategy.getId(), runtime.instance.getId(), runtime.symbol.getSymbol(), signal.get().direction() == EntrySignal.Direction.LONG ? "BUY" : "SELL",
        retryQuantity, context.currentPrice(), leverage, accountSnapshot.marginMode(), runtime.credential.getRunMode(), balanceSnapshot))) {
                return;
            }
        } catch (RuntimeException ex) {
            logEntryDecision(runtime, context, "RETRY_STATE_UNAVAILABLE", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex), decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = exposureSnapshot.maxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            if (exposureSnapshot.unavailable()) {
                // 持仓事实不可读时必须停止本次开仓，不能因数据库暂时不可读而放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行");
                log.warn("策略开仓跳过：最大持仓数查询失败 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
                return;
            }
            Long openCount = exposureSnapshot.openCount();
            if (openCount != null && openCount >= maxOpenCount) {
                List<Map<String, Object>> exposures = exposureSnapshot.exposures();
                String reason = "达到策略最大持仓数" + (exposures == null ? "；占用持仓明细查询失败" : formatStrategyExposureDetails(exposures));
                logEntryDecision(runtime, context, "MAX_POSITIONS", reason);
                log.warn("策略开仓跳过：达到最大持仓数 instanceId={} symbol={} openCount={} maxOpenCount={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), openCount, maxOpenCount, reason);
                logExposureDiagnostic(runtime, openCount, maxOpenCount, exposures);
                return;
            }
        }

        boolean paper = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        BigDecimal availableBalance = accountSnapshot.availableBalance();
        org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot = accountSnapshot.balanceSnapshot();
        if (accountSnapshot.failure() != null) {
            RuntimeException ex = accountSnapshot.failure();
            logEntryDecision(runtime, context, "ACCOUNT_NOT_READY", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            log.debug("策略开仓等待账户余额或交易设置校准 instanceId={} symbol={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
            if (ex instanceof LiveTradingGate.LiveTradingBlockedException) {
                notifyPreparationBlocked(runtime, ex.getMessage());
            }
            return;
        }
        if (availableBalance == null || availableBalance.signum() <= 0) {
            logEntryDecision(runtime, context, "INSUFFICIENT_BALANCE", "可用余额不足");
            log.debug("策略开仓跳过：可用余额不足 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        BigDecimal targetMargin = availableBalance.multiply(openRatio);
        BigDecimal targetNotional = targetMargin.multiply(BigDecimal.valueOf(leverage));
        BigDecimal quantity = targetNotional.divide(context.currentPrice(), 16, RoundingMode.DOWN);
        if (quantity.signum() <= 0) {
            logEntryDecision(runtime, context, "ZERO_QUANTITY", "下单数量为零");
            log.debug("策略开仓跳过：下单数量为零 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }
        if (runtime.protectionRule != null) {
            BigDecimal firstCloseQuantity = null;
            try {
                quantity = org.dromara.quant.exchange.QuantityNormalizer.quantity(quantity, runtime.protectionRule, "MARKET");
                BigDecimal firstCloseRate = runtime.plugin.initialTakeProfitQuantityRate(runtime.params);
                if (firstCloseRate != null) {
                    firstCloseQuantity = quantity.multiply(firstCloseRate);
                    org.dromara.quant.exchange.QuantityNormalizer.quantity(firstCloseQuantity, runtime.protectionRule, "MARKET");
                }
            } catch (IllegalArgumentException ex) {
                String reason = "开仓或首次止盈数量不满足交易规则：" + ex.getMessage();
                logEntryDecision(runtime, context, "PROTECTION_QUANTITY_INVALID", reason + "；计划开仓数量=" + quantity.toPlainString()
                    + "；首次止盈计划数量=" + (firstCloseQuantity == null ? "N/A" : firstCloseQuantity.toPlainString()));
                log.warn("策略开仓数量不符合交易所过滤器 instanceId={} symbol={} plannedQuantity={} firstCloseQuantity={} lotMaxQty={} marketMaxQty={} reason={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), quantity, firstCloseQuantity, runtime.protectionRule.maxQuantity(),
                    runtime.protectionRule.marketMaxQuantity(), ex.getMessage());
                return;
            }
        }
        BigDecimal margin = quantity.multiply(context.currentPrice()).divide(BigDecimal.valueOf(leverage), 16, RoundingMode.HALF_UP);
        if (margin.signum() <= 0) {
            logEntryDecision(runtime, context, "INVALID_MARGIN", "计算保证金非正数");
            log.warn("策略开仓跳过：计算保证金非正数 instanceId={} symbol={} margin={} quantity={} currentPrice={} leverage={}", runtime.instance.getId(), runtime.symbol.getSymbol(), margin,
             quantity, context.currentPrice(), leverage);
            return;
        }
        BigDecimal retryQuantity = quantity;
        long retryCheckAt = System.currentTimeMillis();
        if (runtime.entryRetryGate.beginCapacityCheck(retryCheckAt)) {
            scheduleEntryCapacityRecheck(runtime, context, decisionMaSnapshot, decisionTelemetry, evaluation, strategyEvaluationStartedAt, fillProjectionReady,
                exposureSnapshot, accountSnapshot, bindingSnapshot, exchangeOffsetMillis, retryQuantity, leverage, signal.get());
            return;
        }
        try {
            if (!runtime.entryRetryGate.allow(retryCheckAt, () -> executionService.requireOpenCapacityForRuntime(runtime.credential.getId(),
             runtime.strategy.getId(), runtime.instance.getId(), runtime.symbol.getSymbol(), signal.get().direction() == EntrySignal.Direction.LONG ? "BUY" : "SELL",
        retryQuantity, context.currentPrice(), leverage, accountSnapshot.marginMode(), runtime.credential.getRunMode(), balanceSnapshot))) {
                return;
            }
        } catch (RuntimeException ex) {
            logEntryDecision(runtime, context, "RETRY_STATE_UNAVAILABLE", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            return;
        }

        // 资金与风控准入后再次验证原始行情时间，禁止按过期点位追单。
        Instant exchangeNow = Instant.now().plusMillis(exchangeOffsetMillis);
        if (!runtime.marketHealthy || !runtime.marketStreamReady || !org.dromara.quant.market.MarketEventFreshness.isExchangeTimeFresh(context.eventTime(), exchangeNow,
            properties.getMarket().getMaxEventAgeMillis())) {
            logEntryDecision(runtime, context, "STALE_AFTER_ADMISSION", "资金准入后行情不可用或事件已过期", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = exposureSnapshot.maxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            if (exposureSnapshot.unavailable()) {
                // 持仓事实不可读时必须停止本次开仓，不能因数据库暂时不可读而放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行");
                log.warn("策略开仓跳过：最大持仓数查询失败 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
                return;
            }
            Long openCount = exposureSnapshot.openCount();
            if (openCount != null && openCount >= maxOpenCount) {
                List<Map<String, Object>> exposures = exposureSnapshot.exposures();
                String reason = "达到策略最大持仓数" + (exposures == null ? "；占用持仓明细查询失败" : formatStrategyExposureDetails(exposures));
                logEntryDecision(runtime, context, "MAX_POSITIONS", reason);
                log.warn("策略开仓跳过：达到最大持仓数 instanceId={} symbol={} openCount={} maxOpenCount={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), openCount, maxOpenCount, reason);
                logExposureDiagnostic(runtime, openCount, maxOpenCount, exposures);
                return;
            }
        }

        boolean paper = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        BigDecimal availableBalance = accountSnapshot.availableBalance();
        org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot = accountSnapshot.balanceSnapshot();
        if (accountSnapshot.failure() != null) {
            RuntimeException ex = accountSnapshot.failure();
            logEntryDecision(runtime, context, "ACCOUNT_NOT_READY", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            log.debug("策略开仓等待账户余额或交易设置校准 instanceId={} symbol={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
            if (ex instanceof LiveTradingGate.LiveTradingBlockedException) {
                notifyPreparationBlocked(runtime, ex.getMessage());
            }
            return;
        }
        if (availableBalance == null || availableBalance.signum() <= 0) {
            logEntryDecision(runtime, context, "INSUFFICIENT_BALANCE", "可用余额不足");
            log.debug("策略开仓跳过：可用余额不足 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        BigDecimal targetMargin = availableBalance.multiply(openRatio);
        BigDecimal targetNotional = targetMargin.multiply(BigDecimal.valueOf(leverage));
        BigDecimal quantity = targetNotional.divide(context.currentPrice(), 16, RoundingMode.DOWN);
        if (quantity.signum() <= 0) {
            logEntryDecision(runtime, context, "ZERO_QUANTITY", "下单数量为零");
            log.debug("策略开仓跳过：下单数量为零 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }
        if (runtime.protectionRule != null) {
            BigDecimal firstCloseQuantity = null;
            try {
                quantity = org.dromara.quant.exchange.QuantityNormalizer.quantity(quantity, runtime.protectionRule, "MARKET");
                BigDecimal firstCloseRate = runtime.plugin.initialTakeProfitQuantityRate(runtime.params);
                if (firstCloseRate != null) {
                    firstCloseQuantity = quantity.multiply(firstCloseRate);
                    org.dromara.quant.exchange.QuantityNormalizer.quantity(firstCloseQuantity, runtime.protectionRule, "MARKET");
                }
            } catch (IllegalArgumentException ex) {
                String reason = "开仓或首次止盈数量不满足交易规则：" + ex.getMessage();
                logEntryDecision(runtime, context, "PROTECTION_QUANTITY_INVALID", reason + "；计划开仓数量=" + quantity.toPlainString()
                    + "；首次止盈计划数量=" + (firstCloseQuantity == null ? "N/A" : firstCloseQuantity.toPlainString()));
                log.warn("策略开仓数量不符合交易所过滤器 instanceId={} symbol={} plannedQuantity={} firstCloseQuantity={} lotMaxQty={} marketMaxQty={} reason={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), quantity, firstCloseQuantity, runtime.protectionRule.maxQuantity(),
                    runtime.protectionRule.marketMaxQuantity(), ex.getMessage());
                return;
            }
        }
        BigDecimal margin = quantity.multiply(context.currentPrice()).divide(BigDecimal.valueOf(leverage), 16, RoundingMode.HALF_UP);
        if (margin.signum() <= 0) {
            logEntryDecision(runtime, context, "INVALID_MARGIN", "计算保证金非正数");
            log.warn("策略开仓跳过：计算保证金非正数 instanceId={} symbol={} margin={} quantity={} currentPrice={} leverage={}", runtime.instance.getId(), runtime.symbol.getSymbol(), margin,
             quantity, context.currentPrice(), leverage);
            return;
        }
        BigDecimal retryQuantity = quantity;
        long retryCheckAt = System.currentTimeMillis();
        if (runtime.entryRetryGate.beginCapacityCheck(retryCheckAt)) {
            scheduleEntryCapacityRecheck(runtime, context, decisionMaSnapshot, decisionTelemetry, evaluation, strategyEvaluationStartedAt, fillProjectionReady,
                exposureSnapshot, accountSnapshot, bindingSnapshot, exchangeOffsetMillis, retryQuantity, leverage, signal.get());
            return;
        }
        try {
            if (!runtime.entryRetryGate.allow(retryCheckAt, () -> executionService.requireOpenCapacityForRuntime(runtime.credential.getId(),
             runtime.strategy.getId(), runtime.instance.getId(), runtime.symbol.getSymbol(), signal.get().direction() == EntrySignal.Direction.LONG ? "BUY" : "SELL",
        retryQuantity, context.currentPrice(), leverage, accountSnapshot.marginMode(), runtime.credential.getRunMode(), balanceSnapshot))) {
                return;
            }
        } catch (RuntimeException ex) {
            logEntryDecision(runtime, context, "RETRY_STATE_UNAVAILABLE", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            return;
        }

        // 资金与风控准入后再次验证原始行情时间，禁止按过期点位追单。
        Instant exchangeNow = Instant.now().plusMillis(exchangeOffsetMillis);
        if (!runtime.marketHealthy || !runtime.marketStreamReady || !org.dromara.quant.market.MarketEventFreshness.isExchangeTimeFresh(context.eventTime(), exchangeNow,
            properties.getMarket().getMaxEventAgeMillis())) {
            logEntryDecision(runtime, context, "STALE_AFTER_ADMISSION", "资金准入后行情不可用或事件已过期");
            log.warn("策略开仓跳过：资金准入后行情不可用或事件已过期 instanceId={} symbol={} marketHealthy={} marketStreamReady={} eventTime={} maxEventAgeMillis={}", runtime.instance.getId(),
             runtime.symbol.getSymbol(), runtime.marketHealthy, runtime.marketStreamReady, context.eventTime(), Math.max(1, properties.getMarket().getMaxEventAgeMillis()));
            return;
        }
        // 准备期间的私有事件或租约转移会使清理证明失效，不能沿用旧证明开仓。
        if (!entryProtectionReadyForEvent(runtime, context)) {
            String blockReason = entryProtectionBlockReason(runtime, context);
            if (!entryProtectionGateDecisionLogged.contains(runtime.instance.getId())
                && logEntryDecision(runtime, context, "ENTRY_PROTECTION_" + blockReason, "开仓前保护清理门禁未放行：" + blockReason, decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = exposureSnapshot.maxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            if (exposureSnapshot.unavailable()) {
                // 持仓事实不可读时必须停止本次开仓，不能因数据库暂时不可读而放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行");
                log.warn("策略开仓跳过：最大持仓数查询失败 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
                return;
            }
            Long openCount = exposureSnapshot.openCount();
            if (openCount != null && openCount >= maxOpenCount) {
                List<Map<String, Object>> exposures = exposureSnapshot.exposures();
                String reason = "达到策略最大持仓数" + (exposures == null ? "；占用持仓明细查询失败" : formatStrategyExposureDetails(exposures));
                logEntryDecision(runtime, context, "MAX_POSITIONS", reason);
                log.warn("策略开仓跳过：达到最大持仓数 instanceId={} symbol={} openCount={} maxOpenCount={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), openCount, maxOpenCount, reason);
                logExposureDiagnostic(runtime, openCount, maxOpenCount, exposures);
                return;
            }
        }

        boolean paper = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        BigDecimal availableBalance = accountSnapshot.availableBalance();
        org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot = accountSnapshot.balanceSnapshot();
        if (accountSnapshot.failure() != null) {
            RuntimeException ex = accountSnapshot.failure();
            logEntryDecision(runtime, context, "ACCOUNT_NOT_READY", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            log.debug("策略开仓等待账户余额或交易设置校准 instanceId={} symbol={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
            if (ex instanceof LiveTradingGate.LiveTradingBlockedException) {
                notifyPreparationBlocked(runtime, ex.getMessage());
            }
            return;
        }
        if (availableBalance == null || availableBalance.signum() <= 0) {
            logEntryDecision(runtime, context, "INSUFFICIENT_BALANCE", "可用余额不足");
            log.debug("策略开仓跳过：可用余额不足 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        BigDecimal targetMargin = availableBalance.multiply(openRatio);
        BigDecimal targetNotional = targetMargin.multiply(BigDecimal.valueOf(leverage));
        BigDecimal quantity = targetNotional.divide(context.currentPrice(), 16, RoundingMode.DOWN);
        if (quantity.signum() <= 0) {
            logEntryDecision(runtime, context, "ZERO_QUANTITY", "下单数量为零");
            log.debug("策略开仓跳过：下单数量为零 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }
        if (runtime.protectionRule != null) {
            BigDecimal firstCloseQuantity = null;
            try {
                quantity = org.dromara.quant.exchange.QuantityNormalizer.quantity(quantity, runtime.protectionRule, "MARKET");
                BigDecimal firstCloseRate = runtime.plugin.initialTakeProfitQuantityRate(runtime.params);
                if (firstCloseRate != null) {
                    firstCloseQuantity = quantity.multiply(firstCloseRate);
                    org.dromara.quant.exchange.QuantityNormalizer.quantity(firstCloseQuantity, runtime.protectionRule, "MARKET");
                }
            } catch (IllegalArgumentException ex) {
                String reason = "开仓或首次止盈数量不满足交易规则：" + ex.getMessage();
                logEntryDecision(runtime, context, "PROTECTION_QUANTITY_INVALID", reason + "；计划开仓数量=" + quantity.toPlainString()
                    + "；首次止盈计划数量=" + (firstCloseQuantity == null ? "N/A" : firstCloseQuantity.toPlainString()));
                log.warn("策略开仓数量不符合交易所过滤器 instanceId={} symbol={} plannedQuantity={} firstCloseQuantity={} lotMaxQty={} marketMaxQty={} reason={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), quantity, firstCloseQuantity, runtime.protectionRule.maxQuantity(),
                    runtime.protectionRule.marketMaxQuantity(), ex.getMessage());
                return;
            }
        }
        BigDecimal margin = quantity.multiply(context.currentPrice()).divide(BigDecimal.valueOf(leverage), 16, RoundingMode.HALF_UP);
        if (margin.signum() <= 0) {
            logEntryDecision(runtime, context, "INVALID_MARGIN", "计算保证金非正数");
            log.warn("策略开仓跳过：计算保证金非正数 instanceId={} symbol={} margin={} quantity={} currentPrice={} leverage={}", runtime.instance.getId(), runtime.symbol.getSymbol(), margin,
             quantity, context.currentPrice(), leverage);
            return;
        }
        BigDecimal retryQuantity = quantity;
        long retryCheckAt = System.currentTimeMillis();
        if (runtime.entryRetryGate.beginCapacityCheck(retryCheckAt)) {
            scheduleEntryCapacityRecheck(runtime, context, decisionMaSnapshot, decisionTelemetry, evaluation, strategyEvaluationStartedAt, fillProjectionReady,
                exposureSnapshot, accountSnapshot, bindingSnapshot, exchangeOffsetMillis, retryQuantity, leverage, signal.get());
            return;
        }
        try {
            if (!runtime.entryRetryGate.allow(retryCheckAt, () -> executionService.requireOpenCapacityForRuntime(runtime.credential.getId(),
             runtime.strategy.getId(), runtime.instance.getId(), runtime.symbol.getSymbol(), signal.get().direction() == EntrySignal.Direction.LONG ? "BUY" : "SELL",
        retryQuantity, context.currentPrice(), leverage, accountSnapshot.marginMode(), runtime.credential.getRunMode(), balanceSnapshot))) {
                return;
            }
        } catch (RuntimeException ex) {
            logEntryDecision(runtime, context, "RETRY_STATE_UNAVAILABLE", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            return;
        }

        // 资金与风控准入后再次验证原始行情时间，禁止按过期点位追单。
        Instant exchangeNow = Instant.now().plusMillis(exchangeOffsetMillis);
        if (!runtime.marketHealthy || !runtime.marketStreamReady || !org.dromara.quant.market.MarketEventFreshness.isExchangeTimeFresh(context.eventTime(), exchangeNow,
            properties.getMarket().getMaxEventAgeMillis())) {
            logEntryDecision(runtime, context, "STALE_AFTER_ADMISSION", "资金准入后行情不可用或事件已过期");
            log.warn("策略开仓跳过：资金准入后行情不可用或事件已过期 instanceId={} symbol={} marketHealthy={} marketStreamReady={} eventTime={} maxEventAgeMillis={}", runtime.instance.getId(),
             runtime.symbol.getSymbol(), runtime.marketHealthy, runtime.marketStreamReady, context.eventTime(), Math.max(1, properties.getMarket().getMaxEventAgeMillis()));
            return;
        }
        // 准备期间的私有事件或租约转移会使清理证明失效，不能沿用旧证明开仓。
        if (!entryProtectionReadyForEvent(runtime, context)) {
            String blockReason = entryProtectionBlockReason(runtime, context);
            if (!entryProtectionGateDecisionLogged.contains(runtime.instance.getId())
                && logEntryDecision(runtime, context, "ENTRY_PROTECTION_" + blockReason, "开仓前保护清理门禁未放行：" + blockReason)) {
                // 只有策略信号本身达到记录条件时才标记，阻断期间只落一条交易日志。
                entryProtectionGateDecisionLogged.add(runtime.instance.getId());
            }
            long now = System.currentTimeMillis();
            Long nextLogAt = nextEntryProtectionGateLogAt.get(runtime.instance.getId());
            if (nextLogAt == null || now >= nextLogAt) {
                nextEntryProtectionGateLogAt.put(runtime.instance.getId(), now + 10_000L);
                StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot = runtime.leaseSnapshot;
                log.info("策略开仓被保护清理门禁拦截 instanceId={} symbol={} reason={} cleanupReady={} cleanupRunning={} cleanupGeneration={} proofGeneration={} cleanupEpoch={} leaseEpoch={} leaseValid={} cleanupConfirmedAt={} eventTime={} positionFactsReady={} hasPendingAction={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), blockReason, runtime.entryProtectionCleanupReady, runtime.entryProtectionCleanupRunning,
                    runtime.entryProtectionCleanupGeneration.get(), runtime.entryProtectionCleanupProofGeneration, runtime.entryProtectionCleanupEpoch,
                    leaseSnapshot == null ? null : leaseSnapshot.epoch(), isLeaseSnapshotValid(leaseSnapshot), runtime.entryProtectionCleanupConfirmedAt,
                    context.eventTime(), runtime.positionFactsReady, runtime.hasPendingAction());
            }
            return;
        }
        entryProtectionGateDecisionLogged.remove(runtime.instance.getId());
        long expectedEntryProtectionGeneration;
        long expectedEntryProtectionEpoch;
        boolean entryProtectionProofValid;
        synchronized (runtime) {
            StrategyRuntimeLeaseService.LeaseSnapshot proofLease = runtime.leaseSnapshot;
            entryProtectionProofValid = !runtime.plugin.requiresEntryProtectionCleanup()
                || !runtime.closed && runtime.position == null && !runtime.hasPendingAction() && runtime.positionFactsReady
                    && runtime.entryProtectionCleanupReady
                    && runtime.entryProtectionCleanupProofGeneration == runtime.entryProtectionCleanupGeneration.get()
                    && isLeaseSnapshotValid(proofLease)
                    && runtime.entryProtectionCleanupEpoch == proofLease.epoch();
            expectedEntryProtectionGeneration = runtime.entryProtectionCleanupGeneration.get();
            expectedEntryProtectionEpoch = runtime.plugin.requiresEntryProtectionCleanup() ? runtime.entryProtectionCleanupEpoch : 0L;
        }
        if (!entryProtectionProofValid) {
            logEntryDecision(runtime, context, "ENTRY_PROTECTION_PROOF_CHANGED", "开仓前保护清理证明已失效", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = exposureSnapshot.maxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            if (exposureSnapshot.unavailable()) {
                // 持仓事实不可读时必须停止本次开仓，不能因数据库暂时不可读而放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行");
                log.warn("策略开仓跳过：最大持仓数查询失败 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
                return;
            }
            Long openCount = exposureSnapshot.openCount();
            if (openCount != null && openCount >= maxOpenCount) {
                List<Map<String, Object>> exposures = exposureSnapshot.exposures();
                String reason = "达到策略最大持仓数" + (exposures == null ? "；占用持仓明细查询失败" : formatStrategyExposureDetails(exposures));
                logEntryDecision(runtime, context, "MAX_POSITIONS", reason);
                log.warn("策略开仓跳过：达到最大持仓数 instanceId={} symbol={} openCount={} maxOpenCount={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), openCount, maxOpenCount, reason);
                logExposureDiagnostic(runtime, openCount, maxOpenCount, exposures);
                return;
            }
        }

        boolean paper = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        BigDecimal availableBalance = accountSnapshot.availableBalance();
        org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot = accountSnapshot.balanceSnapshot();
        if (accountSnapshot.failure() != null) {
            RuntimeException ex = accountSnapshot.failure();
            logEntryDecision(runtime, context, "ACCOUNT_NOT_READY", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            log.debug("策略开仓等待账户余额或交易设置校准 instanceId={} symbol={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
            if (ex instanceof LiveTradingGate.LiveTradingBlockedException) {
                notifyPreparationBlocked(runtime, ex.getMessage());
            }
            return;
        }
        if (availableBalance == null || availableBalance.signum() <= 0) {
            logEntryDecision(runtime, context, "INSUFFICIENT_BALANCE", "可用余额不足");
            log.debug("策略开仓跳过：可用余额不足 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        BigDecimal targetMargin = availableBalance.multiply(openRatio);
        BigDecimal targetNotional = targetMargin.multiply(BigDecimal.valueOf(leverage));
        BigDecimal quantity = targetNotional.divide(context.currentPrice(), 16, RoundingMode.DOWN);
        if (quantity.signum() <= 0) {
            logEntryDecision(runtime, context, "ZERO_QUANTITY", "下单数量为零");
            log.debug("策略开仓跳过：下单数量为零 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }
        if (runtime.protectionRule != null) {
            BigDecimal firstCloseQuantity = null;
            try {
                quantity = org.dromara.quant.exchange.QuantityNormalizer.quantity(quantity, runtime.protectionRule, "MARKET");
                BigDecimal firstCloseRate = runtime.plugin.initialTakeProfitQuantityRate(runtime.params);
                if (firstCloseRate != null) {
                    firstCloseQuantity = quantity.multiply(firstCloseRate);
                    org.dromara.quant.exchange.QuantityNormalizer.quantity(firstCloseQuantity, runtime.protectionRule, "MARKET");
                }
            } catch (IllegalArgumentException ex) {
                String reason = "开仓或首次止盈数量不满足交易规则：" + ex.getMessage();
                logEntryDecision(runtime, context, "PROTECTION_QUANTITY_INVALID", reason + "；计划开仓数量=" + quantity.toPlainString()
                    + "；首次止盈计划数量=" + (firstCloseQuantity == null ? "N/A" : firstCloseQuantity.toPlainString()));
                log.warn("策略开仓数量不符合交易所过滤器 instanceId={} symbol={} plannedQuantity={} firstCloseQuantity={} lotMaxQty={} marketMaxQty={} reason={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), quantity, firstCloseQuantity, runtime.protectionRule.maxQuantity(),
                    runtime.protectionRule.marketMaxQuantity(), ex.getMessage());
                return;
            }
        }
        BigDecimal margin = quantity.multiply(context.currentPrice()).divide(BigDecimal.valueOf(leverage), 16, RoundingMode.HALF_UP);
        if (margin.signum() <= 0) {
            logEntryDecision(runtime, context, "INVALID_MARGIN", "计算保证金非正数");
            log.warn("策略开仓跳过：计算保证金非正数 instanceId={} symbol={} margin={} quantity={} currentPrice={} leverage={}", runtime.instance.getId(), runtime.symbol.getSymbol(), margin,
             quantity, context.currentPrice(), leverage);
            return;
        }
        BigDecimal retryQuantity = quantity;
        long retryCheckAt = System.currentTimeMillis();
        if (runtime.entryRetryGate.beginCapacityCheck(retryCheckAt)) {
            scheduleEntryCapacityRecheck(runtime, context, decisionMaSnapshot, decisionTelemetry, evaluation, strategyEvaluationStartedAt, fillProjectionReady,
                exposureSnapshot, accountSnapshot, bindingSnapshot, exchangeOffsetMillis, retryQuantity, leverage, signal.get());
            return;
        }
        try {
            if (!runtime.entryRetryGate.allow(retryCheckAt, () -> executionService.requireOpenCapacityForRuntime(runtime.credential.getId(),
             runtime.strategy.getId(), runtime.instance.getId(), runtime.symbol.getSymbol(), signal.get().direction() == EntrySignal.Direction.LONG ? "BUY" : "SELL",
        retryQuantity, context.currentPrice(), leverage, accountSnapshot.marginMode(), runtime.credential.getRunMode(), balanceSnapshot))) {
                return;
            }
        } catch (RuntimeException ex) {
            logEntryDecision(runtime, context, "RETRY_STATE_UNAVAILABLE", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            return;
        }

        // 资金与风控准入后再次验证原始行情时间，禁止按过期点位追单。
        Instant exchangeNow = Instant.now().plusMillis(exchangeOffsetMillis);
        if (!runtime.marketHealthy || !runtime.marketStreamReady || !org.dromara.quant.market.MarketEventFreshness.isExchangeTimeFresh(context.eventTime(), exchangeNow,
            properties.getMarket().getMaxEventAgeMillis())) {
            logEntryDecision(runtime, context, "STALE_AFTER_ADMISSION", "资金准入后行情不可用或事件已过期");
            log.warn("策略开仓跳过：资金准入后行情不可用或事件已过期 instanceId={} symbol={} marketHealthy={} marketStreamReady={} eventTime={} maxEventAgeMillis={}", runtime.instance.getId(),
             runtime.symbol.getSymbol(), runtime.marketHealthy, runtime.marketStreamReady, context.eventTime(), Math.max(1, properties.getMarket().getMaxEventAgeMillis()));
            return;
        }
        // 准备期间的私有事件或租约转移会使清理证明失效，不能沿用旧证明开仓。
        if (!entryProtectionReadyForEvent(runtime, context)) {
            String blockReason = entryProtectionBlockReason(runtime, context);
            if (!entryProtectionGateDecisionLogged.contains(runtime.instance.getId())
                && logEntryDecision(runtime, context, "ENTRY_PROTECTION_" + blockReason, "开仓前保护清理门禁未放行：" + blockReason)) {
                // 只有策略信号本身达到记录条件时才标记，阻断期间只落一条交易日志。
                entryProtectionGateDecisionLogged.add(runtime.instance.getId());
            }
            long now = System.currentTimeMillis();
            Long nextLogAt = nextEntryProtectionGateLogAt.get(runtime.instance.getId());
            if (nextLogAt == null || now >= nextLogAt) {
                nextEntryProtectionGateLogAt.put(runtime.instance.getId(), now + 10_000L);
                StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot = runtime.leaseSnapshot;
                log.info("策略开仓被保护清理门禁拦截 instanceId={} symbol={} reason={} cleanupReady={} cleanupRunning={} cleanupGeneration={} proofGeneration={} cleanupEpoch={} leaseEpoch={} leaseValid={} cleanupConfirmedAt={} eventTime={} positionFactsReady={} hasPendingAction={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), blockReason, runtime.entryProtectionCleanupReady, runtime.entryProtectionCleanupRunning,
                    runtime.entryProtectionCleanupGeneration.get(), runtime.entryProtectionCleanupProofGeneration, runtime.entryProtectionCleanupEpoch,
                    leaseSnapshot == null ? null : leaseSnapshot.epoch(), isLeaseSnapshotValid(leaseSnapshot), runtime.entryProtectionCleanupConfirmedAt,
                    context.eventTime(), runtime.positionFactsReady, runtime.hasPendingAction());
            }
            return;
        }
        entryProtectionGateDecisionLogged.remove(runtime.instance.getId());
        long expectedEntryProtectionGeneration;
        long expectedEntryProtectionEpoch;
        boolean entryProtectionProofValid;
        synchronized (runtime) {
            StrategyRuntimeLeaseService.LeaseSnapshot proofLease = runtime.leaseSnapshot;
            entryProtectionProofValid = !runtime.plugin.requiresEntryProtectionCleanup()
                || !runtime.closed && runtime.position == null && !runtime.hasPendingAction() && runtime.positionFactsReady
                    && runtime.entryProtectionCleanupReady
                    && runtime.entryProtectionCleanupProofGeneration == runtime.entryProtectionCleanupGeneration.get()
                    && isLeaseSnapshotValid(proofLease)
                    && runtime.entryProtectionCleanupEpoch == proofLease.epoch();
            expectedEntryProtectionGeneration = runtime.entryProtectionCleanupGeneration.get();
            expectedEntryProtectionEpoch = runtime.plugin.requiresEntryProtectionCleanup() ? runtime.entryProtectionCleanupEpoch : 0L;
        }
        if (!entryProtectionProofValid) {
            logEntryDecision(runtime, context, "ENTRY_PROTECTION_PROOF_CHANGED", "开仓前保护清理证明已失效");
            return;
        }
        // 持久化交易对开关已在 Runtime 锁外读取；这里仅应用同一绑定 ID 的查询结果。
        if (bindingSnapshot.checked()) {
            if (bindingSnapshot.failure() != null) {
                log.warn("开仓暂停：无法核实交易对运行开关 instanceId={} strategySymbolId={} errorType={}",
                    runtime.instance.getId(), bindingSnapshot.bindingId(), bindingSnapshot.failure().getClass().getSimpleName());
                return;
            }
            if (!Objects.equals(runtime.strategySymbol.getId(), bindingSnapshot.bindingId())) {
                return;
            }
            if (!bindingSnapshot.exists() || !bindingSnapshot.runtimeEnabled()) {
                runtime.runtimeEnabled = false;
                runtime.strategySymbol.setRuntimeEnabled(false);
                logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "数据库中的交易对运行开关已关闭或绑定已不存在", decisionTelemetry, true)private void evaluateEntryLocked(ActiveRuntime runtime, StrategyContext context, EntryMaSnapshot decisionMaSnapshot,
                                     StrategyMarketTelemetry decisionTelemetry, EntryEvaluation evaluation, long strategyEvaluationStartedAt, boolean fillProjectionReady,
                                     EntryExposureSnapshot exposureSnapshot, EntryAccountSnapshot accountSnapshot,
                                     EntryBindingSnapshot bindingSnapshot, long exchangeOffsetMillis) {
        if (runtime.closed) {
            return;
        }
        // FIXED: 策略/凭证/交易对被停用后仅保留保护，不再允许开仓。
        if (!runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())) {
            logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "该策略交易对已单独暂停开仓");
            return;
        }
        if (runtime.protectionOnly) {
            logEntryDecision(runtime, context, "PROTECTION_ONLY", "策略已停止开仓，仅保留持仓保护");
            return;
        }
        if (runtime.hasPendingAction() || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired()) || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return;
        }
        if (context.klineOpenTime() == null) {
            logEntryDecision(runtime, context, "KLINE_TIME_MISSING", "缺少当前 K 线时间");
            return;
        }
        if (runtime.protectionSyncing.get() || runtime.protectionCleanupPending) {
            logEntryDecision(runtime, context, "PROTECTION_PENDING", "保护单同步或清理尚未完成");
            return;
        }
        if (runtime.protectionDegraded) {
            logEntryDecision(runtime, context, "PROTECTION_UNCONFIRMED", "当前持仓保护单未全部确认，禁止开仓");
            return;
        }
        if (evaluation.status() == EntryEvaluation.Status.WAITING_MARKET_DATA) {
            runtime.latestMaBlockedEntryEvent = runtime.latestDecisionMarketEvent;
            logEntryDecision(runtime, context, "ENTRY_MA_" + evaluation.reason(),
                entryMaMarketDiagnostic(runtime, decisionMaSnapshot, evaluation.reason()));
            return;
        }
        Optional<EntrySignal> signal = evaluation.signal();
        long strategyEvaluationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - strategyEvaluationStartedAt);
        long metricNow = System.currentTimeMillis();
        if (strategyEvaluationMs >= 50L) {
            log.warn("策略开仓条件评估耗时偏高 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        } else if (log.isDebugEnabled() && metricNow >= runtime.nextEntryProtectionMetricLogAt) {
            runtime.nextEntryProtectionMetricLogAt = metricNow + 5_000L;
            log.debug("策略开仓条件评估耗时 instanceId={} credentialId={} symbol={} eventTime={} strategyEvaluationMs={} signalPresent={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.eventTime(), strategyEvaluationMs, signal.isPresent());
        }
        if (signal.isEmpty()) {
            return;
        }
        if (fillAudit != null) {
            if (!fillProjectionReady) {
                logEntryDecision(runtime, context, "STRATEGY_FILL_PROJECTION_NOT_READY", "策略成交投影水位落后或账本身份不一致，拒绝开仓派单");
                return;
            }
        }

        if (!runtime.entryRetryGate.due(System.currentTimeMillis())) {
            return;
        }
        BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
        int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0 || leverage <= 0) {
            logEntryDecision(runtime, context, "INVALID_OPEN_CONFIG", "开仓比例或杠杆无效");
            log.warn("策略开仓跳过：开仓比例或杠杆无效 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        Integer maxOpenCount = exposureSnapshot.maxOpenCount();
        if (maxOpenCount != null && maxOpenCount > 0) {
            if (exposureSnapshot.unavailable()) {
                // 持仓事实不可读时必须停止本次开仓，不能因数据库暂时不可读而放行交易。
                logEntryDecision(runtime, context, "POSITION_COUNT_UNAVAILABLE", "最大持仓数查询失败，禁止放行");
                log.warn("策略开仓跳过：最大持仓数查询失败 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
                return;
            }
            Long openCount = exposureSnapshot.openCount();
            if (openCount != null && openCount >= maxOpenCount) {
                List<Map<String, Object>> exposures = exposureSnapshot.exposures();
                String reason = "达到策略最大持仓数" + (exposures == null ? "；占用持仓明细查询失败" : formatStrategyExposureDetails(exposures));
                logEntryDecision(runtime, context, "MAX_POSITIONS", reason);
                log.warn("策略开仓跳过：达到最大持仓数 instanceId={} symbol={} openCount={} maxOpenCount={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), openCount, maxOpenCount, reason);
                logExposureDiagnostic(runtime, openCount, maxOpenCount, exposures);
                return;
            }
        }

        boolean paper = "PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        BigDecimal availableBalance = accountSnapshot.availableBalance();
        org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot = accountSnapshot.balanceSnapshot();
        if (accountSnapshot.failure() != null) {
            RuntimeException ex = accountSnapshot.failure();
            logEntryDecision(runtime, context, "ACCOUNT_NOT_READY", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            log.debug("策略开仓等待账户余额或交易设置校准 instanceId={} symbol={} reason={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
            if (ex instanceof LiveTradingGate.LiveTradingBlockedException) {
                notifyPreparationBlocked(runtime, ex.getMessage());
            }
            return;
        }
        if (availableBalance == null || availableBalance.signum() <= 0) {
            logEntryDecision(runtime, context, "INSUFFICIENT_BALANCE", "可用余额不足");
            log.debug("策略开仓跳过：可用余额不足 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }

        BigDecimal targetMargin = availableBalance.multiply(openRatio);
        BigDecimal targetNotional = targetMargin.multiply(BigDecimal.valueOf(leverage));
        BigDecimal quantity = targetNotional.divide(context.currentPrice(), 16, RoundingMode.DOWN);
        if (quantity.signum() <= 0) {
            logEntryDecision(runtime, context, "ZERO_QUANTITY", "下单数量为零");
            log.debug("策略开仓跳过：下单数量为零 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
            return;
        }
        if (runtime.protectionRule != null) {
            BigDecimal firstCloseQuantity = null;
            try {
                quantity = org.dromara.quant.exchange.QuantityNormalizer.quantity(quantity, runtime.protectionRule, "MARKET");
                BigDecimal firstCloseRate = runtime.plugin.initialTakeProfitQuantityRate(runtime.params);
                if (firstCloseRate != null) {
                    firstCloseQuantity = quantity.multiply(firstCloseRate);
                    org.dromara.quant.exchange.QuantityNormalizer.quantity(firstCloseQuantity, runtime.protectionRule, "MARKET");
                }
            } catch (IllegalArgumentException ex) {
                String reason = "开仓或首次止盈数量不满足交易规则：" + ex.getMessage();
                logEntryDecision(runtime, context, "PROTECTION_QUANTITY_INVALID", reason + "；计划开仓数量=" + quantity.toPlainString()
                    + "；首次止盈计划数量=" + (firstCloseQuantity == null ? "N/A" : firstCloseQuantity.toPlainString()));
                log.warn("策略开仓数量不符合交易所过滤器 instanceId={} symbol={} plannedQuantity={} firstCloseQuantity={} lotMaxQty={} marketMaxQty={} reason={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), quantity, firstCloseQuantity, runtime.protectionRule.maxQuantity(),
                    runtime.protectionRule.marketMaxQuantity(), ex.getMessage());
                return;
            }
        }
        BigDecimal margin = quantity.multiply(context.currentPrice()).divide(BigDecimal.valueOf(leverage), 16, RoundingMode.HALF_UP);
        if (margin.signum() <= 0) {
            logEntryDecision(runtime, context, "INVALID_MARGIN", "计算保证金非正数");
            log.warn("策略开仓跳过：计算保证金非正数 instanceId={} symbol={} margin={} quantity={} currentPrice={} leverage={}", runtime.instance.getId(), runtime.symbol.getSymbol(), margin,
             quantity, context.currentPrice(), leverage);
            return;
        }
        BigDecimal retryQuantity = quantity;
        long retryCheckAt = System.currentTimeMillis();
        if (runtime.entryRetryGate.beginCapacityCheck(retryCheckAt)) {
            scheduleEntryCapacityRecheck(runtime, context, decisionMaSnapshot, decisionTelemetry, evaluation, strategyEvaluationStartedAt, fillProjectionReady,
                exposureSnapshot, accountSnapshot, bindingSnapshot, exchangeOffsetMillis, retryQuantity, leverage, signal.get());
            return;
        }
        try {
            if (!runtime.entryRetryGate.allow(retryCheckAt, () -> executionService.requireOpenCapacityForRuntime(runtime.credential.getId(),
             runtime.strategy.getId(), runtime.instance.getId(), runtime.symbol.getSymbol(), signal.get().direction() == EntrySignal.Direction.LONG ? "BUY" : "SELL",
        retryQuantity, context.currentPrice(), leverage, accountSnapshot.marginMode(), runtime.credential.getRunMode(), balanceSnapshot))) {
                return;
            }
        } catch (RuntimeException ex) {
            logEntryDecision(runtime, context, "RETRY_STATE_UNAVAILABLE", org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex));
            return;
        }

        // 资金与风控准入后再次验证原始行情时间，禁止按过期点位追单。
        Instant exchangeNow = Instant.now().plusMillis(exchangeOffsetMillis);
        if (!runtime.marketHealthy || !runtime.marketStreamReady || !org.dromara.quant.market.MarketEventFreshness.isExchangeTimeFresh(context.eventTime(), exchangeNow,
            properties.getMarket().getMaxEventAgeMillis())) {
            logEntryDecision(runtime, context, "STALE_AFTER_ADMISSION", "资金准入后行情不可用或事件已过期");
            log.warn("策略开仓跳过：资金准入后行情不可用或事件已过期 instanceId={} symbol={} marketHealthy={} marketStreamReady={} eventTime={} maxEventAgeMillis={}", runtime.instance.getId(),
             runtime.symbol.getSymbol(), runtime.marketHealthy, runtime.marketStreamReady, context.eventTime(), Math.max(1, properties.getMarket().getMaxEventAgeMillis()));
            return;
        }
        // 准备期间的私有事件或租约转移会使清理证明失效，不能沿用旧证明开仓。
        if (!entryProtectionReadyForEvent(runtime, context)) {
            String blockReason = entryProtectionBlockReason(runtime, context);
            if (!entryProtectionGateDecisionLogged.contains(runtime.instance.getId())
                && logEntryDecision(runtime, context, "ENTRY_PROTECTION_" + blockReason, "开仓前保护清理门禁未放行：" + blockReason)) {
                // 只有策略信号本身达到记录条件时才标记，阻断期间只落一条交易日志。
                entryProtectionGateDecisionLogged.add(runtime.instance.getId());
            }
            long now = System.currentTimeMillis();
            Long nextLogAt = nextEntryProtectionGateLogAt.get(runtime.instance.getId());
            if (nextLogAt == null || now >= nextLogAt) {
                nextEntryProtectionGateLogAt.put(runtime.instance.getId(), now + 10_000L);
                StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot = runtime.leaseSnapshot;
                log.info("策略开仓被保护清理门禁拦截 instanceId={} symbol={} reason={} cleanupReady={} cleanupRunning={} cleanupGeneration={} proofGeneration={} cleanupEpoch={} leaseEpoch={} leaseValid={} cleanupConfirmedAt={} eventTime={} positionFactsReady={} hasPendingAction={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), blockReason, runtime.entryProtectionCleanupReady, runtime.entryProtectionCleanupRunning,
                    runtime.entryProtectionCleanupGeneration.get(), runtime.entryProtectionCleanupProofGeneration, runtime.entryProtectionCleanupEpoch,
                    leaseSnapshot == null ? null : leaseSnapshot.epoch(), isLeaseSnapshotValid(leaseSnapshot), runtime.entryProtectionCleanupConfirmedAt,
                    context.eventTime(), runtime.positionFactsReady, runtime.hasPendingAction());
            }
            return;
        }
        entryProtectionGateDecisionLogged.remove(runtime.instance.getId());
        long expectedEntryProtectionGeneration;
        long expectedEntryProtectionEpoch;
        boolean entryProtectionProofValid;
        synchronized (runtime) {
            StrategyRuntimeLeaseService.LeaseSnapshot proofLease = runtime.leaseSnapshot;
            entryProtectionProofValid = !runtime.plugin.requiresEntryProtectionCleanup()
                || !runtime.closed && runtime.position == null && !runtime.hasPendingAction() && runtime.positionFactsReady
                    && runtime.entryProtectionCleanupReady
                    && runtime.entryProtectionCleanupProofGeneration == runtime.entryProtectionCleanupGeneration.get()
                    && isLeaseSnapshotValid(proofLease)
                    && runtime.entryProtectionCleanupEpoch == proofLease.epoch();
            expectedEntryProtectionGeneration = runtime.entryProtectionCleanupGeneration.get();
            expectedEntryProtectionEpoch = runtime.plugin.requiresEntryProtectionCleanup() ? runtime.entryProtectionCleanupEpoch : 0L;
        }
        if (!entryProtectionProofValid) {
            logEntryDecision(runtime, context, "ENTRY_PROTECTION_PROOF_CHANGED", "开仓前保护清理证明已失效");
            return;
        }
        // 持久化交易对开关已在 Runtime 锁外读取；这里仅应用同一绑定 ID 的查询结果。
        if (bindingSnapshot.checked()) {
            if (bindingSnapshot.failure() != null) {
                log.warn("开仓暂停：无法核实交易对运行开关 instanceId={} strategySymbolId={} errorType={}",
                    runtime.instance.getId(), bindingSnapshot.bindingId(), bindingSnapshot.failure().getClass().getSimpleName());
                return;
            }
            if (!Objects.equals(runtime.strategySymbol.getId(), bindingSnapshot.bindingId())) {
                return;
            }
            if (!bindingSnapshot.exists() || !bindingSnapshot.runtimeEnabled()) {
                runtime.runtimeEnabled = false;
                runtime.strategySymbol.setRuntimeEnabled(false);
                logEntryDecision(runtime, context, "SYMBOL_RUNTIME_DISABLED", "数据库中的交易对运行开关已关闭或绑定已不存在");
                return;
            }
            runtime.runtimeEnabled = true;
            runtime.strategySymbol.setRuntimeEnabled(true);
        }

        // 仅在开仓前置条件满足后占用本根 K 线；余额或持仓条件暂不满足时允许后续行情重新评估。
        if (!entryGuardService.tryClaim(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), context.klineOpenTime())) {
            logEntryDecision(runtime, context, "KLINE_ALREADY_CLAIMED", "本根 K 线已占用开仓保护记录", decisionTelemetry, true)

    static String formatStrategyExposureDetails(List<Map<String, Object>> exposures) {
        if (exposures == null) {
            return "；占用持仓明细暂不可用";
        }
        if (exposures.isEmpty()) {
            return "；占用持仓明细为空";
        }
        String details = exposures.stream().map(exposure -> {
            String symbol = Objects.toString(exposure.get("symbol"), "未知交易对");
            String side = Objects.toString(exposure.get("positionSide"), "");
            String status = Objects.toString(exposure.get("positionStatus"), "状态未知");
            StringBuilder detail = new StringBuilder(symbol);
            if (!side.isBlank()) {
                detail.append(" ").append("LONG".equalsIgnoreCase(side) ? "多头" : "SHORT".equalsIgnoreCase(side) ? "空头" : side);
            }
            detail.append("（状态=").append(status);
            String strategyQuantity = formatExposureValue(exposure.get("strategyQty"));
            if (strategyQuantity != null) {
                detail.append("，策略数量=").append(strategyQuantity);
            }
            String localQuantity = formatExposureValue(exposure.get("localPositionQty"));
            if (localQuantity != null) {
                detail.append("，本地数量=").append(localQuantity);
            }
            String openTime = "OPEN_PENDING".equalsIgnoreCase(status) ? null : formatExposureOpenTime(exposure.get("openedAt"));
            if (openTime != null) {
                detail.append("，开仓时间=").append(openTime);
            }
            if (exposure.get("positionId") != null) {
                detail.append("，持仓ID=").append(exposure.get("positionId"));
            }
            if (exposure.get("pendingAction") != null) {
                detail.append("，待确认动作=").append(exposure.get("pendingAction"));
            }
            if (exposure.get("instanceId") != null) {
                detail.append("，实例ID=").append(exposure.get("instanceId"));
            }
            return detail.append("）").toString();
        }).collect(java.util.stream.Collectors.joining("；"));
        return "；占用持仓：" + details;
    }

    private static String formatExposureValue(Object value) {
        return value instanceof BigDecimal decimal ? decimal.stripTrailingZeros().toPlainString() : Objects.toString(value, null);
    }

    private static String formatExposureOpenTime(Object value) {
        if (value instanceof LocalDateTime time) {
            return time.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toLocalDateTime().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        }
        return value == null ? null : Objects.toString(value).replace('T', ' ');
    }

    private void logExposureDiagnostic(ActiveRuntime runtime, Long openCount, Integer maxOpenCount, List<Map<String, Object>> exposures) {
        if (exposures == null) {
            return;
        }
        long now = System.currentTimeMillis();
        Long nextLogAt = nextExposureDiagnosticLogAt.get(runtime.instance.getId());
        if (nextLogAt != null && now < nextLogAt) {
            return;
        }
        nextExposureDiagnosticLogAt.put(runtime.instance.getId(), now + 60_000L);
        log.warn("策略最大持仓占用明细 instanceId={} symbol={} runMode={} strategyId={} credentialId={} openCount={} maxOpenCount={} exposures={}", runtime.instance.getId(),
            runtime.symbol.getSymbol(), runtime.credential.getRunMode(), runtime.strategy.getId(), runtime.credential.getId(), openCount, maxOpenCount, exposures);
    }

    /**
     * 记录经成交事实确认的持仓减少，不用估值变化推断平仓。
     */
    private void recordPositionDecrease(ActiveRuntime runtime, QuantPosition before, BigDecimal closedQuantity, String reason) {
        if (before == null || closedQuantity == null || closedQuantity.signum() <= 0) {
            return;
        }
        blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime);
        if (decisionLogs == null) {
            return;
        }
        try {
            BigDecimal remaining = runtime.position == null ? BigDecimal.ZERO : runtime.position.getQuantity();
            decisionLogs.record(org.dromara.quant.decision.DecisionLogEvent.builder().eventKey("P:" + runtime.credential.getId() + ":" + before.getId() + ":" + remaining).recordType("POSITION_CHANGE").credentialId(runtime.credential.getId()).accountName(runtime.credential.getAccountName()).runMode(runtime.credential.getRunMode()).strategyName("外部交易／策略未确认").symbol(runtime.symbol.getSymbol()).operation("CLOSE").direction(before.getPositionSide()).quantity(closedQuantity).status("POSITION_CONFIRMED").reasonCode("EXCHANGE_POSITION_CHANGE").reason(reason + "；持仓变化已确认，实际成交价格和操作来源以订单成交记录为准").eventTime(Instant.now()).build());
        } catch (RuntimeException ignored) {
        }
    }

    /** 持仓减少已由交易所事实确认后，持久化封锁发生减少的账户/交易对 K 线。 */
    private void blockCloseCandle(ActiveRuntime runtime, Instant klineOpenTime) {
        Instant candle = klineOpenTime == null ? runtime.lastEvaluatedKlineOpenTime : klineOpenTime;
        if (candle == null) {
            throw new IllegalStateException("无法确认平仓所属 K 线，禁止解除账户交易对开仓封锁");
        }
        entryGuardService.blockClosedCandle(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), candle);
    }

    static Instant klineOpenAt(Instant eventTime, String intervalCode) {
        if (eventTime == null || intervalCode == null || intervalCode.length() < 2) {
            return null;
        }
        try {
            int amount = Integer.parseInt(intervalCode.substring(0, intervalCode.length() - 1));
            if (amount <= 0) {
                return null;
            }
            char unit = intervalCode.charAt(intervalCode.length() - 1);
            if (unit == 'M') {
                java.time.ZonedDateTime utc = eventTime.atZone(java.time.ZoneOffset.UTC);
                long monthIndex = (long) utc.getYear() * 12 + utc.getMonthValue() - 1;
                long bucket = Math.floorDiv(monthIndex, amount) * amount;
                return java.time.YearMonth.of(Math.toIntExact(Math.floorDiv(bucket, 12)), (int) Math.floorMod(bucket, 12) + 1)
                    .atDay(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
            }
            long secondsPerUnit = switch (unit) {
                case 's' -> 1L;
                case 'm' -> 60L;
                case 'h' -> 3600L;
                case 'd' -> 86_400L;
                case 'w' -> 604_800L;
                default -> 0L;
            };
            if (secondsPerUnit == 0) {
                return null;
            }
            long width = Math.multiplyExact(secondsPerUnit, amount);
            long anchor = unit == 'w' ? 4 * 86_400L : 0L;
            long bucket = Math.floorDiv(eventTime.getEpochSecond() - anchor, width) * width + anchor;
            return Instant.ofEpochSecond(bucket);
        } catch (RuntimeException invalidInterval) {
            return null;
        }
    }

    private void blockCloseCandleAtExchangeTime(ActiveRuntime runtime, Instant exchangeTime) {
        Instant candleOpen = klineOpenAt(exchangeTime, runtime.strategySymbol.getIntervalCode());
        if (candleOpen == null) {
            blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime);
            log.warn("成交时间或策略K线周期无法映射到所属K线，已封锁最近已观察K线 instanceId={} symbol={} exchangeTime={} interval={}", runtime.instance.getId(), runtime.symbol.getSymbol(),
                exchangeTime, runtime.strategySymbol.getIntervalCode());
            return;
        }
        blockCloseCandle(runtime, candleOpen);
    }

    private void blockCloseCandleForExecution(ActiveRuntime runtime, ExecutionResult result, Instant fallbackKlineOpen) {
        if (result != null && (result.orderId() != null || result.clientOrderId() != null && !result.clientOrderId().isBlank())) {
            try {
                ExchangeGateway.OrderSnapshot order = gateway.queryOrder(executionService.toCredential(runtime.credential), runtime.symbol.getSymbol(), result.orderId(),
                    result.clientOrderId());
                if (order != null && "FILLED".equalsIgnoreCase(order.status()) && order.executedQuantity() != null && order.executedQuantity().signum() > 0
                    && order.updateTime() != null) {
                    blockCloseCandleAtExchangeTime(runtime, order.updateTime());
                    return;
                }
            } catch (RuntimeException ex) {
                log.warn("平仓已确认但无法读取交易所成交时间，保留信号K线封锁并封锁最近已观察K线 instanceId={} symbol={} orderId={} errorType={}", runtime.instance.getId(),
                    runtime.symbol.getSymbol(), result.orderId(), ex.getClass().getSimpleName());
            }
        }
        blockCloseCandle(runtime, fallbackKlineOpen);
        if (!Objects.equals(fallbackKlineOpen, runtime.lastEvaluatedKlineOpenTime)) {
            blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime);
        }
    }

    private void logUnavailableEntry(ActiveRuntime runtime, ExchangeGateway.MarketEvent event, String code, String reason) {
        if (decisionLogs == null || event.replay() || !("TRADE".equals(event.type()) || "KLINE".equals(event.type()))) {
            return;
        }
        BigDecimal price = event.price() == null ? runtime.currentPrice() : event.price();
        if (price != null && price.signum() > 0) {
            logEntryDecision(runtime, buildContext(runtime, price, event), code, reason);
        }
    }

    /**
     * 构造决策日志快照，只保存本次判断所需的行情与策略上下文。
     */
    private DecisionLogEvent.DecisionLogEventBuilder decisionSnapshot(ActiveRuntime runtime, StrategyContext context, StrategyMarketTelemetry slope) {
        return DecisionLogEvent.builder().credentialId(runtime.credential.getId()).accountName(runtime.credential.getAccountName()).runMode(runtime.credential.getRunMode()).strategyId(runtime.strategy.getId()).strategyInstanceId(runtime.instance.getId()).strategyName(runtime.strategy.getStrategyName()).symbol(runtime.symbol.getSymbol()).klineTime(context.klineOpenTime()).eventTime(context.eventTime() == null ? Instant.now() : context.eventTime()).price(context.currentPrice()).angle(slope == null ? null : slope.degrees()).threshold(slope == null ? null : slope.entryThreshold());
    }

    private boolean logEntryDecision(ActiveRuntime runtime, StrategyContext context, String code, String reason) {
        return logEntryDecision(runtime, context, code, reason, null, false);
    }

    private boolean logEntryDecision(ActiveRuntime runtime, StrategyContext context, String code, String reason,
                                     StrategyMarketTelemetry decisionTelemetry, boolean telemetryCaptured) {
        if (decisionLogs == null || !runtime.plugin.supportsMarketTelemetry()) {
            return false;
        }
        // 仅当前交易对已有实际持仓时过滤开仓阻止日志；OPEN_PENDING 的预期数量不代表已成交持仓。
        boolean hasPosition = runtime.position != null && runtime.position.getQuantity() != null
            && runtime.position.getQuantity().signum() > 0;
        if (!hasPosition && runtime.state != null && runtime.state.getPositionId() != null
            && !"CLOSED".equals(runtime.state.getStatus()) && !"OPEN".equalsIgnoreCase(runtime.state.getPendingAction())
            && runtime.state.getPositionQty() != null && runtime.state.getPositionQty().signum() > 0) {
            hasPosition = true;
        }
        if (hasPosition) {
            return false;
        }
        try {
            var slope = telemetryCaptured ? decisionTelemetry : runtime.plugin.evaluateMarketTelemetry(context, runtime.params);
            if (slope == null || !slope.entryApproved()) {
                runtime.decisionLogCursor.reset();
                return false;
            }
            decisionLogs.record(decisionSnapshot(runtime, context, slope).eventKey(runtime.decisionLogCursor.key(context.klineOpenTime(), code + ":" + reason.replaceAll("[+-]?\\d+(?:\\" +
             ".\\d+)?", "#"))).recordType("EVALUATION").operation("OPEN").direction(slope.rawDegrees() > 0 ? "LONG" : "SHORT").status("BLOCKED").reasonCode(code).reason(reason).build());
            return true;
        } catch (RuntimeException ignored) { /* 日志不能影响策略。 */ return false; }
    }

    /**
     * 统一记录开平仓判断结果，日志写入失败不得改变交易决策结果。
     */
    private void recordTradeDecision(ActiveRuntime runtime, StrategyContext context, String operation, String direction, BigDecimal quantity, BigDecimal margin,
    String executionKey, String status, String reasonCode, String reason, ExecutionResult result, boolean paperFill) {
        recordTradeDecision(runtime, context, operation, direction, quantity, margin, executionKey, status, reasonCode, reason, result, paperFill, null, false);
    }

    private void recordTradeDecision(ActiveRuntime runtime, StrategyContext context, String operation, String direction, BigDecimal quantity, BigDecimal margin,
    String executionKey, String status, String reasonCode, String reason, ExecutionResult result, boolean paperFill,
    StrategyMarketTelemetry decisionTelemetry, boolean telemetryCaptured) {
        if (decisionLogs == null) {
            return;
        }
        try {
            String logReason = org.dromara.quant.decision.TradeDecisionLogService.withPlannedQuantityAndNotional(reason, operation, quantity,
                context == null ? null : context.currentPrice());
            EntryMaSnapshot maSnapshot = runtime.entryMa.snapshot();
            Map<String, Object> marketIndicators = new java.util.LinkedHashMap<>();
            marketIndicators.put("maReady", maSnapshot.ready());
            marketIndicators.put("maHistoryReady", maSnapshot.historyReady());
            marketIndicators.put("maStreamReady", maSnapshot.streamReady());
            marketIndicators.put("ma5", maSnapshot.ma5());
            marketIndicators.put("ma7", maSnapshot.ma7());
            marketIndicators.put("lastClosedKlineOpenTime", maSnapshot.lastClosedKlineOpenTime() == null ? null : maSnapshot.lastClosedKlineOpenTime().toString());
            marketIndicators.put("closedKlines", maSnapshot.closedKlines());
            Map<String, Object> strategyContext = runtime.plugin.decisionContext(context, runtime.params, marketIndicators);
            StrategyMarketTelemetry telemetry = telemetryCaptured ? decisionTelemetry
                : context == null ? null : runtime.plugin.evaluateMarketTelemetry(context, runtime.params);
            decisionLogs.record(decisionSnapshot(runtime, context, telemetry)
                .strategyContext(strategyContext)
                .eventKey(org.dromara.quant.decision.TradeDecisionLogRepository.executionKey(runtime.credential.getId(), executionKey))
                .recordType("EXECUTION").operation(operation).direction(direction).quantity(quantity).margin(margin)
                .status(paperFill ? "FILLED" : status).reasonCode(reasonCode).reason(logReason).idempotencyKey(executionKey)
                .orderId(result == null ? null : result.orderId()).clientOrderId(result == null ? null : result.clientOrderId())
                .tradeTime(paperFill ? Instant.now() : null).build());
            runtime.decisionLogCursor.reset();
        } catch (RuntimeException ignored) { /* 日志不能影响交易。 */ }
    }

    /**
     * 后台发送准备阶段拒绝原因；数据库通知写入不得阻塞行情，按实例限频。
     */
    private void notifyPreparationBlocked(ActiveRuntime runtime, String reason) {
        long now = System.currentTimeMillis();
        if (now < runtime.nextPreparationNoticeAt) {
            return;
        }
        runtime.nextPreparationNoticeAt = now + 60_000L;
        Thread.ofVirtual().name("quant-preparation-notice").start(() -> notificationService.notifyLiveBlocked(runtime.credential, runtime.symbol.getSymbol(), reason));
    }

    /**
     * 推送与本轮策略决策共用的斜率结果和均线快照。
     */
    private void publishSlopeTelemetry(ActiveRuntime runtime, StrategyContext context, Instant receivedAt, String eventType) {
        if (!runtime.plugin.supportsMarketTelemetry()) {
            return;
        }
        publishSlopeTelemetry(runtime, context, receivedAt, eventType, runtime.entryMa.snapshot(),
            context == null ? null : runtime.plugin.evaluateMarketTelemetry(context, runtime.params));
    }

    private void publishSlopeTelemetry(ActiveRuntime runtime, StrategyContext context, Instant receivedAt, String eventType,
                                       EntryMaSnapshot maSnapshot, StrategyMarketTelemetry evaluation) {
        if (!runtime.plugin.supportsMarketTelemetry()) {
            return;
        }
        synchronized (runtime.slopeTelemetryLock) {
            SlopeContextSnapshot current = new SlopeContextSnapshot(context, receivedAt, "TRADE_KLINE", eventType);
            runtime.latestSlopeContext = current;
            publishSlopeTelemetry(runtime, current, maSnapshot, evaluation);
        }
    }

    private void publishSlopeTelemetry(ActiveRuntime runtime, SlopeContextSnapshot slopeContext, EntryMaSnapshot maSnapshot) {
        publishSlopeTelemetry(runtime, slopeContext, maSnapshot, slopeContext);
    }

    private void publishSlopeTelemetry(ActiveRuntime runtime, SlopeContextSnapshot slopeContext, EntryMaSnapshot maSnapshot,
                                       SlopeContextSnapshot displayContext) {
        StrategyContext context = slopeContext == null ? null : slopeContext.context();
        StrategyMarketTelemetry evaluation = context == null ? null
            : runtime.plugin.evaluateMarketTelemetry(context, runtime.params);
        publishSlopeTelemetry(runtime, slopeContext, maSnapshot, displayContext, evaluation);
    }

    private void publishSlopeTelemetry(ActiveRuntime runtime, SlopeContextSnapshot slopeContext, EntryMaSnapshot maSnapshot,
                                       StrategyMarketTelemetry evaluation) {
        publishSlopeTelemetry(runtime, slopeContext, maSnapshot, slopeContext, evaluation);
    }

    private void publishSlopeTelemetry(ActiveRuntime runtime, SlopeContextSnapshot slopeContext, EntryMaSnapshot maSnapshot,
                                       SlopeContextSnapshot displayContext, StrategyMarketTelemetry evaluation) {
        StrategyContext context = slopeContext == null ? null : slopeContext.context();
        Instant receivedAt = slopeContext == null ? null : slopeContext.receivedAt();
        if (runtime.hasPendingAction() && System.nanoTime() >= runtime.nextPendingSlopeLogNanos) {
            runtime.nextPendingSlopeLogNanos = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            if (evaluation == null) {
                log.warn("策略实时斜率无法计算 instanceId={} symbol={} currentPrice={} previousKlineOpenPrice={} pendingAction={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), context == null ? null : context.currentPrice(),
                    context == null ? null : context.previousKlineOpenPrice(), runtime.state.getPendingAction());
            } else {
                log.info("策略实时斜率 +++ 时间：{} 交易对：{} 上根K线开盘价：{} 当前价：{} 坡度百分：{} 度数：{}° 开仓暂停 pendingAction={} instanceId={}",
                    context.eventTime(), context.symbol(), evaluation.referenceOpenPrice(), evaluation.currentPrice(),
                    evaluation.slopePercent(), evaluation.degrees(), runtime.state.getPendingAction(), runtime.instance.getId());
            }
        }
        if (context != null && evaluation == null) {
            long logNow = System.currentTimeMillis();
            if (logNow - runtime.nextSlopeDiagLogAt >= 30_000L) {
                runtime.nextSlopeDiagLogAt = logNow;
                log.warn("斜率计算返回 null instanceId={} symbol={} currentPrice={} previousKlineOpen={} klineOpen={} klineClosed={}",
                    runtime.instance.getId(), context.symbol(), context.currentPrice(), context.previousKlineOpenPrice(),
                    context.klineOpenTime(), context.klineClosed());
            }
        }

        Instant now = Instant.now();
        Instant exchangeNow = now.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
        long maxEventAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
        long slopeFreshForMillis = remainingEventFreshnessMillis(
            context == null ? null : context.eventTime(), receivedAt, now, exchangeNow, maxEventAgeMillis);
        boolean slopeReady = evaluation != null && slopeFreshForMillis > 0;
        String slopeBlockReason = null;
        if (!slopeReady) {
            if (context == null) {
                slopeBlockReason = "DECISION_CONTEXT_MISSING";
            } else if (context.currentPrice() == null || context.currentPrice().signum() <= 0) {
                slopeBlockReason = "CURRENT_PRICE_MISSING";
            } else if (context.previousKlineOpenPrice() == null || context.previousKlineOpenPrice().signum() <= 0) {
                slopeBlockReason = "REFERENCE_KLINE_MISSING";
            } else if (evaluation == null) {
                slopeBlockReason = "SLOPE_INPUT_INVALID";
            } else if (context.eventTime() == null || receivedAt == null) {
                slopeBlockReason = "EVENT_TIME_MISSING";
            } else {
                slopeBlockReason = "STALE_EVENT";
            }
        }

        String maBlockReason = runtime.entryMaEnabled
            ? entryMaMarketBlockReason(runtime, maSnapshot)
            : "FILTER_DISABLED";
        boolean maReady = maBlockReason == null;
        long maFreshForMillis = maReady
            ? remainingEventFreshnessMillis(maSnapshot.eventTime(), maSnapshot.receivedAt(), now, exchangeNow, maxEventAgeMillis)
            : 0L;
        SlopeContextSnapshot effectiveDisplayContext = displayContext;
        StrategyContext display = effectiveDisplayContext == null ? null : effectiveDisplayContext.context();
        Instant displayReceivedAt = effectiveDisplayContext == null ? null : effectiveDisplayContext.receivedAt();
        StrategyMarketTelemetry displayEvaluation = display == null ? null
            : runtime.plugin.evaluateMarketTelemetry(display, runtime.params);
        long displayFreshForMillis = remainingEventFreshnessMillis(
            display == null ? null : display.eventTime(), displayReceivedAt, now, exchangeNow, maxEventAgeMillis);
        boolean displayReady = displayEvaluation != null && displayFreshForMillis > 0;
        // MARK 暂时失效时，仅回退到仍满足相同新鲜度约束的 TRADE/KLINE 决策快照。
        // 该回退只用于遥测展示，不修改 slopeContext 或任何交易决策输入。
        if (!displayReady && slopeReady) {
            effectiveDisplayContext = slopeContext;
            display = context;
            displayReceivedAt = receivedAt;
            displayEvaluation = evaluation;
            displayFreshForMillis = slopeFreshForMillis;
            displayReady = true;
        }

        long diagnosticNow = System.currentTimeMillis();
        if ((slopeContext != null || displayContext != null) && diagnosticNow >= runtime.nextSlopeCompareLogAt) {
            runtime.nextSlopeCompareLogAt = diagnosticNow + 30_000L;
            log.info("斜率输入对照 source=RUNTIME mode={} strategyId={} instanceId={} credentialId={} symbol={} interval={} "
                    + "decisionSource={} decisionEventType={} decisionEventTime={} decisionReceivedAt={} decisionCurrentPrice={} decisionPreviousKlineOpenPrice={} decisionKlineOpenTime={} decisionSlopePercent={} decisionDegrees={} decisionReady={} decisionFreshForMillis={} "
                    + "displaySource={} displayEventType={} displayEventTime={} displayReceivedAt={} displayCurrentPrice={} displayPreviousKlineOpenPrice={} displayKlineOpenTime={} displaySlopePercent={} displayDegrees={} displayReady={} displayFreshForMillis={}",
                runtime.credential.getRunMode(), runtime.strategy.getId(), runtime.instance.getId(), runtime.credential.getId(),
                runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(),
                slopeContext == null ? null : slopeContext.source(), slopeContext == null ? null : slopeContext.eventType(), context == null ? null : context.eventTime(), receivedAt,
                context == null ? null : context.currentPrice(), context == null ? null : context.previousKlineOpenPrice(),
                context == null ? null : context.klineOpenTime(), evaluation == null ? null : evaluation.slopePercent(),
                evaluation == null ? null : evaluation.degrees(), slopeReady, slopeFreshForMillis,
                effectiveDisplayContext == null || display == null ? null : effectiveDisplayContext.source(), effectiveDisplayContext == null ? null : effectiveDisplayContext.eventType(), display == null ? null : display.eventTime(),
                displayReceivedAt, display == null ? null : display.currentPrice(),
                display == null ? null : display.previousKlineOpenPrice(), display == null ? null : display.klineOpenTime(),
                displayEvaluation == null ? null : displayEvaluation.slopePercent(),
                displayEvaluation == null ? null : displayEvaluation.degrees(), displayReady, displayFreshForMillis);
        }

        // MA 快照不应在每个整分钟边界被人为提前过期。
        // 是否仍可用于决策由实时事件新鲜度和最近已收盘 K 线时间共同判定。

        BigDecimal ma5 = maReady ? maSnapshot.ma5() : null;
        BigDecimal ma7 = maReady ? maSnapshot.ma7() : null;
        String maTrend = maReady ? org.dromara.quant.market.OneMinuteMovingAverage.trend(ma5, ma7) : null;
        synchronized (runtime.slopeTelemetryLock) {
            runtime.lastSlopeUnavailableReason = null;
            slopeTelemetryHub.publish(new StrategyMarketTelemetrySnapshot(
            runtime.strategy.getId(), runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
            runtime.strategySymbol.getIntervalCode(),
            slopeReady ? evaluation.currentPrice() : null,
            slopeReady ? evaluation.referenceOpenPrice() : null,
            slopeReady ? evaluation.slopePercent() : null,
            slopeReady ? evaluation.degrees() : null,
            evaluation == null ? null : evaluation.entryThreshold(),
            slopeReady && evaluation.entryApproved(),
            context == null ? null : context.eventTime(),
            receivedAt,
            runtime.slopeTelemetrySequence.incrementAndGet(),
            slopeReady,
            ma5,
            ma7,
            maTrend,
            maReady,
            maBlockReason,
            maSnapshot.lastClosedKlineOpenTime(),
            maSnapshot.eventTime(),
            maSnapshot.receivedAt(),
            slopeFreshForMillis,
            maFreshForMillis,
            now,
            displayReady ? displayEvaluation.currentPrice() : null,
            displayReady ? displayEvaluation.referenceOpenPrice() : null,
            displayReady ? displayEvaluation.slopePercent() : null,
            displayReady ? displayEvaluation.degrees() : null,
            display == null ? null : display.eventTime(),
            displayReceivedAt,
            displayFreshForMillis,
            effectiveDisplayContext == null || display == null ? null : effectiveDisplayContext.source(),
            "RUNTIME",
            slopeBlockReason
            ));
        }
    }

    /**
     * Runtime 早退时发布仅含状态的遥测，确保实时斜率面板能显示真实门禁原因。
     * 该快照不携带价格/角度，不进入策略计算或交易流程。
     */
    private void publishSlopeUnavailable(ActiveRuntime runtime, String reason, Instant eventTime, Instant receivedAt) {
        if (runtime == null || runtime.closed || !runtime.plugin.supportsMarketTelemetry()) {
            return;
        }
        String unavailableReason = reason == null ? "MARKET_UNREADY" : reason;
        EntryMaSnapshot maSnapshot = runtime.entryMa.snapshot();
        Instant now = Instant.now();
        long maxEventAgeMillis = Math.max(1, properties.getMarket().getMaxEventAgeMillis());
        String maBlockReason = runtime.entryMaEnabled ? "CLOCK_TIME_MISSING" : "FILTER_DISABLED";
        long maFreshForMillis = 0L;
        if (runtime.entryMaEnabled) {
            try {
                Instant exchangeNow = now.plusMillis(gateway.exchangeTimeOffsetMillis(runtime.credential.getRunMode()));
                maBlockReason = entryMaMarketBlockReason(runtime, maSnapshot);
                if (maBlockReason == null) {
                    maFreshForMillis = remainingEventFreshnessMillis(
                        maSnapshot.eventTime(), maSnapshot.receivedAt(), now, exchangeNow, maxEventAgeMillis);
                    if (maFreshForMillis <= 0) {
                        maBlockReason = "STALE_EVENT";
                    }
                }
            } catch (RuntimeException ex) {
                // 斜率诊断不得因交易所时钟不可用而中断行情消费者；交易门禁仍由原决策路径独立执行。
                maBlockReason = "CLOCK_TIME_MISSING";
                maFreshForMillis = 0L;
            }
        }
        boolean maReady = maBlockReason == null;
        BigDecimal ma5 = maReady ? maSnapshot.ma5() : null;
        BigDecimal ma7 = maReady ? maSnapshot.ma7() : null;
        synchronized (runtime.slopeTelemetryLock) {
            if (runtime.closed || Objects.equals(runtime.lastSlopeUnavailableReason, unavailableReason)) {
                return;
            }
            runtime.lastSlopeUnavailableReason = unavailableReason;
            slopeTelemetryHub.publish(new StrategyMarketTelemetrySnapshot(
                runtime.strategy.getId(), runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                runtime.strategySymbol.getIntervalCode(),
                null, null, null, null, null, false, eventTime, receivedAt,
                runtime.slopeTelemetrySequence.incrementAndGet(), false,
                ma5, ma7, maReady ? org.dromara.quant.market.OneMinuteMovingAverage.trend(ma5, ma7) : null,
                maReady, maReady ? null : maBlockReason,
                maSnapshot.lastClosedKlineOpenTime(), maSnapshot.eventTime(), maSnapshot.receivedAt(),
                0L, maFreshForMillis, now,
                null, null, null, null, null, null, 0L, null,
                "RUNTIME", unavailableReason
            ));
        }
    }

    private static long remainingEventFreshnessMillis(Instant eventTime, Instant receivedAt, Instant localNow,
                                                       Instant exchangeNow, long maxEventAgeMillis) {
        if (!MarketEventFreshness.isFresh(eventTime, receivedAt, localNow, exchangeNow, maxEventAgeMillis)) {
            return 0L;
        }
        long eventAgeMillis = java.time.Duration.between(eventTime, exchangeNow).toMillis();
        long receivedAgeMillis = java.time.Duration.between(receivedAt, localNow).toMillis();
        return Math.max(0L, Math.min(maxEventAgeMillis - eventAgeMillis, maxEventAgeMillis - receivedAgeMillis));
    }

    /**
     * 冻结实际成交事实；参数快照和周期在发单前已经持久化。
     */
    private void freezeFilledProtection(ActiveRuntime runtime) {
        QuantStrategyPositionState state = runtime.state;
        if (state.getPositionCycleKey() == null) {
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            throw new IllegalStateException("历史持仓缺少周期及冻结事实，保留现有保护，需人工核查");
        }
        state.setEntryPrice(runtime.position.getEntryPrice());
        if (runtime.position.getLeverage() != null && runtime.position.getLeverage() > 0) {
            state.setFrozenLeverage(runtime.position.getLeverage());
        }
        state.setHighestPriceSinceEntry(runtime.partialOpenProtectionVerified && state.getHighestPriceSinceEntry() != null
            ? state.getHighestPriceSinceEntry().max(state.getEntryPrice()) : state.getEntryPrice());
        state.setLowestPriceSinceEntry(runtime.partialOpenProtectionVerified && state.getLowestPriceSinceEntry() != null
            ? state.getLowestPriceSinceEntry().min(state.getEntryPrice()) : state.getEntryPrice());
        runtime.position.setProtectionCycleKey(state.getPositionCycleKey());
        BigDecimal firstCloseRate = runtime.plugin.initialTakeProfitQuantityRate(frozenParams(runtime));
        if (firstCloseRate != null) {
            BigDecimal target = state.getInitialPositionQty().multiply(firstCloseRate);
            if (runtime.protectionRule != null) {
                target = org.dromara.quant.exchange.QuantityNormalizer.quantity(target, runtime.protectionRule, "MARKET");
            }
            if (target.signum() <= 0) {
                throw new IllegalStateException("首次止盈数量低于交易规则最小步长，需人工核查");
            }
            state.setFirstTakeProfitTargetQty(target);
        }
    }

    /**
     * 判断保护状态是否已有不可逆成交事实，避免再按旧周期覆盖。
     */
    private boolean hasFrozenProtectionFacts(ActiveRuntime runtime) {
        return !runtime.plugin.requiresInitialTakeProfitQuantity()
            || runtime.state != null && runtime.state.getPositionCycleKey() != null && runtime.state.getFrozenLeverage() != null
                && runtime.state.getEntryPrice() != null && runtime.state.getFirstTakeProfitTargetQty() != null;
    }

    /**
     * 三层止损并存；插件仍只负责自身信号，不访问交易所。
     */
    private List<ProtectionSignal> protectionSignals(ActiveRuntime runtime, StrategyContext context, Map<String, Object> params) {
        return runtime.plugin.evaluateProtection(context, params, null, null,
            runtime.state == null ? null : runtime.state.getFrozenSymbolStopLossRatio());
    }

    /**
     * Runtime 只负责按交易所规则规范化触发价，退出类型和触发价格口径由策略插件解释。
     */
    private List<ExitSignal> protectionExits(ActiveRuntime runtime, StrategyContext context) {
        Map<String, Object> params = frozenParams(runtime);
        if (runtime.plugin.requiresInitialTakeProfitQuantity() && !hasFrozenProtectionFacts(runtime)) {
            return List.of();
        }
        List<ProtectionSignal> signals = runtime.plugin.evaluateProtection(context, params, resolveHardStopRatio(runtime),
            runtime.state == null ? null : runtime.state.getStopLossPrice(),
            runtime.state == null ? null : runtime.state.getFrozenSymbolStopLossRatio());
        List<ProtectionSignal> normalized = signals.stream().map(signal -> {
            BigDecimal trigger = runtime.protectionRule == null ? signal.triggerPrice()
                : org.dromara.quant.exchange.QuantityNormalizer.protectionPrice(signal.triggerPrice(), runtime.protectionRule, context.direction(), signal.orderType());
            return new ProtectionSignal(signal.type(), signal.orderType(), signal.quantityRate(), signal.quantityBase(), trigger, signal.reason(), signal.stepIndex());
        }).toList();
        return runtime.plugin.evaluateProtectionExit(context, params, normalized);
    }

    /**
     * 根据当前持仓和实时价格计算退出信号。
     */
    private void evaluateExit(ActiveRuntime runtime, StrategyContext context) {
        evaluateExit(runtime, context, false);
    }

    private void evaluateExit(ActiveRuntime runtime, StrategyContext context, boolean forceHardStop) {
        evaluateExit(runtime, context, forceHardStop, null, null, null);
    }

    private void evaluateExit(ActiveRuntime runtime, StrategyContext context, boolean forceHardStop,
                              QuantStrategyPositionState expectedState, Long expectedPositionId, String expectedCycleKey) {
        synchronized (runtime) {
            if (expectedState != null && (runtime.state != expectedState || runtime.position == null
                || !Objects.equals(runtime.position.getId(), expectedPositionId)
                || !Objects.equals(runtime.state.getPositionCycleKey(), expectedCycleKey))) {
                return;
            }
            List<ExitSignal> evaluated = forceHardStop
                ? List.of(new ExitSignal("HARD_STOP_LOSS", BigDecimal.ONE, "硬止损超过 5 秒仍未确认生效，按未保护持仓执行紧急退出",
                    false, "HARD_STOP", ExitSignal.QuantityBase.CURRENT))
                : protectionExits(runtime, context);
            if (runtime.position == null || runtime.hasPendingAction() || evaluated.isEmpty() || !runtime.exitCoordinating.compareAndSet(false, true)) {
                return;
            }
            boolean hardStopExit = "HARD_STOP_LOSS".equals(evaluated.getFirst().type());
            if (hardStopExit) {
                log.warn("本地硬止损镜像触发 instanceId={} credentialId={} symbol={} direction={} currentPrice={} eventTime={} detectedAt={} reason={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                    context.direction(), context.currentPrice(), context.eventTime(), Instant.now(), evaluated.getFirst().reason());
            }
            String cycle = runtime.state == null ? null : runtime.state.getPositionCycleKey();
            Long positionId = runtime.position.getId();
            runtime.exitTask = recoveryExecutor.submit(() -> {
                AtomicBoolean renewing = new AtomicBoolean(true);
                AtomicBoolean leaseHeld = new AtomicBoolean(true);
                Thread heartbeat = Thread.ofVirtual().name("quant-exit-lease").start(() -> {
                    try {
                        while (renewing.get()) {
                            Thread.sleep(5000);
                            if (renewing.get() && !leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
                                leaseHeld.set(false);
                                break;
                            }
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } catch (RuntimeException ex) {
                        leaseHeld.set(false);
                    }
                });
                try {
                    if (!"PAPER".equalsIgnoreCase(runtime.credential.getRunMode()) && !"HARD_STOP_LOSS".equals(evaluated.getFirst().type())) {
                        Thread.sleep(Math.max(0, properties.getProtection().getConfirmationWaitMillis()));
                    }
                    java.util.concurrent.Future<?> inFlightProtection = runtime.protectionTask;
                    // 紧急整仓退出不等待保护同步任务；进入本路径前已确认保护同步不在执行中，或由明确触发/拒绝事实接管。
                    if (inFlightProtection != null && !forceHardStop) {
                        try {
                            inFlightProtection.get(Math.max(1, properties.getProtection().getSyncWaitMillis()), java.util.concurrent.TimeUnit.MILLISECONDS);
                        } catch (java.util.concurrent.ExecutionException ex) { /* 失败事实由保护任务记录，兜底继续精确核验。 */ } catch (java.util.concurrent.TimeoutException ex) {
                            // 请求可能仍在交易所执行；不能取消任务后假定未发送，也不能并发补平。
                            throw new IllegalStateException("在途保护任务超时，释放退出协调并等待精确对账", ex);
                        }
                    }
                    synchronized (runtime) {
                        if (runtime.closed || runtime.state == null || !Objects.equals(cycle, runtime.state.getPositionCycleKey())
                            || runtime.position == null || !Objects.equals(positionId, runtime.position.getId()) || runtime.hasPendingAction()) {
                            return;
                        }
                    }
                    if (!leaseHeld.get() || !leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
                        return;
                    }
                    // 触发事实已经锁定；确认窗口中即便价格反弹仍完成该保护意图，不追用旧信号开仓。
                    executeProtectedExit(runtime, context, leaseHeld, evaluated.getFirst());
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (TradingReconciliationService.SnapshotSupersededException ex) {
                    String pendingAction = null;
                    Long pendingOrderId = null;
                    synchronized (runtime) {
                        if (!runtime.closed && runtime.state != null && runtime.position != null
                            && Objects.equals(cycle, runtime.state.getPositionCycleKey())
                            && Objects.equals(positionId, runtime.position.getId())) {
                            runtime.state.setRecoveryRequired(true);
                            stateService.save(runtime.state);
                            pendingAction = runtime.state.getPendingAction();
                            pendingOrderId = runtime.state.getPendingOrderId();
                        }
                    }
                    // 平仓请求可能已经提交；保留待确认动作，交由 finally 中的对账恢复，绝不直接重发。
                    log.warn("本地保护兜底持仓快照已被私有流新事实取代，保留待确认动作并等待对账 instanceId={} credentialId={} symbol={} pendingAction={} pendingOrderId={} message={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), pendingAction, pendingOrderId, ex.getMessage());
                } catch (RuntimeException ex) {
                    synchronized (runtime) {
                        if (!runtime.closed && runtime.state != null && runtime.position != null
                            && Objects.equals(cycle, runtime.state.getPositionCycleKey())
                            && Objects.equals(positionId, runtime.position.getId())) {
                            runtime.state.setRecoveryRequired(true);
                            // 普通订单结果未知由执行路径保留 unsafe；等待保护核实或明确未发送的失败不能否定持仓归属。
                            stateService.save(runtime.state);
                        }
                    }
                    log.error("本地保护兜底等待恢复 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol(), ex);
                } finally {
                    renewing.set(false);
                    // 不主动中断心跳线程，避免在 JDBC 调用期间关闭数据库 Socket。
                    boolean interrupted = false;
                    for (; ; ) {
                        try {
                            heartbeat.join();
                            break;
                        } catch (InterruptedException ex) {
                            interrupted = true;
                        }
                    }
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    synchronized (runtime) {
                        if (runtime.position != null && runtime.state != null && Objects.equals(cycle, runtime.state.getPositionCycleKey())
                            && Objects.equals(positionId, runtime.position.getId())) {
                            if (runtime.exitWindowHigh != null) {
                                updateRuntimeExtrema(runtime, runtime.exitWindowHigh);
                            }
                            if (runtime.exitWindowLow != null) {
                                updateRuntimeExtrema(runtime, runtime.exitWindowLow);
                            }
                        }
                        runtime.exitWindowHigh = null;
                        runtime.exitWindowLow = null;
                        runtime.exitCoordinating.set(false);
                        if (!runtime.closed && runtime.position != null && !runtime.hasPendingAction()) {
                            requestProtectionSync(runtime, true);
                        }
                    }
                    requestReconciliation(runtime);
                }
            });
        }
    }

    /**
     * 在持仓租约和新鲜账户事实有效时提交保护退出。
     */
    private void executeProtectedExit(ActiveRuntime runtime, StrategyContext context, AtomicBoolean leaseHeld, ExitSignal exit) {
        if (exit == null || runtime.position == null || runtime.hasPendingAction()) {
            return;
        }
        // 部分退出不能与仍在挂载的快照保护并行，否则撤掉旧条件单后可能被异步重新挂回。
        if (exit.quantityRate() != null && exit.quantityRate().compareTo(BigDecimal.ONE) < 0 && runtime.protectionSyncing.get()) {
            return;
        }
        if (handleExchangeProtectedExit(runtime, context, exit)) {
            return;
        }
        BigDecimal rate = exit.quantityRate() == null ? BigDecimal.ONE : exit.quantityRate().min(BigDecimal.ONE).max(BigDecimal.ZERO);
        // FIXED: 首次止盈按初始总仓位比例计算；其它退出按当前仓位。
        BigDecimal baseQty;
        if (exit.quantityBase() == ExitSignal.QuantityBase.INITIAL && runtime.state != null && runtime.state.getInitialPositionQty() != null && runtime.state.getInitialPositionQty().signum() > 0) {
            baseQty = runtime.state.getInitialPositionQty();
        } else {
            baseQty = runtime.position.getQuantity();
        }
        BigDecimal quantity = exit.markFirstTakeProfitTriggered() && runtime.state.getFirstTakeProfitTargetQty() != null ?
         PositionProtectionState.remainingFirstProfit(runtime.state).min(runtime.position.getQuantity()) : baseQty.multiply(rate).min(runtime.position.getQuantity()).setScale(16
         , RoundingMode.DOWN);
        if (runtime.protectionRule != null) {
            quantity = org.dromara.quant.exchange.QuantityNormalizer.quantity(quantity, runtime.protectionRule, "MARKET");
        }
        if (quantity.signum() <= 0) {
            return;
        }
        String direction = runtime.position.getPositionSide();
        String side = "SHORT".equalsIgnoreCase(direction) ? "BUY" : "SELL";
        Instant klineOpenTime = context.klineOpenTime() == null ? Instant.ofEpochMilli(System.currentTimeMillis()) : context.klineOpenTime();
        String idempotencyKey = nextExitAttemptKey(runtime, exit.type(), klineOpenTime);
        if (!leaseHeld.get() || !leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
            throw new IllegalStateException("退出前租约失效，等待恢复");
        }
        QuantStrategyPositionState state = preparePendingStateForExit(runtime, exit.type(), quantity, klineOpenTime, idempotencyKey);
        runtime.state = state;
        // 先封锁平仓意图所在 K 线，覆盖平仓成交确认与持仓缓存刷新之间的竞态窗口。
        blockCloseCandle(runtime, klineOpenTime);
        recordTradeDecision(runtime, context, "CLOSE", direction, quantity, null, idempotencyKey, "REQUESTED", exit.type(), exit.reason(), null, false);
        BigDecimal entryPriceBeforeClose = runtime.position.getEntryPrice();
        String directionBeforeClose = runtime.position.getPositionSide();
        BigDecimal maximumReturnRateBeforeClose = state.getMaximumReturnRate();
        ExecutionResult executionResult = null;
        try {
            executionResult = executionService.closeByRuntime(runtime.credential.getId(), runtime.strategy.getId(), runtime.instance.getId(), runtime.symbol.getSymbol(), side,
             direction, quantity, idempotencyKey, runtime.credential.getCredentialRuntimeVersion(), state.getPositionCycleKey());
            recordTradeDecision(runtime, context, "CLOSE", direction, quantity, null, idempotencyKey, "ACCEPTED", "EXECUTION_RESULT", exit.reason(), executionResult, false);
            state.setPendingOrderId(executionResult.orderId());
            state.setPendingClientOrderId(executionResult.clientOrderId());
            runtime.state = state;
            if ("PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                PaperTradingService.PaperCloseSettlement settlement = paperTradingService.settlePaperExecution(runtime.credential.getId(), idempotencyKey,
                 runtime.position.getId(), quantity, context.currentPrice());
                recordTradeDecision(runtime, context, "CLOSE", direction, quantity, null, idempotencyKey, "FILLED", "EXECUTION_RESULT", exit.reason(), executionResult, true);
                runtime.position = settlement.position();
                BigDecimal profitRate = leveragedReturnRate(runtime, directionBeforeClose, context.currentPrice(), entryPriceBeforeClose);
                BigDecimal profitAmount = calculateProfitAmount(directionBeforeClose, context.currentPrice(), entryPriceBeforeClose, quantity);
                notifyCloseSafely(runtime, directionBeforeClose, quantity, entryPriceBeforeClose, context.currentPrice(), profitAmount, profitRate, exit.type(), exit.reason());
                blockCloseCandle(runtime, klineOpenTime);
                if (runtime.position == null) {
                    if (!cancelStaleProtection(runtime)) {
                        return;
                    }
                    stateService.markClosed(state);
                    runtime.position = null;
                    runtime.state = stateService.findByInstance(runtime.instance.getId());
                } else {
                    state.setPositionQty(runtime.position.getQuantity());
                    state.setStatus("OPEN");
                    if (exit.markFirstTakeProfitTriggered()) {
                        PositionProtectionState.confirmLocalFirstProfit(state, quantity);
                    }
                    stateService.clearPendingOrderFacts(state);
                    stateService.save(state);
                }
            } else {
                BigDecimal previousQuantity = state.getPositionQty();
                runtime.position = loadPosition(runtime.credential, runtime.symbol.getSymbol(), executionService.toCredential(runtime.credential));
                if (executionResult == null || !"FILLED".equalsIgnoreCase(executionResult.status())) {
                    state.setStatus("EXIT_PENDING");
                    state.setRecoveryRequired(true);
                    state.setUnsafeRecovery(true);
                    stateService.save(state);
                    return;
                }
                blockCloseCandleForExecution(runtime, executionResult, klineOpenTime);
                blockCloseCandle(runtime, klineOpenTime);
                if (runtime.position == null) {
                    if (previousQuantity != null && previousQuantity.signum() > 0) {
                        BigDecimal profitRate = leveragedReturnRate(runtime, directionBeforeClose, context.currentPrice(), entryPriceBeforeClose);
                        BigDecimal profitAmount = calculateProfitAmount(directionBeforeClose, context.currentPrice(), entryPriceBeforeClose, previousQuantity);
                        notifyCloseSafely(runtime, directionBeforeClose, previousQuantity, entryPriceBeforeClose, context.currentPrice(), profitAmount, profitRate,
                            exit.type(), exit.reason());
                    }
                    if (!cancelStaleProtection(runtime)) {
                        return;
                    }
                    stateService.markClosed(state);
                    runtime.position = null;
                    runtime.state = stateService.findByInstance(runtime.instance.getId());
                } else if (executionResult == null || !"FILLED".equalsIgnoreCase(executionResult.status()) || previousQuantity == null || runtime.position.getQuantity().compareTo(previousQuantity.subtract(quantity).max(BigDecimal.ZERO)) > 0) {
                    state.setStatus("EXIT_PENDING");
                    state.setRecoveryRequired(true);
                    state.setUnsafeRecovery(true);
                    stateService.save(state);
                    return;
                } else {
                    BigDecimal closedQuantity = previousQuantity.subtract(runtime.position.getQuantity()).max(BigDecimal.ZERO);
                    if (closedQuantity.signum() > 0) {
                        BigDecimal profitRate = leveragedReturnRate(runtime, directionBeforeClose, context.currentPrice(), entryPriceBeforeClose);
                        BigDecimal profitAmount = calculateProfitAmount(directionBeforeClose, context.currentPrice(), entryPriceBeforeClose, closedQuantity);
                        notifyCloseSafely(runtime, directionBeforeClose, closedQuantity, entryPriceBeforeClose, context.currentPrice(), profitAmount, profitRate,
                            exit.type(), exit.reason());
                    }
                    state.setStatus("OPEN");
                    state.setPositionQty(runtime.position.getQuantity());
                    if (exit.markFirstTakeProfitTriggered()) {
                        PositionProtectionState.confirmLocalFirstProfit(state, quantity);
                    }
                    stateService.clearPendingOrderFacts(state);
                    state.setRecoveryRequired(false);
                    state.setUnsafeRecovery(false);
                    stateService.save(state);
                }
            }
            if (exit.markFirstTakeProfitTriggered() && runtime.state != null && runtime.position != null) {
                runtime.state.setPositionQty(runtime.position.getQuantity());
                runtime.state.setStatus("OPEN");
                stateService.save(runtime.state);
                ensureHardStop(runtime);
                syncPluginProtections(runtime, buildContext(runtime, context.currentPrice(), new ExchangeGateway.MarketEvent("TRADE", runtime.symbol.getSymbol(),
                    runtime.strategySymbol.getIntervalCode(), context.currentPrice(), null, context.eventTime())));
            }
            log.info("实时策略平仓 instanceId={} symbol={} type={} price={} quantity={} maximumReturnRate={} reason={}", runtime.instance.getId(),
                runtime.symbol.getSymbol(), exit.type(), context.currentPrice(), quantity,
                maximumReturnRateBeforeClose == null ? "N/A" : maximumReturnRateBeforeClose.multiply(BigDecimal.valueOf(100)).stripTrailingZeros().toPlainString() + "%",
                exit.reason());
            if (runtime.position == null) {
                warmEntryProtectionCleanupIfReady(runtime);
            }
        } catch (RuntimeException ex) {
            QuantExecutionRecordStatus status = findExecutionStatus(runtime.credential.getId(), idempotencyKey);
            recordTradeDecision(runtime, context, "CLOSE", direction, quantity, null, idempotencyKey, "FAILED".equals(status.value()) ? "FAILED" : "UNKNOWN", "EXECUTION_FAILURE"
                , org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex), executionResult, false);
            if (executionResult == null && "FAILED".equals(status.value())) {
                state.setStatus("OPEN");
                stateService.clearPendingOrderFacts(state);
            } else {
                state.setStatus("EXIT_PENDING");
                state.setRecoveryRequired(true);
                state.setUnsafeRecovery(!"PAPER".equalsIgnoreCase(runtime.credential.getRunMode()));
            }
            stateService.save(state);
            throw ex;
        }
    }

    /** 只有已明确失败或已终结的部分减仓才生成下一次尝试；未知请求继续沿用原身份核实。 */
    private String nextExitAttemptKey(ActiveRuntime runtime, String action, Instant candle) {
        String base = buildIdempotencyKey(runtime, action, candle);
        QuantExecutionRecord previous = executionRecordService.find(runtime.credential.getId(), base);
        if (previous == null) {
            return base;
        }
        boolean failed = "FAILED".equals(previous.getExecutionStatus());
        boolean terminal = Set.of("CONFIRMED", "RECOVERED").contains(Objects.toString(previous.getExecutionStatus(), ""))
            && Set.of("FILLED", "CANCELED", "EXPIRED", "REJECTED").contains(Objects.toString(previous.getExchangeOrderStatus(), ""));
        // 重试键先随 pending 意图持久化。重启后仍恢复原尝试，不能因为重新生成 UUID 而重发未知请求。
        if (!runtime.hasPendingAction() && (failed || terminal && !Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))) {
            return base + ":RETRY:" + UUID.randomUUID();
        }
        throw new IllegalStateException("原平仓执行尚未完成恢复核实，禁止生成新的减仓尝试");
    }

    /**
     * 对已经挂载 Binance 条件单的退出信号，本地 MARKET 仅作为 fallback：
     * 保护单仍在交易所工作时不重复平仓；保护单已经触发时先以交易所持仓事实更新本地状态。
     */
    private boolean handleExchangeProtectedExit(ActiveRuntime runtime, StrategyContext context, ExitSignal exit) {
        boolean live = !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
        if (!live || exit.exchangeProtectionType() == null || exit.exchangeProtectionType().isBlank() || runtime.position == null) {
            return false;
        }
        runtime.position.setProtectionCycleKey(runtime.state.getPositionCycleKey());
        boolean fullRemainingClose = exit.quantityBase() == ExitSignal.QuantityBase.CURRENT
            && (exit.quantityRate() == null || exit.quantityRate().compareTo(BigDecimal.ONE) >= 0);
        boolean protectionsQuiesced = fullRemainingClose
            ? protectionOrderService.quiesceCycleProtections(runtime.credential.getId(), runtime.position)
            : protectionOrderService.prepareLocalExit(runtime.credential.getId(), runtime.position, exit.exchangeProtectionType());
        if (!protectionsQuiesced) {
            runtime.state.setRecoveryRequired(true);
            // 全平前必须精确核实本周期所有条件单；任何触发中或未知状态都禁止重复提交减仓。
            stateService.save(runtime.state);
            return true;
        }
        BigDecimal firstExecuted = protectionOrderService.firstTakeProfitExecutedQuantity(runtime.credential.getId(), runtime.position);

        QuantPosition before = runtime.position;
        QuantPosition refreshed;
        try {
            refreshed = loadPosition(runtime.credential, runtime.symbol.getSymbol(), executionService.toCredential(runtime.credential));
        } catch (RuntimeException ex) {
            // 保护单状态与持仓事实都无法确认时绝不盲目再发一笔减仓单，等待 REST/UserData 恢复。
            if (runtime.state != null) {
                runtime.state.setRecoveryRequired(true);
                stateService.save(runtime.state);
            }
            return true;
        }
        if (refreshed == null) {
            blockCloseCandle(runtime, context.klineOpenTime());
            runtime.position = null;
            recordPositionDecrease(runtime, before, before.getQuantity(), "持仓关闭；本地同时满足退出条件：" + exit.reason());
            BigDecimal closePrice = context.currentPrice();
            BigDecimal profitRate = leveragedReturnRate(runtime, before.getPositionSide(), closePrice, before.getEntryPrice());
            BigDecimal profitAmount = calculateProfitAmount(before.getPositionSide(), closePrice, before.getEntryPrice(), before.getQuantity());
            notifyCloseSafely(runtime, before.getPositionSide(), before.getQuantity(), before.getEntryPrice(), closePrice, profitAmount, profitRate,
                "EXCHANGE_" + exit.type(), "Binance 条件单已执行并关闭持仓：" + exit.reason());
            if (!cancelStaleProtection(runtime)) {
                return true;
            }
            if (runtime.state != null) {
                stateService.markClosed(runtime.state);
                runtime.state = stateService.findByInstance(runtime.instance.getId());
            }
            warmEntryProtectionCleanupIfReady(runtime);
            return true;
        }
        BigDecimal totalFirst = firstExecuted.add(runtime.state.getFirstTakeProfitLocalExecutedQty() == null ? BigDecimal.ZERO :
runtime.state.getFirstTakeProfitLocalExecutedQty());
        if (runtime.state.getInitialPositionQty() != null && refreshed.getQuantity().compareTo(runtime.state.getInitialPositionQty().subtract(totalFirst).max(BigDecimal.ZERO)) > 0) {
            runtime.state.setRecoveryRequired(true);
            runtime.state.setUnsafeRecovery(true);
            stateService.save(runtime.state);
            return true;
        }
        PositionProtectionState.confirmExchangeFirstProfit(runtime.state, firstExecuted);
        stateService.save(runtime.state);
        if (before.getQuantity() != null && refreshed.getQuantity() != null && refreshed.getQuantity().compareTo(before.getQuantity()) < 0) {
            BigDecimal closedQty = before.getQuantity().subtract(refreshed.getQuantity());
            recordPositionDecrease(runtime, before, closedQty, "保护条件单已确认成交，按剩余目标补平");

            BigDecimal closePrice = context.currentPrice() != null ? context.currentPrice() : (refreshed.getMarkPrice() != null ? refreshed.getMarkPrice() :
before.getEntryPrice());
            BigDecimal profitRate = leveragedReturnRate(runtime, before.getPositionSide(), closePrice, before.getEntryPrice());
            BigDecimal profitAmount = calculateProfitAmount(before.getPositionSide(), closePrice, before.getEntryPrice(), closedQty);

            notifyCloseSafely(runtime, before.getPositionSide(), closedQty, before.getEntryPrice(), closePrice, profitAmount, profitRate, "EXCHANGE_" + exit.type(),
                "Binance 条件单已执行部分减仓：" + exit.reason());
        }
        if (before.getQuantity() != null && refreshed.getQuantity() != null && refreshed.getQuantity().compareTo(before.getQuantity()) > 0) {
            // 出现外部加仓/事实异常时不按旧数量继续 fallback，交给恢复链路处理。
            runtime.position = refreshed;
            if (runtime.state != null) {
                runtime.state.setRecoveryRequired(true);
                stateService.save(runtime.state);
            }
            return true;
        }
        runtime.position = refreshed;
        runtime.position.setProtectionCycleKey(runtime.state.getPositionCycleKey());
        runtime.state.setPositionQty(refreshed.getQuantity());
        if (exit.markFirstTakeProfitTriggered() && Boolean.TRUE.equals(runtime.state.getFirstTakeProfitTriggered())) {
            // 首次止盈已由交易所部分成交；立即按刷新后的剩余持仓重建阶梯止盈数量。
            syncPluginProtections(runtime, context);
            return true;
        }
        return false;
    }

    /**
     * 构建不暴露基础设施依赖的 StrategyContext 快照。
     */
    private StrategyContext buildContext(ActiveRuntime runtime, BigDecimal price, ExchangeGateway.MarketEvent event) {
        QuantPosition position = runtime.position;
        int leverage = runtime.state != null && runtime.state.getFrozenLeverage() != null ? runtime.state.getFrozenLeverage() : runtime.strategySymbol.getLeverage() == null ?
         runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
        return new StrategyContext(runtime.symbol.getSymbol(), position == null ? null : position.getPositionSide(), position == null ? null :
 runtime.state != null && runtime.state.getEntryPrice() != null ? runtime.state.getEntryPrice() : position.getEntryPrice(), price, runtime.market.referencePrice(),
runtime.market.previousKlineOpenPrice(), runtime.market.currentKlineOpen(), runtime.market.currentKlineClosed(), event.eventTime() == null ? Instant.now() :
           event.eventTime(), position == null ? BigDecimal.ZERO : position.getQuantity(), runtime.state == null || runtime.state.getInitialPositionQty() == null ?
            (position == null ? BigDecimal.ZERO : position.getQuantity()) : runtime.state.getInitialPositionQty(), position == null ? BigDecimal.ZERO : position.getMargin(),
             leverage, runtime.state == null ? null : runtime.state.getHighestPriceSinceEntry(), runtime.state == null ? null : runtime.state.getLowestPriceSinceEntry(),
            runtime.state != null && Boolean.TRUE.equals(runtime.state.getFirstTakeProfitTriggered()), runtime.state == null || runtime.state.getHighestStep() == null ? 0 :
               runtime.state.getHighestStep(), runtime.latestMarkPrice != null ? runtime.latestMarkPrice : position == null ? null : position.getMarkPrice());
    }

    /**
     * 读取开仓时冻结的策略参数。
     */
    private Map<String, Object> frozenParams(ActiveRuntime runtime) {
        if (runtime.state == null || runtime.state.getStrategyParamsSnapshot() == null || runtime.state.getStrategyParamsSnapshot().isBlank()) {
            return runtime.plugin.currentPositionParams(runtime.params);
        }
        Map<String, Object> frozen = parseParams(runtime.state.getStrategyParamsSnapshot());
        return StrategyPositionSnapshot.resolve(runtime.plugin, frozen);
    }

    /**
     * 在发送开仓执行前持久化待确认动作。
     */
    private QuantStrategyPositionState preparePendingStateForOpen(ActiveRuntime runtime, String direction, BigDecimal quantity, BigDecimal price, Instant klineOpenTime,
     String idempotencyKey, long expectedCleanupGeneration, long expectedCleanupEpoch) {
        QuantStrategyPositionState state;
        synchronized (runtime) {
            StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot = runtime.leaseSnapshot;
            if (runtime.closed || !runtime.runtimeEnabled || Boolean.FALSE.equals(runtime.strategySymbol.getRuntimeEnabled())
                || runtime.protectionOnly || runtime.position != null || runtime.hasPendingAction()
                || !runtime.positionFactsReady || runtime.protectionSyncing.get() || runtime.protectionCleanupPending
                || runtime.protectionDegraded
                || runtime.state != null && (Boolean.TRUE.equals(runtime.state.getRecoveryRequired())
                    || Boolean.TRUE.equals(runtime.state.getUnsafeRecovery()))
                || runtime.plugin.requiresEntryProtectionCleanup() && (runtime.entryProtectionCleanupGeneration.get() != expectedCleanupGeneration
                    || !runtime.entryProtectionCleanupReady
                    || runtime.entryProtectionCleanupProofGeneration != expectedCleanupGeneration
                    || runtime.entryProtectionCleanupEpoch != expectedCleanupEpoch
                    || !isLeaseSnapshotValid(leaseSnapshot) || leaseSnapshot.epoch() != expectedCleanupEpoch)) {
                throw new IllegalStateException("开仓前 Runtime 状态、持仓事实或保护清理证明已失效");
            }
            state = new QuantStrategyPositionState();
            if (runtime.state != null) {
                // OPEN_PENDING 持久化成功前不修改 Runtime 正在使用的状态实体。
                BeanUtils.copyProperties(runtime.state, state);
            }
            state.setInstanceId(runtime.instance.getId());
            // 该临界区是准入证明与 OPEN_PENDING 周期转换的线性化边界。
            invalidateEntryProtectionCleanup(runtime);
            state.setPositionId(null);
            PositionProtectionState.startCycle(state, runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage(),
                runtime.strategySymbol.getStopLossRatio(), price);
            state.setStatus("OPEN_PENDING");
            state.setDirection(direction);
            state.setEntryPrice(price);
            state.setPositionQty(quantity);
            state.setInitialPositionQty(quantity);
            state.setMaximumReturnRate(BigDecimal.ZERO);
            state.setPendingAction("OPEN");
            state.setPendingIdempotencyKey(idempotencyKey);
            state.setPendingOrderTime(System.currentTimeMillis());
            state.setPendingNotFoundConfirmations(0);
            state.setRecoveryRequired(false);
            state.setUnsafeRecovery(false);
            runtime.openDispatchInProgress = true;
        }
        runtime.lastProtectionTarget = null;
        runtime.partialOpenProtectionVerified = false;
        runtime.maximumReturnRatePersistencePending = false;
        state.setInitialMargin(price.multiply(quantity).divide(BigDecimal.valueOf(Math.max(1, runtime.strategySymbol.getLeverage() == null ?
         runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage())), 16, RoundingMode.HALF_UP));
        Map<String, Object> snapshotParams = runtime.plugin.freezePositionParams(runtime.params);
        state.setStrategyParamsSnapshot(writeParams(StrategyPositionSnapshot.withPluginVersion(runtime.plugin, snapshotParams)));
        BigDecimal frozenStopLossRatio = runtime.plugin.frozenStopLossRatio(snapshotParams);
        state.setFrozenStopLossRatio(frozenStopLossRatio != null ? frozenStopLossRatio : resolveHardStopRatio(runtime));
        stateService.save(state);
        synchronized (runtime) {
            runtime.state = state;
        }
        return state;
    }

    /**
     * 在发送退出执行前持久化待确认动作。
     */
    private QuantStrategyPositionState preparePendingStateForExit(ActiveRuntime runtime, String type, BigDecimal quantity, Instant klineOpenTime, String idempotencyKey) {
        QuantStrategyPositionState state = runtime.state == null ? new QuantStrategyPositionState() : runtime.state;
        state.setInstanceId(runtime.instance.getId());
        state.setStatus("EXIT_PENDING");
        state.setPositionId(runtime.position.getId());
        state.setDirection(runtime.position.getPositionSide());
        state.setPositionQty(runtime.position.getQuantity());
        state.setPendingAction(type);
        state.setPendingIdempotencyKey(idempotencyKey);
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setPendingNotFoundConfirmations(0);
        stateService.save(state);
        return state;
    }

    /**
     * 恢复 OPEN/CLOSE 的未知执行状态。订单仍在交易所活动态时绝不能把本地状态强行关闭。
     */
    private boolean reconcilePendingExecution(ActiveRuntime runtime) {
        QuantStrategyPositionState expectedState;
        List<Object> expectedPending;
        String expectedDirection;
        synchronized (runtime) {
            if (runtime.closed || !runtime.hasPendingAction()) {
                return false;
            }
            if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction()) && runtime.openDispatchInProgress) {
                // OPEN_PENDING 在执行服务创建幂等记录前就已持久化；在统一派发调用完成前，
                // 不得把“执行记录暂时不存在”误判为一次 UNKNOWN 执行。
                return true;
            }
            if ("PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                return reconcilePaperPendingExecution(runtime);
            }
            expectedState = runtime.state;
            expectedPending = pendingIdentity(expectedState);
            expectedDirection = expectedState.getDirection();
        }
        PendingExecutionTiming timing = new PendingExecutionTiming();
        boolean closeNotExecutedProven = false;
        String closeNotExecutedReason = "NOT_ELIGIBLE";
        try {
            // 网络读取不持有行情锁；只有读取完成且待确认身份未变时才提交恢复结果。
            String key = (String) expectedPending.get(1);
            QuantExecutionRecord execution = null;
            long queryStartedAt = System.nanoTime();
            try {
                execution = key == null || key.isBlank() ? null : executionRecordService.find(runtime.credential.getId(), key);
            } finally {
                timing.executionRecordMs += pendingExecutionElapsedMillis(queryStartedAt);
            }
            timing.executionFound = execution != null;
            Long orderId = (Long) expectedPending.get(2);
            String clientOrderId = (String) expectedPending.get(3);
            if (execution != null) {
                if (orderId == null) {
                    orderId = execution.getExchangeOrderId();
                }
                if (clientOrderId == null || clientOrderId.isBlank()) {
                    clientOrderId = execution.getClientOrderId();
                }
            }
            long credentialStartedAt = System.nanoTime();
            ExchangeGateway.Credential credential;
            try {
                credential = executionService.toCredential(runtime.credential);
            } finally {
                timing.credentialResolveMs += pendingExecutionElapsedMillis(credentialStartedAt);
            }
            ExchangeGateway.OrderSnapshot order = null;
            String orderQueryFailure = null;
            boolean exactOrderQueryAttempted = orderId != null || clientOrderId != null && !clientOrderId.isBlank();
            boolean historicalOrderAbsenceConfirmed = false;
            if (exactOrderQueryAttempted) {
                queryStartedAt = System.nanoTime();
                try {
                    order = gateway.queryOrder(credential, runtime.symbol.getSymbol(), orderId, clientOrderId);
                } catch (RuntimeException ex) {
                    // 查询异常不是“订单不存在”；记录诊断并保持 UNKNOWN，不因异常尝试重发交易。
                    orderQueryFailure = ex.getClass().getSimpleName();
                } finally {
                    timing.exactOrderMs += pendingExecutionElapsedMillis(queryStartedAt);
                }
                // 当前活动订单列表只是精确订单查询的备用路径，未找到时不必每 5 秒重复扫描。
                // 每 3 次精确查询才扫描一次活动订单；历史订单则每 6 次查询一次，以控制 REST 权重。
                int priorNotFound = expectedState.getPendingNotFoundConfirmations() == null ? 0 : expectedState.getPendingNotFoundConfirmations();
                if (order == null && orderQueryFailure == null && (priorNotFound + 1) % 3 == 0) {
                    queryStartedAt = System.nanoTime();
                    try {
                        order = findPendingOrderInOpenOrders(credential, runtime.symbol.getSymbol(), orderId, clientOrderId);
                    } catch (RuntimeException ex) {
                        orderQueryFailure = "openOrders " + ex.getClass().getSimpleName();
                    } finally {
                        timing.openOrdersMs += pendingExecutionElapsedMillis(queryStartedAt);
                    }
                }
                // 当前活动订单只覆盖仍处于活动态的订单。若下单响应丢失而订单已成交/撤销，
                // 仅反复查活动订单会永久停留在 UNKNOWN。每 6 次未找到才查询历史，且只接受
                // 交易对、订单 ID、客户订单 ID 完全匹配的正向事实。
                if (order == null && orderQueryFailure == null && (priorNotFound + 1) % 6 == 0) {
                    queryStartedAt = System.nanoTime();
                    try {
                        order = findPendingOrderInHistory(credential, runtime.symbol.getSymbol(), orderId, clientOrderId,
                            expectedState.getPendingOrderTime());
                    } catch (RuntimeException ex) {
                        orderQueryFailure = "orderHistory " + ex.getClass().getSimpleName();
                    } finally {
                        timing.historicalOrderMs += pendingExecutionElapsedMillis(queryStartedAt);
                    }
                    historicalOrderAbsenceConfirmed = order == null && orderQueryFailure == null;
                }
            }
            List<ExchangeGateway.PositionSnapshot> snapshots = null;
            if (order == null || isActivePendingOrder(order.status()) || "FILLED".equalsIgnoreCase(order.status())
                || Set.of("CANCELED", "EXPIRED", "REJECTED").contains(order.status() == null ? "" : order.status().toUpperCase(java.util.Locale.ROOT))) {
                // 订单查询之后再读取持仓，防止用成交之前的快照解除待确认保护。
                queryStartedAt = System.nanoTime();
                try {
                    snapshots = reconciliationService.refreshSymbolPosition(runtime.credential, runtime.symbol.getSymbol(), credential);
                } finally {
                    timing.positionSnapshotMs += pendingExecutionElapsedMillis(queryStartedAt);
                    timing.positionSnapshotQueries++;
                }
            }
            boolean exchangeFlatSnapshot = isVerifiedFlatSnapshot(snapshots, runtime.symbol.getSymbol());
            String pendingAction = Objects.toString(expectedPending.get(0), "");
            if (order != null && isActivePendingOrder(order.status()) && !"OPEN".equalsIgnoreCase(pendingAction)
                && exchangeFlatSnapshot && orderQueryFailure == null
                && hasExactPendingOrderIdentity(order, runtime.symbol.getSymbol(), orderId, clientOrderId)) {
                boolean leaseAcquired;
                synchronized (runtime) {
                    if (runtime.closed || runtime.state != expectedState
                        || !Objects.equals(expectedPending, pendingIdentity(runtime.state))) {
                        runtime.reconcileRequested.set(true);
                        return true;
                    }
                    leaseAcquired = leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(),
                        runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion());
                }
                if (leaseAcquired) {
                    try {
                        String cancelKey = "STRATEGY:CANCEL:" + runtime.credential.getId() + ":"
                            + runtime.symbol.getSymbol().toUpperCase(java.util.Locale.ROOT) + ":" + order.orderId();
                        executionService.cancelByRuntime(runtime.credential.getId(), runtime.symbol.getSymbol(), order.orderId(),
                            order.clientOrderId(), cancelKey);
                        ExchangeGateway.OrderSnapshot terminalOrder = gateway.queryOrder(credential, runtime.symbol.getSymbol(),
                            order.orderId(), order.clientOrderId());
                        if (!hasExactPendingOrderIdentity(terminalOrder, runtime.symbol.getSymbol(), order.orderId(), order.clientOrderId())
                            || !isTerminalPendingOrder(terminalOrder.status())) {
                            orderQueryFailure = "CANCEL_NOT_TERMINAL";
                        } else {
                            List<ExchangeGateway.PositionSnapshot> afterCancelSnapshots =
                                reconciliationService.refreshSymbolPosition(runtime.credential, runtime.symbol.getSymbol(), credential);
                            if (afterCancelSnapshots == null) {
                                orderQueryFailure = "CANCEL_POSITION_SNAPSHOT_UNKNOWN";
                            } else {
                                order = terminalOrder;
                                snapshots = afterCancelSnapshots;
                                exchangeFlatSnapshot = isVerifiedFlatSnapshot(snapshots, runtime.symbol.getSymbol());
                                log.info("交易所空仓时已撤销残留退出订单 instanceId={} credentialId={} symbol={} orderId={} finalStatus={} flatAfterCancel={}",
                                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                                    terminalOrder.orderId(), terminalOrder.status(), exchangeFlatSnapshot);
                            }
                        }
                    } catch (RuntimeException ex) {
                        orderQueryFailure = "cancelExitOrder " + ex.getClass().getSimpleName();
                        log.warn("交易所已空仓但残留退出订单撤销未确认，保持策略开仓阻断 instanceId={} credentialId={} symbol={} orderId={} errorType={}",
                            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), order.orderId(),
                            ex.getClass().getSimpleName());
                    }
                } else {
                    orderQueryFailure = "STRATEGY_LEASE_NOT_HELD_BEFORE_EXIT_CANCEL";
                }
            }
            boolean closedOpenProven = false;
            if (order != null && "FILLED".equalsIgnoreCase(order.status()) && "OPEN".equals(expectedPending.get(0)) && snapshots != null && snapshots.stream().allMatch(p -> p.quantity() != null && p.quantity().signum() == 0)) {
                Instant from = expectedPending.get(4) instanceof Long time ? Instant.ofEpochMilli(time) : order.updateTime();
                Instant to = Instant.now();
                // 成交接口窗口有限；缺少完整历史或双向持仓归属时保留 pending，不能仅凭空仓放行。
                queryStartedAt = System.nanoTime();
                ExchangeGateway.PositionMode positionMode;
                try {
                    positionMode = gateway.queryPositionMode(credential);
                } finally {
                    timing.positionModeMs += pendingExecutionElapsedMillis(queryStartedAt);
                }
                if (from != null && !from.isAfter(to) && from.isAfter(to.minusSeconds(6 * 24 * 3600)) && positionMode != null && !positionMode.hedgeMode()) {
                    queryStartedAt = System.nanoTime();
                    List<ExchangeGateway.TradeSnapshot> trades;
                    try {
                        trades = gateway.queryTrades(credential, runtime.symbol.getSymbol(), new ExchangeGateway.TimeRange(from, to));
                    } finally {
                        timing.tradeHistoryMs += pendingExecutionElapsedMillis(queryStartedAt);
                    }
                    closedOpenProven = closedPendingOpenProven(order, expectedDirection, trades);
                    if (closedOpenProven) {
                        // 成交证明读取之后再次确认空仓，避免使用旧的持仓快照提交恢复。
                        queryStartedAt = System.nanoTime();
                        try {
                            snapshots = reconciliationService.refreshSymbolPosition(runtime.credential, runtime.symbol.getSymbol(), credential);
                        } finally {
                            timing.positionSnapshotMs += pendingExecutionElapsedMillis(queryStartedAt);
                            timing.positionSnapshotQueries++;
                        }
                        closedOpenProven =
                            snapshots != null && snapshots.stream().allMatch(p -> runtime.symbol.getSymbol().equalsIgnoreCase(p.symbol()) && p.quantity() != null && p.quantity().signum() == 0);
                    }
                }
            }
            boolean closedCloseProven = false;
            String closeProofReason = "NOT_ELIGIBLE";
            int closeProofTradeCount = 0;
            BigDecimal closeProofCloseQuantity = BigDecimal.ZERO;
            BigDecimal closeProofIncreaseQuantity = BigDecimal.ZERO;
            BigDecimal closeProofRemainingQuantity = expectedState.getPositionQty();
            Instant pendingOrderInstant = expectedState.getPendingOrderTime() == null ? null
                : Instant.ofEpochMilli(expectedState.getPendingOrderTime());
            Instant executionCreatedAtInstant = execution == null || execution.getCreatedAt() == null ? null
                : execution.getCreatedAt().toInstant(java.time.ZoneOffset.UTC);
            // openedAt is persisted as Beijing local time. Query from one minute before it so the
            // opening fill is included even when state persistence follows the exchange fill.
            Instant from = resolveCloseProofStartTime(expectedState.getOpenedAt(), expectedState.getPendingOrderTime(),
                execution == null ? null : execution.getCreatedAt());
            String closeProofTimeSource = expectedState.getOpenedAt() != null ? "POSITION_OPENED_AT_SHANGHAI_MINUS_60S"
                : pendingOrderInstant != null ? "PENDING_ORDER_EPOCH"
                : executionCreatedAtInstant != null ? "EXECUTION_CREATED_AT_UTC" : "MISSING";
            Instant to = Instant.now();
            long closeProofWindowAgeMillis = from == null ? -1L : to.toEpochMilli() - from.toEpochMilli();
            long closeProofCutoffEpochMillis = to.minusSeconds(6 * 24 * 3600L).toEpochMilli();
            if (pendingOrderInstant != null && executionCreatedAtInstant != null
                && Math.abs(pendingOrderInstant.toEpochMilli() - executionCreatedAtInstant.toEpochMilli()) > 60_000L) {
                log.warn("待确认退出时间字段不一致，优先使用 epoch 时间 instanceId={} symbol={} pendingOrderTime={} executionCreatedAt={} differenceMillis={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), pendingOrderInstant, executionCreatedAtInstant,
                    pendingOrderInstant.toEpochMilli() - executionCreatedAtInstant.toEpochMilli());
            }
            boolean closeOrderTerminal = order == null || isTerminalPendingOrder(order.status());
            boolean supportsCloseProof = "LIVE".equalsIgnoreCase(runtime.credential.getRunMode())
                || "TESTNET".equalsIgnoreCase(runtime.credential.getRunMode());
            if (closeOrderTerminal && supportsCloseProof && !"OPEN".equalsIgnoreCase((String) expectedPending.get(0))
                && exchangeFlatSnapshot && expectedState.getPositionQty() != null
                && expectedState.getPositionQty().signum() > 0 && from != null) {
                try {
                    if (from.toEpochMilli() >= closeProofCutoffEpochMillis && !from.isAfter(to)) {
                        queryStartedAt = System.nanoTime();
                        ExchangeGateway.PositionMode positionMode;
                        try {
                            positionMode = gateway.queryPositionMode(credential);
                        } finally {
                            timing.positionModeMs += pendingExecutionElapsedMillis(queryStartedAt);
                        }
                        queryStartedAt = System.nanoTime();
                        List<ExchangeGateway.OrderSnapshot> openOrders;
                        try {
                            openOrders = gateway.queryOrders(credential, runtime.symbol.getSymbol());
                        } finally {
                            timing.openOrdersMs += pendingExecutionElapsedMillis(queryStartedAt);
                        }
                        if (positionMode == null) {
                            closeProofReason = "POSITION_MODE_UNKNOWN";
                        } else if (openOrders == null) {
                            closeProofReason = "OPEN_ORDERS_UNKNOWN";
                        } else if (!openOrders.isEmpty()) {
                            closeProofReason = "OPEN_ORDERS_PRESENT";
                        } else {
                            queryStartedAt = System.nanoTime();
                            List<ExchangeGateway.TradeSnapshot> trades;
                            try {
                                // Binance gateway 只有在完整分页成功后才返回；截断、重复或未知结果会抛异常。
                                trades = gateway.queryTrades(credential, runtime.symbol.getSymbol(), new ExchangeGateway.TimeRange(from, to));
                            } finally {
                                timing.tradeHistoryMs += pendingExecutionElapsedMillis(queryStartedAt);
                            }
                            BigDecimal expectedCycleQuantity = expectedState.getInitialPositionQty() != null
                                ? expectedState.getInitialPositionQty() : expectedState.getPositionQty();
                            CloseProofResult proof = evaluatePendingCloseProof(runtime.symbol.getSymbol(), expectedDirection,
                                expectedCycleQuantity, positionMode, trades, from, to);
                            closeProofReason = proof.reason();
                            closeProofTradeCount = proof.tradeCount();
                            closeProofCloseQuantity = proof.closeQuantity();
                            closeProofIncreaseQuantity = proof.increaseQuantity();
                            closeProofRemainingQuantity = proof.remainingQuantity();
                            if (proof.proven()) {
                                queryStartedAt = System.nanoTime();
                                List<ExchangeGateway.PositionSnapshot> finalSnapshots;
                                try {
                                    finalSnapshots = reconciliationService.refreshSymbolPosition(
                                        runtime.credential, runtime.symbol.getSymbol(), credential);
                                } finally {
                                    timing.positionSnapshotMs += pendingExecutionElapsedMillis(queryStartedAt);
                                    timing.positionSnapshotQueries++;
                                }
                                queryStartedAt = System.nanoTime();
                                List<ExchangeGateway.OrderSnapshot> finalOpenOrders;
                                try {
                                    finalOpenOrders = gateway.queryOrders(credential, runtime.symbol.getSymbol());
                                } finally {
                                    timing.openOrdersMs += pendingExecutionElapsedMillis(queryStartedAt);
                                }
                                snapshots = finalSnapshots;
                                exchangeFlatSnapshot = isVerifiedFlatSnapshot(finalSnapshots, runtime.symbol.getSymbol());
                                closedCloseProven = exchangeFlatSnapshot && finalOpenOrders != null && finalOpenOrders.isEmpty();
                                if (!closedCloseProven) {
                                    closeProofReason = finalOpenOrders == null ? "FINAL_OPEN_ORDERS_UNKNOWN"
                                        : !finalOpenOrders.isEmpty() ? "FINAL_OPEN_ORDERS_PRESENT" : "FINAL_POSITION_NOT_FLAT";
                                } else {
                                    closeProofReason = "COMPLETE_TRADE_HISTORY_AND_FINAL_FLAT_CONFIRMED";
                                }
                            }
                        }
                    } else {
                        closeProofReason = "TRADE_TIME_WINDOW_OUT_OF_RANGE";
                    }
                } catch (RuntimeException ex) {
                    closeProofReason = "EXCHANGE_QUERY_FAILED:" + ex.getClass().getSimpleName();
                    orderQueryFailure = "closeFlatProof " + ex.getClass().getSimpleName();
                }
            } else if (closeOrderTerminal && supportsCloseProof) {
                closeProofReason = !exchangeFlatSnapshot ? "POSITION_NOT_CONFIRMED_FLAT"
                    : expectedState.getPositionQty() == null || expectedState.getPositionQty().signum() <= 0 ? "LOCAL_POSITION_QUANTITY_INVALID"
                    : expectedPending.get(0) == null || "OPEN".equalsIgnoreCase(String.valueOf(expectedPending.get(0))) ? "NOT_A_CLOSE_ACTION"
                    : from == null ? "EXECUTION_TIME_MISSING" : "NOT_ELIGIBLE";
            }
            if (historicalOrderAbsenceConfirmed && order == null && orderQueryFailure == null
                && "TESTNET".equalsIgnoreCase(runtime.credential.getRunMode())
                && execution != null
                && "CLOSE".equalsIgnoreCase(execution.getOperationType())
                && ("UNKNOWN".equalsIgnoreCase(execution.getExecutionStatus())
                    || executionRecordService.hasVerifiedCloseAbsence(execution))
                && execution.getExchangeOrderId() == null
                && (execution.getExchangeOrderStatus() == null || execution.getExchangeOrderStatus().isBlank())
                && Objects.equals(execution.getCredentialId(), runtime.credential.getId())
                && Objects.equals(execution.getStrategyInstanceId(), runtime.instance.getId())
                && Objects.equals(execution.getSymbol(), runtime.symbol.getSymbol())
                && Objects.equals(execution.getIdempotencyKey(), expectedState.getPendingIdempotencyKey())
                && clientOrderId != null && !clientOrderId.isBlank()
                && Objects.equals(execution.getClientOrderId(), clientOrderId)
                && orderId == null
                && expectedState.getPositionId() != null
                && expectedState.getPositionCycleKey() != null && !expectedState.getPositionCycleKey().isBlank()
                && expectedState.getPositionQty() != null && expectedState.getPositionQty().signum() > 0
                && Set.of("LONG", "SHORT").contains(expectedDirection == null ? "" : expectedDirection.toUpperCase(java.util.Locale.ROOT))) {
                Instant closeAttemptStartedAt = resolvePendingCloseAttemptStartTime(expectedState.getPendingOrderTime(), execution.getCreatedAt());
                Instant proofTo = Instant.now();
                Instant proofCutoff = proofTo.minusSeconds(6 * 24 * 3600L);
                if (closeAttemptStartedAt == null || !closeAttemptStartedAt.isAfter(proofCutoff)
                    || closeAttemptStartedAt.isAfter(proofTo)) {
                    closeNotExecutedReason = "CLOSE_ATTEMPT_TIME_OUT_OF_RANGE";
                } else {
                    try {
                        queryStartedAt = System.nanoTime();
                        ExchangeGateway.PositionMode positionMode;
                        try {
                            positionMode = gateway.queryPositionMode(credential);
                        } finally {
                            timing.positionModeMs += pendingExecutionElapsedMillis(queryStartedAt);
                        }

                        queryStartedAt = System.nanoTime();
                        List<ExchangeGateway.OrderSnapshot> openOrders;
                        try {
                            openOrders = gateway.queryOrders(credential, runtime.symbol.getSymbol());
                        } finally {
                            timing.openOrdersMs += pendingExecutionElapsedMillis(queryStartedAt);
                        }

                        queryStartedAt = System.nanoTime();
                        try {
                            snapshots = reconciliationService.refreshSymbolPosition(runtime.credential, runtime.symbol.getSymbol(), credential);
                        } finally {
                            timing.positionSnapshotMs += pendingExecutionElapsedMillis(queryStartedAt);
                            timing.positionSnapshotQueries++;
                        }

                        proofTo = Instant.now();
                        Instant proofFrom = closeAttemptStartedAt.minusMillis(1_000L);
                        queryStartedAt = System.nanoTime();
                        List<ExchangeGateway.TradeSnapshot> trades;
                        try {
                            // queryTrades 内部会拆分饱和时间窗口；不完整结果会抛异常，不能被解释为空成交。
                            trades = gateway.queryTrades(credential, runtime.symbol.getSymbol(), new ExchangeGateway.TimeRange(proofFrom, proofTo));
                        } finally {
                            timing.tradeHistoryMs += pendingExecutionElapsedMillis(queryStartedAt);
                        }

                        CloseNotExecutedProofResult proof = evaluatePendingCloseNotExecutedProof(
                            runtime.symbol.getSymbol(), expectedDirection, expectedState.getPositionQty(),
                            positionMode, openOrders, trades, snapshots, closeAttemptStartedAt, proofFrom, proofTo);
                        closeNotExecutedReason = proof.reason();
                        if (proof.proven()) {
                            closeNotExecutedProven = executionRecordService.recordVerifiedCloseAbsence(
                                execution, "完整交易所核验确认本次 CLOSE 请求未产生任何成交",
                                LocalDateTime.now(java.time.ZoneOffset.UTC));
                            if (closeNotExecutedProven) {
                                closeNotExecutedReason = "VERIFIED_AFTER_TWO_CHECKS";
                            } else if (executionRecordService.hasVerifiedAbsencePending(execution)) {
                                closeNotExecutedReason = "FIRST_CONFIRMATION_RECORDED";
                            } else {
                                closeNotExecutedReason = "VERIFICATION_NOT_PERSISTED";
                            }
                        }
                    } catch (RuntimeException ex) {
                        closeNotExecutedReason = "EXCHANGE_QUERY_FAILED:" + ex.getClass().getSimpleName();
                    }
                }
            }
            int closeProofConfirmations = expectedState.getPendingNotFoundConfirmations() == null ? 0 : expectedState.getPendingNotFoundConfirmations();
            if (closeOrderTerminal && supportsCloseProof && !"OPEN".equalsIgnoreCase((String) expectedPending.get(0))
                && closeProofConfirmations % 6 == 0) {
                log.warn("未知退出恢复核验诊断 instanceId={} symbol={} reason={} flatSnapshot={} tradeCount={} closeQty={} increaseQty={} remainingQty={} expectedCycleQty={} positionOpenedAt={} pendingOrderId={} clientOrderId={} executionId={} timeSource={} pendingOrderTime={} executionCreatedAt={} from={} to={} cutoff={} windowAgeMillis={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), closeProofReason, exchangeFlatSnapshot, closeProofTradeCount,
                    closeProofCloseQuantity, closeProofIncreaseQuantity, closeProofRemainingQuantity,
                    expectedState.getInitialPositionQty(), expectedState.getOpenedAt(), orderId, clientOrderId,
                    execution == null ? null : execution.getId(), closeProofTimeSource, pendingOrderInstant, executionCreatedAtInstant,
                    from, to, Instant.ofEpochMilli(closeProofCutoffEpochMillis), closeProofWindowAgeMillis);
            }
            runtime.lastPendingOrderQueryFailure = orderQueryFailure;
            timing.orderFound = order != null;
            timing.orderStatus = order == null ? null : order.status();
            timing.queryFailure = orderQueryFailure;
            if (decisionLogs != null && order != null) {
                long decisionLogStartedAt = System.nanoTime();
                try {
                    decisionLogs.order(runtime.credential.getId(), order);
                } finally {
                    timing.decisionLogMs += pendingExecutionElapsedMillis(decisionLogStartedAt);
                }
            }
            synchronized (runtime) {
                if (runtime.closed || runtime.state != expectedState || !Objects.equals(expectedPending, pendingIdentity(runtime.state))) {
                    runtime.reconcileRequested.set(true);
                    return true;
                }
                long leaseStartedAt = System.nanoTime();
                boolean leaseAcquired;
                try {
                    leaseAcquired = leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                        runtime.credential.getCredentialRuntimeVersion());
                } finally {
                    timing.finalLeaseCheckMs += pendingExecutionElapsedMillis(leaseStartedAt);
                }
                if (!leaseAcquired) {
                    return true;
                }
                long applyStartedAt = System.nanoTime();
                try {
                    return applyPendingExecution(runtime, execution, order, snapshots, closedOpenProven, closedCloseProven, closeNotExecutedProven);
                } finally {
                    timing.stateApplyMs += pendingExecutionElapsedMillis(applyStartedAt);
                }
            }
        } catch (RuntimeException ex) {
            timing.failure = ex.getClass().getSimpleName();
            throw ex;
        } finally {
            long totalMs = pendingExecutionElapsedMillis(timing.startedAt);
            if (totalMs >= 1_000L) {
                log.warn("待确认执行核实耗时拆分 instanceId={} credentialId={} symbol={} runMode={} action={} totalMs={} executionRecordMs={} credentialResolveMs={} exactOrderMs={} openOrdersMs={} historicalOrderMs={} positionSnapshotMs={} positionSnapshotQueries={} positionModeMs={} tradeHistoryMs={} decisionLogMs={} finalLeaseCheckMs={} stateApplyMs={} executionFound={} orderFound={} orderStatus={} queryFailure={} closeNotExecutedProven={} closeNotExecutedReason={} failure={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(), expectedPending.get(0),
                    totalMs, timing.executionRecordMs, timing.credentialResolveMs, timing.exactOrderMs, timing.openOrdersMs, timing.historicalOrderMs,
                    timing.positionSnapshotMs, timing.positionSnapshotQueries, timing.positionModeMs, timing.tradeHistoryMs, timing.decisionLogMs,
                    timing.finalLeaseCheckMs, timing.stateApplyMs, timing.executionFound,
                    timing.orderFound, timing.orderStatus, timing.queryFailure, closeNotExecutedProven, closeNotExecutedReason, timing.failure);
            }
        }
    }

    private static long pendingExecutionElapsedMillis(long startedAt) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
    }

    private static final class PendingExecutionTiming {
        private final long startedAt = System.nanoTime();
        private long executionRecordMs;
        private long credentialResolveMs;
        private long exactOrderMs;
        private long openOrdersMs;
        private long historicalOrderMs;
        private long positionSnapshotMs;
        private int positionSnapshotQueries;
        private long positionModeMs;
        private long tradeHistoryMs;
        private long decisionLogMs;
        private long finalLeaseCheckMs;
        private long stateApplyMs;
        private boolean executionFound;
        private boolean orderFound;
        private String orderStatus;
        private String queryFailure;
        private String failure;
    }

    /**
     * 精确查询返回订单不存在时，扫描当前活动订单作为只读备用发现路径。
     * 只有交易所返回的订单身份与本地待确认身份完全匹配才接受；该路径不会改变 UNKNOWN 的终态判定。
     */
    private ExchangeGateway.OrderSnapshot findPendingOrderInOpenOrders(ExchangeGateway.Credential credential, String symbol,
                                                                        Long orderId, String clientOrderId) {
        if ((orderId == null) && (clientOrderId == null || clientOrderId.isBlank())) {
            return null;
        }
        List<ExchangeGateway.OrderSnapshot> openOrders = gateway.queryOrders(credential, symbol);
        if (openOrders == null || openOrders.isEmpty()) {
            return null;
        }
        List<ExchangeGateway.OrderSnapshot> matches = openOrders.stream()
            .filter(Objects::nonNull)
            .filter(candidate -> candidate.symbol() != null && candidate.symbol().equalsIgnoreCase(symbol))
            .filter(candidate -> candidate.orderId() != null)
            .filter(candidate -> orderId == null || orderId.equals(candidate.orderId()))
            .filter(candidate -> clientOrderId == null || clientOrderId.isBlank()
                || clientOrderId.equals(candidate.clientOrderId()))
            .toList();
        if (matches.size() != 1) {
            if (!matches.isEmpty()) {
                log.warn("待确认订单备用发现结果不唯一，继续保持 UNKNOWN symbol={} orderId={} clientOrderId={} matches={}",
                    symbol, orderId, clientOrderId, matches.size());
            }
            return null;
        }
        ExchangeGateway.OrderSnapshot matched = matches.get(0);
        log.info("待确认订单通过活动订单列表精确发现 symbol={} orderId={} clientOrderId={} status={}",
            symbol, matched.orderId(), matched.clientOrderId(), matched.status());
        return matched;
    }

    /**
     * 在活动订单未发现时，从交易所历史订单中按完整订单身份补偿恢复。
     * 不能把历史接口成功但未匹配到订单当作“订单肯定未发送”；此方法只补充正向事实。
     */
    private ExchangeGateway.OrderSnapshot findPendingOrderInHistory(ExchangeGateway.Credential credential, String symbol,
                                                                      Long orderId, String clientOrderId, Long pendingOrderTime) {
        if (orderId == null && (clientOrderId == null || clientOrderId.isBlank())) {
            return null;
        }
        Instant now = Instant.now();
        Instant from = pendingOrderTime == null
            ? now.minusSeconds(24 * 3600L)
            : Instant.ofEpochMilli(pendingOrderTime).minusSeconds(60L);
        // Binance 历史订单查询窗口有上限；超出可查询范围时不能将“未找到”解释成终态。
        if (from.isBefore(now.minusSeconds(6 * 24 * 3600L))) {
            from = now.minusSeconds(6 * 24 * 3600L);
        }
        List<ExchangeGateway.OrderSnapshot> history = ExchangeHistoryCollector.collect(from, now, range ->
            gateway.queryOrderHistory(credential, symbol, range, 1000L));
        if (history == null || history.isEmpty()) {
            return null;
        }
        List<ExchangeGateway.OrderSnapshot> matches = history.stream()
            .filter(Objects::nonNull)
            .filter(candidate -> candidate.symbol() != null && candidate.symbol().equalsIgnoreCase(symbol))
            .filter(candidate -> candidate.orderId() != null)
            .filter(candidate -> orderId == null || orderId.equals(candidate.orderId()))
            .filter(candidate -> clientOrderId == null || clientOrderId.isBlank()
                || clientOrderId.equals(candidate.clientOrderId()))
            .toList();
        if (matches.size() != 1) {
            if (!matches.isEmpty()) {
                log.warn("待确认订单历史发现结果不唯一，继续保持 UNKNOWN symbol={} orderId={} clientOrderId={} matches={}",
                    symbol, orderId, clientOrderId, matches.size());
            }
            return null;
        }
        ExchangeGateway.OrderSnapshot matched = matches.get(0);
        log.info("待确认订单通过历史订单精确发现 symbol={} orderId={} clientOrderId={} status={}",
            symbol, matched.orderId(), matched.clientOrderId(), matched.status());
        return matched;
    }

    private List<Object> pendingIdentity(QuantStrategyPositionState state) {
        return Arrays.asList(state.getPendingAction(), state.getPendingIdempotencyKey(), state.getPendingOrderId(), state.getPendingClientOrderId(), state.getPendingOrderTime(),
         state.getStatus(), state.getPositionQty(), state.getPendingNotFoundConfirmations());
    }

    private static boolean isVerifiedFlatSnapshot(List<ExchangeGateway.PositionSnapshot> snapshots, String symbol) {
        return snapshots != null && snapshots.stream().allMatch(position -> position != null
            && symbol.equalsIgnoreCase(position.symbol()) && position.quantity() != null && position.quantity().signum() == 0);
    }

    private static boolean hasExactPendingOrderIdentity(ExchangeGateway.OrderSnapshot order, String symbol, Long expectedOrderId,
                                                         String expectedClientOrderId) {
        return order != null && symbol.equalsIgnoreCase(order.symbol()) && order.orderId() != null
            && (expectedOrderId == null || expectedOrderId.equals(order.orderId()))
            && order.clientOrderId() != null && !order.clientOrderId().isBlank()
            && (expectedClientOrderId == null || expectedClientOrderId.isBlank()
                || expectedClientOrderId.equals(order.clientOrderId()));
    }

    private static boolean isActivePendingOrder(String status) {
        return "NEW".equalsIgnoreCase(status) || "PARTIALLY_FILLED".equalsIgnoreCase(status);
    }

    private static boolean isTerminalPendingOrder(String status) {
        return "FILLED".equalsIgnoreCase(status) || "CANCELED".equalsIgnoreCase(status)
            || "EXPIRED".equalsIgnoreCase(status) || "REJECTED".equalsIgnoreCase(status);
    }

    /**
     * 证明未知退出订单对应的仓位已由交易所成交记录完全平掉。
     * Binance 成交接口单次最多返回 1000 条；达到上限视为可能截断，不作为恢复依据。
     */
    static Instant resolveCloseProofStartTime(LocalDateTime openedAt, Long pendingOrderTime,
                                                 LocalDateTime executionCreatedAt) {
        Instant openedAtInstant = openedAt == null ? null
            : openedAt.minusSeconds(60).atZone(ZoneId.of("Asia/Shanghai")).toInstant();
        Instant pendingInstant = pendingOrderTime == null || pendingOrderTime <= 0 ? null
            : Instant.ofEpochMilli(pendingOrderTime);
        if (openedAtInstant != null && pendingInstant != null) {
            return openedAtInstant.isBefore(pendingInstant) ? openedAtInstant : pendingInstant;
        }
        if (openedAtInstant != null) {
            return openedAtInstant;
        }
        if (pendingInstant != null) {
            return pendingInstant;
        }
        return executionCreatedAt == null ? null : executionCreatedAt.toInstant(java.time.ZoneOffset.UTC);
    }

    static Instant resolvePendingCloseAttemptStartTime(Long pendingOrderTime, LocalDateTime executionCreatedAt) {
        Instant pendingInstant = pendingOrderTime == null || pendingOrderTime <= 0 ? null
            : Instant.ofEpochMilli(pendingOrderTime);
        Instant executionInstant = executionCreatedAt == null ? null
            : executionCreatedAt.toInstant(java.time.ZoneOffset.UTC);
        if (pendingInstant == null) {
            return executionInstant;
        }
        if (executionInstant == null) {
            return pendingInstant;
        }
        return pendingInstant.isBefore(executionInstant) ? pendingInstant : executionInstant;
    }

    /**
     * 证明 TESTNET 的未知 CLOSE 请求没有产生任何成交。
     * 必须同时满足：普通活动委托完整为空、当前交易所持仓与发起前数量一致、
     * 从请求发起时间到核验时间没有该持仓方向的成交，且成交历史查询完整。
     */
    static CloseNotExecutedProofResult evaluatePendingCloseNotExecutedProof(
        String symbol, String direction, BigDecimal expectedRemainingQuantity,
        ExchangeGateway.PositionMode positionMode,
        List<ExchangeGateway.OrderSnapshot> openOrders,
        List<ExchangeGateway.TradeSnapshot> trades,
        List<ExchangeGateway.PositionSnapshot> snapshots,
        Instant attemptStartedAt, Instant from, Instant to) {
        if (symbol == null || symbol.isBlank()
            || !Set.of("LONG", "SHORT").contains(direction == null ? "" : direction.toUpperCase(java.util.Locale.ROOT))
            || expectedRemainingQuantity == null || expectedRemainingQuantity.signum() <= 0
            || positionMode == null || openOrders == null
            || attemptStartedAt == null || from == null || to == null
            || from.isAfter(attemptStartedAt) || attemptStartedAt.isAfter(to) || from.isAfter(to)) {
            return new CloseNotExecutedProofResult(false, "INVALID_INPUT", trades == null ? 0 : trades.size());
        }
        if (!openOrders.isEmpty()) {
            return new CloseNotExecutedProofResult(false, "OPEN_ORDERS_PRESENT", trades == null ? 0 : trades.size());
        }
        if (trades == null) {
            return new CloseNotExecutedProofResult(false, "TRADE_HISTORY_UNKNOWN", 0);
        }
        if (snapshots == null || snapshots.isEmpty()
            || snapshots.stream().anyMatch(snapshot -> snapshot == null || !symbol.equalsIgnoreCase(snapshot.symbol())
                || snapshot.quantity() == null || snapshot.side() == null || snapshot.side().isBlank())) {
            return new CloseNotExecutedProofResult(false, "POSITION_SNAPSHOT_INVALID", trades.size());
        }
        List<ExchangeGateway.PositionSnapshot> nonZeroPositions = snapshots.stream()
            .filter(snapshot -> snapshot.quantity().signum() != 0).toList();
        if (nonZeroPositions.size() != 1) {
            return new CloseNotExecutedProofResult(false, "POSITION_DIRECTION_AMBIGUOUS", trades.size());
        }
        ExchangeGateway.PositionSnapshot position = nonZeroPositions.get(0);
        boolean positionDirectionMatches = positionMode.hedgeMode()
            ? direction.equalsIgnoreCase(position.side())
            : "BOTH".equalsIgnoreCase(position.side())
                && ("LONG".equalsIgnoreCase(direction)
                    ? position.quantity().signum() > 0 : position.quantity().signum() < 0);
        if (!positionDirectionMatches
            || position.quantity().abs().compareTo(expectedRemainingQuantity) != 0) {
            return new CloseNotExecutedProofResult(false, "POSITION_QUANTITY_OR_DIRECTION_CHANGED", trades.size());
        }

        Set<Long> seenTradeIds = new HashSet<>();
        for (ExchangeGateway.TradeSnapshot trade : trades) {
            if (trade == null || trade.tradeId() == null || !seenTradeIds.add(trade.tradeId())
                || trade.orderId() == null || trade.time() == null
                || trade.time().isBefore(from) || trade.time().isAfter(to)
                || !symbol.equalsIgnoreCase(trade.symbol())
                || trade.quantity() == null || trade.quantity().signum() <= 0
                || !("BUY".equalsIgnoreCase(trade.side()) || "SELL".equalsIgnoreCase(trade.side()))) {
                return new CloseNotExecutedProofResult(false, "TRADE_HISTORY_INVALID_OR_DUPLICATE", trades.size());
            }
            if (positionMode.hedgeMode()) {
                if (trade.positionSide() == null || trade.positionSide().isBlank()) {
                    return new CloseNotExecutedProofResult(false, "HEDGE_TRADE_POSITION_SIDE_MISSING", trades.size());
                }
                if (!direction.equalsIgnoreCase(trade.positionSide())) {
                    continue;
                }
            } else if (trade.positionSide() != null && !trade.positionSide().isBlank()
                && !"BOTH".equalsIgnoreCase(trade.positionSide())) {
                return new CloseNotExecutedProofResult(false, "ONE_WAY_TRADE_POSITION_SIDE_MISMATCH", trades.size());
            }
            if (!trade.time().isBefore(attemptStartedAt)) {
                return new CloseNotExecutedProofResult(false, "TRADE_AFTER_CLOSE_ATTEMPT", trades.size());
            }
        }
        return new CloseNotExecutedProofResult(true, "NO_TRADE_AFTER_CLOSE_ATTEMPT", trades.size());
    }

    record CloseNotExecutedProofResult(boolean proven, String reason, int tradeCount) {
    }

    static boolean closedPendingCloseProven(String symbol, String direction, BigDecimal expectedCycleQuantity,
                                            ExchangeGateway.PositionMode positionMode,
                                            List<ExchangeGateway.TradeSnapshot> trades, Instant from, Instant to) {
        return evaluatePendingCloseProof(symbol, direction, expectedCycleQuantity, positionMode, trades, from, to).proven();
    }

    static CloseProofResult evaluatePendingCloseProof(String symbol, String direction, BigDecimal expectedCycleQuantity,
                                                       ExchangeGateway.PositionMode positionMode,
                                                       List<ExchangeGateway.TradeSnapshot> trades, Instant from, Instant to) {
        if (symbol == null || symbol.isBlank() || !Set.of("LONG", "SHORT").contains(direction == null ? "" : direction)
            || expectedCycleQuantity == null || expectedCycleQuantity.signum() <= 0 || positionMode == null
            || from == null || to == null || from.isAfter(to)) {
            return new CloseProofResult(false, "INVALID_INPUT", trades == null ? 0 : trades.size(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        if (trades == null) {
            return new CloseProofResult(false, "TRADE_HISTORY_NULL", 0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        if (trades.isEmpty()) {
            return new CloseProofResult(false, "TRADE_HISTORY_EMPTY", 0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        if (trades.size() >= 1000) {
            return new CloseProofResult(false, "TRADE_HISTORY_SATURATED", trades.size(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        Set<Long> seen = new HashSet<>();
        List<ExchangeGateway.TradeSnapshot> relevant = new ArrayList<>();
        for (ExchangeGateway.TradeSnapshot trade : trades) {
            if (trade == null || trade.tradeId() == null || !seen.add(trade.tradeId()) || trade.orderId() == null
                || trade.time() == null || trade.time().isBefore(from) || trade.time().isAfter(to)
                || !symbol.equalsIgnoreCase(trade.symbol()) || trade.quantity() == null || trade.quantity().signum() <= 0
                || !("BUY".equalsIgnoreCase(trade.side()) || "SELL".equalsIgnoreCase(trade.side()))) {
                return new CloseProofResult(false, "INVALID_OR_DUPLICATE_TRADE", trades.size(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
            }
            if (positionMode.hedgeMode()) {
                if (trade.positionSide() == null || trade.positionSide().isBlank()) {
                    return new CloseProofResult(false, "HEDGE_POSITION_SIDE_MISSING", trades.size(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
                }
                if (!direction.equalsIgnoreCase(trade.positionSide())) {
                    continue;
                }
            } else if (trade.positionSide() != null && !trade.positionSide().isBlank()
                && !"BOTH".equalsIgnoreCase(trade.positionSide())) {
                return new CloseProofResult(false, "ONE_WAY_POSITION_SIDE_MISMATCH", trades.size(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
            }
            relevant.add(trade);
        }
        if (relevant.isEmpty()) {
            return new CloseProofResult(false, "NO_RELEVANT_TRADES", trades.size(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        String increaseSide = "LONG".equals(direction) ? "BUY" : "SELL";
        BigDecimal closeQuantity = BigDecimal.ZERO;
        BigDecimal increaseQuantity = BigDecimal.ZERO;
        BigDecimal remaining = BigDecimal.ZERO;
        BigDecimal maximumExposure = BigDecimal.ZERO;
        List<ExchangeGateway.TradeSnapshot> ordered = relevant.stream()
            .sorted(Comparator.comparing(ExchangeGateway.TradeSnapshot::time).thenComparing(ExchangeGateway.TradeSnapshot::tradeId)).toList();
        for (ExchangeGateway.TradeSnapshot trade : ordered) {
            if (increaseSide.equalsIgnoreCase(trade.side())) {
                increaseQuantity = increaseQuantity.add(trade.quantity());
                remaining = remaining.add(trade.quantity());
                maximumExposure = maximumExposure.max(remaining);
            } else {
                closeQuantity = closeQuantity.add(trade.quantity());
                remaining = remaining.subtract(trade.quantity());
                if (remaining.signum() < 0) {
                    return new CloseProofResult(false, "CLOSE_QUANTITY_EXCEEDS_POSITION", trades.size(),
                        closeQuantity, increaseQuantity, remaining);
                }
            }
        }
        if (remaining.signum() != 0) {
            return new CloseProofResult(false, "NET_POSITION_NOT_ZERO", trades.size(),
                closeQuantity, increaseQuantity, remaining);
        }
        if (maximumExposure.compareTo(expectedCycleQuantity) < 0) {
            return new CloseProofResult(false, "OPEN_QUANTITY_NOT_REACHED", trades.size(),
                closeQuantity, increaseQuantity, remaining);
        }
        return new CloseProofResult(true, "PROVEN", trades.size(), closeQuantity, increaseQuantity, remaining);
    }

    record CloseProofResult(boolean proven, String reason, int tradeCount, BigDecimal closeQuantity,
                            BigDecimal increaseQuantity, BigDecimal remainingQuantity) {
    }
    /**
     * 完整单向开平仓成交证明；不接受缺失、截断或其他开仓订单混入的历史。
     */
    private boolean closedPendingOpenProven(ExchangeGateway.OrderSnapshot order, String direction, List<ExchangeGateway.TradeSnapshot> trades) {
        if (order.orderId() == null || order.executedQuantity() == null || order.executedQuantity().signum() <= 0 || !Set.of("LONG", "SHORT").contains(direction == null ? "" :
         direction) || trades == null || trades.isEmpty() || trades.size() >= 1000) {
            return false;
        }
        String openingSide = "LONG".equals(direction) ? "BUY" : "SELL";
        if (!openingSide.equalsIgnoreCase(order.side())) {
            return false;
        }
        Set<Long> seen = new HashSet<>();
        for (var trade : trades) {
            if (trade == null || trade.tradeId() == null || !seen.add(trade.tradeId()) || trade.orderId() == null || trade.time() == null || !order.symbol().equalsIgnoreCase(trade.symbol()) || trade.quantity() == null || trade.quantity().signum() <= 0 || !("BUY".equalsIgnoreCase(trade.side()) || "SELL".equalsIgnoreCase(trade.side()))) {
                return false;
            }
        }
        var ordered = trades.stream().sorted(Comparator.comparing(ExchangeGateway.TradeSnapshot::time).thenComparing(ExchangeGateway.TradeSnapshot::tradeId)).toList();
        BigDecimal opened = BigDecimal.ZERO;
        BigDecimal remaining = BigDecimal.ZERO;
        for (var trade : ordered) {
            if (openingSide.equalsIgnoreCase(trade.side())) {
                if (!order.orderId().equals(trade.orderId())) {
                    return false;
                }
                opened = opened.add(trade.quantity());
                remaining = remaining.add(trade.quantity());
            } else {
                if (order.orderId().equals(trade.orderId())) {
                    return false;
                }
                remaining = remaining.subtract(trade.quantity());
                if (remaining.signum() < 0) {
                    return false;
                }
            }
        }
        return opened.compareTo(order.executedQuantity()) == 0 && remaining.signum() == 0;
    }

    /**
     * 根据已确认的订单与成交推进等待中的策略动作。
     */
    private boolean applyPendingExecution(ActiveRuntime runtime, QuantExecutionRecord execution, ExchangeGateway.OrderSnapshot order,
     List<ExchangeGateway.PositionSnapshot> snapshots) {
        return applyPendingExecution(runtime, execution, order, snapshots, false);
    }

    private boolean applyPendingExecution(ActiveRuntime runtime, QuantExecutionRecord execution, ExchangeGateway.OrderSnapshot order,
                                          List<ExchangeGateway.PositionSnapshot> snapshots, boolean closedOpenProven) {
        return applyPendingExecution(runtime, execution, order, snapshots, closedOpenProven, false);
    }

    private boolean applyPendingExecution(ActiveRuntime runtime, QuantExecutionRecord execution, ExchangeGateway.OrderSnapshot order,
                                          List<ExchangeGateway.PositionSnapshot> snapshots, boolean closedOpenProven,
                                          boolean closedCloseProven) {
        return applyPendingExecution(runtime, execution, order, snapshots, closedOpenProven, closedCloseProven, false);
    }

    private boolean applyPendingExecution(ActiveRuntime runtime, QuantExecutionRecord execution, ExchangeGateway.OrderSnapshot order,
                                          List<ExchangeGateway.PositionSnapshot> snapshots, boolean closedOpenProven,
                                          boolean closedCloseProven, boolean closeNotExecutedProven) {
        if (!runtime.hasPendingAction() || runtime.state == null) {
            return false;
        }
        if ("PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
            return reconcilePaperPendingExecution(runtime);
        }
        ExchangeGateway.Credential credential = executionService.toCredential(runtime.credential);
        String pendingKey = runtime.state.getPendingIdempotencyKey();
        if (pendingKey != null && !pendingKey.isBlank()) {
            if (execution != null) {
                boolean changed = false;
                if (runtime.state.getPendingOrderId() == null && execution.getExchangeOrderId() != null) {
                    runtime.state.setPendingOrderId(execution.getExchangeOrderId());
                    changed = true;
                }
                if ((runtime.state.getPendingClientOrderId() == null || runtime.state.getPendingClientOrderId().isBlank()) && execution.getClientOrderId() != null && !execution.getClientOrderId().isBlank()) {
                    runtime.state.setPendingClientOrderId(execution.getClientOrderId());
                    changed = true;
                }
                if (changed) {
                    stateService.save(runtime.state);
                }
            }
        }
        if (runtime.state.getPendingOrderId() == null && (runtime.state.getPendingClientOrderId() == null || runtime.state.getPendingClientOrderId().isBlank())) {
            runtime.position = loadPosition(runtime.credential, runtime.symbol.getSymbol(), credential, snapshots);
            if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction())
                && runtime.position == null
                && isVerifiedFlatSnapshot(snapshots, runtime.symbol.getSymbol())
                && execution == null
                && executionRecordService.confirmOpenNotReserved(runtime.credential.getId(), pendingKey)) {
                String pendingKeyForLog = pendingKey;
                releaseFailedOpenEntryGuard(runtime);
                stateService.markClosed(runtime.state);
                runtime.state = stateService.findByInstance(runtime.instance.getId());
                log.warn("恢复确认开仓请求尚未进入统一执行服务，已安全结束遗留OPEN_PENDING instanceId={} credentialId={} symbol={} idempotencyKey={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), pendingKeyForLog);
                return true;
            }
            if (runtime.position != null && "OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                // 只有持仓不是本次订单成交证明；缺少订单身份时保留 pending，不猜测初始数量或归属。
                runtime.state.setRecoveryRequired(true);
                runtime.state.setUnsafeRecovery(true);
                stateService.save(runtime.state);
                return true;
            }
            if (execution != null && "FAILED".equalsIgnoreCase(execution.getExecutionStatus())) {
                if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                    releaseFailedOpenEntryGuard(runtime);
                    stateService.markClosed(runtime.state);
                } else {
                    stateService.clearPendingOrderFacts(runtime.state);
                    runtime.state.setStatus("OPEN");
                    stateService.save(runtime.state);
                }
                return true;
            }
            runtime.state.setRecoveryRequired(true);
            runtime.state.setUnsafeRecovery("OPEN".equalsIgnoreCase(runtime.state.getPendingAction()));
            stateService.save(runtime.state);
            return true;
        }
        if (order == null) {
            if (closeNotExecutedProven && execution != null
                && executionRecordService.hasVerifiedCloseAbsence(execution)
                && "TESTNET".equalsIgnoreCase(runtime.credential.getRunMode())
                && runtime.state.getPositionId() != null
                && runtime.state.getPositionCycleKey() != null && !runtime.state.getPositionCycleKey().isBlank()) {
                QuantPosition verifiedPosition = loadPosition(runtime.credential, runtime.symbol.getSymbol(), credential, snapshots);
                boolean positionMatches = verifiedPosition != null
                    && runtime.state.getPositionId().equals(verifiedPosition.getId())
                    && runtime.symbol.getSymbol().equalsIgnoreCase(verifiedPosition.getSymbol())
                    && runtime.state.getDirection() != null
                    && runtime.state.getDirection().equalsIgnoreCase(verifiedPosition.getPositionSide())
                    && runtime.state.getPositionQty() != null
                    && verifiedPosition.getQuantity() != null
                    && verifiedPosition.getQuantity().compareTo(runtime.state.getPositionQty()) == 0;
                if (!positionMatches) {
                    runtime.state.setRecoveryRequired(true);
                    runtime.state.setUnsafeRecovery(true);
                    stateService.save(runtime.state);
                    log.warn("CLOSE 未执行证明已成立，但本地持仓身份或数量与策略周期不一致，继续保留恢复阻断 instanceId={} symbol={} positionId={} stateQuantity={} localPositionId={} localQuantity={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.state.getPositionId(), runtime.state.getPositionQty(),
                        verifiedPosition == null ? null : verifiedPosition.getId(),
                        verifiedPosition == null ? null : verifiedPosition.getQuantity());
                    return true;
                }

                QuantStrategyPositionState recoveredState = new QuantStrategyPositionState();
                BeanUtils.copyProperties(runtime.state, recoveredState);
                stateService.clearPendingOrderFacts(recoveredState);
                recoveredState.setStatus("OPEN");
                recoveredState.setPositionQty(verifiedPosition.getQuantity());
                // 先解除未知执行身份，但保持恢复标志，直到硬止损和动态保护整轮重新确认。
                recoveredState.setRecoveryRequired(true);
                recoveredState.setUnsafeRecovery(false);
                stateService.save(recoveredState);

                runtime.state = recoveredState;
                runtime.position = verifiedPosition;
                runtime.position.setProtectionCycleKey(recoveredState.getPositionCycleKey());
                runtime.protectionDegraded = true;
                ensureHardStop(runtime);
                BigDecimal current = runtime.currentPrice() != null ? runtime.currentPrice() : runtime.position.getMarkPrice();
                if (current != null && current.signum() > 0) {
                    syncPluginProtections(runtime, buildContext(runtime, current,
                        new ExchangeGateway.MarketEvent("RECOVERY", runtime.symbol.getSymbol(),
                            runtime.strategySymbol.getIntervalCode(), current, null, Instant.now())));
                }
                log.warn("未知 CLOSE 请求已通过双重完整核验确认未执行，恢复原持仓并重新同步保护 instanceId={} symbol={} positionId={} positionCycleKey={} quantity={} pendingAction={} executionId={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), recoveredState.getPositionId(),
                    recoveredState.getPositionCycleKey(), recoveredState.getPositionQty(), runtime.state.getPendingAction(),
                    execution.getId());
                return false;
            }
            if (closedCloseProven && snapshots != null && snapshots.stream().allMatch(p -> runtime.symbol.getSymbol().equalsIgnoreCase(p.symbol())

                && p.quantity() != null && p.quantity().signum() == 0)) {
                // 仅在账户空仓、完整成交数量与原持仓完全吻合且普通活动订单为空后，才允许结束未知退出。
                BigDecimal recoveredPositionQty = runtime.state.getPositionQty();
                if (!cancelStaleProtection(runtime)) {
                    return true;
                }
                try {
                    List<ExchangeGateway.ProtectionOrderSnapshot> remainingProtections =
                        gateway.queryProtectionOrders(credential, runtime.symbol.getSymbol());
                    if (remainingProtections == null || !remainingProtections.isEmpty()) {
                        runtime.protectionCleanupPending = true;
                        runtime.state.setRecoveryRequired(true);
                        runtime.state.setUnsafeRecovery(true);
                        stateService.save(runtime.state);
                        log.warn("未知退出已核实空仓，但交易所仍有活动保护单，继续阻断策略 instanceId={} symbol={} remainingProtections={}",
                            runtime.instance.getId(), runtime.symbol.getSymbol(), remainingProtections == null ? "UNKNOWN" : remainingProtections.size());
                        return true;
                    }
                } catch (RuntimeException ex) {
                    runtime.protectionCleanupPending = true;
                    runtime.state.setRecoveryRequired(true);
                    runtime.state.setUnsafeRecovery(true);
                    stateService.save(runtime.state);
                    log.warn("未知退出已核实空仓，但保护单最终核查失败，继续阻断策略 instanceId={} symbol={} errorType={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName());
                    return true;
                }
                runtime.position = null;
                blockCloseCandleAtExchangeTime(runtime, Instant.now());
                stateService.markClosed(runtime.state);
                runtime.state = stateService.findByInstance(runtime.instance.getId());
                log.warn("未知退出恢复完成：交易所空仓、成交数量匹配且无活动订单/保护单 instanceId={} symbol={} pendingAction={} positionQty={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), runtime.state == null ? null : runtime.state.getPendingAction(),
                    recoveredPositionQty);
                return true;
            }
            if (snapshots != null && !snapshots.isEmpty()) {
                // 查不到订单不代表没有敞口：刷新实际持仓，外层继续挂载硬止损，保留待确认身份。
                runtime.position = loadPosition(runtime.credential, runtime.symbol.getSymbol(), credential, snapshots);
            }
            if (runtime.lastPendingOrderQueryFailure != null) {
                // A timeout, rate limit, or other query error is not evidence that the order
                // was absent. Keep the original pending identity and recovery block; do not
                // increase not-found confirmations based on a failed read.
                runtime.state.setRecoveryRequired(true);
                stateService.save(runtime.state);
                long now = System.currentTimeMillis();
                if (now - runtime.lastPendingOrderQueryFailureLogAt >= 60_000L) {
                    runtime.lastPendingOrderQueryFailureLogAt = now;
                    log.warn("待确认订单查询失败，保留 UNKNOWN 身份且不累计未找到次数 instanceId={} credentialId={} symbol={} runMode={} orderId={} clientOrderId={} queryFailure={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
                        runtime.state.getPendingOrderId(), runtime.state.getPendingClientOrderId(), runtime.lastPendingOrderQueryFailure);
                }
                return true;
            }
            int confirmations = runtime.state.getPendingNotFoundConfirmations() == null ? 0 : runtime.state.getPendingNotFoundConfirmations();
            confirmations++;
            runtime.state.setPendingNotFoundConfirmations(confirmations);
            if (confirmations < 3) {
                stateService.save(runtime.state);
                return true;
            }
            if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction()) && execution != null && "FAILED".equalsIgnoreCase(execution.getExecutionStatus()) && snapshots != null && snapshots.isEmpty() && !runtime.protectionSyncing.get() && !runtime.protectionCleanupPending) {
                runtime.position = null;
                releaseFailedOpenEntryGuard(runtime);
                stateService.markClosed(runtime.state);
                log.info("待确认开仓恢复完成：执行已明确失败且交易所空仓 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
                return true;
            }
            runtime.state.setRecoveryRequired(true);
            stateService.save(runtime.state);
            // UNKNOWN 可能是交易所请求已受理但响应丢失，不能仅凭多次未找到就清除保护。
            // 将重复诊断降为每 6 次一次，避免恢复卡住时持续刷 WARN；每次恢复仍会查询订单事实。
            if (confirmations % 6 == 0) {
                log.warn("待确认订单仍未在活动/历史订单中找到，保留交易保护 instanceId={} credentialId={} symbol={} runMode={} pendingAction={} executionStatus={} executionId={} idempotencyKey={} pendingOrderId={} pendingClientOrderId={} positionCount={} orderQueryFailure={} notFoundConfirmations={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getRunMode(),
                    runtime.state.getPendingAction(), execution == null ? "MISSING" : execution.getExecutionStatus(),
                    execution == null ? null : execution.getId(), runtime.state.getPendingIdempotencyKey(),
                    runtime.state.getPendingOrderId(), runtime.state.getPendingClientOrderId(),
                    snapshots == null ? null : snapshots.size(), runtime.lastPendingOrderQueryFailure, confirmations);
            }
            return true;
        }
        String status = order.status();
        if ("NEW".equalsIgnoreCase(status) || "PARTIALLY_FILLED".equalsIgnoreCase(status)) {
            runtime.position = loadPosition(runtime.credential, runtime.symbol.getSymbol(), credential, snapshots);
            runtime.partialOpenProtectionVerified = false;
            if ("OPEN".equals(runtime.state.getPendingAction()) && order.executedQuantity() != null && order.executedQuantity().signum() > 0
                && runtime.position != null && runtime.state.getDirection() != null
                && runtime.state.getDirection().equalsIgnoreCase(runtime.position.getPositionSide())
                && runtime.symbol.getSymbol().equalsIgnoreCase(order.symbol())
                && ("LONG".equalsIgnoreCase(runtime.state.getDirection()) ? "BUY" : "SELL").equalsIgnoreCase(order.side())
                && runtime.position.getQuantity().compareTo(order.executedQuantity()) == 0
                && order.orderId() != null && order.orderId().equals(runtime.state.getPendingOrderId())
                && (runtime.state.getPendingClientOrderId() == null || runtime.state.getPendingClientOrderId().equals(order.clientOrderId()))
                && runtime.position.getEntryPrice() != null && runtime.position.getEntryPrice().signum() > 0
                && runtime.state.getPositionCycleKey() != null && runtime.state.getFrozenLeverage() != null
                && runtime.state.getFrozenLeverage() > 0) {
                runtime.state.setPositionId(runtime.position.getId());
                runtime.state.setPositionQty(runtime.position.getQuantity());
                runtime.state.setEntryPrice(runtime.position.getEntryPrice());
                freezeOrderEntryPrice(runtime.state, order, true);
                runtime.partialOpenProtectionVerified = runtime.state.getEntryPrice() != null && runtime.state.getEntryPrice().signum() > 0;
                runtime.position.setProtectionCycleKey(runtime.state.getPositionCycleKey());
            }
            runtime.state.setPendingNotFoundConfirmations(0);
            stateService.save(runtime.state);
            if (runtime.partialOpenProtectionVerified) {
                // 首次部分成交已与交易所持仓事实精确匹配：立即异步建立覆盖当前实际持仓量的硬止损，
                // 不等待开仓订单完全 FILLED；动态止盈仍等待完整成交及冻结参数。
                ensureHardStop(runtime);
                log.info("开仓部分成交已核实，立即提交硬止损保护 instanceId={} credentialId={} symbol={} orderId={} executedQuantity={} positionQuantity={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), order.orderId(),
                    order.executedQuantity(), runtime.position.getQuantity());
            }
            return true;
        }
        if ("FILLED".equalsIgnoreCase(status)) {
            runtime.state.setPendingNotFoundConfirmations(0);
            runtime.position = loadPosition(runtime.credential, runtime.symbol.getSymbol(), credential, snapshots);
            if (!"OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                blockCloseCandleAtExchangeTime(runtime, order.updateTime());
            }
            if (runtime.position != null) {
                if ("OPEN".equals(runtime.state.getPendingAction())) {
                    runtime.state.setPositionId(runtime.position.getId());
                    runtime.state.setPositionQty(runtime.position.getQuantity());
                    runtime.state.setEntryPrice(runtime.position.getEntryPrice());
                    if (order.executedQuantity() == null || order.executedQuantity().signum() <= 0 || runtime.state.getDirection() == null
                        || !runtime.state.getDirection().equalsIgnoreCase(runtime.position.getPositionSide()) || runtime.position.getQuantity().compareTo(order.executedQuantity()) > 0) {
                        runtime.state.setRecoveryRequired(true);
                        runtime.state.setUnsafeRecovery(true);
                        stateService.save(runtime.state);
                        return true;
                    }
                    runtime.state.setInitialPositionQty(order.executedQuantity());
                    runtime.state.setInitialMargin(runtime.position.getMargin());
                    freezeFilledProtection(runtime);
                    freezeOrderEntryPrice(runtime.state, order, runtime.partialOpenProtectionVerified);
                    runtime.state.setStatus("OPEN");
                    stateService.clearPendingOrderFacts(runtime.state);
                    runtime.partialOpenProtectionVerified = false;
                    runtime.state.setRecoveryRequired(false);
                    runtime.state.setUnsafeRecovery(false);
                    stateService.save(runtime.state);
                    ensureHardStop(runtime);
                    BigDecimal current = runtime.currentPrice() != null ? runtime.currentPrice() : runtime.position.getMarkPrice();
                    if (current != null && current.signum() > 0) {
                        syncPluginProtections(runtime, buildContext(runtime, current, new ExchangeGateway.MarketEvent("RECOVERY", runtime.symbol.getSymbol(),
                         runtime.strategySymbol.getIntervalCode(), current, null, Instant.now())));
                    }
                    BigDecimal openRatio = runtime.strategySymbol.getOpenRatio() == null ? runtime.strategy.getDefaultOpenRatio() : runtime.strategySymbol.getOpenRatio();
                    int leverage = runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() : runtime.strategySymbol.getLeverage();
                    Instant openTime = order.updateTime() != null ? order.updateTime() : runtime.state.getOpenedAt() == null ? null
                        : runtime.state.getOpenedAt().atZone(ZoneId.of("Asia/Shanghai")).toInstant();
                    if (runtime.state.getOpenedAt() == null && openTime != null) {
                        runtime.state.setOpenedAt(LocalDateTime.ofInstant(openTime, ZoneId.of("Asia/Shanghai")));
                        stateService.save(runtime.state);
                    }
                    openLifecycleService.notifyOpen(runtime.strategy, runtime.credential, runtime.symbol.getSymbol(), runtime.position.getPositionSide(),
                runtime.position.getQuantity(), runtime.position.getEntryPrice(), leverage, openRatio, openTime, order.orderId(), "未知执行恢复后确认开仓成交");
                } else {
                    BigDecimal beforeQty = runtime.state.getPositionQty();
                    BigDecimal executedQty = order.executedQuantity();
                    if (beforeQty == null || executedQty == null || executedQty.signum() <= 0 || runtime.state.getDirection() == null || !runtime.state.getDirection().equalsIgnoreCase(runtime.position.getPositionSide()) || runtime.position.getQuantity().compareTo(beforeQty.subtract(executedQty).max(BigDecimal.ZERO)) > 0) {
                        // FILLED 是订单事实，持仓快照必须同时反映全部成交数量，才能解除退出保护。
                        runtime.state.setRecoveryRequired(true);
                        runtime.state.setUnsafeRecovery(true);
                        stateService.save(runtime.state);
                        return true;
                    }
                    String completedAction = runtime.state.getPendingAction();
                    if ("FIRST_TAKE_PROFIT".equalsIgnoreCase(completedAction)) {
                        PositionProtectionState.confirmLocalFirstProfit(runtime.state, executedQty);
                    }
                    if (runtime.state.getPendingOrderId() == null) {
                        runtime.state.setPendingOrderId(order.orderId());
                    }
                    notifyCloseSafely(runtime, runtime.state.getDirection(), executedQty, runtime.state.getEntryPrice(),
                        order.averagePrice(), null, null, completedAction, "策略平仓订单经异步恢复确认成交");
                    runtime.state.setPositionQty(runtime.position.getQuantity());
                    stateService.clearPendingOrderFacts(runtime.state);
                    runtime.state.setStatus("OPEN");
                    runtime.state.setRecoveryRequired(false);
                    runtime.state.setUnsafeRecovery(false);
                    stateService.save(runtime.state);
                    ensureHardStop(runtime);
                    BigDecimal current = runtime.currentPrice() != null ? runtime.currentPrice() : runtime.position.getMarkPrice();
                    if (current != null && current.signum() > 0) {
                        syncPluginProtections(runtime, buildContext(runtime, current, new ExchangeGateway.MarketEvent("RECOVERY", runtime.symbol.getSymbol(),
                         runtime.strategySymbol.getIntervalCode(), current, null, Instant.now())));
                    }
                }
                return true;
            }
            if (!"OPEN".equalsIgnoreCase(runtime.state.getPendingAction()) && !closedCloseProven) {
                runtime.state.setRecoveryRequired(true);
                runtime.state.setUnsafeRecovery(true);
                stateService.save(runtime.state);
                log.warn("退出订单已终态但完整平仓证明未成立，继续保留策略名额 instanceId={} symbol={} orderId={} status={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), order.orderId(), order.status());
                return true;
            }
            if ("OPEN".equals(runtime.state.getPendingAction())) {
                if (closedOpenProven && cancelStaleProtection(runtime)) {
                    blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime);
                    stateService.markClosed(runtime.state);
                    runtime.state = stateService.findByInstance(runtime.instance.getId());
                    log.info("待确认开仓恢复完成：开平仓成交完整且交易所空仓 instanceId={} symbol={} orderId={}", runtime.instance.getId(), runtime.symbol.getSymbol(), order.orderId());
                    return true;
                }
                runtime.state.setRecoveryRequired(true);
                runtime.state.setUnsafeRecovery(true);
                stateService.save(runtime.state);
                return true;
            }
            if (runtime.state.getPositionQty() != null && order.executedQuantity() != null && order.executedQuantity().signum() > 0) {
                if (runtime.state.getPendingOrderId() == null) {
                    runtime.state.setPendingOrderId(order.orderId());
                }
                notifyCloseSafely(runtime, runtime.state.getDirection(), order.executedQuantity(), runtime.state.getEntryPrice(),
                    order.averagePrice(), null, null, runtime.state.getPendingAction(), "策略平仓订单经异步恢复确认全部成交");
            }
            if (!cancelStaleProtection(runtime)) {
                return true;
            }
            blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime);
            stateService.markClosed(runtime.state);
            runtime.state = stateService.findByInstance(runtime.instance.getId());
            return true;
        }
        if ("CANCELED".equalsIgnoreCase(status) || "EXPIRED".equalsIgnoreCase(status) || "REJECTED".equalsIgnoreCase(status)) {
            BigDecimal executed = order.executedQuantity();
            if (executed == null) {
                runtime.state.setRecoveryRequired(true);
                runtime.state.setUnsafeRecovery(true);
                stateService.save(runtime.state);
                return true;
            }
            if (executed.signum() > 0) {
                BigDecimal beforeQty = runtime.state.getPositionQty();
                runtime.position = loadPosition(runtime.credential, runtime.symbol.getSymbol(), credential, snapshots);
                if (!"OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                    blockCloseCandleAtExchangeTime(runtime, order.updateTime());
                }
                if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                    if (runtime.position == null || runtime.state.getDirection() == null || !runtime.state.getDirection().equalsIgnoreCase(runtime.position.getPositionSide())
                        || runtime.position.getQuantity().compareTo(executed) != 0) {
                        runtime.state.setRecoveryRequired(true);
                        runtime.state.setUnsafeRecovery(true);
                        stateService.save(runtime.state);
                        return true;
                    }
                    runtime.state.setInitialPositionQty(executed);
                    runtime.state.setPositionQty(executed);
                    freezeFilledProtection(runtime);
                } else if (runtime.position != null && (beforeQty == null || runtime.state.getDirection() == null
                    || !runtime.state.getDirection().equalsIgnoreCase(runtime.position.getPositionSide())
                    || runtime.position.getQuantity().compareTo(beforeQty.subtract(executed).max(BigDecimal.ZERO)) > 0)) {
                    runtime.state.setRecoveryRequired(true);
                    runtime.state.setUnsafeRecovery(true);
                    stateService.save(runtime.state);
                    return true;
                } else if ("FIRST_TAKE_PROFIT".equalsIgnoreCase(runtime.state.getPendingAction())) {
                    PositionProtectionState.confirmLocalFirstProfit(runtime.state, executed);
                }
                if (runtime.position == null && !"OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                    blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime);
                }
            } else {
                runtime.position = loadPosition(runtime.credential, runtime.symbol.getSymbol(), credential, snapshots);
                if (runtime.position != null && ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction())
                    || runtime.state.getDirection() == null || !runtime.state.getDirection().equalsIgnoreCase(runtime.position.getPositionSide())
                    || runtime.state.getPositionQty() == null || runtime.position.getQuantity().compareTo(runtime.state.getPositionQty()) != 0)) {
                    runtime.state.setRecoveryRequired(true);
                    runtime.state.setUnsafeRecovery(true);
                    stateService.save(runtime.state);
                    return true;
                }
            }
            if (!"OPEN".equalsIgnoreCase(runtime.state.getPendingAction()) && runtime.position == null && !closedCloseProven) {
                runtime.state.setRecoveryRequired(true);
                runtime.state.setUnsafeRecovery(true);
                stateService.save(runtime.state);
                log.warn("退出订单终态但空仓成交证明未成立，继续保留策略名额 instanceId={} symbol={} orderId={} status={} executedQuantity={}",
                    runtime.instance.getId(), runtime.symbol.getSymbol(), order.orderId(), status, executed);
                return true;
            }
            if (!"OPEN".equalsIgnoreCase(runtime.state.getPendingAction()) && executed.signum() > 0) {
                if (runtime.state.getPendingOrderId() == null) {
                    runtime.state.setPendingOrderId(order.orderId());
                }
                notifyCloseSafely(runtime, runtime.state.getDirection(), executed, runtime.state.getEntryPrice(),
                    order.averagePrice(), null, null, runtime.state.getPendingAction(), "策略平仓订单部分成交后终止，经交易所确认");
            }
            stateService.clearPendingOrderFacts(runtime.state);
            runtime.partialOpenProtectionVerified = false;
            if (runtime.position != null) {
                runtime.state.setStatus("OPEN");
                runtime.state.setRecoveryRequired(false);
                runtime.state.setUnsafeRecovery(false);
                stateService.save(runtime.state);
            } else {
                if (!cancelStaleProtection(runtime)) {
                    return true;
                }
                stateService.markClosed(runtime.state);
            }
            return true;
        }
        return true;
    }

    /**
     * 只在执行记录明确证明开仓请求未发送时，释放该次请求占用的准确 K 线保护记录。
     */
    private void releaseFailedOpenEntryGuard(ActiveRuntime runtime) {
        if (runtime == null || runtime.state == null || !"OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
            return;
        }
        String key = runtime.state.getPendingIdempotencyKey();
        if (key == null) {
            return;
        }
        String[] parts = key.split(":", 5);
        if (parts.length < 4 || !"STRATEGY".equals(parts[0]) || !"OPEN".equals(parts[2]) || !String.valueOf(runtime.instance.getId()).equals(parts[1])) {
            return;
        }
        try {
            Instant candleOpenTime = Instant.ofEpochMilli(Long.parseLong(parts[3]));
            entryGuardService.release(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), candleOpenTime);
        } catch (IllegalArgumentException ex) {
            log.warn("未能从明确失败的开仓幂等键解析 K 线时间，保留开仓保护 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
        }
    }

    /**
     * 恢复 PAPER 待确认执行并防止重复结算。
     */
    private boolean reconcilePaperPendingExecution(ActiveRuntime runtime) {
        String key = runtime.state.getPendingIdempotencyKey();
        if (key == null || key.isBlank()) {
            runtime.state.setRecoveryRequired(true);
            runtime.state.setUnsafeRecovery(true);
            stateService.save(runtime.state);
            return true;
        }
        try {
            var execution = executionRecordService.find(runtime.credential.getId(), key);
            String executionStatus = execution == null ? "MISSING" : execution.getExecutionStatus();
            if ("MISSING".equals(executionStatus)) {
                runtime.state.setRecoveryRequired(true);
                runtime.state.setUnsafeRecovery(true);
                stateService.save(runtime.state);
                return true;
            }
            if ("PENDING".equalsIgnoreCase(executionStatus)) {
                // PAPER 执行不存在交易所外部副作用；PENDING 说明本地执行事务尚未确认，不得凭空创建成交。
                if (runtime.state.getPendingOrderTime() != null && System.currentTimeMillis() - runtime.state.getPendingOrderTime() > 30_000L) {
                    if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                        paperTradingService.failPendingOpen(runtime.credential.getId(), key, runtime.state.getInitialMargin(), "PAPER 执行在确认成交前中断，已按无外部副作用安全回滚");
                        stateService.clearPendingOrderFacts(runtime.state);
                        runtime.state.setStatus("CLOSED");
                        runtime.state.setRecoveryRequired(false);
                        runtime.state.setUnsafeRecovery(false);
                    } else {
                        executionRecordService.markRecoveryAttempt(execution);
                        executionRecordService.failed(execution, "PAPER 平仓在本地结算前中断，未发生外部副作用");
                        stateService.clearPendingOrderFacts(runtime.state);
                        runtime.state.setStatus("OPEN");
                        runtime.state.setRecoveryRequired(false);
                        runtime.state.setUnsafeRecovery(false);
                    }
                    stateService.save(runtime.state);
                }
                return true;
            }
            if ("OPEN".equalsIgnoreCase(runtime.state.getPendingAction())) {
                QuantPosition position = loadPosition(runtime.credential, runtime.symbol.getSymbol(), null);
                if (position == null) {
                    position = paperTradingService.recordOpenFill(runtime.credential.getId(), key, runtime.symbol.getSymbol(), runtime.state.getDirection(),
                     runtime.state.getPositionQty(), runtime.state.getEntryPrice(), runtime.strategySymbol.getLeverage() == null ? runtime.strategy.getDefaultLeverage() :
                      runtime.strategySymbol.getLeverage());
                }
                runtime.position = position;
                runtime.state.setPositionId(position.getId());
                runtime.state.setPositionQty(position.getQuantity());
                runtime.state.setEntryPrice(position.getEntryPrice());
                runtime.state.setInitialPositionQty(position.getQuantity());
                runtime.state.setInitialMargin(position.getMargin());
                freezeFilledProtection(runtime);
                runtime.state.setStatus("OPEN");
                // 执行确认后恢复的 PAPER 持仓必须重新进入保护初始化；保护确认前继续保留恢复门禁。
                runtime.state.setRecoveryRequired(true);
                runtime.state.setUnsafeRecovery(false);
                runtime.protectionDegraded = true;
                stateService.clearPendingOrderFacts(runtime.state);
                stateService.save(runtime.state);
                ensureHardStop(runtime);
                BigDecimal current = runtime.currentPrice() != null ? runtime.currentPrice() : runtime.position.getMarkPrice();
                if (current != null && current.signum() > 0) {
                    syncPluginProtections(runtime, buildContext(runtime, current, new ExchangeGateway.MarketEvent(
                        "RECOVERY", runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(), current, null, Instant.now())));
                }
                return true;
            }
            if (runtime.position == null) {
                runtime.position = loadPosition(runtime.credential, runtime.symbol.getSymbol(), null);
            }
            if (runtime.position == null) {
                runtime.state.setRecoveryRequired(true);
                runtime.state.setUnsafeRecovery(true);
                stateService.save(runtime.state);
                return true;
            }
            BigDecimal closeQty = runtime.state.getPositionQty() == null ? runtime.position.getQuantity() : runtime.state.getPositionQty();
            BigDecimal price = runtime.position.getMarkPrice() == null ? runtime.position.getEntryPrice() : runtime.position.getMarkPrice();
            PaperTradingService.PaperCloseSettlement settlement = paperTradingService.settlePaperExecution(runtime.credential.getId(), key, runtime.position.getId(),
             closeQty.min(runtime.position.getQuantity()), price);
            runtime.position = settlement.position();
            if (runtime.position == null) {
                blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime);
                if (!cancelStaleProtection(runtime)) {
                    return true;
                }
                stateService.markClosed(runtime.state);
                runtime.state = stateService.findByInstance(runtime.instance.getId());
            } else {
                runtime.state.setPositionQty(runtime.position.getQuantity());
                runtime.state.setStatus("OPEN");
                runtime.state.setRecoveryRequired(false);
                runtime.state.setUnsafeRecovery(false);
                stateService.clearPendingOrderFacts(runtime.state);
                stateService.save(runtime.state);
            }
            return true;
        } catch (RuntimeException ex) {
            runtime.state.setRecoveryRequired(true);
            runtime.state.setUnsafeRecovery(true);
            stateService.save(runtime.state);
            return true;
        }
    }

    /**
     * 查询指定幂等键的执行状态。
     */
    private QuantExecutionRecordStatus findExecutionStatus(Long credentialId, String idempotencyKey) {
        var record = executionRecordService.find(credentialId, idempotencyKey);
        return new QuantExecutionRecordStatus(record == null ? "MISSING" : record.getExecutionStatus());
    }

    /**
     * 释放 PAPER 中已预留但未形成有效持仓的保证金。
     */
    private void releasePaperMargin(Long credentialId, BigDecimal margin) {
        if (margin == null || margin.signum() <= 0) {
            return;
        }
        paperTradingService.refundReservedMargin(credentialId, margin);
    }

    /**
     * 读取当前凭证和交易对的本地持仓事实。
     */
    private QuantPosition loadPosition(QuantCredential credential, String symbol, ExchangeGateway.Credential exchangeCredential) {
        if ("PAPER".equalsIgnoreCase(credential.getRunMode())) {
            return loadPosition(credential, symbol, exchangeCredential, null);
        }
        List<ExchangeGateway.PositionSnapshot> snapshots = reconciliationService.refreshSymbolPosition(credential, symbol, exchangeCredential);
        return loadPosition(credential, symbol, exchangeCredential, snapshots);
    }

    /**
     * 后台对账提交围栏保护的交易对快照，并读取提交后的持仓事实。
     */
    private QuantPosition loadReconciledPosition(ActiveRuntime runtime, List<QuantPosition> baseline, List<ExchangeGateway.PositionSnapshot> snapshots) {
        if ("PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
            List<QuantPosition> open = baseline.stream().filter(p -> p.getQuantity() != null && p.getQuantity().signum() > 0).toList();
            if (open.size() > 1) {
                throw new IllegalStateException("PAPER账户存在多个非零方向持仓，拒绝接管");
            }
            return open.isEmpty() ? null : open.get(0);
        }
        List<QuantPosition> open =
        positionMapper.selectList(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, runtime.credential.getId()).eq(QuantPosition::getSymbol,
          runtime.symbol.getSymbol()).gt(QuantPosition::getQuantity, BigDecimal.ZERO));
        if (open.size() > 1) {
            throw new IllegalStateException("同一凭证同一交易对存在多个非零持仓方向，拒绝接管");
        }
        return open.isEmpty() ? null : open.get(0);
    }

    private QuantPosition loadPosition(QuantCredential credential, String symbol, ExchangeGateway.Credential exchangeCredential, List<ExchangeGateway.PositionSnapshot> snapshots) {
        if ("PAPER".equalsIgnoreCase(credential.getRunMode())) {
            List<QuantPosition> positions =
            positionMapper.selectList(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, credential.getId()).eq(QuantPosition::getSymbol, symbol).gt(QuantPosition::getQuantity, BigDecimal.ZERO));
            if (positions.size() > 1) {
                throw new IllegalStateException("PAPER 账户同一交易对存在多个非零方向持仓，拒绝自动接管: " + symbol);
            }
            return positions.isEmpty() ? null : positions.get(0);
        }
        if (snapshots == null) {
            throw new IllegalStateException("缺少 Binance 交易对持仓快照");
        }
        List<QuantPosition> localOpen =
positionMapper.selectList(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, credential.getId()).eq(QuantPosition::getSymbol, symbol).gt(QuantPosition::getQuantity, BigDecimal.ZERO));
        if (localOpen.size() > 1) {
            throw new IllegalStateException("同一凭证同一交易对存在多个非零持仓方向，当前运行时模型拒绝自动接管: " + symbol);
        }
        return localOpen.isEmpty() ? null : localOpen.get(0);
    }

    /**
     * 创建或更新 PAPER 本地持仓。
     */
    private QuantPosition upsertPaperPosition(ActiveRuntime runtime, String direction, BigDecimal quantity, BigDecimal entryPrice, int leverage) {
        QuantPosition position = new QuantPosition();
        position.setCredentialId(runtime.credential.getId());
        position.setSymbol(runtime.symbol.getSymbol());
        position.setPositionSide(direction);
        position.setQuantity(quantity);
        position.setEntryPrice(entryPrice);
        position.setMarkPrice(entryPrice);
        position.setMargin(entryPrice.multiply(quantity).divide(BigDecimal.valueOf(Math.max(1, leverage)), 16, RoundingMode.HALF_UP));
        position.setLeverage(leverage);
        position.setUnrealizedPnl(BigDecimal.ZERO);
        position.setUpdatedAt(LocalDateTime.now());
        positionMapper.insert(position);
        return position;
    }

    /**
     * 用当前持仓事实校准策略运行状态。
     */
    private void syncRuntimeStateWithPosition(ActiveRuntime runtime) {
        // 首止盈的交易所查询由后台对账完成；此入口只提交已有事实。
        syncRuntimeStateWithPosition(runtime, false);
    }

    /**
     * 将运行时策略状态与已核验的账户持仓事实对齐。
     */
    private void syncRuntimeStateWithPosition(ActiveRuntime runtime, boolean firstTpFilled) {
        if (runtime.position == null) {
            return;
        }
        if (runtime.state == null) {
            runtime.state = recoverState(runtime);
        }
        if (runtime.state.getPositionId() == null || !runtime.position.getId().equals(runtime.state.getPositionId())) {
            runtime.state.setPositionId(runtime.position.getId());
        }
        runtime.state.setPositionQty(runtime.position.getQuantity());
        if (firstTpFilled) {
            runtime.state.setFirstTakeProfitTriggered(true);
        }
        runtime.state.setStatus("OPEN");
        stateService.clearPendingOrderFacts(runtime.state);
        stateService.save(runtime.state);
    }

    /**
     * 根据持仓事实恢复策略运行状态。
     */
    private QuantStrategyPositionState recoverState(ActiveRuntime runtime) {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(runtime.instance.getId());
        state.setPositionId(runtime.position.getId());
        state.setStatus("OPEN");
        state.setDirection(runtime.position.getPositionSide());
        state.setEntryPrice(runtime.position.getEntryPrice());
        state.setPositionQty(runtime.position.getQuantity());
        state.setInitialPositionQty(runtime.position.getQuantity());
        state.setInitialMargin(runtime.position.getMargin());
        state.setFrozenStopLossRatio(resolveHardStopRatio(runtime));
        state.setStrategyParamsSnapshot(writeParams(runtime.plugin.currentPositionParams(runtime.params)));
        state.setRecoveryRequired(true);
        state.setUnsafeRecovery(true);
        state.setOpenedAt(null);
        log.error("历史持仓缺少冻结参数和首次止盈事实，保留已有保护并暂停自动接管 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
        stateService.save(state);
        return stateService.findByInstance(runtime.instance.getId());
    }

    /**
     * 确保当前持仓存在正确数量和触发价的固定硬止损。
     */
    private void ensureHardStop(ActiveRuntime runtime) {
        requestProtectionSync(runtime, false);
    }

    /**
     * 只在短锁内捕获持仓快照；所有交易所保护 REST 在锁外运行。
     */
    private void requestProtectionSync(ActiveRuntime runtime, boolean dynamic) {
        synchronized (runtime) {
            if (runtime.closed || runtime.stateRefreshRequired || runtime.position == null || runtime.exitCoordinating.get()
                || !hasFrozenProtectionFacts(runtime) && !(runtime.partialOpenProtectionVerified && runtime.state != null && "OPEN".equals(runtime.state.getPendingAction()))) {
                return;
            }
            if (runtime.extremaPersistencePending) {
                runtime.protectionSyncDeferred = true;
                return;
            }
            runtime.protectionRequested.set(true);
            // 首次同步必须携带 dynamic，确保插件信号（含 localStopLossRate 镜像）与硬止损一次挂上
            if (dynamic || runtime.lastProtectionTarget == null) {
                runtime.dynamicProtectionRequested.set(true);
            }
            if (!runtime.protectionSyncing.compareAndSet(false, true)) {
                return;
            }
        }
        synchronized (runtime) {
            if (runtime.closed) {
                runtime.protectionSyncing.set(false);
                return;
            }
            try {
                runtime.protectionTask = recoveryExecutor.submit(() -> {
                Thread heartbeat = null;
                AtomicBoolean renewing = new AtomicBoolean(true);
                AtomicBoolean leaseHeld = new AtomicBoolean(true);
                AtomicBoolean protectionSyncFailed = new AtomicBoolean(false);
                ProtectionWork failedWork = null;
                try {
                    do {
                        runtime.protectionRequested.set(false);
                        ProtectionWork work;
                        synchronized (runtime) {
                            if (runtime.closed || runtime.position == null) {
                                break;
                            }
                            QuantPosition snapshot = new QuantPosition();
                            BeanUtils.copyProperties(runtime.position, snapshot);
                            snapshot.setProtectionCycleKey(runtime.state == null ? null : runtime.state.getPositionCycleKey());
                            Map<String, Object> positionParams = frozenParams(runtime);
                            snapshot.setProtectionPolicyVersion(runtime.plugin.protectionPolicyVersion(positionParams));
                            if (runtime.state != null && runtime.state.getFrozenLeverage() != null) {
                                snapshot.setLeverage(runtime.state.getFrozenLeverage());
                                snapshot.setEntryPrice(runtime.state.getEntryPrice());
                            }
                            boolean includeDynamic = runtime.dynamicProtectionRequested.getAndSet(false) && !runtime.hasPendingAction();
                            BigDecimal hardStopRatio = resolveHardStopRatio(runtime);
                            if (snapshot.getProtectionPolicyVersion() != null && snapshot.getProtectionPolicyVersion() >= 2 && hardStopRatio != null
                                && hardStopRatio.signum() > 0 && hardStopRatio.compareTo(BigDecimal.ONE) < 0) {
                                if (runtime.state.getStopLossPrice() == null) {
                                    BigDecimal stop = runtime.plugin.protectionStopPrice(snapshot.getEntryPrice(),
                                        snapshot.getPositionSide(), hardStopRatio, snapshot.getLeverage(), positionParams);
                                    if (stop == null) {
                                        throw new IllegalStateException("策略未提供冻结保护规则对应的硬止损价格");
                                    }
                                    runtime.state.setStopLossPrice(runtime.protectionRule == null ? stop
                                        : org.dromara.quant.exchange.QuantityNormalizer.protectionPrice(stop, runtime.protectionRule, snapshot.getPositionSide(), "STOP_MARKET"));
                                    try {
                                        stateService.save(runtime.state);
                                    } catch (RuntimeException ex) {
                                        // 冻结落库未确认时不能派发，也不能把内存值当成已持久化；先重载以处理提交结果不明。
                                        runtime.state.setStopLossPrice(null);
                                        runtime.stateRefreshRequired = true;
                                        invalidatePositionFacts(runtime);
                                        runtime.nextReconcileAt = 0L;
                                        requestReconciliation(runtime);
                                        throw ex;
                                    }
                                }
                                snapshot.setProtectionStopLossPrice(runtime.state.getStopLossPrice());
                            }
                            BigDecimal current = runtime.currentPrice() != null ? runtime.currentPrice() : snapshot.getMarkPrice();
                            List<ProtectionSignal> signals = List.of();
                            RuntimeException signalFailure = null;
                            try {
                                if (includeDynamic) {
                                    if (current == null || current.signum() <= 0) {
                                        throw new IllegalStateException("缺少有效行情价格，不能确认策略止盈止损目标");
                                    }
                                    signals = protectionSignals(runtime, buildContext(runtime, current, new ExchangeGateway.MarketEvent("PROTECTION_SYNC",
                                     runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(), current, null, Instant.now())), frozenParams(runtime));
                                }
                            } catch (RuntimeException ex) {
                                // 目标计算失败不能阻断硬止损，也不能以空目标撤掉已有动态保护。
                                signalFailure = ex;
                            }
                            work = new ProtectionWork(runtime.credential.getId(), snapshot, runtime.state, hardStopRatio, runtime.state == null ? snapshot.getQuantity() :
                             runtime.state.getInitialPositionQty(), signals, includeDynamic, !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode()), signalFailure);
                        }
                        failedWork = work;
                        if (runtime.closed || !leaseHeld.get()) {
                            break;
                        }
                        if (!leaseService.acquireOrRenew(runtime.instance.getId(), work.credentialId(), work.position().getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
                            runtime.marketHealthy = false;
                            runtime.protectionRequested.set(false);
                            protectionSyncFailed.set(true);
                            break;
                        }
                        if (!isCurrentProtectionWork(runtime, work)) {
                            runtime.protectionRequested.set(true);
                            runtime.dynamicProtectionRequested.set(true);
                            continue;
                        }
                        if (heartbeat == null) {
                            heartbeat = Thread.ofVirtual().name("quant-protection-lease").start(() -> {
                                try {
                                    while (renewing.get()) {
                                        Thread.sleep(5000);
                                        if (!renewing.get()) {
                                            break;
                                        }
                                        if (!leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
                                            leaseHeld.set(false);
                                            runtime.marketHealthy = false;
                                            break;
                                        }
                                    }
                                } catch (InterruptedException ex) {
                                    Thread.currentThread().interrupt();
                                } catch (RuntimeException ex) {
                                    leaseHeld.set(false);
                                    runtime.marketHealthy = false;
                                }
                            });
                        }
                        RuntimeException failure = null;
                        boolean hardStopConfirmed = false;
                        int confirmedStep = 0;
                        // 硬止损优先并独立确认；止盈等其他目标失败不能跳过硬止损。
                        try {
                            if (work.ratio() == null || work.ratio().signum() <= 0) {
                                throw new IllegalStateException("缺少有效硬止损比例");
                            }
                            if (protectionOrderService.ensureMarginHardStop(work.credentialId(), work.position(), work.ratio(), work.live()) == null) {
                                throw new IllegalStateException("持仓字段不足，硬止损未创建");
                            }
                            hardStopConfirmed = true;
                        } catch (RuntimeException ex) {
                            failure = ex;
                        }
                        boolean hardStopAlreadyTriggered = failure instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException rejected
                            && Integer.valueOf(-2021).equals(rejected.code());
                        if (!hardStopConfirmed) {
                            // 整仓硬止损未确认时，不再串行提交动态止盈/阶梯保护。
                            // 本地镜像退出必须尽快接管；其它已有交易所保护单保持不动，
                            // 后续持仓核验再恢复缺失的交易所保护，不能用非硬止损请求拖延兜底。
                            if (isProtectionStatePending(failure)) {
                                log.warn("Binance 硬止损尚未确认，跳过本轮非紧急保护同步并保留本地镜像保护 instanceId={} credentialId={} symbol={} positionId={} triggerPrice={} currentPrice={}",
                                    runtime.instance.getId(), work.credentialId(), work.position().getSymbol(), work.position().getId(),
                                    work.position().getProtectionStopLossPrice(), runtime.currentPrice(), failure);
                            } else {
                                log.warn("Binance 硬止损尚未确认，跳过本轮非紧急保护同步并保留本地镜像保护 instanceId={} credentialId={} symbol={} positionId={} triggerPrice={} currentPrice={} reason={}",
                                    runtime.instance.getId(), work.credentialId(), work.position().getSymbol(), work.position().getId(),
                                    work.position().getProtectionStopLossPrice(), runtime.currentPrice(), failure.getMessage());
                            }
                        } else {
                            try {
                                if (work.signalFailure() != null) {
                                    throw work.signalFailure();
                                }
                                if (work.dynamic() && isCurrentProtectionWork(runtime, work) && !runtime.closed && leaseHeld.get()
                                    && leaseService.acquireOrRenew(runtime.instance.getId(), work.credentialId(), work.position().getSymbol(),
                                        runtime.credential.getCredentialRuntimeVersion())) {
                                    // 硬止损价可能已冻结；跨类型覆盖必须由保护服务精确核实实际委托，不能用重算价格提前过滤。
                                    List<ProtectionSignal> exchangeSignals = deduplicateExchangeProtectionSignals(work.signals(), work.position(), work.initialQuantity(),
                                     null, runtime.protectionRule, work.state() != null && work.state().getFrozenLeverage() != null ?
                                      work.state().getFrozenLeverage() : work.position().getLeverage() == null ? 1 : work.position().getLeverage());
                                    protectionOrderService.syncStrategyProtections(work.credentialId(), work.position(), work.initialQuantity(), exchangeSignals,
                                work.state() == null ? null : work.state().getFirstTakeProfitTargetQty() == null ? null :
                                      PositionProtectionState.remainingFirstProfit(work.state()),
                                        work.state() == null ? null : work.state().getFirstTakeProfitLocalExecutedQty(), work.live());
                                }
                            } catch (RuntimeException ex) {
                                if (failure == null) {
                                    failure = ex;
                                } else if (failure != ex) {
                                    failure.addSuppressed(ex);
                                }
                            }
                            // 阶梯保护单逐类型同步；首次止盈失败不能阻止核实已独立生效的 STEP_TP。
                            try {
                                confirmedStep = protectionOrderService.confirmedStep(work.credentialId(), work.position());
                            } catch (RuntimeException ex) {
                                if (failure == null) {
                                    failure = ex;
                                } else if (failure != ex) {
                                    failure.addSuppressed(ex);
                                }
                            }
                        }
                        if (!leaseHeld.get() || !leaseService.acquireOrRenew(runtime.instance.getId(), work.credentialId(), work.position().getSymbol(), runtime.credential.getCredentialRuntimeVersion())) {
                            runtime.marketHealthy = false;
                            runtime.protectionRequested.set(false);
                            protectionSyncFailed.set(true);
                            break;
                        }
                        boolean obsolete;
                        synchronized (runtime) {
                            obsolete =
                             runtime.position == null || !Objects.equals(runtime.position.getId(), work.position().getId()) || runtime.state == null || !Objects.equals(runtime.state.getPositionCycleKey(), work.position().getProtectionCycleKey());
                            boolean current =
                             !runtime.closed && !obsolete && runtime.state == work.state() && runtime.position.getQuantity().compareTo(work.position().getQuantity()) == 0;
                            if (current) {
                                runtime.hardStopConfirmed = hardStopConfirmed;
                                if (hardStopConfirmed) {
                                    runtime.hardStopUnprotectedSince = 0L;
                                    runtime.hardStopConfirmationPending = false;
                                } else {
                                    runtime.hardStopConfirmationPending = isProtectionStatePending(failure);
                                    // UNKNOWN/触发中状态只做精确核验，不启动 5 秒容忍计时；从明确确认未生效后开始计时。
                                    if (!runtime.hardStopConfirmationPending) {
                                        scheduleHardStopFailureExit(runtime, work.position(), work.state());
                                    }
                                }
                                int previousStep = runtime.state.getConfirmedProtectionStep() == null ? 0 : runtime.state.getConfirmedProtectionStep();
                                int highestStep = runtime.state.getHighestStep() == null ? 0 : runtime.state.getHighestStep();
                                if (confirmedStep > previousStep || confirmedStep > highestStep) {
                                    runtime.state.setConfirmedProtectionStep(Math.max(previousStep, confirmedStep));
                                    runtime.state.setHighestStep(Math.max(highestStep, confirmedStep));
                                    stateService.save(runtime.state);
                                    publishPositionPerformance(runtime);
                                }
                                if (failure != null) {
                                    protectionSyncFailed.set(true);
                                    markProtectionDegraded(runtime, "交易所保护创建/同步失败", failure);
                                } else if (work.dynamic() && runtime.protectionDegraded && !runtime.hasPendingAction()) {
                                    // 保护恢复只能解除自身降级；未知成交/持仓归属必须由事实恢复链路核实。
                                    if (!Boolean.TRUE.equals(runtime.state.getUnsafeRecovery())) {
                                        runtime.state.setRecoveryRequired(false);
                                    }
                                    stateService.save(runtime.state);
                                    runtime.protectionDegraded = false;
                                    clearProtectionErrorAfterConfirmedSync(runtime);
                                }
                            } else if (!runtime.closed && !obsolete) {
                                // 同一持仓数量改变：下一轮先挂正确保护再撤旧，不能清空全部保护。
                                runtime.protectionRequested.set(true);
                            }
                        }
                        boolean protectionAlreadyTriggered = hardStopAlreadyTriggered
                            || failure instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException rejected
                            && Integer.valueOf(-2021).equals(rejected.code());
                        if (protectionAlreadyTriggered && !obsolete) {
                            StrategyContext emergencyContext = null;
                            synchronized (runtime) {
                                if (!runtime.closed && runtime.state != null && runtime.state == work.state() && runtime.position != null
                                    && Objects.equals(runtime.position.getId(), work.position().getId())
                                    && Objects.equals(runtime.state.getPositionCycleKey(), work.position().getProtectionCycleKey())
                                    && !runtime.hasPendingAction()) {
                                    BigDecimal emergencyPrice = runtime.currentPrice() != null ? runtime.currentPrice()
                                        : runtime.position.getMarkPrice() != null ? runtime.position.getMarkPrice() : runtime.position.getEntryPrice();
                                    if (emergencyPrice != null && emergencyPrice.signum() > 0) {
                                        emergencyContext = buildContext(runtime, emergencyPrice, new ExchangeGateway.MarketEvent(
                                            hardStopAlreadyTriggered ? "HARD_STOP_REJECTED" : "STEP_TP_ALREADY_TRIGGERED",
                                            runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(), emergencyPrice, null, Instant.now()));
                                    }
                                }
                            }
                            if (emergencyContext != null) {
                                evaluateExit(runtime, emergencyContext, true, work.state(), work.position().getId(),
                                    work.position().getProtectionCycleKey());
                            }
                        }
                        if (obsolete) {
                            QuantStrategyPositionState cleanupState;
                            synchronized (runtime) {
                                cleanupState = runtime.state;
                                if (runtime.position == null && isSameProtectionCycleState(cleanupState, work.position().getId(),
                                    work.position().getProtectionCycleKey())) {
                                    runtime.protectionCleanupPending = true;
                                    // 仅能标记旧任务所属周期；不能把新周期状态改成旧持仓的清理状态。
                                    cleanupState.setStatus("PROTECTION_CLEANUP");
                                    cleanupState.setRecoveryRequired(true);
                                    cleanupState.setUnsafeRecovery(true);
                                    stateService.save(cleanupState);
                                }
                            }
                            // 先确认交易所确实空仓，再撤保护单；本地持仓过期不能作为撤单依据。
                            ProtectionCleanupResult cleanup = cleanupProtectionIfExchangeFlat(runtime, work.position().getId(), work.position().getProtectionCycleKey(),
                             work.live(), "迟到保护清理");
                            boolean exchangeFlat = cleanup.exchangeFlat();
                            boolean cleaned = cleanup.cleaned();

                            synchronized (runtime) {
                                // 旧清理任务只能更新自己所属周期的清理标志，不能覆盖新周期的门禁状态。
                                if (!runtime.closed && runtime.position == null && runtime.state == cleanupState
                                    && isSameProtectionCycleState(cleanupState, work.position().getId(), work.position().getProtectionCycleKey())
                                    && !runtime.hasPendingAction()) {
                                    runtime.protectionCleanupPending = !cleaned;
                                    if (exchangeFlat) {
                                        blockCloseCandle(runtime, runtime.lastEvaluatedKlineOpenTime);
                                        stateService.markClosed(cleanupState);
                                        runtime.state = stateService.findByInstance(runtime.instance.getId());
                                        // 保护单撤销失败仍必须阻止新开仓；但已确认空仓的记录不应继续占用最大持仓数。
                                        runtime.protectionCleanupPending = !cleaned;
                                        log.info("迟到保护清理后已确认交易所空仓，释放策略持仓名额 instanceId={} symbol={} protectionCleaned={}", runtime.instance.getId(), runtime.symbol.getSymbol(),
                                         cleaned);
                                    }
                                }
                            }
                            if (!exchangeFlat) {
                                log.error("交易所持仓未确认空仓，保留保护单并禁止下一次开仓 instanceId={} positionId={}", runtime.instance.getId(), work.position().getId());
                            } else if (!cleaned) {
                                log.error("迟到保护未清理，禁止下一次开仓 instanceId={} positionId={}", runtime.instance.getId(), work.position().getId());
                            }
                            requestReconciliation(runtime);
                        }
                    } while (!runtime.closed && !runtime.exitCoordinating.get() && runtime.protectionRequested.get());
                } catch (RuntimeException ex) {
                    protectionSyncFailed.set(true);
                    synchronized (runtime) {
                        // 异步任务可能在旧持仓周期执行期间观察到新周期；异常只能降级其所属的当前周期。
                        if (failedWork != null && isCurrentProtectionWork(runtime, failedWork)) {
                            markProtectionDegraded(runtime, "异步保护恢复失败", ex);
                        } else {
                            log.warn("过期保护任务异常不修改当前持仓周期状态 instanceId={} symbol={} failedPositionId={} failedCycle={} currentPositionId={} currentCycle={}",
                                runtime.instance.getId(), runtime.symbol.getSymbol(),
                                failedWork == null ? null : failedWork.position().getId(),
                                failedWork == null ? null : failedWork.position().getProtectionCycleKey(),
                                runtime.position == null ? null : runtime.position.getId(),
                                runtime.state == null ? null : runtime.state.getPositionCycleKey(), ex);
                        }
                    }
                } finally {
                    renewing.set(false);
                    if (heartbeat != null) {
                        // 不主动中断心跳线程，避免在 JDBC 调用期间关闭数据库 Socket。
                        boolean interrupted = false;
                        for (; ; ) {
                            try {
                                heartbeat.join();
                                break;
                            } catch (InterruptedException ex) {
                                interrupted = true;
                            }
                        }
                        if (interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    runtime.protectionSyncing.set(false);
                    if (!runtime.closed && protectionSyncFailed.get()) {
                        // 保护同步失败后立即触发一次账户事实核验；核验完成后沿用既有节流重试，
                        // 由 requestProtectionSync 复用原保护意图/客户端 ID 恢复 Binance 保护。
                        requestReconciliation(runtime);
                    }
                    if (!runtime.closed && runtime.protectionRequested.get()) {
                        requestProtectionSync(runtime, runtime.dynamicProtectionRequested.get());
                    }
                }
                });
            } catch (java.util.concurrent.RejectedExecutionException ex) {
                runtime.protectionSyncing.set(false);
                runtime.protectionRequested.set(true);
                log.warn("保护同步任务未能提交，保留保护意图并安排延迟重试 instanceId={} credentialId={} symbol={} executorShutdown={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), recoveryExecutor.isShutdown());
                java.util.concurrent.CompletableFuture.delayedExecutor(5_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .execute(() -> {
                        if (!runtime.closed) {
                            requestProtectionSync(runtime, runtime.dynamicProtectionRequested.get());
                        }
                    });
            }
        }
    }

    private boolean isSameProtectionCycleState(QuantStrategyPositionState state, Long positionId, String positionCycleKey) {
        return state != null && Objects.equals(state.getPositionId(), positionId)
            && Objects.equals(state.getPositionCycleKey(), positionCycleKey);
    }

    /**
     * 保护工作快照只有在持仓、周期、状态对象和数量均未变化时才允许开始下一项交易所操作。
     */
    private boolean isCurrentProtectionWork(ActiveRuntime runtime, ProtectionWork work) {
        synchronized (runtime) {
            return !runtime.closed && runtime.state == work.state() && runtime.position != null
                && Objects.equals(runtime.position.getId(), work.position().getId())
                && Objects.equals(runtime.state == null ? null : runtime.state.getPositionCycleKey(), work.position().getProtectionCycleKey())
                && runtime.position.getQuantity() != null && work.position().getQuantity() != null
                && runtime.position.getQuantity().compareTo(work.position().getQuantity()) == 0;
        }
    }

    /**
     * 标记保护链路降级并阻止后续开仓，等待保护状态恢复确认。
     */
    private void markProtectionDegraded(ActiveRuntime runtime, String reason, RuntimeException ex) {
        if (runtime.state != null) {
            runtime.state.setRecoveryRequired(true);
            // 保护状态未知由目标/派发门禁处理，不能据此把已确认的持仓归属改成不可信，阻断本地安全减仓。
            stateService.save(runtime.state);
        }
        // 保留运行时监管和本地退出能力，仅阻止下一次开仓。
        runtime.protectionDegraded = true;
        if (isProtectionStatePending(ex)) {
            log.warn("{}：保护事实尚待交易所核实，保持开仓阻断 instanceId={} symbol={} detail={}", reason, runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getMessage());
            return;
        }
        runtime.instance.setLastError(reason + "，保留本地止损并等待恢复: " + ex.getMessage());
        instanceMapper.updateById(runtime.instance);
        log.error("{} instanceId={} symbol={}", reason, runtime.instance.getId(), runtime.symbol.getSymbol(), ex);
    }

    /** 仅在整轮保护同步已确认成功后清除本功能写入的旧错误，避免覆盖其他运行错误。 */
    private void clearProtectionErrorAfterConfirmedSync(ActiveRuntime runtime) {
        String lastError = runtime.instance.getLastError();
        if (lastError == null || !lastError.startsWith("交易所保护创建/同步失败")) {
            return;
        }
        runtime.instance.setLastError("");
        if (instanceMapper.updateById(runtime.instance) != 1) {
            runtime.instance.setLastError(lastError);
            log.warn("保护状态已恢复，但策略实例旧错误未能清除 instanceId={} symbol={}", runtime.instance.getId(), runtime.symbol.getSymbol());
        }
    }

    private boolean isProtectionStatePending(RuntimeException ex) {
        return ex instanceof ProtectionOrderService.ProtectionExecutionPendingException || ex instanceof ProtectionTargetCoordinator.PendingTargetException;
    }

    /**
     * 硬止损连续未确认时启动 5 秒安全窗口。未知派发结果必须先核实，不能直接按拒绝处理。
     */
    private void scheduleHardStopFailureExit(ActiveRuntime runtime, QuantPosition position, QuantStrategyPositionState state) {
        long delay;
        synchronized (runtime) {
            if (runtime.closed || runtime.position == null || runtime.state != state
                || !Objects.equals(runtime.position.getId(), position.getId())
                || !Objects.equals(runtime.state.getPositionCycleKey(), position.getProtectionCycleKey())
                || runtime.hardStopConfirmed) {
                return;
            }
            if (runtime.hardStopUnprotectedSince == 0L) {
                runtime.hardStopUnprotectedSince = System.currentTimeMillis();
            }
            // 5 秒窗口到期后仍在核验时按 1 秒间隔重试，避免 UNKNOWN 状态形成毫秒级调度循环。
            delay = Math.max(1_000L, 5_000L - (System.currentTimeMillis() - runtime.hardStopUnprotectedSince));
        }
        java.util.concurrent.CompletableFuture.delayedExecutor(delay, java.util.concurrent.TimeUnit.MILLISECONDS)
            .execute(() -> checkHardStopFailureExit(runtime, position.getId(), position.getProtectionCycleKey(), state));
    }

    private void checkHardStopFailureExit(ActiveRuntime runtime, Long positionId, String cycleKey, QuantStrategyPositionState expectedState) {
        StrategyContext emergencyContext = null;
        boolean retryVerification = false;
        synchronized (runtime) {
            if (runtime.closed || runtime.state != expectedState || runtime.position == null
                || !Objects.equals(runtime.position.getId(), positionId)
                || !Objects.equals(runtime.state.getPositionCycleKey(), cycleKey) || runtime.hardStopConfirmed) {
                return;
            }
            if (runtime.protectionSyncing.get() || runtime.hardStopConfirmationPending) {
                retryVerification = true;
            } else if (System.currentTimeMillis() - runtime.hardStopUnprotectedSince < 5_000L) {
                retryVerification = true;
            } else if (!runtime.hasPendingAction() && !runtime.exitCoordinating.get()) {
                BigDecimal price = runtime.currentPrice() != null ? runtime.currentPrice()
                    : runtime.position.getMarkPrice() != null ? runtime.position.getMarkPrice() : runtime.position.getEntryPrice();
                if (price != null && price.signum() > 0) {
                    emergencyContext = buildContext(runtime, price, new ExchangeGateway.MarketEvent(
                        "HARD_STOP_UNPROTECTED_TIMEOUT", runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(),
                        price, null, Instant.now()));
                } else {
                    retryVerification = true;
                }
            }
        }
        if (retryVerification) {
            requestReconciliation(runtime);
            scheduleHardStopFailureExit(runtime, runtime.position, expectedState);
        } else if (emergencyContext != null) {
            log.error("硬止损超过 5 秒仍未确认生效，对未保护持仓启动紧急市价平仓 instanceId={} credentialId={} symbol={} positionId={} cycle={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), positionId, cycleKey);
            evaluateExit(runtime, emergencyContext, true, expectedState, positionId, cycleKey);
        }
    }

    /**
     * 对已确认空仓但保护单仍未清理完成的状态进行重试。
     * <p>该重试不依赖 position 状态仍为 OPEN，避免状态归零后失去后续清理机会。
     */
    private boolean retryProtectionCleanupIfNeeded(ActiveRuntime runtime) {
        final QuantStrategyPositionState expectedState;
        final Long positionId;
        final String positionCycleKey;
        synchronized (runtime) {
            if (runtime.closed || !runtime.protectionCleanupPending || runtime.position != null || runtime.state == null || runtime.state.getPositionId() == null || runtime.hasPendingAction()) {
                return false;
            }
            expectedState = runtime.state;
            positionId = expectedState.getPositionId();
            positionCycleKey = expectedState.getPositionCycleKey();
        }
        boolean cleaned;
        try {
            boolean live = !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
            ProtectionCleanupResult cleanup = cleanupProtectionIfExchangeFlat(runtime, positionId, positionCycleKey, live, "残留保护单重试");
            if (!cleanup.exchangeFlat()) {
                requestReconciliation(runtime);
                return false;
            }
            cleaned = cleanup.cleaned();
        } catch (RuntimeException ex) {
            log.warn("残留保护单重试清理失败，继续阻止开仓 instanceId={} positionId={} error={}", runtime.instance.getId(), positionId, ex.getMessage());
            return false;
        }
        synchronized (runtime) {
            if (runtime.state == expectedState && isSameProtectionCycleState(runtime.state, positionId, positionCycleKey)
                && runtime.position == null && !runtime.closed && !runtime.hasPendingAction()) {
                runtime.protectionCleanupPending = !cleaned;
                if (cleaned) {
                    runtime.state.setRecoveryRequired(false);
                    runtime.state.setUnsafeRecovery(false);
                    try {
                        stateService.save(runtime.state);
                    } catch (org.dromara.quant.runtime.service.StrategyPositionStateService.StateConflictException ex) {
                        QuantStrategyPositionState latestState = stateService.findByInstance(runtime.instance.getId());
                        if (latestState != null && Objects.equals(latestState.getPositionId(), positionId)
                            && Objects.equals(latestState.getPositionCycleKey(), positionCycleKey)
                            && "CLOSED".equals(latestState.getStatus())
                            && (latestState.getPositionQty() == null || latestState.getPositionQty().signum() == 0)
                            && latestState.getPendingAction() == null) {
                            runtime.state = latestState;
                            if (!Boolean.TRUE.equals(latestState.getRecoveryRequired()) && !Boolean.TRUE.equals(latestState.getUnsafeRecovery())) {
                                runtime.protectionCleanupPending = false;
                                log.info("残留保护清理期间状态已被并发核实更新，采用最新状态 instanceId={} positionId={}", runtime.instance.getId(), positionId);
                                return false;
                            }
                        } else if (latestState != null) {
                            replaceRuntimeStatePreservingExtrema(runtime, latestState);
                        }
                        runtime.stateRefreshRequired = true;
                        invalidatePositionFacts(runtime);
                        runtime.protectionCleanupPending = true;
                        runtime.nextReconcileAt = System.currentTimeMillis() + 1_000L;
                        runtime.reconcileRequested.set(true);
                        log.warn("残留保护清理状态遇到并发更新，保留开仓阻断并重新核实 instanceId={} positionId={} latestVersion={}",
                            runtime.instance.getId(), positionId, latestState == null ? null : latestState.getVersion());
                        return true;
                    }
                    log.info("残留保护单重试清理成功，解除开仓阻断 instanceId={} positionId={}", runtime.instance.getId(), positionId);
                }
            }
        }
        return false;
    }

    /**
     * 只有交易所持仓确认归零后才清理该周期保护记录。
     */
    private ProtectionCleanupResult cleanupProtectionIfExchangeFlat(ActiveRuntime runtime, Long positionId, String cycleKey, boolean live, String reason) {
        List<ExchangeGateway.PositionSnapshot> snapshots;
        try {
            snapshots = gateway.queryPositions(executionService.toCredential(runtime.credential), runtime.symbol.getSymbol());
        } catch (RuntimeException ex) {
            log.warn("{}时无法确认交易所持仓，保留所有保护单 instanceId={} positionId={} symbol={} error={}", reason, runtime.instance.getId(), positionId, runtime.symbol.getSymbol(),
             ex.getClass().getSimpleName());
            return new ProtectionCleanupResult(false, false);
        }
        boolean exchangeFlat = snapshots != null && snapshots.stream().allMatch(snapshot -> snapshot.quantity() != null && snapshot.quantity().signum() == 0);
        if (!exchangeFlat) {
            log.warn("{}时交易所仍有持仓或持仓结果不完整，保留所有保护单 instanceId={} positionId={} symbol={}", reason, runtime.instance.getId(), positionId, runtime.symbol.getSymbol());
            return new ProtectionCleanupResult(false, false);
        }
        boolean cleaned = protectionOrderService.cancelActiveProtectionOrders(runtime.credential.getId(), positionId, cycleKey, live);
        if (cleaned && live) {
            // Local journal cleanup alone cannot prove that no unmatched exchange-side algo order remains.
            List<ExchangeGateway.ProtectionOrderSnapshot> remaining = gateway.queryProtectionOrders(
                executionService.toCredential(runtime.credential), runtime.symbol.getSymbol());
            cleaned = remaining != null && remaining.isEmpty();
        }
        return new ProtectionCleanupResult(true, cleaned);
    }

    /**
     * 撤销与当前持仓状态不再匹配的过期保护单。
     */
    private boolean cancelStaleProtection(ActiveRuntime runtime) {
        if (runtime == null) {
            return false;
        }
        final QuantStrategyPositionState state;
        final boolean live;
        final Long positionId;
        final String positionCycleKey;
        synchronized (runtime) {
            state = runtime.state;
            live = !"PAPER".equalsIgnoreCase(runtime.credential.getRunMode());
            positionId = state == null ? null : state.getPositionId();
            positionCycleKey = state == null ? null : state.getPositionCycleKey();
        }
        boolean success;

        if (positionId != null) {
            success = protectionOrderService.cancelActiveProtectionOrders(runtime.credential.getId(), positionId, live);
        } else {
            // 旧状态缺少 positionId 时，不能直接当作“没有保护单”放行。
            // LIVE/TESTNET 必须先确认交易所该交易对空仓，再按交易对清理所有活动保护单。
            if (live) {
                List<ExchangeGateway.PositionSnapshot> snapshots;
                try {
                    snapshots = gateway.queryPositions(executionService.toCredential(runtime.credential), runtime.symbol.getSymbol());
                } catch (RuntimeException ex) {
                    synchronized (runtime) {
                        if (runtime.state == state && runtime.position == null
                            && (state == null || isSameProtectionCycleState(state, positionId, positionCycleKey))) {
                            markProtectionCleanupUnresolved(runtime, state, "缺少 positionId 且无法核实交易所持仓");
                        }
                    }
                    log.warn("缺少 positionId，无法确认交易所空仓，保留开仓阻断 instanceId={} symbol={} errorType={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName());
                    return false;
                }
                boolean exchangeFlat = snapshots != null && !snapshots.isEmpty() && snapshots.stream()
                    .allMatch(snapshot -> snapshot != null && snapshot.quantity() != null && snapshot.quantity().signum() == 0);
                if (!exchangeFlat) {
                    synchronized (runtime) {
                        if (runtime.state == state && runtime.position == null
                            && (state == null || isSameProtectionCycleState(state, positionId, positionCycleKey))) {
                            markProtectionCleanupUnresolved(runtime, state, "缺少 positionId 且交易所持仓非空或未知");
                        }
                    }
                    log.warn("缺少 positionId，交易所持仓非空或结果不完整，保留开仓阻断 instanceId={} symbol={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol());
                    return false;
                }
            }
            synchronized (runtime) {
                if (runtime.state != state || runtime.position != null
                    || (state != null && !isSameProtectionCycleState(state, positionId, positionCycleKey))) {
                    return false;
                }
            }
            success = protectionOrderService.cancelActiveProtectionOrdersForSymbol(
                runtime.credential.getId(), runtime.symbol.getSymbol(), live);
        }

        synchronized (runtime) {
            // 交易所撤单期间可能切换持仓周期；旧任务不能更新新周期状态或清理门禁。
            if (runtime.state != state || runtime.position != null
                || (state != null && !isSameProtectionCycleState(state, positionId, positionCycleKey))) {
                return false;
            }
            runtime.protectionCleanupPending = !success;
            if (state != null) {
                // 普通策略由本层负责清理单持仓执行目标；公共服务只处理跨策略通用事实。
                state.setPendingTargetQuantity(null);
                state.setStatus("CLOSED");
                state.setPositionQty(BigDecimal.ZERO);
                stateService.updateClosedProtectionCleanup(state, success);
            }
        }
        if (!success) {
            log.warn("持仓保护单清理未确认，已保留恢复阻断 instanceId={} positionId={} symbol={}",
                runtime.instance.getId(), positionId, runtime.symbol.getSymbol());
            return false;
        }
        log.info("持仓保护单已确认清理 instanceId={} positionId={} symbol={} live={}",
            runtime.instance.getId(), positionId, runtime.symbol.getSymbol(), live);
        return true;
    }

    private void markProtectionCleanupUnresolved(ActiveRuntime runtime, QuantStrategyPositionState state, String reason) {
        runtime.protectionCleanupPending = true;
        if (state != null) {
            // 只记录“需恢复”，不能在交易所事实未知时伪造 CLOSED 或清除待执行身份。
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(true);
            stateService.save(state);
        }
        runtime.instance.setLastError(reason + "，已暂停新开仓并等待再次核实");
        instanceMapper.updateById(runtime.instance);
    }

    /**
     * 加载 Runtime 启动所需的初始 K 线和价格快照。
     */
    /**
     * 更新开仓后的最高/最低价格。
     */
    private boolean updateRuntimeExtrema(ActiveRuntime runtime, BigDecimal price) {
        if (runtime.state == null || runtime.position == null || price == null || price.signum() <= 0) {
            return !runtime.stateRefreshRequired && !runtime.extremaPersistencePending;
        }
        boolean changed = false;
        boolean priceExtremaChanged = false;
        if ("SHORT".equalsIgnoreCase(runtime.position.getPositionSide())) {
            if (runtime.state.getLowestPriceSinceEntry() == null || price.compareTo(runtime.state.getLowestPriceSinceEntry()) < 0) {
                runtime.state.setLowestPriceSinceEntry(price);
                changed = true;
                priceExtremaChanged = true;
            }
        } else if (runtime.state.getHighestPriceSinceEntry() == null || price.compareTo(runtime.state.getHighestPriceSinceEntry()) > 0) {
            runtime.state.setHighestPriceSinceEntry(price);
            changed = true;
            priceExtremaChanged = true;
        }
        if (runtime.plugin.supportsProtectionSteps() && hasFrozenProtectionFacts(runtime)) {
            StrategyContext context = buildContext(runtime, price, new ExchangeGateway.MarketEvent("EXTREMA", runtime.symbol.getSymbol(),
                runtime.strategySymbol.getIntervalCode(), price, null, Instant.now()));
            int reached = runtime.plugin.evaluateProtectionStep(context, frozenParams(runtime));
            if (runtime.state.getHighestStep() == null || reached > runtime.state.getHighestStep()) {
                runtime.state.setHighestStep(reached);
                changed = true;
            }
        }
        if (changed) {
            runtime.extremaPersistencePending = true;
            runtime.extremaPersistenceGeneration.incrementAndGet();
        }
        runtime.extremaPriceEventPending |= priceExtremaChanged;
        if (runtime.stateRefreshRequired) {
            return false;
        }
        if (runtime.extremaPersistencePending) {
            scheduleExtremaPersistence(runtime);
            return false;
        }
        return true;
    }

    /** Persist a stable extrema snapshot outside the Runtime monitor; newer generations are merged before unblocking decisions. */
    private void scheduleExtremaPersistence(ActiveRuntime runtime) {
        if (!runtime.extremaPersistenceRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            recoveryExecutor.execute(() -> {
                boolean reconcile = false;
                try {
                    while (!runtime.closed) {
                        final long generation;
                        final Long instanceId;
                        final String legKey;
                        final Long positionId;
                        final String cycleKey;
                        final BigDecimal highestPrice;
                        final BigDecimal lowestPrice;
                        final Integer highestStep;
                        synchronized (runtime) {
                            if (!runtime.extremaPersistencePending || runtime.stateRefreshRequired || runtime.state == null) {
                                break;
                            }
                            generation = runtime.extremaPersistenceGeneration.get();
                            instanceId = runtime.state.getInstanceId();
                            legKey = runtime.state.getLegKey();
                            positionId = runtime.state.getPositionId();
                            cycleKey = runtime.state.getPositionCycleKey();
                            highestPrice = runtime.state.getHighestPriceSinceEntry();
                            lowestPrice = runtime.state.getLowestPriceSinceEntry();
                            highestStep = runtime.state.getHighestStep();
                        }
                        int updated = stateService.updateExtrema(instanceId, legKey, positionId, cycleKey,
                            highestPrice, lowestPrice, highestStep);
                        synchronized (runtime) {
                            if (runtime.closed || runtime.state == null
                                || !Objects.equals(positionId, runtime.state.getPositionId())
                                || !Objects.equals(cycleKey, runtime.state.getPositionCycleKey())) {
                                break;
                            }
                            if (updated != 1) {
                                runtime.stateRefreshRequired = true;
                                invalidatePositionFacts(runtime);
                                runtime.nextReconcileAt = 0L;
                                reconcile = true;
                                log.warn("持仓极值未能写入当前持仓周期，等待持仓重核 instanceId={} symbol={} positionId={} cycleKey={}",
                                    runtime.instance.getId(), runtime.symbol.getSymbol(), positionId, cycleKey);
                                break;
                            }
                            if (generation != runtime.extremaPersistenceGeneration.get()) {
                                continue;
                            }
                            runtime.extremaPersistencePending = false;
                            if (runtime.extremaPriceEventPending) {
                                publishPositionPerformance(runtime);
                                runtime.extremaPriceEventPending = false;
                            }
                            if (runtime.protectionSyncDeferred) {
                                runtime.protectionSyncDeferred = false;
                                requestProtectionSync(runtime, true);
                            }
                            break;
                        }
                    }
                } catch (RuntimeException ex) {
                    synchronized (runtime) {
                        if (!runtime.closed && runtime.state != null) {
                            runtime.stateRefreshRequired = true;
                            invalidatePositionFacts(runtime);
                            runtime.nextReconcileAt = 0L;
                            reconcile = true;
                        }
                    }
                    log.warn("持仓极值持久化失败，等待状态重核 instanceId={} symbol={} errorType={}",
                        runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName());
                } finally {
                    runtime.extremaPersistenceRunning.set(false);
                    if (reconcile) {
                        requestReconciliation(runtime);
                    } else if (!runtime.closed && runtime.extremaPersistencePending && !runtime.stateRefreshRequired) {
                        synchronized (runtime) {
                            if (runtime.extremaPersistencePending && !runtime.stateRefreshRequired) {
                                scheduleExtremaPersistence(runtime);
                            }
                        }
                    }
                }
            });
        } catch (RuntimeException ex) {
            runtime.extremaPersistenceRunning.set(false);
            runtime.stateRefreshRequired = true;
            invalidatePositionFacts(runtime);
            runtime.nextReconcileAt = 0L;
            requestReconciliation(runtime);
            log.warn("持仓极值持久化任务无法提交，等待状态重核 instanceId={} symbol={} errorType={}",
                runtime.instance.getId(), runtime.symbol.getSymbol(), ex.getClass().getSimpleName());
        }
    }

    /** Persist the peak from the same fresh mark-price return-rate samples shown in the terminal. */
    private boolean updateRuntimeMaximumReturnRate(ActiveRuntime runtime, BigDecimal markPrice) {
        QuantStrategyPositionState state = runtime.state;
        QuantPosition position = runtime.position;
        if (state == null || position == null || state.getPositionId() == null || state.getPositionCycleKey() == null) {
            return !runtime.maximumReturnRatePersistencePending;
        }
        Integer leverage = state.getFrozenLeverage() != null ? state.getFrozenLeverage() : position.getLeverage();
        BigDecimal rate = StrategyPositionReturnRate.calculate(position.getPositionSide(), position.getQuantity(), position.getEntryPrice(), markPrice, leverage);
        if (rate == null) {
            return !runtime.maximumReturnRatePersistencePending;
        }
        BigDecimal peak = state.getMaximumReturnRate() == null ? BigDecimal.ZERO.max(rate) : state.getMaximumReturnRate().max(rate);
        boolean newPeak = state.getMaximumReturnRate() == null || peak.compareTo(state.getMaximumReturnRate()) > 0;
        if (!newPeak && !runtime.maximumReturnRatePersistencePending) {
            return true;
        }
        if (newPeak) {
            state.setMaximumReturnRate(peak);
            runtime.maximumReturnRatePersistencePending = true;
            runtime.maximumReturnRatePersistenceGeneration.incrementAndGet();
        }
        scheduleMaximumReturnRatePersistence(runtime);
        return false;
    }

    /** Persist a stable return-rate peak outside the Runtime monitor. */
    private void scheduleMaximumReturnRatePersistence(ActiveRuntime runtime) {
        if (!runtime.maximumReturnRatePersistenceRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            recoveryExecutor.execute(() -> {
                boolean persistenceFailed = false;
                try {
                    while (!runtime.closed) {
                        final long generation;
                        final Long instanceId;
                        final String legKey;
                        final Long positionId;
                        final String cycleKey;
                        final BigDecimal peak;
                        synchronized (runtime) {
                            if (!runtime.maximumReturnRatePersistencePending || runtime.stateRefreshRequired || runtime.state == null) {
                                break;
                            }
                            generation = runtime.maximumReturnRatePersistenceGeneration.get();
                            instanceId = runtime.state.getInstanceId();
                            legKey = runtime.state.getLegKey();
                            positionId = runtime.state.getPositionId();
                            cycleKey = runtime.state.getPositionCycleKey();
                            peak = runtime.state.getMaximumReturnRate();
                        }
                        int updated = stateService.updateMaximumReturnRate(instanceId, legKey, positionId, cycleKey, peak);
                        synchronized (runtime) {
                            if (runtime.closed || runtime.state == null
                                || !Objects.equals(positionId, runtime.state.getPositionId())
                                || !Objects.equals(cycleKey, runtime.state.getPositionCycleKey())) {
                                break;
                            }
                            if (updated != 1) {
                                persistenceFailed = true;
                                log.warn("持仓最大回报率未写入当前持仓周期，等待后续标记价重试 instanceId={} positionId={} symbol={}",
                                    runtime.instance.getId(), positionId, runtime.symbol.getSymbol());
                                break;
                            }
                            if (generation != runtime.maximumReturnRatePersistenceGeneration.get()) {
                                continue;
                            }
                            runtime.maximumReturnRatePersistencePending = false;
                            publishPositionPerformance(runtime);
                            break;
                        }
                    }
                } catch (RuntimeException ex) {
                    persistenceFailed = true;
                    log.warn("持仓最大回报率持久化失败，等待后续标记价重试 instanceId={} positionId={} errorType={}",
                        runtime.instance.getId(), runtime.state == null ? null : runtime.state.getPositionId(),
                        ex.getClass().getSimpleName());
                } finally {
                    runtime.maximumReturnRatePersistenceRunning.set(false);
                    if (!persistenceFailed && !runtime.closed && runtime.maximumReturnRatePersistencePending && !runtime.stateRefreshRequired) {
                        synchronized (runtime) {
                            if (runtime.maximumReturnRatePersistencePending && !runtime.stateRefreshRequired) {
                                scheduleMaximumReturnRatePersistence(runtime);
                            }
                        }
                    }
                }
            });
        } catch (RuntimeException ex) {
            runtime.maximumReturnRatePersistenceRunning.set(false);
            log.warn("持仓最大回报率持久化任务无法提交，等待后续标记价重试 instanceId={} positionId={} errorType={}",
                runtime.instance.getId(), runtime.state == null ? null : runtime.state.getPositionId(),
                ex.getClass().getSimpleName());
        }
    }

    /** 重载完整状态时只合并同一持仓周期的未落库极值，绝不把旧数量、待确认动作或恢复位覆盖回去。 */
    private void replaceRuntimeStatePreservingExtrema(ActiveRuntime runtime, QuantStrategyPositionState latest) {
        if (latest == null) {
            throw new IllegalStateException("策略持仓状态行缺失，禁止按本地旧状态恢复: instanceId=" + runtime.instance.getId());
        }
        QuantStrategyPositionState previous = runtime.state;
        boolean sameCycle = previous != null && previous.getPositionCycleKey() != null
            && previous.getPositionId() != null && Objects.equals(previous.getPositionCycleKey(), latest.getPositionCycleKey())
            && Objects.equals(previous.getPositionId(), latest.getPositionId()) && Objects.equals(previous.getDirection(), latest.getDirection())
            && !"CLOSED".equals(latest.getStatus()) && latest.getPositionQty() != null && latest.getPositionQty().signum() > 0;
        if (runtime.extremaPersistencePending && sameCycle) {
            if (previous.getHighestPriceSinceEntry() != null) {
                latest.setHighestPriceSinceEntry(latest.getHighestPriceSinceEntry() == null ? previous.getHighestPriceSinceEntry()
                    : latest.getHighestPriceSinceEntry().max(previous.getHighestPriceSinceEntry()));
            }
            if (previous.getLowestPriceSinceEntry() != null) {
                latest.setLowestPriceSinceEntry(latest.getLowestPriceSinceEntry() == null ? previous.getLowestPriceSinceEntry()
                    : latest.getLowestPriceSinceEntry().min(previous.getLowestPriceSinceEntry()));
            }
            // 加仓/部分成交可能改变成本和杠杆；旧阶梯只有在收益率口径相同时才能继承。
            if (previous.getHighestStep() != null && previous.getEntryPrice() != null && latest.getEntryPrice() != null
                && previous.getEntryPrice().compareTo(latest.getEntryPrice()) == 0 && Objects.equals(previous.getFrozenLeverage(), latest.getFrozenLeverage())) {
                latest.setHighestStep(Math.max(previous.getHighestStep(), latest.getHighestStep() == null ? 0 : latest.getHighestStep()));
            }
        } else {
            runtime.extremaPersistencePending = false;
            runtime.extremaPriceEventPending = false;
        }
        if (sameCycle && previous.getMaximumReturnRate() != null) {
            latest.setMaximumReturnRate(latest.getMaximumReturnRate() == null ? previous.getMaximumReturnRate()
                : latest.getMaximumReturnRate().max(previous.getMaximumReturnRate()));
        } else if (!sameCycle) {
            runtime.maximumReturnRatePersistencePending = false;
        }
        runtime.state = latest;
        runtime.partialOpenProtectionVerified = false;
    }

    /** 仅在极值状态成功持久化后推送，避免终端显示未落库的峰值。 */
    private void publishPositionPerformance(ActiveRuntime runtime) {
        if (positionPerformanceHub == null || runtime.state == null || runtime.credential == null || runtime.symbol == null) {
            return;
        }
        QuantStrategyPositionState state = runtime.state;
        BigDecimal favorablePrice = "SHORT".equalsIgnoreCase(state.getDirection())
            ? state.getLowestPriceSinceEntry() : state.getHighestPriceSinceEntry();
        BigDecimal ladderMaximumReturnRate = null;
        if (favorablePrice != null) {
            StrategyContext context = buildContext(runtime, favorablePrice, new ExchangeGateway.MarketEvent("PERFORMANCE",
                runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(), favorablePrice, null, Instant.now()));
            BigDecimal maximumReturnRate = runtime.plugin.maximumFavorableReturnRate(context, frozenParams(runtime));
            if (maximumReturnRate != null) {
                ladderMaximumReturnRate = maximumReturnRate.max(BigDecimal.ZERO).multiply(BigDecimal.valueOf(100));
            }
        }
        positionPerformanceHub.publish(new StrategyPositionPerformanceEvent(
            runtime.credential.getId(),
            runtime.instance.getId(),
            state.getPositionId(),
            state.getPositionCycleKey(),
            runtime.symbol.getSymbol(),
            runtime.strategy.getPluginCode(),
            state.getDirection(),
            state.getEntryPrice(),
            state.getInitialPositionQty(),
            state.getInitialMargin(),
            state.getHighestPriceSinceEntry(),
            state.getLowestPriceSinceEntry(),
            state.getMaximumReturnRate(),
            state.getHighestStep(),                    // 14 highestStep
            state.getConfirmedProtectionStep(),        // 15 confirmedProtectionStep
            state.getFrozenLeverage(),                 // 16 frozenLeverage
            ladderMaximumReturnRate, // 17 ladderMaximumReturnRate
            state.getUpdatedAt()                       // 18 updatedAt
        ));
//        positionPerformanceHub.publish(new StrategyPositionPerformanceEvent(runtime.credential.getId(), runtime.instance.getId(), state.getPositionId(), state.getPositionCycleKey(),
//            runtime.symbol.getSymbol(), runtime.strategy.getPluginCode(), state.getDirection(), state.getEntryPrice(), state.getInitialPositionQty(), state.getInitialMargin(), state.getHighestPriceSinceEntry(),
//            state.getLowestPriceSinceEntry(), state.getMaximumReturnRate()));
    }

    /**
     * 同步 StrategyPlugin 计算出的动态保护单。
     */
    private void syncPluginProtections(ActiveRuntime runtime, StrategyContext context) {
        if (runtime.position == null || runtime.state == null || runtime.hasPendingAction()) {
            return;
        }
        List<ProtectionSignal> signals = protectionSignals(runtime, context, frozenParams(runtime));
        String target =
         runtime.position.getId() + ":" + runtime.position.getPositionSide() + ":" + runtime.position.getQuantity().stripTrailingZeros().toPlainString() + ":" + signals.stream().map(signal -> signal.type() + ":" + signal.orderType() + ":" + signal.quantityBase() + ":" + (signal.quantityRate() == null ? "1" : signal.quantityRate().stripTrailingZeros().toPlainString()) + ":" + (signal.triggerPrice() == null ? "null" : signal.triggerPrice().stripTrailingZeros().toPlainString())).sorted().collect(java.util.stream.Collectors.joining("|"));
        long now = System.nanoTime();
        // 正常状态下合并相同目标；保护降级时缩短重试间隔，避免失败目标被 15 秒去重窗口延迟恢复。
        long retryIntervalNanos = java.util.concurrent.TimeUnit.SECONDS.toNanos(runtime.protectionDegraded ? 2 : 15);
        if (target.equals(runtime.lastProtectionTarget) && now - runtime.lastProtectionRequestNanos < retryIntervalNanos) {
            return;
        }
        runtime.lastProtectionTarget = target;
        runtime.lastProtectionRequestNanos = now;
        requestProtectionSync(runtime, true);
    }

    /**
     * 解析当前持仓应使用的固定硬止损比例。
     */
    private BigDecimal resolveHardStopRatio(ActiveRuntime runtime) {
        // 1. 已冻结的历史止损比例优先（开仓时快照，中途不得改变）
        if (runtime.position != null && runtime.state != null && runtime.state.getFrozenStopLossRatio() != null && runtime.state.getFrozenStopLossRatio().signum() > 0) {
            return runtime.state.getFrozenStopLossRatio();
        }
        // 3. 策略默认止损比例
        if (runtime.strategy.getDefaultStopLossRatio() != null && runtime.strategy.getDefaultStopLossRatio().signum() > 0) {
            return runtime.strategy.getDefaultStopLossRatio();
        }
        // 4. 策略固定硬止损
        if (runtime.strategy.getStopLossRatio() != null && runtime.strategy.getStopLossRatio().signum() > 0) {
            return runtime.strategy.getStopLossRatio();
        }
        // 5. 交易对级保证金亏损比例
        if (runtime.strategySymbol.getHardStopMarginLossRatio() != null && runtime.strategySymbol.getHardStopMarginLossRatio().signum() > 0) {
            return runtime.strategySymbol.getHardStopMarginLossRatio();
        }
        // 6. 策略级保证金亏损比例
        return runtime.strategy.getHardStopMarginLossRatio();
    }

    /**
     * 合并策略默认参数与交易对级参数覆盖。
     */
    private Map<String, Object> mergedParams(QuantStrategy strategy, QuantStrategySymbol symbol) {
        Map<String, Object> result = new HashMap<>(parseParams(strategy.getParamsJson()));
        result.putAll(parseParams(symbol.getParamsJson()));
        return result;
    }

    /**
     * 解析对应业务数据。
     */
    private Map<String, Object> parseParams(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return QuantJsonMapper.readMap(json);
        } catch (Exception ex) {
            throw new IllegalArgumentException("策略参数 JSON 无效", ex);
        }
    }

    /**
     * 序列化并保存策略参数 JSON。
     */
    private String writeParams(Map<String, Object> params) {
        try {
            return QuantJsonMapper.writeMap(params);
        } catch (Exception ex) {
            throw new IllegalArgumentException("策略参数快照序列化失败", ex);
        }
    }

    /**
     * 记录策略实例最近一次运行错误。
     */
    private void recordError(QuantStrategyInstance instance, RuntimeException ex) {
        String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        instance.setLastError(message);
        instanceMapper.updateById(instance);
        if (ex instanceof org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException) {
            log.warn("策略对账因本地REST拥堵延后 instanceId={}: {}", instance.getId(), message);
        } else {
            log.error("策略运行时执行失败 instanceId={}: {}", instance.getId(), message, ex);
        }
    }

    /**
     * 停止当前节点的全部策略 Runtime。
     */
    @PreDestroy
    public void destroy() {
        if (credentialInvalidationTopic != null && credentialInvalidationListenerId >= 0) {
            credentialInvalidationTopic.removeListener(credentialInvalidationListenerId);
        }
        if (credentialDisableTopic != null && credentialDisableListenerId >= 0) {
            credentialDisableTopic.removeListener(credentialDisableListenerId);
        }
        stopAll();
        recoveryExecutor.shutdownNow();
        leaseRenewalExecutor.shutdownNow();
    }

    /**
     * 关闭运行实例并释放订阅、租约和调度资源。
     */
    private void stopAll() {
        activeRuntimes.values().forEach(this::closeRuntime);
        activeRuntimes.clear();
        runtimeExtensionCoordinator.stopAll();
    }

    /**
     * 释放单个 Runtime 的订阅和租约资源。
     */
    private void closeRuntime(ActiveRuntime runtime) {
        if (runtime == null) {
            return;
        }
        entryProtectionGateDecisionLogged.remove(runtime.instance.getId());
        java.util.concurrent.Future<?> protectionTask;
        java.util.concurrent.Future<?> exitTask;
        java.util.concurrent.Future<?> entryProtectionCleanupTask;
        AutoCloseable subscription;
        AutoCloseable entryMaSubscription;
        AutoCloseable userSubscription;
        boolean unregisterTelemetry;
        synchronized (runtime) {
            runtime.closed = true;
            unregisterTelemetry = runtime.telemetryRegistered;
            runtime.telemetryRegistered = false;
            protectionTask = runtime.protectionTask;
            exitTask = runtime.exitTask;
            entryProtectionCleanupTask = runtime.entryProtectionCleanupTask;
            subscription = runtime.subscription;
            runtime.subscription = null;
            entryMaSubscription = runtime.entryMaSubscription;
            runtime.entryMaSubscription = null;
            userSubscription = runtime.userSubscription;
            runtime.userSubscription = null;
        }
        // 注销遥测和关闭订阅可能获取其他组件的锁，必须在 Runtime 监视器之外执行。
        if (unregisterTelemetry) {
            slopeTelemetryHub.unregisterRuntime(runtime.strategy.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                runtime.strategySymbol.getIntervalCode(), runtime.instance.getId());
        }
        if (subscription != null) {
            try {
                subscription.close();
            } catch (Exception ignored) {
            }
        }
        if (entryMaSubscription != null) {
            try {
                entryMaSubscription.close();
            } catch (Exception ignored) {
            }
        }
        if (userSubscription != null) {
            try {
                userSubscription.close();
            } catch (Exception ignored) {
            }
        }
        boolean interrupted = false;
        // The market subscription may have callbacks already inside the synchronous entry dispatch path.
        // Fence new callbacks above, then drain the entry critical section before releasing preparation
        // resources or the lease; otherwise an OPEN request could outlive this Runtime's lease.
        interrupted |= awaitEntryDispatchWithLeaseRenewal(runtime);
        preparationService.release(runtime.credential.getId(), runtime.symbol.getSymbol());
        // Drain in-flight protection/exit/entry-cleanup work without the market lock. Keep renewing
        // the lease while waiting so another node cannot take over a still-running exchange operation.
        if (protectionTask != null) {
            try {
                interrupted |= awaitTaskWithLeaseRenewal(runtime, protectionTask);
            } catch (java.util.concurrent.CancellationException ex) {
                log.error("保护任务被提前取消，暂不释放租约 instanceId={}", runtime.instance.getId());
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
        }
        if (exitTask != null) {
            try {
                interrupted |= awaitTaskWithLeaseRenewal(runtime, exitTask);
            } catch (java.util.concurrent.CancellationException ex) {
                log.error("平仓任务被提前取消，暂不释放租约 instanceId={}", runtime.instance.getId());
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
        }
        if (entryProtectionCleanupTask != null) {
            try {
                interrupted |= awaitTaskWithLeaseRenewal(runtime, entryProtectionCleanupTask);
            } catch (java.util.concurrent.CancellationException ex) {
                log.error("开仓前保护清理任务被提前取消，暂不释放租约 instanceId={}", runtime.instance.getId());
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
        }
        boolean leaseLockAcquired = false;
        try {
            // Never block shutdown indefinitely behind a hung lease-renewal database call.
            leaseLockAcquired = runtime.leaseOperationLock.tryLock(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            interrupted = true;
        }
        if (!leaseLockAcquired) {
            log.error("策略运行租约操作仍在途，停止等待并保留租约直至自然过期 instanceId={} credentialId={} symbol={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        try {
            leaseService.release(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
        } finally {
            invalidateLeaseSnapshot(runtime);
            runtime.leaseOperationLock.unlock();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 等待同步开仓决策/派单临界区退出；Runtime已关闭，必须由关闭线程维持租约直至在途请求结束。
     */
    private boolean awaitEntryDispatchWithLeaseRenewal(ActiveRuntime runtime) {
        boolean interrupted = false;
        for (;;) {
            try {
                if (runtime.entryDispatchLock.tryLock(3, java.util.concurrent.TimeUnit.SECONDS)) {
                    runtime.entryDispatchLock.unlock();
                    return interrupted;
                }
            } catch (InterruptedException ex) {
                interrupted = true;
            }
            if ("PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                continue;
            }
            boolean leaseLockAcquired = false;
            try {
                leaseLockAcquired = runtime.leaseOperationLock.tryLock(1, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                interrupted = true;
            }
            if (!leaseLockAcquired) {
                invalidateLeaseSnapshot(runtime);
                log.error("关闭运行时等待开仓派单期间无法取得租约续期锁，继续等待且不释放租约 instanceId={} credentialId={} symbol={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                continue;
            }
            try {
                boolean renewed = leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(),
                    runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion());
                if (!renewed) {
                    invalidateLeaseSnapshot(runtime);
                    log.error("关闭运行时等待开仓派单期间租约续期失败，继续等待且不释放租约 instanceId={} credentialId={} symbol={}",
                        runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                }
            } catch (RuntimeException ex) {
                invalidateLeaseSnapshot(runtime);
                log.error("关闭运行时等待开仓派单期间租约续期异常，继续等待且不释放租约 instanceId={} credentialId={} symbol={}",
                    runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), ex);
            } finally {
                runtime.leaseOperationLock.unlock();
            }
        }
    }

    /**
     * Waits for a trading task while renewing the lease every three seconds. Interruption is
     * remembered but does not abandon an in-flight exchange side effect or release its lease.
     */
    private boolean awaitTaskWithLeaseRenewal(ActiveRuntime runtime, java.util.concurrent.Future<?> task) {
        boolean interrupted = false;
        for (;;) {
            try {
                task.get(3, java.util.concurrent.TimeUnit.SECONDS);
                return interrupted;
            } catch (java.util.concurrent.TimeoutException timeout) {
                if (!"PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                    boolean leaseLockAcquired = false;
                    try {
                        leaseLockAcquired = runtime.leaseOperationLock.tryLock(1, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        interrupted = true;
                    }
                    if (!leaseLockAcquired) {
                        invalidateLeaseSnapshot(runtime);
                        log.error("关闭运行时等待在途交易期间无法取得租约续期锁，继续等待交易结果且不释放租约 instanceId={} credentialId={} symbol={}",
                            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                        continue;
                    }
                    try {
                        boolean renewed = leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion());
                        if (!renewed) {
                            invalidateLeaseSnapshot(runtime);
                            log.error("关闭运行时等待在途交易期间租约续期失败，保持关闭并禁止接管假设 instanceId={} credentialId={} symbol={}",
                                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                        }
                    } finally {
                        runtime.leaseOperationLock.unlock();
                    }
                }
            } catch (InterruptedException ex) {
                interrupted = true;
            } catch (java.util.concurrent.ExecutionException ex) {
                return interrupted;
            } catch (java.util.concurrent.CancellationException ex) {
                throw ex;
            }
        }
    }

    private record EntryExposureSnapshot(Integer maxOpenCount, Long openCount, List<Map<String, Object>> exposures, boolean unavailable) {
        private EntryExposureSnapshot {
            exposures = exposures == null ? null : exposures.stream()
                .map(exposure -> java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(exposure)))
                .toList();
        }

        private static EntryExposureSnapshot notRequired(Integer maxOpenCount) {
            return new EntryExposureSnapshot(maxOpenCount, null, null, false);
        }
    }

    private record EntryAccountSnapshot(BigDecimal availableBalance,
                                        org.dromara.quant.market.AccountBalanceSnapshot balanceSnapshot,
                                        Integer leverage, String marginMode, RuntimeException failure) {
        private static EntryAccountSnapshot notRequired(Integer leverage, String marginMode) {
            return new EntryAccountSnapshot(null, null, leverage, marginMode, null);
        }
    }

    private record EntryBindingSnapshot(Long bindingId, boolean checked, boolean exists,
                                         boolean runtimeEnabled, RuntimeException failure) {
        private static EntryBindingSnapshot notRequired(Long bindingId) {
            return new EntryBindingSnapshot(bindingId, false, true, true, null);
        }
    }

    private record ProtectionWork(Long credentialId, QuantPosition position, QuantStrategyPositionState state, BigDecimal ratio, BigDecimal initialQuantity,
                                  List<ProtectionSignal> signals, boolean dynamic, boolean live, RuntimeException signalFailure) {
    }

    private record ProtectionCleanupResult(boolean exchangeFlat, boolean cleaned) {
    }

    /**
     * 执行恢复流程使用的轻量执行状态投影。
     *
     * @param value 内部状态值
     */
    private record QuantExecutionRecordStatus(String value) {
    }

    private record SlopeContextSnapshot(StrategyContext context, Instant receivedAt, String source, String eventType) {
    }

    /**
     * 单个策略实例在当前 JVM 节点上的活动运行上下文。
     */
    private final class ActiveRuntime {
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
        private final StrategyRuntimeMarketState market = new StrategyRuntimeMarketState();
        /** 独立维护 1 分钟 MA 状态，不参与 ActiveRuntime 主锁。 */
        private final StrategyEntryMaState entryMa = new StrategyEntryMaState();
        private volatile boolean entryMaEnabled;
        private volatile ExchangeGateway.MarketEvent latestDecisionMarketEvent;
        private volatile ExchangeGateway.MarketEvent latestMaBlockedEntryEvent;
        private volatile ExchangeGateway.MarketEvent lastEntryMaRecoveryEvaluationEvent;
        private final AtomicBoolean entryMaRecoveryEvaluationPending = new AtomicBoolean();
        /** 合并同一 Runtime 的插件开仓信号计算任务，避免行情高频事件堆积。 */
        private final AtomicBoolean entryEvaluationPending = new AtomicBoolean();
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
        private final java.util.concurrent.locks.ReentrantLock entryDispatchLock = new java.util.concurrent.locks.ReentrantLock();
        /** 串行化移出 Runtime 状态锁的 PAPER 标记盈亏事务，保持行情事件处理顺序。 */
        private final ReentrantLock paperMarkPriceLock = new ReentrantLock(true);
        /** 单个交易对运行开关；关闭时只禁止新开仓，不停止已有持仓管理。 */
        private volatile boolean runtimeEnabled = true;
        /** Instance-level fill history must be complete before new entries are allowed. */
        private volatile boolean fillProjectionReady = true;
        private volatile long nextFillProjectionLogAt;
        /** 仅保存经数据库核验的租约 epoch 和保守有效期；行情路径只读该快照。 */
        private volatile StrategyRuntimeLeaseService.LeaseSnapshot leaseSnapshot;
        /**
         * FIXED: 仅保护模式；策略/凭证/交易对停用但仍有未平仓持仓时为 true。
         */
        /** OPEN_PENDING 已建立、统一执行服务尚未完成本次派发流程时，禁止并发对账抢先判定未知。 */
        private volatile boolean openDispatchInProgress;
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
        /** 遥测注册成功且尚未注销；与 Runtime 关闭竞态通过状态锁配对。 */
        private boolean telemetryRegistered;
        private volatile java.util.concurrent.Future<?> protectionTask;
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
        private final java.util.concurrent.atomic.AtomicLong maximumReturnRatePersistenceGeneration = new java.util.concurrent.atomic.AtomicLong();
        private final AtomicBoolean maximumReturnRatePersistenceRunning = new AtomicBoolean();
        private boolean extremaPriceEventPending;
        private boolean protectionSyncDeferred;
        private final java.util.concurrent.atomic.AtomicLong extremaPersistenceGeneration = new java.util.concurrent.atomic.AtomicLong();
        private final AtomicBoolean extremaPersistenceRunning = new AtomicBoolean();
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
            int minimumHistoryBars = Math.max(2, plugin.requiredPrimaryMarketHistoryBars(strategySymbol.getIntervalCode(), params));
            int historyLimit = Math.max(minimumHistoryBars, positiveInt(params.get("historyLimit"), 50));
            StrategyRuntimeMarketState initial = marketBootstrapService.loadInitialMarket(credential.getRunMode(),
                symbol.getSymbol(), strategySymbol.getIntervalCode(), historyLimit, minimumHistoryBars,
                plugin.requiresPrimaryMarketReference());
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
            Instant deadline = Instant.now().minusMillis(Math.max(1, properties.getMarket().getMaxEventAgeMillis()));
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
}
