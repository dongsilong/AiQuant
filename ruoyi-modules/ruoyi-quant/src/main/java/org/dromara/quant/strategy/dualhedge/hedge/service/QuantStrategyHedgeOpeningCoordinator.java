package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.OpenPositionCommand;
import org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.AccountBalanceSnapshot;
import org.dromara.quant.risk.OpenCapacityService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * 双腿开仓派发前的共同事务边界。
 * 容量预留和轮次 DISPATCHING CAS 成功提交后，调用方才可以开始交易所派单。
 */
@Service
@RequiredArgsConstructor
public class QuantStrategyHedgeOpeningCoordinator {

    public record ReservedOpenDispatch(org.dromara.quant.execution.domain.QuantExecutionRecord reservation,
                                       String positionSide, String claimToken) {
    }


    private final OpenCapacityService openCapacityService;
    private final ExecutionRecordService executionRecordService;
    private final QuantStrategyHedgeRoundService roundService;
    private final DualHedgePositionStateService positionStateService;

    @Transactional(rollbackFor = Exception.class)
    public void reserveAndBeginDispatch(Long roundId, Integer expectedVersion,
                                        OpenPositionCommand longCommand, BigDecimal longNotional,
                                        OpenPositionCommand shortCommand, BigDecimal shortNotional,
                                        List<ExchangeGateway.PositionSnapshot> freshPositions,
                                        AccountBalanceSnapshot balance,
                                        RuntimeTradingPreparationSnapshot preparation) {
        if (roundId == null || expectedVersion == null || expectedVersion < 0
            || longCommand == null || shortCommand == null) {
            throw new IllegalArgumentException("双腿开仓共同事务参数无效");
        }

        QuantStrategyHedgeRound round = roundService.findByIdForUpdate(roundId);
        if (round == null || !Objects.equals(round.getVersion(), expectedVersion)
            || !"SIGNAL_READY".equals(round.getStatus())
            || !"NOT_STARTED".equals(round.getLongLegStatus())
            || !"NOT_STARTED".equals(round.getShortLegStatus())
            || !Objects.equals(round.getCredentialId(), longCommand.credentialId())
            || !Objects.equals(round.getCredentialId(), shortCommand.credentialId())
            || !Objects.equals(round.getStrategyId(), longCommand.strategyId())
            || !Objects.equals(round.getStrategyId(), shortCommand.strategyId())
            || !Objects.equals(round.getInstanceId(), longCommand.strategyInstanceId())
            || !Objects.equals(round.getInstanceId(), shortCommand.strategyInstanceId())
            || round.getSymbol() == null
            || !round.getSymbol().equalsIgnoreCase(longCommand.symbol())
            || !round.getSymbol().equalsIgnoreCase(shortCommand.symbol())
            || !Objects.equals(round.getLongIdempotencyKey(), longCommand.idempotencyKey())
            || !Objects.equals(round.getShortIdempotencyKey(), shortCommand.idempotencyKey())
            || !Objects.equals(round.getLongClientOrderId(), longCommand.idempotencyKey())
            || !Objects.equals(round.getShortClientOrderId(), shortCommand.idempotencyKey())
            || !"LONG".equals(longCommand.positionSide())
            || !"SHORT".equals(shortCommand.positionSide())
            || longCommand.quantity() == null || longCommand.quantity().signum() <= 0
            || shortCommand.quantity() == null || shortCommand.quantity().signum() <= 0
            || longCommand.price() == null || longCommand.price().signum() <= 0
            || shortCommand.price() == null || shortCommand.price().signum() <= 0
            || round.getReferencePrice() == null || round.getReferencePrice().signum() <= 0
            || longCommand.price().compareTo(round.getReferencePrice()) != 0
            || shortCommand.price().compareTo(round.getReferencePrice()) != 0
            || round.getLeverage() == null || !round.getLeverage().equals(longCommand.leverage())
            || !round.getLeverage().equals(shortCommand.leverage())
            || round.getTargetMarginPerLeg() == null || round.getTargetMarginPerLeg().signum() <= 0
            || round.getStrategyParamsSnapshot() == null || round.getStrategyParamsSnapshot().isBlank()
            || preparation == null || preparation.positionMode() == null || !preparation.positionMode().hedgeMode()
            || preparation.rule() == null || !round.getSymbol().equalsIgnoreCase(preparation.rule().symbol())
            || !"TRADING".equalsIgnoreCase(preparation.rule().status())
            || longCommand.executionRuleSnapshot() == null
            || !longCommand.executionRuleSnapshot().matches(preparation.rule())
            || shortCommand.executionRuleSnapshot() == null
            || !shortCommand.executionRuleSnapshot().matches(preparation.rule())) {
            throw new QuantStrategyHedgeRoundService.RoundConflictException(roundId);
        }

        var longReservation = executionRecordService.tryCreateReservedOpen(
            round.getCredentialId(), round.getStrategyId(), round.getInstanceId(), round.getSymbol(),
            longCommand.quantity(), round.getLongIdempotencyKey(), round.getLongClientOrderId());
        var shortReservation = executionRecordService.tryCreateReservedOpen(
            round.getCredentialId(), round.getStrategyId(), round.getInstanceId(), round.getSymbol(),
            shortCommand.quantity(), round.getShortIdempotencyKey(), round.getShortClientOrderId());
        if (longReservation == null || shortReservation == null) {
            throw new QuantStrategyHedgeRoundService.RoundConflictException(roundId);
        }

        // Reclaim verified closed slots before overwriting the previous leg state.
        // Capacity, both new leg states and the round CAS still share the same transaction.
        openCapacityService.reserveBoth(longCommand, longNotional, shortCommand, shortNotional,
            freshPositions, balance, preparation);

        positionStateService.prepareHedgeLegOpen(round.getInstanceId(), "LONG",
            longCommand.idempotencyKey(), round.getLongClientOrderId(), longCommand.quantity(),
            round.getReferencePrice(), round.getLeverage(), round.getTargetMarginPerLeg(),
            round.getStrategyParamsSnapshot());
        positionStateService.prepareHedgeLegOpen(round.getInstanceId(), "SHORT",
            shortCommand.idempotencyKey(), round.getShortClientOrderId(), shortCommand.quantity(),
            round.getReferencePrice(), round.getLeverage(), round.getTargetMarginPerLeg(),
            round.getStrategyParamsSnapshot());

        roundService.beginOpeningDispatch(roundId, expectedVersion);
    }

