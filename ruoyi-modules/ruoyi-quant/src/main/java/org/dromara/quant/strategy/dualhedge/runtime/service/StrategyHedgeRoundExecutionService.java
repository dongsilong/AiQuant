package org.dromara.quant.strategy.dualhedge.runtime.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.ExecutionResult;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.execution.RuntimeOpenReservationRequest;
import org.dromara.quant.execution.TradingPreparationService;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.runtime.service.StrategyOpenLifecycleService;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.coordination.StrategyEntryGuardService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey;
import org.dromara.quant.strategy.dualhedge.runtime.domain.QuantStrategyHedgeRound;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;

/**
 * 双开轮次的顺序派发协调器。
 *
 * <p>这里只负责两笔入场订单的持久化派发事实，不接管持仓成交、退出和保护单。
 * 任一派发结果不确定时立即停止后续派发，交由恢复流程核实。
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyHedgeRoundExecutionService {
    private static final String MARGIN_MODE = "ISOLATED";
    private static final int QUANTITY_SCALE = 16;

    private final StrategyHedgeRoundService roundService;
    private final StrategyPositionStateService positionStateService;
    private final TradeExecutionApplicationService executionService;
    private final TradingPreparationService preparationService;
    private final StrategyRuntimeLeaseService leaseService;
    private final StrategyEntryGuardService entryGuardService;
    private final QuantStrategyMapper strategyMapper;
    private final StrategyOpenLifecycleService openLifecycleService;

    public DispatchResult dispatchOpening(QuantStrategyHedgeRound round, BigDecimal referencePrice,
                                          Instant eventTime, Long credentialRuntimeVersion) {
        requireDispatchable(round, referencePrice, eventTime);
        QuantCredential credential;
        try {
            credential = executionService.requireCredential(round.getCredentialId());
        } catch (RuntimeException ex) {
            abortBeforeDispatch(round);
            return new DispatchResult("ABORTED", "交易凭证不可用，未发送双开订单");
        }
        boolean hedgeModeConfirmed = false;
        if (!"PAPER".equalsIgnoreCase(credential.getRunMode())) {
            TradingPreparationService.Prepared prepared;
            try {
                prepared = preparationService.requireReady(round.getCredentialId(), round.getSymbol(),
                    round.getLeverage(), MARGIN_MODE);
            } catch (RuntimeException ex) {
                abortBeforeDispatch(round);
                return new DispatchResult("ABORTED", "交易准备未就绪，未发送双开订单");
            }
            if (prepared == null || prepared.positionMode() == null || !prepared.positionMode().hedgeMode()) {
                abortBeforeDispatch(round);
                return new DispatchResult("ABORTED", "账户未处于 HEDGE 双向持仓模式");
            }
            hedgeModeConfirmed = true;
        }

        QuantStrategy strategy = null;
        try {
            strategy = strategyMapper.selectById(round.getStrategyId());
        } catch (RuntimeException ex) {
            log.warn("双开策略已进入派发流程，但策略通知名称读取失败 strategyId={}", round.getStrategyId(), ex);
        }
        BigDecimal quantity = round.getTargetNotionalPerLeg().divide(referencePrice, QUANTITY_SCALE, RoundingMode.DOWN);
        if (quantity.signum() <= 0) {
            abortBeforeDispatch(round);
            return new DispatchResult("ABORTED", "按参考价格计算的开仓数量无效");
        }

        if (round.getEntryKlineOpenTime() == null || !entryGuardService.isEntryClaimOwnedBy(
            round.getInstanceId(), round.getCredentialId(), round.getSymbol(),
            round.getEntryKlineOpenTime().atZone(java.time.ZoneId.of("Asia/Shanghai")).toInstant())) {
            abortBeforeDispatch(round);
            return new DispatchResult("ABORTED", "本轮开仓 K 线保护已被关闭封锁或不再归当前实例持有，未发送订单");
        }

        if (round.getLongIdempotencyKey() == null || round.getLongIdempotencyKey().isBlank()) {
            round.setLongIdempotencyKey(round.getHedgeRoundKey() + ":LONG:OPEN");
        }
        if (round.getShortIdempotencyKey() == null || round.getShortIdempotencyKey().isBlank()) {
            round.setShortIdempotencyKey(round.getHedgeRoundKey() + ":SHORT:OPEN");
        }

        QuantStrategyPositionState longState = positionStateService.findByInstanceAndLeg(round.getInstanceId(), "LONG");
        QuantStrategyPositionState shortState = positionStateService.findByInstanceAndLeg(round.getInstanceId(), "SHORT");
        if (hasUnresolvedPositionState(longState) || hasUnresolvedPositionState(shortState)) {
            deferOpeningForRecovery(round);
            return new DispatchResult(StrategyHedgeRoundService.STATUS_SIGNAL_READY,
                "旧持仓周期尚未完成恢复，保留信号并等待重试");
        }
        try {
            leaseService.requireCurrentOwner(round.getInstanceId(), round.getCredentialId(),
                round.getSymbol(), credentialRuntimeVersion);
        } catch (RuntimeException ex) {
            abortBeforeDispatch(round);
            return new DispatchResult(StrategyHedgeRoundService.STATUS_ABORTED,
                "策略运行租约失效，未预留双开容量或发送订单");
        }

        try {
            executionService.reserveRuntimeOpenCapacityBatch(List.of(
                new RuntimeOpenReservationRequest(round.getCredentialId(), round.getStrategyId(), round.getInstanceId(),
                    round.getSymbol(), "BUY", "LONG", quantity, referencePrice, round.getLeverage(), MARGIN_MODE,
                    round.getLongIdempotencyKey(), eventTime, credentialRuntimeVersion,
                    DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), "LONG")),
                new RuntimeOpenReservationRequest(round.getCredentialId(), round.getStrategyId(), round.getInstanceId(),
                    round.getSymbol(), "SELL", "SHORT", quantity, referencePrice, round.getLeverage(), MARGIN_MODE,
                    round.getShortIdempotencyKey(), eventTime, credentialRuntimeVersion,
                    DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), "SHORT"))
            ), hedgeModeConfirmed, true);
        } catch (RuntimeException ex) {
            releaseUnsubmittedReservations(round);
            abortBeforeDispatch(round);
            log.warn("双开两腿容量预留失败，未发送任何订单 hedgeRoundKey={} credentialId={} symbol={} errorType={} message={}",
                round.getHedgeRoundKey(), round.getCredentialId(), round.getSymbol(),
                ex.getClass().getSimpleName(), ex.getMessage(), ex);
            return new DispatchResult(StrategyHedgeRoundService.STATUS_ABORTED,
                "双开容量预留未通过，未发送订单");
        }

        try {
            leaseService.requireCurrentComputeOwner(round.getInstanceId(), round.getStrategyId(),
                round.getCredentialId(), round.getSymbol(), credentialRuntimeVersion);
        } catch (RuntimeException ex) {
            releaseUnsubmittedReservations(round);
            abortBeforeDispatch(round);
            return new DispatchResult(StrategyHedgeRoundService.STATUS_ABORTED,
                "双开交易准备期间策略计算租约已失效，未发送任何订单");
        }

        DispatchResult longResult = dispatchLeg(round, credential, strategy, "LONG", "BUY", quantity, referencePrice, eventTime, credentialRuntimeVersion);
        if (!"ACCEPTED".equals(longResult.status())) {
            releaseUnsubmittedReservations(round);
            return longResult;
        }

        DispatchResult shortResult = dispatchLeg(round, credential, strategy, "SHORT", "SELL", quantity, referencePrice, eventTime, credentialRuntimeVersion);
        if (!"ACCEPTED".equals(shortResult.status())) {
            releaseUnsubmittedReservations(round);
            return shortResult;
        }

        return new DispatchResult("BOTH_ACCEPTED_PENDING_FILL", "LONG/SHORT 开仓订单均已被执行层接受，等待成交事实核实");
    }

    private void releaseUnsubmittedReservations(QuantStrategyHedgeRound round) {
        List<String> idempotencyKeys = new java.util.ArrayList<>(2);
        if (isDefinitelyUnsubmitted(round.getLongLegStatus())) {
            idempotencyKeys.add(round.getLongIdempotencyKey());
        }
        if (isDefinitelyUnsubmitted(round.getShortLegStatus())) {
            idempotencyKeys.add(round.getShortIdempotencyKey());
        }
        if (idempotencyKeys.isEmpty()) {
            return;
        }
        try {
            executionService.releaseUnsubmittedOpenReservations(round.getCredentialId(), idempotencyKeys);
        } catch (RuntimeException ex) {
            log.error("双开轮次未派发腿的容量预留释放失败 hedgeRoundKey={} credentialId={} symbol={} idempotencyKeys={}",
                round.getHedgeRoundKey(), round.getCredentialId(), round.getSymbol(), idempotencyKeys, ex);
        }
    }

    private static boolean isDefinitelyUnsubmitted(String legStatus) {
        return StrategyHedgeRoundService.LEG_NOT_STARTED.equals(legStatus)
            || StrategyHedgeRoundService.LEG_FAILED.equals(legStatus);
    }

    private DispatchResult dispatchLeg(QuantStrategyHedgeRound round, QuantCredential credential, QuantStrategy strategy,
                                       String leg, String side, BigDecimal quantity,
                                       BigDecimal referencePrice, Instant eventTime, Long credentialRuntimeVersion) {
        String key = "LONG".equals(leg) ? round.getLongIdempotencyKey() : round.getShortIdempotencyKey();
        String positionCycleKey = DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), leg);
        if (!DualHedgePositionCycleKey.matchesOpenIdempotencyKey(key, leg, positionCycleKey)) {
            markLeg(round, leg, StrategyHedgeRoundService.LEG_FAILED, null);
            if ("LONG".equals(leg)) {
                round.setStatus(StrategyHedgeRoundService.STATUS_ABORTED);
                round.setShortLegStatus(StrategyHedgeRoundService.LEG_FAILED);
            } else {
                round.setStatus(StrategyHedgeRoundService.STATUS_DEGRADED);
            }
            roundService.save(round);
            return new DispatchResult(round.getStatus(), "持仓周期键与幂等标识不一致，已阻止订单派发");
        }
        if ("LONG".equals(leg)) {
            QuantStrategyPositionState longState = positionStateService.findByInstanceAndLeg(round.getInstanceId(), "LONG");
            QuantStrategyPositionState shortState = positionStateService.findByInstanceAndLeg(round.getInstanceId(), "SHORT");
            if (hasUnresolvedPositionState(longState) || hasUnresolvedPositionState(shortState)) {
                deferOpeningForRecovery(round);
                return new DispatchResult(StrategyHedgeRoundService.STATUS_SIGNAL_READY,
                    "旧持仓周期尚未完成恢复，保留信号并等待重试");
            }
        }
        try {
            leaseService.requireCurrentOwner(round.getInstanceId(), round.getCredentialId(),
                round.getSymbol(), credentialRuntimeVersion);
        } catch (RuntimeException ex) {
            markLeg(round, leg, StrategyHedgeRoundService.LEG_FAILED, null);
            if ("LONG".equals(leg)) {
                round.setStatus(StrategyHedgeRoundService.STATUS_ABORTED);
                round.setShortLegStatus(StrategyHedgeRoundService.LEG_FAILED);
            } else {
                round.setStatus(StrategyHedgeRoundService.STATUS_DEGRADED);
            }
            roundService.save(round);
            return new DispatchResult(round.getStatus(), "策略运行租约失效，已阻止后续订单派发");
        }

        if (!roundService.authorizeLegDispatch(round, leg, credentialRuntimeVersion)) {
            if ("LONG".equals(leg)) {
                round.setStatus(StrategyHedgeRoundService.STATUS_SIGNAL_READY);
            } else {
                // LONG 已授权或接受时，保留单腿风险，不把轮次退回可重试信号。
                round.setStatus(StrategyHedgeRoundService.STATUS_DEGRADED);
            }
            roundService.save(round);
            return new DispatchResult(round.getStatus(), "计算租约未能授予该腿派发权限，未发送订单");
        }

        ExecutionResult result;
        try {
            result = executionService.openByRuntimeWithOutcomeClassification(round.getCredentialId(), round.getStrategyId(),
                round.getInstanceId(), round.getSymbol(), side, leg, quantity, referencePrice, round.getLeverage(),
                MARGIN_MODE, key, eventTime, credentialRuntimeVersion, positionCycleKey);
        } catch (RuntimeException ex) {
            if (ex instanceof org.dromara.quant.execution.ExecutionOutcomeException outcome
                && outcome.outcome() == org.dromara.quant.execution.ExecutionOutcomeException.Outcome.NOT_SENT) {
                markLeg(round, leg, StrategyHedgeRoundService.LEG_FAILED, null);
                if ("LONG".equals(leg)) {
                    round.setStatus(StrategyHedgeRoundService.STATUS_ABORTED);
                    round.setShortLegStatus(StrategyHedgeRoundService.LEG_FAILED);
                } else {
                    // LONG 已经接受时不能把整轮标记为已终止，必须保留单腿风险供恢复处理。
                    round.setStatus(StrategyHedgeRoundService.STATUS_DEGRADED);
                }
                roundService.save(round);
                log.warn("双开腿订单在派发前确定失败，未向交易所发送订单 hedgeRoundKey={} instanceId={} credentialId={} symbol={} leg={} side={} stage={} errorType={}",
                    round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId(), round.getSymbol(),
                    leg, side, outcome.stage(), ex.getClass().getSimpleName(), ex);
                return new DispatchResult(round.getStatus(), "开仓请求确定未发送，已停止本轮后续派发");
            }
            markLeg(round, leg, StrategyHedgeRoundService.LEG_UNKNOWN, null);
            round.setStatus(StrategyHedgeRoundService.STATUS_DEGRADED);
            roundService.save(round);
            String stage = ex instanceof org.dromara.quant.execution.ExecutionOutcomeException outcome
                ? outcome.stage().name() : "UNCLASSIFIED";
            log.error("双开腿订单执行结果未知，停止另一腿派发并等待恢复核实 hedgeRoundKey={} instanceId={} credentialId={} symbol={} leg={} side={} quantity={} referencePrice={} stage={} errorType={} message={}",
                round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId(), round.getSymbol(),
                leg, side, quantity, referencePrice, stage, ex.getClass().getSimpleName(), ex.getMessage(), ex);
            return new DispatchResult(StrategyHedgeRoundService.STATUS_DEGRADED,
                "开仓结果未知，已停止另一腿派发并等待订单恢复核实");
        }
        if (result == null || !result.accepted() || result.orderId() == null) {
            markLeg(round, leg, result != null && !result.accepted()
                ? StrategyHedgeRoundService.LEG_FAILED : StrategyHedgeRoundService.LEG_UNKNOWN, result);
            boolean firstLeg = "LONG".equals(leg);
            round.setStatus(firstLeg && result != null && !result.accepted()
                ? StrategyHedgeRoundService.STATUS_ABORTED : StrategyHedgeRoundService.STATUS_DEGRADED);
            if (firstLeg && result != null && !result.accepted()) {
                round.setShortLegStatus(StrategyHedgeRoundService.LEG_FAILED);
            }
            roundService.save(round);
            log.warn("双开腿订单未取得可信接受结果 hedgeRoundKey={} instanceId={} credentialId={} symbol={} leg={} side={} status={} accepted={} orderId={} clientOrderId={}",
                round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId(), round.getSymbol(),
                leg, side, round.getStatus(), result != null && result.accepted(),
                result == null ? null : result.orderId(), result == null ? null : result.clientOrderId());
            return new DispatchResult(round.getStatus(), result == null ? "开仓执行结果缺失，保持待核查"
                : result.accepted() ? "执行层未返回可信订单号，保持待核查" : "开仓订单未被执行层接受，停止本轮后续派发");
        }

        markLeg(round, leg, StrategyHedgeRoundService.LEG_ACCEPTED, result);
        roundService.save(round);
        openLifecycleService.notifyOpen(strategy, credential, round.getSymbol(), leg, quantity, referencePrice,
            round.getLeverage(), null, eventTime, result.orderId(), "双开对敲策略双腿开仓");
        log.info("双开腿订单已被执行层接受 hedgeRoundKey={} instanceId={} credentialId={} symbol={} leg={} side={} orderId={} clientOrderId={} quantity={} referencePrice={} status={}",
            round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId(), round.getSymbol(),
            leg, side, result.orderId(), result.clientOrderId(), quantity, referencePrice,
            StrategyHedgeRoundService.LEG_ACCEPTED);
        return new DispatchResult("ACCEPTED", "订单已接受，等待成交事实核实");
    }

    private static void markLeg(QuantStrategyHedgeRound round, String leg, String status, ExecutionResult result) {
        if ("LONG".equals(leg)) {
            round.setLongLegStatus(status);
            if (result != null) {
                round.setLongOrderId(result.orderId());
                round.setLongClientOrderId(result.clientOrderId());
            }
        } else {
            round.setShortLegStatus(status);
            if (result != null) {
                round.setShortOrderId(result.orderId());
                round.setShortClientOrderId(result.clientOrderId());
            }
        }
    }

    private void deferOpeningForRecovery(QuantStrategyHedgeRound round) {
        round.setStatus(StrategyHedgeRoundService.STATUS_SIGNAL_READY);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_NOT_STARTED);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_NOT_STARTED);
        roundService.save(round);
        leaseService.release(round.getInstanceId(), round.getCredentialId(), round.getSymbol());
    }

    private static boolean hasUnresolvedPositionState(QuantStrategyPositionState state) {
        return state != null && (!"CLOSED".equals(state.getStatus())
            || state.getPositionQty() == null || state.getPositionQty().signum() > 0
            || state.getPendingAction() != null
            || Boolean.TRUE.equals(state.getRecoveryRequired())
            || Boolean.TRUE.equals(state.getUnsafeRecovery()));
    }

    private void abortBeforeDispatch(QuantStrategyHedgeRound round) {
        round.setStatus(StrategyHedgeRoundService.STATUS_ABORTED);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_FAILED);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_FAILED);
        roundService.save(round);
        // Both legs are still definitely unsubmitted; release the trade lease only after the abort fact is durable.
        leaseService.release(round.getInstanceId(), round.getCredentialId(), round.getSymbol());
    }

    private static void requireDispatchable(QuantStrategyHedgeRound round, BigDecimal referencePrice, Instant eventTime) {
        if (round == null || round.getId() == null || round.getVersion() == null || round.getHedgeRoundKey() == null
            || round.getStrategyId() == null || round.getInstanceId() == null || round.getCredentialId() == null
            || round.getSymbol() == null || round.getSymbol().isBlank() || round.getLeverage() == null || round.getLeverage() <= 0
            || round.getTargetNotionalPerLeg() == null || round.getTargetNotionalPerLeg().signum() <= 0
            || referencePrice == null || referencePrice.signum() <= 0 || eventTime == null
            || !StrategyHedgeRoundService.STATUS_OPENING.equals(round.getStatus())
            || !StrategyHedgeRoundService.LEG_NOT_STARTED.equals(round.getLongLegStatus())
            || !StrategyHedgeRoundService.LEG_NOT_STARTED.equals(round.getShortLegStatus())) {
            throw new IllegalArgumentException("双开轮次不满足首次派发条件，拒绝重复或不完整派发");
        }
    }

    public record DispatchResult(String status, String message) {
    }
}
