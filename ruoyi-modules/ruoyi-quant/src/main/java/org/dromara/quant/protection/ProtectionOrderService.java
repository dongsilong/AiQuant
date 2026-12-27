package org.dromara.quant.protection;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.ExchangeTradingRuleCache;
import org.dromara.quant.exchange.QuantityNormalizer;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.execution.LiveOrderDispatcher;
import org.dromara.quant.exchange.ExchangeCredentialAccess;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.dromara.quant.strategy.ProtectionSignal;
import org.dromara.quant.strategy.spi.StrategyProtectionPolicy;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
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
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class ProtectionOrderService implements StrategyProtectionCapability {
    private static final Logger log = LoggerFactory.getLogger(ProtectionOrderService.class);
    private final java.util.concurrent.ConcurrentHashMap<FirstProfitQueryKey, java.util.concurrent.CompletableFuture<FirstProfitFacts>> firstProfitQueries =
        new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * 由策略插件动态维护的保护单类型集合。
     */
    private static final List<String> ACTIVE_STATUSES = List.of("NEW", "WORKING", "ACCEPTED", "PAPER_ACCEPTED", "CANCEL_FAILED", "PREPARED", "DISPATCHING", "PENDING", "UNKNOWN", "REJECTED");
    private static final List<String> UNRESOLVED_STATUSES = java.util.stream.Stream.concat(ACTIVE_STATUSES.stream(), java.util.stream.Stream.of("MISSING")).toList();
    private static final Set<String> STRATEGY_PROTECTION_TYPES = Set.of("LOCAL_STOP", "SYMBOL_STOP", "FIRST_TP", "STEP_TP", "DUAL_HEDGE_STEP_SL");
    private static final List<String> STOP_PROTECTION_TYPES = List.of("SYMBOL_STOP", "LOCAL_STOP", "HARD_STOP", "STEP_TP", "DUAL_HEDGE_STEP_SL");
    private final java.util.concurrent.atomic.AtomicLong nextRetiredNativeProofAtMillis = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong retiredNativeProofCursor = new java.util.concurrent.atomic.AtomicLong();
    private static boolean retiredProtection(String status) {
        return "SUPERSEDED".equals(status) || "ABSENT_CONFIRMED".equals(status);
    }
    private static final Set<String> TERMINAL_EXCHANGE_ORDER_STATUSES = Set.of("CANCELED", "EXPIRED", "REJECTED", "FINISHED");
    private static final Set<String> LEGACY_PROTECTION_ORDER_TYPES = Set.of("STOP", "STOP_MARKET", "TAKE_PROFIT", "TAKE_PROFIT_MARKET", "TRAILING_STOP_MARKET");
    private final ExchangeGateway gateway;
    private volatile ExchangeTradingRuleCache tradingRuleCache;
    /**
     * 当前领域 Mapper。
     */
    private final QuantProtectionOrderMapper mapper;
    /**
     * 交易执行应用服务。
     */
    private final ExchangeCredentialAccess executionApplicationService;
    private final ProtectionTargetCoordinator targets;
    private final ThreadLocal<ProtectionTargetCoordinator.Lease> targetLease = new ThreadLocal<>();
    @Autowired
    private org.dromara.quant.decision.spi.StrategyDecisionLogCapability decisionLogs;
    private volatile LiveOrderDispatcher liveOrderDispatcher;
    private volatile QuantPositionMapper positionMapper;
    @Autowired
    private ProtectionOrderJournalService protectionJournal;
    @Autowired(required = false)
    private MarketStreamHub marketStreamHub;
    /**
     * 兼容仅提供保护目标协调器以外依赖的测试与调用方。
     */
    public ProtectionOrderService(ExchangeGateway gateway, QuantProtectionOrderMapper mapper, ExchangeCredentialAccess executionApplicationService) {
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

    public ProtectionOrderJournalService.ConfirmedProtectionFill confirmedFillSince(Long credentialId, QuantPosition position,
                                                                                           java.time.LocalDateTime previousUpdatedAt,
                                                                                           BigDecimal expectedQuantity) {
        if (position == null) {
            return null;
        }
        return protectionJournal.confirmedFillSince(credentialId, position.getId(), position.getProtectionCycleKey(),
            position.getSymbol(), position.getPositionSide(), previousUpdatedAt, expectedQuantity);
    }

    @Override
    public ProtectionOrderJournalService.ConfirmedProtectionFill recoverConfirmedFillSince(
        Long credentialId, QuantPosition position, LocalDateTime previousUpdatedAt, BigDecimal expectedQuantity) {
        var verified = confirmedFillSince(credentialId, position, previousUpdatedAt, expectedQuantity);
        if (verified != null || credentialId == null || position == null || position.getId() == null
            || position.getProtectionCycleKey() == null || position.getProtectionCycleKey().isBlank()
            || previousUpdatedAt == null || expectedQuantity == null || expectedQuantity.signum() <= 0) {
            return verified;
        }
        var candidates = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId)
            .eq(QuantProtectionOrder::getPositionId, position.getId())
            .eq(QuantProtectionOrder::getPositionCycleKey, position.getProtectionCycleKey())
            .eq(QuantProtectionOrder::getSymbol, position.getSymbol())
            .eq(QuantProtectionOrder::getPositionSide, position.getPositionSide())
            .in(QuantProtectionOrder::getStatus, "WORKING", "NEW", "ACCEPTED", "TRIGGERING", "TRIGGERED", "UNKNOWN", "MISSING"));
        if (candidates.isEmpty()) {
            return null;
        }
        var credential = executionApplicationService.requireExchangeCredential(credentialId);
        for (var order : candidates) {
            coordinated(credentialId, position, order.getProtectionType(), () -> {
                var actual = gateway.queryProtectionOrder(credential, order.getExchangeOrderId(),
                    order.getClientOrderId(), order.getSymbol(), order.getCreatedAtEpochMillis());
                if (actual != null && "FINISHED".equalsIgnoreCase(actual.status())) {
                    checkTargetLease();
                    persistVerifiedTriggeredProtection(credentialId, order, credential, actual);
                }
                return null;
            });
        }
        return confirmedFillSince(credentialId, position, previousUpdatedAt, expectedQuantity);
    }

    @Override
    public boolean hasRejectedHardStop(Long credentialId, Long positionId, String cycleKey) {
        var protections = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId)
            .eq(QuantProtectionOrder::getPositionId, positionId)
            .eq(QuantProtectionOrder::getPositionCycleKey, cycleKey));
        boolean rejectedHardStop = false;
        for (var protection : protections) {
            if ("REJECTED".equals(protection.getStatus()) && protection.getExchangeOrderId() == null
                && protection.getExecutedQuantity() != null && protection.getExecutedQuantity().signum() == 0) {
                rejectedHardStop |= "HARD_STOP".equals(protection.getProtectionType());
            } else if (UNRESOLVED_STATUSES.contains(protection.getStatus())
                || Set.of("TRIGGERING", "TRIGGERED", "PARTIALLY_FILLED").contains(protection.getStatus())) {
                return false;
            }
        }
        return rejectedHardStop;
    }

    @Override
    public boolean provesPristineHedgeProtection(Long credentialId, Long positionId, String cycleKey, String symbol, String side) {
        if (credentialId == null || positionId == null || cycleKey == null || cycleKey.isBlank()
            || symbol == null || symbol.isBlank() || !("LONG".equals(side) || "SHORT".equals(side))
            || targets == null || liveOrderDispatcher == null) return false;
        // All rows of this credential/cycle, including mismatched local identities, must be absent.
        Long count = mapper.selectCount(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionCycleKey, cycleKey));
        boolean absent = Long.valueOf(0L).equals(count) && targets.isPristineCycle(credentialId, positionId, cycleKey, side);
        boolean sealedNeverSent = Long.valueOf(1L).equals(count)
            && mapper.countSealedNeverSentWholeLegHardStop(credentialId, positionId, cycleKey, symbol, side) == 1;
        return (absent || sealedNeverSent) && requireLiveDispatcher().activeDispatch(credentialId, symbol) == null;
    }

    @Override
    public boolean provesIndependentFirstProfitSafe(Long credentialId, Long instanceId, Long positionId, String cycleKey,
                                                       String symbol, String side, BigDecimal currentQuantity) {
        if (credentialId == null || instanceId == null || positionId == null || cycleKey == null || cycleKey.isBlank()
            || symbol == null || !("LONG".equals(side) || "SHORT".equals(side)) || currentQuantity == null
            || currentQuantity.signum() <= 0 || targets == null || liveOrderDispatcher == null
            || requireLiveDispatcher().activeDispatch(credentialId, symbol) != null) return false;
        ExchangeGateway.Credential credential = executionApplicationService.requireExchangeCredential(credentialId);
        if (!"TESTNET".equalsIgnoreCase(credential.runMode())) return false;
        var owners = mapper.cycleOwners(credentialId,positionId,cycleKey,symbol,side);
        if (owners == null || owners.size() != 1 || !(owners.getFirst().get("instance_id") instanceof Number owner)
            || owner.longValue() != instanceId || !(owners.getFirst().get("strategy_id") instanceof Number strategy)
            || strategy.longValue() <= 0) return false;
        var orders = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionCycleKey, cycleKey));
        if (orders == null) return false;
        if (!Long.valueOf(0L).equals(mapper.selectCount(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getSymbol, symbol)
            .eq(QuantProtectionOrder::getPositionSide, side)
            .and(w -> w.ne(QuantProtectionOrder::getPositionCycleKey, cycleKey).or().isNull(QuantProtectionOrder::getPositionCycleKey))
            .in(QuantProtectionOrder::getStatus, List.of("PENDING","DISPATCHING","UNKNOWN","MISSING","WORKING","TRIGGERING","TRIGGERED","PARTIALLY_FILLED"))))) return false;
        QuantProtectionOrder retained = null;
        // The symbol guard holds at most the active and paired tickets. Re-read on every proof.
        var tickets = orders.isEmpty() ? List.<LiveOrderDispatcher.ActiveDispatch>of()
            : requireLiveDispatcher().activeProtectionDispatches(credentialId, symbol);
        for (var local : orders) {
            if (local == null || !Objects.equals(credentialId,local.getCredentialId()) || !Objects.equals(cycleKey,local.getPositionCycleKey())
                || !Objects.equals(instanceId,local.getStrategyInstanceId()) || !Objects.equals(strategy.longValue(),local.getStrategyId())
                || !Objects.equals(positionId, local.getPositionId()) || !Objects.equals(symbol, local.getSymbol())
                || !Objects.equals(side, local.getPositionSide()) || local.getId() == null
                || local.getClientOrderId() == null || local.getClientOrderId().isBlank() || local.getExecutedQuantity() == null
                || local.getExecutedQuantity().signum() != 0
                || tickets.stream().anyMatch(ticket -> local.getClientOrderId().equalsIgnoreCase(ticket.clientOrderId()))) return false;
            String status = Objects.toString(local.getStatus(), "");
            if (Set.of("NOT_SENT","REJECTED").contains(status) && local.getExchangeOrderId() == null) continue;
            if ("WORKING".equals(status) && "HARD_STOP".equals(local.getProtectionType()) && Boolean.TRUE.equals(local.getClosePosition())
                && local.getExchangeOrderId() != null && local.getQuantity() != null && local.getQuantity().compareTo(currentQuantity) >= 0) {
                if (retained != null) return false;
                retained = local;
                continue;
            }
            if (!Set.of("CANCELED","EXPIRED").contains(status) || local.getExchangeOrderId() == null) return false;
            var actual = readProtectionEvidence(credential, local, null).algo();
            if (!matchesProtectionIdentity(local, actual) || !Set.of("CANCELED","EXPIRED").contains(actual.status())
                || actual.actualOrderId() != null || actual.triggerTime() != null
                || actual.executedQuantity() == null || actual.executedQuantity().signum() != 0) return false;
        }
        // Never cancel or replace an accepted first-profit. The only allowed active order is this cycle's native hard stop.
        var active = gateway.queryProtectionOrders(credential, symbol);
        if (active == null) return false;
        int matched = 0;
        for (var actual : active) {
            if (actual == null || !symbol.equalsIgnoreCase(actual.symbol())
                || !("LONG".equals(actual.positionSide()) || "SHORT".equals(actual.positionSide()))) return false;
            if (!side.equals(actual.positionSide()) || TERMINAL_EXCHANGE_ORDER_STATUSES.contains(Objects.toString(actual.status(),""))) continue;
            if (retained == null || !matchesProtectionIdentity(retained, actual)
                || !Set.of("NEW","WORKING","ACCEPTED").contains(actual.status()) || actual.actualOrderId() != null
                || actual.triggerTime() != null || actual.executedQuantity() != null && actual.executedQuantity().signum() != 0) return false;
            matched++;
        }
        if (matched != (retained == null ? 0 : 1)) return false;
        // The active-list endpoint omits execution and child facts. Never infer zero from a missing field.
        if (retained != null) {
            var exact = gateway.queryProtectionOrder(credential, retained.getExchangeOrderId(), retained.getClientOrderId(),
                retained.getSymbol(), retained.getCreatedAtEpochMillis());
            if (!isExactUnfilledWorkingProtection(retained, exact) || exact.actualOrderId() != null || exact.triggerTime() != null) return false;
        }
        var ordinary = gateway.queryOrders(credential, symbol);
        if (ordinary == null) return false;
        for (var order : ordinary) {
            if (order == null || !symbol.equalsIgnoreCase(order.symbol())
                || !("LONG".equals(order.positionSide()) || "SHORT".equals(order.positionSide()))) return false;
            if (side.equals(order.positionSide()) && !TERMINAL_EXCHANGE_ORDER_STATUSES.contains(Objects.toString(order.status(),""))) return false;
        }
        return targets.idleForIndependentFirstProfit(credentialId, positionId, cycleKey, side, retained == null ? null : retained.getId())
            && requireLiveDispatcher().activeDispatch(credentialId, symbol) == null;
    }

    @Override
    public StrategyProtectionCapability.CloseDecisionMark freshHedgeRecoveryMark(String mode, String symbol) {
        if (!("LIVE".equalsIgnoreCase(mode) || "TESTNET".equalsIgnoreCase(mode))) return null;
        var local = recentCloseDecisionMark(mode, symbol);
        if (local != null) return org.dromara.quant.execution.TradeTimingTelemetry.observeRead(mode,"RECOVERY_MARK",
            "REUSED_LOCAL", symbol, null, () -> local);
        try {
            var rest = org.dromara.quant.execution.TradeTimingTelemetry.observeRead(mode,"RECOVERY_MARK", "REQUEST",
                symbol, null, () -> gateway.queryMarkPriceForProtection(mode, symbol));
            var now = java.time.Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(mode));
            return rest != null && symbol.equalsIgnoreCase(rest.symbol()) && freshProtectionMark(rest.markPrice(), rest.observedAt(), now)
                ? new StrategyProtectionCapability.CloseDecisionMark(rest.markPrice(), rest.observedAt()) : null;
        } catch (RuntimeException unavailable) { return null; }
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
            if (!Set.of("DISPATCHING", "UNKNOWN", "CONFIG_APPLIED").contains(active.dispatchStatus())) {
                log.warn("配置派发票据状态不可恢复，保持策略启动阻断 accountId={} symbol={} dispatchStatus={}",
                    credentialId, symbol, active.dispatchStatus());
                return false;
            }
            return recoverConfigurationSettings(active);
        }
        log.warn("策略启动前发现不可自动恢复的派发占用，保持启动阻断 accountId={} symbol={} operation={} dispatchStatus={}", credentialId, symbol,
            active.operationType(), active.dispatchStatus());
        return false;
    }

    /**
     * CONFIG_SETTINGS has no exchange order ID. Reconcile the immutable durable target
     * by applying only mismatched settings, then independently query Binance again.
     * Replaying the same target is safe even if an earlier timed-out request completes late:
     * no different target can be installed while this account-symbol dispatch guard is held.
     */
    private boolean recoverConfigurationSettings(LiveOrderDispatcher.ActiveDispatch active) {
        if (active == null || active.credentialId() == null || active.symbol() == null || active.dispatchKey() == null
            || active.clientOrderId() == null) {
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
            log.warn("配置派发票据目标与持久化配置意图不一致，禁止修改交易所配置并保持启动阻断 accountId={} symbol={} dispatchKey={} desiredMarginMode={} desiredLeverage={}",
                active.credentialId(), active.symbol(), active.dispatchKey(), identity[1], expectedLeverage);
            return false;
        }
        try {
            ExchangeGateway.Credential credential = executionApplicationService.requireExchangeCredential(active.credentialId());
            org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings actual = gateway.querySymbolTradingSettings(credential, active.symbol());
            if (actual == null || actual.symbol() == null || !active.symbol().equalsIgnoreCase(actual.symbol())) {
                log.warn("配置派发回查未返回匹配的交易对，继续保持启动阻断 accountId={} symbol={} actualSymbol={}",
                    active.credentialId(), active.symbol(), actual == null ? null : actual.symbol());
                return false;
            }
            boolean marginModeMismatch = !identity[1].equalsIgnoreCase(actual.marginMode());
            boolean leverageMismatch = !Integer.valueOf(expectedLeverage).equals(actual.leverage());
            if (marginModeMismatch || leverageMismatch) {
                var positions = gateway.queryPositions(credential, active.symbol());
                if (positions == null || positions.stream().anyMatch(position -> position == null || position.symbol() == null
                    || !active.symbol().equalsIgnoreCase(position.symbol()) || position.quantity() == null || position.quantity().signum() != 0)) {
                    log.warn("配置派发恢复发现持仓事实未证明为空，禁止修改保证金或杠杆并保持启动阻断 accountId={} symbol={} dispatchKey={}",
                        active.credentialId(), active.symbol(), active.dispatchKey());
                    return false;
                }
                if (marginModeMismatch) {
                    gateway.setMarginType(credential, active.symbol(), identity[1]);
                    positions = gateway.queryPositions(credential, active.symbol());
                    if (positions == null || positions.stream().anyMatch(position -> position == null || position.symbol() == null
                        || !active.symbol().equalsIgnoreCase(position.symbol()) || position.quantity() == null || position.quantity().signum() != 0)) {
                        log.warn("配置派发恢复设置保证金模式后发现持仓事实未证明为空，禁止继续修改杠杆并保持启动阻断 accountId={} symbol={} dispatchKey={}",
                            active.credentialId(), active.symbol(), active.dispatchKey());
                        return false;
                    }
                }
                if (leverageMismatch || marginModeMismatch) {
                    gateway.setLeverage(credential, active.symbol(), expectedLeverage);
                }
            }
            actual = gateway.querySymbolTradingSettings(credential, active.symbol());
            if (actual == null || actual.symbol() == null || !active.symbol().equalsIgnoreCase(actual.symbol())
                || !identity[1].equalsIgnoreCase(actual.marginMode()) || !Integer.valueOf(expectedLeverage).equals(actual.leverage())) {
                log.warn("配置派发重试后仍未达到持久化目标，继续保持启动阻断 accountId={} symbol={} desiredMarginMode={} desiredLeverage={} actualMarginMode={} actualLeverage={}",
                    active.credentialId(), active.symbol(), identity[1], expectedLeverage,
                    actual == null ? null : actual.marginMode(), actual == null ? null : actual.leverage());
                return false;
            }
            boolean recovered = dispatcher.recoveredConfigurationFromExchange(active.credentialId(), active.symbol(), active.dispatchKey(),
                active.clientOrderId(), identity[1], expectedLeverage);
            if (recovered) {
                log.info("配置派发未知状态已通过交易所实际配置核实并恢复 accountId={} symbol={} marginMode={} leverage={}",
                    active.credentialId(), active.symbol(), identity[1], expectedLeverage);
            } else {
                log.warn("交易所配置已匹配，但派发票据或持久化配置意图不匹配，继续保持启动阻断 accountId={} symbol={} dispatchKey={}",
                    active.credentialId(), active.symbol(), active.dispatchKey());
            }
            return recovered;
        } catch (org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException | org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("配置派发未知状态核实失败，继续保持启动阻断 accountId={} symbol={} dispatchKey={} errorType={}",
                active.credentialId(), active.symbol(), active.dispatchKey(), ex.getClass().getSimpleName());
            return false;
        }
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
            confirmOnExchange(active.credentialId(), local, false);
            boolean recovered = requireLiveDispatcher().activeDispatch(active.credentialId(), active.symbol()) == null;
            if (!recovered) {
                log.warn("策略启动前保护创建票据仍未恢复，保持启动阻断 accountId={} symbol={} clientAlgoId={}", active.credentialId(), active.symbol(), active.clientOrderId());
            }
            return recovered;
        } catch (ProtectionOrderDefinitelyAbsentException absent) {
            // An exact absence proof is not a rejection fact. Retire only when this exact cycle
            // and every exchange open-state query independently prove that no exposure or order remains.
            return supersedeInactiveProtectionCreate(active, local, true);
        } catch (ProtectionConfirmationPendingException pending) {
            // An inconclusive historical lookup is not proof of rejection or cancellation.
            // Retire only when both local and exchange state prove this exact cycle is flat and idle.
            return supersedeInactiveProtectionCreate(active, local, false);
        } catch (ProtectionExecutionPendingException pending) {
            if (supersedeInactiveProtectionCreate(active, local, false)) {
                return true;
            }
            // Algo FINISHED alone is not enough. Verify the exact child order before recording a fill.
            try {
                ExchangeGateway.Credential credential = executionApplicationService.requireExchangeCredential(active.credentialId());
                Long terminalAlgoId = persistVerifiedTriggeredProtection(active.credentialId(), local, credential);
                if (terminalAlgoId == null) {
                    log.warn("保护单触发子订单仅部分成交，成交事实已保存但派发门禁继续阻断 accountId={} symbol={} dispatchKey={} clientAlgoId={}",
                        active.credentialId(), active.symbol(), active.dispatchKey(), active.clientOrderId());
                    return false;
                }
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
    private boolean supersedeInactiveProtectionCreate(LiveOrderDispatcher.ActiveDispatch active, QuantProtectionOrder local,
                                                        boolean exactAbsence) {
        QuantPositionMapper positions = positionMapper;
        if (active == null || local == null || positions == null
            || !"PROTECT_CREATE".equals(active.operationType()) || !"UNKNOWN".equals(active.dispatchStatus())
            || local.getPositionId() == null || local.getPositionCycleKey() == null
            || local.getExchangeOrderId() != null || local.getExecutedQuantity() == null
            || local.getExecutedQuantity().signum() != 0
            || !Set.of("UNKNOWN", "SUPERSEDED").contains(local.getStatus())) {
            return false;
        }
        try {
            QuantPosition position = positions.selectById(local.getPositionId());
            if (position == null || !Objects.equals(position.getCredentialId(), active.credentialId())
                || position.getSymbol() == null || !position.getSymbol().equalsIgnoreCase(active.symbol())
                || position.getQuantity() == null || position.getQuantity().signum() != 0) {
                return false;
            }
            List<QuantProtectionOrder> cycleOrders = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getCredentialId, active.credentialId())
                .eq(QuantProtectionOrder::getPositionId, local.getPositionId())
                .eq(QuantProtectionOrder::getPositionCycleKey, local.getPositionCycleKey()));
            if (cycleOrders == null) {
                log.warn("UNKNOWN 保护创建票据无法读取同周期保护单账本，继续保持派发阻断 accountId={} symbol={} positionId={} cycleKey={} clientAlgoId={}",
                    active.credentialId(), active.symbol(), local.getPositionId(), local.getPositionCycleKey(), active.clientOrderId());
                return false;
            }
            List<QuantProtectionOrder> activeCycleOrders = cycleOrders.stream()
                .filter(order -> !Objects.equals(order.getId(), local.getId()))
                .filter(order -> ACTIVE_STATUSES.contains(order.getStatus()))
                .toList();
            Map<Long, ExchangeGateway.ProtectionOrderSnapshot> verifiedExpiredSiblings = new HashMap<>();
            if (!activeCycleOrders.isEmpty()) {
                for (QuantProtectionOrder sibling : activeCycleOrders) {
                    try {
                        ExchangeGateway.ProtectionOrderSnapshot actual = gateway.queryProtectionOrder(
                            executionApplicationService.requireExchangeCredential(active.credentialId()),
                            sibling.getExchangeOrderId(), sibling.getClientOrderId(), sibling.getSymbol(), sibling.getCreatedAtEpochMillis());
                        boolean identityMatches = matchesProtectionIdentity(sibling, actual);
                        log.warn("UNKNOWN 保护创建票据同周期保护单交易所核验结果 accountId={} symbol={} protectionId={} protectionType={} clientAlgoId={} exchangeOrderId={} exchangeStatus={} exchangeAlgoId={} exchangeClientAlgoId={} identityMatches={}",
                            active.credentialId(), active.symbol(), sibling.getId(), sibling.getProtectionType(), sibling.getClientOrderId(),
                            sibling.getExchangeOrderId(), actual == null ? "NOT_FOUND" : actual.status(),
                            actual == null ? null : actual.algoId(), actual == null ? null : actual.clientAlgoId(), identityMatches);
                        // Only legacy TESTNET whole-leg step absence may settle a known same-cycle native
                        // hard stop from an explicit zero-fill terminal fact. Never send a cancel here.
                        if (exactAbsence && identityMatches && Boolean.TRUE.equals(local.getClosePosition())
                            && "DUAL_HEDGE_STEP_SL".equals(local.getProtectionType())
                            && "TESTNET".equals(executionApplicationService.requireExchangeCredential(active.credentialId()).runMode())
                            && "HARD_STOP".equals(sibling.getProtectionType()) && Boolean.TRUE.equals(sibling.getClosePosition())
                            && sameFlatSiblingScope(sibling, local) && flatLocalSiblingPosition(sibling)
                            && sibling.getId() != null && sibling.getExchangeOrderId() != null
                            && Set.of("WORKING", "NEW", "ACCEPTED", "CANCEL_FAILED").contains(sibling.getStatus())
                            && sibling.getExecutedQuantity() != null && sibling.getExecutedQuantity().signum() == 0
                            && Set.of("EXPIRED", "CANCELED").contains(actual.status())
                            && actual.executedQuantity() != null && actual.executedQuantity().signum() == 0
                            && (actual.actualOrderId() == null || actual.actualOrderId() == 0)
                            && actual.triggerTime() == null) {
                            verifiedExpiredSiblings.put(sibling.getId(), actual);
                        }
                    } catch (RuntimeException ex) {
                        log.warn("UNKNOWN 保护创建票据同周期保护单交易所核验失败 accountId={} symbol={} protectionId={} protectionType={} clientAlgoId={} exchangeOrderId={} errorType={} errorMessage={}",
                            active.credentialId(), active.symbol(), sibling.getId(), sibling.getProtectionType(), sibling.getClientOrderId(),
                            sibling.getExchangeOrderId(), ex.getClass().getSimpleName(), Objects.toString(ex.getMessage(), ""));
                    }
                }
                if (verifiedExpiredSiblings.size() != activeCycleOrders.size()) {
                    log.warn("UNKNOWN 保护创建票据不能按 SUPERSEDED 终结，同周期仍有活动保护单 accountId={} symbol={} positionId={} cycleKey={} clientAlgoId={} activeOrders={}",
                        active.credentialId(), active.symbol(), local.getPositionId(), local.getPositionCycleKey(), active.clientOrderId(),
                        activeCycleOrders.stream().map(order -> order.getId() + ":" + order.getProtectionType() + ":" + order.getStatus()
                            + ":exchangeOrderId=" + order.getExchangeOrderId()).toList());
                    return false;
                }
            }
            ExchangeGateway.Credential credential = executionApplicationService.requireExchangeCredential(active.credentialId());
            List<ExchangeGateway.PositionSnapshot> exchangePositions = gateway.queryPositions(credential, active.symbol());
            List<ExchangeGateway.OrderSnapshot> exchangeOrders = gateway.queryOrders(credential, active.symbol());
            List<ExchangeGateway.ProtectionOrderSnapshot> exchangeProtections = gateway.queryProtectionOrders(credential, active.symbol());
            if (exchangePositions == null || !exchangePositions.isEmpty()
                || exchangeOrders == null || !exchangeOrders.isEmpty()
                || exchangeProtections == null || !exchangeProtections.isEmpty()) {
                log.warn("UNKNOWN 保护创建票据不能按 SUPERSEDED 终结，交易所仍有持仓或活动委托 accountId={} symbol={} positions={} orders={} protections={}",
                    active.credentialId(), active.symbol(),
                    exchangePositions == null ? "UNKNOWN" : exchangePositions.size(),
                    exchangeOrders == null ? "UNKNOWN" : exchangeOrders.size(),
                    exchangeProtections == null ? "UNKNOWN" : exchangeProtections.size());
                return false;
            }
            for (QuantProtectionOrder sibling : activeCycleOrders) {
                var actual = verifiedExpiredSiblings.get(sibling.getId());
                if (!flatLocalSiblingPosition(sibling)
                    || !active.equals(requireLiveDispatcher().activeDispatch(active.credentialId(), active.symbol()))) return false;
                checkTargetLease();
                QuantProtectionOrder terminal = new QuantProtectionOrder();
                terminal.setStatus(actual.status());
                if (mapper.update(terminal, new LambdaQueryWrapper<QuantProtectionOrder>()
                    .eq(QuantProtectionOrder::getId, sibling.getId())
                    .eq(QuantProtectionOrder::getCredentialId, sibling.getCredentialId())
                    .eq(QuantProtectionOrder::getSymbol, sibling.getSymbol())
                    .eq(QuantProtectionOrder::getPositionSide, sibling.getPositionSide())
                    .eq(QuantProtectionOrder::getPositionId, sibling.getPositionId())
                    .eq(QuantProtectionOrder::getPositionCycleKey, sibling.getPositionCycleKey())
                    .eq(QuantProtectionOrder::getClientOrderId, sibling.getClientOrderId())
                    .eq(QuantProtectionOrder::getExchangeOrderId, sibling.getExchangeOrderId())
                    .eq(QuantProtectionOrder::getProtectionType, "HARD_STOP")
                    .eq(QuantProtectionOrder::getClosePosition, true)
                    .eq(QuantProtectionOrder::getStatus, sibling.getStatus())
                    .eq(QuantProtectionOrder::getExecutedQuantity, BigDecimal.ZERO)) != 1) return false;
                sibling.setStatus(actual.status());
                markTerminalTargetReference(active.credentialId(), sibling);
                log.info("空仓同周期原生硬止损已按精确零成交终态同步 accountId={} symbol={} clientAlgoId={} exchangeStatus={}",
                    active.credentialId(), active.symbol(), sibling.getClientOrderId(), actual.status());
            }
            if (exactAbsence && "TESTNET".equals(credential.runMode()) && "HARD_STOP".equals(local.getProtectionType())
                && Boolean.TRUE.equals(local.getClosePosition())
                && (!flatLocalSiblingPosition(local)
                    || !active.equals(requireLiveDispatcher().activeDispatch(active.credentialId(), active.symbol())))) return false;
            if ("UNKNOWN".equals(local.getStatus())) {
                QuantProtectionOrder update = new QuantProtectionOrder();
                update.setStatus("SUPERSEDED");
                if (mapper.update(update, new LambdaQueryWrapper<QuantProtectionOrder>()
                    .eq(QuantProtectionOrder::getId, local.getId())
                    .eq(QuantProtectionOrder::getStatus, "UNKNOWN")
                    .isNull(QuantProtectionOrder::getExchangeOrderId)
                    .eq(QuantProtectionOrder::getExecutedQuantity, BigDecimal.ZERO)) != 1) {
                    return false;
                }
                local.setStatus("SUPERSEDED");
            }
            boolean superseded = requireLiveDispatcher().supersedeProtectionCreate(active.credentialId(), active.symbol(),
                active.dispatchKey(), active.clientOrderId());
            if (superseded) {
                log.info("已结束持仓周期的保护创建票据按本地与交易所空闲事实终结，未将历史结果伪装为已成交/已撤销 accountId={} symbol={} dispatchKey={} clientAlgoId={}",
                    active.credentialId(), active.symbol(), active.dispatchKey(), active.clientOrderId());
            }
            return superseded;
        } catch (org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException | org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            String errorMessage = Objects.toString(ex.getMessage(), "");
            if (errorMessage.length() > 1000) {
                errorMessage = errorMessage.substring(0, 1000);
            }
            log.warn("保护创建票据当前空闲状态核验失败，继续保持调度阻断 accountId={} symbol={} dispatchKey={} errorType={} errorMessage={}",
                active.credentialId(), active.symbol(), active.dispatchKey(), ex.getClass().getSimpleName(), errorMessage);
            return false;
        }
    }

    /**
     * 私有流事件或连接重建后，异步核实账户当前未决保护撤单；调用方应在工作线程执行。
     */
    public int recoverUnresolvedProtectionCancels(Long credentialId, String symbol) {
        int recovered = 0;
        for (LiveOrderDispatcher.ActiveDispatch active : requireLiveDispatcher().activeProtectionCancels(credentialId, symbol)) {
            if (recoverProtectionCancel(active)) {
                recovered++;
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
                if (recoverProtectionDispatch(active)) {
                    recovered++;
                }
            }
            return recovered;
        }
        LiveOrderDispatcher.ActiveDispatch active = requireLiveDispatcher().activeDispatch(credentialId, symbol);
        int recovered = recoverProtectionDispatch(active) ? 1 : 0;
        var paired = requireLiveDispatcher().activeProtectionDispatches(credentialId, symbol);
        if (paired != null) {
            for (var ticket : paired) {
                if ((active == null || !Objects.equals(active.dispatchKey(), ticket.dispatchKey()))
                    && recoverProtectionDispatch(ticket)) recovered++;
            }
        }
        return recovered;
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
        var primary = requireLiveDispatcher().activeDispatch(credentialId, symbol);
        final LiveOrderDispatcher.ActiveDispatch active = primary != null && dispatchKey.equals(primary.dispatchKey())
            ? primary : requireLiveDispatcher().activeDispatchByKey(credentialId, symbol, dispatchKey);
        if (active == null || !dispatchKey.equals(active.dispatchKey()) || !clientOrderId.equals(active.clientOrderId())) {
            return false;
        }
        if ("CONFIG_SETTINGS".equals(active.operationType())) {
            if (!Set.of("DISPATCHING", "UNKNOWN", "CONFIG_APPLIED").contains(active.dispatchStatus())) {
                throw new IllegalStateException("账户配置派发票据状态不可恢复：" + active.dispatchStatus() + "，派发阻断保持不变。");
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
            ExchangeGateway.Credential credential = executionApplicationService.requireExchangeCredential(active.credentialId());
            if (!"PROTECT_CANCEL".equals(active.operationType()) || !local.getClientOrderId().equals(active.clientOrderId())) {
                log.warn("未决保护撤单身份校验未通过，继续占用派发门禁 accountId={} symbol={} dispatchKey={} clientAlgoId={} operationType={} localClientAlgoId={}",
                    active.credentialId(), active.symbol(), active.dispatchKey(), active.clientOrderId(), active.operationType(), local.getClientOrderId());
                return false;
            }
            if ("TESTNET".equals(credential.runMode()) && retiredProtection(local.getStatus())) {
                return recoverSupersededProtectionCancel(active, local, credential);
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
            Long terminalAlgoId = "FINISHED".equalsIgnoreCase(current == null ? null : current.status())
                ? persistVerifiedTriggeredProtection(active.credentialId(), local, credential)
                : persistVerifiedCancelledProtection(active.credentialId(), local, credential, Set.of("CANCELED", "EXPIRED", "REJECTED"), true);
            if (terminalAlgoId == null) {
                return false;
            }
            stage = "RELEASE_DISPATCH_GATE";
            boolean recovered = requireLiveDispatcher().recoveredFromExchange(active.credentialId(), active.symbol(), active.dispatchKey(), active.clientOrderId(), terminalAlgoId);
            if (recovered) {
                String recoveryType = "FINISHED".equalsIgnoreCase(current == null ? null : current.status()) ? "触发成交" : "撤单";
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

    @Override
    public int confirmedProtectionStep(Long credentialId, QuantPosition position, String protectionType) {
        return targets == null ? 0 : targets.confirmedStep(credentialId, position, protectionType);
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
        BigDecimal quantity = position.isNativeWholeLegHardStop() ? position.getQuantity()
            : normalizeQuantity(credentialId, position.getSymbol(), position.getQuantity(), live);
        BigDecimal stopPrice = normalizeProtectionPrice(credentialId, position, hardStopPrice(position, marginLossRatio), "STOP_MARKET", live);
        QuantProtectionOrder existing = findActive(credentialId, position, "HARD_STOP");
        boolean wholeLeg = position.isNativeWholeLegHardStop();
        if (existing != null && wholeLeg != Boolean.TRUE.equals(existing.getClosePosition())) {
            throw new IllegalStateException("Hard-stop mode differs from frozen cycle");
        }
        boolean working = existing != null && (!live || confirmOnExchange(credentialId, existing, true, position.getQuantity()));
        if (working && wholeLeg && mapper.countOpenWholeLegHardStopOwner(existing.getId()) != 1) {
            throw new IllegalStateException("Whole-leg hard stop owner is unverified");
        }
        String desiredWorkingType = protectionWorkingType(position);
        String existingWorkingType = existing == null || existing.getWorkingType() == null ? "CONTRACT_PRICE" : existing.getWorkingType();
        boolean sameWorkingType = existing != null && desiredWorkingType.equalsIgnoreCase(existingWorkingType);
        // 固定保护价在该持仓生命周期内冻结，保证金波动不能驱动撤单重挂；价格源变化则必须替换旧单。
        if (working && sameWorkingType && existing.getStopPrice() != null) {
            stopPrice = existing.getStopPrice();
        }
        boolean sameCurrentTarget = working && sameWorkingType && (wholeLeg || sameTarget(existing, "STOP_MARKET", quantity, stopPrice));
        if (working && sameWorkingType && targetLease.get() != null) {
            targetLease.get().confirmed(existing, 0);
            if (!sameCurrentTarget) {
                cancelSuperseded(credentialId, position.getId(), position.getProtectionCycleKey(), "HARD_STOP", existing.getId(), live);
            }
        }
        if (sameCurrentTarget) {
            cancelSuperseded(credentialId, position.getId(), position.getProtectionCycleKey(), "HARD_STOP", existing.getId(), live);
            return existing;
        }
        // 新保护确认后才撤旧，下单或确认失败时保留旧保护。
        logReplacement(position, "HARD_STOP", existing, quantity, stopPrice, working);
        QuantProtectionOrder replacement = placeProtection(credentialId, position, "HARD_STOP", "STOP_MARKET", quantity, stopPrice, live);
        if (existing != null && !cancelOne(credentialId, existing, live)) {
            throw new IllegalStateException("新硬止损已生效，旧硬止损撤销失败，等待对账");
        }
        cancelSuperseded(credentialId, position.getId(), position.getProtectionCycleKey(), "HARD_STOP", replacement.getId(), live);
        return replacement;
    }

    private static boolean isUnifiedProtection(QuantPosition position) {
        return position.getProtectionPolicyVersion() != null && position.getProtectionPolicyVersion() >= 2;
    }

    private static String protectionWorkingType(QuantPosition position) {
        return Integer.valueOf(3).equals(position.getProtectionPolicyVersion()) || Integer.valueOf(4).equals(position.getProtectionPolicyVersion()) ? "MARK_PRICE" : "CONTRACT_PRICE";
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
        BigDecimal price = "MARK_PRICE".equals(protectionWorkingType(position))
            ? StrategyProtectionPolicy.markPriceForReturn(position.getEntryPrice(), position.getPositionSide(), marginLossRatio.negate(),
                position.getLeverage() == null ? 1 : position.getLeverage())
            : StrategyProtectionPolicy.contractPriceForReturn(position.getEntryPrice(), position.getPositionSide(), marginLossRatio.negate(),
                position.getLeverage() == null ? 1 : position.getLeverage());
        if (price.signum() <= 0) {
            throw new IllegalArgumentException("计算出的硬止损价格无效");
        }
        return price;
    }

    /**
     * 同步策略保护单：各策略阶梯止损由自身已达到的最高阶梯独立驱动。
     * 只有目标发生变化才撤旧挂新，高频实时价不会持续打 REST。
     */
    @Override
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
        syncStrategyProtections(credentialId, position, initialPositionQuantity, desiredSignals, firstRemaining,
            firstLocalExecuted, live, true);
    }

    public boolean syncStrategyProtections(Long credentialId, QuantPosition position, BigDecimal initialPositionQuantity, List<ProtectionSignal> desiredSignals,
                                        BigDecimal firstRemaining, BigDecimal firstLocalExecuted, boolean live, boolean enforceExecutableSplit) {
        if (!validPosition(position)) {
            return false;
        }
        List<ProtectionSignal> desired = desiredSignals == null ? List.of() : desiredSignals;
        if (targets != null && ((desired.stream().noneMatch(signal -> signal != null && Set.of("STEP_TP", "DUAL_HEDGE_STEP_SL").contains(signal.type()))
                && confirmedStep(credentialId, position) > 0)
            || (Integer.valueOf(3).equals(position.getProtectionPolicyVersion())
                && desired.stream().noneMatch(signal -> signal != null && "DUAL_HEDGE_STEP_SL".equals(signal.type()))
                && confirmedProtectionStep(credentialId, position, "DUAL_HEDGE_STEP_SL") > 0))) {
            throw new IllegalStateException("已确认阶梯保护不能被移除，先核实阶梯状态事实");
        }
        Set<String> desiredTypes = new HashSet<>();
        RuntimeException syncFailure = null;
        boolean confirmed = true;
        for (ProtectionSignal signal : desired) {
            if (signal == null || signal.type() == null || !STRATEGY_PROTECTION_TYPES.contains(signal.type())) {
                continue;
            }
            if (isUnifiedProtection(position) && !Set.of("FIRST_TP", "STEP_TP", "DUAL_HEDGE_STEP_SL").contains(signal.type())) {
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
                confirmed &= coordinated(credentialId, position, signal.type(), () ->
                    syncStrategyProtectionTarget(credentialId, position, initialPositionQuantity, signal, firstRemaining, firstLocalExecuted, live, enforceExecutableSplit));
            } catch (RuntimeException ex) {
                if (syncFailure == null) {
                    syncFailure = ex;
                } else if (syncFailure != ex) {
                    syncFailure.addSuppressed(ex);
                }
            }
        }
        if (syncFailure != null) {
            // 每个目标独立尝试；任何目标未确认时保留所有旧保护。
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
        return confirmed && !desiredTypes.isEmpty();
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
            String candidateWorkingType = candidate.getWorkingType() == null ? "CONTRACT_PRICE" : candidate.getWorkingType();
            if (type.equals(candidate.getProtectionType()) || !"WORKING".equals(candidate.getStatus())
                || !protectionWorkingType(position).equalsIgnoreCase(candidateWorkingType)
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
            if (Set.of("STEP_TP", "DUAL_HEDGE_STEP_SL").contains(old.getProtectionType())
                || isUnifiedProtection(position) && "HARD_STOP".equals(old.getProtectionType())
                || !"STOP_MARKET".equalsIgnoreCase(old.getOrderType()) || old.getStopPrice() == null) {
                continue;
            }
            if (Boolean.TRUE.equals(old.getClosePosition())) continue;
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
    private boolean syncStrategyProtectionTarget(Long credentialId, QuantPosition position, BigDecimal initialPositionQuantity, ProtectionSignal signal, BigDecimal firstRemaining,
                                              BigDecimal firstLocalExecuted, boolean live, boolean enforceExecutableSplit) {
        boolean hybridStep = position.isNativeWholeLegHardStop() && "DUAL_HEDGE_STEP_SL".equals(signal.type());
        BigDecimal baseQty = signal.quantityBase() == ProtectionSignal.QuantityBase.INITIAL && initialPositionQuantity != null ? initialPositionQuantity : position.getQuantity();
        BigDecimal targetQty = baseQty.multiply(signal.quantityRate() == null ? BigDecimal.ONE : signal.quantityRate());
        boolean firstWasWorking = false;
        FirstProfitFacts firstFacts = null;
        if ("FIRST_TP".equals(signal.type())) {
            if (firstRemaining != null && firstRemaining.signum() <= 0) {
                return false;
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
                if (Integer.valueOf(3).equals(position.getProtectionPolicyVersion()) && enforceExecutableSplit
                    && firstRemaining != null && firstRemaining.signum() > 0 && targetQty.signum() == 0
                    && !firstFacts.working() && firstFacts.executed().signum() > 0) {
                    // Native first-profit was proved; the strategy ledger has not yet consumed it.
                    // Do not report a missing first-profit order or create a replacement.
                    throw new ProtectionExecutionPendingException("首次止盈已成交，等待本周期成交归属与余仓核验",
                        firstFacts.oldestExecutedTriggerMillis());
                }
            } else {
                BigDecimal originalTarget = targetQty;
                if (firstRemaining != null) {
                    targetQty = firstRemaining;
                }
                // Legacy positions also emitted FIRST_TP. Repair historical MISSING markers before a replacement,
                // and keep accounting for any recovered partial fill if the legacy strategy state still lags.
                if (live && position.getProtectionCycleKey() != null
                    && (enforceExecutableSplit ? targetQty.signum() > 0
                        : normalizeQuantity(credentialId, position.getSymbol(), targetQty.min(position.getQuantity()), true).signum() > 0)
                    && mapper.selectCount(new LambdaQueryWrapper<QuantProtectionOrder>()
                        .eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionId, position.getId())
                        .eq(QuantProtectionOrder::getPositionCycleKey, position.getProtectionCycleKey())
                        .eq(QuantProtectionOrder::getProtectionType, "FIRST_TP")
                        .and(q -> q.eq(QuantProtectionOrder::getStatus, "MISSING").or()
                            .in(QuantProtectionOrder::getStatus, "FINISHED", "CANCELED", "EXPIRED")
                            .gt(QuantProtectionOrder::getExecutedQuantity, BigDecimal.ZERO))) > 0L) {
                    firstFacts = firstProfitFacts(credentialId, position);
                    firstWasWorking = firstFacts.working();
                    BigDecimal remaining = normalizeQuantity(credentialId, position.getSymbol(), originalTarget, true)
                        .subtract(firstFacts.executed())
                        .subtract(firstLocalExecuted == null ? BigDecimal.ZERO : firstLocalExecuted.max(BigDecimal.ZERO))
                        .max(BigDecimal.ZERO);
                    targetQty = targetQty.min(remaining);
                }
            }
        }
        targetQty = targetQty.min(position.getQuantity());
        if (targetQty.signum() <= 0) {
            return false;
        }
        // The exact first-profit lookup above remains mandatory. If the residual cannot be
        // independently executed, leave any existing intent untouched and keep other protection targets.
        targetQty = live && enforceExecutableSplit && "FIRST_TP".equals(signal.type())
            ? QuantityNormalizer.executablePartialCloseQuantity(targetQty, position.getQuantity(), rule(credentialId, position.getSymbol()))
            : normalizeQuantity(credentialId, position.getSymbol(), targetQty, live);
        if (targetQty.signum() == 0) return false;
        BigDecimal triggerPrice = normalizeProtectionPrice(credentialId, position, signal.triggerPrice(), signal.orderType(), live);
        if (targetQty.signum() <= 0 || triggerPrice == null || triggerPrice.signum() <= 0) {
            return false;
        }

        // Binance rejects two same-side closePosition STOP orders with -4130.
        // Keep the original whole-leg hard stop; the staircase must cover the exact remainder
        // using quantity. Never claim full coverage when step-size rounding loses quantity.
        if (hybridStep && targetQty.compareTo(position.getQuantity()) != 0) {
            throw new IllegalStateException("Hybrid staircase quantity cannot exactly cover the verified remainder");
        }
        QuantProtectionOrder existing = findActive(credentialId, position, signal.type());
        if (live && "STEP_TP".equals(signal.type()) && position.getProtectionCycleKey() != null
            && (existing == null || existing.getExchangeOrderId() == null && "REJECTED".equals(existing.getStatus()))
            && "TESTNET".equals(executionApplicationService.requireExchangeCredential(credentialId).runMode())) {
            requireNoSettlingFullStep(credentialId, position);
        }
        boolean existingWholeLeg = existing != null && Boolean.TRUE.equals(existing.getClosePosition());
        if (existingWholeLeg && !hybridStep) {
            throw new IllegalStateException("Protection mode differs from frozen cycle");
        }
        int effectiveStep = signal.stepIndex();
        if (existing == null && firstWasWorking) {
            // 查询时仍活动的首平突然离开活动集合，可能刚成交；下一轮重核终态，绝不能创建第二份意图。
            throw new ProtectionExecutionPendingException();
        }
        ExchangeGateway.ProtectionOrderSnapshot verifiedFirstProfit = existing == null || firstFacts == null
            ? null : firstFacts.workingOrders().get(existing.getId());
        boolean working = existing != null && (!live || (verifiedFirstProfit == null
            ? confirmOnExchange(credentialId, existing, true, position.getQuantity())
            : confirmVerifiedActiveProtection(credentialId, existing, verifiedFirstProfit)));
        if ("DUAL_HEDGE_STEP_SL".equals(signal.type())) {
            int existingStep = existing == null || existing.getStepIndex() == null ? 0 : existing.getStepIndex();
            var durable = targetLease.get() == null ? null : targetLease.get().state();
            int confirmedStep = durable == null ? 0 : durable.confirmedStep();
            int previousStep = Math.max(existingStep, confirmedStep);
            BigDecimal previousPrice = existing != null && existingStep > 0 ? existing.getStopPrice() : null;
            if (durable != null && confirmedStep > 0 && durable.stepIndex() == confirmedStep && durable.triggerPrice() != null) {
                previousPrice = previousPrice == null ? durable.triggerPrice() : "SHORT".equalsIgnoreCase(position.getPositionSide())
                    ? previousPrice.min(durable.triggerPrice()) : previousPrice.max(durable.triggerPrice());
            }
            if (previousStep > 0 && previousPrice == null && effectiveStep <= previousStep) {
                throw new IllegalStateException("已确认阶梯缺少精确原触发价，拒绝降阶或盲目重挂");
            }
            if (previousPrice != null) {
                // Same or lower rung keeps the old price; upgrades can only tighten. Quantity repairs keep that price.
                triggerPrice = effectiveStep <= previousStep ? previousPrice : "SHORT".equalsIgnoreCase(position.getPositionSide())
                    ? triggerPrice.min(previousPrice) : triggerPrice.max(previousPrice);
            }
            effectiveStep = Math.max(effectiveStep, previousStep);
        }
        if (working && existing.getStopPrice() != null && (signal.orderType() == null || signal.orderType().equalsIgnoreCase(existing.getOrderType()))) {
            if (!Set.of("STEP_TP", "DUAL_HEDGE_STEP_SL").contains(signal.type())) {
                triggerPrice = existing.getStopPrice();
            } else {
                // 阶梯只能收紧，数量调整也必须保留已经锁定的更优价格。
                triggerPrice = "SHORT".equalsIgnoreCase(position.getPositionSide()) ? triggerPrice.min(existing.getStopPrice()) : triggerPrice.max(existing.getStopPrice());
            }
        }
        if (working && existingWholeLeg && mapper.countOpenWholeLegHardStopOwner(existing.getId()) != 1) {
            throw new IllegalStateException("Whole-leg staircase owner is unverified");
        }
        if (working && sameTarget(existing, signal.orderType(), existingWholeLeg ? existing.getQuantity() : targetQty, triggerPrice)) {
            if (targetLease.get() != null) {
                targetLease.get().confirmed(existing, Math.max(effectiveStep, existing.getStepIndex() == null ? 0 : existing.getStepIndex()));
            }
            cancelSuperseded(credentialId, position.getId(), position.getProtectionCycleKey(), signal.type(), existing.getId(), live);
            return true;
        }
        if (working && targetLease.get() != null) {
            // A previous replacement can still have an unconfirmed cleanup. Keep the current
            // strongest order in place, resolve prior duplicates before reserving another version.
            targetLease.get().confirmed(existing, existing.getStepIndex() == null ? 0 : existing.getStepIndex());
            cancelSuperseded(credentialId, position.getId(), position.getProtectionCycleKey(), signal.type(), existing.getId(), live);
        }
        logReplacement(position, signal.type(), existing, targetQty, triggerPrice, working);
        if ("FIRST_TP".equals(signal.type()) && existing != null) {
            // 分批止盈先停旧单。全量止损的“先新后旧”不能用于固定首平目标，否则撤单竞争会重复减仓。
            if (!cancelOne(credentialId, existing, live)) {
                throw new IllegalStateException("首次止盈旧单撤销结果未知，等待恢复");
            }
            if (existing.getExecutedQuantity() != null && existing.getExecutedQuantity().signum() > 0) {
                throw new ProtectionExecutionPendingException();
            }
            existing = null;
        }
        QuantProtectionOrder replacement = placeProtection(credentialId, position, signal.type(), signal.orderType(), targetQty, triggerPrice, live, effectiveStep);
        if (existing != null && !cancelOne(credentialId, existing, live)) {
            throw new IllegalStateException("新保护已生效，旧保护撤销失败: " + signal.type());
        }
        cancelSuperseded(credentialId, position.getId(), position.getProtectionCycleKey(), signal.type(), replacement.getId(), live);
        return !live || "WORKING".equals(replacement.getStatus());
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
        ExchangeGateway.Credential credential = executionApplicationService.requireExchangeCredential(credentialId);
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
        boolean wholeLeg = position.isNativeWholeLegHardStop() && "HARD_STOP".equals(protectionType);
        if (wholeLeg && (!live || !"TESTNET".equals(credential.runMode())
            || !position.getPositionSide().equals(exchangePositionSide) || !"STOP_MARKET".equals(normalizedOrderType)
            || !"MARK_PRICE".equals(protectionWorkingType(position)))) {
            throw new org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException("Whole-leg hard stop requires a frozen TESTNET hedge leg");
        }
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
                .eq(wholeLeg, QuantProtectionOrder::getClosePosition, true)
                .and(!wholeLeg, w -> w.isNull(QuantProtectionOrder::getClosePosition).or().eq(QuantProtectionOrder::getClosePosition, false))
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
            if (wholeLeg) entity.setClosePosition(true);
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
            int affected = entity.getId() == null ? mapper.insert(entity) : mapper.updateById(entity);
            if (affected != 1 || entity.getId() == null) {
                throw new IllegalStateException("保护单意图未可靠持久化，拒绝发送交易所请求");
            }
        } else {
            QuantProtectionOrder previous = findActive(credentialId, position, protectionType);
            targetLease.get().prepare(entity, stepIndex, previous, row -> {
                int affected = row.getId() == null ? mapper.insert(row) : mapper.updateById(row);
                if (affected != 1 || row.getId() == null) {
                    throw new IllegalStateException("保护意图持久化失败");
                }
            });
        }
        if (live) {
            if (org.dromara.quant.execution.TradeTimingTelemetry.enabled(credential.runMode())) {
                org.dromara.quant.execution.TradeTimingTelemetry.stage(credential.runMode(),"PROTECTION_INTENT_PREPARED", entity.getStrategyInstanceId(), null,
                    entity.getPositionSide(), entity.getPositionId(), entity.getPositionCycleKey(), entity.getStepIndex(),
                    clientAlgoId, null, entity.getProtectionType());
            }
        }
        log.info("止盈止损提交: accountId={}, positionId={}, symbol={}, direction={}, protectionType={}, orderType={}, quantity={}, triggerPrice={}, clientAlgoId={}, runMode={}",
            credentialId, position.getId(), position.getSymbol(), position.getPositionSide(), protectionType, entity.getOrderType(), quantity, stopPrice, clientAlgoId,
            credential.runMode());
        try {
            checkTargetLeaseBeforeDispatch();
            ExchangeGateway.ProtectionOrderResult result = submitProtected(credentialId, entity, new ExchangeGateway.ProtectionOrderRequest(credential, position.getSymbol(),
                "SHORT".equalsIgnoreCase(position.getPositionSide()) ? "BUY" : "SELL", exchangePositionSide, entity.getOrderType(), wholeLeg ? null : quantity, stopPrice, clientAlgoId, live,
                entity.getWorkingType() == null ? "CONTRACT_PRICE" : entity.getWorkingType(), wholeLeg));
            entity.setExchangeOrderId(result.orderId());
            if (!live) {
                entity.setStatus("PAPER_ACCEPTED");
                if (mapper.updateById(entity) != 1) {
                    throw new IllegalStateException("模拟保护单已提交但本地状态未可靠写入");
                }
                log.info("止盈止损模拟设置完成: symbol={}, protectionType={}, clientAlgoId={}, quantity={}, triggerPrice={}", entity.getSymbol(), protectionType, clientAlgoId, quantity,
                    stopPrice);
            } else {
                long confirmStarted = System.nanoTime();
                if (!confirmOnExchange(credentialId, entity, true)) {
                    throw new IllegalStateException("Binance 保护单尚未确认生效");
                }
                if (org.dromara.quant.execution.TradeTimingTelemetry.enabled(credential.runMode())) {
                    org.dromara.quant.execution.TradeTimingTelemetry.stage(credential.runMode(),"PROTECTION_EXCHANGE_CONFIRMED", entity.getStrategyInstanceId(), null,
                        entity.getPositionSide(), entity.getPositionId(), entity.getPositionCycleKey(), entity.getStepIndex(),
                        clientAlgoId, result.orderId(), entity.getProtectionType());
                }
                log.info("保护单提交后确认耗时 accountId={} symbol={} protectionType={} clientAlgoId={} exchangeOrderId={} confirmMs={}",
                    credentialId, entity.getSymbol(), protectionType, clientAlgoId, result.orderId(),
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - confirmStarted));
            }
        } catch (RuntimeException ex) {
            if (ex instanceof ProtectionIntentChangedException) {
                throw ex;
            }
            entity.setStatus(protectionFailureStatus(ex));
            String failureSummary = ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException
                || ex instanceof org.dromara.quant.execution.LiveOrderDispatcher.DispatchBlockedException ? ex.getMessage() : ex.getClass().getSimpleName();
            String outcome = "NOT_SENT".equals(entity.getStatus()) ? "止盈止损未发送"
                : "REJECTED".equals(entity.getStatus()) ? "止盈止损被交易所明确拒绝"
                : ex instanceof ProtectionConfirmationPendingException ? "止盈止损提交回执已收到，等待交易所精确确认"
                : "止盈止损提交或确认失败，结果待对账";
            log.warn("{}: accountId={}, positionId={}, symbol={}, protectionType={}, clientAlgoId={}, exchangeOrderId={}, quantity={}, triggerPrice={}, " +
                "runMode={}, errorType={}, failure={}", outcome, credentialId, position.getId(), position.getSymbol(), protectionType, clientAlgoId, entity.getExchangeOrderId(), quantity, stopPrice,
                credential.runMode(), ex.getClass().getSimpleName(), failureSummary);
            mapper.updateById(entity);
            if (("NOT_SENT".equals(entity.getStatus()) || "REJECTED".equals(entity.getStatus())) && targetLease.get() != null) {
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
        long dispatchStarted = System.nanoTime();
        var dispatcher = requireLiveDispatcher();
        String dispatchKey = "PROT_CREATE:" + local.getId() + ":" + UUID.randomUUID();
        LiveOrderDispatcher.Ticket ticket;
        try {
            ticket = "LIVE".equalsIgnoreCase(runMode)
                ? dispatcher.beginHedgeProtection(credentialId, local.getSymbol(), dispatchKey, "PROTECT_CREATE",
                    local.getClientOrderId(), local.getPositionId(), local.getPositionCycleKey(), local.getPositionSide())
                : null;
            if (ticket == null) ticket = dispatcher.begin(credentialId, local.getSymbol(), dispatchKey, "PROTECT_CREATE", local.getClientOrderId(), null, null);
        } catch (LiveOrderDispatcher.DispatchBlockedException blocked) {
            if ("TESTNET".equals(runMode)) recoverObsoleteCancelBlockingProtection(credentialId, local.getSymbol(), request.credential());
            throw blocked; // new protection was not sent; next exact wake re-evaluates its target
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
            if (request.closePosition() && (!Boolean.TRUE.equals(local.getClosePosition())
                || !"TESTNET".equals(runMode) || mapper.countOpenWholeLegHardStopOwner(local.getId()) != 1)) {
                if (Boolean.TRUE.equals(local.getClosePosition()) && "TESTNET".equals(runMode)
                    && "HARD_STOP".equals(local.getProtectionType())) {
                    throw new WholeLegHardStopOwnerNotVerifiedException();
                }
                throw new org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException("Whole-leg hard stop owner/cycle not verified");
            }
            if (Boolean.TRUE.equals(local.getClosePosition()) != request.closePosition()) {
                throw new org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException("Whole-leg intent mode mismatch");
            }
            if (("FIRST_TP".equals(local.getProtectionType()) || "HARD_STOP".equals(local.getProtectionType()))
                && "dual_hedge_slope".equals(mapper.ownerPlugin(local.getId()))) {
                if ("FIRST_TP".equals(local.getProtectionType()) && mapper.countOpenDualHedgeOwner(local.getId()) != 1) {
                    throw new org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException("双向首次止盈的持仓周期已变化或有平仓在途，保护单未发送");
                }
                if ("HARD_STOP".equals(local.getProtectionType()) && "MARK_PRICE".equals(request.workingType())) {
                    verifyHardStopNotAlreadyCrossed(request);
                    checkTargetLease();
                }
            }
            attempted = true;
            long requestStarted = System.nanoTime();
            var result = gateway.placeProtectionOrder(request);
            long receivedAt = System.nanoTime();
            if (result == null || result.orderId() == null || result.orderId() <= 0 || !local.getClientOrderId().equals(result.clientOrderId())) {
                throw new IllegalStateException("Binance 保护单回执缺少准确订单 ID 或客户端标识");
            }
            local.setExchangeOrderId(result.orderId());
            if (mapper.updateById(local) != 1) {
                throw new IllegalStateException("Binance 已接受保护单，但本地意图未可靠写入");
            }
            dispatcher.acknowledged(ticket, result.orderId());
            finished = true;
            if (org.dromara.quant.execution.TradeTimingTelemetry.enabled(request.credential()==null?null:request.credential().runMode())) {
                org.dromara.quant.execution.TradeTimingTelemetry.stage(request.credential().runMode(),"PROTECTION_ACK_PERSISTED", local.getStrategyInstanceId(), null,
                    local.getPositionSide(), local.getPositionId(), local.getPositionCycleKey(), local.getStepIndex(),
                    local.getClientOrderId(), result.orderId(), local.getProtectionType());
            }
            log.info("保护单创建回执耗时 accountId={} symbol={} protectionType={} clientAlgoId={} exchangeOrderId={} preRequestMs={} requestMs={} persistAckMs={}",
                credentialId, local.getSymbol(), local.getProtectionType(), local.getClientOrderId(), result.orderId(),
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(requestStarted - dispatchStarted),
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(receivedAt - requestStarted),
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - receivedAt));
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

    @Override
    public StrategyProtectionCapability.CloseDecisionMark recentCloseDecisionMark(String mode, String symbol) {
        if (!("LIVE".equalsIgnoreCase(mode) || "TESTNET".equalsIgnoreCase(mode)) || marketStreamHub == null) return null;
        try {
            Long offset = gateway.cachedExchangeTimeOffsetMillis(mode);
            if (offset == null) return null;
            var now = java.time.Instant.now().plusMillis(offset);
            var sample = marketStreamHub.protectionPriceAt(mode, symbol, now);
            return sample != null && freshProtectionMark(sample.markPrice(), sample.markPriceTime(), now)
                ? new StrategyProtectionCapability.CloseDecisionMark(sample.markPrice(), sample.markPriceTime()) : null;
        } catch (RuntimeException unavailable) { return null; }
    }

    private void verifyHardStopNotAlreadyCrossed(ExchangeGateway.ProtectionOrderRequest request) {
        BigDecimal mark;
        java.time.Instant observedAt;
        try {
            String mode = request.credential().runMode();
            var now = java.time.Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(mode));
            var stream = marketStreamHub == null ? null : marketStreamHub.protectionPriceAt(mode, request.symbol(), now);
            if (stream != null && freshProtectionMark(stream.markPrice(), stream.markPriceTime(), now)) {
                org.dromara.quant.execution.TradeTimingTelemetry.observeRead(mode,"PROTECTION_PRECHECK_MARK",
                    "REUSED_WS", request.clientOrderId(), null, () -> stream);
                mark = stream.markPrice();
                observedAt = stream.markPriceTime();
            } else {
                var rest = org.dromara.quant.execution.TradeTimingTelemetry.observeRead(mode,"PROTECTION_PRECHECK_MARK",
                    "REQUEST", request.clientOrderId(), null, () -> gateway.queryMarkPriceForProtection(mode, request.symbol()));
                now = java.time.Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(mode));
                if (rest == null || !request.symbol().equalsIgnoreCase(rest.symbol())
                    || !freshProtectionMark(rest.markPrice(), rest.observedAt(), now)) {
                    return;
                }
                mark = rest.markPrice();
                observedAt = rest.observedAt();
            }
        } catch (RuntimeException unavailable) {
            // A missing quote is not evidence of a stop crossing; leave the exchange's rejection guard intact.
            log.debug("硬止损提交前标记价不可用，仍由交易所核验 symbol={}", request.symbol());
            return;
        }
        int comparison = mark.compareTo(request.stopPrice());
        if (("SELL".equals(request.side()) && comparison <= 0) || ("BUY".equals(request.side()) && comparison >= 0)) {
            throw new HardStopAlreadyCrossedException(mark, observedAt);
        }
    }

    private static boolean freshProtectionMark(BigDecimal mark, java.time.Instant observed, java.time.Instant now) {
        return mark != null && mark.signum() > 0 && observed != null && !observed.isAfter(now)
            && !observed.isBefore(now.minusMillis(1000L));
    }

    public static final class WholeLegHardStopOwnerNotVerifiedException extends org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException {
        public WholeLegHardStopOwnerNotVerifiedException() {
            super("Whole-leg hard stop owner/cycle not verified");
        }
    }

    public static final class HardStopAlreadyCrossedException extends org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException {
        private final BigDecimal mark;
        private final java.time.Instant observedAt;
        public HardStopAlreadyCrossedException() { this(null, null); }
        public HardStopAlreadyCrossedException(BigDecimal mark, java.time.Instant observedAt) {
            super("提交前的新鲜标记价已越过硬止损线，未发送条件委托");
            this.mark = mark;
            this.observedAt = observedAt;
        }
        public BigDecimal mark() { return mark; }
        public java.time.Instant observedAt() { return observedAt; }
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
        var credential = executionApplicationService.requireExchangeCredential(credentialId);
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
        if ("TESTNET".equals(runMode) && local.getId() != null && local.getExchangeOrderId() == null) {
            // A previous sibling in this loop can have completed the UNKNOWN create.
            // Never use the stale list element to start a new cancel of a terminal intent.
            var persisted = mapper.selectById(local.getId());
            if (persisted != null && retiredProtection(persisted.getStatus())) {
                if (!sameFlatSiblingScope(local, persisted) || !Objects.equals(local.getClientOrderId(), persisted.getClientOrderId())
                    || persisted.getExchangeOrderId() != null || persisted.getExecutedQuantity() == null
                    || persisted.getExecutedQuantity().signum() != 0) return false;
                var dispatcher = requireLiveDispatcher();
                if (dispatcher.activeProtectionTicket(credentialId, local.getSymbol(), local.getClientOrderId(), "PROTECT_CREATE") != null) return false;
                String cancel = dispatcher.activeProtectionTicket(credentialId, local.getSymbol(), local.getClientOrderId(), "PROTECT_CANCEL");
                if (cancel != null && !recoverSupersededProtectionCancel(
                    dispatcher.activeDispatchByKey(credentialId, local.getSymbol(), cancel), persisted, credential)) return false;
                markTerminalTargetReference(credentialId, persisted);
                return true;
            }
            if (retiredProtection(local.getStatus())) return false;
            if (persisted != null && sameFlatSiblingScope(local, persisted)
                && Objects.equals(local.getClientOrderId(), persisted.getClientOrderId())
                && "UNKNOWN".equals(persisted.getStatus())
                && recoverFlatUnknownHardStopCreate(credentialId, persisted, credential)) {
                local.setStatus("SUPERSEDED");
                markTerminalTargetReference(credentialId, persisted);
                return true;
            }
        }
        boolean exchangeBacked = !"PAPER".equals(runMode);
        if (!exchangeBacked) {
            gateway.cancelProtectionOrder(new ExchangeGateway.CancelProtectionOrderRequest(credential, local.getExchangeOrderId(), local.getClientOrderId(), false));
            local.setStatus("CANCELED");
            if (mapper.updateById(local) != 1) {
                return false;
            }
            markTerminalTargetReference(credentialId, local);
            return true;
        }
        var dispatcher = requireLiveDispatcher();
        // Recover the same ticket and exact order. Only a verified unfilled working
        // order and an UNKNOWN (not DISPATCHING) ticket permit retrying its cancellation.
        String unresolved = dispatcher.activeProtectionTicket(credentialId, local.getSymbol(), local.getClientOrderId(), "PROTECT_CANCEL");
        if (unresolved != null) {
            try {
                Long terminalAlgoId = persistVerifiedCancelledProtection(credentialId, local, credential, allowedTerminalStatuses, requireUnfilled, unresolved);
                if (terminalAlgoId == null) {
                    log.warn("未知保护撤单尚无可释放派发票据的精确终态事实: accountId={}, symbol={}, clientAlgoId={}, runMode={}", credentialId, local.getSymbol(),
                        local.getClientOrderId(), credential.runMode());
                    return false;
                }
                boolean recovered = dispatcher.recoveredFromExchange(credentialId, local.getSymbol(), unresolved, local.getClientOrderId(), terminalAlgoId);
                return requireUnfilled && "FINISHED".equalsIgnoreCase(local.getStatus()) ? false : recovered;
            } catch (RuntimeException ex) {
                log.warn("既有保护撤单仍未知，继续保留调度占用: accountId={}, symbol={}, clientAlgoId={}, runMode={}, errorType={}", credentialId, local.getSymbol(),
                    local.getClientOrderId(), credential.runMode(), ex.getClass().getSimpleName());
                return false;
            }
        }
        final LiveOrderDispatcher.Ticket ticket;
        try {
            String dispatchKey = "PROT_CANCEL:" + local.getId() + ":" + UUID.randomUUID();
            var scoped = "LIVE".equalsIgnoreCase(credential.runMode())
                ? dispatcher.beginHedgeProtection(credentialId, local.getSymbol(), dispatchKey, "PROTECT_CANCEL",
                    local.getClientOrderId(), local.getPositionId(), local.getPositionCycleKey(), local.getPositionSide())
                : null;
            ticket = scoped != null ? scoped : dispatcher.begin(credentialId, local.getSymbol(), dispatchKey, "PROTECT_CANCEL", local.getClientOrderId(), null, null);
        } catch (LiveOrderDispatcher.DispatchBlockedException blocked) {
            // Recover the ticket that owns this account-symbol slot, not the new cancel request.
            // The exchange request for the new cancel has not been sent.
            int recovered = recoverUnresolvedProtectionCancels(credentialId, local.getSymbol());
            if (recovered == 0 && "TESTNET".equals(runMode) && recoverFlatSiblingWhileCreateUnknown(credentialId, local, credential)) {
                return true;
            }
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
            } catch (org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException
                     | org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException notSent) {
                // Scheduler rejected before chain.proceed(): no cancel was sent. Keep the
                // old order and its target reference; only release this new dispatch ticket.
                dispatcher.notSent(ticket);
                finished = true;
                log.info("保护撤单请求明确未发送，保留旧保护单并等待重试 accountId={} symbol={} clientAlgoId={}",
                    credentialId, local.getSymbol(), local.getClientOrderId());
                return false;
            } catch (RuntimeException ex) {
                // A cancel can race with a fill: the exact Binance snapshot decides,
                // not the transport exception or absence from an open-order list.
            }
            Long terminalAlgoId = persistVerifiedCancelledProtection(credentialId, local, credential, allowedTerminalStatuses, requireUnfilled);
            if (terminalAlgoId == null) {
                return false;
            }
            dispatcher.acknowledged(ticket, terminalAlgoId);
            finished = true;
            return !(requireUnfilled && "FINISHED".equalsIgnoreCase(local.getStatus()));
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
     * Algo FINISHED is a triggered execution, not a cancellation. Persist exact terminal child
     * fills; release dispatch only when prior and current protection fills close the whole position.
     */
    private Long persistVerifiedTriggeredProtection(Long credentialId, QuantProtectionOrder local, ExchangeGateway.Credential credential) {
        ExchangeGateway.ProtectionOrderSnapshot actual = org.dromara.quant.execution.TradeTimingTelemetry.observeRead(credential==null?null:credential.runMode(),
            "EXISTING_PROTECTION_VERIFY", "REQUEST", local.getClientOrderId(), local.getExchangeOrderId(),
            () -> gateway.queryProtectionOrder(credential, local.getExchangeOrderId(), local.getClientOrderId(),
                local.getSymbol(), local.getCreatedAtEpochMillis()));
        return persistVerifiedTriggeredProtection(credentialId, local, credential, actual);
    }

    private Long persistVerifiedTriggeredProtection(Long credentialId, QuantProtectionOrder local, ExchangeGateway.Credential credential,
                                                     ExchangeGateway.ProtectionOrderSnapshot actual) {
        return persistVerifiedTriggeredProtection(credentialId, local, credential, actual,
            () -> queryProtectionChild(credential, local, actual));
    }

    /** Reuse an exact child read only within the same terminal Algo verification, never across cycles or calls. */
    private Long persistVerifiedTriggeredProtection(Long credentialId, QuantProtectionOrder local, ExchangeGateway.Credential credential,
                                                     ExchangeGateway.ProtectionOrderSnapshot actual,
                                                     java.util.function.Supplier<ExchangeGateway.OrderSnapshot> childReader) {
        return persistVerifiedTriggeredProtection(credentialId, local, credential, actual, childReader, false);
    }

    private Long persistVerifiedTriggeredProtection(Long credentialId, QuantProtectionOrder local, ExchangeGateway.Credential credential,
                                                     ExchangeGateway.ProtectionOrderSnapshot actual,
                                                     java.util.function.Supplier<ExchangeGateway.OrderSnapshot> childReader,
                                                     boolean requireBoundChild) {
        boolean wholeLeg = Boolean.TRUE.equals(local.getClosePosition());
        if (actual == null || !"FINISHED".equalsIgnoreCase(actual.status()) || actual.algoId() == null || actual.algoId() <= 0
            || actual.actualOrderId() == null || actual.actualOrderId() <= 0
            || !Objects.equals(local.getClientOrderId(), actual.clientAlgoId())
            || local.getExchangeOrderId() != null && !local.getExchangeOrderId().equals(actual.algoId())
            || local.getSymbol() == null || !local.getSymbol().equalsIgnoreCase(actual.symbol())
            || local.getPositionSide() == null
            || !("SHORT".equalsIgnoreCase(local.getPositionSide()) ? "BUY" : "SELL").equalsIgnoreCase(actual.side())
            || !("BOTH".equalsIgnoreCase(actual.positionSide()) || local.getPositionSide().equalsIgnoreCase(actual.positionSide()))
            || local.getOrderType() == null || !local.getOrderType().equalsIgnoreCase(actual.type())
            || !matchesWorkingType(local, actual)
            || local.getStopPrice() == null || actual.triggerPrice() == null || local.getStopPrice().compareTo(actual.triggerPrice()) != 0
            || !matchesReduceOnly(actual.positionSide(), actual.reduceOnly())
            || (wholeLeg ? !WholeLegHardStopEvidence.terminalParent(local, actual, credential.runMode())
                : Boolean.TRUE.equals(actual.closePosition()) || actual.quantity() == null || actual.quantity().signum() <= 0)) {
            throw new IllegalStateException("Algo 触发终态与本地保护单身份或参数不一致");
        }
        if (local.getPositionId() == null || local.getPositionCycleKey() == null || local.getQuantity() == null) {
            throw new IllegalStateException("保护单缺少持仓周期或原始数量，无法证明 Algo 剩余数量");
        }
        BigDecimal priorExecuted = priorReductionForTriggeredAlgo(credentialId, local, actual);
        BigDecimal expectedRemaining = local.getQuantity().subtract(priorExecuted);
        boolean quantityMatches = expectedRemaining.signum() > 0 && (wholeLeg
            ? actual.quantity() == null || actual.quantity().signum() == 0 || expectedRemaining.compareTo(actual.quantity()) == 0
            : expectedRemaining.compareTo(actual.quantity()) == 0);
        if (!quantityMatches) {
            throw new IllegalStateException("Algo 数量变化无法由当前 Algo 创建后已确认的保护成交解释；localQuantity=" + local.getQuantity()
                + "; provenPriorReduction=" + priorExecuted + "; algoQuantity=" + actual.quantity()
                + "; algoCreateTime=" + actual.createTime());
        }

        ExchangeGateway.OrderSnapshot child = childReader.get();
        BigDecimal childExecuted = child == null ? null : child.executedQuantity();
        BigDecimal childOriginal = child == null ? null : child.originalQuantity();
        String childStatus = child == null ? null : child.status();
        boolean terminalChildFill = child != null && childOriginal != null && childOriginal.signum() > 0
            && childExecuted != null && childExecuted.signum() > 0 && childExecuted.compareTo(childOriginal) <= 0
            && ("FILLED".equalsIgnoreCase(childStatus) && childExecuted.compareTo(childOriginal) == 0
                || Set.of("CANCELED", "EXPIRED").contains(Objects.toString(childStatus, "").toUpperCase()));
        if (child == null || !Objects.equals(actual.actualOrderId(), child.orderId())
            || child.clientOrderId() == null || child.clientOrderId().isBlank()
            || !local.getSymbol().equalsIgnoreCase(child.symbol())
            || !("SHORT".equalsIgnoreCase(local.getPositionSide()) ? "BUY" : "SELL").equalsIgnoreCase(child.side())
            || child.side() == null || !child.side().equalsIgnoreCase(actual.side())
            || child.positionSide() == null
            || !(child.positionSide().equalsIgnoreCase(actual.positionSide())
                || "BOTH".equalsIgnoreCase(child.positionSide()) && "BOTH".equalsIgnoreCase(actual.positionSide()))
            || !"MARKET".equalsIgnoreCase(child.type())
            || !terminalChildFill
            || childOriginal.compareTo(wholeLeg ? expectedRemaining : actual.quantity()) != 0
            || actual.executedQuantity() == null || actual.executedQuantity().compareTo(childExecuted) != 0
            || !Objects.equals(actual.positionSide(), child.positionSide())
            || child.averagePrice() == null || child.averagePrice().signum() <= 0
            || !matchesReduceOnly(child.positionSide(), child.reduceOnly())
            || (wholeLeg ? !WholeLegHardStopEvidence.terminalChild(local, actual, child, priorExecuted)
                : Boolean.TRUE.equals(child.closePosition()))) {
            throw new IllegalStateException("Algo 实际子订单未能证明身份一致且成交子单已终结");
        }
        checkTargetLease();
        if (protectionJournal != null) {
            boolean bound = protectionJournal.bindChild(credential, local, actual, child, priorExecuted);
            if ((wholeLeg || requireBoundChild) && !bound) throw new ProtectionExecutionPendingException("Native stop child owner is unverified");
        } else if (wholeLeg || requireBoundChild) {
            throw new ProtectionExecutionPendingException("Native stop child journal is unavailable");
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
        local.setExchangeOrderId(actual.algoId());
        local.setStatus("FINISHED");
        local.setExecutedQuantity(child.executedQuantity().max(local.getExecutedQuantity() == null ? BigDecimal.ZERO : local.getExecutedQuantity()));
        if (mapper.updateById(local) != 1) {
            throw new IllegalStateException("Algo 触发成交终态未可靠写入本地账本");
        }
        markTerminalTargetReference(credentialId, local);
        Long markSampleAgeMs = triggerPrices == null || triggerPrices.markPriceTime() == null || triggerTime == null
            ? null : java.time.Duration.between(triggerPrices.markPriceTime(), triggerTime).toMillis();
        Long contractSampleAgeMs = triggerPrices == null || triggerPrices.contractTradeTime() == null || triggerTime == null
            ? null : java.time.Duration.between(triggerPrices.contractTradeTime(), triggerTime).toMillis();
        log.info("保护单触发诊断 accountId={} runMode={} symbol={} clientAlgoId={} algoId={} workingType={} stopPrice={} triggerTime={} triggerMarkPrice={} triggerMarkPriceAt={} triggerMarkSampleAgeMs={} triggerLastContractTradePrice={} triggerLastContractTradeAt={} triggerContractSampleAgeMs={} childCreatedAt={} triggerToChildDelayMs={} actualFillPrice={} adverseSlippagePct={} executedQuantity={}",
            credentialId, credential.runMode(), local.getSymbol(), local.getClientOrderId(), actual.algoId(), local.getWorkingType(), local.getStopPrice(),
            triggerTime, local.getTriggerMarkPrice(), local.getTriggerMarkPriceAtEpochMillis(), markSampleAgeMs,
            local.getTriggerContractTradePrice(), local.getTriggerContractTradeAtEpochMillis(), contractSampleAgeMs,
            childCreatedAt, triggerToChildDelayMillis, local.getActualFillPrice(), adverseSlippagePct, child.executedQuantity());
        boolean fullPositionClosed = priorExecuted.add(childExecuted).compareTo(local.getQuantity()) == 0;
        boolean terminalHedgeFirstProfit = "FIRST_TP".equals(local.getProtectionType())
            && "dual_hedge_slope".equals(mapper.ownerPlugin(local.getId()));
        if (!fullPositionClosed && !terminalHedgeFirstProfit) {
            log.warn("保护单实际成交仅覆盖部分持仓，已记入成交账本但继续保留派发门禁 accountId={} symbol={} clientAlgoId={} algoId={} priorExecuted={} currentExecuted={} positionQuantity={}",
                credentialId, local.getSymbol(), local.getClientOrderId(), actual.algoId(), priorExecuted, childExecuted, local.getQuantity());
            return null;
        }
        return actual.algoId();
    }

    /** 仅累计当前 Binance Algo 创建之后、由精确保护子订单记录证明的其他保护成交。 */
    private BigDecimal priorReductionForTriggeredAlgo(Long credentialId, QuantProtectionOrder local,
            ExchangeGateway.ProtectionOrderSnapshot actual) {
        boolean wholeLeg = Boolean.TRUE.equals(local.getClosePosition());
        if (wholeLeg) return verifiedWholeLegReduction(local, actual.createTime(), actual.triggerTime());
        BigDecimal protectionExecuted = priorProtectionExecuted(credentialId, local, actual.createTime());
        if (protectionExecuted.signum() != 0 || protectionJournal == null
            || !Objects.equals(credentialId, local.getCredentialId())
            || local.getQuantity() == null || actual.quantity() == null
            || actual.quantity().signum() <= 0 || local.getQuantity().compareTo(actual.quantity()) <= 0
            || !Objects.equals(local.getPositionSide(), actual.positionSide())
            || !Set.of("TRIGGERED", "FINISHED").contains(Objects.toString(actual.status(), ""))) {
            return protectionExecuted;
        }
        // Only use an independent exact proof in the local-close-only case. Never sum ambiguous overlaps.
        BigDecimal localClose = protectionJournal.confirmedLocalCloseBeforeTrigger(local, actual.createTime(), actual.triggerTime(),
            () -> rule(credentialId, local.getSymbol()));
        return localClose != null && localClose.signum() > 0 ? localClose : protectionExecuted;
    }

    private BigDecimal verifiedWholeLegReduction(QuantProtectionOrder local, Instant created, Instant cutoff) {
        if (created == null || cutoff == null || !created.isBefore(cutoff)) return BigDecimal.ZERO;
        BigDecimal allocated = mapper.verifiedPriorNativeReduction(local,
            java.time.LocalDateTime.ofInstant(created, java.time.ZoneOffset.UTC),
            java.time.LocalDateTime.ofInstant(cutoff, java.time.ZoneOffset.UTC));
        BigDecimal nativeReduction = allocated == null ? BigDecimal.ZERO : allocated;
        BigDecimal localReduction = protectionJournal == null ? BigDecimal.ZERO
            : protectionJournal.confirmedLocalCloseBeforeTrigger(local, created, cutoff,
                () -> rule(local.getCredentialId(), local.getSymbol()));
        // The local-close query excludes PROTECTION_CHILD identities, so the two sums cannot overlap.
        return nativeReduction.add(localReduction == null ? BigDecimal.ZERO : localReduction);
    }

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
            .filter(order -> "FINISHED".equalsIgnoreCase(order.getStatus()))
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
     * Persist exact exchange cancellation/trigger result before freeing any dispatch guard.
     */
    private static String expectedWorkingType(QuantProtectionOrder local) {
        return local.getWorkingType() == null ? "CONTRACT_PRICE" : local.getWorkingType();
    }

    private static boolean matchesWorkingType(QuantProtectionOrder local, ExchangeGateway.ProtectionOrderSnapshot actual) {
        if (actual.workingType() == null) {
            return local.getWorkingType() == null;
        }
        return expectedWorkingType(local).equalsIgnoreCase(actual.workingType());
    }

    static boolean matchesReduceOnly(String exchangePositionSide, Boolean reduceOnly) {
        if ("BOTH".equalsIgnoreCase(exchangePositionSide)) {
            return Boolean.TRUE.equals(reduceOnly);
        }
        // Hedge Mode 不允许在下单请求中传 reduceOnly；Algo 查询回包仍可能返回 true。
        // LONG/SHORT 的实际平仓语义由 side 与 positionSide 的配对核验保证，不能用回包标志反向否定。
        return "LONG".equalsIgnoreCase(exchangePositionSide) || "SHORT".equalsIgnoreCase(exchangePositionSide);
    }

    private void recoverObsoleteCancelBlockingProtection(Long credentialId, String symbol, ExchangeGateway.Credential credential) {
        try {
            var active = requireLiveDispatcher().activeDispatch(credentialId, symbol);
            if (active == null || !"PROTECT_CANCEL".equals(active.operationType()) || !"UNKNOWN".equals(active.dispatchStatus())) return;
            var old = mapper.selectOne(new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getSymbol, symbol)
                .eq(QuantProtectionOrder::getClientOrderId, active.clientOrderId()).last("LIMIT 1"));
            if (old != null && retiredProtection(old.getStatus())) recoverSupersededProtectionCancel(active, old, credential);
        } catch (RuntimeException failure) {
            log.debug("已终结旧保护的重复撤单仍待核验，保留派发门禁 accountId={} symbol={}", credentialId, symbol, failure);
        }
    }

    private boolean recoverSupersededProtectionCancel(LiveOrderDispatcher.ActiveDispatch active, QuantProtectionOrder old,
                                                      ExchangeGateway.Credential credential) {
        if (active == null || old == null || !"TESTNET".equals(credential.runMode()) || !"PROTECT_CANCEL".equals(active.operationType())
            || !"UNKNOWN".equals(active.dispatchStatus()) || active.exchangeOrderId() != null
            || !retiredProtection(old.getStatus()) || old.getExchangeOrderId() != null
            || old.getExecutedQuantity() == null || old.getExecutedQuantity().signum() != 0
            || old.getPositionCycleKey() == null || old.getPositionCycleKey().isBlank()
            || !Objects.equals(active.credentialId(), old.getCredentialId()) || !Objects.equals(active.symbol(), old.getSymbol())
            || !Objects.equals(active.clientOrderId(), old.getClientOrderId())) return false;
        try {
            gateway.queryProtectionOrder(credential, null, old.getClientOrderId(), old.getSymbol(), old.getCreatedAtEpochMillis());
            return false;
        } catch (org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException absent) {
            // An old terminal intent still needs exact complete absence proof before retiring its redundant cancel ticket.
        }
        var open = gateway.queryProtectionOrders(credential, old.getSymbol());
        if (open == null || open.stream().anyMatch(remote -> remote == null || !Objects.equals(old.getSymbol(), remote.symbol())
            || remote.clientAlgoId() == null || remote.clientAlgoId().isBlank()
            || Objects.equals(remote.clientAlgoId(), old.getClientOrderId()))) return false;
        boolean recovered = requireLiveDispatcher().supersedeObsoleteProtectionCancel(active.credentialId(), active.symbol(),
            active.dispatchKey(), active.clientOrderId());
        if (recovered) log.info("已终结保护意图的重复撤单票据已按精确缺失事实终结，未宣称交易所撤单成功 accountId={} symbol={} clientAlgoId={}",
            active.credentialId(), active.symbol(), active.clientOrderId());
        return recovered;
    }

    /**
     * Narrow TESTNET recovery for a closed cycle: the unknown create owns the symbol slot,
     * yet a known old sibling must be removed before that create can be superseded.
     * Keep the original durable slot throughout. Repeating an exact cancel is idempotent;
     * no new trade or create is admitted and no absent history is treated as a cancel.
     */
    private boolean recoverFlatSiblingWhileCreateUnknown(Long credentialId, QuantProtectionOrder sibling,
                                                         ExchangeGateway.Credential credential) {
        if (sibling == null || sibling.getId() == null || sibling.getPositionId() == null
            || sibling.getPositionCycleKey() == null || sibling.getPositionCycleKey().isBlank()
            || sibling.getExchangeOrderId() == null || sibling.getExchangeOrderId() <= 0
            || sibling.getExecutedQuantity() == null || sibling.getExecutedQuantity().signum() != 0
            || !Set.of("WORKING", "NEW", "ACCEPTED", "CANCEL_FAILED").contains(Objects.toString(sibling.getStatus(), ""))
            || !Objects.equals(credentialId, sibling.getCredentialId()) || !"TESTNET".equals(credential.runMode())) return false;
        var dispatcher = requireLiveDispatcher();
        var active = dispatcher.activeDispatch(credentialId, sibling.getSymbol());
        if (active == null || !"PROTECT_CREATE".equals(active.operationType()) || !"UNKNOWN".equals(active.dispatchStatus())
            || active.dispatchKey() == null || active.clientOrderId() == null || active.exchangeOrderId() != null
            || Objects.equals(active.clientOrderId(), sibling.getClientOrderId())
            || !Objects.equals(credentialId, active.credentialId()) || !Objects.equals(sibling.getSymbol(), active.symbol())) return false;
        try {
            var unresolved = dispatcher.activeProtectionDispatches(credentialId, sibling.getSymbol());
            if (unresolved == null || unresolved.size() != 1 || !active.equals(unresolved.getFirst())) return false;
            var create = mapper.selectOne(new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getCredentialId, credentialId)
                .eq(QuantProtectionOrder::getSymbol, sibling.getSymbol())
                .eq(QuantProtectionOrder::getClientOrderId, active.clientOrderId()).last("LIMIT 1"));
            if (!sameFlatSiblingScope(sibling, create) || !Objects.equals(active.clientOrderId(), create.getClientOrderId())
                || !"UNKNOWN".equals(create.getStatus()) || create.getExchangeOrderId() != null
                || create.getExecutedQuantity() == null || create.getExecutedQuantity().signum() != 0
                || !flatLocalSiblingPosition(sibling)) return false;
            try {
                gateway.queryProtectionOrder(credential, null, create.getClientOrderId(), create.getSymbol(), create.getCreatedAtEpochMillis());
                // Only the adapter's explicit complete absence proof qualifies; null is not proof.
                return false;
            } catch (org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException absent) {
                // Exact query plus complete history proved the original client identity absent.
            }
            var exchangePositions = gateway.queryPositions(credential, sibling.getSymbol());
            var exchangeOrders = gateway.queryOrders(credential, sibling.getSymbol());
            var exchangeProtections = gateway.queryProtectionOrders(credential, sibling.getSymbol());
            if (exchangePositions == null || !exchangePositions.isEmpty()
                || exchangeOrders == null || !exchangeOrders.isEmpty() || exchangeProtections == null) return false;
            var cycleOrders = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionId, sibling.getPositionId())
                .eq(QuantProtectionOrder::getPositionCycleKey, sibling.getPositionCycleKey()));
            if (cycleOrders == null || exchangeProtections.stream().anyMatch(remote -> cycleOrders.stream()
                .noneMatch(known -> sameFlatSiblingScope(sibling, known) && known.getExchangeOrderId() != null
                    && matchesProtectionIdentity(known, remote)))) return false;
            var exact = gateway.queryProtectionOrder(credential, sibling.getExchangeOrderId(), sibling.getClientOrderId(),
                sibling.getSymbol(), sibling.getCreatedAtEpochMillis());
            if (!matchesProtectionIdentity(sibling, exact)) return false;
            // Closed TESTNET cycle: an unknown native HARD_STOP create may sit behind an
            // already executed quantity ladder. Query the exact child and bind its owner;
            // do not treat FINISHED as a canceled order or send any cancel/close.
            if ("FINISHED".equals(exact.status())) {
                if (!"HARD_STOP".equals(create.getProtectionType()) || !Boolean.TRUE.equals(create.getClosePosition())
                    || !"DUAL_HEDGE_STEP_SL".equals(sibling.getProtectionType()) || Boolean.TRUE.equals(sibling.getClosePosition())
                    || exact.actualOrderId() == null || exact.actualOrderId() <= 0
                    || exact.executedQuantity() == null || sibling.getQuantity() == null
                    || exact.executedQuantity().compareTo(sibling.getQuantity()) != 0
                    || !exchangeProtections.isEmpty() || !flatLocalSiblingPosition(sibling)
                    || !active.equals(dispatcher.activeDispatch(credentialId, sibling.getSymbol()))) return false;
                var child = queryProtectionChild(credential, sibling, exact);
                if (child == null || !"FILLED".equals(child.status())
                    || !flatLocalSiblingPosition(sibling)
                    || !active.equals(dispatcher.activeDispatch(credentialId, sibling.getSymbol()))) return false;
                Long terminal = persistVerifiedTriggeredProtection(credentialId, sibling, credential, exact, () -> child, true);
                if (terminal == null || !"FINISHED".equals(sibling.getStatus())
                    || !active.equals(dispatcher.activeDispatch(credentialId, sibling.getSymbol()))) return false;
                return recoverProtectionCreate(active);
            }
            if (isExactUnfilledWorkingProtection(sibling, exact)) {
                if (exact.actualOrderId() != null && exact.actualOrderId() > 0
                    || exchangeProtections.stream().noneMatch(remote -> matchesProtectionIdentity(sibling, remote))
                    || !flatLocalSiblingPosition(sibling) || !active.equals(dispatcher.activeDispatch(credentialId, sibling.getSymbol()))) return false;
                checkTargetLease();
                try {
                    gateway.cancelProtectionOrder(new ExchangeGateway.CancelProtectionOrderRequest(credential,
                        sibling.getExchangeOrderId(), sibling.getClientOrderId(), true));
                } catch (RuntimeException pending) {
                    // Retain the create slot, verify the same cancellation rather than treating timeout as success.
                    log.debug("空仓同周期旧保护撤单仍待精确核验 clientAlgoId={}", sibling.getClientOrderId(), pending);
                }
            } else if (!Set.of("CANCELED", "EXPIRED", "REJECTED").contains(Objects.toString(exact.status(), ""))) {
                return false;
            }
            Long terminal = persistVerifiedCancelledProtection(credentialId, sibling, credential, Set.of("CANCELED", "EXPIRED", "REJECTED"), true);
            if (terminal == null || !Set.of("CANCELED", "EXPIRED", "REJECTED").contains(sibling.getStatus())) return false;
            // Do not release the slot here: use the existing independent flat-and-idle proof.
            if (active.equals(dispatcher.activeDispatch(credentialId, sibling.getSymbol()))) recoverProtectionCreate(active);
            log.info("空仓同周期旧保护已精确核实撤销，未知创建票据按原流程核验 accountId={} symbol={} clientAlgoId={}",
                credentialId, sibling.getSymbol(), sibling.getClientOrderId());
            return true;
        } catch (RuntimeException pending) {
            log.debug("空仓同周期保护清理仍待核验，保留原派发门禁 accountId={} symbol={}", credentialId, sibling.getSymbol(), pending);
            return false;
        }
    }

    // The unknown create itself can be the last active local intent after a quantity step fills.
    private boolean recoverFlatUnknownHardStopCreate(Long credentialId, QuantProtectionOrder local,
                                                      ExchangeGateway.Credential credential) {
        if (!"TESTNET".equals(credential.runMode()) || !"HARD_STOP".equals(local.getProtectionType())
            || !Boolean.TRUE.equals(local.getClosePosition()) || !"UNKNOWN".equals(local.getStatus())
            || local.getPositionCycleKey() == null || local.getPositionCycleKey().isBlank()
            || local.getExchangeOrderId() != null || local.getExecutedQuantity() == null
            || local.getExecutedQuantity().signum() != 0 || !flatLocalSiblingPosition(local)) return false;
        var dispatcher = requireLiveDispatcher();
        var active = dispatcher.activeDispatch(credentialId, local.getSymbol());
        if (active == null || !"PROTECT_CREATE".equals(active.operationType()) || !"UNKNOWN".equals(active.dispatchStatus())
            || active.dispatchKey() == null || active.exchangeOrderId() != null
            || !Objects.equals(credentialId, active.credentialId()) || !Objects.equals(local.getSymbol(), active.symbol())
            || !Objects.equals(local.getClientOrderId(), active.clientOrderId())) return false;
        var unresolved = dispatcher.activeProtectionDispatches(credentialId, local.getSymbol());
        if (unresolved == null || unresolved.size() != 1 || !active.equals(unresolved.getFirst())) return false;
        try {
            gateway.queryProtectionOrder(credential, null, local.getClientOrderId(), local.getSymbol(), local.getCreatedAtEpochMillis());
            return false; // null or any returned order is not an affirmative absence proof
        } catch (org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException absent) {
            checkTargetLease();
            return active.equals(dispatcher.activeDispatch(credentialId, local.getSymbol()))
                && flatLocalSiblingPosition(local) && supersedeInactiveProtectionCreate(active, local, true);
        } catch (RuntimeException pending) {
            return false;
        }
    }

    /** A superseded native create without complete absence proof remains blocked at opening capacity. */
    @Override
    public void recoverRetiredNativeWholeLegStops() {
        long now = System.currentTimeMillis();
        long scheduled = nextRetiredNativeProofAtMillis.get();
        if (now < scheduled || !nextRetiredNativeProofAtMillis.compareAndSet(scheduled, now + 30_000L)) return;
        try {
            var retired = mapper.findRetiredNativeWholeLegStops(retiredNativeProofCursor.get());
            if (retired == null || retired.isEmpty()) {
                retiredNativeProofCursor.set(0L);
                return;
            }
            retiredNativeProofCursor.set(retired.size() == 8 ? retired.getLast().getId() : 0L);
            for (var local : retired) {
                try {
                    verifyRetiredNativeWholeLegAbsence(local);
                } catch (RuntimeException pending) {
                    log.debug("Retired native protection absence proof unavailable, retaining opening block id={}", local.getId(), pending);
                }
            }
        } catch (RuntimeException unavailable) {
            log.debug("Retired native protection scan unavailable; retain existing opening blocks", unavailable);
        }
    }

    private boolean verifyRetiredNativeWholeLegAbsence(QuantProtectionOrder local) {
        if (local == null || local.getCredentialId() == null || local.getId() == null
            || !"SUPERSEDED".equals(local.getStatus()) || !Boolean.TRUE.equals(local.getClosePosition())
            || !Set.of("HARD_STOP","DUAL_HEDGE_STEP_SL").contains(Objects.toString(local.getProtectionType(),""))
            || !"STOP_MARKET".equals(local.getOrderType()) || !"MARK_PRICE".equals(local.getWorkingType())
            || local.getPositionCycleKey() == null || local.getClientOrderId() == null || local.getCreatedAtEpochMillis() == null
            || local.getCreatedAtEpochMillis() <= 0 || local.getExchangeOrderId() != null
            || local.getExecutedQuantity() == null || local.getExecutedQuantity().signum() != 0
            || !flatLocalSiblingPosition(local)) return false;
        Long credentialId = local.getCredentialId();
        String symbol = local.getSymbol();
        var dispatcher = requireLiveDispatcher();
        if (dispatcher.activeDispatch(credentialId,symbol) != null) return false;
        Long credentialVersion = mapper.testnetCredentialVersion(credentialId);
        if (credentialVersion == null) return false;
        var credential = executionApplicationService.requireExchangeCredential(credentialId);
        if (!"TESTNET".equals(credential.runMode())) return false;
        try {
            gateway.queryProtectionOrder(credential,null,local.getClientOrderId(),symbol,local.getCreatedAtEpochMillis());
            return false; // null, ambiguous history or a returned Algo is not proof
        } catch (org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException absent) {
            // Re-verify the whole account-symbol is flat and idle after the exact historical read.
            if (!exchangeFlatAndIdle(credential,symbol)) return false;
            var open = gateway.queryProtectionOrders(credential,symbol);
            if (open == null || !open.isEmpty() || dispatcher.activeDispatch(credentialId,symbol) != null
                || !flatLocalSiblingPosition(local)
                || !credential.equals(executionApplicationService.requireExchangeCredential(credentialId))) return false;
            // SQL fences the original superseded create ticket, credential generation, local flat state,
            // ordinary orders, executions and dispatch slot. No ticket or exchange order is rewritten.
            // The same atomic update may also retire one exact, idle old TESTNET dual-leg pending target.
            // One affected row is the original absence confirmation; two means its exact target was closed as well.
            int affected = mapper.markVerifiedAbsentNativeWholeLegStop(local,credentialVersion);
            if (affected != 1 && affected != 2) return false;
            log.info("Retired native protection exact absence confirmed credentialId={} symbol={} clientAlgoId={} cycleKey={} targetRetired={}",
                credentialId,symbol,local.getClientOrderId(),local.getPositionCycleKey(),affected == 2);
            return true;
        }
    }

    private boolean flatLocalSiblingPosition(QuantProtectionOrder sibling) {
        var position = positionMapper == null ? null : positionMapper.selectById(sibling.getPositionId());
        return position != null && Objects.equals(position.getId(), sibling.getPositionId())
            && Objects.equals(position.getCredentialId(), sibling.getCredentialId())
            && Objects.equals(position.getSymbol(), sibling.getSymbol())
            && Objects.equals(position.getPositionSide(), sibling.getPositionSide())
            && position.getQuantity() != null && position.getQuantity().signum() == 0;
    }

    private static boolean sameFlatSiblingScope(QuantProtectionOrder sibling, QuantProtectionOrder other) {
        return other != null && Objects.equals(sibling.getCredentialId(), other.getCredentialId())
            && Objects.equals(sibling.getPositionId(), other.getPositionId())
            && Objects.equals(sibling.getPositionCycleKey(), other.getPositionCycleKey())
            && Objects.equals(sibling.getSymbol(), other.getSymbol())
            && Objects.equals(sibling.getPositionSide(), other.getPositionSide());
    }

    private static boolean matchesProtectionIdentity(QuantProtectionOrder local, ExchangeGateway.ProtectionOrderSnapshot actual) {
        if (local == null || actual == null || local.getPositionSide() == null) {
            return false;
        }
        String expectedSide;
        if ("SHORT".equalsIgnoreCase(local.getPositionSide())) {
            expectedSide = "BUY";
        } else if ("LONG".equalsIgnoreCase(local.getPositionSide())) {
            expectedSide = "SELL";
        } else {
            return false;
        }
        return local.getClientOrderId() != null && local.getClientOrderId().equals(actual.clientAlgoId())
            && local.getSymbol() != null && local.getSymbol().equalsIgnoreCase(actual.symbol())
            && actual.algoId() != null && actual.algoId() > 0
            && (local.getExchangeOrderId() == null || local.getExchangeOrderId().equals(actual.algoId()))
            && local.getOrderType() != null && local.getOrderType().equalsIgnoreCase(actual.type())
            && matchesWorkingType(local, actual)
            && (Boolean.TRUE.equals(local.getClosePosition())
                ? ("HARD_STOP".equals(local.getProtectionType()) || "DUAL_HEDGE_STEP_SL".equals(local.getProtectionType())) && "STOP_MARKET".equals(local.getOrderType())
                    && "MARK_PRICE".equals(local.getWorkingType()) && local.getPositionSide().equals(actual.positionSide())
                    && (actual.quantity() == null || actual.quantity().signum() == 0)
                    && Boolean.TRUE.equals(actual.closePosition())
                : local.getQuantity() != null && actual.quantity() != null && local.getQuantity().compareTo(actual.quantity()) == 0
                    && !Boolean.TRUE.equals(actual.closePosition()))
            && local.getStopPrice() != null && actual.triggerPrice() != null && local.getStopPrice().compareTo(actual.triggerPrice()) == 0
            && expectedSide.equalsIgnoreCase(actual.side())
            && ("BOTH".equalsIgnoreCase(actual.positionSide()) || local.getPositionSide().equalsIgnoreCase(actual.positionSide()))
            && matchesReduceOnly(actual.positionSide(), actual.reduceOnly());
    }

    private Long persistVerifiedCancelledProtection(Long credentialId, QuantProtectionOrder local, ExchangeGateway.Credential credential, Set<String> allowedStatuses,
                                                    boolean requireUnfilled) {
        return persistVerifiedCancelledProtection(credentialId, local, credential, allowedStatuses, requireUnfilled, null);
    }

    private Long persistVerifiedCancelledProtection(Long credentialId, QuantProtectionOrder local, ExchangeGateway.Credential credential,
            Set<String> allowedStatuses, boolean requireUnfilled, String unresolvedCancelKey) {
        if (Boolean.TRUE.equals(local.getClosePosition()) && !"TESTNET".equals(credential.runMode())) return null;
        var actual = readProtectionSnapshot(credential, local);
        if (unresolvedCancelKey != null && isExactUnfilledWorkingProtection(local, actual)) {
            // Same identity as recoverProtectionCancel; never cancel a different order
            // or retry an in-flight dispatch. Require the target lease before retry.
            var active = requireLiveDispatcher().activeDispatchByKey(credentialId, local.getSymbol(), unresolvedCancelKey);
            if (active != null && "UNKNOWN".equals(active.dispatchStatus())
                && "PROTECT_CANCEL".equals(active.operationType()) && Objects.equals(active.credentialId(), credentialId)
                && Objects.equals(active.symbol(), local.getSymbol()) && Objects.equals(active.dispatchKey(), unresolvedCancelKey)
                && Objects.equals(active.clientOrderId(), local.getClientOrderId())) {
                checkTargetLease();
                try {
                    gateway.cancelProtectionOrder(new ExchangeGateway.CancelProtectionOrderRequest(credential, local.getExchangeOrderId(), local.getClientOrderId(), true));
                } catch (RuntimeException retryFailure) {
                    log.debug("精确保护撤单重试未获明确回执 accountId={} symbol={} clientAlgoId={}",
                        credentialId, local.getSymbol(), local.getClientOrderId());
                }
                actual = readProtectionSnapshot(credential, local);
            }
        }
        if (actual == null) {
            log.warn("保护单终态查询没有返回精确记录，保持派发阻断: accountId={}, symbol={}, clientAlgoId={}, runMode={}", credentialId, local.getSymbol(), local.getClientOrderId(),
                credential.runMode());
            return null;
        }
        if ("FINISHED".equalsIgnoreCase(actual.status())) {
            return persistVerifiedTriggeredProtection(credentialId, local, credential);
        }
        boolean statusAllowed = allowedStatuses.contains(actual.status());
        boolean executionKnown = actual.executedQuantity() != null;
        boolean unfilledWhenRequired = !requireUnfilled || executionKnown && actual.executedQuantity().signum() == 0;
        boolean identityMatches = matchesProtectionIdentity(local, actual);
        if (!statusAllowed || !executionKnown || !unfilledWhenRequired || !identityMatches) {
            log.warn("保护单终态记录不满足释放条件，保持派发阻断: accountId={}, symbol={}, clientAlgoId={}, runMode={}, exchangeStatus={}, executedQuantity={}, " +
                "statusAllowed={}, executionKnown={}, unfilledWhenRequired={}, identityMatches={}", credentialId, local.getSymbol(),
                local.getClientOrderId(), credential.runMode(), actual.status(), actual.executedQuantity(), statusAllowed, executionKnown, unfilledWhenRequired, identityMatches);
            return null;
        }
        if (decisionLogs != null) {
            decisionLogs.protection(credentialId, local, actual);
        }
        local.setExchangeOrderId(actual.algoId());
        local.setStatus(actual.status());
        local.setExecutedQuantity(actual.executedQuantity().max(local.getExecutedQuantity() == null ? BigDecimal.ZERO : local.getExecutedQuantity()));
        if (mapper.updateById(local) != 1) {
            throw new IllegalStateException("保护撤单终态未可靠写入本地账本");
        }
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
     * 按订单 ID 或客户端 ID 精确查询保护单；未知结果不盲目重发。
     */
    private boolean confirmOnExchange(Long credentialId, QuantProtectionOrder local, boolean allowResubmit) {
        return confirmOnExchange(credentialId, local, allowResubmit, null);
    }

    private boolean confirmOnExchange(Long credentialId, QuantProtectionOrder local, boolean allowResubmit, BigDecimal currentQuantity) {
        if (recoverNeverSentIntent(credentialId, local)) {
            return false;
        }
        ExchangeGateway.Credential credential = executionApplicationService.requireExchangeCredential(credentialId);
        if (Boolean.TRUE.equals(local.getClosePosition()) && !"TESTNET".equals(credential.runMode())) {
            throw new IllegalStateException("Frozen whole-leg protection mode requires TESTNET");
        }
        ExchangeGateway.ProtectionOrderSnapshot actual;
        boolean definitelyAbsent = false;
        try {
            actual = readProtectionSnapshot(credential, local);
        } catch (org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException absent) {
            // 已取得交易所订单 ID，说明创建请求已被交易所受理；历史索引暂时查空不能证明订单不存在。
            // 此时必须等待后续精确核查，禁止把同一意图再次提交到交易所。
            boolean exchangeOrderAccepted = local.getExchangeOrderId() != null && local.getExchangeOrderId() > 0;
            if ("FIRST_TP".equals(local.getProtectionType())) {
                if (!hasUnresolvedFirstProfitDispatch(credentialId, local) && hasPersistedSingleFirstProfitTerminal(local)) {
                    return false;
                }
                throw new ProtectionExecutionPendingException("首止盈精确查询未命中且缺少既有终态证据，禁止重新发送");
            }
            definitelyAbsent = !exchangeOrderAccepted;
            if (definitelyAbsent && allowResubmit && ("PENDING".equals(local.getStatus()) || "UNKNOWN".equals(local.getStatus()) || "REJECTED".equals(local.getStatus()))) {
                if (!"PAPER".equalsIgnoreCase(credential.runMode())
                    && requireLiveDispatcher().activeProtectionTicket(credentialId, local.getSymbol(), local.getClientOrderId(), "PROTECT_CREATE") != null) {
                    throw new IllegalStateException("原保护创建票据仍未决，等待该票据精确对账后再评估重挂");
                }
                if (Boolean.TRUE.equals(local.getClosePosition())) {
                    throw new ProtectionExecutionPendingException("Whole-leg create absence requires terminal dispatch evidence");
                }
                local.setQuantity(normalizeQuantity(credentialId, local.getSymbol(), currentQuantity == null ? local.getQuantity() : local.getQuantity().min(currentQuantity),
                    true));
                local.setStopPrice(QuantityNormalizer.protectionPrice(local.getStopPrice(), rule(credentialId, local.getSymbol()), local.getPositionSide(), local.getOrderType()));
                local.setStatus("PENDING");
                if (mapper.updateById(local) != 1) {
                    throw new IllegalStateException("恢复保护单意图未可靠持久化，拒绝重送");
                }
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
                    local.setStatus(protectionFailureStatus(ex));
                    mapper.updateById(local);
                    if (("NOT_SENT".equals(local.getStatus()) || "REJECTED".equals(local.getStatus())) && targetLease.get() != null) {
                        targetLease.get().terminal(local);
                    }
                    if (confirmUncertainSubmission(credentialId, local, ex)) {
                        return true;
                    }
                    throw ex;
                }
                local.setExchangeOrderId(result.orderId());
                mapper.updateById(local);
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
            local.setStatus("MISSING");
            mapper.updateById(local);
            if (targetLease.get() != null) {
                targetLease.get().terminal(local);
            }
            return false;
        }
        if (local.getClientOrderId() == null || !local.getClientOrderId().equals(actual.clientAlgoId()) || actual.algoId() == null || actual.algoId() <= 0 || local.getExchangeOrderId() != null && !local.getExchangeOrderId().equals(actual.algoId())) {
            throw new IllegalStateException("Binance 保护单恢复返回了冲突的算法订单身份");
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
                Long confirmed = persistVerifiedTriggeredProtection(credentialId, local, credential);
                if (confirmed != null && ("HARD_STOP".equals(local.getProtectionType()) || "DUAL_HEDGE_STEP_SL".equals(local.getProtectionType()))
                    && currentQuantity != null && currentQuantity.signum() > 0
                    && local.getExecutedQuantity() != null && currentQuantity.compareTo(local.getExecutedQuantity()) == 0
                    && local.getTriggerTimeEpochMillis() != null) {
                    throw new ConfirmedFullProtectionSettlementPendingException(local.getTriggerTimeEpochMillis());
                }
            }
            throw new ProtectionExecutionPendingException();
        }
        if (!Set.of("NEW", "WORKING", "ACCEPTED").contains(actual.status())) {
            if (Boolean.TRUE.equals(local.getClosePosition()) && !matchesProtectionIdentity(local, actual)) {
                throw new IllegalStateException("Whole-leg terminal identity is unverified");
            }
            if (!"REJECTED".equals(actual.status()) && actual.executedQuantity() == null) {
                log.warn("保护单状态无法确认，保持待核实: accountId={}, symbol={}, protectionType={}, clientAlgoId={}, runMode={}, exchangeStatus={}", credentialId,
                    local.getSymbol(), local.getProtectionType(), local.getClientOrderId(), credential.runMode(), actual.status());
                throw new ProtectionExecutionPendingException();
            }
            local.setStatus(actual.status());
            if (actual.executedQuantity() != null) {
                local.setExecutedQuantity(actual.executedQuantity().max(local.getExecutedQuantity() == null ? BigDecimal.ZERO : local.getExecutedQuantity()));
            }
            if (mapper.updateById(local) != 1) {
                throw new IllegalStateException("保护单终态已确认但本地账本更新失败，保持派发占用");
            }
            if (targetLease.get() != null) {
                targetLease.get().terminal(local);
            }
            if (Set.of("CANCELED", "EXPIRED", "REJECTED").contains(actual.status()) && matchesProtectionIdentity(local, actual)) {
                markTerminalTargetReference(credentialId, local);
            }
            if (!"PAPER".equalsIgnoreCase(credential.runMode()) && Set.of("CANCELED", "EXPIRED", "REJECTED").contains(actual.status())
                && actual.executedQuantity() != null && actual.executedQuantity().signum() == 0) {
                requireLiveDispatcher().recoverVerifiedProtection(credentialId, local.getSymbol(), local.getClientOrderId(), "PROTECT_CREATE", actual.algoId());
            }
            return false;
        }
        boolean matching = matchesProtectionIdentity(local, actual);
        if (Boolean.TRUE.equals(local.getClosePosition())) {
            matching &= "TESTNET".equals(credential.runMode()) && (actual.actualOrderId() == null || actual.actualOrderId() <= 0)
                && (actual.executedQuantity() == null || actual.executedQuantity().signum() == 0);
            if (matching && currentQuantity != null && local.getQuantity().compareTo(currentQuantity) != 0) {
                BigDecimal prior = verifiedWholeLegReduction(local, actual.createTime(), java.time.Instant.now());
                matching = prior.signum() >= 0 && currentQuantity.signum() > 0
                    && local.getQuantity().subtract(prior).compareTo(currentQuantity) == 0;
            }
        }
        if (!matching) {
            log.error("Binance保护单参数与本地意图不一致 credentialId={} symbol={} localAlgoId={} exchangeAlgoId={} "
                    + "localClientAlgoId={} exchangeClientAlgoId={} localType={} exchangeType={} "
                    + "localPositionSide={} exchangePositionSide={} expectedOrderSide={} exchangeOrderSide={} "
                    + "localQuantity={} exchangeQuantity={} localTriggerPrice={} exchangeTriggerPrice={} "
                    + "localWorkingType={} exchangeWorkingType={} exchangeStatus={} exchangeReduceOnly={} exchangeClosePosition={}",
                credentialId, local.getSymbol(), local.getExchangeOrderId(), actual.algoId(),
                local.getClientOrderId(), actual.clientAlgoId(), local.getOrderType(), actual.type(),
                local.getPositionSide(), actual.positionSide(),
                "SHORT".equalsIgnoreCase(local.getPositionSide()) ? "BUY" : "SELL", actual.side(),
                local.getQuantity(), actual.quantity(), local.getStopPrice(), actual.triggerPrice(),
                expectedWorkingType(local), actual.workingType(), actual.status(), actual.reduceOnly(), actual.closePosition());
            throw new IllegalStateException("Binance 保护单字段与持久化意图不一致: symbol=" + local.getSymbol() + "/" + actual.symbol()
                + ", side=" + ("SHORT".equalsIgnoreCase(local.getPositionSide()) ? "BUY" : "SELL") + "/" + actual.side()
                + ", positionSide=" + local.getPositionSide() + "/" + actual.positionSide()
                + ", orderType=" + local.getOrderType() + "/" + actual.type()
                + ", quantity=" + local.getQuantity() + "/" + actual.quantity()
                + ", triggerPrice=" + local.getStopPrice() + "/" + actual.triggerPrice()
                + ", workingType=" + expectedWorkingType(local) + "/" + actual.workingType()
                + ", reduceOnly=" + matchesReduceOnly(actual.positionSide(), actual.reduceOnly()) + "/" + actual.reduceOnly()
                + ", closePosition=" + Boolean.TRUE.equals(local.getClosePosition()) + "/" + actual.closePosition());
        }
        boolean newlyConfirmed = !"WORKING".equals(local.getStatus());
        local.setStatus("WORKING");
        if (mapper.updateById(local) != 1) {
            throw new IllegalStateException("保护单已生效但本地账本更新失败，保持调度占用");
        }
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

    private void cancelSuperseded(Long credentialId, Long positionId, String cycleKey, String type, Long keepId, boolean live) {
        List<QuantProtectionOrder> older =
            mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>().eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionId,
                positionId).eq(cycleKey != null, QuantProtectionOrder::getPositionCycleKey, cycleKey).eq(QuantProtectionOrder::getProtectionType, type).ne(QuantProtectionOrder::getId, keepId).in(QuantProtectionOrder::getStatus, ACTIVE_STATUSES));
        if (!cancelKnownProtections(credentialId, older, live)) {
            throw new IllegalStateException("旧保护单仍需撤销对账");
        }
        if (targetLease.get() != null) {
            targetLease.get().cleaned();
        }
    }

    private void logReplacement(QuantPosition position, String type, QuantProtectionOrder old, BigDecimal quantity, BigDecimal price, boolean working) {
        String reason = old == null ? "首次挂载" : !working ? "交易所订单失效" : old.getQuantity().compareTo(quantity) != 0 ? "持仓数量变化" : "阶梯升级或订单类型变化";
        log.info("止盈止损目标更新: positionId={}, symbol={}, direction={}, protectionType={}, reason={}, oldOrderId={}, oldQuantity={}, newQuantity={}, oldTriggerPrice={}, " +
            "newTriggerPrice={}", position.getId(), position.getSymbol(), position.getPositionSide(), type, reason, old == null ? null : old.getExchangeOrderId(), old == null ?
            null : old.getQuantity(), quantity, old == null ? null : old.getStopPrice(), price);
    }

    private ExchangeGateway.SymbolRule rule(Long credentialId, String symbol) {
        ExchangeGateway.Credential credential = executionApplicationService.requireExchangeCredential(credentialId);
        // 保护单复用环境隔离的交易规则缓存；缓存未命中时使用保护校验优先级刷新。
        ExchangeTradingRuleCache cache = tradingRuleCache;
        return cache == null ? gateway.queryTradingRule(credential, symbol)
            : cache.getForProtection(credential.runMode(), credential, symbol);
    }

    @Override
    public BigDecimal executableFirstProfitFallbackQuantity(Long credentialId, QuantPosition position,
        BigDecimal initialQuantity, BigDecimal accounted, BigDecimal left) {
        if (!validPosition(position) || initialQuantity == null || initialQuantity.signum() <= 0
            || accounted == null || accounted.signum() < 0 || left == null || left.signum() < 0) {
            throw new IllegalArgumentException("Missing exact first-profit quantity facts");
        }
        if (left.signum() == 0) return BigDecimal.ZERO;
        var marketRule = rule(credentialId, position.getSymbol());
        var requested = QuantityNormalizer.quantity(initialQuantity.multiply(new BigDecimal("0.5")), marketRule, "MARKET")
            .subtract(accounted).max(BigDecimal.ZERO).min(left);
        return QuantityNormalizer.executablePartialCloseQuantity(requested, position.getQuantity(), marketRule);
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

    // A terminal full-size STEP_TP can be journaled before the runtime sees the
    // resulting zero position. In that interval an absent active step is not permission
    // to recreate it. Only exact same-cycle, full-size terminal child facts qualify.
    private void requireNoSettlingFullStep(Long credentialId, QuantPosition position) {
        if (position.getQuantity() == null || position.getQuantity().signum() <= 0
            || position.getProtectionCycleKey() == null || position.getProtectionCycleKey().isBlank()) return;
        var completed = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId)
            .eq(QuantProtectionOrder::getPositionId, position.getId())
            .eq(QuantProtectionOrder::getPositionCycleKey, position.getProtectionCycleKey())
            .eq(QuantProtectionOrder::getSymbol, position.getSymbol())
            .eq(QuantProtectionOrder::getPositionSide, position.getPositionSide())
            .eq(QuantProtectionOrder::getProtectionType, "STEP_TP")
            .eq(QuantProtectionOrder::getStatus, "FINISHED")
            .eq(QuantProtectionOrder::getQuantity, position.getQuantity())
            .eq(QuantProtectionOrder::getExecutedQuantity, position.getQuantity()));
        for (QuantProtectionOrder order : completed) {
            if (Objects.equals(credentialId, order.getCredentialId())
                && Objects.equals(position.getId(), order.getPositionId())
                && Objects.equals(position.getProtectionCycleKey(), order.getPositionCycleKey())
                && Objects.equals(position.getSymbol(), order.getSymbol())
                && Objects.equals(position.getPositionSide(), order.getPositionSide())
                && "STEP_TP".equals(order.getProtectionType()) && "FINISHED".equals(order.getStatus())
                && "STOP_MARKET".equals(order.getOrderType())
                && order.getExchangeOrderId() != null && order.getExchangeOrderId() > 0
                && order.getClientOrderId() != null && !order.getClientOrderId().isBlank()
                && order.getQuantity() != null && order.getQuantity().compareTo(position.getQuantity()) == 0
                && order.getExecutedQuantity() != null && order.getExecutedQuantity().compareTo(position.getQuantity()) == 0
                && order.getTriggerTimeEpochMillis() != null && order.getTriggerTimeEpochMillis() > 0
                && order.getChildCreatedAtEpochMillis() != null
                && order.getChildCreatedAtEpochMillis() >= order.getTriggerTimeEpochMillis()
                && order.getActualFillPrice() != null && order.getActualFillPrice().signum() > 0) {
                throw new ConfirmedFullProtectionSettlementPendingException(order.getTriggerTimeEpochMillis());
            }
        }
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
        return cancelOne(credentialId, order, live, requireUnfilled, false);
    }

    private boolean cancelOne(Long credentialId, QuantProtectionOrder order, boolean live, boolean requireUnfilled,
                              boolean reuseSettledFirstProfit) {
        if (targets != null && targetLease.get() == null) {
            QuantPosition scope = new QuantPosition();
            scope.setId(order.getPositionId());
            scope.setPositionSide(order.getPositionSide());
            scope.setProtectionCycleKey(order.getPositionCycleKey());
            return coordinated(credentialId, scope, order.getProtectionType(), () -> cancelOne(credentialId, order, live, requireUnfilled, reuseSettledFirstProfit));
        }
        checkTargetLease();
        if (reuseSettledFirstProfit && live && !requireUnfilled) {
            if (canReuseSettledFirstProfit(credentialId, order)) return true;
            checkTargetLease();
        }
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
            || !matchesWorkingType(local, actual)
            || !("SHORT".equalsIgnoreCase(local.getPositionSide()) ? "BUY" : "SELL").equalsIgnoreCase(actual.side())
            || !("BOTH".equalsIgnoreCase(actual.positionSide()) || local.getPositionSide().equalsIgnoreCase(actual.positionSide()))
            || !matchesReduceOnly(actual.positionSide(), actual.reduceOnly()) || Boolean.TRUE.equals(actual.closePosition())) {
            throw new IllegalStateException("复用的首止盈交易所快照与本地保护单身份或参数不一致");
        }
        if (decisionLogs != null) {
            decisionLogs.protection(credentialId, local, actual);
        }
        boolean newlyConfirmed = !"WORKING".equals(local.getStatus());
        local.setExchangeOrderId(actual.algoId());
        local.setStatus("WORKING");
        if (mapper.updateById(local) != 1) {
            throw new IllegalStateException("首止盈保护单已生效但本地账本更新失败，保持调度占用");
        }
        if (!"PAPER".equalsIgnoreCase(executionApplicationService.requireExchangeCredential(credentialId).runMode())) {
            requireLiveDispatcher().recoverVerifiedProtection(credentialId, local.getSymbol(), local.getClientOrderId(), "PROTECT_CREATE", actual.algoId());
        }
        if (newlyConfirmed) {
            log.info("止盈止损交易所确认生效: accountId={}, positionId={}, symbol={}, protectionType={}, exchangeOrderId={}, clientAlgoId={}, quantity={}, triggerPrice={}, exchangeStatus={}, cycleKey={}, confirmedAt={}",
                credentialId, local.getPositionId(), local.getSymbol(), local.getProtectionType(), actual.algoId(), local.getClientOrderId(),
                actual.quantity(), actual.triggerPrice(), actual.status(), local.getPositionCycleKey(), java.time.Instant.now());
        }
        return true;
    }

    /**
     * 条件单触发后，普通子订单也必须确认终态；不能仅凭算法订单 FINISHED 再发减仓。
     */
    private ExchangeGateway.ProtectionOrderSnapshot readProtectionSnapshot(ExchangeGateway.Credential credential, QuantProtectionOrder order) {
        return readProtectionEvidence(credential, order, null).snapshot();
    }

    /** Recent exact TESTNET child facts unblock protection; do not promote historical replay or a conflicting identity. */
    private ExchangeGateway.OrderSnapshot queryProtectionChild(ExchangeGateway.Credential credential,
            QuantProtectionOrder local, ExchangeGateway.ProtectionOrderSnapshot actual) {
        var now = java.time.Instant.now();
        boolean urgent = "TESTNET".equalsIgnoreCase(credential.runMode())
            && actual.actualOrderId() != null && actual.actualOrderId() > 0
            && Set.of("FINISHED", "TRIGGERING", "TRIGGERED").contains(Objects.toString(actual.status(), ""))
            && actual.triggerTime() != null && !actual.triggerTime().isBefore(now.minusSeconds(60))
            && !actual.triggerTime().isAfter(now.plusSeconds(5)) && matchesProtectionIdentity(local, actual);
        return urgent ? gateway.queryOrderForProtection(credential, local.getSymbol(), actual.actualOrderId(), null)
            : gateway.queryOrder(credential, local.getSymbol(), actual.actualOrderId(), null);
    }

    private record ProtectionRead(ExchangeGateway.ProtectionOrderSnapshot algo, ExchangeGateway.OrderSnapshot child,
                                  ExchangeGateway.ProtectionOrderSnapshot snapshot) {}

    private ProtectionRead readProtectionEvidence(ExchangeGateway.Credential credential, QuantProtectionOrder order, long[] queryTimes) {
        long startedAt = System.nanoTime();
        ExchangeGateway.ProtectionOrderSnapshot actual = org.dromara.quant.execution.TradeTimingTelemetry.observeRead(credential==null?null:credential.runMode(),
            "EXISTING_PROTECTION_EVIDENCE", "REQUEST", order.getClientOrderId(), order.getExchangeOrderId(),
            () -> gateway.queryProtectionOrder(credential, order.getExchangeOrderId(), order.getClientOrderId(),
                order.getSymbol(), order.getCreatedAtEpochMillis()));
        if (queryTimes != null) {
            queryTimes[0] += (System.nanoTime() - startedAt) / 1_000_000L;
        }
        if (actual == null || actual.actualOrderId() == null || actual.actualOrderId() <= 0) {
            return new ProtectionRead(actual, null, actual);
        }
        startedAt = System.nanoTime();
        ExchangeGateway.OrderSnapshot child = org.dromara.quant.execution.TradeTimingTelemetry.observeRead(credential==null?null:credential.runMode(),
            "EXISTING_PROTECTION_CHILD", "REQUEST", order.getClientOrderId(), actual.actualOrderId(),
            () -> queryProtectionChild(credential, order, actual));
        if (queryTimes != null) {
            queryTimes[1] += (System.nanoTime() - startedAt) / 1_000_000L;
        }
        if (child != null && protectionJournal != null) {
            boolean bound = protectionJournal.bindChild(credential, order, actual, child,
                priorReductionForTriggeredAlgo(order.getCredentialId(), order, actual));
            if (Boolean.TRUE.equals(order.getClosePosition()) && !bound) throw new ProtectionExecutionPendingException("Native stop child owner is unverified");
        } else if (Boolean.TRUE.equals(order.getClosePosition())) {
            throw new ProtectionExecutionPendingException("Native stop child evidence is unavailable");
        }
        if (child == null || child.executedQuantity() == null || !Set.of("FILLED", "CANCELED", "EXPIRED", "REJECTED").contains(child.status())) {
            throw new ProtectionExecutionPendingException();
        }
        return new ProtectionRead(actual, child, new ExchangeGateway.ProtectionOrderSnapshot(actual.symbol(), actual.algoId(), actual.clientAlgoId(), "FINISHED", actual.side(), actual.positionSide(),
            actual.type(), actual.quantity(), actual.triggerPrice(), actual.updateTime(), child.executedQuantity(), actual.reduceOnly(), actual.closePosition(),
            actual.actualOrderId(), child.averagePrice(), actual.createTime(), actual.triggerTime(), actual.workingType()));
    }

    /**
     * 根据账户持仓模式映射交易所 positionSide。
     */
    private String resolveExchangePositionSide(ExchangeGateway.Credential credential, String localDirection) {
        if ("PAPER".equalsIgnoreCase(credential.runMode())) {
            return localDirection;
        }
        return gateway.queryPositionModeForProtection(credential).hedgeMode() ? localDirection : "BOTH";
    }

    /**
     * 判断指定策略保护是否仍真实存在于交易所。PAPER 返回 false，确保本地撮合/退出逻辑照常执行。
     */
    public boolean isStrategyProtectionWorking(Long credentialId, QuantPosition position, String protectionType, boolean live) {
        if (!live || position == null || position.getId() == null || protectionType == null || protectionType.isBlank()) {
            return false;
        }
        try {
            return coordinated(credentialId, position, protectionType, () -> {
                QuantProtectionOrder local = findActive(credentialId, position, protectionType);
                return local != null && confirmOnExchange(credentialId, local, false);
            });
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
     * 清理同一持仓周期的重复硬止损。先逐张核验交易所事实，再保留最严格的一张；
     * 其余订单必须确认未成交并取得撤单终态，任何未知或触发状态均保持阻断。
     */
    @Override
    public boolean reconcileDuplicateHardStops(Long credentialId, QuantPosition position, boolean live) {
        if (credentialId == null || position == null || position.getId() == null
            || position.getProtectionCycleKey() == null || position.getProtectionCycleKey().isBlank()
            || position.getSymbol() == null || position.getSymbol().isBlank()
            || position.getPositionSide() == null
            || !("LONG".equalsIgnoreCase(position.getPositionSide()) || "SHORT".equalsIgnoreCase(position.getPositionSide()))) {
            return false;
        }
        try {
            return coordinated(credentialId, position, "HARD_STOP", () -> {
                var scope = new LambdaQueryWrapper<QuantProtectionOrder>()
                    .eq(QuantProtectionOrder::getCredentialId, credentialId)
                    .eq(QuantProtectionOrder::getPositionId, position.getId())
                    .eq(QuantProtectionOrder::getPositionCycleKey, position.getProtectionCycleKey())
                    .eq(QuantProtectionOrder::getSymbol, position.getSymbol())
                    .eq(QuantProtectionOrder::getPositionSide, position.getPositionSide())
                    .eq(QuantProtectionOrder::getProtectionType, "HARD_STOP")
                    .in(QuantProtectionOrder::getStatus, ACTIVE_STATUSES);
                List<QuantProtectionOrder> candidates = mapper.selectList(scope);
                if (candidates == null || candidates.isEmpty()) {
                    return false;
                }
                List<QuantProtectionOrder> verified = new java.util.ArrayList<>();
                for (QuantProtectionOrder candidate : candidates) {
                    if (candidate.getId() == null || candidate.getClientOrderId() == null || candidate.getClientOrderId().isBlank()
                        || candidate.getStopPrice() == null || candidate.getStopPrice().signum() <= 0
                        || candidate.getQuantity() == null || candidate.getQuantity().signum() <= 0
                        || !"STOP_MARKET".equalsIgnoreCase(Objects.toString(candidate.getOrderType(), ""))
                        || !credentialId.equals(candidate.getCredentialId())
                        || !position.getId().equals(candidate.getPositionId())
                        || !position.getProtectionCycleKey().equals(candidate.getPositionCycleKey())
                        || !position.getSymbol().equalsIgnoreCase(Objects.toString(candidate.getSymbol(), ""))
                        || !position.getPositionSide().equalsIgnoreCase(Objects.toString(candidate.getPositionSide(), ""))
                        || !"HARD_STOP".equals(candidate.getProtectionType())
                        || !ACTIVE_STATUSES.contains(candidate.getStatus())) {
                        return false;
                    }
                    if (!confirmOnExchange(credentialId, candidate, false)) {
                        return false;
                    }
                    verified.add(candidate);
                }
                if (verified.isEmpty()) {
                    return false;
                }
                boolean longSide = "LONG".equalsIgnoreCase(position.getPositionSide());
                QuantProtectionOrder keep = verified.stream()
                    .filter(candidate -> verified.stream().allMatch(other ->
                        (longSide
                            ? candidate.getStopPrice().compareTo(other.getStopPrice()) >= 0
                            : candidate.getStopPrice().compareTo(other.getStopPrice()) <= 0)
                            && candidate.getQuantity().compareTo(other.getQuantity()) >= 0))
                    .min(java.util.Comparator.comparing(QuantProtectionOrder::getId))
                    .orElse(null);
                // 若止损价和覆盖数量互相冲突，不能安全推断应保留哪一张，必须人工/专门恢复流程处理。
                if (keep == null) {
                    return false;
                }
                for (QuantProtectionOrder candidate : verified) {
                    if (!candidate.getId().equals(keep.getId()) && !cancelOne(credentialId, candidate, live, true)) {
                        return false;
                    }
                }
                List<QuantProtectionOrder> remaining = mapper.selectList(scope);
                return remaining != null && remaining.size() == 1
                    && keep.getId().equals(remaining.getFirst().getId())
                    && confirmOnExchange(credentialId, remaining.getFirst(), false);
            });
        } catch (ProtectionExecutionPendingException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * 恢复阶段只接受同一持仓周期唯一一张活动硬止损，并核验其交易所身份。
     * 多张活动硬止损必须先走独立清理流程，不能仅凭其中一张有效就解除恢复门禁。
     */
    public boolean isSingleHardStopWorking(Long credentialId, QuantPosition position) {
        if (credentialId == null || position == null || position.getId() == null
            || position.getProtectionCycleKey() == null || position.getProtectionCycleKey().isBlank()
            || position.getSymbol() == null || position.getPositionSide() == null) {
            return false;
        }
        try {
            return coordinated(credentialId, position, "HARD_STOP", () -> {
                List<QuantProtectionOrder> candidates = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
                    .eq(QuantProtectionOrder::getCredentialId, credentialId)
                    .eq(QuantProtectionOrder::getPositionId, position.getId())
                    .eq(QuantProtectionOrder::getPositionCycleKey, position.getProtectionCycleKey())
                    .eq(QuantProtectionOrder::getSymbol, position.getSymbol())
                    .eq(QuantProtectionOrder::getPositionSide, position.getPositionSide())
                    .eq(QuantProtectionOrder::getProtectionType, "HARD_STOP")
                    .in(QuantProtectionOrder::getStatus, ACTIVE_STATUSES));
                if (candidates == null || candidates.size() != 1) {
                    return false;
                }
                QuantProtectionOrder local = candidates.getFirst();
                return credentialId.equals(local.getCredentialId())
                    && position.getId().equals(local.getPositionId())
                    && position.getProtectionCycleKey().equals(local.getPositionCycleKey())
                    && position.getSymbol().equalsIgnoreCase(local.getSymbol())
                    && position.getPositionSide().equalsIgnoreCase(local.getPositionSide())
                    && "HARD_STOP".equals(local.getProtectionType())
                    && ACTIVE_STATUSES.contains(local.getStatus())
                    && position.isNativeWholeLegHardStop() == Boolean.TRUE.equals(local.getClosePosition())
                    && (!position.isNativeWholeLegHardStop() || position.getQuantity() != null && position.getQuantity().signum() > 0)
                    && confirmOnExchange(credentialId, local, false, position.getQuantity())
                    && (!position.isNativeWholeLegHardStop() || mapper.countOpenWholeLegHardStopOwner(local.getId()) == 1);
            });
        } catch (ProtectionExecutionPendingException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * 部分减仓 fallback 前必须确认对应条件单已撤销，避免双重首止盈。
     */
    public boolean cancelStrategyProtection(Long credentialId, QuantPosition position, String type) {
        if (credentialId == null || position == null || position.getId() == null
            || position.getProtectionCycleKey() == null || position.getProtectionCycleKey().isBlank()
            || type == null || type.isBlank()) {
            return false;
        }
        QuantProtectionOrder local =
            mapper.selectOne(new LambdaQueryWrapper<QuantProtectionOrder>().eq(QuantProtectionOrder::getCredentialId, credentialId)
                .eq(QuantProtectionOrder::getPositionId, position.getId())
                .eq(QuantProtectionOrder::getPositionCycleKey, position.getProtectionCycleKey())
                .eq(QuantProtectionOrder::getProtectionType, type)
                .orderByDesc(QuantProtectionOrder::getId).last("LIMIT 1"));
        if (local == null) {
            return true;
        }
        if (!Objects.equals(local.getPositionCycleKey(), position.getProtectionCycleKey())
            || local.getPositionSide() == null || position.getPositionSide() == null
            || !local.getPositionSide().equalsIgnoreCase(position.getPositionSide())
            || local.getSymbol() == null || position.getSymbol() == null
            || !local.getSymbol().equalsIgnoreCase(position.getSymbol())) {
            return false;
        }
        // 复用协调撤销入口：目标租约覆盖精确终态回查、撤单派发和本地状态写入。
        return cancelOne(credentialId, local, true, true);
    }

    /**
     * 精确读取本周期全部首止盈订单的成交量；重挂后的成交也保留，人工减仓不计入。
     */
    public BigDecimal firstTakeProfitExecutedQuantity(Long credentialId, QuantPosition position) {
        return firstProfitFacts(credentialId, position).executed();
    }

    @Override
    public boolean provesRoundedNativeHedgeFirstTakeProfit(Long credentialId, QuantPosition position,
            LocalDateTime openedAt, BigDecimal initialQuantity, BigDecimal frozenTarget, BigDecimal accounted) {
        if (credentialId == null || position == null || position.getId() == null || openedAt == null
            || !credentialId.equals(position.getCredentialId()) || position.getProtectionCycleKey() == null
            || position.getProtectionCycleKey().isBlank() || position.getSymbol() == null
            || !("LONG".equals(position.getPositionSide()) || "SHORT".equals(position.getPositionSide()))
            || initialQuantity == null || frozenTarget == null || accounted == null || accounted.signum() <= 0
            || frozenTarget.compareTo(accounted) <= 0 || position.getQuantity() == null
            || position.getQuantity().signum() <= 0
            || initialQuantity.subtract(accounted).compareTo(position.getQuantity()) != 0) {
            return false;
        }
        ExchangeGateway.Credential credential = executionApplicationService.requireExchangeCredential(credentialId);
        if (!"TESTNET".equalsIgnoreCase(credential.runMode())) return false;
        BigDecimal strategyHalf = initialQuantity.multiply(new BigDecimal("0.5"));
        if (frozenTarget.compareTo(strategyHalf) > 0) return false;
        var symbolRule = rule(credentialId, position.getSymbol());
        if (symbolRule == null || !"TRADING".equalsIgnoreCase(symbolRule.status())
            || !position.getSymbol().equalsIgnoreCase(symbolRule.symbol())
            || QuantityNormalizer.quantity(frozenTarget, symbolRule, "MARKET").compareTo(accounted) != 0
            || QuantityNormalizer.quantity(strategyHalf, symbolRule, "MARKET").compareTo(accounted) != 0) {
            return false;
        }
        return coordinated(credentialId, position, "FIRST_TP", () -> {
            var fill = confirmedFillSince(credentialId, position, openedAt, accounted);
            if (fill == null || fill.quantity() == null || fill.quantity().compareTo(accounted) != 0
                || fill.firstTakeProfitQuantity() == null || fill.firstTakeProfitQuantity().compareTo(accounted) != 0
                || fill.orderIds() == null || fill.orderIds().isEmpty()) {
                return false;
            }
            var facts = firstProfitFacts(credentialId, position);
            return !facts.working() && facts.executed().compareTo(accounted) == 0;
        });
    }

    private record FirstProfitFacts(BigDecimal executed, boolean working, Map<Long, ExchangeGateway.ProtectionOrderSnapshot> workingOrders,
                                    long oldestExecutedTriggerMillis) { }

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
        ExchangeGateway.Credential credential = executionApplicationService.requireExchangeCredential(credentialId);
        long credentialMs = (System.nanoTime() - phaseStartedAt) / 1_000_000L;
        long algoQueryMs = 0L;
        long childQueryMs = 0L;
        long dbUpdateMs = 0L;
        int queriedOrderCount = 0;
        BigDecimal total = BigDecimal.ZERO;
        boolean working = false;
        Map<Long, ExchangeGateway.ProtectionOrderSnapshot> workingOrders = new HashMap<>();
        for (QuantProtectionOrder order : orders) {
            // MISSING is an unresolved historical marker, not a terminal execution fact.
            if (recoverNeverSentIntent(credentialId, order)) {
                continue;
            }
            if (Set.of("NOT_SENT", "REJECTED").contains(Objects.toString(order.getStatus(), ""))
                && order.getExchangeOrderId() == null
                && (order.getExecutedQuantity() == null || order.getExecutedQuantity().signum() == 0)) {
                if (hasUnresolvedFirstProfitDispatch(credentialId, order)) {
                    throw new ProtectionExecutionPendingException("首止盈本地未发送记录与未决派发票据冲突，等待精确对账");
                }
                continue;
            }
            long[] queryTimes = new long[2];
            phaseStartedAt = System.nanoTime();
            ProtectionRead evidence;
            ExchangeGateway.ProtectionOrderSnapshot actual;
            try {
                evidence = readProtectionEvidence(credential, order, queryTimes);
                actual = evidence.snapshot();
            } catch (org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException absent) {
                if (hasUnresolvedFirstProfitDispatch(credentialId, order) || !hasPersistedSingleFirstProfitTerminal(order)) {
                    // An empty history lookup does not prove that an accepted or uncertain order never executed.
                    throw new ProtectionExecutionPendingException("首止盈精确查询未命中且缺少既有终态证据，保留原意图等待对账");
                }
                // A previously persisted exact terminal fact remains valid even after history retention expires.
                queriedOrderCount++;
                total = total.add(order.getExecutedQuantity());
                if (order.getExecutedQuantity().signum() == 0 && targetLease.get() != null) {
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
            if (!Objects.equals(order.getSymbol(), actual.symbol()) || !Objects.equals(order.getClientOrderId(), actual.clientAlgoId())
                || actual.algoId() == null || actual.algoId() <= 0 || order.getExchangeOrderId() != null && !order.getExchangeOrderId().equals(actual.algoId())
                || !(Boolean.TRUE.equals(order.getClosePosition()) ? matchesProtectionIdentity(order, actual) : sameTarget(order, actual.type(), actual.quantity(), actual.triggerPrice()))
                || !("SHORT".equalsIgnoreCase(order.getPositionSide()) ? "BUY" : "SELL").equalsIgnoreCase(actual.side())
                || !("BOTH".equalsIgnoreCase(actual.positionSide()) || Objects.equals(order.getPositionSide(), actual.positionSide()))) {
                throw new IllegalStateException("首平精确查询与持久化身份或参数冲突");
            }
            boolean active = Set.of("NEW", "WORKING", "ACCEPTED").contains(actual.status());
            if ("FINISHED".equals(actual.status()) && "dual_hedge_slope".equals(mapper.ownerPlugin(order.getId()))) {
                // A normalized snapshot can synthesize FINISHED and substitute the child's quantity.
                // Only reuse the original independent terminal Algo and exact child facts, with all strict checks.
                if (evidence.child() != null && "FINISHED".equalsIgnoreCase(evidence.algo().status())) {
                    persistVerifiedTriggeredProtection(credentialId, order, credential, evidence.algo(), evidence::child);
                    // Strict terminal persistence already wrote the same id, status and monotonic executed quantity.
                    // Do not publish a second identical update from the synthesized snapshot.
                    total = total.add(order.getExecutedQuantity());
                    continue;
                } else {
                    // The raw Algo is not terminal yet: keep the original fresh verification.
                    persistVerifiedTriggeredProtection(credentialId, order, credential);
                }
            }
            if (!active && (!Set.of("FINISHED", "CANCELED", "EXPIRED", "REJECTED").contains(actual.status())
                || actual.executedQuantity() == null && !"REJECTED".equals(actual.status()))) {
                throw new ProtectionExecutionPendingException();
            }
            working |= active;
            if (active && order.getId() != null) {
                workingOrders.put(order.getId(), actual);
            }
            BigDecimal executed = actual.executedQuantity() == null ? BigDecimal.ZERO : actual.executedQuantity();
            order.setExchangeOrderId(actual.algoId());
            order.setExecutedQuantity(executed.max(order.getExecutedQuantity() == null ? BigDecimal.ZERO : order.getExecutedQuantity()));
            order.setStatus(active ? "WORKING" : actual.status());
            phaseStartedAt = System.nanoTime();
            if (mapper.updateById(order) != 1) {
                throw new IllegalStateException("首平成交事实未可靠持久化，禁止重建目标");
            }
            dbUpdateMs += (System.nanoTime() - phaseStartedAt) / 1_000_000L;
            total = total.add(order.getExecutedQuantity());
        }
        long totalMs = (System.nanoTime() - totalStartedAt) / 1_000_000L;
        if (totalMs >= 500L) {
            log.warn("首次止盈核查阶段耗时偏高 credentialId={} symbol={} positionId={} firstTpOrderCount={} queriedOrderCount={} dbQueryMs={} credentialMs={} algoQueryMs={} childQueryMs={} dbUpdateMs={} totalMs={} executedQuantity={} working={}",
                credentialId, position.getSymbol(), position.getId(), orders.size(), queriedOrderCount, dbQueryMs, credentialMs,
                algoQueryMs, childQueryMs, dbUpdateMs, totalMs, total, working);
        }
        // Missing or old trigger evidence must not suppress a real/persistent protection alarm.
        long oldestTrigger = orders.stream().filter(o -> o.getExecutedQuantity() != null && o.getExecutedQuantity().signum() > 0)
            .mapToLong(o -> o.getTriggerTimeEpochMillis() == null ? 0L : o.getTriggerTimeEpochMillis()).min().orElse(0L);
        return new FirstProfitFacts(total, working, Map.copyOf(workingOrders), oldestTrigger);
    }

    private boolean hasUnresolvedFirstProfitDispatch(Long credentialId, QuantProtectionOrder order) {
        var dispatcher = requireLiveDispatcher();
        return dispatcher.activeProtectionTicket(credentialId, order.getSymbol(), order.getClientOrderId(), "PROTECT_CREATE") != null
            || dispatcher.activeProtectionTicket(credentialId, order.getSymbol(), order.getClientOrderId(), "PROTECT_CANCEL") != null;
    }

    /** Only previously persisted, independent single-leg terminal facts may survive an absent history lookup. */
    private boolean hasPersistedSingleFirstProfitTerminal(QuantProtectionOrder order) {
        BigDecimal executed = order.getExecutedQuantity();
        if (order.getId() == null || order.getExchangeOrderId() == null || order.getExchangeOrderId() <= 0
            || executed == null || executed.signum() < 0 || order.getQuantity() == null || order.getQuantity().signum() <= 0
            || executed.compareTo(order.getQuantity()) > 0 || "dual_hedge_slope".equals(mapper.ownerPlugin(order.getId()))) {
            return false;
        }
        String status = Objects.toString(order.getStatus(), "");
        // Historical FINISHED rows can lack final child quantity; never infer a partial/zero fill from them.
        return Set.of("CANCELED", "EXPIRED").contains(status)
            || "REJECTED".equals(status) && executed.signum() == 0
            || "FINISHED".equals(status) && executed.compareTo(order.getQuantity()) == 0;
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
                "LOCAL_STOP", "SYMBOL_STOP", "FIRST_TP", "STEP_TP", "DUAL_HEDGE_STEP_SL").in(QuantProtectionOrder::getStatus, statuses));
        return cancelKnownProtections(credentialId, orders, true);
    }

    @Override
    public boolean quiesceHedgeStopCloseProtections(Long credentialId, Long positionId, String cycleKey, String symbol, String positionSide) {
        if (credentialId == null || positionId == null || cycleKey == null || cycleKey.isBlank()
            || symbol == null || symbol.isBlank() || !("LONG".equals(positionSide) || "SHORT".equals(positionSide))) {
            throw new IllegalArgumentException("双向止损撤保护缺少精确持仓范围");
        }
        List<String> statuses = new java.util.ArrayList<>(ACTIVE_STATUSES);
        statuses.addAll(List.of("FINISHED", "MISSING", "TRIGGERING", "TRIGGERED", "PARTIALLY_FILLED", "FILLED"));
        var orders = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId)
            .eq(QuantProtectionOrder::getPositionId, positionId)
            .eq(QuantProtectionOrder::getPositionCycleKey, cycleKey)
            .eq(QuantProtectionOrder::getSymbol, symbol)
            .eq(QuantProtectionOrder::getPositionSide, positionSide)
            .in(QuantProtectionOrder::getProtectionType, "HARD_STOP", "DUAL_HEDGE_STEP_SL", "FIRST_TP")
            .in(QuantProtectionOrder::getStatus, statuses));
        for (QuantProtectionOrder order : orders) {
            if (!cancelOne(credentialId, order, true, false, true)) return false;
        }
        return true;
    }

    /** Reuse only an already fully attributed TESTNET first-profit child whose target has no remaining references. */
    private boolean canReuseSettledFirstProfit(Long credentialId, QuantProtectionOrder order) {
        if (order == null || !"FIRST_TP".equals(order.getProtectionType()) || !"FINISHED".equals(order.getStatus())
            || order.getQuantity() == null || order.getExecutedQuantity() == null || order.getQuantity().signum() <= 0
            || order.getQuantity().compareTo(order.getExecutedQuantity()) != 0 || targetLease.get() == null
            || !Objects.equals(credentialId, order.getCredentialId()) || order.getId() == null
            || order.getPositionId() == null || order.getPositionCycleKey() == null || order.getPositionCycleKey().isBlank()
            || order.getStrategyId() == null || order.getStrategyInstanceId() == null || order.getExchangeOrderId() == null
            || order.getClientOrderId() == null || order.getSymbol() == null) return false;
        var credential = executionApplicationService.requireExchangeCredential(credentialId);
        if (credential == null || !"TESTNET".equalsIgnoreCase(credential.runMode())
            || !"dual_hedge_slope".equals(mapper.ownerPlugin(order.getId()))) return false;
        var state = targetLease.get().state();
        if (state == null || state.currentOrderId() != null || state.pendingOrderId() != null || state.previousOrderId() != null
            || hasUnresolvedFirstProfitDispatch(credentialId, order)) return false;
        try {
            if (mapper.verifiedSettledFirstProfit(order) != 1) return false;
        } catch (org.springframework.dao.DataAccessException unavailable) {
            // Optional optimization: retain the existing exact exchange verification if the local proof cannot be read.
            log.debug("Settled first-profit proof unavailable; using exact exchange verification protectionId={}", order.getId());
            return false;
        }
        checkTargetLease();
        log.info("Reused exact settled first-profit child for TESTNET stop-close quiescence credentialId={} symbol={} protectionId={}",
            credentialId, order.getSymbol(), order.getId());
        return true;
    }

    @Override
    public HedgeFirstProfitQuiescence quiesceHedgeFirstTakeProfit(
        Long credentialId, Long positionId, String cycleKey, String symbol, String positionSide) {
        if (credentialId == null || positionId == null || cycleKey == null || cycleKey.isBlank()
            || symbol == null || !("LONG".equals(positionSide) || "SHORT".equals(positionSide))) {
            return HedgeFirstProfitQuiescence.PENDING;
        }
        var statuses = new java.util.ArrayList<>(ACTIVE_STATUSES);
        statuses.addAll(List.of("MISSING", "TRIGGERING", "TRIGGERED", "PARTIALLY_FILLED"));
        var orders = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId)
            .eq(QuantProtectionOrder::getPositionId, positionId)
            .eq(QuantProtectionOrder::getPositionCycleKey, cycleKey)
            .eq(QuantProtectionOrder::getSymbol, symbol)
            .eq(QuantProtectionOrder::getPositionSide, positionSide)
            .eq(QuantProtectionOrder::getProtectionType, "FIRST_TP")
            .in(QuantProtectionOrder::getStatus, statuses));
        if (orders.isEmpty()) {
            return HedgeFirstProfitQuiescence.NONE;
        }
        return cancelKnownProtections(credentialId, orders, true) ? HedgeFirstProfitQuiescence.QUIESCED : HedgeFirstProfitQuiescence.PENDING;
    }

    private boolean cancelKnownProtections(Long credentialId, List<QuantProtectionOrder> orders, boolean live) {
        for (QuantProtectionOrder order : orders) {
            if (!cancelOne(credentialId, order, live)) {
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
        ExchangeGateway.Credential credential = executionApplicationService.requireExchangeCredential(credentialId);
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
            local.setStatus("FINISHED");
            mapper.updateById(local);
            return true;
        }
        return false;
    }

    /**
     * 查询指定持仓方向是否仍有活动保护单，兼容旧版普通 STOP/TAKE_PROFIT 条件单。
     * 任一交易所查询不完整或订单身份不明确时抛错，调用方必须保留恢复阻断。
     */
    @Override
    public boolean hasActiveProtectionOrdersForPositionSide(Long credentialId, String symbol, String positionSide) {
        return hasActiveOrdersForPositionSide(credentialId, symbol, positionSide, false);
    }

    @Override
    public boolean hasAnyActiveOrderForPositionSide(Long credentialId, String symbol, String positionSide) {
        return hasActiveOrdersForPositionSide(credentialId, symbol, positionSide, true);
    }

    private boolean hasActiveOrdersForPositionSide(Long credentialId, String symbol, String positionSide, boolean includeOrdinary) {
        if (credentialId == null || symbol == null || symbol.isBlank() || positionSide == null || positionSide.isBlank()) {
            throw new IllegalArgumentException("保护单方向查询参数无效");
        }
        String targetSide = positionSide.toUpperCase(java.util.Locale.ROOT);
        if (!"LONG".equals(targetSide) && !"SHORT".equals(targetSide)) {
            throw new IllegalArgumentException("保护单方向必须为 LONG 或 SHORT");
        }
        ExchangeGateway.Credential credential = executionApplicationService.requireExchangeCredential(credentialId);
        List<ExchangeGateway.ProtectionOrderSnapshot> protections = gateway.queryProtectionOrders(credential, symbol);
        if (protections == null) throw new IllegalStateException("交易所条件保护单查询结果不完整");
        for (ExchangeGateway.ProtectionOrderSnapshot order : protections) {
            if (order == null || order.symbol() == null) throw new IllegalStateException("交易所条件保护单身份不完整");
            if (!symbol.equalsIgnoreCase(order.symbol())) continue;
            if (order.positionSide() == null) throw new IllegalStateException("交易所条件保护单缺少持仓方向");
            String side = order.positionSide().toUpperCase(java.util.Locale.ROOT);
            if (!"LONG".equals(side) && !"SHORT".equals(side)) throw new IllegalStateException("交易所条件保护单持仓方向无法确认");
            if (targetSide.equals(side) && !TERMINAL_EXCHANGE_ORDER_STATUSES.contains(
                order.status() == null ? "" : order.status().toUpperCase(java.util.Locale.ROOT))) return true;
        }
        List<ExchangeGateway.OrderSnapshot> legacyOrders = gateway.queryOrders(credential, symbol);
        if (legacyOrders == null) throw new IllegalStateException("交易所旧版条件委托查询结果不完整");
        for (ExchangeGateway.OrderSnapshot order : legacyOrders) {
            if (order == null || order.symbol() == null) throw new IllegalStateException("交易所旧版委托身份不完整");
            if (!symbol.equalsIgnoreCase(order.symbol()) || !includeOrdinary && !LEGACY_PROTECTION_ORDER_TYPES.contains(
                order.type() == null ? "" : order.type().toUpperCase(java.util.Locale.ROOT))) continue;
            if (order.positionSide() == null) throw new IllegalStateException("交易所旧版条件委托缺少持仓方向");
            String side = order.positionSide().toUpperCase(java.util.Locale.ROOT);
            if (!"LONG".equals(side) && !"SHORT".equals(side)) throw new IllegalStateException("交易所旧版条件委托持仓方向无法确认");
            if (targetSide.equals(side) && !TERMINAL_EXCHANGE_ORDER_STATUSES.contains(
                order.status() == null ? "" : order.status().toUpperCase(java.util.Locale.ROOT))) return true;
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
     * 撤销指定持仓周期仍有效的保护订单，并返回是否全部确认撤销。
     */
    public boolean cancelActiveProtectionOrders(Long credentialId, Long positionId, String cycleKey, boolean live) {
        if (credentialId == null || positionId == null) {
            return true;
        }
        List<QuantProtectionOrder> orders =
            mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>().eq(QuantProtectionOrder::getCredentialId, credentialId).eq(QuantProtectionOrder::getPositionId,
                positionId).eq(cycleKey != null, QuantProtectionOrder::getPositionCycleKey, cycleKey).in(QuantProtectionOrder::getProtectionType, "HARD_STOP", "LOCAL_STOP",
                "SYMBOL_STOP", "FIRST_TP", "STEP_TP", "DUAL_HEDGE_STEP_SL").and(query -> query.in(QuantProtectionOrder::getStatus, ACTIVE_STATUSES).or().eq(QuantProtectionOrder::getStatus, "MISSING")));
        return cancelKnownProtections(credentialId, orders, live);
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
                .in(QuantProtectionOrder::getProtectionType, "HARD_STOP", "LOCAL_STOP", "SYMBOL_STOP", "FIRST_TP", "STEP_TP", "DUAL_HEDGE_STEP_SL")
                .and(query -> query.in(QuantProtectionOrder::getStatus, ACTIVE_STATUSES).or().eq(QuantProtectionOrder::getStatus, "MISSING")));
        return cancelKnownProtections(credentialId, orders, live);
    }

    /**
     * 开仓前的空仓清理屏障。网络调用由运行时恢复线程执行；列表缺单不作为撤单终态证明，
     * 手工委托不撤，带本系统前缀但缺少账本归属的委托阻断开仓并等待核查。
     */
    public boolean prepareEntryProtectionCleanup(Long credentialId, String symbol, boolean live) {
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
            var credential = executionApplicationService.requireExchangeCredential(credentialId);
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
            return clean;
        } finally {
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
     * 本地兜底接管时只撤销本次触发的同类型交易所保护单，其它保护继续保留。
     * 精确核实整个周期的在途条件单与子订单；触发中或结果未知时不允许补平，返回后仍须刷新持仓并由持久化派发门禁提交只减仓订单。
     */
    public boolean prepareLocalExit(Long credentialId, QuantPosition position, String protectionType) {
        if (position == null || position.getId() == null || position.getProtectionCycleKey() == null) {
            return false;
        }
        var credential = executionApplicationService.requireExchangeCredential(credentialId);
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
                var actual = readProtectionSnapshot(credential, order);
                if (Boolean.TRUE.equals(order.getClosePosition()) && actual != null && "FINISHED".equals(actual.status())) {
                    if (persistVerifiedTriggeredProtection(credentialId, order, credential) == null) return false;
                    continue;
                }
                if (actual == null || !Objects.equals(order.getSymbol(), actual.symbol()) || !Objects.equals(order.getClientOrderId(), actual.clientAlgoId())
                    || actual.algoId() == null || actual.algoId() <= 0
                    || order.getExchangeOrderId() != null && !order.getExchangeOrderId().equals(actual.algoId())
                    || !(Boolean.TRUE.equals(order.getClosePosition()) ? matchesProtectionIdentity(order, actual) : sameTarget(order, actual.type(), actual.quantity(), actual.triggerPrice()))
                    || !("SHORT".equalsIgnoreCase(order.getPositionSide()) ? "BUY" : "SELL").equalsIgnoreCase(actual.side())
                    || !("BOTH".equalsIgnoreCase(actual.positionSide()) || Objects.equals(order.getPositionSide(), actual.positionSide()))) {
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
                order.setExchangeOrderId(actual.algoId());
                if (mapper.updateById(order) != 1) {
                    return false;
                }
            }
            // 本地接管哪个保护目标，就先撤销并精确确认同类型交易所条件单；
            // 其它类型保护继续保留，尤其不能因止盈回退而撤掉整仓硬止损。
            for (var order : orders) {
                if (Objects.equals(protectionType, order.getProtectionType()) && ACTIVE_STATUSES.contains(order.getStatus())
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
     * 检查指定策略实例是否仍有未终结的保护单责任。
     * 只按保护单创建时持久化的实例归属查询，不根据当前交易对反推历史订单归属。
     */
    public boolean hasUnresolvedOrdersForInstances(Set<Long> instanceIds) {
        if (instanceIds == null || instanceIds.isEmpty()) {
            return false;
        }
        Long count = mapper.selectCount(new LambdaQueryWrapper<QuantProtectionOrder>()
            .in(QuantProtectionOrder::getStrategyInstanceId, instanceIds)
            .in(QuantProtectionOrder::getStatus, UNRESOLVED_STATUSES));
        return count != null && count > 0
            || mapper.countUnresolvedLegacyOrdersForInstances(instanceIds, UNRESOLVED_STATUSES) > 0
            || mapper.countUnattributedLegacyOrdersForInstances(instanceIds, UNRESOLVED_STATUSES) > 0;
    }

    /** 按策略定义身份检查未终结保护单，覆盖历史保护单缺少实例 ID 的情况。 */
    public boolean hasUnresolvedOrdersForStrategy(Long strategyId) {
        if (strategyId == null) {
            return false;
        }
        Long count = mapper.selectCount(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getStrategyId, strategyId)
            .in(QuantProtectionOrder::getStatus, UNRESOLVED_STATUSES));
        return count != null && count > 0
            || mapper.countUnattributedLegacyOrdersForStrategy(strategyId, UNRESOLVED_STATUSES) > 0;
    }

    /**
     * 交易所统一网关。
     */
    /** Exact full close already journaled; callers retain recovery fences while waiting for account projection. */
    public static final class ConfirmedFullProtectionSettlementPendingException extends ProtectionExecutionPendingException {
        private final long triggeredAt;
        public ConfirmedFullProtectionSettlementPendingException(long triggeredAt) {
            super("Confirmed full protection fill awaiting settlement");
            this.triggeredAt = triggeredAt;
        }
        public boolean isRecent(long nowMillis) {
            return triggeredAt > 0 && nowMillis >= triggeredAt && nowMillis - triggeredAt < 15_000L;
        }
    }

    public static class ProtectionExecutionPendingException extends org.dromara.quant.protection.ProtectionExecutionPendingException {
        public ProtectionExecutionPendingException() {
            super("保护单正在触发/已成交，等待持仓及成交对账");
        }

        protected ProtectionExecutionPendingException(String message) {
            super(message);
        }

        protected ProtectionExecutionPendingException(String message, long confirmedFirstProfitTriggerMillis) {
            super(message, confirmedFirstProfitTriggerMillis);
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