    /**
     * 只有执行账本已确认 FAILED 且仍无交易所订单身份时，才清理对应的双腿 OPEN_PENDING。
     * 锁定最新执行记录后再修改持仓状态，避免使用过期的 FAILED 快照。
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean clearFailedUnsentOpenPending(Long instanceId, String legKey, QuantExecutionRecord expected) {
        if (!isFailedUnsentOpen(expected, instanceId, legKey)) {
            return false;
        }
        QuantExecutionRecord current = executionRecordService.findForUpdate(
            expected.getCredentialId(), expected.getIdempotencyKey());
        if (!isFailedUnsentOpen(current, instanceId, legKey)
            || !Objects.equals(current.getId(), expected.getId())
            || !Objects.equals(current.getStrategyId(), expected.getStrategyId())
            || !Objects.equals(current.getSymbol(), expected.getSymbol())
            || current.getTargetQuantity().compareTo(expected.getTargetQuantity()) != 0
            || !Objects.equals(current.getClientOrderId(), expected.getClientOrderId())) {
            return false;
        }
        positionStateService.failUnexecutedHedgeLegOpen(
            instanceId, legKey, current.getIdempotencyKey(), current.getClientOrderId());
        return true;
    }

    private static boolean isFailedUnsentOpen(QuantExecutionRecord record, Long instanceId, String legKey) {
        return instanceId != null && record != null && record.getId() != null
            && record.getCredentialId() != null && record.getStrategyId() != null
            && Objects.equals(instanceId, record.getStrategyInstanceId())
            && record.getSymbol() != null && !record.getSymbol().isBlank()
            && "OPEN".equalsIgnoreCase(record.getOperationType())
            && "FAILED".equalsIgnoreCase(record.getExecutionStatus())
            && record.getExchangeOrderId() == null
            && (record.getExchangeOrderStatus() == null || record.getExchangeOrderStatus().isBlank())
            && record.getTargetQuantity() != null && record.getTargetQuantity().signum() > 0
            && record.getIdempotencyKey() != null && !record.getIdempotencyKey().isBlank()
            && Objects.equals(record.getIdempotencyKey(), record.getClientOrderId())
            && ("LONG".equals(legKey) || "SHORT".equals(legKey));
    }

    private static final java.util.Set<String> FAILED_CANDIDATES = java.util.Set.of("DISPATCHING", "UNKNOWN", "FAILED");
    private static final java.util.Set<String> UNCLAIMED_OPEN_REASONS = java.util.Set.of(
        "原始 COMPUTE epoch 已失效，确认该预留未向交易所发送",
        QuantStrategyHedgeRoundService.UNSENT_EXPIRY,
        "对侧开仓腿已失败，降级轮次终止尚未发送的 RESERVED 开仓命令");

    /** Round → exact execution → position. No dispatch/REST; previous attempts can be safely replayed at admission. */
    @Transactional(rollbackFor = Exception.class)
    public boolean reconcileTerminalOpenFacts(Long roundId) {
        if (roundId == null) return false;
        QuantStrategyHedgeRound r = roundService.findByIdForUpdate(roundId);
        if (r == null || r.getVersion() == null || !java.util.Set.of("OPENING","DEGRADED","CLOSING").contains(r.getStatus())) return false;
        if ("CLOSED".equals(r.getLongLegStatus()) && "CLOSED".equals(r.getShortLegStatus())) {
            // A historical round may still have a nonterminal label after both legs settled.
            // Labels alone cannot release the active scope: prove both original cycles first.
            return settled(r, true) && settled(r, false) && roundService.finishVerifiedTerminal(r, "CLOSED");
        }
        boolean longZero = projectZeroFill(r, true);
        if (longZero) r = roundService.findByIdForUpdate(roundId);
        boolean shortZero = projectZeroFill(r, false);
        if (shortZero) r = roundService.findByIdForUpdate(roundId);
        if (longZero && shortZero) return roundService.finishVerifiedTerminal(r, "ABORTED");
        if (longZero && "CLOSED".equals(r.getShortLegStatus())
            && settled(r,false)
            || shortZero && "CLOSED".equals(r.getLongLegStatus())
            && settled(r,true)) {
            return roundService.finishVerifiedTerminal(r, "CLOSED");
        }
        return false;
    }

