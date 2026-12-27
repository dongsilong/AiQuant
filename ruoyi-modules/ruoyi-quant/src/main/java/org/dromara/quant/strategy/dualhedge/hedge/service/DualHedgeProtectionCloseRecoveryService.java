package org.dromara.quant.strategy.dualhedge.hedge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.protection.ProtectionOrderJournalService.ConfirmedProtectionFill;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.runtime.telemetry.StrategyPositionReturnRate;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 将 Binance 保护 Algo 的已核实子订单成交同步回双向策略持仓腿和轮次。
 *
 * <p>仅采用公共保护账本能够证明的成交，并与账户当前剩余数量交叉验证；
 * 不会将空仓快照本身当作成交证明，也不会覆盖 PENDING/UNKNOWN 的本地平仓执行。</p>
 */
@Slf4j
@Service
public class DualHedgeProtectionCloseRecoveryService {

    private static final Set<String> RUN_MODES = Set.of("LIVE", "TESTNET");
    private static final Set<String> ROUND_STATUSES = Set.of("OPENING", "OPEN", "DEGRADED", "CLOSING");
    private static final Set<String> LEG_STATUSES = Set.of("OPEN", "CLOSING");

    private final QuantStrategyHedgeRoundService roundService;
    private final StrategyPositionStateService positionStateService;
    private final DualHedgePositionStateService hedgePositionStateService;
    private final ExecutionRecordService executionRecordService;
    private final StrategyFillAllocationMapper fillAllocationMapper;
    private final StrategyRuntimeExecutionCapability executionService;
    private final StrategyProtectionCapability protectionService;
    private final QuantPositionMapper positionMapper;
    private final StrategyTradeNotificationCapability notifications;
    private final QuantStrategyMapper strategies;
    private final QuantSymbolMapper symbols;
    private final TransactionTemplate transaction;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher protectionEvents;

