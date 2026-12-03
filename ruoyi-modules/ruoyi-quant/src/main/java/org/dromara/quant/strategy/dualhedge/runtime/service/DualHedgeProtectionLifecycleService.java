package org.dromara.quant.strategy.dualhedge.runtime.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.exchange.AccountPositionSnapshotQuery;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.protection.ProtectionOrderService;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.coordination.StrategyEntryGuardService;
import org.dromara.quant.strategy.dualhedge.runtime.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.util.LeveragedPriceReturn;
import org.dromara.quant.strategy.ProtectionSignal;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 双开腿成交恢复后的 Binance 保护委托安装器。
 *
 * <p>仅对订单、成交和交易所持仓三方事实均已核实的腿创建保护。
 * 保护单按本地 QuantPosition ID 和持仓周期键隔离，避免 LONG/SHORT 或历史周期串单。</p>
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class DualHedgeProtectionLifecycleService {
    private static final BigDecimal HARD_STOP_ROI = new BigDecimal("0.03");
    private static final BigDecimal FIRST_TAKE_PROFIT_ROI = new BigDecimal("0.05");
    private static final BigDecimal FIRST_TAKE_PROFIT_QUANTITY_RATE = new BigDecimal("0.50");
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final long PROTECTION_RECHECK_MILLIS = 30_000L;

    private final StrategyHedgeRoundService roundService;
    private final DualHedgeOrderFactRecoveryService recoveryService;
    private final StrategyPositionStateService positionStateService;
    private final QuantPositionMapper positionMapper;
    private final QuantStrategyInstanceMapper instanceMapper;
    private final QuantCredentialMapper credentialMapper;
    private final TradeExecutionApplicationService executionService;
    private final AccountPositionSnapshotQuery positionSnapshotQuery;
    private final ProtectionOrderService protectionOrderService;
    private final MarketStreamHub marketStreamHub;
    private final StrategyRuntimeLeaseService leaseService;
    private final StrategyEntryGuardService entryGuardService;

    private final ConcurrentHashMap<String, Long> protectionCheckAt = new ConcurrentHashMap<>();

    /**
     * 先恢复未完成的订单轮次，再为已核实的各条腿建立独立保护。
     */
    @Scheduled(fixedDelay = 5000L, initialDelay = 5000L)
    public void reconcile() {
        for (QuantStrategyHedgeRound round : roundService.findPendingRecoveryRounds()) {
            QuantStrategyInstance instance = instanceMapper.selectById(round.getInstanceId());
            QuantCredential credential = credentialMapper.selectById(round.getCredentialId());
            if (instance == null || !round.getInstanceId().equals(instance.getId())
                || !round.getStrategyId().equals(instance.getStrategyId())
                || !round.getCredentialId().equals(instance.getCredentialId())
                || credential == null || !"0".equals(credential.getStatus())
                || credential.getCredentialRuntimeVersion() == null || credential.getRunMode() == null
                || "PAPER".equalsIgnoreCase(credential.getRunMode())) {
                continue;
            }
            if (!leaseService.acquireOrRenew(round.getInstanceId(), round.getCredentialId(),
                round.getSymbol(), credential.getCredentialRuntimeVersion())) {
                log.debug("双开订单恢复等待账户交易租约 hedgeRoundKey={} instanceId={} credentialId={} symbol={}",
                    round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId(), round.getSymbol());
                continue;
            }
            try {
                leaseService.requireCurrentOwner(round.getInstanceId(), round.getCredentialId(),
                    round.getSymbol(), credential.getCredentialRuntimeVersion());
                recoveryService.inspect(round, executionService.toCredential(credential));
            } catch (RuntimeException ex) {
                String errorMessage = java.util.Objects.toString(ex.getMessage(), "");
                if (errorMessage.length() > 1000) {
                    errorMessage = errorMessage.substring(0, 1000);
                }
                log.error("双开轮次成交事实恢复暂未完成 hedgeRoundKey={} instanceId={} credentialId={} symbol={} longLegStatus={} shortLegStatus={} errorType={} errorMessage={}",
                    round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId(), round.getSymbol(),
                    round.getLongLegStatus(), round.getShortLegStatus(), ex.getClass().getSimpleName(), errorMessage, ex);
            }
        }

        reconcileClosedLegProtectionCleanup();

        for (QuantStrategyPositionState state : positionStateService.findUnclosedDualLegs()) {
            QuantStrategyHedgeRound verifiedRound = findVerifiedOpenRound(state);
            if (verifiedRound == null) {
                log.warn("双开腿保护安装跳过：轮次与持仓腿状态不一致 instanceId={} leg={} status={} positionCycleKey={} strategyCycleKey={}",
                    state.getInstanceId(), state.getLegKey(), state.getStatus(),
                    state.getPositionCycleKey(), state.getStrategyCycleKey());
                continue;
            }
            QuantPosition position = positionMapper.selectById(state.getPositionId());
            if (!matchesRecoveredPosition(state, position, verifiedRound)) {
                log.error("双开腿保护安装跳过：本地持仓与策略状态/交易所事实不匹配 instanceId={} leg={} positionId={} symbol={} stateQty={} localQty={} stateEntryPrice={} localEntryPrice={} cycle={}",
                    state.getInstanceId(), state.getLegKey(), state.getPositionId(),
                    position == null ? null : position.getSymbol(), state.getPositionQty(),
                    position == null ? null : position.getQuantity(), state.getEntryPrice(),
                    position == null ? null : position.getEntryPrice(), state.getPositionCycleKey());
                continue;
            }
            QuantStrategyInstance instance = instanceMapper.selectById(state.getInstanceId());
            QuantCredential credential = credentialMapper.selectById(position.getCredentialId());
            if (instance == null || !state.getInstanceId().equals(instance.getId())
                || !position.getCredentialId().equals(instance.getCredentialId())
                || credential == null || !"0".equals(credential.getStatus())
                || credential.getCredentialRuntimeVersion() == null || credential.getRunMode() == null
                || "PAPER".equalsIgnoreCase(credential.getRunMode())
                || !leaseService.acquireOrRenew(state.getInstanceId(), credential.getId(),
                    position.getSymbol(), credential.getCredentialRuntimeVersion())) {
                continue;
            }
            try {
                leaseService.requireCurrentOwner(state.getInstanceId(), credential.getId(),
                    position.getSymbol(), credential.getCredentialRuntimeVersion());
            } catch (RuntimeException ex) {
                log.debug("双开腿保护同步等待账户交易租约 instanceId={} leg={} positionId={} symbol={}",
                    state.getInstanceId(), state.getLegKey(), state.getPositionId(), position.getSymbol());
                continue;
            }
            String checkKey = state.getPositionCycleKey() + ":" + position.getQuantity().stripTrailingZeros().toPlainString()
                + ":" + Boolean.TRUE.equals(state.getFirstTakeProfitTriggered())
                + ":" + (state.getHighestStep() == null ? 0 : state.getHighestStep());
            long now = System.currentTimeMillis();
            Long checkedAt = protectionCheckAt.get(checkKey);
            if (Boolean.TRUE.equals(state.getExchangeProtectionReady())
                && checkedAt != null && now - checkedAt < PROTECTION_RECHECK_MILLIS) {
                continue;
            }
            try {
                ensureExchangeProtections(state, position);
                state.setExchangeProtectionReady(true);
                if (state.getPendingAction() == null) {
                    state.setRecoveryRequired(false);
                    state.setUnsafeRecovery(false);
                }
                positionStateService.save(state);
                protectionCheckAt.put(checkKey, now);
            } catch (RuntimeException ex) {
                protectionCheckAt.remove(checkKey);
                state.setExchangeProtectionReady(false);
                state.setRecoveryRequired(true);
                state.setUnsafeRecovery(true);
                positionStateService.save(state);
                String errorMessage = java.util.Objects.toString(ex.getMessage(), "");
                if (errorMessage.length() > 1000) {
                    errorMessage = errorMessage.substring(0, 1000);
                }
                log.error("双开腿交易所保护尚未全部确认，保留本地恢复阻断 instanceId={} leg={} positionId={} symbol={} quantity={} entryPrice={} leverage={} cycle={} errorType={} errorMessage={}",
                    state.getInstanceId(), state.getLegKey(), state.getPositionId(), position.getSymbol(),
                    position.getQuantity(), position.getEntryPrice(), state.getFrozenLeverage(), state.getPositionCycleKey(),
                    ex.getClass().getSimpleName(), errorMessage, ex);
            }
        }
    }

    private static boolean isExchangeLegFlat(List<ExchangeGateway.PositionSnapshot> snapshots,
                                             String symbol, String leg) {
        if (snapshots == null) {
            return false;
        }
        for (ExchangeGateway.PositionSnapshot snapshot : snapshots) {
            if (snapshot == null) {
                return false;
            }
            if (snapshot.symbol() == null) {
                return false;
            }
            if (!symbol.equalsIgnoreCase(snapshot.symbol())) {
                continue;
            }
            if (snapshot.side() == null || snapshot.quantity() == null) {
                return false;
            }
            String side = snapshot.side().toUpperCase(java.util.Locale.ROOT);
            if (!Set.of("LONG", "SHORT", "BOTH").contains(side)) {
                return false;
            }
            boolean matchesLeg = leg.equalsIgnoreCase(side)
                || "BOTH".equals(side) && (("LONG".equals(leg) && snapshot.quantity().signum() > 0)
                    || ("SHORT".equals(leg) && snapshot.quantity().signum() < 0));
            if (matchesLeg && snapshot.quantity().signum() != 0) {
                return false;
            }
        }
        return true;
    }

    private void reconcileClosedLegProtectionCleanup() {
        for (QuantStrategyPositionState state : positionStateService.findClosedProtectionCleanupPendingAllLegs()) {
            if (!"LONG".equals(state.getLegKey()) && !"SHORT".equals(state.getLegKey())
                || state.getId() == null || state.getVersion() == null
                || state.getInstanceId() == null || state.getPositionId() == null
                || !"CLOSED".equals(state.getStatus())
                || state.getPositionCycleKey() == null || state.getStrategyCycleKey() == null
                || state.getUpdatedAt() == null || state.getPositionQty() == null
                || state.getPositionQty().signum() != 0 || state.getPendingAction() != null
                || state.getPendingIdempotencyKey() != null || state.getPendingClientOrderId() != null
                || state.getPendingOrderId() != null || state.getPendingOrderTime() != null
                || state.getPendingTargetQuantity() != null
                || !Boolean.TRUE.equals(state.getRecoveryRequired())
                    && !Boolean.TRUE.equals(state.getUnsafeRecovery())) {
                continue;
            }
            QuantStrategyHedgeRound round = roundService.findByRoundKey(state.getStrategyCycleKey());
            if (round == null || !state.getStrategyCycleKey().equals(round.getHedgeRoundKey())
                || !state.getInstanceId().equals(round.getInstanceId())
                || round.getStrategyId() == null || round.getCredentialId() == null
                || round.getSymbol() == null || round.getSymbol().isBlank()
                || !(StrategyHedgeRoundService.STATUS_CLOSING.equals(round.getStatus())
                    || StrategyHedgeRoundService.STATUS_CLOSED.equals(round.getStatus()))
                || !DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), state.getLegKey())
                    .equals(state.getPositionCycleKey())
                || !StrategyHedgeRoundService.LEG_CLOSED.equals("LONG".equals(state.getLegKey())
                    ? round.getLongLegStatus() : round.getShortLegStatus())) {
                continue;
            }
            QuantPosition localPosition = positionMapper.selectById(state.getPositionId());
            if (localPosition == null || !round.getCredentialId().equals(localPosition.getCredentialId())
                || !round.getSymbol().equalsIgnoreCase(localPosition.getSymbol())
                || !state.getLegKey().equalsIgnoreCase(localPosition.getPositionSide())
                || localPosition.getQuantity() == null || localPosition.getQuantity().signum() != 0) {
                continue;
            }
            QuantStrategyInstance instance = instanceMapper.selectById(state.getInstanceId());
            QuantCredential credential = credentialMapper.selectById(round.getCredentialId());
            if (instance == null || !state.getInstanceId().equals(instance.getId())
                || !round.getStrategyId().equals(instance.getStrategyId())
                || !round.getCredentialId().equals(instance.getCredentialId())
                || credential == null || !"0".equals(credential.getStatus())
                || credential.getCredentialRuntimeVersion() == null || credential.getRunMode() == null
                || "PAPER".equalsIgnoreCase(credential.getRunMode())
                || !leaseService.acquireOrRenew(state.getInstanceId(), credential.getId(),
                    round.getSymbol(), credential.getCredentialRuntimeVersion())) {
                continue;
            }
            try {
                leaseService.requireCurrentOwner(state.getInstanceId(), credential.getId(),
                    round.getSymbol(), credential.getCredentialRuntimeVersion());
                List<ExchangeGateway.PositionSnapshot> snapshots = positionSnapshotQuery.query(
                    credential.getId(), executionService.toCredential(credential));
                if (!isExchangeLegFlat(snapshots, round.getSymbol(), state.getLegKey())) {
                    continue;
                }
                if (!protectionOrderService.cancelActiveProtectionOrders(credential.getId(),
                    state.getPositionId(), state.getPositionCycleKey(), true)
                    || !protectionOrderService.cancelOrphanProtectionOrders(credential.getId(),
                        round.getSymbol(), state.getLegKey(), true)) {
                    continue;
                }

                Instant closedCandle = state.getUpdatedAt().atZone(ZoneId.of("Asia/Shanghai")).toInstant();
                long candleSeconds = Math.floorDiv(closedCandle.getEpochSecond(), 900L) * 900L;
                entryGuardService.blockClosedCandle(state.getInstanceId(), credential.getId(),
                    round.getSymbol(), Instant.ofEpochSecond(candleSeconds));

                QuantStrategyPositionState latest = positionStateService.findByInstanceAndLeg(
                    state.getInstanceId(), state.getLegKey());
                if (latest == null || !java.util.Objects.equals(latest.getId(), state.getId())
                    || !java.util.Objects.equals(latest.getVersion(), state.getVersion())
                    || !java.util.Objects.equals(latest.getPositionId(), state.getPositionId())
                    || !java.util.Objects.equals(latest.getPositionCycleKey(), state.getPositionCycleKey())
                    || !"CLOSED".equals(latest.getStatus()) || latest.getPositionQty() == null
                    || latest.getPositionQty().signum() != 0 || latest.getPendingAction() != null
                    || latest.getPendingIdempotencyKey() != null || latest.getPendingClientOrderId() != null
                    || latest.getPendingOrderId() != null || latest.getPendingOrderTime() != null
                    || latest.getPendingTargetQuantity() != null
                    || !Boolean.TRUE.equals(latest.getRecoveryRequired())
                        && !Boolean.TRUE.equals(latest.getUnsafeRecovery())) {
                    continue;
                }
                latest.setRecoveryRequired(false);
                latest.setUnsafeRecovery(false);
                positionStateService.save(latest);
                log.info("双开已关闭腿保护清理及平仓K线封锁完成 instanceId={} leg={} positionId={} cycle={}",
                    latest.getInstanceId(), latest.getLegKey(), latest.getPositionId(), latest.getPositionCycleKey());
            } catch (RuntimeException ex) {
                log.warn("双开已关闭腿保护清理未完成，保留恢复阻断 instanceId={} leg={} positionId={} cycle={} errorType={}",
                    state.getInstanceId(), state.getLegKey(), state.getPositionId(), state.getPositionCycleKey(),
                    ex.getClass().getSimpleName(), ex);
            }
        }
    }

    void ensureExchangeProtections(QuantStrategyPositionState state, QuantPosition position) {
        QuantStrategyHedgeRound verifiedRound = findVerifiedOpenRound(state);
        if (verifiedRound == null || !matchesRecoveredPosition(state, position, verifiedRound)
            || state.getEntryPrice() == null || state.getEntryPrice().signum() <= 0
            || state.getInitialPositionQty() == null || state.getInitialPositionQty().signum() <= 0
            || state.getInitialMargin() == null || state.getInitialMargin().signum() <= 0
            || state.getFrozenLeverage() == null || state.getFrozenLeverage() <= 0) {
            throw new IllegalStateException("双开腿缺少创建保护所需的冻结成交和保证金事实");
        }

        QuantCredential credential = executionService.requireCredential(position.getCredentialId());
        if (!"PAPER".equalsIgnoreCase(credential.getRunMode())) {
            verifyExchangePositionQuantity(state, position, credential);
        }

        int leverage = state.getFrozenLeverage();
        BigDecimal hardStopPrice = LeveragedPriceReturn.priceForMarkReturn(
            state.getEntryPrice(), state.getDirection(), HARD_STOP_ROI.negate(), leverage);
        BigDecimal firstTakeProfitPrice = LeveragedPriceReturn.priceForMarkReturn(
            state.getEntryPrice(), state.getDirection(), FIRST_TAKE_PROFIT_ROI, leverage);
        BigDecimal breakEvenPrice = LeveragedPriceReturn.priceForMarkReturn(
            state.getEntryPrice(), state.getDirection(), ZERO, leverage);

        position.setProtectionCycleKey(state.getPositionCycleKey());
        position.setProtectionPolicyVersion(3);
        position.setProtectionStopLossPrice(hardStopPrice);

        boolean live = !"PAPER".equalsIgnoreCase(credential.getRunMode());
        RuntimeException hardStopFailure = null;
        try {
            var hardStop = protectionOrderService.ensureMarginHardStop(
                position.getCredentialId(), position, HARD_STOP_ROI, live);
            if (hardStop == null) {
                throw new IllegalStateException("双开腿 -3% 整仓硬止损尚未创建或确认");
            }
        } catch (RuntimeException ex) {
            // 硬止损与策略止盈是独立保护目标；硬止损未确认不能阻止止盈目标尝试，
            // 但异常仍会向上抛出，使本腿保持 exchangeProtectionReady=false。
            hardStopFailure = ex;
        }

        List<ProtectionSignal> desired = new java.util.ArrayList<>();
        if (!Boolean.TRUE.equals(state.getFirstTakeProfitTriggered())) {
            desired.add(new ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET",
                FIRST_TAKE_PROFIT_QUANTITY_RATE, ProtectionSignal.QuantityBase.INITIAL,
                firstTakeProfitPrice, "双开策略 +5% 首次止盈，平初始仓位 50%"));
        }
        BigDecimal maximumRoi = state.getMaximumReturnRate() == null ? ZERO : state.getMaximumReturnRate();
        int stepIndex = !Boolean.TRUE.equals(state.getFirstTakeProfitTriggered())
            || maximumRoi.compareTo(FIRST_TAKE_PROFIT_ROI) < 0 ? 0
            : Math.max(1, maximumRoi.divide(new BigDecimal("0.10"), 0, java.math.RoundingMode.FLOOR).intValue());
        BigDecimal lockRoi = stepIndex == 0 ? ZERO
            : stepIndex == 1 ? new BigDecimal("0.05")
            : new BigDecimal("0.10").multiply(BigDecimal.valueOf(stepIndex - 1L));
        boolean breakEvenArmed = Boolean.TRUE.equals(state.getTrailingArmed()) || stepIndex > 0;
        if (!breakEvenArmed) {
            MarketStreamHub.ProtectionPriceSnapshot price = marketStreamHub.protectionPriceAt(
                credential.getRunMode(), position.getSymbol(), Instant.now());
            BigDecimal markPrice = price == null ? null : price.markPrice();
            breakEvenArmed = markPrice != null && markPrice.signum() > 0
                && ("LONG".equalsIgnoreCase(state.getDirection())
                    ? markPrice.compareTo(state.getEntryPrice()) > 0
                    : markPrice.compareTo(state.getEntryPrice()) < 0);
        }
        if (breakEvenArmed) {
            BigDecimal stepPrice = stepIndex == 0 ? breakEvenPrice
                : LeveragedPriceReturn.priceForMarkReturn(state.getEntryPrice(), state.getDirection(), lockRoi, leverage);
            desired.add(new ProtectionSignal("STEP_TP", "STOP_MARKET", BigDecimal.ONE,
                ProtectionSignal.QuantityBase.CURRENT, stepPrice,
                "双开策略阶梯回撤保护，最高 ROI=" + maximumRoi + "，锁定 ROI=" + lockRoi, stepIndex));
            state.setTrailingArmed(true);
            state.setHighestStep(Math.max(state.getHighestStep() == null ? 0 : state.getHighestStep(), stepIndex));
            state.setTrailingStopRoi(lockRoi);
        }

        try {
            protectionOrderService.syncStrategyProtections(position.getCredentialId(), position,
                state.getInitialPositionQty(), desired, null,
                state.getFirstTakeProfitLocalExecutedQty() == null ? ZERO : state.getFirstTakeProfitLocalExecutedQty(),
                live);
        } catch (RuntimeException ex) {
            if (hardStopFailure == null) {
                throw ex;
            }
            hardStopFailure.addSuppressed(ex);
        }
        if (hardStopFailure != null) {
            throw hardStopFailure;
        }
    }

    /**
     * 保护重建前强制核对交易所当前方向仓位，禁止使用过期本地数量创建或替换保护单。
     */
    private void verifyExchangePositionQuantity(QuantStrategyPositionState state, QuantPosition position,
                                                QuantCredential credential) {
        List<ExchangeGateway.PositionSnapshot> snapshots = positionSnapshotQuery.query(
            credential.getId(), executionService.toCredential(credential));
        if (snapshots == null) {
            throw new IllegalStateException("双开保护重建缺少交易所最新持仓快照");
        }
        String expectedSide = state.getDirection().toUpperCase(java.util.Locale.ROOT);
        ExchangeGateway.PositionSnapshot matched = null;
        for (ExchangeGateway.PositionSnapshot snapshot : snapshots) {
            if (snapshot == null || snapshot.symbol() == null) {
                throw new IllegalStateException("双开保护重建交易所持仓快照包含空记录或缺少交易对");
            }
            if (!position.getSymbol().equalsIgnoreCase(snapshot.symbol())) {
                continue;
            }
            if (snapshot.side() == null || snapshot.quantity() == null) {
                throw new IllegalStateException("双开保护重建交易所持仓快照记录不完整");
            }
            String actualSide = snapshot.side().toUpperCase(java.util.Locale.ROOT);
            boolean sideMatches = expectedSide.equals(actualSide)
                || "BOTH".equals(actualSide)
                    && (expectedSide.equals("LONG") ? snapshot.quantity().signum() > 0 : snapshot.quantity().signum() < 0);
            if (!sideMatches || snapshot.quantity().signum() == 0) {
                continue;
            }
            if (matched != null) {
                throw new IllegalStateException("双开保护重建交易所持仓方向存在重复记录");
            }
            matched = snapshot;
        }
        if (matched == null) {
            throw new IllegalStateException("交易所当前方向已无持仓，禁止重建保护单");
        }
        BigDecimal exchangeQuantity = matched.quantity().abs();
        if (state.getPositionQty().compareTo(exchangeQuantity) != 0
            || position.getQuantity().compareTo(exchangeQuantity) != 0) {
            throw new IllegalStateException("双开保护重建数量与交易所最新剩余持仓不一致，等待持仓及成交事实恢复"
                + " stateQuantity=" + state.getPositionQty()
                + " localQuantity=" + position.getQuantity()
                + " exchangeQuantity=" + exchangeQuantity);
        }
    }

    private QuantStrategyHedgeRound findVerifiedOpenRound(QuantStrategyPositionState state) {
        if (state == null || state.getInstanceId() == null
            || !Set.of("LONG", "SHORT").contains(state.getLegKey())
            || !"OPEN".equalsIgnoreCase(state.getStatus())
            || state.getPositionId() == null || state.getPositionCycleKey() == null
            || state.getStrategyCycleKey() == null
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || !state.getLegKey().equalsIgnoreCase(state.getDirection())
            || !DualHedgePositionCycleKey.of(state.getStrategyCycleKey(), state.getLegKey())
                .equals(state.getPositionCycleKey())) {
            return null;
        }
        QuantStrategyHedgeRound round = roundService.findByRoundKey(state.getStrategyCycleKey());
        if (round == null || !state.getStrategyCycleKey().equals(round.getHedgeRoundKey())
            || !state.getInstanceId().equals(round.getInstanceId())
            || round.getCredentialId() == null || round.getSymbol() == null || round.getSymbol().isBlank()
            || !(StrategyHedgeRoundService.STATUS_OPEN.equals(round.getStatus())
                || StrategyHedgeRoundService.STATUS_DEGRADED.equals(round.getStatus())
                || StrategyHedgeRoundService.STATUS_CLOSING.equals(round.getStatus()))) {
            return null;
        }
        String roundLegStatus = "LONG".equals(state.getLegKey())
            ? round.getLongLegStatus() : round.getShortLegStatus();
        return StrategyHedgeRoundService.LEG_OPEN.equals(roundLegStatus)
            || StrategyHedgeRoundService.LEG_PARTIALLY_FILLED.equals(roundLegStatus) ? round : null;
    }

    private static boolean matchesRecoveredPosition(QuantStrategyPositionState state, QuantPosition position,
                                                       QuantStrategyHedgeRound round) {
        return position != null && round != null
            && state.getPositionId() != null && state.getPositionId().equals(position.getId())
            && round.getCredentialId().equals(position.getCredentialId())
            && round.getSymbol().equalsIgnoreCase(position.getSymbol())
            && state.getPositionCycleKey() != null
            && position.getId() != null
            && position.getCredentialId() != null
            && position.getCredentialId() > 0
            && state.getDirection() != null
            && state.getDirection().equalsIgnoreCase(position.getPositionSide())
            && state.getPositionQty() != null && position.getQuantity() != null
            && state.getPositionQty().compareTo(position.getQuantity()) == 0
            && state.getEntryPrice() != null && position.getEntryPrice() != null
            && state.getEntryPrice().compareTo(position.getEntryPrice()) == 0;
    }
}
