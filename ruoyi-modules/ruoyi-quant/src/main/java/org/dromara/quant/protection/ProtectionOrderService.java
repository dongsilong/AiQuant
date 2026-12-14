package org.dromara.quant.protection;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.ExchangeTradingRuleCache;
import org.dromara.quant.exchange.QuantityNormalizer;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.execution.LiveOrderDispatcher;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.reconcile.ProtectionSystemStopReconcileEvent;
import org.dromara.quant.strategy.ProtectionSignal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 持仓保护单生命周期入口。实际保护单统一由该服务负责创建、更新、撤销和恢复。
 * 策略只给出 ProtectionSignal，不直接访问交易所。
 */
@Service
public class ProtectionOrderService {
    private static final Logger log = LoggerFactory.getLogger(ProtectionOrderService.class);
    private final java.util.concurrent.ConcurrentHashMap<FirstProfitQueryKey, java.util.concurrent.CompletableFuture<FirstProfitFacts>> firstProfitQueries =
        new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * 由策略插件动态维护的保护单类型集合。
     */
    private static final List<String> ACTIVE_STATUSES = List.of("NEW", "WORKING", "ACCEPTED", "PAPER_ACCEPTED", "CANCEL_FAILED", "PREPARED", "DISPATCHING", "PENDING", "UNKNOWN", "REJECTED");
    private static final List<String> MUTABLE_PROTECTION_STATUSES = List.of(
        "NEW", "WORKING", "ACCEPTED", "PAPER_ACCEPTED", "CANCEL_FAILED", "PREPARED", "DISPATCHING", "PENDING", "UNKNOWN");

    public static boolean isActiveProtectionStatus(String status) {
        return status != null && ACTIVE_STATUSES.contains(status.toUpperCase(java.util.Locale.ROOT));
    }
    private static final Set<String> STRATEGY_PROTECTION_TYPES = Set.of("LOCAL_STOP", "SYMBOL_STOP", "FIRST_TP", "STEP_TP");
    private static final List<String> STOP_PROTECTION_TYPES = List.of("SYMBOL_STOP", "LOCAL_STOP", "HARD_STOP", "STEP_TP");
    private final ExchangeGateway gateway;
    private volatile ExchangeTradingRuleCache tradingRuleCache;
    /**
     * 当前领域 Mapper。
     */
    private final QuantProtectionOrderMapper mapper;
    /**
     * 交易执行应用服务。
     */
    private final TradeExecutionApplicationService executionApplicationService;
    private final ProtectionTargetCoordinator targets;
    private final ThreadLocal<ProtectionTargetCoordinator.Lease> targetLease = new ThreadLocal<>();
    @Autowired
    private org.dromara.quant.decision.TradeDecisionLogService decisionLogs;
    private volatile LiveOrderDispatcher liveOrderDispatcher;
    private volatile QuantPositionMapper positionMapper;
    @Autowired
    private ProtectionOrderJournalService protectionJournal;
    @Autowired(required = false)
    private MarketStreamHub marketStreamHub;
    @Autowired(required = false)
    private QuantStrategyMapper strategyMapper;
    @Autowired(required = false)
    private List<StrategyProtectionExecutionVerifier> strategyProtectionExecutionVerifiers = List.of();
    @Autowired(required = false)
    private QuantOrderMapper orderMapper;
    /**
     * 兼容仅提供保护目标协调器以外依赖的测试与调用方。
     */
    @Autowired
    public ProtectionOrderService(ExchangeGateway gateway, QuantProtectionOrderMapper mapper,
                                  TradeExecutionApplicationService executionApplicationService, ProtectionTargetCoordinator targets) {
        this.gateway = gateway;
        this.mapper = mapper;
        this.executionApplicationService = executionApplicationService;
        this.targets = targets;
    }

    public ProtectionOrderService(ExchangeGateway gateway, QuantProtectionOrderMapper mapper, TradeExecutionApplicationService executionApplicationService) {
        this(gateway, mapper, executionApplicationService, null);
    }

    /**
     * 判断当前持仓是否具备策略/保护计算所需的有效字段。
     */
    private static boolean validPosition(QuantPosition position) {
        return position != null && position.getId() != null && position.getEntryPrice() != null && position.getEntryPrice().signum() > 0 && position.getQuantity() != null && position.getQuantity().signum() > 0;
    }

    /**
     * 注入账户交易对串行派发器，供交易所保护单请求使用。
     */
    @Autowired
    public void setLiveOrderDispatcher(LiveOrderDispatcher dispatcher) {
        this.liveOrderDispatcher = java.util.Objects.requireNonNull(dispatcher);
    }

    @Autowired
    public void setQuantPositionMapper(QuantPositionMapper mapper) {
        this.positionMapper = java.util.Objects.requireNonNull(mapper);
    }

    @Autowired
    public void setExchangeTradingRuleCache(ExchangeTradingRuleCache cache) {
        this.tradingRuleCache = java.util.Objects.requireNonNull(cache);
    }

    private LiveOrderDispatcher requireLiveDispatcher() {
        var value = liveOrderDispatcher;
        if (value == null) {
            throw new IllegalStateException("交易所保护单调度器不可用，拒绝直连交易所");
        }
        return value;
    }

    /**
     * 策略订阅启动前检查账户交易对门禁。只恢复持久化身份与交易所精确事实一致的保护创建/撤销，
     * 或由交易所实际保证金模式和杠杆共同证明已生效的配置操作；其他未知状态继续阻止策略启动。
     */
    public boolean recoverDispatchBeforeStrategyStart(Long credentialId, String symbol) {
        LiveOrderDispatcher.ActiveDispatch active = requireLiveDispatcher().activeDispatch(credentialId, symbol);
        if (active == null) {
            return true;
        }
        if (active.clientOrderId() == null || active.dispatchKey() == null) {
            log.warn("策略启动前发现不可自动恢复的派发占用，保持启动阻断 accountId={} symbol={} operation={} dispatchStatus={}", credentialId, symbol,
                active.operationType(), active.dispatchStatus());
            return false;
        }
        if ("PROTECT_CANCEL".equals(active.operationType())) {
            return recoverProtectionCancel(active);
        }
        if ("PROTECT_CREATE".equals(active.operationType())) {
            return recoverProtectionCreate(active);
        }
        if ("CONFIG_SETTINGS".equals(active.operationType())) {
            if (!"CONFIG_APPLIED".equals(active.dispatchStatus())) {
                log.warn("配置派发请求尚无已完成的交易所响应证据，保持策略启动阻断 accountId={} symbol={} dispatchKey={} dispatchStatus={}",
                    credentialId, symbol, active.dispatchKey(), active.dispatchStatus());
                return false;
            }
            return recoverConfigurationSettings(active);
        }
        log.warn("策略启动前发现不可自动恢复的派发占用，保持启动阻断 accountId={} symbol={} operation={} dispatchStatus={}", credentialId, symbol,
            active.operationType(), active.dispatchStatus());
        return false;
    }

    /**
     * CONFIG_APPLIED is persisted only after the original Binance writes returned and
     * the requested settings were read back. DISPATCHING/UNKNOWN cannot prove that an
     * earlier HTTP request has stopped, so they must never be replayed or released here.
     */
    private boolean recoverConfigurationSettings(LiveOrderDispatcher.ActiveDispatch active) {
        if (active == null || active.credentialId() == null || active.symbol() == null || active.dispatchKey() == null
            || active.clientOrderId() == null || !"CONFIG_APPLIED".equals(active.dispatchStatus())) {
            return false;
        }
        String[] identity = active.clientOrderId().split(":", -1);
        if (identity.length != 3 || !"SETTINGS".equals(identity[0])
            || !Set.of("ISOLATED", "CROSSED").contains(identity[1])) {
            log.warn("配置派发票据缺少可核实的目标配置身份，保持启动阻断 accountId={} symbol={} dispatchKey={}",
                active.credentialId(), active.symbol(), active.dispatchKey());
            return false;
        }
        final int expectedLeverage;
        try {
            expectedLeverage = Integer.parseInt(identity[2]);
        } catch (NumberFormatException ex) {
            log.warn("配置派发票据杠杆字段无效，保持启动阻断 accountId={} symbol={} dispatchKey={}",
                active.credentialId(), active.symbol(), active.dispatchKey());
            return false;
        }
        if (expectedLeverage < 1 || expectedLeverage > 125) {
            log.warn("配置派发票据杠杆超出有效范围，保持启动阻断 accountId={} symbol={} dispatchKey={}",
                active.credentialId(), active.symbol(), active.dispatchKey());
            return false;
        }
        LiveOrderDispatcher dispatcher = requireLiveDispatcher();
        if (!dispatcher.matchesConfigurationIntent(active.credentialId(), active.symbol(), identity[1], expectedLeverage)) {
            log.warn("配置派发票据目标与持久化配置意图不一致，保持启动阻断 accountId={} symbol={} dispatchKey={} desiredMarginMode={} desiredLeverage={}",
                active.credentialId(), active.symbol(), active.dispatchKey(), identity[1], expectedLeverage);
            return false;
        }
        try {
            var credentialEntity = executionApplicationService.requireCredential(active.credentialId());
            ExchangeGateway.Credential credential = executionApplicationService.toCredential(credentialEntity);
            org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings actual =
                gateway.querySymbolTradingSettings(credential, active.symbol());
            if (actual == null || actual.symbol() == null || !active.symbol().equalsIgnoreCase(actual.symbol())
                || !identity[1].equalsIgnoreCase(actual.marginMode()) || !Integer.valueOf(expectedLeverage).equals(actual.leverage())) {
                log.warn("已完成的配置派发与交易所当前配置不一致，禁止自动重写并保持启动阻断 accountId={} symbol={} dispatchKey={} desiredMarginMode={} desiredLeverage={} actualMarginMode={} actualLeverage={}",
                    active.credentialId(), active.symbol(), active.dispatchKey(), identity[1], expectedLeverage,
                    actual == null ? null : actual.marginMode(), actual == null ? null : actual.leverage());
                return false;
            }
            if (!isCurrentConfigurationDispatch(dispatcher, active)) {
                return false;
            }
            actual = gateway.querySymbolTradingSettings(credential, active.symbol());
            if (actual == null || actual.symbol() == null || !active.symbol().equalsIgnoreCase(actual.symbol())
                || !identity[1].equalsIgnoreCase(actual.marginMode()) || !Integer.valueOf(expectedLeverage).equals(actual.leverage())) {
                log.warn("配置派发二次回查不一致，继续保持启动阻断 accountId={} symbol={} dispatchKey={}",
                    active.credentialId(), active.symbol(), active.dispatchKey());
                return false;
            }
            boolean recovered = dispatcher.recoveredConfigurationFromExchange(active.credentialId(), active.symbol(), active.dispatchKey(),
                active.clientOrderId(), identity[1], expectedLeverage);
            if (recovered) {
                log.info("已完成的配置派发通过交易所实际配置核实并恢复 accountId={} symbol={} marginMode={} leverage={}",
                    active.credentialId(), active.symbol(), identity[1], expectedLeverage);
            } else {
                log.warn("交易所配置已匹配，但派发票据或持久化配置意图不匹配，继续保持启动阻断 accountId={} symbol={} dispatchKey={}",
                    active.credentialId(), active.symbol(), active.dispatchKey());
            }
            return recovered;
        } catch (org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException
            | org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("配置派发已完成状态核实失败，继续保持启动阻断 accountId={} symbol={} dispatchKey={} errorType={}",
                active.credentialId(), active.symbol(), active.dispatchKey(), ex.getClass().getSimpleName());
            return false;
        }
    }

    private boolean isCurrentConfigurationDispatch(LiveOrderDispatcher dispatcher, LiveOrderDispatcher.ActiveDispatch expected) {
        LiveOrderDispatcher.ActiveDispatch current = dispatcher.activeDispatch(expected.credentialId(), expected.symbol());
        return current != null
            && expected.credentialId().equals(current.credentialId())
            && expected.symbol().equalsIgnoreCase(current.symbol())
            && expected.dispatchKey().equals(current.dispatchKey())
            && expected.clientOrderId().equals(current.clientOrderId())
            && "CONFIG_SETTINGS".equals(current.operationType());
    }