    public DualHedgeProtectionCloseRecoveryService(
            QuantStrategyHedgeRoundService roundService,
            StrategyPositionStateService positionStateService,
            DualHedgePositionStateService hedgePositionStateService,
            ExecutionRecordService executionRecordService,
            StrategyFillAllocationMapper fillAllocationMapper,
            StrategyRuntimeExecutionCapability executionService,
            StrategyProtectionCapability protectionService,
            QuantPositionMapper positionMapper,
            StrategyTradeNotificationCapability notifications,
            QuantStrategyMapper strategies,
            QuantSymbolMapper symbols,
            PlatformTransactionManager transactionManager) {
        this.roundService = roundService;
        this.positionStateService = positionStateService;
        this.hedgePositionStateService = hedgePositionStateService;
        this.executionRecordService = executionRecordService;
        this.fillAllocationMapper = fillAllocationMapper;
        this.executionService = executionService;
        this.protectionService = protectionService;
        this.positionMapper = positionMapper;
        this.notifications = notifications;
        this.strategies = strategies;
        this.symbols = symbols;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /**
     * 在本地 CLOSE RESERVED 被领取前，优先收敛已经由保护 Algo 完成的减仓事实。
     */
    public void reconcile(Long instanceId) {
        reconcile(instanceId, null);
    }

    void reconcile(Long instanceId, Long roundId) {
        reconcile(instanceId, roundId, null);
    }

    void reconcile(Long instanceId, Long roundId, String exactLeg) {
        if (exactLeg != null && (roundId == null || !Set.of("LONG", "SHORT").contains(exactLeg))) {
            return;
        }
        if (instanceId == null) {
            return;
        }
        var exact = roundId == null ? null : roundService.findById(roundId);
        if (roundId != null && (exact == null || !instanceId.equals(exact.getInstanceId()))) {
            return;
        }
        List<QuantStrategyHedgeRound> rounds = roundId == null
            ? roundService.findUnfinishedByInstance(instanceId) : List.of(exact);
        QuantStrategyHedgeRound first = rounds.stream()
            .filter(round -> round != null && round.getCredentialId() != null)
            .findFirst().orElse(null);
        if (first == null) {
            return;
        }
        Long credentialId = first.getCredentialId();
        if (rounds.stream().anyMatch(round -> round != null && round.getCredentialId() != null
            && !credentialId.equals(round.getCredentialId()))) {
            log.error("双向策略实例关联了多个交易凭证，拒绝保护成交恢复 instanceId={}", instanceId);
            return;
        }
        // A protection fill can only belong to a linked OPEN/CLOSING leg. Other
        // recovery paths own reservations and unlinked positions; do not query Binance here for them.
        List<QuantStrategyHedgeRound> candidates = rounds.stream()
            .filter(round -> round != null && round.getId() != null
                && instanceId.equals(round.getInstanceId()) && credentialId.equals(round.getCredentialId())
                && round.getStatus() != null && ROUND_STATUSES.contains(round.getStatus())
                && round.getStrategyId() != null && round.getSymbol() != null
                && (linkedLeg(round.getLongPositionId(), round.getLongLegStatus())
                    || linkedLeg(round.getShortPositionId(), round.getShortLegStatus())))
            .toList();
        if (candidates.isEmpty()) {
            return;
        }
        RuntimeCredentialSnapshot credential = executionService.requireRuntimeCredential(credentialId);
        if (credential == null || credential.runMode() == null
            || !RUN_MODES.contains(credential.runMode().toUpperCase(java.util.Locale.ROOT))) {
            return;
        }
        // Query precisely one symbol only when all candidates share that verified scope.
        // The gateway coalesces concurrent same-credential/symbol requests; never use a stale cache.
        String symbol = candidates.getFirst().getSymbol();
        boolean singleSymbol = !symbol.isBlank() && symbol.equals(symbol.trim())
            && candidates.stream().allMatch(round -> symbol.equalsIgnoreCase(round.getSymbol()));
        List<ExchangeGateway.PositionSnapshot> snapshots = singleSymbol
            ? executionService.queryClosePositionsForRuntime(credentialId, symbol)
            : executionService.queryPositionsForRuntime(credentialId);
        if (snapshots == null) {
            return;
        }
        for (QuantStrategyHedgeRound round : candidates) {
            if (exactLeg == null || "LONG".equals(exactLeg)) reconcileLeg(round, "LONG", snapshots, credential.runMode());
            if (exactLeg == null || "SHORT".equals(exactLeg)) reconcileLeg(round, "SHORT", snapshots, credential.runMode());
        }
    }

    private static boolean linkedLeg(Long positionId, String status) {
        return positionId != null && status != null && LEG_STATUSES.contains(status);
    }

    private void reconcileLeg(QuantStrategyHedgeRound round, String legKey,
                              List<ExchangeGateway.PositionSnapshot> snapshots, String runMode) {
        try {
            Candidate candidate = inspect(round, legKey, snapshots, runMode);
            if (candidate == null) {
                return;
            }
            commitVerified(candidate, round, legKey);
        } catch (RuntimeException ex) {
            log.warn("双向策略保护成交尚未满足安全恢复条件，保留原持仓及轮次状态 roundId={} legKey={}",
                round.getId(), legKey, ex);
        }
    }

    private boolean commitVerified(Candidate candidate, QuantStrategyHedgeRound round, String legKey) {
        Boolean settled = transaction.execute(status -> apply(candidate));
        if (Boolean.TRUE.equals(settled)) {
            log.warn("双向策略已按保护子订单成交事实恢复持仓腿 instanceId={} roundId={} symbol={} legKey={} remainingQuantity={} protectionOrderIds={}",
                candidate.instanceId(), candidate.roundId(), candidate.symbol(), legKey,
                candidate.remainingQuantity(), candidate.fill().orderIds());
            // The position/round is already committed. A native whole-leg stop still protects
            // the remainder, but its strict reduction proof needs attributed child fills.
            // Read only the canonical children just established by recoverConfirmedFillSince;
            // never replace missing fills with inferred amounts, or wait for periodic history.
            if (candidate.expediteNativeReduction()) {
                for (Long child : new java.util.LinkedHashSet<>(candidate.fill().orderIds())) {
                    if (child == null || child <= 0) continue;
                    try {
                        executionService.reconcileOrderFillsForRuntime(candidate.credentialId(), candidate.symbol(), child);
                    } catch (RuntimeException ex) {
                        log.warn("双向整腿首盈子单成交暂待精确补采，保留原保护与周期恢复 roundId={} legKey={} orderId={}",
                            candidate.roundId(), candidate.legKey(), child, ex);
                    }
                }
            }
            if (protectionEvents != null && candidate.remainingQuantity().signum() > 0) {
                protectionEvents.publishEvent(new DualHedgeRuntimeRecoveryCoordinator.ProtectionRefreshRequested(
                    candidate.instanceId(), candidate.roundId(), candidate.legKey()));
            }
        }
        return Boolean.TRUE.equals(settled);
    }

    /** Do not apply the generic candidate unless the exact private child belongs to this verified cycle. */
    boolean reconcilePrivateChild(org.dromara.quant.execution.PrivateReductionFillHint hint,
            org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper.ProtectionWakeTarget target) {
        var round = roundService.findById(target.roundId());
        if (round == null || !target.instanceId().equals(round.getInstanceId())
            || !hint.credentialId().equals(round.getCredentialId()) || !hint.symbol().equals(round.getSymbol())
            || !ROUND_STATUSES.contains(round.getStatus())
            || !target.positionId().equals("LONG".equals(hint.leg()) ? round.getLongPositionId() : round.getShortPositionId())) return true;
        var state = positionStateService.findByInstance(target.instanceId(), hint.leg());
        if (state == null || !target.positionId().equals(state.getPositionId()) || !target.cycleKey().equals(state.getPositionCycleKey())
            || state.getOpenedAt() == null || state.getOpenedAt().toInstant(ZoneOffset.UTC).isAfter(hint.at())) return true;
        var credential = executionService.requireRuntimeCredential(hint.credentialId());
        if (credential == null || !hint.mode().equalsIgnoreCase(credential.runMode())) return true;
        var snapshots = executionService.queryClosePositionsForRuntime(hint.credentialId(), hint.symbol());
        if (snapshots == null) return false;
        var candidate = inspect(round, hint.leg(), snapshots, credential.runMode());
        return candidate != null && target.cycleKey().equals(candidate.cycleKey())
            && target.positionId().equals(candidate.positionId()) && candidate.fill().orderIds().contains(hint.orderId())
            && commitVerified(candidate, round, hint.leg());
    }

    private Candidate inspect(QuantStrategyHedgeRound round, String legKey,
                              List<ExchangeGateway.PositionSnapshot> snapshots, String runMode) {
        Long positionId = "LONG".equals(legKey) ? round.getLongPositionId() : round.getShortPositionId();
        String legStatus = "LONG".equals(legKey) ? round.getLongLegStatus() : round.getShortLegStatus();
        if (!linkedLeg(positionId, legStatus)
            || round.getCredentialId() == null || round.getStrategyId() == null
            || round.getInstanceId() == null || round.getSymbol() == null) {
            return null;
        }

        QuantStrategyPositionState state = positionStateService.findByInstance(round.getInstanceId(), legKey);
        if (!validState(state, round, legKey, positionId)) {
            return null;
        }
        if ("CLOSED".equals(state.getStatus()) && "CLOSED".equals(legStatus)) {
            return null;
        }

        // For a filled first take profit followed by a complete stop, stage evidence only.
        // The close verifier will prove order using immutable trade times and settle both atomically.
        QuantExecutionRecord sentClose = null;
        if ("EXIT_PENDING".equals(state.getStatus())) {
            QuantExecutionRecord pending = executionRecordService.find(round.getCredentialId(), state.getPendingIdempotencyKey());
            if (pending != null && pending.getExchangeOrderId() != null
                && Set.of("CONFIRMED", "RECOVERED").contains(Objects.toString(pending.getExecutionStatus(), ""))) {
                if (!"FIRST_TAKE_PROFIT".equals(state.getPendingAction()) || !"CLOSE".equals(pending.getOperationType())
                    || !"FILLED".equals(pending.getExchangeOrderStatus())
                    || !Objects.equals(round.getCredentialId(), pending.getCredentialId())
                    || !Objects.equals(round.getStrategyId(), pending.getStrategyId())
                    || !Objects.equals(round.getInstanceId(), pending.getStrategyInstanceId())
                    || !Objects.equals(round.getSymbol(), pending.getSymbol())
                    || !Objects.equals(positionId, pending.getPositionId())
                    || !Objects.equals(state.getPositionCycleKey(), pending.getPositionCycleKey())
                    || !Objects.equals(state.getPendingIdempotencyKey(), pending.getIdempotencyKey())
                    || !Objects.equals(state.getPendingClientOrderId(), pending.getClientOrderId())) {
                    return null;
                }
                sentClose = pending;
            }
        }

        QuantPosition position = positionMapper.selectById(positionId);
        if (position == null || !Objects.equals(positionId, position.getId())
            || !Objects.equals(round.getCredentialId(), position.getCredentialId())
            || !round.getSymbol().equalsIgnoreCase(Objects.toString(position.getSymbol(), ""))
            || !legKey.equalsIgnoreCase(Objects.toString(position.getPositionSide(), ""))
            || position.getQuantity() == null || position.getQuantity().signum() < 0) {
            return null;
        }
        position.setProtectionCycleKey(state.getPositionCycleKey());

        List<ExchangeGateway.PositionSnapshot> symbolPositions = snapshots.stream()
            .filter(item -> item != null && round.getSymbol().equalsIgnoreCase(Objects.toString(item.symbol(), "")))
            .toList();
        if (symbolPositions.stream().anyMatch(item -> item.side() == null || item.quantity() == null
            || !Set.of("LONG", "SHORT").contains(item.side().toUpperCase(java.util.Locale.ROOT)))) {
            return null;
        }
        List<ExchangeGateway.PositionSnapshot> matches = symbolPositions.stream()
            .filter(item -> legKey.equalsIgnoreCase(item.side()))
            .toList();
        if (matches.size() > 1) {
            return null;
        }
        BigDecimal remainingQuantity = matches.isEmpty()
            ? BigDecimal.ZERO : matches.getFirst().quantity().abs();

        BigDecimal initialQuantity = state.getInitialPositionQty();
        BigDecimal firstTakeProfitExecuted = state.getFirstTakeProfitExecutedQty() == null
            ? BigDecimal.ZERO : state.getFirstTakeProfitExecutedQty();
        if (initialQuantity == null || initialQuantity.signum() <= 0
            || firstTakeProfitExecuted.signum() < 0 || firstTakeProfitExecuted.compareTo(initialQuantity) > 0
            || remainingQuantity.compareTo(initialQuantity.subtract(firstTakeProfitExecuted)) > 0) {
            return null;
        }
        var cycleFills = fillAllocationMapper.summarizeHedgePositionCycleFills(
            round.getCredentialId(), round.getStrategyId(), round.getInstanceId(), round.getSymbol(),
            legKey, state.getPositionCycleKey());
        if (cycleFills == null || number(cycleFills.get("invalid_role_count")) != 0
            || !(cycleFills.get("open_qty") instanceof BigDecimal openQuantity)
            || !(cycleFills.get("local_close_qty") instanceof BigDecimal localCloseQuantity)
            || openQuantity.compareTo(initialQuantity) != 0
            || localCloseQuantity.signum() < 0 || localCloseQuantity.compareTo(openQuantity) > 0) {
            return null;
        }
        if ("CLOSED".equals(state.getStatus()) && remainingQuantity.signum() != 0) {
            return null;
        }
        if (!"CLOSED".equals(state.getStatus())
            && remainingQuantity.compareTo(state.getPositionQty()) > 0) {
            return null;
        }
        if (("OPEN".equals(state.getStatus()) || "EXIT_PENDING".equals(state.getStatus()))
            && remainingQuantity.compareTo(state.getPositionQty()) == 0) {
            return null;
        }

        // local_close_qty 排除了保护子单，用周期总成交净额求保护成交累计量。
        BigDecimal expectedProtectionExecuted = openQuantity.subtract(localCloseQuantity).subtract(remainingQuantity);
        if (expectedProtectionExecuted.signum() <= 0 || state.getOpenedAt() == null) {
            return null;
        }
        if (sentClose != null && (remainingQuantity.signum() != 0 || localCloseQuantity.signum() <= 0
            || !hasAllocatedLocalTakeProfit(round, legKey, state, sentClose.getExchangeOrderId()))) {
            return null;
        }
        var fill = protectionService.recoverConfirmedFillSince(
            round.getCredentialId(), position, state.getOpenedAt(), expectedProtectionExecuted);
        if (fill == null || fill.quantity() == null
            || fill.quantity().compareTo(expectedProtectionExecuted) != 0
            || fill.averagePrice() == null || fill.averagePrice().signum() <= 0
            || fill.eventTime() == null || fill.orderIds() == null || fill.orderIds().isEmpty()) {
            return null;
        }

        if (sentClose != null) {
            if (fill.orderIds().size() == 1) {
                Long child = fill.orderIds().getFirst();
                if (child != null && child > 0 && !child.equals(sentClose.getExchangeOrderId())) {
                    executionService.reconcileOrderFillsForRuntime(round.getCredentialId(), round.getSymbol(), child);
                }
            }
            return null;
        }

        // Only the frozen TESTNET hybrid needs this additional exact-child wake.
        // Malformed legacy configuration must not prevent recovery of a real closing fill.
        boolean expediteNativeReduction = false;
        if (remainingQuantity.signum() > 0 && fill.firstTakeProfitQuantity().signum() > 0) {
            try {
                expediteNativeReduction = DualHedgeWholeLegHardStopPolicy.frozen(state.getStrategyParamsSnapshot(), runMode);
            } catch (IllegalArgumentException ex) {
                log.warn("双向保护成交已核实，但冻结参数不可读，继续原恢复流程 roundId={} legKey={}", round.getId(), legKey);
            }
        }
        return new Candidate(round.getId(), round.getInstanceId(), round.getCredentialId(),
            round.getStrategyId(), round.getSymbol(), legKey, positionId, state.getPositionCycleKey(),
            state.getVersion(), state.getStatus(), state.getPositionQty(), position.getQuantity(),
            state.getPendingAction(),
            state.getPendingIdempotencyKey(), state.getPendingClientOrderId(), remainingQuantity,
            fill, state.getOpenedAt(), state.getEntryPrice() != null && state.getEntryPrice().signum() > 0
                ? state.getEntryPrice() : position.getEntryPrice(), expediteNativeReduction);
    }

    private boolean hasAllocatedLocalTakeProfit(QuantStrategyHedgeRound round, String legKey,
            QuantStrategyPositionState state, Long orderId) {
        var fills = fillAllocationMapper.findAllocationsByOrder(round.getCredentialId(), round.getSymbol(), orderId);
        return fills != null && !fills.isEmpty() && fills.stream().allMatch(row -> row != null
            && number(row.get("strategy_id")) == round.getStrategyId()
            && number(row.get("strategy_instance_id")) == round.getInstanceId()
            && number(row.get("exchange_order_id")) == orderId
            && legKey.equals(row.get("position_side")) && "CLOSE".equals(row.get("fill_role"))
            && state.getPositionCycleKey().equals(row.get("position_cycle_key"))
            && row.get("allocated_qty") instanceof BigDecimal quantity && quantity.signum() > 0);
    }

    private boolean apply(Candidate candidate) {
        QuantStrategyHedgeRound round = roundService.findByIdForUpdate(candidate.roundId());
        if (round == null || !candidate.instanceId().equals(round.getInstanceId())
            || !candidate.credentialId().equals(round.getCredentialId())
            || !candidate.strategyId().equals(round.getStrategyId())
            || !candidate.symbol().equalsIgnoreCase(Objects.toString(round.getSymbol(), ""))
            || !ROUND_STATUSES.contains(round.getStatus())) {
            return false;
        }
        String roundLegStatus = "LONG".equals(candidate.legKey())
            ? round.getLongLegStatus() : round.getShortLegStatus();
        Long roundPositionId = "LONG".equals(candidate.legKey())
            ? round.getLongPositionId() : round.getShortPositionId();
        if (!LEG_STATUSES.contains(roundLegStatus) || !candidate.positionId().equals(roundPositionId)) {
            return false;
        }

        // 保持 round -> execution -> quant_position -> strategy_position_state 的行锁顺序。
        QuantStrategyPositionState beforeLock = positionStateService.findByInstance(
            candidate.instanceId(), candidate.legKey());
        if (!matchesCandidateState(beforeLock, candidate)) {
            return false;
        }

        QuantExecutionRecord reservedClose = null;
        if ("EXIT_PENDING".equals(candidate.stateStatus())) {
            reservedClose = executionRecordService.findForUpdate(
                candidate.credentialId(), candidate.pendingIdempotencyKey());
            if (!matchesPendingClose(reservedClose, candidate)) {
                return false;
            }
        }

        List<QuantExecutionRecord> unresolved = executionRecordService.findUnresolvedByStrategyInstance(
            candidate.instanceId());
        for (QuantExecutionRecord execution : unresolved) {
            if (!samePositionCycleClose(execution, candidate)) {
                continue;
            }
            if (reservedClose == null || !Objects.equals(reservedClose.getId(), execution.getId())) {
                return false;
            }
        }

        // 与账户持仓同步保持 quant_position -> strategy_position_state 的行锁顺序。
        int positionUpdated = positionMapper.update(null, new LambdaUpdateWrapper<QuantPosition>()
            .eq(QuantPosition::getId, candidate.positionId())
            .eq(QuantPosition::getCredentialId, candidate.credentialId())
            .eq(QuantPosition::getSymbol, candidate.symbol())
            .eq(QuantPosition::getPositionSide, candidate.legKey())
            .eq(QuantPosition::getQuantity, candidate.localPositionQty())
            .set(QuantPosition::getQuantity, candidate.remainingQuantity())
            .set(QuantPosition::getUpdatedAt, LocalDateTime.now(ZoneOffset.UTC)));
        if (positionUpdated != 1) {
            return false;
        }

        QuantStrategyPositionState state = positionStateService.findByInstanceForUpdate(
            candidate.instanceId(), candidate.legKey());
        if (!matchesCandidateState(state, candidate)) {
            throw new IllegalStateException("保护成交恢复时策略持仓状态已并发变化，回滚本地持仓数量更新");
        }

        if (reservedClose != null && "RESERVED".equals(reservedClose.getExecutionStatus())
            && !executionRecordService.failReservedManualCloseAfterProtectionFill(
            reservedClose, "保护子订单已确认成交，尚未派发的本地平仓预留已终止")) {
            throw new IllegalStateException("保护成交恢复无法原子终止未派发的本地平仓预留");
        }

        if (candidate.fill().firstTakeProfitQuantity().signum() > 0) {
            hedgePositionStateService.reconcileProtectionTriggeredClose(
                candidate.instanceId(), candidate.legKey(), candidate.positionId(), candidate.cycleKey(),
                state.getStatus(), state.getPositionQty(), state.getVersion(), state.getPendingAction(),
                state.getPendingIdempotencyKey(), state.getPendingClientOrderId(), candidate.remainingQuantity(),
                candidate.fill().firstTakeProfitQuantity());
        } else {
            hedgePositionStateService.reconcileProtectionTriggeredClose(
                candidate.instanceId(), candidate.legKey(), candidate.positionId(), candidate.cycleKey(),
                state.getStatus(), state.getPositionQty(), state.getVersion(), state.getPendingAction(),
                state.getPendingIdempotencyKey(), state.getPendingClientOrderId(), candidate.remainingQuantity());
        }
        roundService.reconcileProtectionTriggeredLeg(
            candidate.roundId(), candidate.legKey(), candidate.positionId(),
            candidate.remainingQuantity().signum() == 0 ? "CLOSED" : "OPEN", round.getVersion());
        enqueueProtectionCloseNotifications(candidate, state);
        return true;
    }

    private void enqueueProtectionCloseNotifications(Candidate candidate, QuantStrategyPositionState state) {
        if (candidate.fill().executedQuantitiesByOrder().isEmpty()) {
            return;
        }
        if (candidate.entryPrice() == null || candidate.entryPrice().signum() <= 0) {
            log.error("保护子订单平仓通知缺少开仓价 roundId={} legKey={}", candidate.roundId(), candidate.legKey());
            return;
        }
        try {
            var strategy = strategies.selectById(candidate.strategyId());
            var symbol = symbols.selectOne(new LambdaQueryWrapper<QuantSymbol>()
                .eq(QuantSymbol::getSymbol, candidate.symbol().toUpperCase(java.util.Locale.ROOT)));
            String quoteAsset = symbol == null ? null : symbol.getQuoteAsset();
            enqueueProtectionChildren(candidate, state, strategy, quoteAsset);
        } catch (RuntimeException ex) {
            log.error("保护子订单平仓通知读取元数据失败，不阻断持仓结算 roundId={} legKey={}",
                candidate.roundId(), candidate.legKey(), ex);
        }
    }

    private void enqueueProtectionChildren(Candidate candidate, QuantStrategyPositionState state,
            org.dromara.quant.strategy.domain.QuantStrategy strategy, String quoteAsset) {
        // The proof is cumulative; the existing close outbox deduplicates each exact exchange child.
        for (Long orderId : candidate.fill().orderIds()) {
            BigDecimal executed = candidate.fill().executedQuantitiesByOrder().get(orderId);
            if (executed == null || executed.signum() <= 0) {
                continue;
            }
            try {
                BigDecimal triggerRoi = StrategyPositionReturnRate.calculate(candidate.legKey(), executed, candidate.entryPrice(),
                    candidate.fill().triggerMarkPricesByOrder().get(orderId), state.getFrozenLeverage());
                notifications.notifyCloseByOrderDeferred(strategy, candidate.credentialId(), candidate.symbol(), candidate.legKey(),
                    executed, candidate.entryPrice(), orderId, quoteAsset, state.getMaximumReturnRate(),
                    candidate.openedAt().toInstant(ZoneOffset.UTC), triggerRoi == null ? null : triggerRoi.movePointLeft(2),
                    "交易所保护单触发", "交易所保护子订单成交已核实", null);
            } catch (RuntimeException ex) {
                log.error("保护子订单平仓通知入队失败，不阻断持仓结算 roundId={} orderId={}", candidate.roundId(), orderId, ex);
            }
        }
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : -1L;
    }

    private static boolean validState(QuantStrategyPositionState state, QuantStrategyHedgeRound round,
                                      String legKey, Long positionId) {
        return state != null && state.getId() != null && state.getVersion() != null
            && Objects.equals(round.getInstanceId(), state.getInstanceId())
            && Objects.equals(positionId, state.getPositionId())
            && Objects.equals(legKey, state.getLegKey())
            && Objects.equals(legKey, state.getDirection())
            && state.getPositionCycleKey() != null && !state.getPositionCycleKey().isBlank()
            && state.getInitialPositionQty() != null && state.getInitialPositionQty().signum() > 0
            && state.getOpenedAt() != null
            && state.getPositionQty() != null && state.getPositionQty().signum() >= 0
            && Set.of("OPEN", "CLOSED", "EXIT_PENDING").contains(state.getStatus())
            && !Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            && !Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            && (!Boolean.TRUE.equals(state.getRecoveryRequired())
                || Boolean.TRUE.equals(state.getProtectionRecoveryRequired()))
            && ("CLOSED".equals(state.getStatus())
                ? state.getPositionQty().signum() == 0 && state.getPendingAction() == null
                    && state.getPendingIdempotencyKey() == null && state.getPendingClientOrderId() == null
                    && state.getPendingOrderId() == null
                : "EXIT_PENDING".equals(state.getStatus())
                    ? state.getPendingAction() != null
                        && Set.of("CLOSE", "FIRST_TAKE_PROFIT").contains(state.getPendingAction())
                        && state.getPendingIdempotencyKey() != null && !state.getPendingIdempotencyKey().isBlank()
                        && state.getPendingClientOrderId() != null && !state.getPendingClientOrderId().isBlank()
                        && state.getPendingOrderId() == null
                    : state.getPositionQty().signum() > 0 && state.getPendingAction() == null
                        && state.getPendingIdempotencyKey() == null && state.getPendingClientOrderId() == null
                        && state.getPendingOrderId() == null);
    }

    private static boolean matchesCandidateState(QuantStrategyPositionState state, Candidate candidate) {
        return state != null && Objects.equals(candidate.instanceId(), state.getInstanceId())
            && Objects.equals(candidate.positionId(), state.getPositionId())
            && Objects.equals(candidate.cycleKey(), state.getPositionCycleKey())
            && Objects.equals(candidate.stateVersion(), state.getVersion())
            && Objects.equals(candidate.stateStatus(), state.getStatus())
            && Objects.equals(candidate.statePositionQty(), state.getPositionQty())
            && Objects.equals(candidate.pendingAction(), state.getPendingAction())
            && Objects.equals(candidate.pendingIdempotencyKey(), state.getPendingIdempotencyKey())
            && Objects.equals(candidate.pendingClientOrderId(), state.getPendingClientOrderId());
    }

    private static boolean matchesPendingClose(QuantExecutionRecord execution, Candidate candidate) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        return execution != null && Objects.equals(candidate.credentialId(), execution.getCredentialId())
            && Objects.equals(candidate.strategyId(), execution.getStrategyId())
            && Objects.equals(candidate.instanceId(), execution.getStrategyInstanceId())
            && Objects.equals(candidate.symbol(), execution.getSymbol())
            && Objects.equals(candidate.positionId(), execution.getPositionId())
            && Objects.equals(candidate.cycleKey(), execution.getPositionCycleKey())
            && Objects.equals(candidate.pendingIdempotencyKey(), execution.getIdempotencyKey())
            && Objects.equals(candidate.pendingClientOrderId(), execution.getClientOrderId())
            && "CLOSE".equalsIgnoreCase(execution.getOperationType())
            && execution.getTargetQuantity() != null && execution.getTargetQuantity().signum() > 0
            && execution.getExchangeOrderId() == null
            && (execution.getExchangeOrderStatus() == null || execution.getExchangeOrderStatus().isBlank())
            && (ExecutionRecordService.requiresProtectionRecheck(execution)
                ? execution.getClaimToken() == null && execution.getClaimUntil() == null
                : "RESERVED".equalsIgnoreCase(execution.getExecutionStatus())
                    && (execution.getClaimToken() == null
                        || execution.getClaimUntil() != null && !execution.getClaimUntil().isAfter(now)));
    }

    private static boolean samePositionCycleClose(QuantExecutionRecord execution, Candidate candidate) {
        return "CLOSE".equalsIgnoreCase(Objects.toString(execution.getOperationType(), ""))
            && Objects.equals(candidate.positionId(), execution.getPositionId())
            && Objects.equals(candidate.cycleKey(), execution.getPositionCycleKey());
    }

    private record Candidate(Long roundId, Long instanceId, Long credentialId, Long strategyId,
                             String symbol, String legKey, Long positionId, String cycleKey,
                             Integer stateVersion, String stateStatus, BigDecimal statePositionQty,
                             BigDecimal localPositionQty, String pendingAction, String pendingIdempotencyKey, String pendingClientOrderId,
                             BigDecimal remainingQuantity, ConfirmedProtectionFill fill, LocalDateTime openedAt, BigDecimal entryPrice,
                             boolean expediteNativeReduction) {
    }
}