    private boolean settled(QuantStrategyHedgeRound r, boolean isLong) {
        String leg = isLong ? "LONG" : "SHORT";
        var s = positionStateService.lockOpenOutcomeLeg(r.getInstanceId(), leg);
        Long id = isLong ? r.getLongPositionId() : r.getShortPositionId();
        return id != null && s != null && id.equals(s.getPositionId()) && "CLOSED".equals(s.getStatus())
            && r.getInstanceId().equals(s.getInstanceId()) && leg.equals(s.getLegKey()) && leg.equals(s.getDirection())
            && roundService.hasSettledCycle(r,leg,isLong ? r.getLongOrderId() : r.getShortOrderId(),id,
                isLong ? r.getLongClientOrderId() : r.getShortClientOrderId());
    }

    private boolean projectZeroFill(QuantStrategyHedgeRound r, boolean isLong) {
        return projectZeroFill(r, isLong, false);
    }

    // Caller holds the round row lock. External-close recovery may reuse the exact zero-fill
    // evidence, but must never change a pending leg or project a failed outcome as a side effect.
    boolean verifyFailedClosedLegForExternalClose(QuantStrategyHedgeRound r, String leg) {
        return r != null && ("LONG".equals(leg) || "SHORT".equals(leg))
            && projectZeroFill(r, "LONG".equals(leg), true);
    }