    private boolean recoverProtectionCreate(LiveOrderDispatcher.ActiveDispatch active) {
        QuantProtectionOrder local = mapper.selectOne(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, active.credentialId())
            .eq(QuantProtectionOrder::getSymbol, active.symbol())
            .eq(QuantProtectionOrder::getClientOrderId, active.clientOrderId())
            .last("LIMIT 1"));
        if (local == null || !active.clientOrderId().equals(local.getClientOrderId())) {
            log.warn("策略启动前保护创建票据缺少精确本地意图，保持启动阻断 accountId={} symbol={} clientAlgoId={}", active.credentialId(), active.symbol(), active.clientOrderId());
            return false;
        }
        try {
            QuantPosition targetPosition = new QuantPosition();
            targetPosition.setId(local.getPositionId());
            targetPosition.setSymbol(local.getSymbol());
            targetPosition.setPositionSide(local.getPositionSide());
            targetPosition.setProtectionCycleKey(local.getPositionCycleKey());
            return coordinated(active.credentialId(), targetPosition, local.getProtectionType(), () -> {
                confirmOnExchange(active.credentialId(), local, false);
                // Exchange confirmation and dispatch-ticket recovery do not update the
                // protection-target ledger. Commit the exact confirmed intent before
                // allowing this recovery path to report success.
                if ("WORKING".equals(local.getStatus()) && targetLease.get() != null) {
                    targetLease.get().confirmed(local, local.getStepIndex() == null ? 0 : local.getStepIndex());
                }
                boolean recovered = requireLiveDispatcher().activeDispatch(active.credentialId(), active.symbol()) == null;
                if (!recovered) {
                    log.warn("策略启动前保护创建票据仍未恢复，保持启动阻断 accountId={} symbol={} clientAlgoId={}", active.credentialId(), active.symbol(), active.clientOrderId());
                }
                return recovered;
            });
        } catch (ProtectionOrderDefinitelyAbsentException absent) {
            // An exact absence proof is not a rejection fact. Retire only when this exact cycle
            // and every exchange open-state query independently prove that no exposure or order remains.
            return supersedeInactiveProtectionCreate(active, local);
        } catch (ProtectionConfirmationPendingException pending) {
            // An inconclusive historical lookup is not proof of rejection or cancellation.
            // Retire only when both local and exchange state prove this exact cycle is flat and idle.
            return supersedeInactiveProtectionCreate(active, local);
        } catch (ProtectionExecutionPendingException pending) {
            if (supersedeInactiveProtectionCreate(active, local)) {
                return true;
            }
            // Algo FINISHED alone is not enough. Verify the exact child order before recording a fill.
            try {
                ExchangeGateway.Credential credential = executionApplicationService.toCredential(
                    executionApplicationService.requireCredential(active.credentialId()));
                Long terminalAlgoId = persistVerifiedTriggeredProtection(active.credentialId(), local, credential);
                boolean recovered = requireLiveDispatcher().recoveredFromExchange(active.credentialId(), active.symbol(),
                    active.dispatchKey(), active.clientOrderId(), terminalAlgoId);
                if (!recovered) {
                    log.warn("保护单已触发并核验，但派发票据未能恢复，继续保持调度阻断 accountId={} symbol={} dispatchKey={} clientAlgoId={} algoId={}",
                        active.credentialId(), active.symbol(), active.dispatchKey(), active.clientOrderId(), terminalAlgoId);
                }
                return recovered;
            } catch (org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException | org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                String errorMessage = Objects.toString(ex.getMessage(), "");
                if (errorMessage.length() > 1000) {
                    errorMessage = errorMessage.substring(0, 1000);
                }
                log.warn("保护单触发后的实际子订单尚未完成严格核验，继续保持调度阻断 accountId={} symbol={} dispatchKey={} clientAlgoId={} errorType={} errorMessage={}",
                    active.credentialId(), active.symbol(), active.dispatchKey(), active.clientOrderId(), ex.getClass().getSimpleName(), errorMessage);
                return false;
            }
        } catch (org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException | org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            String errorMessage = Objects.toString(ex.getMessage(), "");
            if (errorMessage.length() > 1000) {
                errorMessage = errorMessage.substring(0, 1000);
            }
            log.warn("策略启动前保护创建事实核实失败，保持启动阻断 accountId={} symbol={} clientAlgoId={} errorType={} errorMessage={}",
                active.credentialId(), active.symbol(), active.clientOrderId(), ex.getClass().getSimpleName(), errorMessage);
            return false;
        }
    }

    /**
     * A protection create no longer needs to occupy the account-symbol slot when
     * its exact local position cycle is closed and every exchange open-state query is complete and empty.
     * SUPERSEDED means no current exposure or active order remains; it does not claim the historical Algo was rejected, canceled, or unfilled.
     */
    /**
     * UNKNOWN 创建请求可能仍在途。交易所当前查无活动委托不能证明旧请求已终止，
     * 因此不得仅凭持仓周期关闭和空闲快照将创建票据标记 SUPERSEDED 并释放派发门禁。
     */
    private boolean supersedeInactiveProtectionCreate(LiveOrderDispatcher.ActiveDispatch active, QuantProtectionOrder local) {
        log.warn("UNKNOWN 保护创建请求无法证明原始请求已终止，拒绝自动 SUPERSEDED 并保持派发阻断 accountId={} symbol={} dispatchKey={} clientAlgoId={}",
            active == null ? null : active.credentialId(), active == null ? null : active.symbol(),
            active == null ? null : active.dispatchKey(), active == null ? null : active.clientOrderId());
        return false;
    }

    /**
     * 私有流事件或连接重建后，异步核实账户当前未决保护撤单；调用方应在工作线程执行。
     */
    public int recoverUnresolvedProtectionCancels(Long credentialId, String symbol) {
        int recovered = 0;
        for (LiveOrderDispatcher.ActiveDispatch active : requireLiveDispatcher().activeProtectionCancels(credentialId, symbol)) {
            try {
                if (recoverProtectionCancel(active)) {
                    recovered++;
                }
            } catch (org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException
                | org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                log.warn("单个交易对保护撤单恢复异常，保留该交易对门禁并继续处理其他交易对 accountId={} symbol={} dispatchKey={} errorType={}",
                    active.credentialId(), active.symbol(), active.dispatchKey(), ex.getClass().getSimpleName(), ex);
            }
        }
        return recovered;
    }

    /**
     * Private-stream and dispatch-block recovery for the single active account/symbol slot.
     * Only exact protection creation and cancellation identities are eligible for automatic recovery.
     */
    public int recoverUnresolvedProtectionDispatches(Long credentialId, String symbol) {
        if (symbol == null || symbol.isBlank()) {
            int recovered = 0;
            for (LiveOrderDispatcher.ActiveDispatch active : requireLiveDispatcher().activeProtectionDispatches(credentialId, null)) {
                try {
                    if (recoverProtectionDispatch(active)) {
                        recovered++;
                    }
                } catch (org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException
                    | org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException ex) {
                    throw ex;
                } catch (RuntimeException ex) {
                    log.warn("单个交易对保护派发恢复异常，保留该交易对门禁并继续处理其他交易对 accountId={} symbol={} dispatchKey={} operationType={} errorType={}",
                        active.credentialId(), active.symbol(), active.dispatchKey(), active.operationType(), ex.getClass().getSimpleName(), ex);
                }
            }
            return recovered;
        }
        LiveOrderDispatcher.ActiveDispatch active = requireLiveDispatcher().activeDispatch(credentialId, symbol);
        return recoverProtectionDispatch(active) ? 1 : 0;
    }

    /**
     * 人工触发单张保护派发票据的事实核验。先匹配页面提交的完整票据身份，
     * 再进入与自动恢复完全相同的核验路径，避免误处理后来产生的新票据。
     */
    public boolean recheckProtectionDispatch(Long credentialId, String symbol, String dispatchKey, String clientOrderId) {
        if (credentialId == null || credentialId <= 0 || symbol == null || symbol.isBlank()
            || dispatchKey == null || dispatchKey.isBlank() || clientOrderId == null || clientOrderId.isBlank()) {
            throw new IllegalArgumentException("派发核查缺少完整票据身份");
        }
        LiveOrderDispatcher.ActiveDispatch active = requireLiveDispatcher().activeDispatch(credentialId, symbol);
        if (active == null || !dispatchKey.equals(active.dispatchKey()) || !clientOrderId.equals(active.clientOrderId())) {
            return false;
        }
        if ("CONFIG_SETTINGS".equals(active.operationType())) {
            if (!"CONFIG_APPLIED".equals(active.dispatchStatus())) {
                throw new IllegalStateException("账户配置派发尚无原始请求已完成的证据，状态为 " + active.dispatchStatus() + "；禁止自动重放，派发阻断保持不变。");
            }
            return retryDeferredManualRecheck(() -> recoverConfigurationSettings(active));
        }
        if (!Set.of("PROTECT_CREATE", "PROTECT_CANCEL").contains(active.operationType())) {
            return false;
        }
        return retryDeferredManualRecheck(() -> recoverProtectionDispatch(active));
    }

    /**
     * 只对本地调度器明确判定“尚未发送”的请求做一次有界退避重试；重放时仍使用原派发票据和原客户端标识。
     * Binance 已返回 418/429 时不在这里重试，继续遵守交易所 Retry-After。
     */
    private boolean retryDeferredManualRecheck(java.util.function.BooleanSupplier action) {
        try {
            return action.getAsBoolean();
        } catch (org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException deferred) {
            long retryAfterMillis = deferred.retryAfterMillis();
            if (retryAfterMillis <= 0L || retryAfterMillis > 15_000L) {
                throw new IllegalStateException(manualRecheckDeferredMessage(deferred), deferred);
            }
            try {
                Thread.sleep(retryAfterMillis + 100L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待 Binance REST 冷却结束时被中断，派发阻断保持不变。", ex);
            }
            try {
                return action.getAsBoolean();
            } catch (org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException retryDeferred) {
                throw new IllegalStateException(manualRecheckDeferredMessage(retryDeferred), retryDeferred);
            } catch (org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException rateLimited) {
                throw new IllegalStateException("Binance 已返回 REST 限流响应，本次核验未完成；请遵守交易所冷却时间后重试，派发阻断保持不变。", rateLimited);
            }
        } catch (org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException rateLimited) {
            throw new IllegalStateException("Binance 已返回 REST 限流响应，本次核验未完成；请遵守交易所冷却时间后重试，派发阻断保持不变。", rateLimited);
        }
    }

    private String manualRecheckDeferredMessage(org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException deferred) {
        if (deferred.retryAfterMillis() <= 0L) {
            return "Binance REST 当前处于人工封禁状态（" + deferred.reason() + "），需要运维确认并恢复 REST 请求后再核查；派发阻断保持不变。";
        }
        return "Binance REST 请求尚未发送，当前调度原因：" + deferred.reason() + "，预计 " + ((deferred.retryAfterMillis() + 999L) / 1000L)
            + " 秒后可重试；本次未释放派发阻断。";
    }

    /** 判断账户交易对是否仍有必须通过精确交易所查询恢复的保护派发票据。 */
    public boolean hasUnresolvedProtectionDispatches(Long credentialId, String symbol) {
        return !requireLiveDispatcher().activeProtectionDispatches(credentialId, symbol).isEmpty();
    }

    private boolean recoverProtectionDispatch(LiveOrderDispatcher.ActiveDispatch active) {
        if (active == null) {
            return false;
        }
        return switch (active.operationType() == null ? "" : active.operationType()) {
            case "PROTECT_CREATE" -> recoverProtectionCreate(active);
            case "PROTECT_CANCEL" -> recoverProtectionCancel(active);
            default -> false;
        };
    }

    private boolean recoverProtectionCancel(LiveOrderDispatcher.ActiveDispatch active) {
        if (active == null || active.credentialId() == null || active.symbol() == null || active.dispatchKey() == null || active.clientOrderId() == null) {
            return false;
        }
        QuantProtectionOrder local = mapper.selectOne(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, active.credentialId())
            .eq(QuantProtectionOrder::getSymbol, active.symbol())
            .eq(QuantProtectionOrder::getClientOrderId, active.clientOrderId())
            .last("LIMIT 1"));
        if (local == null) {
            log.warn("未决保护撤单没有精确本地账本记录，继续占用派发门禁 accountId={} symbol={} dispatchKey={} clientAlgoId={}", active.credentialId(), active.symbol(),
                active.dispatchKey(), active.clientOrderId());
            return false;
        }
        String stage = "LOAD_CREDENTIAL";
        try {
            var credentialEntity = executionApplicationService.requireCredential(active.credentialId());
            ExchangeGateway.Credential credential = executionApplicationService.toCredential(credentialEntity);
            if (!"PROTECT_CANCEL".equals(active.operationType()) || !local.getClientOrderId().equals(active.clientOrderId())) {
                log.warn("未决保护撤单身份校验未通过，继续占用派发门禁 accountId={} symbol={} dispatchKey={} clientAlgoId={} operationType={} localClientAlgoId={}",
                    active.credentialId(), active.symbol(), active.dispatchKey(), active.clientOrderId(), active.operationType(), local.getClientOrderId());
                return false;
            }
            stage = "QUERY_EXCHANGE_PROTECTION";
            ExchangeGateway.ProtectionOrderSnapshot current = gateway.queryProtectionOrder(credential, local.getExchangeOrderId(),
                local.getClientOrderId(), local.getSymbol(), local.getCreatedAtEpochMillis());
            if (isExactUnfilledWorkingProtection(local, current)) {
                // A precise active-order fact proves that the prior cancel did not reach a terminal state.
                // Repeating cancellation with the same exchange/client identity is idempotent; never create a new ticket.
                stage = "RETRY_EXCHANGE_CANCEL";
                try {
                    gateway.cancelProtectionOrder(new ExchangeGateway.CancelProtectionOrderRequest(credential, local.getExchangeOrderId(), local.getClientOrderId(), true));
                } catch (RuntimeException retryFailure) {
                    log.debug("恢复期间重复保护撤单没有明确回执，随后按同一客户端标识查询终态 accountId={} symbol={} clientAlgoId={} errorType={} errorMessage={}",
                        active.credentialId(), active.symbol(), active.clientOrderId(), retryFailure.getClass().getSimpleName(), retryFailure.getMessage());
                }
            }
            stage = "VERIFY_AND_PERSIST_TERMINAL";
            // The cancel request may race with an Algo trigger. Route by the fresh post-cancel
            // snapshot, not by the pre-cancel status used to decide whether retry was necessary.
            ExchangeGateway.ProtectionOrderSnapshot terminal = gateway.queryProtectionOrder(credential, local.getExchangeOrderId(),
                local.getClientOrderId(), local.getSymbol(), local.getCreatedAtEpochMillis());
            if (terminal == null) {
                return false;
            }
            Long terminalAlgoId = "FINISHED".equalsIgnoreCase(terminal.status()) || terminal.actualOrderId() != null
                ? persistVerifiedTriggeredProtection(active.credentialId(), local, credential, terminal)
                : persistVerifiedCancelledProtection(active.credentialId(), local, credential,
                    Set.of("CANCELED", "EXPIRED", "REJECTED"), true, terminal);
            if (terminalAlgoId == null) {
                return false;
            }
            stage = "RELEASE_DISPATCH_GATE";
            boolean recovered = requireLiveDispatcher().recoveredFromExchange(active.credentialId(), active.symbol(), active.dispatchKey(), active.clientOrderId(), terminalAlgoId);
            if (recovered) {
                String recoveryType = "FINISHED".equalsIgnoreCase(terminal.status()) ? "触发成交" : "撤单";
                log.info("未决保护{}已按交易所终态恢复并释放派发门禁 accountId={} symbol={} dispatchKey={} clientAlgoId={} algoId={}", recoveryType,
                    active.credentialId(), active.symbol(), active.dispatchKey(), active.clientOrderId(), terminalAlgoId);
            } else {
                log.warn("未决保护终态已写入，但派发门禁未能释放 accountId={} symbol={} dispatchKey={} clientAlgoId={} algoId={}",
                    active.credentialId(), active.symbol(), active.dispatchKey(), active.clientOrderId(), terminalAlgoId);
            }
            return recovered;
        } catch (org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException | org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            String errorMessage = Objects.toString(ex.getMessage(), "");
            if (errorMessage.length() > 1200) {
                errorMessage = errorMessage.substring(0, 1200);
            }
            log.warn("未决保护撤单核实失败，继续占用派发门禁 accountId={} symbol={} dispatchKey={} clientAlgoId={} stage={} errorType={} errorMessage={}",
                active.credentialId(), active.symbol(), active.dispatchKey(), active.clientOrderId(), stage, ex.getClass().getSimpleName(), errorMessage, ex);
            return false;
        }
    }

    /** 只有完整身份匹配、未成交且仍活动的精确委托，才允许重试原撤单。 */
    private boolean isExactUnfilledWorkingProtection(QuantProtectionOrder local, ExchangeGateway.ProtectionOrderSnapshot actual) {
        return actual != null && Set.of("NEW", "WORKING", "ACCEPTED").contains(actual.status())
            && actual.executedQuantity() != null && actual.executedQuantity().signum() == 0
            && matchesProtectionIdentity(local, actual);
    }

    /**
     * 在目标租约保护下执行单个保护类型的同步操作。
     */
    private <T> T coordinated(Long credentialId, QuantPosition position, String type, java.util.function.Supplier<T> action) {
        if (targets == null) {
            synchronized (this) {
                return action.get();
            }
        }
        try (var lease = targets.acquire(credentialId, position, type)) {
            var previous = targetLease.get();
            targetLease.set(lease);
            try {
                return action.get();
            } finally {
                if (previous == null) {
                    targetLease.remove();
                } else {
                    targetLease.set(previous);
                }
            }
        }
    }

    private void checkTargetLease() {
        if (targetLease.get() != null) {
            targetLease.get().check();
        }
    }

    /**
     * 返回该持仓周期在交易所已确认的最高保护阶梯。
     */
    public int confirmedStep(Long credentialId, QuantPosition position) {
        return targets == null ? 0 : targets.confirmedStep(credentialId, position);
    }

    /**
     * 固定硬止损。marginLossRatio 为保证金回报率亏损比例，例如 0.10 表示 -10% ROI。
     */
    public QuantProtectionOrder ensureMarginHardStop(Long credentialId, QuantPosition position, BigDecimal marginLossRatio, boolean live) {
        if (!validPosition(position)) {
            return null;
        }
        if (live && !isUnifiedProtection(position)) {
            BigDecimal quantity = normalizeQuantity(credentialId, position.getSymbol(), position.getQuantity(), true);
            BigDecimal price = QuantityNormalizer.protectionPrice(hardStopPrice(position, marginLossRatio), rule(credentialId, position.getSymbol()), position.getPositionSide(), "STOP_MARKET");
            // 已冻结的硬止损不能因均价变化而被更弱的替代单覆盖。
            for (var old : scopedStops(credentialId, position)) {
                if ("HARD_STOP".equals(old.getProtectionType()) && "WORKING".equals(old.getStatus()) && old.getStopPrice() != null) {
                    price = "SHORT".equalsIgnoreCase(position.getPositionSide()) ? price.min(old.getStopPrice()) : price.max(old.getStopPrice());
                }
            }
            var covering = confirmedCover(credentialId, position, "HARD_STOP", quantity, price);
            if (covering != null) {
                pruneCoveredStops(credentialId, position);
                return covering;
            }
        }
        return coordinated(credentialId, position, "HARD_STOP", () -> ensureMarginHardStopTarget(credentialId, position, marginLossRatio, live));
    }

    /**
     * 按保证金损失比例计算并确认硬止损目标。
     */
    private QuantProtectionOrder ensureMarginHardStopTarget(Long credentialId, QuantPosition position, BigDecimal marginLossRatio, boolean live) {
        if (!validPosition(position)) {
            return null;
        }
        reconcileTerminalPreviousTarget(credentialId, position, live);
        QuantProtectionOrder existing = findActive(credentialId, position, "HARD_STOP");
        BigDecimal positionQuantity = live && existing != null ? queryVerifiedPositionQuantity(credentialId, position) : position.getQuantity();
        BigDecimal quantity = normalizeQuantity(credentialId, position.getSymbol(), positionQuantity, live);
        BigDecimal stopPrice = normalizeProtectionPrice(credentialId, position, hardStopPrice(position, marginLossRatio), "STOP_MARKET", live);
        boolean working = existing != null && (!live || confirmOnExchange(credentialId, existing, true, positionQuantity));
        // 固定保护价在该持仓生命周期内冻结，保证金波动不能驱动撤单重挂。
        if (working && existing.getStopPrice() != null) {
            stopPrice = existing.getStopPrice();
        }
        if (live && Integer.valueOf(3).equals(position.getProtectionPolicyVersion()) && working
            && (existing.getQuantity() == null || existing.getQuantity().compareTo(quantity) != 0)) {
            // 数量变化通常意味着旧保护已部分退出；必须先证明旧 Algo 终态，再按最新仓位重建，
            // 不能让旧数量与新数量的硬止损同时活动。
            if (!cancelOne(credentialId, existing, true)) {
                throw new IllegalStateException("旧硬止损尚未确认终态，禁止按剩余仓位创建新硬止损");
            }
            existing = null;
            working = false;
            BigDecimal quantityAfterCancel = normalizeQuantity(credentialId, position.getSymbol(),
                queryVerifiedPositionQuantity(credentialId, position), true);
            if (quantityAfterCancel.compareTo(quantity) != 0) {
                throw new IllegalStateException("旧硬止损撤销后交易所持仓再次变化，等待新一轮持仓对账");
            }
        }
        boolean existingTargetVerified = false;
        if (working && targetLease.get() != null) {
            targetLease.get().confirmed(existing, 0);
            cancelSuperseded(credentialId, position.getId(), position.getProtectionCycleKey(), position.getSymbol(), position.getPositionSide(), "HARD_STOP", existing.getId(), live);
            if (live) {
                assertProtectionQuantityMatchesLivePosition(credentialId, position, existing);
            }
            existingTargetVerified = true;
        }
        if (working && sameTarget(existing, "STOP_MARKET", quantity, stopPrice)) {
            if (!existingTargetVerified) {
                cancelSuperseded(credentialId, position.getId(), position.getProtectionCycleKey(), position.getSymbol(), position.getPositionSide(), "HARD_STOP", existing.getId(), live);
                if (live) {
                    assertProtectionQuantityMatchesLivePosition(credentialId, position, existing);
                }
            }
            return existing;
        }
        // 新保护确认后才撤旧，下单或确认失败时保留旧保护。
        logReplacement(position, "HARD_STOP", existing, quantity, stopPrice, working);
        QuantProtectionOrder replacement = placeProtection(credentialId, position, "HARD_STOP", "STOP_MARKET", quantity, stopPrice, live);
        if (live) {
            // 旧单可能在新单受理期间成交；先重新核实实际剩余持仓，数量变化时保留两张保护单等待下一轮收敛。
            assertProtectionQuantityMatchesLivePosition(credentialId, position, replacement);
        }
        if (existing != null && !cancelOne(credentialId, existing, live)) {
            throw new IllegalStateException("新硬止损已生效，旧硬止损撤销失败，等待对账");
        }
        cancelSuperseded(credentialId, position.getId(), position.getProtectionCycleKey(), position.getSymbol(), position.getPositionSide(), "HARD_STOP", replacement.getId(), live);
        if (live) {
            // 撤单期间仍可能发生最后一笔成交；不能把旧数量的替换单当作最新数量已覆盖。
            assertProtectionQuantityMatchesLivePosition(credentialId, position, replacement);
        }
        return replacement;
    }

    /**
     * 仅在替换已有 LIVE 硬止损时读取交易所持仓事实；本地持仓投影可能落后于旧保护单成交。
     */
    private BigDecimal queryVerifiedPositionQuantity(Long credentialId, QuantPosition position) {
        ExchangeGateway.Credential credential = executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId));
        List<ExchangeGateway.PositionSnapshot> snapshots = gateway.queryPositions(credential, position.getSymbol());
        if (snapshots == null) {
            throw new IllegalStateException("硬止损替换缺少完整交易所持仓快照，保留现有保护");
        }
        String expectedSide = Objects.toString(position.getPositionSide(), "").toUpperCase(java.util.Locale.ROOT);
        if (!Set.of("LONG", "SHORT").contains(expectedSide)) {
            throw new IllegalStateException("硬止损替换持仓方向无法核实，保留现有保护");
        }
        ExchangeGateway.PositionSnapshot matched = null;
        for (ExchangeGateway.PositionSnapshot snapshot : snapshots) {
            if (snapshot == null || snapshot.symbol() == null || !position.getSymbol().equalsIgnoreCase(snapshot.symbol())
                || snapshot.side() == null || snapshot.quantity() == null) {
                throw new IllegalStateException("硬止损替换交易所持仓快照包含不完整记录，保留现有保护");
            }
            String actualSide = snapshot.side().toUpperCase(java.util.Locale.ROOT);
            boolean directionMatches = expectedSide.equals(actualSide)
                || "BOTH".equals(actualSide) && (expectedSide.equals("LONG") ? snapshot.quantity().signum() > 0 : snapshot.quantity().signum() < 0);
            if (!directionMatches) {
                continue;
            }
            if (matched != null || snapshot.quantity().signum() == 0
                || expectedSide.equals("LONG") && snapshot.quantity().signum() < 0
                || expectedSide.equals("SHORT") && snapshot.quantity().signum() > 0) {
                throw new IllegalStateException("硬止损替换交易所持仓方向或数量存在冲突，保留现有保护");
            }
            matched = snapshot;
        }
        if (matched == null) {
            throw new IllegalStateException("交易所已确认当前方向无持仓，停止创建替换硬止损并等待持仓对账");
        }
        return matched.quantity().abs();
    }

    private void assertProtectionQuantityMatchesLivePosition(Long credentialId, QuantPosition position, QuantProtectionOrder protection) {
        BigDecimal actualQuantity = normalizeQuantity(credentialId, position.getSymbol(), queryVerifiedPositionQuantity(credentialId, position), true);
        if (protection.getQuantity() == null || protection.getQuantity().compareTo(actualQuantity) != 0) {
            throw new IllegalStateException("硬止损数量与交易所最新剩余持仓不一致，保留现有保护并等待下一轮对账"
                + " symbol=" + position.getSymbol()
                + " positionSide=" + position.getPositionSide()
                + " positionId=" + position.getId()
                + " protectionId=" + protection.getId()
                + " clientAlgoId=" + protection.getClientOrderId()
                + " protectionStatus=" + protection.getStatus()
                + " protectionQuantity=" + protection.getQuantity()
                + " exchangePositionQuantity=" + actualQuantity);
        }
    }

    /**
     * 创建或替换固定硬止损条件单。
     */
    public QuantProtectionOrder placeMarginHardStop(Long credentialId, QuantPosition position, BigDecimal marginLossRatio, boolean live) {
        if (!validPosition(position)) {
            return null;
        }
        return placeProtection(credentialId, position, "HARD_STOP", "STOP_MARKET", normalizeQuantity(credentialId, position.getSymbol(), position.getQuantity(), live),
            normalizeProtectionPrice(credentialId, position, hardStopPrice(position, marginLossRatio), "STOP_MARKET", live), live);
    }

    private static boolean isUnifiedProtection(QuantPosition position) {
        return position.getProtectionPolicyVersion() != null && position.getProtectionPolicyVersion() >= 2;
    }

    private static String protectionWorkingType(QuantPosition position) {
        return Integer.valueOf(3).equals(position.getProtectionPolicyVersion()) ? "MARK_PRICE" : "CONTRACT_PRICE";
    }

    /**
     * 将保证金损失率换算为符合方向的止损触发价格。
     */
    private BigDecimal hardStopPrice(QuantPosition position, BigDecimal marginLossRatio) {
        if (marginLossRatio == null || marginLossRatio.signum() <= 0 || marginLossRatio.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException("硬止损回报率必须 > 0 且 < 1");
        }
        if (isUnifiedProtection(position) && position.getProtectionStopLossPrice() != null
            && position.getProtectionStopLossPrice().signum() > 0) {
            return position.getProtectionStopLossPrice();
        }
        BigDecimal price = Integer.valueOf(3).equals(position.getProtectionPolicyVersion())
            ? org.dromara.quant.util.LeveragedPriceReturn.priceForMarkReturn(position.getEntryPrice(), position.getPositionSide(), marginLossRatio.negate(),
                position.getLeverage() == null ? 1 : position.getLeverage())
            : org.dromara.quant.util.LeveragedPriceReturn.priceForReturn(position.getEntryPrice(), position.getPositionSide(), marginLossRatio.negate(),
                position.getLeverage() == null ? 1 : position.getLeverage());
        if (price.signum() <= 0) {
            throw new IllegalArgumentException("计算出的硬止损价格无效");
        }
        return price;
    }

    /**
     * 同步策略保护单：STEP_TP 由已达到的最高阶梯独立驱动，不依赖首次止盈成交状态。
     * 只有目标发生变化才撤旧挂新，高频实时价不会持续打 REST。
     */
    public void syncStrategyProtections(Long credentialId, QuantPosition position, BigDecimal initialPositionQuantity, List<ProtectionSignal> desiredSignals, boolean live) {
        syncStrategyProtections(credentialId, position, initialPositionQuantity, desiredSignals, null, live);
    }

    /**
     * 根据策略目标同步保护单；新单未确认前保留旧保护单。
     */
    public void syncStrategyProtections(Long credentialId, QuantPosition position, BigDecimal initialPositionQuantity, List<ProtectionSignal> desiredSignals,
                                        BigDecimal firstRemaining, boolean live) {
        syncStrategyProtections(credentialId, position, initialPositionQuantity, desiredSignals, firstRemaining, null, live);
    }

    /** V2 首平创建前核对新鲜交易所累计成交，并扣除本地已确认成交，防止旧工作快照重建已完成目标。 */
    public void syncStrategyProtections(Long credentialId, QuantPosition position, BigDecimal initialPositionQuantity, List<ProtectionSignal> desiredSignals,
                                        BigDecimal firstRemaining, BigDecimal firstLocalExecuted, boolean live) {
        if (!validPosition(position)) {
            return;
        }
        List<ProtectionSignal> desired = desiredSignals == null ? List.of() : desiredSignals;
        if (targets != null && confirmedStep(credentialId, position) > 0
            && desired.stream().noneMatch(signal -> signal != null && "STEP_TP".equals(signal.type()))) {
            throw new IllegalStateException("已确认阶梯保护不能被移除，先核实阶梯状态事实");
        }
        Set<String> desiredTypes = new HashSet<>();
        RuntimeException syncFailure = null;
        for (ProtectionSignal signal : desired) {
            if (signal == null || signal.type() == null || !STRATEGY_PROTECTION_TYPES.contains(signal.type())) {
                continue;
            }
            if (isUnifiedProtection(position) && !Set.of("FIRST_TP", "STEP_TP").contains(signal.type())) {
                continue;
            }
            desiredTypes.add(signal.type());
            try {
                if (live && Set.of("LOCAL_STOP", "SYMBOL_STOP").contains(signal.type()) && "STOP_MARKET".equalsIgnoreCase(signal.orderType())) {
                    BigDecimal base = signal.quantityBase() == ProtectionSignal.QuantityBase.INITIAL && initialPositionQuantity != null ? initialPositionQuantity : position.getQuantity();
                    BigDecimal quantity = normalizeQuantity(credentialId, position.getSymbol(), base.multiply(signal.quantityRate() == null ? BigDecimal.ONE : signal.quantityRate()).min(position.getQuantity()), true);
                    BigDecimal price = QuantityNormalizer.protectionPrice(signal.triggerPrice(), rule(credentialId, position.getSymbol()), position.getPositionSide(), signal.orderType());
                    if (confirmedCover(credentialId, position, signal.type(), quantity, price) != null) {
                        continue;
                    }
                }
                coordinated(credentialId, position, signal.type(), () -> {
                    syncStrategyProtectionTarget(credentialId, position, initialPositionQuantity, signal, firstRemaining, firstLocalExecuted, live);
                    return null;
                });
            } catch (RuntimeException ex) {
                if (syncFailure == null) {
                    syncFailure = ex;
                } else if (syncFailure != ex) {
                    syncFailure.addSuppressed(ex);
                }
            }
        }
        if (syncFailure != null) {
            // 每个目标独立尝试，避免 LOCAL_STOP/首止盈故障跳过 STEP_TP；任何目标未确认时保留所有旧保护。
            throw syncFailure;
        }
        List<QuantProtectionOrder> stale =
            mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>().eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionId,
                position.getId()).eq(position.getProtectionCycleKey() != null, QuantProtectionOrder::getPositionCycleKey, position.getProtectionCycleKey()).in(QuantProtectionOrder::getProtectionType, STRATEGY_PROTECTION_TYPES).in(QuantProtectionOrder::getStatus, ACTIVE_STATUSES));
        for (QuantProtectionOrder order : stale) {
            if (!desiredTypes.contains(order.getProtectionType())) {
                // 某张策略止损可能已经代替硬止损；目标暂时缺失不等于可以撤掉唯一的整仓保护。
                if (live && STOP_PROTECTION_TYPES.contains(order.getProtectionType())
                    && confirmedCover(credentialId, position, order.getProtectionType(),
                        normalizeQuantity(credentialId, position.getSymbol(), position.getQuantity(), true), order.getStopPrice()) == null) {
                    throw new IllegalStateException("缺少已确认的替代保护，保留已有止损: " + order.getProtectionType());
                }
                if (!cancelOne(credentialId, order, live)) {
                    throw new IllegalStateException("过期策略保护单撤销失败: " + order.getProtectionType());
                }
            }
        }
        if (live) {
            pruneCoveredStops(credentialId, position);
        }
    }

    /** 只比较同一持仓周期的止损；不跨周期复用，也不把分批止盈当成整仓保护。 */
    private List<QuantProtectionOrder> scopedStops(Long credentialId, QuantPosition position) {
        if (position.getProtectionCycleKey() == null || position.getProtectionCycleKey().isBlank()) {
            return List.of();
        }
        return mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionId, position.getId())
            .eq(QuantProtectionOrder::getPositionCycleKey, position.getProtectionCycleKey()).in(QuantProtectionOrder::getProtectionType, STOP_PROTECTION_TYPES)
            .in(QuantProtectionOrder::getStatus, ACTIVE_STATUSES)).stream()
            .filter(order -> credentialId.equals(order.getCredentialId()) && position.getId().equals(order.getPositionId())
                && position.getProtectionCycleKey().equals(order.getPositionCycleKey()) && position.getSymbol().equals(order.getSymbol())
                && position.getPositionSide().equalsIgnoreCase(order.getPositionSide()) && STOP_PROTECTION_TYPES.contains(order.getProtectionType())
                && ACTIVE_STATUSES.contains(order.getStatus())).toList();
    }

    /**
     * 数量必须一致，做多触发价只能更高、做空只能更低。相同价位按阶梯、硬止损、策略止损的顺序保留，
     * 避免两张单互相认作冗余。覆盖单在自己的目标租约下精确查询，不能把它写入另一保护类型的目标记录。
     */
    private QuantProtectionOrder confirmedCover(Long credentialId, QuantPosition position, String type, BigDecimal quantity, BigDecimal price) {
        if (quantity == null || quantity.signum() <= 0 || price == null || price.signum() <= 0) {
            return null;
        }
        for (var candidate : scopedStops(credentialId, position)) {
            if (type.equals(candidate.getProtectionType()) || !"WORKING".equals(candidate.getStatus())
                || !"STOP_MARKET".equalsIgnoreCase(candidate.getOrderType()) || candidate.getQuantity() == null
                || candidate.getQuantity().compareTo(quantity) != 0 || candidate.getStopPrice() == null
                || candidate.getExecutedQuantity() != null && candidate.getExecutedQuantity().signum() > 0) {
                continue;
            }
            int tightening = candidate.getStopPrice().compareTo(price) * ("SHORT".equalsIgnoreCase(position.getPositionSide()) ? -1 : 1);
            if (tightening < 0 || tightening == 0 && STOP_PROTECTION_TYPES.indexOf(candidate.getProtectionType()) <= STOP_PROTECTION_TYPES.indexOf(type)) {
                continue;
            }
            if (coordinated(credentialId, position, candidate.getProtectionType(), () -> confirmOnExchange(credentialId, candidate, false))) {
                return candidate;
            }
        }
        return null;
    }

    /** 先精确确认足额覆盖保护，再清理较弱止损；本方法不撤销阶梯单。 */
    private void pruneCoveredStops(Long credentialId, QuantPosition position) {
        BigDecimal quantity = normalizeQuantity(credentialId, position.getSymbol(), position.getQuantity(), true);
        for (var old : scopedStops(credentialId, position)) {
            if ("STEP_TP".equals(old.getProtectionType()) || isUnifiedProtection(position) && "HARD_STOP".equals(old.getProtectionType()) || !"STOP_MARKET".equalsIgnoreCase(old.getOrderType()) || old.getStopPrice() == null) {
                continue;
            }
            var covering = confirmedCover(credentialId, position, old.getProtectionType(), quantity, old.getStopPrice());
            if (covering != null) {
                if (!coordinated(credentialId, position, old.getProtectionType(), () -> cancelOne(credentialId, old, true))) {
                    throw new IllegalStateException("覆盖保护已生效，旧止损撤销仍待确认");
                }
                log.info("已确认保护覆盖旧止损: positionId={} cycle={} oldType={} oldOrderId={} coveringType={} coveringOrderId={}",
                    position.getId(), position.getProtectionCycleKey(), old.getProtectionType(), old.getExchangeOrderId(), covering.getProtectionType(), covering.getExchangeOrderId());
            }
        }
    }

    /**
     * 协调保护目标的持久意图、下单确认和旧单清理顺序。
     */
    private void syncStrategyProtectionTarget(Long credentialId, QuantPosition position, BigDecimal initialPositionQuantity, ProtectionSignal signal, BigDecimal firstRemaining,
                                              BigDecimal firstLocalExecuted, boolean live) {
        BigDecimal baseQty = signal.quantityBase() == ProtectionSignal.QuantityBase.INITIAL && initialPositionQuantity != null ? initialPositionQuantity : position.getQuantity();
        BigDecimal targetQty = baseQty.multiply(signal.quantityRate() == null ? BigDecimal.ONE : signal.quantityRate());
        boolean firstWasWorking = false;
        FirstProfitFacts firstFacts = null;
        if ("FIRST_TP".equals(signal.type())) {
            if (firstRemaining != null && firstRemaining.signum() <= 0) {
                return;
            }
            if (live && isUnifiedProtection(position)) {
                if (firstLocalExecuted == null || firstLocalExecuted.signum() < 0) {
                    throw new IllegalStateException("首平缺少可信本地累计成交量，禁止创建新目标");
                }
                firstFacts = firstProfitFacts(credentialId, position);
                firstWasWorking = firstFacts.working();
                targetQty = normalizeQuantity(credentialId, position.getSymbol(), targetQty, true)
                    .subtract(firstFacts.executed()).subtract(firstLocalExecuted).max(BigDecimal.ZERO);
                if (firstRemaining != null) {
                    targetQty = targetQty.min(firstRemaining);
                }
            } else if (firstRemaining != null) {
                targetQty = firstRemaining;
            }
        }
        targetQty = targetQty.min(position.getQuantity());
        if (targetQty.signum() <= 0) {
            return;
        }
        targetQty = normalizeQuantity(credentialId, position.getSymbol(), targetQty, live);
        BigDecimal triggerPrice = normalizeProtectionPrice(credentialId, position, signal.triggerPrice(), signal.orderType(), live);
        if (targetQty.signum() <= 0 || triggerPrice == null || triggerPrice.signum() <= 0) {
            return;
        }

        QuantProtectionOrder existing = findActive(credentialId, position, signal.type());
        if (existing == null && firstWasWorking) {
            // 查询时仍活动的首平突然离开活动集合，可能刚成交；下一轮重核终态，绝不能创建第二份意图。
            throw new ProtectionExecutionPendingException();
        }
        ExchangeGateway.ProtectionOrderSnapshot verifiedFirstProfit = existing == null || firstFacts == null
            ? null : firstFacts.workingOrders().get(existing.getId());
        boolean working = existing != null && (!live || (verifiedFirstProfit == null
            ? confirmOnExchange(credentialId, existing, true, position.getQuantity())
            : confirmVerifiedActiveProtection(credentialId, existing, verifiedFirstProfit)));
        if (working && existing.getStopPrice() != null && (signal.orderType() == null || signal.orderType().equalsIgnoreCase(existing.getOrderType()))) {
            if (!"STEP_TP".equals(signal.type())) {
                triggerPrice = existing.getStopPrice();
            } else {
                // 阶梯只能收紧，数量调整也必须保留已经锁定的更优价格。
                triggerPrice = "SHORT".equalsIgnoreCase(position.getPositionSide()) ? triggerPrice.min(existing.getStopPrice()) : triggerPrice.max(existing.getStopPrice());
            }
        }
        if (working && targetLease.get() != null) {
            targetLease.get().confirmed(existing, existing.getStepIndex() == null ? 0 : existing.getStepIndex());
            cancelSuperseded(credentialId, position.getId(), position.getProtectionCycleKey(), position.getSymbol(), position.getPositionSide(), signal.type(), existing.getId(), live);
        }
        if (working && sameTarget(existing, signal.orderType(), targetQty, triggerPrice)) {
            if (targetLease.get() != null) {
                targetLease.get().confirmed(existing, signal.stepIndex());
            }
            cancelSuperseded(credentialId, position.getId(), position.getProtectionCycleKey(), position.getSymbol(), position.getPositionSide(), signal.type(), existing.getId(), live);
            return;
        }
        logReplacement(position, signal.type(), existing, targetQty, triggerPrice, working);
        if (("FIRST_TP".equals(signal.type()) || "STEP_TP".equals(signal.type())) && existing != null) {
            // 部分止盈和按当前仓位计量的阶梯止盈均先停旧单；避免替换期间两张减仓单同时有效。
            if (!cancelOne(credentialId, existing, live)) {
                throw new IllegalStateException("止盈旧单撤销结果未知，等待恢复: " + signal.type());
            }
            if (existing.getExecutedQuantity() != null && existing.getExecutedQuantity().signum() > 0) {
                throw new ProtectionExecutionPendingException();
            }
            existing = null;
        }
        QuantProtectionOrder replacement = placeProtection(credentialId, position, signal.type(), signal.orderType(), targetQty, triggerPrice, live, signal.stepIndex());
        if (existing != null && !cancelOne(credentialId, existing, live)) {
            throw new IllegalStateException("新保护已生效，旧保护撤销失败: " + signal.type());
        }
        cancelSuperseded(credentialId, position.getId(), position.getProtectionCycleKey(), position.getSymbol(), position.getPositionSide(), signal.type(), replacement.getId(), live);
    }

    /**
     * 创建保护单本地记录，并在 LIVE 下经确认流程派发交易所请求。
     */
    private QuantProtectionOrder placeProtection(Long credentialId, QuantPosition position, String protectionType, String orderType, BigDecimal quantity, BigDecimal stopPrice,
                                                 boolean live) {
        return placeProtection(credentialId, position, protectionType, orderType, quantity, stopPrice, live, 0);
    }

    private QuantProtectionOrder placeProtection(Long credentialId, QuantPosition position, String protectionType, String orderType, BigDecimal quantity, BigDecimal stopPrice,
                                                 boolean live, int stepIndex) {
        ExchangeGateway.Credential credential = executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId));
        validateProtectionMode(credential, live);
        String exchangePositionSide = resolveExchangePositionSide(credential, position.getPositionSide());
        String prefix = switch (protectionType) {
            case "HARD_STOP" -> "QHARD_";
            case "SYMBOL_STOP" -> "QSYM_";
            case "FIRST_TP" -> "QFTP_";
            case "STEP_TP" -> "QSTEP_";
            default -> "QSTOP_";
        };
        // 标识先写入持久化意图，超时后沿用该标识精确查询，禁止换标识盲目重试。
        String normalizedOrderType = orderType == null ? "STOP_MARKET" : orderType;
        QuantProtectionOrder entity = null;
        if (position.getProtectionCycleKey() != null && !position.getProtectionCycleKey().isBlank()) {
            entity = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getCredentialId, credentialId)
                .eq(QuantProtectionOrder::getPositionId, position.getId())
                .eq(QuantProtectionOrder::getPositionCycleKey, position.getProtectionCycleKey())
                .eq(QuantProtectionOrder::getSymbol, position.getSymbol())
                .eq(QuantProtectionOrder::getPositionSide, position.getPositionSide())
                .eq(QuantProtectionOrder::getProtectionType, protectionType)
                .eq(QuantProtectionOrder::getOrderType, normalizedOrderType)
                .eq(QuantProtectionOrder::getQuantity, quantity)
                .eq(QuantProtectionOrder::getStopPrice, stopPrice)
                .eq(QuantProtectionOrder::getStepIndex, stepIndex)
                .eq(QuantProtectionOrder::getStatus, "NOT_SENT")
                .isNull(QuantProtectionOrder::getExchangeOrderId)
                .eq(QuantProtectionOrder::getExecutedQuantity, BigDecimal.ZERO)
                .orderByDesc(QuantProtectionOrder::getId)).stream().findFirst().orElse(null);
        }
        if (entity == null) {
            entity = new QuantProtectionOrder();
            entity.setCredentialId(credentialId);
            entity.setCreatedAtEpochMillis(System.currentTimeMillis());
            entity.setPositionId(position.getId());
            entity.setPositionCycleKey(position.getProtectionCycleKey());
            entity.setExecutedQuantity(BigDecimal.ZERO);
            entity.setSymbol(position.getSymbol());
            entity.setPositionSide(position.getPositionSide());
            entity.setClientOrderId(prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 28));
            entity.setProtectionType(protectionType);
            entity.setOrderType(normalizedOrderType);
            entity.setWorkingType(protectionWorkingType(position));
            entity.setQuantity(quantity);
            entity.setStopPrice(stopPrice);
            entity.setStepIndex(stepIndex);
        }
        String clientAlgoId = entity.getClientOrderId();
        // Reuse is limited to a durable intent proven not to have reached Binance.
        // Keep its original clientAlgoId so retries cannot create a second identity.
        entity.setStatus("PAPER".equalsIgnoreCase(credential.runMode()) ? "PENDING" : "PREPARED");
        if (protectionJournal != null) {
            protectionJournal.captureOwner(entity);
        }
        if (targetLease.get() == null) {
            int affected = entity.getId() == null ? mapper.insert(entity) : mapper.update(entity, new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getId, entity.getId())
                .eq(QuantProtectionOrder::getStatus, "NOT_SENT")
                .isNull(QuantProtectionOrder::getExchangeOrderId));
            if (affected != 1 || entity.getId() == null) {
                throw new IllegalStateException("保护单意图未可靠持久化，拒绝发送交易所请求");
            }
        } else {
            QuantProtectionOrder previous = findActive(credentialId, position, protectionType);
            targetLease.get().prepare(entity, stepIndex, previous, row -> {
                int affected = row.getId() == null ? mapper.insert(row) : mapper.update(row, new LambdaQueryWrapper<QuantProtectionOrder>()
                    .eq(QuantProtectionOrder::getId, row.getId())
                    .eq(QuantProtectionOrder::getStatus, "NOT_SENT")
                    .isNull(QuantProtectionOrder::getExchangeOrderId));
                if (affected != 1 || row.getId() == null) {
                    throw new IllegalStateException("保护意图持久化失败，待复用记录已被并发更新");
                }
            });
        }
        log.info("止盈止损提交: accountId={}, positionId={}, symbol={}, direction={}, protectionType={}, orderType={}, quantity={}, triggerPrice={}, clientAlgoId={}, runMode={}",
            credentialId, position.getId(), position.getSymbol(), position.getPositionSide(), protectionType, entity.getOrderType(), quantity, stopPrice, clientAlgoId,
            credential.runMode());
        try {
            checkTargetLeaseBeforeDispatch();
            ExchangeGateway.ProtectionOrderResult result = submitProtected(credentialId, entity, new ExchangeGateway.ProtectionOrderRequest(credential, position.getSymbol(),
                "SHORT".equalsIgnoreCase(position.getPositionSide()) ? "BUY" : "SELL", exchangePositionSide, entity.getOrderType(), quantity, stopPrice, clientAlgoId, live,
                entity.getWorkingType() == null ? "CONTRACT_PRICE" : entity.getWorkingType()));
            entity.setExchangeOrderId(result.orderId());
            if (!live) {
                entity.setStatus("PAPER_ACCEPTED");
                QuantProtectionOrder paperAccepted = new QuantProtectionOrder();
                paperAccepted.setStatus("PAPER_ACCEPTED");
                if (mapper.update(paperAccepted, new LambdaQueryWrapper<QuantProtectionOrder>()
                    .eq(QuantProtectionOrder::getId, entity.getId())
                    .eq(QuantProtectionOrder::getStatus, "PENDING")
                    .isNull(QuantProtectionOrder::getExchangeOrderId)) != 1) {
                    throw new IllegalStateException("模拟保护单确认状态已被并发更新");
                }
                log.info("止盈止损模拟设置完成: symbol={}, protectionType={}, clientAlgoId={}, quantity={}, triggerPrice={}", entity.getSymbol(), protectionType, clientAlgoId, quantity,
                    stopPrice);
            } else if (!confirmOnExchange(credentialId, entity)) {
                throw new IllegalStateException("Binance 保护单尚未确认生效");
            }
        } catch (RuntimeException ex) {
            if (ex instanceof ProtectionIntentChangedException) {
                throw ex;
            }
            entity.setStatus(protectionFailureStatus(ex));
            String failureSummary = ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException
                || ex instanceof org.dromara.quant.execution.LiveOrderDispatcher.DispatchBlockedException ? ex.getMessage() : ex.getClass().getSimpleName();
            String outcome = "NOT_SENT".equals(entity.getStatus()) ? "止盈止损未发送"
                : ex instanceof ProtectionConfirmationPendingException ? "止盈止损提交回执已收到，等待交易所精确确认"
                : "止盈止损提交或确认失败，结果待对账";
            log.warn("{}: accountId={}, positionId={}, symbol={}, protectionType={}, clientAlgoId={}, exchangeOrderId={}, quantity={}, triggerPrice={}, " +
                "runMode={}, errorType={}, failure={}", outcome, credentialId, position.getId(), position.getSymbol(), protectionType, clientAlgoId, entity.getExchangeOrderId(), quantity, stopPrice,
                credential.runMode(), ex.getClass().getSimpleName(), failureSummary);
            QuantProtectionOrder failureUpdate = new QuantProtectionOrder();
            failureUpdate.setStatus(entity.getStatus());
            failureUpdate.setExchangeOrderId(entity.getExchangeOrderId());
            int failureAffected = mapper.update(failureUpdate, new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getId, entity.getId())
                .in(QuantProtectionOrder::getStatus, "PREPARED", "PENDING", "DISPATCHING", "UNKNOWN"));
            if (failureAffected == 1 && ("NOT_SENT".equals(entity.getStatus()) || "REJECTED".equals(entity.getStatus())) && targetLease.get() != null) {
                targetLease.get().terminal(entity);
            }
            if (confirmUncertainSubmission(credentialId, entity, ex)) {
                if (targetLease.get() != null) {
                    targetLease.get().confirmed(entity, stepIndex);
                }
                return entity;
            }
            throw ex;
        }
        if (targetLease.get() != null) {
            targetLease.get().confirmed(entity, stepIndex);
        }
        return entity;
    }

    /**
     * LIVE and TESTNET protections use the same durable account-symbol
     * dispatch guard as ordinary orders. Acknowledge only after the accepted Binance
     * algo order ID is persisted; unknown outcomes keep the guard occupied.
     */
    private ExchangeGateway.ProtectionOrderResult submitProtected(Long credentialId, QuantProtectionOrder local, ExchangeGateway.ProtectionOrderRequest request) {
        String runMode = validateProtectionMode(request.credential(), request.live());
        boolean exchangeBacked = !"PAPER".equals(runMode);
        if (!exchangeBacked) {
            return gateway.placeProtectionOrder(request);
        }
        var dispatcher = requireLiveDispatcher();
        LiveOrderDispatcher.Ticket ticket;
        try {
            ticket = dispatcher.begin(credentialId, local.getSymbol(), "PROT_CREATE:" + local.getId() + ":" + UUID.randomUUID(), "PROTECT_CREATE", local.getClientOrderId(), null
                , null);
        } catch (LiveOrderDispatcher.DispatchBlockedException | org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            // begin() 只持久化本地派发票据，返回前不会发送交易所请求；失败意味着请求确定未发送。
            throw new ProtectionOrderNotSentException("保护单派发票据未能持久化，保护单未发送", ex);
        }
        boolean attempted = false;
        boolean finished = false;
        try {
            String preparedStatus = local.getStatus();
            QuantProtectionOrder dispatching = new QuantProtectionOrder();
            dispatching.setStatus("DISPATCHING");
            if (mapper.update(dispatching, new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getId, local.getId())
                .eq(QuantProtectionOrder::getStatus, preparedStatus)
                .isNull(QuantProtectionOrder::getExchangeOrderId)) != 1) {
                throw new ProtectionIntentChangedException();
            }
            local.setStatus("DISPATCHING");
            // The durable dispatch guard and target lease are separate safety fences.
            // Recheck target ownership after reserving the account-symbol slot and before REST.
            checkTargetLease();
            attempted = true;
            var result = gateway.placeProtectionOrder(request);
            if (result == null || result.orderId() == null || result.orderId() <= 0 || !local.getClientOrderId().equals(result.clientOrderId())) {
                throw new IllegalStateException("Binance 保护单回执缺少准确订单 ID 或客户端标识");
            }
            QuantProtectionOrder acknowledged = new QuantProtectionOrder();
            acknowledged.setExchangeOrderId(result.orderId());
            if (mapper.update(acknowledged, new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getId, local.getId())
                .eq(QuantProtectionOrder::getStatus, "DISPATCHING")
                .isNull(QuantProtectionOrder::getExchangeOrderId)) != 1) {
                throw new IllegalStateException("Binance 已接受保护单，但本地意图已被并发恢复或更新");
            }
            local.setExchangeOrderId(result.orderId());
            dispatcher.acknowledged(ticket, result.orderId());
            finished = true;
            return result;
        } catch (RuntimeException ex) {
            if (!finished) {
                try {
                    if (!attempted || ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException || ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException) {
                        dispatcher.notSent(ticket);
                    } else {
                        dispatcher.unknown(ticket);
                    }
                } catch (RuntimeException dispatchError) {
                    ex.addSuppressed(dispatchError);
                }
            }
            if (!attempted && !(ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException)
                && !(ex instanceof ProtectionIntentChangedException)) {
                throw new ProtectionOrderNotSentException("保护目标租约失效，保护单未发送", ex);
            }
            throw ex;
        }
    }

    private void checkTargetLeaseBeforeDispatch() {
        try {
            checkTargetLease();
        } catch (RuntimeException ex) {
            throw new ProtectionOrderNotSentException("保护目标租约失效，保护单未发送", ex);
        }
    }

    private static String normalizeProtectionRunMode(ExchangeGateway.Credential credential) {
        if (credential == null || credential.runMode() == null) {
            throw new IllegalStateException("保护单缺少明确的交易运行模式");
        }
        String runMode = credential.runMode().trim().toUpperCase(java.util.Locale.ROOT);
        if (!Set.of("PAPER", "TESTNET", "LIVE").contains(runMode)) {
            throw new IllegalStateException("保护单交易运行模式无效");
        }
        return runMode;
    }

    private static String validateProtectionMode(ExchangeGateway.Credential credential, boolean exchangeBacked) {
        String runMode = normalizeProtectionRunMode(credential);
        if (exchangeBacked != !"PAPER".equals(runMode)) {
            throw new IllegalStateException("保护单运行模式与交易凭证不一致");
        }
        return runMode;
    }

    /**
     * A cancel remains UNKNOWN unless an exact exchange query proves a terminal
     * outcome and that fact has been persisted in the local protection ledger.
     */
    private boolean cancelProtected(Long credentialId, QuantProtectionOrder local, boolean live, Set<String> allowedTerminalStatuses, boolean requireUnfilled) {
        var credential = executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId));
        String runMode = validateProtectionMode(credential, live);
        // This local intent is known never to have reached the exchange. Treat it
        // as already quiesced; querying or canceling by client ID could create a
        // false UNKNOWN dispatch guard for an algo order that never existed.
        if ("NOT_SENT".equals(local.getStatus())) {
            markTerminalTargetReference(credentialId, local);
            return true;
        }
        if (Set.of("PREPARED", "REJECTED").contains(Objects.toString(local.getStatus(), "")) && local.getExchangeOrderId() == null) {
            try {
                if (!confirmOnExchange(credentialId, local, false)) {
                    return "NOT_SENT".equals(local.getStatus());
                }
            } catch (RuntimeException ex) {
                log.warn("保护单尚未进入可安全撤销状态，等待精确创建结果: accountId={}, symbol={}, clientAlgoId={}, runMode={}, errorType={}", credentialId,
                    local.getSymbol(), local.getClientOrderId(), credential.runMode(), ex.getClass().getSimpleName());
                return false;
            }
        }
        boolean exchangeBacked = !"PAPER".equals(runMode);
        if (!exchangeBacked) {
            gateway.cancelProtectionOrder(new ExchangeGateway.CancelProtectionOrderRequest(credential, local.getExchangeOrderId(), local.getClientOrderId(), false));
            QuantProtectionOrder canceled = new QuantProtectionOrder();
            canceled.setStatus("CANCELED");
            if (updateMutableProtection(local, canceled) != 1) {
                return false;
            }
            local.setStatus("CANCELED");
            markTerminalTargetReference(credentialId, local);
            return true;
        }
        var dispatcher = requireLiveDispatcher();
        // Never resend a cancel when this precise algo order has an unresolved
        // dispatch ticket. First query and reconcile the exchange terminal fact.
        String unresolved = dispatcher.activeProtectionTicket(credentialId, local.getSymbol(), local.getClientOrderId(), "PROTECT_CANCEL");
        if (unresolved != null) {
            // 已有撤单票据不能只查询终态：若交易所仍明确返回原 Algo 为活动且未成交，
            // 必须沿用原票据和 clientAlgoId 重试撤单，不能新建撤单票据或保护单。
            for (LiveOrderDispatcher.ActiveDispatch active : dispatcher.activeProtectionCancels(credentialId, local.getSymbol())) {
                if (Objects.equals(unresolved, active.dispatchKey()) && Objects.equals(local.getClientOrderId(), active.clientOrderId())) {
                    boolean recovered = recoverProtectionCancel(active);
                    if (!recovered) {
                        return false;
                    }
                    QuantProtectionOrder reconciled = mapper.selectOne(new LambdaQueryWrapper<QuantProtectionOrder>()
                        .eq(QuantProtectionOrder::getCredentialId, credentialId)
                        .eq(QuantProtectionOrder::getSymbol, local.getSymbol())
                        .eq(QuantProtectionOrder::getClientOrderId, local.getClientOrderId())
                        .last("LIMIT 1"));
                    return reconciled != null
                        && !Set.of("FINISHED", "PARTIALLY_FILLED").contains(reconciled.getStatus());
                }
            }
            try {
                Long terminalAlgoId = persistVerifiedCancelledProtection(credentialId, local, credential, allowedTerminalStatuses, requireUnfilled);
                if (terminalAlgoId == null) {
                    log.warn("未知保护撤单尚无可释放派发票据的精确终态事实: accountId={}, symbol={}, clientAlgoId={}, runMode={}", credentialId, local.getSymbol(),
                        local.getClientOrderId(), credential.runMode());
                    return false;
                }
                return dispatcher.recoveredFromExchange(credentialId, local.getSymbol(), unresolved, local.getClientOrderId(), terminalAlgoId);
            } catch (RuntimeException ex) {
                log.warn("既有保护撤单仍未知，继续保留调度占用: accountId={}, symbol={}, clientAlgoId={}, runMode={}, errorType={}", credentialId, local.getSymbol(),
                    local.getClientOrderId(), credential.runMode(), ex.getClass().getSimpleName());
                return false;
            }
        }
        if ("FINISHED".equalsIgnoreCase(local.getStatus())) {
            log.warn("保护 Algo 已进入触发终态，不能再次按撤单处理，等待成交事实与持仓对账 accountId={} symbol={} clientAlgoId={}",
                credentialId, local.getSymbol(), local.getClientOrderId());
            return false;
        }
        final LiveOrderDispatcher.Ticket ticket;
        try {
            ticket = dispatcher.begin(credentialId, local.getSymbol(), "PROT_CANCEL:" + local.getId() + ":" + UUID.randomUUID(), "PROTECT_CANCEL", local.getClientOrderId(), null,
                null);
        } catch (LiveOrderDispatcher.DispatchBlockedException blocked) {
            // Recover the ticket that owns this account-symbol slot, not the new cancel request.
            // The exchange request for the new cancel has not been sent.
            int recovered = recoverUnresolvedProtectionCancels(credentialId, local.getSymbol());
            log.warn("保护撤单被账户交易对派发门禁阻止，未发送 Binance 请求: accountId={}, symbol={}, clientAlgoId={}, runMode={}", credentialId, local.getSymbol(),
                local.getClientOrderId(), credential.runMode());
            if (recovered > 0) {
                log.info("门禁阻塞期间已核实并恢复旧保护撤单；当前保护操作等待下次运行周期 accountId={} symbol={} recoveredCount={}", credentialId, local.getSymbol(), recovered);
            }
            return false;
        }
        boolean finished = false;
        try {
            try {
                gateway.cancelProtectionOrder(new ExchangeGateway.CancelProtectionOrderRequest(credential, local.getExchangeOrderId(), local.getClientOrderId(), true));
            } catch (RuntimeException ex) {
                // A cancel can race with a fill: the exact Binance snapshot decides,
                // not the transport exception or absence from an open-order list.
            }
            Long terminalAlgoId = persistVerifiedCancelledProtection(credentialId, local, credential, allowedTerminalStatuses, requireUnfilled);
            if (terminalAlgoId == null) {
                // 撤单与触发可能并发发生。若撤单终态核验发现 Algo 已 FINISHED，
                // 立即核验同一快照对应的子订单和成交账本，不必等待下一轮 UNKNOWN 恢复。
                ExchangeGateway.ProtectionOrderSnapshot triggered = gateway.queryProtectionOrder(credential,
                    local.getExchangeOrderId(), local.getClientOrderId(), local.getSymbol(), local.getCreatedAtEpochMillis());
                if (triggered != null && ("FINISHED".equalsIgnoreCase(triggered.status()) || triggered.actualOrderId() != null)) {
                    terminalAlgoId = persistVerifiedTriggeredProtection(credentialId, local, credential, triggered);
                    if (terminalAlgoId != null) {
                        // 触发成交虽已核实并可释放票据，但不能让上层沿用撤单前的持仓快照继续推进。
                        // 所有调用方都必须等待下一轮持仓对账后再决定是否重建保护。
                        dispatcher.acknowledged(ticket, terminalAlgoId);
                        finished = true;
                        return false;
                    }
                }
            }
            if (terminalAlgoId == null) {
                return false;
            }
            dispatcher.acknowledged(ticket, terminalAlgoId);
            finished = true;
            return true;
        } catch (ProtectionExecutionPendingException pending) {
            throw pending;
        } catch (RuntimeException ex) {
            log.warn("保护撤单终态仍无法确认: accountId={}, symbol={}, clientAlgoId={}, runMode={}, errorType={}", credentialId, local.getSymbol(), local.getClientOrderId(),
                credential.runMode(), ex.getClass().getSimpleName());
            return false;
        } finally {
            if (!finished) {
                try {
                    dispatcher.unknown(ticket);
                } catch (RuntimeException ex) {
                    log.error("保护撤单调度结果未知，账户交易对必须保持阻断: accountId={}, symbol={}, runMode={}", credentialId, local.getSymbol(), credential.runMode(), ex);
                }
            }
        }
    }

    /**
     * Algo FINISHED is a triggered execution, not a cancellation. Release only after the exact
     * child order is terminal and its full or partial executed quantity is verified. A terminal
     * partial fill remains PARTIALLY_FILLED locally so later protection sizing can account for it.
     */
    private Long persistVerifiedTriggeredProtection(Long credentialId, QuantProtectionOrder local, ExchangeGateway.Credential credential) {
        return persistVerifiedTriggeredProtection(credentialId, local, credential,
            gateway.queryProtectionOrder(credential, local.getExchangeOrderId(), local.getClientOrderId(),
                local.getSymbol(), local.getCreatedAtEpochMillis()));
    }

    private Long persistVerifiedTriggeredProtection(Long credentialId, QuantProtectionOrder local,
                                                     ExchangeGateway.Credential credential,
                                                     ExchangeGateway.ProtectionOrderSnapshot actual) {
        String identityMismatch = protectionIdentityMismatchReason(local, actual);
        List<String> terminalMismatches = new ArrayList<>();
        if (actual == null || !"FINISHED".equalsIgnoreCase(actual.status())) terminalMismatches.add("STATUS");
        if (actual == null || actual.algoId() == null || actual.algoId() <= 0) terminalMismatches.add("ALGO_ID_MISSING");
        if (actual == null || actual.actualOrderId() == null || actual.actualOrderId() <= 0) terminalMismatches.add("CHILD_ORDER_ID_MISSING");
        if (local != null && local.getExchangeOrderId() != null && actual != null
            && !local.getExchangeOrderId().equals(actual.algoId())) terminalMismatches.add("ALGO_ID");
        if (!identityMismatch.isEmpty()) {
            // Triggered Algo quantity may legitimately be reduced by already verified fills;
            // that quantity is checked below against the protection execution journal.
            for (String mismatch : identityMismatch.split(",")) {
                if (!"QUANTITY".equals(mismatch)) {
                    terminalMismatches.add(mismatch);
                }
            }
        }
        if (actual == null || actual.quantity() == null || actual.quantity().signum() <= 0) terminalMismatches.add("QUANTITY_INVALID");
        if (!terminalMismatches.isEmpty()) {
            throw new IllegalStateException("Algo 触发终态与本地保护单身份或参数不一致; mismatches="
                + String.join(",", terminalMismatches)
                + "; localClientAlgoId=" + (local == null ? null : local.getClientOrderId())
                + "; exchangeClientAlgoId=" + (actual == null ? null : actual.clientAlgoId())
                + "; localAlgoId=" + (local == null ? null : local.getExchangeOrderId())
                + "; exchangeAlgoId=" + (actual == null ? null : actual.algoId())
                + "; localType=" + (local == null ? null : local.getOrderType())
                + "; exchangeType=" + (actual == null ? null : actual.type())
                + "; localQuantity=" + (local == null ? null : local.getQuantity())
                + "; exchangeQuantity=" + (actual == null ? null : actual.quantity())
                + "; localTriggerPrice=" + (local == null ? null : local.getStopPrice())
                + "; exchangeTriggerPrice=" + (actual == null ? null : actual.triggerPrice())
                + "; localPositionSide=" + (local == null ? null : local.getPositionSide())
                + "; exchangePositionSide=" + (actual == null ? null : actual.positionSide())
                + "; exchangeSide=" + (actual == null ? null : actual.side())
                + "; reduceOnly=" + (actual == null ? null : actual.reduceOnly())
                + "; closePosition=" + (actual == null ? null : actual.closePosition()));
        }
        if (local.getPositionId() == null || local.getPositionCycleKey() == null || local.getQuantity() == null) {
            throw new IllegalStateException("保护单缺少持仓周期或原始数量，无法证明 Algo 剩余数量");
        }
        boolean quantityMatches = local.getQuantity().compareTo(actual.quantity()) == 0;
        BigDecimal priorExecuted = quantityMatches ? BigDecimal.ZERO : priorProtectionExecuted(credentialId, local, actual.createTime());
        BigDecimal expectedRemaining = local.getQuantity().subtract(priorExecuted);
        boolean reducedQuantityProven = actual.createTime() != null && priorExecuted.signum() > 0
            && expectedRemaining.signum() > 0 && expectedRemaining.compareTo(actual.quantity()) == 0;
        if (!quantityMatches && !reducedQuantityProven) {
            throw new IllegalStateException("Algo 数量变化无法由当前 Algo 创建后已确认的保护成交解释；localQuantity=" + local.getQuantity()
                + "; postAlgoProtectionExecuted=" + priorExecuted + "; algoQuantity=" + actual.quantity()
                + "; algoCreateTime=" + actual.createTime());
        }

        ExchangeGateway.OrderSnapshot child = gateway.queryOrder(credential, local.getSymbol(), actual.actualOrderId(), null);
        if (child == null || !Objects.equals(actual.actualOrderId(), child.orderId())
            || !Objects.equals(local.getClientOrderId(), child.clientOrderId())
            || !local.getSymbol().equalsIgnoreCase(child.symbol())
            || !("SHORT".equalsIgnoreCase(local.getPositionSide()) ? "BUY" : "SELL").equalsIgnoreCase(child.side())
            || child.side() == null || !child.side().equalsIgnoreCase(actual.side())
            || child.positionSide() == null || !child.positionSide().equalsIgnoreCase(actual.positionSide())
            || !matchesProtectionExecutionMode(child.positionSide(), local.getPositionSide(), child.reduceOnly())
            || !"MARKET".equalsIgnoreCase(child.type())
            || child.status() == null || !Set.of("NEW", "PARTIALLY_FILLED", "FILLED", "CANCELED", "EXPIRED", "REJECTED").contains(child.status())
            || child.originalQuantity() == null || child.executedQuantity() == null
            || child.originalQuantity().compareTo(actual.quantity()) != 0
            || child.executedQuantity().signum() < 0 || child.executedQuantity().compareTo(child.originalQuantity()) > 0
            || actual.executedQuantity() != null && actual.executedQuantity().compareTo(child.executedQuantity()) != 0
            || !Boolean.FALSE.equals(child.closePosition())) {
            throw new IllegalStateException("Algo 实际子订单身份或成交数量与交易所返回事实不一致");
        }
        if (protectionJournal != null && !protectionJournal.bindChild(credential, local, actual, child, priorExecuted)) {
            throw new IllegalStateException("保护子订单已核实，但无法可靠绑定到唯一策略持仓周期，保持派发阻断");
        }
        if (local.getStrategyId() != null || local.getStrategyInstanceId() != null) {
            if (strategyMapper == null || local.getStrategyId() == null) {
                throw new IllegalStateException("策略保护单来源无法核实，保持恢复阻断");
            }
            QuantStrategy strategy = strategyMapper.selectById(local.getStrategyId());
            if (strategy == null) {
                throw new IllegalStateException("策略保护单来源无法核实，保持恢复阻断");
            }
            for (StrategyProtectionExecutionVerifier verifier : strategyProtectionExecutionVerifiers) {
                if (verifier.supports(strategy)) {
                    verifier.verifyProtectionChildExecution(credentialId, credential, strategy, local, child);
                }
            }
        }
        boolean fullyFilled = "FILLED".equalsIgnoreCase(child.status())
            && child.executedQuantity().compareTo(child.originalQuantity()) == 0;
        boolean terminalPartialFill = Set.of("CANCELED", "EXPIRED", "REJECTED").contains(child.status())
            && child.executedQuantity().signum() > 0
            && child.executedQuantity().compareTo(child.originalQuantity()) < 0;
        if (!fullyFilled && !terminalPartialFill) {
            throw new IllegalStateException("Algo 子订单尚未达到可恢复的终态，已保留当前子订单成交事实并继续阻断派发；childStatus="
                + child.status() + "; childOriginalQuantity=" + child.originalQuantity()
                + "; childExecutedQuantity=" + child.executedQuantity()
                + "; algoExecutedQuantity=" + actual.executedQuantity());
        }
        if (decisionLogs != null) {
            decisionLogs.protection(credentialId, local, actual);
        }

        Instant triggerTime = actual.triggerTime();
        Instant childCreatedAt = child.createTime();
        BigDecimal fillPrice = child.averagePrice() != null && child.averagePrice().signum() > 0
            ? child.averagePrice() : actual.actualPrice();
        MarketStreamHub.ProtectionPriceSnapshot triggerPrices = null;
        if (triggerTime != null) {
            local.setTriggerTimeEpochMillis(triggerTime.toEpochMilli());
            if (marketStreamHub != null) {
                triggerPrices = marketStreamHub.protectionPriceAt(credential.runMode(), local.getSymbol(), triggerTime);
            }
            if (triggerPrices != null) {
                if (triggerPrices.markPrice() != null) {
                    local.setTriggerMarkPrice(triggerPrices.markPrice());
                    local.setTriggerMarkPriceAtEpochMillis(triggerPrices.markPriceTime().toEpochMilli());
                }
                if (triggerPrices.contractTradePrice() != null) {
                    local.setTriggerContractTradePrice(triggerPrices.contractTradePrice());
                    local.setTriggerContractTradeAtEpochMillis(triggerPrices.contractTradeTime().toEpochMilli());
                }
            }
        }
        if (childCreatedAt != null) {
            local.setChildCreatedAtEpochMillis(childCreatedAt.toEpochMilli());
        }
        Long triggerToChildDelayMillis = triggerTime == null || childCreatedAt == null
            ? null : java.time.Duration.between(triggerTime, childCreatedAt).toMillis();
        if (triggerToChildDelayMillis != null) {
            local.setTriggerToChildDelayMillis(triggerToChildDelayMillis);
        }
        BigDecimal adverseSlippagePct = null;
        if (fillPrice != null && fillPrice.signum() > 0) {
            local.setActualFillPrice(fillPrice);
            if (local.getStopPrice() != null && local.getStopPrice().signum() > 0) {
                BigDecimal adverseDifference = "SHORT".equalsIgnoreCase(local.getPositionSide())
                    ? fillPrice.subtract(local.getStopPrice()) : local.getStopPrice().subtract(fillPrice);
                adverseSlippagePct = adverseDifference.multiply(BigDecimal.valueOf(100))
                    .divide(local.getStopPrice(), 8, java.math.RoundingMode.HALF_UP);
                local.setAdverseSlippagePct(adverseSlippagePct);
            }
        }
        QuantProtectionOrder triggeredUpdate = new QuantProtectionOrder();
        triggeredUpdate.setExchangeOrderId(actual.algoId());
        triggeredUpdate.setStatus(fullyFilled ? "FINISHED" : "PARTIALLY_FILLED");
        triggeredUpdate.setExecutedQuantity(child.executedQuantity().max(local.getExecutedQuantity() == null ? BigDecimal.ZERO : local.getExecutedQuantity()));
        triggeredUpdate.setTriggerTimeEpochMillis(local.getTriggerTimeEpochMillis());
        triggeredUpdate.setTriggerMarkPrice(local.getTriggerMarkPrice());
        triggeredUpdate.setTriggerMarkPriceAtEpochMillis(local.getTriggerMarkPriceAtEpochMillis());
        triggeredUpdate.setTriggerContractTradePrice(local.getTriggerContractTradePrice());
        triggeredUpdate.setTriggerContractTradeAtEpochMillis(local.getTriggerContractTradeAtEpochMillis());
        triggeredUpdate.setChildCreatedAtEpochMillis(local.getChildCreatedAtEpochMillis());
        triggeredUpdate.setTriggerToChildDelayMillis(local.getTriggerToChildDelayMillis());
        triggeredUpdate.setActualFillPrice(local.getActualFillPrice());
        triggeredUpdate.setAdverseSlippagePct(local.getAdverseSlippagePct());
        if (updateMutableProtection(local, triggeredUpdate) != 1) {
            throw new IllegalStateException("Algo 触发成交终态未可靠写入本地账本，订单状态已被并发更新");
        }
        local.setExchangeOrderId(actual.algoId());
        local.setStatus(triggeredUpdate.getStatus());
        local.setExecutedQuantity(triggeredUpdate.getExecutedQuantity());
        markTerminalTargetReference(credentialId, local);
        Long markSampleAgeMs = triggerPrices == null || triggerPrices.markPriceTime() == null || triggerTime == null
            ? null : java.time.Duration.between(triggerPrices.markPriceTime(), triggerTime).toMillis();
        Long contractSampleAgeMs = triggerPrices == null || triggerPrices.contractTradeTime() == null || triggerTime == null
            ? null : java.time.Duration.between(triggerPrices.contractTradeTime(), triggerTime).toMillis();
        log.info("保护单触发诊断 accountId={} runMode={} symbol={} clientAlgoId={} algoId={} childStatus={} workingType={} stopPrice={} triggerTime={} triggerMarkPrice={} triggerMarkPriceAt={} triggerMarkSampleAgeMs={} triggerLastContractTradePrice={} triggerLastContractTradeAt={} triggerContractSampleAgeMs={} childCreatedAt={} triggerToChildDelayMs={} actualFillPrice={} adverseSlippagePct={} executedQuantity={}",
            credentialId, credential.runMode(), local.getSymbol(), local.getClientOrderId(), actual.algoId(), child.status(), local.getWorkingType(), local.getStopPrice(),
            triggerTime, local.getTriggerMarkPrice(), local.getTriggerMarkPriceAtEpochMillis(), markSampleAgeMs,
            local.getTriggerContractTradePrice(), local.getTriggerContractTradeAtEpochMillis(), contractSampleAgeMs,
            childCreatedAt, triggerToChildDelayMillis, local.getActualFillPrice(), adverseSlippagePct, child.executedQuantity());
        return actual.algoId();
    }

    /** 仅累计当前 Binance Algo 创建之后、由精确保护子订单记录证明的其他保护成交。 */
    private BigDecimal priorProtectionExecuted(Long credentialId, QuantProtectionOrder local, java.time.Instant currentAlgoCreateTime) {
        if (local.getPositionId() == null || local.getPositionCycleKey() == null || currentAlgoCreateTime == null || protectionJournal == null) {
            return BigDecimal.ZERO;
        }
        List<QuantProtectionOrder> priorProtections = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getCredentialId, credentialId)
                .eq(QuantProtectionOrder::getPositionId, local.getPositionId())
                .eq(QuantProtectionOrder::getPositionCycleKey, local.getPositionCycleKey()))
            .stream()
            .filter(order -> !Objects.equals(order.getId(), local.getId()))
            .filter(order -> Set.of("FINISHED", "PARTIALLY_FILLED").contains(Objects.toString(order.getStatus(), "").toUpperCase(java.util.Locale.ROOT)))
            .filter(order -> order.getExecutedQuantity() != null && order.getExecutedQuantity().signum() > 0)
            .toList();
        if (priorProtections.isEmpty()) {
            return BigDecimal.ZERO;
        }
        return protectionJournal.priorProtectionExecutedAfter(credentialId, local, priorProtections, currentAlgoCreateTime);
    }

    /** 终态事实落库后，清除仍精确引用该订单的目标关联。 */
    private void markTerminalTargetReference(Long credentialId, QuantProtectionOrder local) {
        if (targets == null || credentialId == null || local == null || local.getId() == null || local.getPositionId() == null
            || local.getPositionCycleKey() == null || local.getPositionSide() == null || local.getProtectionType() == null) {
            return;
        }
        ProtectionTargetCoordinator.Lease currentLease = targetLease.get();
        if (currentLease != null) {
            clearTerminalTargetReference(currentLease, local);
            return;
        }
        QuantPosition position = new QuantPosition();
        position.setId(local.getPositionId());
        position.setProtectionCycleKey(local.getPositionCycleKey());
        position.setPositionSide(local.getPositionSide());
        try (ProtectionTargetCoordinator.Lease lease = targets.acquire(credentialId, position, local.getProtectionType())) {
            clearTerminalTargetReference(lease, local);
        }
    }

    private void clearTerminalTargetReference(ProtectionTargetCoordinator.Lease lease, QuantProtectionOrder local) {
        ProtectionTargetCoordinator.State state = lease.state();
        if (Objects.equals(state.pendingOrderId(), local.getId())) {
            lease.terminal(local);
            state = lease.state();
        }
        if (Objects.equals(state.currentOrderId(), local.getId()) || Objects.equals(state.previousOrderId(), local.getId())) {
            lease.markOrderTerminal(local);
        }
    }

    /**
     * 硬止损创建前恢复历史终态引用。必须先核对本地记录属于当前持仓周期，再通过交易所精确查询确认终态。
     */
    private void reconcileTerminalPreviousTarget(Long credentialId, QuantPosition position, boolean live) {
        ProtectionTargetCoordinator.Lease lease = targetLease.get();
        if (lease == null) {
            return;
        }
        Long previousOrderId = lease.state().previousOrderId();
        if (previousOrderId == null) {
            return;
        }
        QuantProtectionOrder previous = mapper.selectById(previousOrderId);
        if (previous == null || !Objects.equals(previous.getId(), previousOrderId)
            || !Objects.equals(previous.getCredentialId(), credentialId)
            || !Objects.equals(previous.getPositionId(), position.getId())
            || !Objects.equals(previous.getPositionCycleKey(), position.getProtectionCycleKey())
            || previous.getPositionSide() == null || !previous.getPositionSide().equalsIgnoreCase(position.getPositionSide())
            || previous.getSymbol() == null || !previous.getSymbol().equalsIgnoreCase(position.getSymbol())
            || !"HARD_STOP".equals(previous.getProtectionType())) {
            log.warn("硬止损历史 previous 引用缺少匹配的本地订单身份，保持保护目标阻断 accountId={} positionId={} symbol={} previousOrderId={}",
                credentialId, position.getId(), position.getSymbol(), previousOrderId);
            return;
        }
        String status = Objects.toString(previous.getStatus(), "");
        if ("NOT_SENT".equals(status) || !live && Set.of("CANCELED", "EXPIRED", "REJECTED").contains(status)) {
            markTerminalTargetReference(credentialId, previous);
            return;
        }
        if (!live || !Set.of("CANCELED", "EXPIRED", "REJECTED", "FINISHED").contains(status)) {
            return;
        }
        confirmOnExchange(credentialId, previous, false, position.getQuantity());
    }

    /**
     * One-way orders must be reduce-only; Hedge Mode forbids reduceOnly and identifies the
     * closing leg through positionSide. Algo and child orders must agree with that mode.
     */
    private static boolean matchesProtectionExecutionMode(String exchangePositionSide, String localPositionSide, Boolean reduceOnly) {
        if ("BOTH".equalsIgnoreCase(exchangePositionSide)) {
            return Boolean.TRUE.equals(reduceOnly);
        }
        return ("LONG".equalsIgnoreCase(exchangePositionSide) || "SHORT".equalsIgnoreCase(exchangePositionSide))
            && exchangePositionSide.equalsIgnoreCase(localPositionSide)
            && Boolean.FALSE.equals(reduceOnly);
    }

    /**
     * Persist exact exchange cancellation/trigger result before freeing any dispatch guard.
     */
    private static boolean matchesProtectionIdentity(QuantProtectionOrder local, ExchangeGateway.ProtectionOrderSnapshot actual) {
        return protectionIdentityMismatchReason(local, actual).isEmpty();
    }

    public static String protectionIdentityMismatchReason(QuantProtectionOrder local, ExchangeGateway.ProtectionOrderSnapshot actual) {
        if (local == null || actual == null) {
            return "SNAPSHOT_MISSING";
        }
        List<String> mismatches = new ArrayList<>();
        String expectedSide = "SHORT".equalsIgnoreCase(local.getPositionSide()) ? "BUY"
            : "LONG".equalsIgnoreCase(local.getPositionSide()) ? "SELL" : null;
        if (local.getClientOrderId() == null || !local.getClientOrderId().equals(actual.clientAlgoId())) mismatches.add("CLIENT_ALGO_ID");
        if (local.getSymbol() == null || !local.getSymbol().equalsIgnoreCase(actual.symbol())) mismatches.add("SYMBOL");
        if (actual.algoId() == null || actual.algoId() <= 0) mismatches.add("ALGO_ID_MISSING");
        if (local.getExchangeOrderId() != null && !local.getExchangeOrderId().equals(actual.algoId())) mismatches.add("ALGO_ID");
        if (local.getOrderType() == null || !local.getOrderType().equalsIgnoreCase(actual.type())) mismatches.add("ORDER_TYPE");
        if (local.getQuantity() == null || actual.quantity() == null || local.getQuantity().compareTo(actual.quantity()) != 0) mismatches.add("QUANTITY");
        if (local.getStopPrice() == null || actual.triggerPrice() == null || local.getStopPrice().compareTo(actual.triggerPrice()) != 0) mismatches.add("TRIGGER_PRICE");
        if (expectedSide == null || !expectedSide.equalsIgnoreCase(actual.side())) mismatches.add("SIDE");
        if (!matchesProtectionExecutionMode(actual.positionSide(), local.getPositionSide(), actual.reduceOnly())) mismatches.add("POSITION_MODE");
        if (!Boolean.FALSE.equals(actual.closePosition())) mismatches.add("CLOSE_POSITION");
        if (local.getWorkingType() != null && actual.workingType() != null
            && !local.getWorkingType().equalsIgnoreCase(actual.workingType())) mismatches.add("WORKING_TYPE");
        return String.join(",", mismatches);
    }

    private static boolean isTerminalUnfilledModeMetadataMismatch(String mismatchReason, ExchangeGateway.ProtectionOrderSnapshot actual,
                                                                       boolean statusAllowed, boolean executionKnown, boolean requireUnfilled) {
        return "POSITION_MODE".equals(mismatchReason) && actual != null && requireUnfilled && statusAllowed && executionKnown
            && actual.executedQuantity().signum() == 0 && Set.of("CANCELED", "EXPIRED", "REJECTED").contains(actual.status());
    }

    private Long persistVerifiedCancelledProtection(Long credentialId, QuantProtectionOrder local, ExchangeGateway.Credential credential,
                                                      Set<String> allowedStatuses, boolean requireUnfilled) {
        return persistVerifiedCancelledProtection(credentialId, local, credential, allowedStatuses, requireUnfilled,
            readProtectionSnapshot(credential, local));
    }

    private Long persistVerifiedCancelledProtection(Long credentialId, QuantProtectionOrder local, ExchangeGateway.Credential credential,
                                                      Set<String> allowedStatuses, boolean requireUnfilled,
                                                      ExchangeGateway.ProtectionOrderSnapshot actual) {
        if (actual == null) {
            log.warn("保护单终态查询没有返回精确记录，保持派发阻断: accountId={}, symbol={}, clientAlgoId={}, runMode={}", credentialId, local.getSymbol(), local.getClientOrderId(),
                credential.runMode());
            return null;
        }
        // FINISHED means the Algo triggered; it is never a cancellation terminal.
        // Triggered child-order verification is handled by recoverProtectionCancel().
        boolean statusAllowed = allowedStatuses.contains(actual.status()) && !"FINISHED".equalsIgnoreCase(actual.status());
        boolean executionKnown = actual.executedQuantity() != null;
        boolean unfilledWhenRequired = !requireUnfilled || executionKnown && actual.executedQuantity().signum() == 0;
        String identityMismatchReason = protectionIdentityMismatchReason(local, actual);
        boolean identityMatches = identityMismatchReason.isEmpty();
        // A terminal, explicitly unfilled Algo order cannot execute again. Binance may omit or
        // normalize positionSide/reduceOnly differently in terminal history; only this metadata
        // mismatch may be ignored, and only when every other identity field matches exactly.
        boolean terminalModeMetadataOnly = isTerminalUnfilledModeMetadataMismatch(identityMismatchReason, actual, statusAllowed, executionKnown, requireUnfilled);
        if (!statusAllowed || actual.actualOrderId() != null || !executionKnown || !unfilledWhenRequired
            || !identityMatches && !terminalModeMetadataOnly) {
            log.warn("保护单终态记录不满足释放条件，保持派发阻断: accountId={}, symbol={}, clientAlgoId={}, runMode={}, exchangeStatus={}, executedQuantity={}, " +
                "statusAllowed={}, executionKnown={}, unfilledWhenRequired={}, identityMatches={}, identityMismatchReason={}, localAlgoId={}, exchangeAlgoId={}, " +
                "localType={}, exchangeType={}, localQuantity={}, exchangeQuantity={}, localTriggerPrice={}, exchangeTriggerPrice={}, localPositionSide={}, " +
                "exchangePositionSide={}, exchangeSide={}, reduceOnly={}, closePosition={}", credentialId, local.getSymbol(),
                local.getClientOrderId(), credential.runMode(), actual.status(), actual.executedQuantity(), statusAllowed, executionKnown, unfilledWhenRequired,
                identityMatches, identityMismatchReason, local.getExchangeOrderId(), actual.algoId(), local.getOrderType(), actual.type(), local.getQuantity(),
                actual.quantity(), local.getStopPrice(), actual.triggerPrice(), local.getPositionSide(), actual.positionSide(), actual.side(),
                actual.reduceOnly(), actual.closePosition());
            return null;
        }
        if (decisionLogs != null) {
            decisionLogs.protection(credentialId, local, actual);
        }
        QuantProtectionOrder terminalUpdate = new QuantProtectionOrder();
        terminalUpdate.setExchangeOrderId(actual.algoId());
        terminalUpdate.setStatus(actual.status());
        terminalUpdate.setExecutedQuantity(actual.executedQuantity().max(local.getExecutedQuantity() == null ? BigDecimal.ZERO : local.getExecutedQuantity()));
        if (updateMutableProtection(local, terminalUpdate) != 1) {
            throw new IllegalStateException("保护撤单终态未可靠写入本地账本，订单状态已被并发更新");
        }
        local.setExchangeOrderId(actual.algoId());
        local.setStatus(actual.status());
        local.setExecutedQuantity(terminalUpdate.getExecutedQuantity());
        if (Set.of("CANCELED", "EXPIRED", "REJECTED").contains(actual.status())) {
            markTerminalTargetReference(credentialId, local);
        }
        return actual.algoId();
    }

    /**
     * 包括重复客户端标识在内的未知提交结果，只精确查询原意图，不再次发送。
     */
    private static String protectionFailureStatus(RuntimeException failure) {
        if (failure instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException) {
            return "REJECTED";
        }
        if (failure instanceof org.dromara.quant.execution.LiveOrderDispatcher.DispatchBlockedException
            || failure instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException) {
            return "NOT_SENT";
        }
        return "UNKNOWN";
    }

    private boolean confirmUncertainSubmission(Long credentialId, QuantProtectionOrder local, RuntimeException failure) {
        if (!(failure instanceof org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException)
            || failure instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException
            || failure instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException) {
            return false;
        }
        try {
            return confirmOnExchange(credentialId, local, false);
        } catch (ProtectionExecutionPendingException pending) {
            throw pending;
        } catch (RuntimeException unresolved) {
            return false;
        }
    }

    /**
     * 确认实际订单字段，未知结果不得当作保护生效。
     */
    private boolean confirmOnExchange(Long credentialId, QuantProtectionOrder local) {
        return confirmOnExchange(credentialId, local, true);
    }

    /**
     * 按订单 ID 或客户端 ID 精确查询保护单；未知结果不盲目重发。
     */
    private boolean confirmOnExchange(Long credentialId, QuantProtectionOrder local, boolean allowResubmit) {
        return confirmOnExchange(credentialId, local, allowResubmit, null);
    }

    private boolean confirmOnExchange(Long credentialId, QuantProtectionOrder local, boolean allowResubmit, BigDecimal currentQuantity) {
        if (recoverNeverSentIntent(credentialId, local)) {
            return false;
        }
        ExchangeGateway.Credential credential = executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId));
        ExchangeGateway.ProtectionOrderSnapshot actual;
        boolean definitelyAbsent = false;
        try {
            actual = readProtectionSnapshot(credential, local);
        } catch (org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException absent) {
            // 已取得交易所订单 ID，说明创建请求已被交易所受理；历史索引暂时查空不能证明订单不存在。
            // 此时必须等待后续精确核查，禁止把同一意图再次提交到交易所。
            boolean exchangeOrderAccepted = local.getExchangeOrderId() != null && local.getExchangeOrderId() > 0;
            definitelyAbsent = !exchangeOrderAccepted;
            if (definitelyAbsent && allowResubmit && ("PENDING".equals(local.getStatus()) || "UNKNOWN".equals(local.getStatus()) || "REJECTED".equals(local.getStatus()))) {
                if (!"PAPER".equalsIgnoreCase(credential.runMode())
                    && requireLiveDispatcher().activeProtectionTicket(credentialId, local.getSymbol(), local.getClientOrderId(), "PROTECT_CREATE") != null) {
                    throw new IllegalStateException("原保护创建票据仍未决，等待该票据精确对账后再评估重挂");
                }
                BigDecimal resubmitQuantity = normalizeQuantity(credentialId, local.getSymbol(),
                    currentQuantity == null ? local.getQuantity() : local.getQuantity().min(currentQuantity), true);
                BigDecimal resubmitStopPrice = QuantityNormalizer.protectionPrice(local.getStopPrice(),
                    rule(credentialId, local.getSymbol()), local.getPositionSide(), local.getOrderType());
                String expectedStatus = local.getStatus();
                QuantProtectionOrder resubmit = new QuantProtectionOrder();
                resubmit.setQuantity(resubmitQuantity);
                resubmit.setStopPrice(resubmitStopPrice);
                resubmit.setStatus("PENDING");
                if (mapper.update(resubmit, new LambdaQueryWrapper<QuantProtectionOrder>()
                    .eq(QuantProtectionOrder::getId, local.getId())
                    .eq(QuantProtectionOrder::getStatus, expectedStatus)
                    .isNull(QuantProtectionOrder::getExchangeOrderId)) != 1) {
                    throw new IllegalStateException("恢复保护单意图已被并发更新，拒绝重送");
                }
                local.setQuantity(resubmitQuantity);
                local.setStopPrice(resubmitStopPrice);
                local.setStatus("PENDING");
                // 明确不存在才允许沿用持久化标识重送；不换标识，不生成第二份意图。
                log.info("止盈止损明确不存在，沿用原标识重送: accountId={}, symbol={}, protectionType={}, clientAlgoId={}, quantity={}, triggerPrice={}", credentialId, local.getSymbol(),
                    local.getProtectionType(), local.getClientOrderId(), local.getQuantity(), local.getStopPrice());
                String exchangeSide = resolveExchangePositionSide(credential, local.getPositionSide());
                ExchangeGateway.ProtectionOrderResult result;
                try {
                    checkTargetLeaseBeforeDispatch();
                    result = submitProtected(credentialId, local, new ExchangeGateway.ProtectionOrderRequest(credential, local.getSymbol(),
                        "SHORT".equalsIgnoreCase(local.getPositionSide()) ? "BUY" : "SELL", exchangeSide, local.getOrderType(), local.getQuantity(), local.getStopPrice(),
                        local.getClientOrderId(), true, local.getWorkingType() == null ? "CONTRACT_PRICE" : local.getWorkingType()));
                } catch (RuntimeException ex) {
                    if (ex instanceof ProtectionIntentChangedException) {
                        throw ex;
                    }
                    String failureStatus = protectionFailureStatus(ex);
                    QuantProtectionOrder failure = new QuantProtectionOrder();
                    failure.setStatus(failureStatus);
                    int failureAffected = mapper.update(failure, new LambdaQueryWrapper<QuantProtectionOrder>()
                        .eq(QuantProtectionOrder::getId, local.getId())
                        .in(QuantProtectionOrder::getStatus, "DISPATCHING", "PENDING", "UNKNOWN")
                        .isNull(QuantProtectionOrder::getExchangeOrderId));
                    if (failureAffected == 1) {
                        local.setStatus(failureStatus);
                    }
                    if (failureAffected == 1 && ("NOT_SENT".equals(failureStatus) || "REJECTED".equals(failureStatus)) && targetLease.get() != null) {
                        targetLease.get().terminal(local);
                    }
                    if (confirmUncertainSubmission(credentialId, local, ex)) {
                        return true;
                    }
                    throw ex;
                }
                // submitProtected() has already persisted the exchange order ID under the DISPATCHING status fence.
                actual = readProtectionSnapshot(credential, local);
            } else {
                actual = null;
            }
        }
        if (actual == null) {
            if (!definitelyAbsent) {
                throw new ProtectionConfirmationPendingException();
            }
            if ("PENDING".equals(local.getStatus()) || "UNKNOWN".equals(local.getStatus()) || "DISPATCHING".equals(local.getStatus())) {
                throw new ProtectionOrderDefinitelyAbsentException();
            }
            QuantProtectionOrder missing = new QuantProtectionOrder();
            missing.setStatus("MISSING");
            if (updateMutableProtection(local, missing) != 1) {
                throw new IllegalStateException("保护单缺失状态已被并发更新，保持派发占用");
            }
            local.setStatus("MISSING");
            if (targetLease.get() != null) {
                targetLease.get().terminal(local);
            }
            return false;
        }
        if (local.getClientOrderId() == null || !local.getClientOrderId().equals(actual.clientAlgoId()) || actual.algoId() == null || actual.algoId() <= 0 || local.getExchangeOrderId() != null && !local.getExchangeOrderId().equals(actual.algoId())) {
            throw new IllegalStateException("Binance 保护单恢复返回了冲突的算法订单身份"
                + "; localClientAlgoId=" + local.getClientOrderId()
                + "; exchangeClientAlgoId=" + actual.clientAlgoId()
                + "; localAlgoId=" + local.getExchangeOrderId()
                + "; exchangeAlgoId=" + actual.algoId());
        }
        if (decisionLogs != null && !"FINISHED".equalsIgnoreCase(actual.status())) {
            decisionLogs.protection(credentialId, local, actual);
        }
        local.setExchangeOrderId(actual.algoId());
        if (Set.of("TRIGGERING", "TRIGGERED", "FINISHED").contains(actual.status()) || actual.executedQuantity() != null && actual.executedQuantity().signum() > 0) {
            // readProtectionSnapshot returns FINISHED only after the exact child order is terminal.
            // Persist that exchange fact before forcing position reconciliation; otherwise the
            // parent protection remains WORKING forever and its previous-target lease never clears.
            if ("FINISHED".equals(actual.status()) && actual.actualOrderId() != null && actual.actualOrderId() > 0) {
                // 正常运行路径同样必须核实实际子单完整成交，并持久化触发时刻与滑点诊断。
                // 该方法会再次精确查询 Algo/子单；证据不足时继续失败关闭，不提前标记终态。
                persistVerifiedTriggeredProtection(credentialId, local, credential);
            }
            throw new ProtectionExecutionPendingException();
        }
        if (!Set.of("NEW", "WORKING", "ACCEPTED").contains(actual.status())) {
            if (!"REJECTED".equals(actual.status()) && actual.executedQuantity() == null) {
                log.warn("保护单状态无法确认，保持待核实: accountId={}, symbol={}, protectionType={}, clientAlgoId={}, runMode={}, exchangeStatus={}", credentialId,
                    local.getSymbol(), local.getProtectionType(), local.getClientOrderId(), credential.runMode(), actual.status());
                throw new ProtectionExecutionPendingException();
            }
            QuantProtectionOrder terminalUpdate = new QuantProtectionOrder();
            terminalUpdate.setStatus(actual.status());
            terminalUpdate.setExchangeOrderId(actual.algoId());
            if (actual.executedQuantity() != null) {
                terminalUpdate.setExecutedQuantity(actual.executedQuantity().max(local.getExecutedQuantity() == null ? BigDecimal.ZERO : local.getExecutedQuantity()));
            }
            if (updateMutableProtection(local, terminalUpdate) != 1) {
                throw new IllegalStateException("保护单终态已确认但本地状态已被并发更新，保持派发占用");
            }
            local.setStatus(actual.status());
            local.setExchangeOrderId(actual.algoId());
            if (terminalUpdate.getExecutedQuantity() != null) {
                local.setExecutedQuantity(terminalUpdate.getExecutedQuantity());
            }
            boolean terminalUnfilledStatus = Set.of("CANCELED", "EXPIRED", "REJECTED").contains(actual.status());
            String terminalIdentityMismatch = protectionIdentityMismatchReason(local, actual);
            boolean terminalExecutionKnown = actual.executedQuantity() != null;
            boolean terminalUnfilled = terminalExecutionKnown && actual.executedQuantity().signum() == 0;
            boolean terminalModeMetadataOnly = isTerminalUnfilledModeMetadataMismatch(terminalIdentityMismatch, actual,
                terminalUnfilledStatus, terminalExecutionKnown, true);
            boolean terminalIdentityVerified = terminalIdentityMismatch.isEmpty() || terminalModeMetadataOnly;
            if (terminalUnfilledStatus && terminalIdentityVerified && terminalUnfilled) {
                if (targetLease.get() != null) {
                    targetLease.get().terminal(local);
                }
                markTerminalTargetReference(credentialId, local);
            }
            if (!"PAPER".equalsIgnoreCase(credential.runMode()) && terminalUnfilledStatus && terminalIdentityVerified && terminalUnfilled) {
                // The same narrow terminal-only POSITION_MODE metadata exception is used by
                // cancellation recovery. Active orders and every other identity mismatch remain strict.
                requireLiveDispatcher().recoverVerifiedProtection(credentialId, local.getSymbol(), local.getClientOrderId(), "PROTECT_CREATE", actual.algoId());
            } else if (!"PAPER".equalsIgnoreCase(credential.runMode()) && terminalUnfilledStatus && terminalUnfilled && !terminalIdentityVerified) {
                log.warn("保护创建终态已确认但身份不匹配，保留派发阻断 accountId={} symbol={} clientAlgoId={} exchangeStatus={} executedQuantity={} identityMismatchReason={}",
                    credentialId, local.getSymbol(), local.getClientOrderId(), actual.status(), actual.executedQuantity(), terminalIdentityMismatch);
            }
            return false;
        }
        String identityMismatch = protectionIdentityMismatchReason(local, actual);
        if (!identityMismatch.isEmpty()) {
            throw new IllegalStateException("Binance 保护单字段与持久化意图不一致; mismatches=" + identityMismatch);
        }
        boolean newlyConfirmed = !"WORKING".equals(local.getStatus());
        QuantProtectionOrder activeUpdate = new QuantProtectionOrder();
        activeUpdate.setExchangeOrderId(actual.algoId());
        activeUpdate.setStatus("WORKING");
        if (updateMutableProtection(local, activeUpdate) != 1) {
            throw new IllegalStateException("保护单已生效但本地状态已被并发更新，保持调度占用");
        }
        local.setExchangeOrderId(actual.algoId());
        local.setStatus("WORKING");
        // Restore a previously uncertain LIVE placement only after the exact
        // Binance algo ID, client algo ID, parameters and durable local status agree.
        if (!"PAPER".equalsIgnoreCase(credential.runMode())) {
            requireLiveDispatcher().recoverVerifiedProtection(credentialId, local.getSymbol(), local.getClientOrderId(), "PROTECT_CREATE", actual.algoId());
        }
        if (newlyConfirmed) {
            log.info("止盈止损交易所确认生效: accountId={}, positionId={}, symbol={}, protectionType={}, exchangeOrderId={}, clientAlgoId={}, quantity={}, triggerPrice={}, " +
                "runMode={}, exchangeStatus={}", credentialId, local.getPositionId(), local.getSymbol(), local.getProtectionType(), actual.algoId(), local.getClientOrderId(),
                actual.quantity(), actual.triggerPrice(), credential.runMode(), actual.status());
        }
        return true;
    }

    private int updateMutableProtection(QuantProtectionOrder local, QuantProtectionOrder update) {
        return mapper.update(update, new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getId, local.getId())
            .in(QuantProtectionOrder::getStatus, MUTABLE_PROTECTION_STATUSES));
    }

    /**
     * PREPARED 尚未进入派发，或请求已明确 REJECTED 且无交易所 ID；与创建方竞争同一条件更新。
     */
    private boolean recoverNeverSentIntent(Long credentialId, QuantProtectionOrder local) {
        if (!Set.of("PREPARED", "REJECTED").contains(Objects.toString(local.getStatus(), "")) || local.getExchangeOrderId() != null
            || local.getExecutedQuantity() != null && local.getExecutedQuantity().signum() != 0) {
            return false;
        }
        if (targetLease.get() == null) {
            QuantPosition scope = new QuantPosition();
            scope.setId(local.getPositionId());
            scope.setPositionSide(local.getPositionSide());
            scope.setProtectionCycleKey(local.getPositionCycleKey());
            return coordinated(credentialId, scope, local.getProtectionType(), () -> markNeverSentIntent(credentialId, local));
        }
        return markNeverSentIntent(credentialId, local);
    }

    private boolean markNeverSentIntent(Long credentialId, QuantProtectionOrder local) {
        checkTargetLease();
        if (requireLiveDispatcher().activeProtectionTicket(credentialId, local.getSymbol(), local.getClientOrderId(), "PROTECT_CREATE") != null) {
            return false;
        }
        QuantProtectionOrder update = new QuantProtectionOrder();
        update.setStatus("NOT_SENT");
        update.setExecutedQuantity(BigDecimal.ZERO);
        if (mapper.update(update, new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getId, local.getId())
            .eq(QuantProtectionOrder::getStatus, local.getStatus())
            .isNull(QuantProtectionOrder::getExchangeOrderId)
            .and(query -> query.isNull(QuantProtectionOrder::getExecutedQuantity).or().eq(QuantProtectionOrder::getExecutedQuantity, BigDecimal.ZERO))) != 1) {
            throw new IllegalStateException("保护意图已被并发派发或更新，保持待核实");
        }
        local.setStatus("NOT_SENT");
        local.setExecutedQuantity(BigDecimal.ZERO);
        markTerminalTargetReference(credentialId, local);
        return true;
    }

    private void cancelSuperseded(Long credentialId, Long positionId, String cycleKey, String symbol, String positionSide, String type, Long keepId, boolean live) {
        List<QuantProtectionOrder> older =
            mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>().eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionId,
                positionId).eq(cycleKey != null, QuantProtectionOrder::getPositionCycleKey, cycleKey).eq(QuantProtectionOrder::getProtectionType, type).ne(QuantProtectionOrder::getId, keepId).in(QuantProtectionOrder::getStatus, ACTIVE_STATUSES));
        for (QuantProtectionOrder order : older) {
            if (!cancelOne(credentialId, order, live)) {
                throw new IllegalStateException("旧保护单仍需撤销对账");
            }
        }
        ProtectionTargetCoordinator.Lease lease = targetLease.get();
        if (lease != null) {
            Long previousOrderId = lease.state().previousOrderId();
            if (previousOrderId != null) {
                QuantProtectionOrder previous = mapper.selectById(previousOrderId);
                boolean sameTarget = previous != null
                    && Objects.equals(previous.getId(), previousOrderId)
                    && Objects.equals(previous.getCredentialId(), credentialId)
                    && Objects.equals(previous.getPositionId(), positionId)
                    && Objects.equals(previous.getPositionCycleKey(), cycleKey)
                    && previous.getSymbol() != null && symbol != null && previous.getSymbol().equalsIgnoreCase(symbol)
                    && previous.getPositionSide() != null && positionSide != null && previous.getPositionSide().equalsIgnoreCase(positionSide)
                    && Objects.equals(previous.getProtectionType(), type);
                String previousStatus = previous == null ? "" : Objects.toString(previous.getStatus(), "");
                boolean definitelyTerminalUnfilled = Set.of("CANCELED", "EXPIRED", "REJECTED").contains(previousStatus)
                    && previous.getExecutedQuantity() != null && previous.getExecutedQuantity().signum() == 0;
                if (!sameTarget || !definitelyTerminalUnfilled && !"NOT_SENT".equals(previousStatus)) {
                    throw new IllegalStateException("旧保护单尚未确认未成交终态，禁止清理 previous 引用");
                }
                markTerminalTargetReference(credentialId, previous);
                if (Objects.equals(lease.state().previousOrderId(), previousOrderId)) {
                    throw new IllegalStateException("旧保护单终态已落账，但 previous 引用尚未可靠清理");
                }
            }
        }
    }

    private void logReplacement(QuantPosition position, String type, QuantProtectionOrder old, BigDecimal quantity, BigDecimal price, boolean working) {
        String reason = old == null ? "首次挂载" : !working ? "交易所订单失效" : old.getQuantity().compareTo(quantity) != 0 ? "持仓数量变化" : "阶梯升级或订单类型变化";
        log.info("止盈止损目标更新: positionId={}, symbol={}, direction={}, protectionType={}, reason={}, oldOrderId={}, oldQuantity={}, newQuantity={}, oldTriggerPrice={}, " +
            "newTriggerPrice={}", position.getId(), position.getSymbol(), position.getPositionSide(), type, reason, old == null ? null : old.getExchangeOrderId(), old == null ?
            null : old.getQuantity(), quantity, old == null ? null : old.getStopPrice(), price);
    }

    private ExchangeGateway.SymbolRule rule(Long credentialId, String symbol) {
        ExchangeGateway.Credential credential = executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId));
        // 保护单复用环境隔离的交易规则缓存；缓存未命中时使用保护校验优先级刷新。
        ExchangeTradingRuleCache cache = tradingRuleCache;
        return cache == null ? gateway.queryTradingRule(credential, symbol)
            : cache.getForProtection(credential.runMode(), credential, symbol);
    }

    /**
     * 按实际交易环境的数量步长标准化保护单。
     */
    private BigDecimal normalizeQuantity(Long credentialId, String symbol, BigDecimal quantity, boolean live) {
        return live ? QuantityNormalizer.quantity(quantity, rule(credentialId, symbol), "MARKET") : quantity;
    }

    /**
     * 按实际交易环境的 PRICE_FILTER 标准化触发价。
     */
    private BigDecimal normalizeProtectionPrice(Long credentialId, QuantPosition position, BigDecimal price, String orderType, boolean live) {
        if (price == null || !live) {
            return price;
        }
        return QuantityNormalizer.protectionPrice(price, rule(credentialId, position.getSymbol()), position.getPositionSide(), orderType);
    }

    private BigDecimal normalizePrice(Long credentialId, String symbol, BigDecimal price, boolean live) {
        return price == null || !live ? price : QuantityNormalizer.price(price, rule(credentialId, symbol));
    }

    /**
     * 判断现有保护单是否与目标订单类型、数量和触发价一致。
     */
    private boolean sameTarget(QuantProtectionOrder existing, String orderType, BigDecimal quantity, BigDecimal triggerPrice) {
        if (existing == null || existing.getQuantity() == null || existing.getStopPrice() == null || quantity == null || triggerPrice == null) {
            return false;
        }
        return (orderType == null || orderType.equalsIgnoreCase(existing.getOrderType())) && existing.getQuantity().compareTo(quantity) == 0 && existing.getStopPrice().compareTo(triggerPrice) == 0;
    }

    /**
     * 查询指定持仓当前有效的保护单。
     */
    private QuantProtectionOrder findActive(Long credentialId, QuantPosition position, String type) {
        if (targetLease.get() != null && targetLease.get().state().pendingOrderId() != null) {
            var pending = mapper.selectById(targetLease.get().state().pendingOrderId());
            if (pending == null || !credentialId.equals(pending.getCredentialId()) || !position.getProtectionCycleKey().equals(pending.getPositionCycleKey()) || !type.equals(pending.getProtectionType())) {
                throw new IllegalStateException("持久化待确认保护意图关联不一致，禁止新建");
            }
            if (ACTIVE_STATUSES.contains(pending.getStatus())) {
                return pending;
            }
            if (pending.getExecutedQuantity() != null && pending.getExecutedQuantity().signum() > 0) {
                throw new ProtectionExecutionPendingException();
            }
            targetLease.get().terminal(pending);
        }
        var query = new LambdaQueryWrapper<QuantProtectionOrder>().eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionId,
            position.getId()).eq(position.getProtectionCycleKey() != null, QuantProtectionOrder::getPositionCycleKey, position.getProtectionCycleKey()).eq(QuantProtectionOrder::getProtectionType, type).in(QuantProtectionOrder::getStatus, ACTIVE_STATUSES).orderByDesc(QuantProtectionOrder::getId);
        var candidates = mapper.selectList(query).stream().filter(order -> type.equals(order.getProtectionType())).toList();
        if (candidates.isEmpty()) {
            return targets == null ? mapper.selectOne(query.last("LIMIT 1")) : null;
        }
        if ("FIRST_TP".equals(type)) {
            return candidates.getFirst();
        }
        // 同周期止损重复单优先保留已验证的最严格目标，不能因ID较新选中更弱的保护。
        return candidates.stream().max((left, right) -> {
            int price = left.getStopPrice() == null ? -1 : right.getStopPrice() == null ? 1 : "SHORT".equalsIgnoreCase(position.getPositionSide()) ?
                right.getStopPrice().compareTo(left.getStopPrice()) : left.getStopPrice().compareTo(right.getStopPrice());
            return price != 0 ? price : Long.compare(left.getId(), right.getId());
        }).orElseThrow();
    }

    /**
     * 撤销单张保护单并更新本地状态。
     */
    private boolean cancelOne(Long credentialId, QuantProtectionOrder order, boolean live) {
        return cancelOne(credentialId, order, live, false);
    }

    private boolean cancelOne(Long credentialId, QuantProtectionOrder order, boolean live, boolean requireUnfilled) {
        if (targets != null && targetLease.get() == null) {
            QuantPosition scope = new QuantPosition();
            scope.setId(order.getPositionId());
            scope.setPositionSide(order.getPositionSide());
            scope.setProtectionCycleKey(order.getPositionCycleKey());
            return coordinated(credentialId, scope, order.getProtectionType(), () -> cancelOne(credentialId, order, live, requireUnfilled));
        }
        checkTargetLease();
        if ("MISSING".equals(order.getStatus()) && !live) {
            return true;
        }
        Set<String> terminalStatuses = requireUnfilled
            ? Set.of("CANCELED", "EXPIRED", "REJECTED")
            : Set.of("CANCELED", "EXPIRED", "REJECTED", "FINISHED");
        if (cancelProtected(credentialId, order, live, terminalStatuses, requireUnfilled)) {
            return true;
        }
        // No terminal exchange fact means cancellation is still unresolved; do not
        // persist CANCEL_FAILED, which would incorrectly imply a completed attempt.
        return false;
    }

    /**
     * 首止盈事实核查刚刚验证过活动订单时，复用同一份精确快照完成本地确认，避免同一同步轮次再次查询交易所。
     */
    private boolean confirmVerifiedActiveProtection(Long credentialId, QuantProtectionOrder local,
                                                    ExchangeGateway.ProtectionOrderSnapshot actual) {
        if (recoverNeverSentIntent(credentialId, local)) {
            return false;
        }
        if (actual == null || !Set.of("NEW", "WORKING", "ACCEPTED").contains(actual.status())
            || local.getClientOrderId() == null || !local.getClientOrderId().equals(actual.clientAlgoId())
            || actual.algoId() == null || actual.algoId() <= 0
            || local.getExchangeOrderId() != null && !local.getExchangeOrderId().equals(actual.algoId())
            || !Objects.equals(local.getSymbol(), actual.symbol())
            || !sameTarget(local, actual.type(), actual.quantity(), actual.triggerPrice())
            || !("SHORT".equalsIgnoreCase(local.getPositionSide()) ? "BUY" : "SELL").equalsIgnoreCase(actual.side())
            || !matchesProtectionExecutionMode(actual.positionSide(), local.getPositionSide(), actual.reduceOnly())
            || !Boolean.FALSE.equals(actual.closePosition())) {
            throw new IllegalStateException("复用的首止盈交易所快照与本地保护单身份或参数不一致");
        }
        if (decisionLogs != null) {
            decisionLogs.protection(credentialId, local, actual);
        }
        boolean newlyConfirmed = !"WORKING".equals(local.getStatus());
        QuantProtectionOrder activeUpdate = new QuantProtectionOrder();
        activeUpdate.setExchangeOrderId(actual.algoId());
        activeUpdate.setStatus("WORKING");
        if (updateMutableProtection(local, activeUpdate) != 1) {
            throw new IllegalStateException("首止盈保护单已生效但本地状态已被并发更新，保持调度占用");
        }
        local.setExchangeOrderId(actual.algoId());
        local.setStatus("WORKING");
        if (!"PAPER".equalsIgnoreCase(executionApplicationService.toCredential(
            executionApplicationService.requireCredential(credentialId)).runMode())) {
            requireLiveDispatcher().recoverVerifiedProtection(credentialId, local.getSymbol(), local.getClientOrderId(), "PROTECT_CREATE", actual.algoId());
        }
        if (newlyConfirmed) {
            log.info("止盈止损交易所确认生效: accountId={}, positionId={}, symbol={}, protectionType={}, exchangeOrderId={}, clientAlgoId={}, quantity={}, triggerPrice={}, exchangeStatus={}",
                credentialId, local.getPositionId(), local.getSymbol(), local.getProtectionType(), actual.algoId(), local.getClientOrderId(),
                actual.quantity(), actual.triggerPrice(), actual.status());
        }
        return true;
    }

    /**
     * 条件单触发后，普通子订单也必须确认终态；不能仅凭算法订单 FINISHED 再发减仓。
     */
    private ExchangeGateway.ProtectionOrderSnapshot readProtectionSnapshot(ExchangeGateway.Credential credential, QuantProtectionOrder order) {
        return readProtectionSnapshot(credential, order, null);
    }

    private ExchangeGateway.ProtectionOrderSnapshot readProtectionSnapshot(ExchangeGateway.Credential credential, QuantProtectionOrder order, long[] queryTimes) {
        long startedAt = System.nanoTime();
        ExchangeGateway.ProtectionOrderSnapshot actual = gateway.queryProtectionOrder(credential, order.getExchangeOrderId(), order.getClientOrderId(), order.getSymbol(), order.getCreatedAtEpochMillis());
        if (queryTimes != null) {
            queryTimes[0] += (System.nanoTime() - startedAt) / 1_000_000L;
        }
        if (actual == null || actual.actualOrderId() == null || actual.actualOrderId() <= 0) {
            return actual;
        }
        startedAt = System.nanoTime();
        ExchangeGateway.OrderSnapshot child = gateway.queryOrder(credential, order.getSymbol(), actual.actualOrderId(), null);
        if (queryTimes != null) {
            queryTimes[1] += (System.nanoTime() - startedAt) / 1_000_000L;
        }
        if (child != null && protectionJournal != null
            && !protectionJournal.bindChild(credential, order, actual, child,
                priorProtectionExecuted(order.getCredentialId(), order, actual.createTime()))) {
            throw new IllegalStateException("保护子订单已核实，但无法可靠绑定到唯一策略持仓周期，保持恢复阻断");
        }
        if (child == null || child.executedQuantity() == null || !Set.of("FILLED", "CANCELED", "EXPIRED", "REJECTED").contains(child.status())) {
            throw new ProtectionExecutionPendingException();
        }
        return new ExchangeGateway.ProtectionOrderSnapshot(actual.symbol(), actual.algoId(), actual.clientAlgoId(), "FINISHED", actual.side(), actual.positionSide(),
            actual.type(), actual.quantity(), actual.triggerPrice(), actual.updateTime(), child.executedQuantity(), actual.reduceOnly(), actual.closePosition(),
            actual.actualOrderId(), child.averagePrice(), actual.createTime(), actual.triggerTime());
    }

    /**
     * 根据账户持仓模式映射交易所 positionSide。
     */
    private String resolveExchangePositionSide(ExchangeGateway.Credential credential, String localDirection) {
        if ("PAPER".equalsIgnoreCase(credential.runMode())) {
            return localDirection;
        }
        return gateway.queryPositionMode(credential).hedgeMode() ? localDirection : "BOTH";
    }

    /**
     * 判断指定策略保护是否仍真实存在于交易所。PAPER 返回 false，确保本地撮合/退出逻辑照常执行。
     */
    public boolean isStrategyProtectionWorking(Long credentialId, QuantPosition position, String protectionType, boolean live) {
        if (!live || position == null || position.getId() == null || protectionType == null || protectionType.isBlank()) {
            return false;
        }
        QuantProtectionOrder local = findActive(credentialId, position, protectionType);
        if (local == null) {
            return false;
        }
        try {
            return confirmOnExchange(credentialId, local, false);
        } catch (ProtectionExecutionPendingException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            // 无法确认时交由本地退出流程刷新持仓，再决定是否减仓。
            return false;
        }
    }

    /**
     * 判断固定硬止损是否处于有效状态。
     */
    public boolean isHardStopWorking(Long credentialId, QuantPosition position) {
        if (position == null || position.getId() == null) {
            return false;
        }
        return isStrategyProtectionWorking(credentialId, position, "HARD_STOP", true);
    }

    /**
     * 部分减仓 fallback 前必须确认对应条件单已撤销，避免双重首止盈。
     */
    public boolean cancelStrategyProtection(Long credentialId, QuantPosition position, String type) {
        QuantProtectionOrder local =
            mapper.selectOne(new LambdaQueryWrapper<QuantProtectionOrder>().eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionId,
                position.getId()).eq(QuantProtectionOrder::getProtectionType, type).orderByDesc(QuantProtectionOrder::getId).last("LIMIT 1"));
        if (local == null) {
            return true;
        }
        // Cancel + exact terminal proof + durable state update execute under one dispatch ticket.
        return cancelOne(credentialId, local, true, true);
    }

    /**
     * 精确读取本周期全部首止盈订单的成交量；重挂后的成交也保留，人工减仓不计入。
     */
    public BigDecimal firstTakeProfitExecutedQuantity(Long credentialId, QuantPosition position) {
        return firstProfitFacts(credentialId, position).executed();
    }

    private record FirstProfitFacts(BigDecimal executed, boolean working, Map<Long, ExchangeGateway.ProtectionOrderSnapshot> workingOrders) { }

    private record FirstProfitQueryKey(Long credentialId, Long positionId, String positionCycleKey) { }

    private FirstProfitFacts firstProfitFacts(Long credentialId, QuantPosition position) {
        FirstProfitQueryKey key = new FirstProfitQueryKey(credentialId, position.getId(), position.getProtectionCycleKey());
        var pending = new java.util.concurrent.CompletableFuture<FirstProfitFacts>();
        var running = firstProfitQueries.putIfAbsent(key, pending);
        if (running != null) {
            try {
                return running.join();
            } catch (java.util.concurrent.CompletionException ex) {
                if (ex.getCause() instanceof RuntimeException failure) {
                    throw failure;
                }
                if (ex.getCause() instanceof Error failure) {
                    throw failure;
                }
                throw ex;
            }
        }
        try {
            FirstProfitFacts facts = loadFirstProfitFacts(credentialId, position);
            pending.complete(facts);
            return facts;
        } catch (RuntimeException | Error ex) {
            pending.completeExceptionally(ex);
            throw ex;
        } finally {
            firstProfitQueries.remove(key, pending);
        }
    }

    private FirstProfitFacts loadFirstProfitFacts(Long credentialId, QuantPosition position) {
        long totalStartedAt = System.nanoTime();
        long phaseStartedAt = System.nanoTime();
        List<QuantProtectionOrder> orders =
            mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>().eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionId,
                position.getId()).eq(QuantProtectionOrder::getPositionCycleKey, position.getProtectionCycleKey()).eq(QuantProtectionOrder::getProtectionType, "FIRST_TP"));
        long dbQueryMs = (System.nanoTime() - phaseStartedAt) / 1_000_000L;
        phaseStartedAt = System.nanoTime();
        ExchangeGateway.Credential credential = executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId));
        long credentialMs = (System.nanoTime() - phaseStartedAt) / 1_000_000L;
        long algoQueryMs = 0L;
        long childQueryMs = 0L;
        long dbUpdateMs = 0L;
        int queriedOrderCount = 0;
        BigDecimal total = BigDecimal.ZERO;
        boolean working = false;
        Map<Long, ExchangeGateway.ProtectionOrderSnapshot> workingOrders = new HashMap<>();
        for (QuantProtectionOrder order : orders) {
            if ("MISSING".equals(order.getStatus())) {
                total = total.add(order.getExecutedQuantity() == null ? BigDecimal.ZERO : order.getExecutedQuantity());
                continue;
            }
            if (recoverNeverSentIntent(credentialId, order)
                || Set.of("NOT_SENT", "REJECTED").contains(order.getStatus()) && order.getExchangeOrderId() == null
                    && (order.getExecutedQuantity() == null || order.getExecutedQuantity().signum() == 0)) {
                continue;
            }
            long[] queryTimes = new long[2];
            phaseStartedAt = System.nanoTime();
            ExchangeGateway.ProtectionOrderSnapshot actual;
            try {
                actual = readProtectionSnapshot(credential, order, queryTimes);
            } catch (org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException absent) {
                String activeTicket = requireLiveDispatcher().activeProtectionTicket(
                    credentialId, order.getSymbol(), order.getClientOrderId(), "PROTECT_CREATE");
                if (activeTicket != null) {
                    throw new ProtectionExecutionPendingException("首止盈订单历史未命中，但原创建派发票据仍未决，保留原意图等待对账");
                }
                BigDecimal executed = order.getExecutedQuantity() == null ? BigDecimal.ZERO : order.getExecutedQuantity();
                QuantProtectionOrder missing = new QuantProtectionOrder();
                missing.setStatus("MISSING");
                phaseStartedAt = System.nanoTime();
                if (updateMutableProtection(order, missing) != 1) {
                    throw new IllegalStateException("首止盈订单缺失状态已被并发更新，禁止重建目标");
                }
                order.setStatus("MISSING");
                dbUpdateMs += (System.nanoTime() - phaseStartedAt) / 1_000_000L;
                queriedOrderCount++;
                total = total.add(executed);
                if (targetLease.get() != null) {
                    targetLease.get().terminal(order);
                }
                continue;
            }
            long orderQueryMs = (System.nanoTime() - phaseStartedAt) / 1_000_000L;
            algoQueryMs += queryTimes[0];
            childQueryMs += queryTimes[1];
            queriedOrderCount++;
            if (orderQueryMs >= 500L) {
                log.warn("首次止盈保护单核查耗时偏高 credentialId={} symbol={} positionId={} clientAlgoId={} localStatus={} exchangeStatus={} totalQueryMs={} algoQueryMs={} childQueryMs={} hasChildOrder={}",
                    credentialId, order.getSymbol(), position.getId(), order.getClientOrderId(), order.getStatus(), actual == null ? null : actual.status(),
                    orderQueryMs, queryTimes[0], queryTimes[1], actual != null && actual.actualOrderId() != null);
            }
            if (actual == null || Set.of("TRIGGERING", "TRIGGERED").contains(actual.status())) {
                throw new ProtectionExecutionPendingException();
            }
            if (actual.executedQuantity() == null && !Set.of("NEW", "WORKING", "ACCEPTED").contains(actual.status())) {
                throw new ProtectionExecutionPendingException();
            }
            boolean identityMatches = Objects.equals(order.getSymbol(), actual.symbol())
                && Objects.equals(order.getClientOrderId(), actual.clientAlgoId())
                && actual.algoId() != null && actual.algoId() > 0
                && (order.getExchangeOrderId() == null || order.getExchangeOrderId().equals(actual.algoId()));
            boolean parametersMatch = sameTarget(order, actual.type(), actual.quantity(), actual.triggerPrice())
                && ("SHORT".equalsIgnoreCase(order.getPositionSide()) ? "BUY" : "SELL").equalsIgnoreCase(actual.side())
                && matchesProtectionExecutionMode(actual.positionSide(), order.getPositionSide(), actual.reduceOnly())
                && Boolean.FALSE.equals(actual.closePosition());
            if (!identityMatches || !parametersMatch) {
                throw new IllegalStateException("首平精确查询与持久化身份或参数冲突"
                    + " localOrderId=" + order.getId()
                    + " localClientAlgoId=" + order.getClientOrderId()
                    + " localExchangeAlgoId=" + order.getExchangeOrderId()
                    + " exchangeAlgoId=" + actual.algoId()
                    + " localSymbol=" + order.getSymbol()
                    + " exchangeSymbol=" + actual.symbol()
                    + " localType=" + order.getOrderType()
                    + " exchangeType=" + actual.type()
                    + " localQuantity=" + order.getQuantity()
                    + " exchangeQuantity=" + actual.quantity()
                    + " localTriggerPrice=" + order.getStopPrice()
                    + " exchangeTriggerPrice=" + actual.triggerPrice()
                    + " localPositionSide=" + order.getPositionSide()
                    + " exchangePositionSide=" + actual.positionSide()
                    + " exchangeSide=" + actual.side()
                    + " exchangeReduceOnly=" + actual.reduceOnly()
                    + " exchangeClosePosition=" + actual.closePosition());
            }
            boolean active = Set.of("NEW", "WORKING", "ACCEPTED").contains(actual.status());
            if (!active && (!Set.of("FINISHED", "CANCELED", "EXPIRED", "REJECTED").contains(actual.status())
                || actual.executedQuantity() == null && !"REJECTED".equals(actual.status()))) {
                throw new ProtectionExecutionPendingException();
            }
            working |= active;
            if (active && order.getId() != null) {
                workingOrders.put(order.getId(), actual);
            }
            BigDecimal executed = actual.executedQuantity() == null ? BigDecimal.ZERO : actual.executedQuantity();
            BigDecimal confirmedExecuted = executed.max(order.getExecutedQuantity() == null ? BigDecimal.ZERO : order.getExecutedQuantity());
            QuantProtectionOrder confirmed = new QuantProtectionOrder();
            confirmed.setExecutedQuantity(confirmedExecuted);
            confirmed.setStatus(active ? "WORKING" : actual.status());
            phaseStartedAt = System.nanoTime();
            if (updateMutableProtection(order, confirmed) != 1) {
                throw new IllegalStateException("首平成交事实状态已被并发更新，禁止重建目标");
            }
            order.setExecutedQuantity(confirmedExecuted);
            order.setStatus(confirmed.getStatus());
            dbUpdateMs += (System.nanoTime() - phaseStartedAt) / 1_000_000L;
            total = total.add(order.getExecutedQuantity());
        }
        long totalMs = (System.nanoTime() - totalStartedAt) / 1_000_000L;
        if (totalMs >= 500L) {
            log.warn("首次止盈核查阶段耗时偏高 credentialId={} symbol={} positionId={} firstTpOrderCount={} queriedOrderCount={} dbQueryMs={} credentialMs={} algoQueryMs={} childQueryMs={} dbUpdateMs={} totalMs={} executedQuantity={} working={}",
                credentialId, position.getSymbol(), position.getId(), orders.size(), queriedOrderCount, dbQueryMs, credentialMs,
                algoQueryMs, childQueryMs, dbUpdateMs, totalMs, total, working);
        }
        return new FirstProfitFacts(total, working, Map.copyOf(workingOrders));
    }

    /**
     * 本地兜底前停止本周期本系统所有条件单，精确终态确认后才允许刷新持仓并补平。
     */
    public boolean quiesceCycleProtections(Long credentialId, QuantPosition position) {
        List<String> statuses = new java.util.ArrayList<>(ACTIVE_STATUSES);
        statuses.addAll(List.of("FINISHED", "MISSING", "TRIGGERING", "TRIGGERED", "PARTIALLY_FILLED", "FILLED"));
        List<QuantProtectionOrder> orders =
            mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>().eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionId,
                position.getId()).eq(QuantProtectionOrder::getPositionCycleKey, position.getProtectionCycleKey()).in(QuantProtectionOrder::getProtectionType, "HARD_STOP",
                "LOCAL_STOP", "SYMBOL_STOP", "FIRST_TP", "STEP_TP").in(QuantProtectionOrder::getStatus, statuses));
        for (QuantProtectionOrder order : orders) {
            if (!cancelOne(credentialId, order, true, false)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 首止盈只由该持仓关联条件单的真实成交事实确认，不以普通减仓推断。
     */
    public boolean isFirstTakeProfitFilled(Long credentialId, QuantPosition position, BigDecimal initialQuantity) {
        QuantProtectionOrder local =
            mapper.selectOne(new LambdaQueryWrapper<QuantProtectionOrder>().eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionId,
                position.getId()).eq(QuantProtectionOrder::getProtectionType, "FIRST_TP").orderByDesc(QuantProtectionOrder::getId).last("LIMIT 1"));
        if (local == null) {
            return false;
        }
        ExchangeGateway.Credential credential = executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId));
        ExchangeGateway.ProtectionOrderSnapshot actual;
        try {
            actual = readProtectionSnapshot(credential, local);
        } catch (org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException absent) {
            // 不存在不是成交证明；提交结果未知的原意图仍交由保护恢复流程精确处理。
            return false;
        }
        if (actual == null) {
            return false;
        }
        if (decisionLogs != null) {
            decisionLogs.protection(credentialId, local, actual);
        }
        if ("FINISHED".equalsIgnoreCase(actual.status()) && actual.executedQuantity() != null && actual.executedQuantity().signum() > 0 && local.getQuantity() != null && actual.executedQuantity().compareTo(local.getQuantity()) >= 0 && initialQuantity != null && position.getQuantity() != null && position.getQuantity().compareTo(initialQuantity.subtract(actual.executedQuantity()).max(BigDecimal.ZERO)) <= 0) {
            QuantProtectionOrder finished = new QuantProtectionOrder();
            finished.setStatus("FINISHED");
            finished.setExecutedQuantity(actual.executedQuantity().max(
                local.getExecutedQuantity() == null ? BigDecimal.ZERO : local.getExecutedQuantity()));
            if (updateMutableProtection(local, finished) != 1) {
                return false;
            }
            local.setStatus("FINISHED");
            local.setExecutedQuantity(finished.getExecutedQuantity());
            return true;
        }
        return false;
    }

    /**
     * 撤销指定持仓的全部活动保护单。
     */
    public boolean cancelActiveProtectionOrders(Long credentialId, Long positionId, boolean live) {
        return cancelActiveProtectionOrders(credentialId, positionId, null, live);
    }

    /**
     * 同步处理账户级保护单对账事件，保持原有数量协调执行时序。
     */
    @EventListener
    public void onProtectionSystemStopReconcile(ProtectionSystemStopReconcileEvent event) {
        reconcileUnownedSystemStopQuantities(
            event.credentialId(), event.credential(), event.symbol(), event.snapshots());
    }

    /**
     * 对账修复未绑定策略周期的系统整仓止损单数量。
     *
     * 只处理带本系统 QHARD/QSTOP/QSYM 前缀、且精确关联到当前持仓行的 STOP_MARKET；
     * 分批止盈 QFTP、人工条件单、策略周期已归属订单均不在此路径处理。
     */
    public int reconcileUnownedSystemStopQuantities(Long credentialId, ExchangeGateway.Credential credential,
                                                     String symbol, List<ExchangeGateway.ProtectionOrderSnapshot> snapshots) {
        if (credentialId == null || credential == null || symbol == null || symbol.isBlank()
            || snapshots == null || "PAPER".equalsIgnoreCase(credential.runMode())) {
            return 0;
        }
        if (positionMapper == null) {
            throw new IllegalStateException("保护单数量协调缺少持仓 Mapper");
        }
        int replaced = 0;
        for (ExchangeGateway.ProtectionOrderSnapshot listed : snapshots) {
            String prefix = systemStopPrefix(listed == null ? null : listed.clientAlgoId());
            if (prefix == null || !symbol.equalsIgnoreCase(listed.symbol())
                || !Set.of("NEW", "WORKING", "ACCEPTED").contains(Objects.toString(listed.status(), "").toUpperCase(java.util.Locale.ROOT))
                || !"STOP_MARKET".equalsIgnoreCase(listed.type())
                || listed.workingType() == null
                || !Set.of("MARK_PRICE", "CONTRACT_PRICE").contains(listed.workingType().toUpperCase(java.util.Locale.ROOT))
                || listed.positionSide() == null
                || !Set.of("LONG", "SHORT").contains(listed.positionSide().toUpperCase(java.util.Locale.ROOT))
                || !Boolean.FALSE.equals(listed.closePosition())) {
                continue;
            }
            String positionSide = listed.positionSide().toUpperCase(java.util.Locale.ROOT);
            String expectedOrderSide = "SHORT".equals(positionSide) ? "BUY" : "SELL";
            if (!expectedOrderSide.equalsIgnoreCase(listed.side())) {
                continue;
            }
            QuantProtectionOrder old = mapper.selectOne(new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getCredentialId, credentialId)
                .eq(QuantProtectionOrder::getSymbol, symbol)
                .eq(QuantProtectionOrder::getClientOrderId, listed.clientAlgoId()));
            if (old == null || old.getId() == null || old.getPositionId() == null
                || !"EXCHANGE_CONDITIONAL".equals(old.getProtectionType())
                || old.getStrategyId() != null || old.getStrategyInstanceId() != null || old.getPositionCycleKey() != null
                || !positionSide.equalsIgnoreCase(old.getPositionSide())
                || !Objects.equals(old.getExchangeOrderId(), listed.algoId())
                || old.getWorkingType() == null || !old.getWorkingType().equalsIgnoreCase(listed.workingType())) {
                continue;
            }
            QuantPosition position = positionMapper.selectById(old.getPositionId());
            if (position == null || !Objects.equals(position.getId(), old.getPositionId())
                || !Objects.equals(position.getCredentialId(), credentialId)
                || !symbol.equalsIgnoreCase(position.getSymbol())
                || !positionSide.equalsIgnoreCase(position.getPositionSide())
                || !validPosition(position)) {
                continue;
            }
            if (!matchesProtectionIdentity(old, listed)) {
                continue;
            }

            ExchangeGateway.ProtectionOrderSnapshot exact = gateway.queryProtectionOrder(
                credential, old.getExchangeOrderId(), old.getClientOrderId(), symbol, old.getCreatedAtEpochMillis());
            if (exact == null || !Set.of("NEW", "WORKING", "ACCEPTED").contains(
                    Objects.toString(exact.status(), "").toUpperCase(java.util.Locale.ROOT))
                || exact.actualOrderId() != null
                || exact.executedQuantity() != null && exact.executedQuantity().signum() != 0
                || !matchesProtectionIdentity(old, exact)
                || exact.workingType() == null || !old.getWorkingType().equalsIgnoreCase(exact.workingType())) {
                continue;
            }

            BigDecimal exchangeQuantity = normalizeQuantity(credentialId, symbol, queryVerifiedPositionQuantity(credentialId, position), true);
            if (exchangeQuantity.signum() <= 0 || old.getQuantity() == null || old.getQuantity().compareTo(exchangeQuantity) == 0) {
                continue;
            }
            if (hasUnresolvedProtectionDispatches(credentialId, symbol)) {
                log.warn("系统整仓止损数量不匹配，但账户交易对仍有未决保护派发，暂不替换 credentialId={} symbol={} positionId={} clientAlgoId={}",
                    credentialId, symbol, position.getId(), old.getClientOrderId());
                continue;
            }

            LiveOrderDispatcher dispatcher = requireLiveDispatcher();
            LiveOrderDispatcher.EntryProtectionCleanupLease replacementLease =
                dispatcher.tryAcquireEntryProtectionCleanup(credentialId, symbol);
            if (replacementLease == null) {
                log.info("系统止损替换等待账户交易对派发门禁 credentialId={} symbol={} positionId={}",
                    credentialId, symbol, position.getId());
                continue;
            }
            try (replacementLease) {
                try (LiveOrderDispatcher.EntryProtectionCleanupScope ignored =
                         replacementLease.activateForProtectionReplacement()) {
                    replacementLease.check();
                    ExchangeGateway.ProtectionOrderSnapshot lockedOld = gateway.queryProtectionOrder(
                        credential, old.getExchangeOrderId(), old.getClientOrderId(), symbol, old.getCreatedAtEpochMillis());
                    if (lockedOld == null
                        || !Set.of("NEW", "WORKING", "ACCEPTED").contains(
                            Objects.toString(lockedOld.status(), "").toUpperCase(java.util.Locale.ROOT))
                        || lockedOld.actualOrderId() != null
                        || lockedOld.executedQuantity() != null && lockedOld.executedQuantity().signum() != 0
                        || !matchesProtectionIdentity(old, lockedOld)
                        || lockedOld.workingType() == null || !old.getWorkingType().equalsIgnoreCase(lockedOld.workingType())) {
                        continue;
                    }
                    BigDecimal lockedQuantity = normalizeQuantity(credentialId, symbol,
                        queryVerifiedPositionQuantity(credentialId, position), true);
                    if (lockedQuantity.signum() <= 0 || lockedQuantity.compareTo(exchangeQuantity) != 0) {
                        continue;
                    }
                    replacementLease.check();
                String replacementClientId = prefix + java.util.UUID.nameUUIDFromBytes(
                    (old.getClientOrderId() + ":" + exchangeQuantity.toPlainString() + ":" + old.getStopPrice().toPlainString()
                        + ":" + old.getWorkingType()).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                    .toString().replace("-", "").substring(0, 28);
                QuantProtectionOrder replacement = mapper.selectOne(new LambdaQueryWrapper<QuantProtectionOrder>()
                    .eq(QuantProtectionOrder::getCredentialId, credentialId)
                    .eq(QuantProtectionOrder::getSymbol, symbol)
                    .eq(QuantProtectionOrder::getClientOrderId, replacementClientId));
                if (replacement == null) {
                    replacement = new QuantProtectionOrder();
                    replacement.setCredentialId(credentialId);
                    replacement.setPositionId(position.getId());
                    replacement.setSymbol(symbol);
                    replacement.setPositionSide(positionSide);
                    replacement.setClientOrderId(replacementClientId);
                    replacement.setProtectionType("EXCHANGE_CONDITIONAL");
                    replacement.setOrderType(old.getOrderType());
                    replacement.setWorkingType(old.getWorkingType());
                    replacement.setQuantity(exchangeQuantity);
                    replacement.setStopPrice(old.getStopPrice());
                    replacement.setStepIndex(old.getStepIndex());
                    replacement.setExecutedQuantity(BigDecimal.ZERO);
                    replacement.setCreatedAtEpochMillis(System.currentTimeMillis());
                    replacement.setStatus("PREPARED");
                    if (mapper.insert(replacement) != 1 || replacement.getId() == null) {
                        throw new IllegalStateException("系统止损替换意图未能可靠持久化");
                    }
                    try {
                        ExchangeGateway.ProtectionOrderResult result = submitProtected(credentialId, replacement,
                            new ExchangeGateway.ProtectionOrderRequest(credential, symbol, expectedOrderSide, positionSide,
                                replacement.getOrderType(), exchangeQuantity, replacement.getStopPrice(), replacementClientId, true,
                                replacement.getWorkingType()));
                        // submitProtected() persists the exchange ID with the DISPATCHING fence.
                    } catch (RuntimeException failure) {
                        String failureStatus = protectionFailureStatus(failure);
                        QuantProtectionOrder failed = new QuantProtectionOrder();
                        failed.setStatus(failureStatus);
                        mapper.update(failed, new LambdaQueryWrapper<QuantProtectionOrder>()
                            .eq(QuantProtectionOrder::getId, replacement.getId())
                            .in(QuantProtectionOrder::getStatus, "PREPARED", "DISPATCHING", "PENDING", "UNKNOWN"));
                        replacement.setStatus(failureStatus);
                        throw failure;
                    }
                } else if (!"WORKING".equalsIgnoreCase(replacement.getStatus())) {
                    if (!ACTIVE_STATUSES.contains(Objects.toString(replacement.getStatus(), "").toUpperCase(java.util.Locale.ROOT))
                        || !confirmOnExchange(credentialId, replacement, false)) {
                        continue;
                    }
                }
    
                if (!confirmOnExchange(credentialId, replacement, false)) {
                    continue;
                }
                BigDecimal quantityBeforeCancel = normalizeQuantity(credentialId, symbol, queryVerifiedPositionQuantity(credentialId, position), true);
                if (quantityBeforeCancel.compareTo(exchangeQuantity) != 0) {
                    log.warn("系统止损替换期间交易所持仓数量发生变化，保留旧保护等待下一轮协调 credentialId={} symbol={} positionId={} expectedQuantity={} actualQuantity={}",
                        credentialId, symbol, position.getId(), exchangeQuantity, quantityBeforeCancel);
                    continue;
                }
                if (!cancelProtected(credentialId, old, true, Set.of("CANCELED", "EXPIRED", "REJECTED"), true)) {
                    log.warn("系统止损新单已确认但旧单尚未确认撤销，保留两张订单等待恢复 credentialId={} symbol={} oldClientAlgoId={} newClientAlgoId={}",
                        credentialId, symbol, old.getClientOrderId(), replacementClientId);
                    continue;
                }
                BigDecimal quantityAfterCancel = normalizeQuantity(credentialId, symbol, queryVerifiedPositionQuantity(credentialId, position), true);
                if (quantityAfterCancel.compareTo(exchangeQuantity) != 0) {
                    log.warn("系统止损旧单撤销后持仓数量再次变化，等待下一轮保护协调 credentialId={} symbol={} positionId={} protectedQuantity={} actualQuantity={}",
                        credentialId, symbol, position.getId(), exchangeQuantity, quantityAfterCancel);
                    continue;
                }
                replaced++;
                log.warn("系统整仓止损已按交易所剩余持仓替换 credentialId={} symbol={} positionId={} positionSide={} oldQuantity={} newQuantity={} oldClientAlgoId={} newClientAlgoId={}",
                    credentialId, symbol, position.getId(), positionSide, old.getQuantity(), exchangeQuantity, old.getClientOrderId(), replacementClientId);
                    replacementLease.check();
                    replacementLease.complete();
                }
            }
        }
        return replaced;
    }

    private static String systemStopPrefix(String clientId) {
        if (clientId == null) {
            return null;
        }
        return List.of("QHARD_", "QSTOP_", "QSYM_").stream().filter(clientId::startsWith).findFirst().orElse(null);
    }

    /**
     * 撤销指定持仓周期仍有效的保护订单，并返回是否全部确认撤销。
     */
    public boolean cancelActiveProtectionOrders(Long credentialId, Long positionId, String cycleKey, boolean live) {
        if (credentialId == null || positionId == null) {
            return true;
        }
        var query = new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId)
            .eq(QuantProtectionOrder::getPositionId, positionId);
        if (cycleKey != null) {
            query.and(scope -> scope.eq(QuantProtectionOrder::getPositionCycleKey, cycleKey)
                .or().eq(QuantProtectionOrder::getProtectionType, "EXCHANGE_CONDITIONAL")
                    .isNull(QuantProtectionOrder::getPositionCycleKey));
        }
        List<QuantProtectionOrder> orders = mapper.selectList(query
            .in(QuantProtectionOrder::getProtectionType, "HARD_STOP", "LOCAL_STOP",
                "SYMBOL_STOP", "FIRST_TP", "STEP_TP", "EXCHANGE_CONDITIONAL")
            .and(status -> status.in(QuantProtectionOrder::getStatus, ACTIVE_STATUSES).or().eq(QuantProtectionOrder::getStatus, "MISSING")));
        for (QuantProtectionOrder order : orders) {
            boolean canceled = "EXCHANGE_CONDITIONAL".equalsIgnoreCase(order.getProtectionType())
                ? order.getPositionCycleKey() == null
                    ? cancelProtected(credentialId, order, live, Set.of("CANCELED", "EXPIRED", "REJECTED"), true)
                    : cancelOne(credentialId, order, live, true)
                : cancelOne(credentialId, order, live);
            if (!canceled) {
                log.warn("已平仓周期保护委托尚未确认撤销，保持恢复阻断 credentialId={} positionId={} cycleKey={} protectionId={} clientAlgoId={} status={}",
                    credentialId, positionId, cycleKey, order.getId(), order.getClientOrderId(), order.getStatus());
                return false;
            }
        }
        if (live) {
            QuantPosition target = positionMapper == null ? null : positionMapper.selectById(positionId);
            if (target == null || !credentialId.equals(target.getCredentialId())
                || target.getSymbol() == null || target.getSymbol().isBlank()
                || !Set.of("LONG", "SHORT").contains(Objects.toString(target.getPositionSide(), "").toUpperCase(java.util.Locale.ROOT))) {
                return false;
            }
            var credential = executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId));
            List<ExchangeGateway.ProtectionOrderSnapshot> remaining = gateway.queryProtectionOrders(credential, target.getSymbol());
            if (remaining == null) {
                return false;
            }
            String targetSide = target.getPositionSide().toUpperCase(java.util.Locale.ROOT);
            for (ExchangeGateway.ProtectionOrderSnapshot actual : remaining) {
                if (actual == null || actual.symbol() == null || !target.getSymbol().equalsIgnoreCase(actual.symbol())) {
                    return false;
                }
                boolean matchesLocal = orders.stream().anyMatch(order ->
                    actual.clientAlgoId() != null && actual.clientAlgoId().equals(order.getClientOrderId())
                        || actual.algoId() != null && actual.algoId().equals(order.getExchangeOrderId()));
                boolean systemOwned = systemProtectionId(actual.clientAlgoId());
                String actualSide = Objects.toString(actual.positionSide(), "").toUpperCase(java.util.Locale.ROOT);
                boolean sameSide = targetSide.equals(actualSide);
                boolean ambiguousSide = actualSide.isEmpty() || "BOTH".equals(actualSide);
                if (matchesLocal || systemOwned && (sameSide || ambiguousSide)) {
                    log.warn("已平仓周期在交易所仍发现未清理保护委托，保持恢复阻断 credentialId={} positionId={} cycleKey={} symbol={} targetSide={} clientAlgoId={} algoId={} exchangeSide={}",
                        credentialId, positionId, cycleKey, target.getSymbol(), targetSide,
                        actual.clientAlgoId(), actual.algoId(), actual.positionSide());
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 在交易所已确认指定交易对空仓后，撤销该交易对所有遗留保护单。
     * 用于旧状态缺少 positionId 的恢复场景；限定 credential + symbol，避免影响其他交易对。
     */
    public boolean cancelActiveProtectionOrdersForSymbol(Long credentialId, String symbol, boolean live) {
        if (credentialId == null || symbol == null || symbol.isBlank()) {
            return false;
        }
        List<QuantProtectionOrder> orders = mapper.selectList(
            new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getCredentialId, credentialId)
                .eq(QuantProtectionOrder::getSymbol, symbol)
                .in(QuantProtectionOrder::getProtectionType, "HARD_STOP", "LOCAL_STOP", "SYMBOL_STOP", "FIRST_TP", "STEP_TP",
                    "EXCHANGE_CONDITIONAL")
                .and(query -> query.in(QuantProtectionOrder::getStatus, ACTIVE_STATUSES).or().eq(QuantProtectionOrder::getStatus, "MISSING")));
        if (live) {
            var credential = executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId));
            List<ExchangeGateway.ProtectionOrderSnapshot> active = gateway.queryProtectionOrders(credential, symbol);
            if (active == null) {
                return false;
            }
            for (ExchangeGateway.ProtectionOrderSnapshot actual : active) {
                if (actual == null || actual.symbol() == null || !symbol.equalsIgnoreCase(actual.symbol())) {
                    return false;
                }
                List<QuantProtectionOrder> matches = orders.stream().filter(order ->
                    actual.clientAlgoId() != null && actual.clientAlgoId().equals(order.getClientOrderId())
                        || actual.algoId() != null && actual.algoId().equals(order.getExchangeOrderId())).toList();
                if (matches.isEmpty()) {
                    if (systemProtectionId(actual.clientAlgoId())) {
                        log.warn("交易对级保护清理发现未登记系统条件单，保持恢复阻断 credentialId={} symbol={} clientAlgoId={} algoId={}",
                            credentialId, symbol, actual.clientAlgoId(), actual.algoId());
                        return false;
                    }
                    continue;
                }
                QuantProtectionOrder matched = matches.getFirst();
                if (matches.size() != 1 || !"EXCHANGE_CONDITIONAL".equalsIgnoreCase(matched.getProtectionType())
                    || "NOT_SENT".equals(matched.getStatus())
                    || !Objects.equals(matched.getClientOrderId(), actual.clientAlgoId())
                    || matched.getExchangeOrderId() != null && !matched.getExchangeOrderId().equals(actual.algoId())) {
                    return false;
                }
            }
        }
        for (QuantProtectionOrder order : orders) {
            if ((ACTIVE_STATUSES.contains(order.getStatus()) || "MISSING".equals(order.getStatus()))
                && !cancelOne(credentialId, order, live)) {
                return false;
            }
        }
        if (live) {
            List<ExchangeGateway.ProtectionOrderSnapshot> remaining = gateway.queryProtectionOrders(
                executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId)), symbol);
            if (remaining == null || remaining.stream().anyMatch(actual -> actual == null || actual.symbol() == null
                || !symbol.equalsIgnoreCase(actual.symbol()) || systemProtectionId(actual.clientAlgoId()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 开仓前的空仓清理屏障。网络调用由运行时恢复线程执行；列表缺单不作为撤单终态证明，
     * 手工委托不撤，带本系统前缀但缺少账本归属的委托阻断开仓并等待核查。
     */
    public boolean prepareEntryProtectionCleanup(Long credentialId, String symbol, boolean live) {
        LiveOrderDispatcher.EntryProtectionCleanupLease cleanupLease = null;
        LiveOrderDispatcher.EntryProtectionCleanupScope cleanupScope = null;
        long totalStartedAt = System.nanoTime();
        long phaseStartedAt = totalStartedAt;
        long preflightMs = 0L;
        long dispatchRecoveryMs = 0L;
        long localReadMs = 0L;
        long initialAlgoQueryMs = 0L;
        long exchangeCancellationMs = 0L;
        long localCancellationMs = 0L;
        long finalFlatCheckMs = 0L;
        long finalDispatchCheckMs = 0L;
        long finalAlgoQueryMs = 0L;
        int localProtectionCount = 0;
        int exchangeProtectionCount = 0;
        int canceledProtectionCount = 0;
        String stage = "LOAD_CREDENTIAL";
        try {
            var credential = executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId));
            validateProtectionMode(credential, live);
            if (live) {
                stage = "INITIAL_FLAT_AND_IDLE_CHECK";
                phaseStartedAt = System.nanoTime();
                boolean initiallyFlatAndIdle = exchangeFlatAndIdle(credential, symbol);
                preflightMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
                if (!initiallyFlatAndIdle) {
                    return false;
                }
                stage = "RECOVER_DISPATCH";
                phaseStartedAt = System.nanoTime();
                boolean dispatchRecovered = recoverDispatchBeforeStrategyStart(credentialId, symbol);
                dispatchRecoveryMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
                if (!dispatchRecovered) {
                    return false;
                }
                stage = "ACQUIRE_ENTRY_PROTECTION_CLEANUP_GATE";
                cleanupLease = requireLiveDispatcher().tryAcquireEntryProtectionCleanup(credentialId, symbol);
                if (cleanupLease == null) {
                    return false;
                }
                cleanupScope = cleanupLease.activate();
                stage = "RECHECK_FLAT_AND_IDLE_AFTER_GATE";
                phaseStartedAt = System.nanoTime();
                boolean flatAndIdleAfterGate = exchangeFlatAndIdle(credential, symbol);
                finalFlatCheckMs += java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
                if (!flatAndIdleAfterGate) {
                    return false;
                }
            }
            stage = "LOAD_LOCAL_PROTECTIONS";
            phaseStartedAt = System.nanoTime();
            var locals = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getSymbol, symbol)).stream()
                .filter(local -> local.getProtectionType() != null && (STOP_PROTECTION_TYPES.contains(local.getProtectionType()) || "FIRST_TP".equals(local.getProtectionType()))).toList();
            localReadMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            localProtectionCount = locals.size();
            if (live) {
                stage = "QUERY_ACTIVE_PROTECTIONS";
                phaseStartedAt = System.nanoTime();
                var active = gateway.queryProtectionOrders(credential, symbol);
                initialAlgoQueryMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
                if (active == null) {
                    return false;
                }
                exchangeProtectionCount = active.size();
                stage = "CANCEL_EXCHANGE_PROTECTIONS";
                phaseStartedAt = System.nanoTime();
                try {
                    for (var actual : active) {
                        if (!symbol.equals(actual.symbol())) {
                            return false;
                        }
                        var matches = locals.stream().filter(local -> actual.clientAlgoId() != null && actual.clientAlgoId().equals(local.getClientOrderId())
                            || actual.algoId() != null && actual.algoId().equals(local.getExchangeOrderId())).toList();
                        if (matches.isEmpty()) {
                            if (systemProtectionId(actual.clientAlgoId())) {
                                return false;
                            }
                            continue;
                        }
                        if (matches.size() != 1 || "NOT_SENT".equals(matches.getFirst().getStatus())
                            || !Objects.equals(matches.getFirst().getClientOrderId(), actual.clientAlgoId())
                            || matches.getFirst().getExchangeOrderId() != null && !matches.getFirst().getExchangeOrderId().equals(actual.algoId())
                            || !cancelOne(credentialId, matches.getFirst(), true)) {
                            return false;
                        }
                        canceledProtectionCount++;
                    }
                } finally {
                    exchangeCancellationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
                }
            }
            stage = "CANCEL_REMAINING_LOCAL_PROTECTIONS";
            phaseStartedAt = System.nanoTime();
            try {
                for (var local : locals) {
                    if (ACTIVE_STATUSES.contains(local.getStatus()) || "MISSING".equals(local.getStatus())) {
                        if (!cancelOne(credentialId, local, live)) {
                            return false;
                        }
                        canceledProtectionCount++;
                    }
                }
            } finally {
                localCancellationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            }
            if (!live) {
                stage = "COMPLETE";
                return true;
            }
            stage = "VERIFY_FINAL_FLAT_AND_IDLE";
            phaseStartedAt = System.nanoTime();
            boolean finallyFlatAndIdle = exchangeFlatAndIdle(credential, symbol);
            finalFlatCheckMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            if (!finallyFlatAndIdle) {
                return false;
            }
            stage = "VERIFY_FINAL_DISPATCH_IDLE";
            phaseStartedAt = System.nanoTime();
            boolean dispatchIdle = requireLiveDispatcher().activeDispatch(credentialId, symbol) == null;
            finalDispatchCheckMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            if (!dispatchIdle) {
                return false;
            }
            stage = "QUERY_FINAL_PROTECTIONS";
            phaseStartedAt = System.nanoTime();
            var remaining = gateway.queryProtectionOrders(credential, symbol);
            finalAlgoQueryMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - phaseStartedAt);
            boolean clean = remaining != null && remaining.stream().allMatch(actual -> symbol.equals(actual.symbol())) && remaining.stream().noneMatch(actual ->
                systemProtectionId(actual.clientAlgoId()) || locals.stream().anyMatch(local ->
                    actual.clientAlgoId() != null && actual.clientAlgoId().equals(local.getClientOrderId())
                        || actual.algoId() != null && actual.algoId().equals(local.getExchangeOrderId())));
            stage = clean ? "COMPLETE" : "FINAL_PROTECTION_REMAINS";
            if (clean && cleanupLease != null) {
                cleanupLease.complete();
            }
            return clean;
        } finally {
            if (cleanupScope != null) {
                cleanupScope.close();
            }
            if (cleanupLease != null) {
                cleanupLease.close();
            }
            long totalMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - totalStartedAt);
            log.info("开仓前保护清理分阶段耗时 credentialId={} symbol={} live={} stage={} preflightMs={} dispatchRecoveryMs={} localReadMs={} initialAlgoQueryMs={} exchangeCancellationMs={} localCancellationMs={} finalFlatCheckMs={} finalDispatchCheckMs={} finalAlgoQueryMs={} localProtectionCount={} exchangeProtectionCount={} canceledProtectionCount={} totalMs={}",
                credentialId, symbol, live, stage, preflightMs, dispatchRecoveryMs, localReadMs, initialAlgoQueryMs, exchangeCancellationMs, localCancellationMs, finalFlatCheckMs,
                finalDispatchCheckMs, finalAlgoQueryMs, localProtectionCount, exchangeProtectionCount, canceledProtectionCount, totalMs);
        }
    }

    /**
     * 持仓与普通委托是两项独立的只读事实，并行读取可避免前后置核验串行等待；
     * 任一查询失败或无法证明空仓/空委托，仍拒绝建立清理证明。
     */
    private boolean exchangeFlatAndIdle(ExchangeGateway.Credential credential, String symbol) {
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var positionsQuery = java.util.concurrent.CompletableFuture.supplyAsync(() -> gateway.queryPositions(credential, symbol), executor);
            var ordersQuery = java.util.concurrent.CompletableFuture.supplyAsync(() -> gateway.queryOrders(credential, symbol), executor);
            var positions = cleanupQueryResult(positionsQuery);
            var orders = cleanupQueryResult(ordersQuery);
            if (positions == null || positions.stream().anyMatch(position -> !symbol.equals(position.symbol())
                || position.quantity() == null || position.quantity().signum() != 0)) {
                return false;
            }
            return orders != null && orders.isEmpty();
        }
    }

    private static <T> T cleanupQueryResult(java.util.concurrent.CompletableFuture<T> query) {
        try {
            return query.join();
        } catch (java.util.concurrent.CompletionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException failure) {
                throw failure;
            }
            if (cause instanceof Error failure) {
                throw failure;
            }
            throw new IllegalStateException("开仓前交易所状态核实失败", cause);
        }
    }

    private boolean systemProtectionId(String clientId) {
        return clientId != null && List.of("QHARD_", "QFTP_", "QSTEP_", "QSTOP_", "QSYM_").stream().anyMatch(clientId::startsWith);
    }

    /**
     * 仅在交易所精确查询及完整历史查询已证明 Algo 不存在时，清理本地陈旧保护意图。
     * 未决创建/撤单票据、已记录子订单或成交量均使该结论失效。
     */
    private boolean markProvenMissingProtection(Long credentialId, QuantProtectionOrder order) {
        if (orderMapper == null || order.getId() == null
            || !ACTIVE_STATUSES.contains(Objects.toString(order.getStatus(), "").toUpperCase(java.util.Locale.ROOT))
                && !"MISSING".equalsIgnoreCase(order.getStatus())
            || order.getExecutedQuantity() != null && order.getExecutedQuantity().signum() > 0) {
            return false;
        }
        LiveOrderDispatcher dispatcher = requireLiveDispatcher();
        if (dispatcher.activeProtectionTicket(credentialId, order.getSymbol(), order.getClientOrderId(), "PROTECT_CREATE") != null
            || dispatcher.activeProtectionTicket(credentialId, order.getSymbol(), order.getClientOrderId(), "PROTECT_CANCEL") != null) {
            return false;
        }
        List<QuantOrder> children = orderMapper.selectList(new LambdaQueryWrapper<QuantOrder>()
            .eq(QuantOrder::getCredentialId, credentialId)
            .eq(QuantOrder::getSymbol, order.getSymbol())
            .likeRight(QuantOrder::getIdempotencyKey, "PROTECTION_CHILD:" + order.getId() + ":"));
        if (children == null || !children.isEmpty()) {
            return false;
        }
        String priorStatus = order.getStatus();
        QuantProtectionOrder update = new QuantProtectionOrder();
        update.setStatus("MISSING");
        update.setExecutedQuantity(BigDecimal.ZERO);
        LambdaQueryWrapper<QuantProtectionOrder> condition = new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getId, order.getId())
            .eq(QuantProtectionOrder::getStatus, priorStatus)
            .and(query -> query.isNull(QuantProtectionOrder::getExecutedQuantity)
                .or().eq(QuantProtectionOrder::getExecutedQuantity, BigDecimal.ZERO));
        if (order.getExchangeOrderId() == null) {
            condition.isNull(QuantProtectionOrder::getExchangeOrderId);
        } else {
            condition.eq(QuantProtectionOrder::getExchangeOrderId, order.getExchangeOrderId());
        }
        if (mapper.update(update, condition) != 1) {
            return false;
        }
        order.setStatus("MISSING");
        order.setExecutedQuantity(BigDecimal.ZERO);
        markTerminalTargetReference(credentialId, order);
        log.warn("交易所完整历史已证明保护 Algo 不存在，清理本地陈旧保护意图 accountId={} symbol={} clientAlgoId={} algoId={}",
            credentialId, order.getSymbol(), order.getClientOrderId(), order.getExchangeOrderId());
        return true;
    }

    /**
     * 本地兜底接管时只撤销本次触发的同类型交易所保护单，其它保护继续保留。
     * 精确核实整个周期的在途条件单与子订单；触发中或结果未知时不允许补平，返回后仍须刷新持仓并由持久化派发门禁提交只减仓订单。
     */
    public boolean prepareLocalExit(Long credentialId, QuantPosition position, String protectionType) {
        if (position == null || position.getId() == null || position.getProtectionCycleKey() == null) {
            return false;
        }
        var credential = executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId));
        var statuses = new java.util.ArrayList<>(ACTIVE_STATUSES);
        statuses.add("FINISHED");
        statuses.add("MISSING");
        var orders = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionId, position.getId())
            .eq(QuantProtectionOrder::getPositionCycleKey, position.getProtectionCycleKey()).in(QuantProtectionOrder::getStatus, statuses));
        try {
            // 先核实所有事实，再停首平；不能先撤单后才发现另一张条件单正在成交。
            for (var order : orders) {
                if (!Objects.equals(credentialId, order.getCredentialId()) || !Objects.equals(position.getId(), order.getPositionId())
                    || !Objects.equals(position.getProtectionCycleKey(), order.getPositionCycleKey())) {
                    return false;
                }
                if (recoverNeverSentIntent(credentialId, order)) {
                    continue;
                }
                ExchangeGateway.ProtectionOrderSnapshot actual;
                try {
                    actual = readProtectionSnapshot(credential, order);
                } catch (org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException absent) {
                    if (!markProvenMissingProtection(credentialId, order)) {
                        return false;
                    }
                    continue;
                }
                if (actual == null || !Objects.equals(order.getSymbol(), actual.symbol()) || !Objects.equals(order.getClientOrderId(), actual.clientAlgoId())
                    || actual.algoId() == null || actual.algoId() <= 0
                    || order.getExchangeOrderId() != null && !order.getExchangeOrderId().equals(actual.algoId())
                    || !sameTarget(order, actual.type(), actual.quantity(), actual.triggerPrice())
                    || !("SHORT".equalsIgnoreCase(order.getPositionSide()) ? "BUY" : "SELL").equalsIgnoreCase(actual.side())
                    || !matchesProtectionExecutionMode(actual.positionSide(), order.getPositionSide(), actual.reduceOnly())
                    || !Boolean.FALSE.equals(actual.closePosition())) {
                    return false;
                }
                if (Set.of("NEW", "WORKING", "ACCEPTED").contains(actual.status())) {
                    if (actual.executedQuantity() != null && actual.executedQuantity().signum() > 0) {
                        return false;
                    }
                    order.setStatus("WORKING");
                } else if (Set.of("FINISHED", "CANCELED", "EXPIRED", "REJECTED").contains(actual.status()) && actual.executedQuantity() != null) {
                    order.setStatus(actual.status());
                    order.setExecutedQuantity(actual.executedQuantity().max(order.getExecutedQuantity() == null ? BigDecimal.ZERO : order.getExecutedQuantity()));
                } else {
                    return false;
                }
                QuantProtectionOrder confirmed = new QuantProtectionOrder();
                confirmed.setExchangeOrderId(actual.algoId());
                confirmed.setStatus(order.getStatus());
                if (order.getExecutedQuantity() != null) {
                    confirmed.setExecutedQuantity(order.getExecutedQuantity());
                }
                if (updateMutableProtection(order, confirmed) != 1) {
                    return false;
                }
            }
            // 首次止盈是部分减仓：同时撤销按旧持仓数量挂载的阶梯止盈，避免缩仓后旧数量继续有效。
            // 硬止损继续保留；其它保护目标不因首次止盈接管而被撤销。
            for (var order : orders) {
                boolean targetExit = Objects.equals(protectionType, order.getProtectionType());
                boolean staleStepAfterFirstProfit = "FIRST_TP".equals(protectionType) && "STEP_TP".equals(order.getProtectionType());
                if ((targetExit || staleStepAfterFirstProfit) && ACTIVE_STATUSES.contains(order.getStatus())
                    && !cancelOne(credentialId, order, true, true)) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn("本地退出等待保护事实核实，保留整仓保护 accountId={} symbol={} cycle={} errorType={}", credentialId,
                position.getSymbol(), position.getProtectionCycleKey(), ex.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 撤销无法关联有效持仓的孤儿保护单。
     */
    public boolean cancelOrphanProtectionOrders(Long credentialId, boolean live) {
        return cancelOrphanProtectionOrders(credentialId, null, null, live);
    }

    /**
     * 仅清理指定交易对和持仓方向的孤儿首止盈单，避免一个策略的平仓恢复影响其他策略或对冲腿。
     */
    public boolean cancelOrphanProtectionOrders(Long credentialId, String symbol, String positionSide, boolean live) {
        if (credentialId == null || orderMapper == null
            || (positionSide != null && !Set.of("LONG", "SHORT").contains(positionSide.toUpperCase(java.util.Locale.ROOT)))) {
            return false;
        }
        var orphanQuery = new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId)
            .isNull(QuantProtectionOrder::getPositionId)
            .in(QuantProtectionOrder::getStatus, ACTIVE_STATUSES);
        if (symbol != null && !symbol.isBlank()) {
            orphanQuery.eq(QuantProtectionOrder::getSymbol, symbol);
        }
        if (positionSide != null) {
            String expectedSide = positionSide.toUpperCase(java.util.Locale.ROOT);
            orphanQuery.and(side -> side.eq(QuantProtectionOrder::getPositionSide, expectedSide)
                .or().eq(QuantProtectionOrder::getPositionSide, "BOTH")
                .or().isNull(QuantProtectionOrder::getPositionSide));
        }
        List<QuantProtectionOrder> orders = mapper.selectList(orphanQuery);
        for (QuantProtectionOrder order : orders) {
            boolean qftpClientId = order.getClientOrderId() != null && order.getClientOrderId().startsWith("QFTP_");
            boolean unidentifiedAlgoTakeProfit = order.getClientOrderId() == null
                && "EXCHANGE_CONDITIONAL".equalsIgnoreCase(order.getProtectionType())
                && "TAKE_PROFIT_MARKET".equalsIgnoreCase(order.getOrderType());
            if (!qftpClientId && !unidentifiedAlgoTakeProfit) {
                continue;
            }
            String orderPositionSide = Objects.toString(order.getPositionSide(), "").toUpperCase(java.util.Locale.ROOT);
            String expectedOrderSide = "LONG".equals(orderPositionSide) ? "SELL" : "SHORT".equals(orderPositionSide) ? "BUY" : null;
            if (!qftpClientId || !"EXCHANGE_CONDITIONAL".equalsIgnoreCase(order.getProtectionType())
                || !"TAKE_PROFIT_MARKET".equalsIgnoreCase(order.getOrderType())
                || expectedOrderSide == null
                || order.getQuantity() == null || order.getQuantity().signum() <= 0
                || !isExchangePositionFlatForOrphanProtection(credentialId, order.getSymbol(), orderPositionSide)) {
                log.warn("孤儿首止盈单身份或空仓事实未通过核验，保持恢复阻断 credentialId={} symbol={} positionSide={} clientAlgoId={}",
                    credentialId, order.getSymbol(), order.getPositionSide(), order.getClientOrderId());
                return false;
            }

            var pendingEntryQuery = new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, credentialId)
                .eq(QuantOrder::getSymbol, order.getSymbol())
                .eq(QuantOrder::getSide, "LONG".equals(orderPositionSide) ? "BUY" : "SELL")
                .in(QuantOrder::getStatus, "NEW", "PARTIALLY_FILLED", "ACCEPTED", "PENDING", "UNKNOWN", "DISPATCHING", "PREPARED")
                .and(scope -> scope.isNull(QuantOrder::getPositionSide)
                    .or().eq(QuantOrder::getPositionSide, orderPositionSide)
                    .or().eq(QuantOrder::getPositionSide, "BOTH"))
                .and(reduceOnly -> reduceOnly.isNull(QuantOrder::getReduceOnly)
                    .or().eq(QuantOrder::getReduceOnly, false));
            List<QuantOrder> pendingEntries = orderMapper.selectList(pendingEntryQuery);
            if (pendingEntries == null || !pendingEntries.isEmpty()) {
                log.warn("孤儿首止盈单对应方向仍有未决开仓订单，保持恢复阻断 credentialId={} symbol={} positionSide={} clientAlgoId={}",
                    credentialId, order.getSymbol(), orderPositionSide, order.getClientOrderId());
                return false;
            }
            if (!cancelProtected(credentialId, order, live, Set.of("CANCELED", "EXPIRED", "REJECTED"), true)) {
                return false;
            }
        }
        if (live) {
            ExchangeGateway.Credential credential =
                executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId));
            List<ExchangeGateway.ProtectionOrderSnapshot> exchangeOrders =
                gateway.queryProtectionOrders(credential, symbol);
            if (exchangeOrders == null) {
                return false;
            }
            for (ExchangeGateway.ProtectionOrderSnapshot actual : exchangeOrders) {
                if (actual == null || actual.symbol() == null
                    || symbol != null && !symbol.isBlank() && !symbol.equalsIgnoreCase(actual.symbol())) {
                    return false;
                }
                if (actual.clientAlgoId() == null || !actual.clientAlgoId().startsWith("QFTP_")) {
                    continue;
                }
                String actualSide = Objects.toString(actual.positionSide(), "").toUpperCase(java.util.Locale.ROOT);
                boolean ambiguousSide = !Set.of("LONG", "SHORT").contains(actualSide);
                boolean sameSide = positionSide == null || positionSide.equalsIgnoreCase(actualSide);
                if (ambiguousSide || sameSide) {
                    log.warn("交易所仍存在未登记或未清理的孤儿首止盈单，保持恢复阻断 credentialId={} symbol={} requestedSide={} exchangeSide={} clientAlgoId={}",
                        credentialId, actual.symbol(), positionSide, actual.positionSide(), actual.clientAlgoId());
                    return false;
                }
            }
        }
        return true;
    }

    private boolean isExchangePositionFlatForOrphanProtection(Long credentialId, String symbol, String positionSide) {
        if (symbol == null || symbol.isBlank()) {
            return false;
        }
        ExchangeGateway.Credential credential =
            executionApplicationService.toCredential(executionApplicationService.requireCredential(credentialId));
        List<ExchangeGateway.PositionSnapshot> snapshots = gateway.queryPositions(credential, symbol);
        if (snapshots == null) {
            return false;
        }
        for (ExchangeGateway.PositionSnapshot snapshot : snapshots) {
            if (snapshot == null || snapshot.symbol() == null || snapshot.side() == null || snapshot.quantity() == null) {
                return false;
            }
            if (!symbol.equalsIgnoreCase(snapshot.symbol())) {
                continue;
            }
            String actualSide = snapshot.side().toUpperCase(java.util.Locale.ROOT);
            if (!Set.of("LONG", "SHORT", "BOTH").contains(actualSide)) {
                return false;
            }
            boolean sameDirection = positionSide.equals(actualSide)
                || "BOTH".equals(actualSide) && (positionSide.equals("LONG")
                    ? snapshot.quantity().signum() > 0 : snapshot.quantity().signum() < 0);
            if (sameDirection && snapshot.quantity().signum() != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * 交易所统一网关。
     */
    public static class ProtectionExecutionPendingException extends IllegalStateException {
        public ProtectionExecutionPendingException() {
            this("保护单正在触发/已成交，等待持仓及成交对账");
        }

        protected ProtectionExecutionPendingException(String message) {
            super(message);
        }
    }

    /**
     * 精确查询及完整历史查询已证明该 Client Algo ID 不存在；是否终结意图仍需核验持仓周期与交易所空闲状态。
     */
    public static final class ProtectionOrderDefinitelyAbsentException extends IllegalStateException {
        public ProtectionOrderDefinitelyAbsentException() {
            super("交易所已明确证明保护单不存在，等待持仓周期与交易所空闲状态核验");
        }
    }

    /**
     * 创建回执已收到，但精确查询暂时没有返回该保护单；保留原意图等待后续核实。
     */
    public static final class ProtectionConfirmationPendingException extends ProtectionExecutionPendingException {
        public ProtectionConfirmationPendingException() {
            super("保护单查询暂未返回精确记录，保留原意图等待核实");
        }
    }

    private static final class ProtectionOrderNotSentException extends org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException {
        private ProtectionOrderNotSentException(String reason, RuntimeException cause) {
            super(reason);
            addSuppressed(cause);
        }
    }

    /** CAS 失败仅说明本线程失去意图所有权，不能用旧实体覆盖另一线程的派发事实。 */
    private static final class ProtectionIntentChangedException extends IllegalStateException {
        private ProtectionIntentChangedException() {
            super("保护意图已被并发恢复或派发，本线程未发送且不覆盖最新状态");
        }
    }

}
