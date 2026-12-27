package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.strategy.dualhedge.DualHedgeStopCloseIntent;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 双向策略 CLOSE RESERVED 专属消费者。
 * 不复用依赖 SINGLE ActiveRuntime 的人工平仓消费者；只派发已绑定轮次、持仓腿和周期的命令。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DualHedgeCloseReservationConsumer {

    private static final Set<String> CLOSE_ACTIONS = Set.of("CLOSE", "FIRST_TAKE_PROFIT");

    private final ExecutionRecordService executionRecordService;
    private final QuantStrategyHedgeRoundService roundService;
    private final StrategyPositionStateService positionStateService;
    private final StrategyRuntimeLeaseService leaseService;
    private final StrategyRuntimeExecutionCapability executionService;
    private final StrategyProtectionCapability protectionService;

    /**
     * 在事务内锁定轮次、持仓腿和执行账本，再原子领取符合精确身份的 RESERVED。
     * 外部交易所请求必须在事务提交后执行。
     */
    @Transactional(rollbackFor = Exception.class)
    public List<ClaimedClose> claimReservedCloses(Long instanceId) {
        return claimReservedCloses(instanceId, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public List<ClaimedClose> claimReservedCloses(Long instanceId, Long roundId) {
        if (instanceId == null) {
            return List.of();
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        List<QuantExecutionRecord> candidates =
            executionRecordService.findReservedManualCloses(List.of(instanceId), now, 100);
        if (candidates.isEmpty()) {
            return List.of();
        }
        var exact = roundId == null ? null : roundService.findById(roundId);
        if (roundId != null && (exact == null || !instanceId.equals(exact.getInstanceId()))) {
            return List.of();
        }
        List<QuantStrategyHedgeRound> rounds = roundId == null
            ? roundService.findUnfinishedByInstance(instanceId) : List.of(exact);
        List<ClaimedClose> claimed = new ArrayList<>();
        for (QuantExecutionRecord candidate : candidates) {
            RoundLeg match = findRoundLeg(rounds, candidate);
            if (match == null) {
                continue;
            }
            QuantStrategyHedgeRound round = roundService.findByIdForUpdate(match.round().getId());
            if (!matchesRound(round, candidate, match.legKey())) {
                continue;
            }
            // 与 beginLegClose 保持 round -> execution -> position-state 的锁顺序。
            QuantExecutionRecord execution = executionRecordService.findForUpdate(
                candidate.getCredentialId(), candidate.getIdempotencyKey());
            if (!matchesExecution(execution, candidate, round, match.legKey())) {
                continue;
            }
            QuantStrategyPositionState state = positionStateService.findByInstanceForUpdate(instanceId, match.legKey());
            if (!matchesPositionState(state, execution, match.legKey())) {
                continue;
            }

            if (DualHedgeStopCloseIntent.matchesReservation(state, execution)
                && "CLOSE".equals(state.getPendingAction())
                && DualHedgeStopCloseIntent.hasLegacyIdentity(execution.getPositionId(), execution.getPositionCycleKey(),
                    execution.getIdempotencyKey(), execution.getClientOrderId())) {
                String clientId = DualHedgeStopCloseIntent.clientOrderId(execution.getPositionId(), execution.getPositionCycleKey());
                if (executionRecordService.rebindUnsentLegacyStopClose(execution, match.legKey(), clientId, now)) {
                    log.info("双向止损旧客户端订单号被上一持仓周期占用，已重绑定未发送预留 instanceId={} legKey={} executionRecordId={}",
                        execution.getStrategyInstanceId(), match.legKey(), execution.getId());
                }
            }

            String claimToken = UUID.randomUUID().toString();
            LocalDateTime claimUntil = now.plusMinutes(2);
            if (executionRecordService.claimReservedManualClose(execution, claimToken, now, claimUntil)) {
                claimed.add(new ClaimedClose(execution, match.legKey(), claimToken, state.getPositionQty(),
                    DualHedgeStopCloseIntent.isProtectionRecovery(state), round.getId()));
            }
        }
        return List.copyOf(claimed);
    }

    /**
     * 在领取事务提交后，重新核对当前可信交易所持仓快照和 TRADE 租约，再进入统一执行入口。
     * 快照缺失时保留 RESERVED 并释放未发送领取；进入统一执行入口后不主动释放，绝不盲目派发。
     */
    public boolean dispatch(List<ClaimedClose> reservations) {
        if (reservations == null || reservations.isEmpty()) {
            return false;
        }
        boolean recheckProtection = false;
        for (ClaimedClose claimed : reservations) {
            QuantExecutionRecord record = claimed.record();
            boolean enteredExecution = false;
            try {
                RuntimeCredentialSnapshot credential = executionService.requireRuntimeCredential(record.getCredentialId());
                if (credential == null || credential.credentialRuntimeVersion() == null
                    || !("LIVE".equalsIgnoreCase(credential.runMode())
                        || "TESTNET".equalsIgnoreCase(credential.runMode()))) {
                    continue;
                }
                if (!leaseService.acquireOrRenew(record.getStrategyInstanceId(), record.getCredentialId(),
                    record.getSymbol(), credential.credentialRuntimeVersion())) {
                    continue;
                }
                boolean independentFirstProfit = DualHedgeIndependentFirstProfitIntent.identity(record.getIdempotencyKey(), record.getClientOrderId());
                if (DualHedgeIndependentFirstProfitIntent.isKey(record.getIdempotencyKey()) && !independentFirstProfit) continue;
                if (independentFirstProfit) {
                    var state = positionStateService.findByInstance(record.getStrategyInstanceId(), claimed.legKey());
                    if (!"TESTNET".equalsIgnoreCase(credential.runMode())
                        || !DualHedgeIndependentFirstProfitIntent.reserved(state, record)
                        || !executionRecordService.provesNeverSentClose(record, claimed.claimToken())) continue;
                    // A proven never-sent partial must not block a latched hard stop while exchange queries are unavailable.
                    var deferred = DualHedgePositionStateService.deferredExit(state);
                    if (deferred != null && deferred.hardStop() && deferred.trigger() != null
                        && deferred.trigger().validFor(record.getPositionId(), record.getPositionCycleKey())
                        && deferred.trigger().returnRate().compareTo(new BigDecimal("-0.03")) <= 0) {
                        recheckProtection |= executionRecordService.failReservedManualClose(record, claimed.claimToken(),
                            ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX + "Independent first-profit not sent; latched hard stop takes priority");
                        continue;
                    }
                    if (!protectionService.provesIndependentFirstProfitSafe(credential.credentialId(), record.getStrategyInstanceId(), record.getPositionId(),
                        record.getPositionCycleKey(), record.getSymbol(), claimed.legKey(), claimed.positionQuantity())) continue;
                }
                boolean stopClose = DualHedgeStopCloseIntent.hasIdentity(record.getPositionId(), record.getPositionCycleKey(),
                    record.getIdempotencyKey(), record.getClientOrderId());
                boolean protectionRecovery = stopClose || claimed.protectionRecovery();
                boolean pristineRecovery = protectionRecovery && !stopClose && !protectionService.hasRejectedHardStop(
                    credential.credentialId(), record.getPositionId(), record.getPositionCycleKey());
                if (pristineRecovery && !pristineLocalClose(claimed, credential)) {
                    if (retireUnsentFlatClose(claimed, credential)) { recheckProtection = true; continue; }
                    log.warn("双向策略尚未核实硬止损拒单或未挂载证明，保留平仓预留 instanceId={} legKey={} executionRecordId={}",
                        record.getStrategyInstanceId(), claimed.legKey(), record.getId());
                    continue;
                }
                if (protectionRecovery && !matchesExchangePosition(claimed)) {
                    if ((pristineRecovery || stopClose) && retireUnsentFlatClose(claimed, credential)) { recheckProtection = true; continue; }
                    log.warn("双向策略平仓派发前交易所持仓与持仓腿状态不一致，保留预留命令 instanceId={} symbol={} legKey={} executionRecordId={}",
                        record.getStrategyInstanceId(), record.getSymbol(), claimed.legKey(), record.getId());
                    continue;
                }
                // Never let an exchange first-TP and a local close reduce the same leg concurrently.
                // A proven pristine recovery has NO local intent and must not cancel anything; its stricter
                // all-orders check below plus the repeated pristine proof fail closed on any newer intent.
                if (!pristineRecovery && !independentFirstProfit) {
                    var firstProfit = protectionService.quiesceHedgeFirstTakeProfit(credential.credentialId(), record.getPositionId(),
                        record.getPositionCycleKey(), record.getSymbol(), claimed.legKey());
                    if (firstProfit != StrategyProtectionCapability.HedgeFirstProfitQuiescence.NONE
                        && firstProfit != StrategyProtectionCapability.HedgeFirstProfitQuiescence.QUIESCED) {
                        continue;
                    }
                }
                if (protectionRecovery) {
                    if (!readyForProtectionClose(claimed)) {
                        log.warn("双向策略止损平仓持仓事实已变化，保留平仓预留 instanceId={} legKey={} executionRecordId={}",
                            record.getStrategyInstanceId(), claimed.legKey(), record.getId());
                        continue;
                    }
                    if (pristineRecovery) {
                        var proofState = positionStateService.findByInstance(record.getStrategyInstanceId(), claimed.legKey());
                        if (!matchesPositionState(proofState, record, claimed.legKey()) || !pristineLocalClose(claimed, credential)
                            || !hasHardStopEvidence(claimed, credential, proofState)) {
                            log.warn("双向未挂载恢复缺少同周期可信硬止损触发事实，保留未发送预留 executionRecordId={}", record.getId());
                            continue;
                        }
                    }
                    if (pristineRecovery ? protectionService.hasAnyActiveOrderForPositionSide(
                        credential.credentialId(), record.getSymbol(), claimed.legKey())
                        : protectionService.hasActiveProtectionOrdersForPositionSide(
                            credential.credentialId(), record.getSymbol(), claimed.legKey())) {
                        // 仅明确触发拒单创建的专用预留可撤本腿同周期的保护；旧的或外部委托仍阻断。
                        if (!stopClose || !protectionService.quiesceHedgeStopCloseProtections(
                            credential.credentialId(), record.getPositionId(), record.getPositionCycleKey(),
                            record.getSymbol(), claimed.legKey())
                            || protectionService.hasActiveProtectionOrdersForPositionSide(
                                credential.credentialId(), record.getSymbol(), claimed.legKey())) {
                            log.warn("双向策略止损平仓尚未确认活动保护全部终止，保留平仓预留 instanceId={} legKey={} executionRecordId={}",
                                record.getStrategyInstanceId(), claimed.legKey(), record.getId());
                            continue;
                        }
                        // 撤单过程中条件单可能已触发成交；不能继续使用撤单前的持仓数量。
                        if (!readyForProtectionClose(claimed)) {
                            log.warn("双向策略撤保护后持仓或执行事实已变化，保留平仓预留 instanceId={} legKey={} executionRecordId={}",
                                record.getStrategyInstanceId(), claimed.legKey(), record.getId());
                            continue;
                        }
                    }
                }
                // Recheck after protection reads/cancellations: the venue can fill a stop while those requests run.
                var finalSnapshots = executionService.queryClosePositionsForRuntime(record.getCredentialId(), record.getSymbol());
                var current = exchangeLegQuantity(finalSnapshots, record.getSymbol(), claimed.legKey());
                if (current == null) {
                    continue;
                }
                if (current.compareTo(claimed.positionQuantity()) != 0) {
                    recheckProtection |= executionRecordService.failReservedManualClose(record, claimed.claimToken(),
                        ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX + "派发前交易所仓位数量已变化，旧平仓未发送");
                    continue;
                }
                var state = positionStateService.findByInstance(record.getStrategyInstanceId(), claimed.legKey());
                if (!matchesPositionState(state, record, claimed.legKey())
                    || state.getPositionQty().compareTo(current) != 0) {
                    continue;
                }
                if (pristineRecovery && (!pristineLocalClose(claimed, credential)
                    || !matchesPristineExchangeIdentity(finalSnapshots, record, state, claimed.legKey()))) {
                    log.warn("双向未挂载恢复的持仓身份或未发送证明已变化，保留未发送预留 executionRecordId={}", record.getId());
                    continue;
                }
                if (independentFirstProfit && (!DualHedgeIndependentFirstProfitIntent.reserved(state, record)
                    || !matchesPristineExchangeIdentity(finalSnapshots, record, state, claimed.legKey())
                    || !executionRecordService.provesNeverSentClose(record, claimed.claimToken())
                    || executionRecordService.findUnresolvedByStrategyInstance(record.getStrategyInstanceId()).stream()
                        .anyMatch(other -> !Objects.equals(record.getId(), other.getId())
                            && Objects.equals(record.getPositionId(), other.getPositionId())
                            && Objects.equals(record.getPositionCycleKey(), other.getPositionCycleKey()))
                    || !protectionService.provesIndependentFirstProfitSafe(credential.credentialId(), record.getStrategyInstanceId(), record.getPositionId(),
                        record.getPositionCycleKey(), record.getSymbol(), claimed.legKey(), current))) continue;
                if (independentFirstProfit) {
                    var latest = positionStateService.findByInstance(record.getStrategyInstanceId(), claimed.legKey());
                    if (!DualHedgeIndependentFirstProfitIntent.reserved(latest, record)
                        || latest.getPositionQty().compareTo(current) != 0) continue;
                    var deferred = DualHedgePositionStateService.deferredExit(latest);
                    if (deferred != null && deferred.hardStop() && deferred.trigger() != null
                        && deferred.trigger().validFor(record.getPositionId(), record.getPositionCycleKey())
                        && deferred.trigger().returnRate().compareTo(new BigDecimal("-0.03")) <= 0) {
                        // The partial has never entered execution. Retire it through the existing exact recheck path,
                        // so the persisted full stop can take priority without sending two reductions.
                        if (executionRecordService.provesNeverSentClose(record, claimed.claimToken())) {
                            recheckProtection |= executionRecordService.failReservedManualClose(record, claimed.claimToken(),
                                ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX + "独立首盈待派发期间本地硬止损已触发，原首盈未发送");
                        }
                        continue;
                    }
                }
                enteredExecution = true;
                executionService.closeReservedByRuntime(record, claimed.legKey(), claimed.claimToken(),
                    credential.credentialRuntimeVersion(), null);
                log.info("双向策略平仓预留已提交统一执行入口 instanceId={} symbol={} legKey={} executionRecordId={}",
                    record.getStrategyInstanceId(), record.getSymbol(), claimed.legKey(), record.getId());
            } catch (org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException ex) {
                if (Integer.valueOf(-2022).equals(ex.code())) {
                    recheckProtection = true;
                    log.warn("双向平仓被交易所明确拒绝(-2022)，先核对保护成交，不重发 instanceId={} legKey={} executionRecordId={}",
                        record.getStrategyInstanceId(), claimed.legKey(), record.getId());
                } else {
                    log.warn("双向平仓被交易所拒绝 instanceId={} legKey={} executionRecordId={}",
                        record.getStrategyInstanceId(), claimed.legKey(), record.getId(), ex);
                }
            } catch (RuntimeException ex) {
                // 仅统一执行入口前的失败主动释放；进入入口后的不确定结果仍由原恢复机制处理。
                log.warn("双向策略平仓预留暂未能派发，保留账本状态等待恢复 instanceId={} legKey={} executionRecordId={}",
                    record.getStrategyInstanceId(), claimed.legKey(), record.getId(), ex);
            } finally {
                if (!enteredExecution) {
                    try {
                        executionRecordService.releaseReservedManualCloseClaim(record, claimed.claimToken());
                    } catch (RuntimeException releaseFailure) {
                        // An unavailable database must not block other legs; the original crash lease remains the fallback.
                        log.warn("双向未发送平仓领取释放失败，保留租约到期恢复 executionRecordId={}", record.getId(), releaseFailure);
                    }
                }
            }
        }
        return recheckProtection;
    }

    static BigDecimal exchangeLegQuantity(List<org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot> snapshots,
                                          String symbol, String legKey) {
        if (snapshots == null || snapshots.stream().anyMatch(position -> position == null
            || !symbol.equalsIgnoreCase(position.symbol()) || position.quantity() == null
            || !("LONG".equalsIgnoreCase(position.side()) || "SHORT".equalsIgnoreCase(position.side())))) {
            return null;
        }
        var matches = snapshots.stream().filter(position -> legKey.equalsIgnoreCase(position.side())).toList();
        return matches.isEmpty() ? BigDecimal.ZERO : matches.size() == 1 ? matches.getFirst().quantity().abs() : null;
    }

    /** Retire only this never-dispatched reservation after independent flat facts; never claim the external fill. */
    private boolean retireUnsentFlatClose(ClaimedClose claimed, RuntimeCredentialSnapshot credential) {
        QuantExecutionRecord record = claimed.record();
        if (!"TESTNET".equalsIgnoreCase(credential.runMode()) || record.getIdempotencyKey() == null
            || !(record.getIdempotencyKey().startsWith("dh-exit:")
                || DualHedgeStopCloseIntent.hasIdentity(record.getPositionId(), record.getPositionCycleKey(),
                    record.getIdempotencyKey(), record.getClientOrderId())) || !readyForProtectionClose(claimed)
            || !executionRecordService.provesNeverSentClose(record, claimed.claimToken())) return false;
        var first = exchangeLegQuantity(executionService.queryClosePositionsForRuntime(record.getCredentialId(), record.getSymbol()),
            record.getSymbol(), claimed.legKey());
        if (first == null || first.signum() != 0 || protectionService.hasAnyActiveOrderForPositionSide(
            credential.credentialId(), record.getSymbol(), claimed.legKey())) return false;
        var second = exchangeLegQuantity(executionService.queryClosePositionsForRuntime(record.getCredentialId(), record.getSymbol()),
            record.getSymbol(), claimed.legKey());
        if (second == null || second.signum() != 0 || !readyForProtectionClose(claimed)
            || !executionRecordService.provesNeverSentClose(record, claimed.claimToken())) return false;
        return executionRecordService.failReservedManualClose(record, claimed.claimToken(),
            ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX + "交易所该腿已为零，原本地平仓未发送；等待独立成交归属核验");
    }

    private boolean pristineLocalClose(ClaimedClose claimed, RuntimeCredentialSnapshot credential) {
        QuantExecutionRecord record = claimed.record();
        // Never grant the ordinary local reservation authority to cancel an active native order.
        return record.getIdempotencyKey() != null && record.getIdempotencyKey().startsWith("dh-exit:")
            && readyForProtectionClose(claimed)
            && executionRecordService.provesNeverSentClose(record, claimed.claimToken())
            && protectionService.provesPristineHedgeProtection(credential.credentialId(), record.getPositionId(),
                record.getPositionCycleKey(), record.getSymbol(), claimed.legKey());
    }

    private static boolean matchesPristineExchangeIdentity(
            List<org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot> snapshots, QuantExecutionRecord record,
            QuantStrategyPositionState state, String leg) {
        if (snapshots == null || state.getEntryPrice() == null || state.getFrozenLeverage() == null) return false;
        var rows = snapshots.stream().filter(p -> p != null && record.getSymbol().equalsIgnoreCase(p.symbol())
            && leg.equalsIgnoreCase(p.side())).toList();
        return rows.size()==1 && rows.getFirst().entryPrice()!=null
            // Both persisted position entry prices are DECIMAL(20,8). Compare the exact stored representation,
            // not an arbitrary price tolerance; the raw venue snapshot may have more decimal places.
            && rows.getFirst().entryPrice().signum()>0
            && state.getEntryPrice().compareTo(rows.getFirst().entryPrice().setScale(8, java.math.RoundingMode.HALF_UP))==0
            && state.getFrozenLeverage().equals(rows.getFirst().leverage());
    }

    private boolean hasHardStopEvidence(ClaimedClose claimed, RuntimeCredentialSnapshot credential, QuantStrategyPositionState state) {
        var record = claimed.record();
        // A new durable real-time signal is sufficient even if the price has subsequently recovered.
        if (record.getCloseTriggerAtEpochMs() != null && "REALTIME_MARK".equals(record.getCloseTriggerSource())
            && java.util.Objects.equals(state.getFrozenLeverage(), record.getCloseTriggerLeverage())) {
            var fact = new org.dromara.quant.runtime.telemetry.CloseTriggerFacts(record.getPositionId(), record.getPositionCycleKey(),
                record.getCloseTriggerMarkPrice(), record.getCloseTriggerAtEpochMs(), record.getCloseTriggerLeverage(),
                record.getCloseTriggerReturnRate(), record.getCloseTriggerSource());
            if (fact.validFor(state.getPositionId(), state.getPositionCycleKey())
                && (state.getOpenedAt() == null || fact.markAtEpochMs() >= state.getOpenedAt().toInstant(java.time.ZoneOffset.UTC).toEpochMilli())
                && new DualHedgeExitEvaluator().hardStopTriggered(fact.returnRate().movePointRight(2))) return true;
        }
        // Historical commands did not retain the original MARK. Only an independent fresh crossing may resume them.
        var mark = protectionService.freshHedgeRecoveryMark(credential.runMode(), record.getSymbol());
        if (mark == null || mark.observedAt() == null || state.getOpenedAt() != null
            && mark.observedAt().isBefore(state.getOpenedAt().toInstant(java.time.ZoneOffset.UTC))) return false;
        var roi = org.dromara.quant.runtime.telemetry.StrategyPositionReturnRate.calculate(claimed.legKey(),
            state.getPositionQty(), state.getEntryPrice(), mark.price(), state.getFrozenLeverage());
        return new DualHedgeExitEvaluator().hardStopTriggered(roi);
    }

    private boolean matchesExchangePosition(ClaimedClose claimed) {
        QuantExecutionRecord record = claimed.record();
        var matches = executionService.queryPositionsForRuntime(record.getCredentialId()).stream()
            .filter(position -> record.getSymbol().equalsIgnoreCase(position.symbol())
                && claimed.legKey().equalsIgnoreCase(position.side())
                && position.quantity() != null && position.quantity().signum() != 0)
            .toList();
        return matches.size() == 1 && matches.getFirst().quantity().abs().compareTo(claimed.positionQuantity()) == 0
            && record.getTargetQuantity().compareTo(matches.getFirst().quantity().abs()) <= 0;
    }

    private boolean readyForProtectionClose(ClaimedClose claimed) {
        QuantExecutionRecord record = claimed.record();
        var state = positionStateService.findByInstance(record.getStrategyInstanceId(), claimed.legKey());
        return matchesPositionState(state, record, claimed.legKey())
            && state.getPendingOrderId() == null && "CLOSE".equals(state.getPendingAction())
            && record.getTargetQuantity().compareTo(state.getPositionQty()) == 0
            && executionRecordService.findUnresolvedByStrategyInstance(record.getStrategyInstanceId()).stream()
                .noneMatch(other -> !Objects.equals(record.getId(), other.getId())
                    && "CLOSE".equals(other.getOperationType())
                    && Objects.equals(record.getPositionId(), other.getPositionId())
                    && Objects.equals(record.getPositionCycleKey(), other.getPositionCycleKey()));
    }

    private static RoundLeg findRoundLeg(List<QuantStrategyHedgeRound> rounds, QuantExecutionRecord record) {
        if (rounds == null || record == null || record.getPositionId() == null) {
            return null;
        }
        RoundLeg match = null;
        for (QuantStrategyHedgeRound round : rounds) {
            if (round == null || !Objects.equals(round.getCredentialId(), record.getCredentialId())
                || !Objects.equals(round.getStrategyId(), record.getStrategyId())
                || !Objects.equals(round.getInstanceId(), record.getStrategyInstanceId())
                || !Objects.equals(round.getSymbol(), record.getSymbol())) {
                continue;
            }
            if (Objects.equals(round.getLongPositionId(), record.getPositionId())
                && "CLOSING".equals(round.getLongLegStatus())) {
                if (match != null) {
                    return null;
                }
                match = new RoundLeg(round, "LONG");
            }
            if (Objects.equals(round.getShortPositionId(), record.getPositionId())
                && "CLOSING".equals(round.getShortLegStatus())) {
                if (match != null) {
                    return null;
                }
                match = new RoundLeg(round, "SHORT");
            }
        }
        return match;
    }

    private static boolean matchesRound(QuantStrategyHedgeRound round, QuantExecutionRecord record, String legKey) {
        if (round == null || record == null || !"CLOSING".equals(round.getStatus())
            || !Objects.equals(round.getCredentialId(), record.getCredentialId())
            || !Objects.equals(round.getStrategyId(), record.getStrategyId())
            || !Objects.equals(round.getInstanceId(), record.getStrategyInstanceId())
            || !Objects.equals(round.getSymbol(), record.getSymbol())) {
            return false;
        }
        return "LONG".equals(legKey)
            ? "CLOSING".equals(round.getLongLegStatus()) && Objects.equals(round.getLongPositionId(), record.getPositionId())
            : "SHORT".equals(legKey) && "CLOSING".equals(round.getShortLegStatus())
                && Objects.equals(round.getShortPositionId(), record.getPositionId());
    }

    private static boolean matchesPositionState(QuantStrategyPositionState state, QuantExecutionRecord record,
                                                 String legKey) {
        return state != null && "EXIT_PENDING".equals(state.getStatus())
            && legKey.equals(state.getLegKey()) && legKey.equals(state.getDirection())
            && Objects.equals(state.getPositionId(), record.getPositionId())
            && Objects.equals(state.getPositionCycleKey(), record.getPositionCycleKey())
            && Objects.equals(state.getPendingIdempotencyKey(), record.getIdempotencyKey())
            && Objects.equals(state.getPendingClientOrderId(), record.getClientOrderId())
            && CLOSE_ACTIONS.contains(state.getPendingAction())
            && state.getPositionQty() != null && state.getPositionQty().signum() > 0
            && record.getTargetQuantity() != null && record.getTargetQuantity().signum() > 0
            && record.getTargetQuantity().compareTo(state.getPositionQty()) <= 0
            && !Boolean.TRUE.equals(state.getUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            && (!Boolean.TRUE.equals(state.getRecoveryRequired())
                || DualHedgeStopCloseIntent.matchesReservation(state, record)
                || DualHedgeIndependentFirstProfitIntent.reserved(state, record));
    }

    private static boolean matchesExecution(QuantExecutionRecord execution, QuantExecutionRecord candidate,
                                            QuantStrategyHedgeRound round, String legKey) {
        return execution != null && Objects.equals(execution.getId(), candidate.getId())
            && Objects.equals(execution.getCredentialId(), round.getCredentialId())
            && Objects.equals(execution.getStrategyId(), round.getStrategyId())
            && Objects.equals(execution.getStrategyInstanceId(), round.getInstanceId())
            && Objects.equals(execution.getSymbol(), round.getSymbol())
            && "CLOSE".equalsIgnoreCase(execution.getOperationType())
            && "RESERVED".equalsIgnoreCase(execution.getExecutionStatus())
            && execution.getExchangeOrderId() == null
            && (execution.getExchangeOrderStatus() == null || execution.getExchangeOrderStatus().isBlank())
            && Objects.equals(execution.getPositionId(), "LONG".equals(legKey)
                ? round.getLongPositionId() : round.getShortPositionId())
            && Objects.equals(execution.getPositionCycleKey(), candidate.getPositionCycleKey())
            && Objects.equals(execution.getTargetQuantity(), candidate.getTargetQuantity())
            && Objects.equals(execution.getIdempotencyKey(), candidate.getIdempotencyKey())
            && Objects.equals(execution.getClientOrderId(), candidate.getClientOrderId());
    }

    public record ClaimedClose(QuantExecutionRecord record, String legKey, String claimToken,
                               BigDecimal positionQuantity, boolean protectionRecovery, Long roundId) {
        public ClaimedClose(QuantExecutionRecord record, String legKey, String claimToken, BigDecimal positionQuantity, boolean protectionRecovery) {
            this(record, legKey, claimToken, positionQuantity, protectionRecovery, null);
        }
        public ClaimedClose(QuantExecutionRecord record, String legKey, String claimToken, BigDecimal positionQuantity) {
            this(record, legKey, claimToken, positionQuantity, false, null);
        }
    }

    private record RoundLeg(QuantStrategyHedgeRound round, String legKey) {
    }
}