    private boolean projectZeroFill(QuantStrategyHedgeRound r, boolean isLong, boolean closedFailedOnly) {
        String leg = isLong ? "LONG" : "SHORT";
        String legState = isLong ? r.getLongLegStatus() : r.getShortLegStatus();
        String key = isLong ? r.getLongIdempotencyKey() : r.getShortIdempotencyKey();
        if (legState == null || !FAILED_CANDIDATES.contains(legState)
            || closedFailedOnly && !"FAILED".equals(legState) || key == null || key.isBlank()
            || !key.equals(isLong ? r.getLongClientOrderId() : r.getShortClientOrderId())
            || key.equals(isLong ? r.getShortIdempotencyKey() : r.getLongIdempotencyKey())
            || (isLong ? r.getLongOrderId() : r.getShortOrderId()) != null
            || (isLong ? r.getLongPositionId() : r.getShortPositionId()) != null) return false;
        var e = executionRecordService.findForUpdate(r.getCredentialId(),key);
        if (!isFailedUnsentOpen(e,r.getInstanceId(),leg) || !key.equals(e.getIdempotencyKey())
            || !Objects.equals(r.getCredentialId(),e.getCredentialId()) || !Objects.equals(r.getStrategyId(),e.getStrategyId())
            || !Objects.equals(r.getSymbol(),e.getSymbol()) || e.getPositionId()!=null) return false;
        var state = positionStateService.lockOpenOutcomeLeg(r.getInstanceId(),leg);
        if (state == null || !Objects.equals(r.getInstanceId(),state.getInstanceId()) || !leg.equals(state.getLegKey())
            || !leg.equals(state.getDirection()) || state.getPositionCycleKey()==null || state.getPositionCycleKey().isBlank()
            || state.getPositionId()!=null || state.getInitialPositionQty()==null || state.getInitialPositionQty().signum()!=0
            || state.getOpenedAt()!=null || state.getPendingOrderId()!=null) return false;
        boolean pending = "OPEN_PENDING".equals(state.getStatus());
        if (closedFailedOnly && (pending || Boolean.TRUE.equals(state.getRecoveryRequired())
            || Boolean.TRUE.equals(state.getUnsafeRecovery()) || Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            || Boolean.TRUE.equals(state.getOtherUnsafeRecovery()) || Boolean.TRUE.equals(state.getProtectionRecoveryRequired())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery()))) return false;
        if (pending ? (!"OPEN".equals(state.getPendingAction()) || !key.equals(state.getPendingClientOrderId())
                || !key.equals(state.getPendingIdempotencyKey()) || state.getPositionQty()==null
                || state.getPositionQty().compareTo(e.getTargetQuantity())!=0)
            : (!"CLOSED".equals(state.getStatus()) || state.getPositionQty()==null || state.getPositionQty().signum()!=0
                || state.getPendingAction()!=null || state.getPendingIdempotencyKey()!=null || state.getPendingClientOrderId()!=null)) return false;
        String error = e.getErrorMessage();
        // The second, completed absence verification (not VERIFIED_ABSENCE_PENDING) is persisted by ExecutionRecoveryService.
        boolean absent = ExecutionRecordService.VERIFIED_OPEN_ABSENCE_REASON.equals(error);
        boolean neverDispatched = error!=null && UNCLAIMED_OPEN_REASONS.contains(error);
        if (!roundService.hasZeroFillProof(r,leg,key,state.getPositionCycleKey(),absent,neverDispatched)) return false;
        if (pending) positionStateService.failUnexecutedHedgeLegOpen(r.getInstanceId(),leg,key,key);
        if (!"FAILED".equals(legState)) roundService.projectFailedOpenLeg(r,leg);
        return true;
    }

    /**
     * COMPUTE epoch 已更替时，只有仍为 RESERVED 且可以精确证明尚未派发的开仓腿才允许终止。
     * 锁顺序固定为 round -> execution record -> position state；PENDING/UNKNOWN 永不触碰。
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean abandonUnsentOpenForStaleComputeEpoch(Long roundId, String legKey,
                                                         Long frozenComputeEpoch, long currentComputeEpoch) {
        if (roundId == null || !("LONG".equals(legKey) || "SHORT".equals(legKey))
            || currentComputeEpoch <= 0
            || frozenComputeEpoch != null && frozenComputeEpoch == currentComputeEpoch) {
            throw new IllegalArgumentException("旧 COMPUTE epoch 开仓腿终止参数无效");
        }
        QuantStrategyHedgeRound round = roundService.findByIdForUpdate(roundId);
        return failUnsentOpen(round, legKey, "原始 COMPUTE epoch 已失效，确认该预留未向交易所发送");
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean abandonUnsentOpenForExpiredSignal(Long roundId, String legKey, java.time.Instant cutoff) {
        if (roundId == null || cutoff == null || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("过期开仓腿终止参数无效");
        }
        QuantStrategyHedgeRound round = roundService.findByIdForUpdate(roundId);
        if (round == null || round.getSignalEventTime() == null
            || round.getSignalEventTime().toInstant(ZoneOffset.UTC).isAfter(cutoff)) {
            return false;
        }
        return failUnsentOpen(round, legKey, QuantStrategyHedgeRoundService.UNSENT_EXPIRY);
    }

    private boolean failUnsentOpen(QuantStrategyHedgeRound round, String legKey, String reason) {
        if (round == null || !("OPENING".equals(round.getStatus()) || "DEGRADED".equals(round.getStatus()))) {
            return false;
        }
        String legStatus = "LONG".equals(legKey) ? round.getLongLegStatus() : round.getShortLegStatus();
        if (!"DISPATCHING".equals(legStatus)) {
            return false;
        }
        String idempotencyKey = "LONG".equals(legKey)
            ? round.getLongIdempotencyKey() : round.getShortIdempotencyKey();
        String clientOrderId = "LONG".equals(legKey)
            ? round.getLongClientOrderId() : round.getShortClientOrderId();
        var reservation = executionRecordService.findForUpdate(round.getCredentialId(), idempotencyKey);
        if (reservation == null || !Objects.equals(reservation.getStrategyId(), round.getStrategyId())
            || !Objects.equals(reservation.getStrategyInstanceId(), round.getInstanceId())
            || !Objects.equals(reservation.getSymbol(), round.getSymbol())
            || !Objects.equals(reservation.getIdempotencyKey(), idempotencyKey)
            || !Objects.equals(reservation.getClientOrderId(), clientOrderId)
            || !"OPEN".equalsIgnoreCase(reservation.getOperationType())
            || !"RESERVED".equalsIgnoreCase(reservation.getExecutionStatus())
            || reservation.getExchangeOrderId() != null
            || reservation.getExchangeOrderStatus() != null && !reservation.getExchangeOrderStatus().isBlank()) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        String claimToken = UUID.randomUUID().toString();
        if (!executionRecordService.claimReservedOpen(reservation, claimToken, now, now.plusSeconds(30))
            || !executionRecordService.failReservedOpen(reservation, claimToken, reason)) {
            return false;
        }
        openCapacityService.releaseFailed(round.getCredentialId(), idempotencyKey);
        positionStateService.failUnexecutedHedgeLegOpen(round.getInstanceId(), legKey,
            idempotencyKey, clientOrderId);
        roundService.updateLegStatus(round.getId(), legKey, "FAILED", round.getVersion());
        return true;
    }

    /**
     * 降级轮次中，对侧已失败时终止仍未发送的 RESERVED 腿。
     * 必须同时锁定轮次和执行账本；只接受无领取租约、无交易所订单身份的预留。
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean abandonUnsentOpenForDegradedRound(Long roundId, String legKey) {
        if (roundId == null || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("降级轮次未发送开仓腿终止参数无效");
        }
        QuantStrategyHedgeRound round = roundService.findByIdForUpdate(roundId);
        if (round == null || !"DEGRADED".equals(round.getStatus())
            || round.getLongOrderId() != null || round.getShortOrderId() != null
            || round.getLongPositionId() != null || round.getShortPositionId() != null) {
            return false;
        }
        String legStatus = "LONG".equals(legKey) ? round.getLongLegStatus() : round.getShortLegStatus();
        String oppositeLegStatus = "LONG".equals(legKey) ? round.getShortLegStatus() : round.getLongLegStatus();
        if (!"DISPATCHING".equals(legStatus) || !"FAILED".equals(oppositeLegStatus)) {
            return false;
        }
        String idempotencyKey = "LONG".equals(legKey)
            ? round.getLongIdempotencyKey() : round.getShortIdempotencyKey();
        String clientOrderId = "LONG".equals(legKey)
            ? round.getLongClientOrderId() : round.getShortClientOrderId();
        QuantExecutionRecord reservation = executionRecordService.findForUpdate(
            round.getCredentialId(), idempotencyKey);
        if (reservation == null || !Objects.equals(reservation.getStrategyId(), round.getStrategyId())
            || !Objects.equals(reservation.getStrategyInstanceId(), round.getInstanceId())
            || !Objects.equals(reservation.getSymbol(), round.getSymbol())
            || !Objects.equals(reservation.getIdempotencyKey(), idempotencyKey)
            || !Objects.equals(reservation.getClientOrderId(), clientOrderId)
            || !"OPEN".equalsIgnoreCase(reservation.getOperationType())
            || !"RESERVED".equalsIgnoreCase(reservation.getExecutionStatus())
            || reservation.getExchangeOrderId() != null
            || reservation.getExchangeOrderStatus() != null && !reservation.getExchangeOrderStatus().isBlank()
            || reservation.getClaimToken() != null
            || reservation.getClaimUntil() != null
            || reservation.getTargetQuantity() == null || reservation.getTargetQuantity().signum() <= 0) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        String claimToken = UUID.randomUUID().toString();
        if (!executionRecordService.claimReservedOpen(reservation, claimToken, now, now.plusSeconds(30))
            || !executionRecordService.failReservedOpen(reservation, claimToken,
                "对侧开仓腿已失败，降级轮次终止尚未发送的 RESERVED 开仓命令")) {
            return false;
        }
        openCapacityService.releaseFailed(round.getCredentialId(), idempotencyKey);
        positionStateService.failUnexecutedHedgeLegOpen(round.getInstanceId(), legKey,
            idempotencyKey, clientOrderId);
        roundService.updateLegStatus(roundId, legKey, "FAILED", round.getVersion());
        reconcileTerminalOpenFacts(roundId); // the sibling also needs durable zero-fill evidence
        return true;
    }

    /** 两条腿均确定未发送且没有订单/持仓身份时，结束该失败轮次。 */
    @Transactional(rollbackFor = Exception.class)
    public boolean abortFailedOpening(Long roundId) {
        if (roundId == null) {
            return false;
        }
        return reconcileTerminalOpenFacts(roundId);
    }

    /**
     * 在同一事务内锁定轮次和执行账本，核验腿方向后领取 OPEN RESERVED。
     * 方法返回时事务已经提交；调用方只能在提交后继续准备统一执行请求。
     */
    @Transactional(rollbackFor = Exception.class)
    public ReservedOpenDispatch claimReservedOpenForDispatch(Long credentialId, Long strategyId,
                                                              Long instanceId, String symbol,
                                                              String idempotencyKey, String clientOrderId) {
        QuantStrategyHedgeRound round = roundService.requireByExecutionIdentityForUpdate(
            credentialId, strategyId, instanceId, symbol, idempotencyKey, clientOrderId);
        boolean longLeg = Objects.equals(round.getLongIdempotencyKey(), idempotencyKey)
            && Objects.equals(round.getLongClientOrderId(), clientOrderId);
        boolean shortLeg = Objects.equals(round.getShortIdempotencyKey(), idempotencyKey)
            && Objects.equals(round.getShortClientOrderId(), clientOrderId);
        if (longLeg == shortLeg || !"OPENING".equals(round.getStatus())
            || !(longLeg ? "DISPATCHING".equals(round.getLongLegStatus())
                : "DISPATCHING".equals(round.getShortLegStatus()))) {
            throw new QuantStrategyHedgeRoundService.RoundConflictException(round.getId());
        }
        var reservation = executionRecordService.findForUpdate(credentialId, idempotencyKey);
        if (reservation == null || !Objects.equals(reservation.getStrategyId(), strategyId)
            || !Objects.equals(reservation.getStrategyInstanceId(), instanceId)
            || !Objects.equals(reservation.getSymbol(), symbol)
            || !Objects.equals(reservation.getIdempotencyKey(), idempotencyKey)
            || !Objects.equals(reservation.getClientOrderId(), clientOrderId)
            || !"OPEN".equalsIgnoreCase(reservation.getOperationType())
            || !"RESERVED".equalsIgnoreCase(reservation.getExecutionStatus())
            || reservation.getTargetQuantity() == null || reservation.getTargetQuantity().signum() <= 0) {
            throw new IllegalStateException("双向 OPEN 预留记录与轮次腿身份不匹配，拒绝领取");
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        String claimToken = UUID.randomUUID().toString();
        if (!executionRecordService.claimReservedOpen(reservation, claimToken, now, now.plusSeconds(30))) {
            throw new IllegalStateException("双向 OPEN 预留已被其他节点领取或状态已变化");
        }
        return new ReservedOpenDispatch(reservation, longLeg ? "LONG" : "SHORT", claimToken);
    }

}
