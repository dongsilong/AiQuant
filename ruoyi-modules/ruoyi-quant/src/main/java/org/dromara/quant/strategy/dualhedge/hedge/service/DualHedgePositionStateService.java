package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgePositionStateMapper;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * 双向策略持仓腿的状态转换。
 *
 * <p>通用持仓状态查询和持久化仍由 StrategyPositionStateService 提供；
 * 双腿开仓准备、确认、未发送清理以及平仓预留和结算规则只属于双向策略。</p>
 */
@RequiredArgsConstructor
@Service
public class DualHedgePositionStateService {
    private final StrategyPositionStateService positionStateService;
    private final QuantStrategyHedgePositionStateMapper mapper;

    private static final String DEFERRED_EXIT = "_hedgeDeferredFullExit";

    /** A pending partial close cannot be replaced by a second order; remember the full-exit decision instead. */
    @Transactional(rollbackFor = Exception.class)
    public boolean recordDeferredFullExit(Long instanceId, String legKey, Long positionId, String cycleKey,
                                         java.time.Instant eventTime, boolean hardStop, BigDecimal observedPeak) {
        return recordDeferredFullExit(instanceId, legKey, positionId, cycleKey, eventTime, hardStop, observedPeak, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean recordDeferredFullExit(Long instanceId, String legKey, Long positionId, String cycleKey,
        java.time.Instant eventTime, boolean hardStop, BigDecimal observedPeak,
        org.dromara.quant.runtime.telemetry.CloseTriggerFacts trigger) {
        if (instanceId == null || positionId == null || cycleKey == null || eventTime == null
            || !("LONG".equals(legKey) || "SHORT".equals(legKey))) return false;
        QuantStrategyPositionState state = positionStateService.findByInstanceForUpdate(instanceId, legKey);
        if (state == null || !("EXIT_PENDING".equals(state.getStatus()) && "FIRST_TAKE_PROFIT".equals(state.getPendingAction())
                || "OPEN".equals(state.getStatus()) && state.getPendingAction() == null)
            || !positionId.equals(state.getPositionId()) || !cycleKey.equals(state.getPositionCycleKey())
            || state.getOpenedAt() != null && eventTime.isBefore(state.getOpenedAt().toInstant(ZoneOffset.UTC))
            || state.getVersion() == null || Boolean.TRUE.equals(state.getUnsafeRecovery())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery()) || Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            || Boolean.TRUE.equals(state.getOtherUnsafeRecovery())) return false;
        var existing = deferredExit(state);
        if (existing != null && (existing.hardStop() || !hardStop)) return false;
        var params = new java.util.LinkedHashMap<>(org.dromara.quant.util.QuantJsonMapper.readMapOrThrow(state.getStrategyParamsSnapshot()));
        var intent = new java.util.LinkedHashMap<String, Object>();
        intent.put("cycle", cycleKey); intent.put("hardStop", hardStop); intent.put("time", eventTime.toEpochMilli());
        if (trigger != null && trigger.validFor(positionId, cycleKey) && trigger.markAtEpochMs() == eventTime.toEpochMilli()) {
            intent.put("trigger", trigger.toMap());
        }
        params.put(DEFERRED_EXIT, intent);
        try {
            String updated = org.dromara.quant.util.QuantJsonMapper.writeMap(params);
            return mapper.recordDeferredFullExit(state.getId(), positionId, cycleKey, state.getVersion(), updated, observedPeak) == 1;
        } catch (Exception ex) {
            throw new IllegalStateException("Cannot persist same-cycle deferred hedge exit", ex);
        }
    }

    record DeferredExit(boolean hardStop, org.dromara.quant.runtime.telemetry.CloseTriggerFacts trigger) { }

    static DeferredExit deferredExit(QuantStrategyPositionState state) {
        if (state == null || state.getPositionCycleKey() == null) return null;
        Object value = org.dromara.quant.util.QuantJsonMapper.readMapOrThrow(state.getStrategyParamsSnapshot()).get(DEFERRED_EXIT);
        if (value instanceof java.util.Map<?, ?> intent && state.getPositionCycleKey().equals(intent.get("cycle"))
            && intent.get("hardStop") instanceof Boolean hardStop) return new DeferredExit(hardStop, org.dromara.quant.runtime.telemetry.CloseTriggerFacts.fromMap(state, intent.get("trigger")));
        return null;
    }

    /** Trusted caller verifies the exact native child and exchange quantity rule before this CAS. */
    @Transactional(rollbackFor = Exception.class)
    public boolean completeRoundedNativeFirstTakeProfit(QuantStrategyPositionState state) {
        if (state == null || state.getId() == null || state.getInstanceId() == null || state.getPositionId() == null
            || state.getVersion() == null || !("LONG".equals(state.getLegKey()) || "SHORT".equals(state.getLegKey()))
            || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || state.getFirstTakeProfitExecutedQty() == null || state.getFirstTakeProfitExecutedQty().signum() <= 0
            || state.getFirstTakeProfitTargetQty() == null
            || state.getFirstTakeProfitTargetQty().compareTo(state.getFirstTakeProfitExecutedQty()) <= 0) {
            return false;
        }
        return mapper.completeRoundedNativeFirstTakeProfit(state.getId(), state.getInstanceId(), state.getLegKey(),
            state.getPositionId(), state.getPositionCycleKey(), state.getVersion(), state.getPositionQty(),
            state.getFirstTakeProfitTargetQty(), state.getFirstTakeProfitExecutedQty(),
            LocalDateTime.now(ZoneId.of("Asia/Shanghai"))) == 1;
    }

    QuantStrategyPositionState lockOpenOutcomeLeg(Long instanceId, String leg) {
        return positionStateService.findByInstanceForUpdate(instanceId, normalizeLegKey(leg));
    }

    private static String normalizeLegKey(String legKey) {
        if (!"LONG".equals(legKey) && !"SHORT".equals(legKey)) {
            throw new IllegalArgumentException("不支持的双腿持仓身份: " + legKey);
        }
        return legKey;
    }

    /** 在双腿共同派发事务中，为指定持仓腿建立不可变开仓周期身份。 */
    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState prepareHedgeLegOpen(Long instanceId, String legKey,
            String idempotencyKey, String clientOrderId, BigDecimal quantity, BigDecimal entryPrice,
            Integer leverage, BigDecimal initialMargin, String strategyParamsSnapshot) {
        String normalizedLegKey = normalizeLegKey(legKey);
        if (instanceId == null || !("LONG".equals(normalizedLegKey) || "SHORT".equals(normalizedLegKey))
            || idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128
            || clientOrderId == null || clientOrderId.isBlank() || clientOrderId.length() > 128
            || quantity == null || quantity.signum() <= 0
            || entryPrice == null || entryPrice.signum() <= 0
            || leverage == null || leverage <= 0
            || initialMargin == null || initialMargin.signum() <= 0
            || strategyParamsSnapshot == null || strategyParamsSnapshot.isBlank()) {
            throw new IllegalArgumentException("双腿开仓状态缺少有效的实例、订单身份或冻结参数");
        }

        QuantStrategyPositionState state = positionStateService.findByInstanceForUpdate(instanceId, normalizedLegKey);
        if (state != null && "OPEN_PENDING".equals(state.getStatus()) && "OPEN".equals(state.getPendingAction())
            && idempotencyKey.equals(state.getPendingIdempotencyKey())
            && clientOrderId.equals(state.getPendingClientOrderId())
            && state.getPositionCycleKey() != null && !state.getPositionCycleKey().isBlank()
            && state.getPositionId() == null) {
            if (!normalizedLegKey.equals(state.getDirection()) || state.getPositionQty() == null
                || state.getPositionQty().compareTo(quantity) != 0 || state.getEntryPrice() == null
                || state.getEntryPrice().compareTo(entryPrice) != 0 || !leverage.equals(state.getFrozenLeverage())
                || state.getInitialMargin() == null || state.getInitialMargin().compareTo(initialMargin) != 0
                || !strategyParamsSnapshot.equals(state.getStrategyParamsSnapshot())) {
                throw new IllegalStateException("双腿相同开仓幂等身份对应的冻结事实发生变化，拒绝复用持仓周期");
            }
            return state;
        }
        if (state != null && (!"CLOSED".equals(state.getStatus())
            || state.getPositionQty() == null || state.getPositionQty().signum() != 0
            || state.getPendingAction() != null
            || !Boolean.FALSE.equals(state.getRecoveryRequired())
            || !Boolean.FALSE.equals(state.getUnsafeRecovery())
            || !Boolean.FALSE.equals(state.getOtherRecoveryRequired())
            || !Boolean.FALSE.equals(state.getOtherUnsafeRecovery())
            || !Boolean.FALSE.equals(state.getProtectionRecoveryRequired())
            || !Boolean.FALSE.equals(state.getProtectionUnsafeRecovery()))) {
            throw new IllegalStateException("双腿旧持仓周期尚未完成关闭或恢复清理，拒绝覆盖");
        }

        if (state == null) {
            state = new QuantStrategyPositionState();
            state.setInstanceId(instanceId);
            state.setLegKey(normalizedLegKey);
        } else {
            positionStateService.resetClosedMaximumReturnRate(instanceId, normalizedLegKey);
        }
        state.setPositionId(null);
        state.setPositionCycleKey(java.util.UUID.randomUUID().toString());
        state.setFrozenLeverage(leverage);
        state.setFrozenSymbolStopLossRatio(null);
        state.setFirstTakeProfitTargetQty(null);
        state.setFirstTakeProfitExecutedQty(BigDecimal.ZERO);
        state.setFirstTakeProfitLocalExecutedQty(BigDecimal.ZERO);
        state.setFirstTakeProfitLocalExecutedQty(BigDecimal.ZERO);
        state.setStatus("OPEN_PENDING");
        state.setDirection(normalizedLegKey);
        state.setEntryPrice(entryPrice);
        state.setEntryAtr(null);
        state.setPositionQty(quantity);
        state.setInitialPositionQty(BigDecimal.ZERO);
        state.setInitialMargin(initialMargin);
        state.setFrozenStopLossRatio(new BigDecimal("0.03"));
        state.setStrategyParamsSnapshot(strategyParamsSnapshot);
        state.setHighestPriceSinceEntry(entryPrice);
        state.setLowestPriceSinceEntry(entryPrice);
        state.setHighestStep(0);
        state.setConfirmedProtectionStep(0);
        state.setFirstTakeProfitTriggered(false);
        state.setStopLossPrice(null);
        state.setPendingAction("OPEN");
        state.setPendingIdempotencyKey(idempotencyKey);
        state.setPendingClientOrderId(clientOrderId);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setRecoveryRequired(false);
        state.setUnsafeRecovery(false);
        state.setOtherRecoveryRequired(false);
        state.setOtherUnsafeRecovery(false);
        state.setProtectionRecoveryRequired(false);
        state.setProtectionUnsafeRecovery(false);
        state.setPendingNotFoundConfirmations(0);
        state.setOpenedAt(null);
        positionStateService.save(state);
        return state;
    }

    /**
     * 只在公共执行账本已原子转为 FAILED 后，清理双腿开仓未发送时建立的 OPEN_PENDING。
     * 必须匹配腿、幂等键、客户端订单号和未生成交易所持仓的完整状态。
     */
    @Transactional(rollbackFor = Exception.class)
    public void failUnexecutedHedgeLegOpen(Long instanceId, String legKey,
                                           String idempotencyKey, String clientOrderId) {
        String normalizedLegKey = normalizeLegKey(legKey);
        if (instanceId == null || !("LONG".equals(normalizedLegKey) || "SHORT".equals(normalizedLegKey))
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()) {
            throw new IllegalArgumentException("双腿未发送开仓清理身份无效");
        }
        QuantStrategyPositionState state = positionStateService.findByInstanceForUpdate(instanceId, normalizedLegKey);
        if (state == null || !"OPEN_PENDING".equals(state.getStatus())
            || !"OPEN".equals(state.getPendingAction())
            || !idempotencyKey.equals(state.getPendingIdempotencyKey())
            || !clientOrderId.equals(state.getPendingClientOrderId())
            || state.getPositionId() != null || state.getPendingOrderId() != null
            || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0) {
            throw new IllegalStateException("双腿待确认持仓不再是精确的未发送 OPEN_PENDING，拒绝清理");
        }
        positionStateService.markClosedClearingOtherRecovery(state);
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState confirmHedgeLegOpen(QuantStrategyPositionState state,
            String legKey, String idempotencyKey, String clientOrderId, Long exchangeOrderId,
            Long positionId, BigDecimal actualQuantity, BigDecimal entryPrice) {
        return confirmHedgeLegOpenWithVerifiedRemainder(state, legKey, idempotencyKey, clientOrderId,
            exchangeOrderId, positionId, actualQuantity, actualQuantity, entryPrice);
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState confirmHedgeLegOpenWithVerifiedRemainder(QuantStrategyPositionState state,
            String legKey, String idempotencyKey, String clientOrderId, Long exchangeOrderId,
            Long positionId, BigDecimal initialQuantity, BigDecimal actualQuantity, BigDecimal entryPrice) {
        String normalizedLegKey = normalizeLegKey(legKey);
        if (state == null || state.getId() == null || state.getInstanceId() == null
            || !("LONG".equals(normalizedLegKey) || "SHORT".equals(normalizedLegKey))
            || !normalizedLegKey.equals(state.getLegKey()) || !normalizedLegKey.equals(state.getDirection())
            || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()
            || exchangeOrderId == null || exchangeOrderId <= 0
            || positionId == null || positionId <= 0
            || actualQuantity == null || actualQuantity.signum() <= 0
            || initialQuantity == null || initialQuantity.compareTo(actualQuantity) < 0
            || entryPrice == null || entryPrice.signum() <= 0) {
            throw new IllegalArgumentException("双腿开仓成交确认缺少有效的持仓、周期或订单事实");
        }

        if ("OPEN".equals(state.getStatus())) {
            if (positionId.equals(state.getPositionId()) && state.getPendingAction() == null
                && state.getPositionQty() != null && state.getPositionQty().compareTo(actualQuantity) == 0
                && state.getEntryPrice() != null && state.getEntryPrice().compareTo(entryPrice) == 0) {
                return state;
            }
            throw new IllegalStateException("双腿开仓状态已确认但持仓身份或成交数量不一致");
        }
        if (!"OPEN_PENDING".equals(state.getStatus()) || !"OPEN".equals(state.getPendingAction())
            || state.getPositionId() != null
            || !idempotencyKey.equals(state.getPendingIdempotencyKey())
            || !clientOrderId.equals(state.getPendingClientOrderId())
            || (state.getPendingOrderId() != null && !exchangeOrderId.equals(state.getPendingOrderId()))
            || state.getVersion() == null) {
            throw new IllegalStateException("双腿开仓待确认状态与订单幂等身份不匹配");
        }

        state.setPositionId(positionId);
        state.setStatus("OPEN");
        state.setEntryPrice(entryPrice);
        state.setPositionQty(actualQuantity);
        state.setInitialPositionQty(initialQuantity);
        state.setHighestPriceSinceEntry(entryPrice);
        state.setLowestPriceSinceEntry(entryPrice);
        state.setPendingAction(null);
        state.setPendingIdempotencyKey(null);
        state.setPendingClientOrderId(null);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(null);
        // Legacy allocations without timestamps conservatively use confirmation time.
        if (state.getOpenedAt() == null) state.setOpenedAt(LocalDateTime.now(ZoneOffset.UTC));
        positionStateService.save(state);
        return state;
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState reserveHedgeLegClose(Long instanceId, String legKey, Long positionId, String cycleKey,
                                                           BigDecimal targetQuantity, String idempotencyKey, String clientOrderId) {
        return reserveHedgeLegClose(instanceId, legKey, positionId, cycleKey, targetQuantity, idempotencyKey,
            clientOrderId, "CLOSE");
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState reserveHedgeLegClose(Long instanceId, String legKey, Long positionId, String cycleKey,
                                                           BigDecimal targetQuantity, String idempotencyKey,
                                                           String clientOrderId, String pendingAction) {
        if (!("CLOSE".equals(pendingAction) || "FIRST_TAKE_PROFIT".equals(pendingAction))) {
            throw new IllegalArgumentException("双腿平仓动作类型无效");
        }
        String normalizedLegKey = normalizeLegKey(legKey);
        if (instanceId == null || !("LONG".equals(normalizedLegKey) || "SHORT".equals(normalizedLegKey))
            || positionId == null || positionId <= 0 || cycleKey == null || cycleKey.isBlank() || cycleKey.length() > 36
            || targetQuantity == null || targetQuantity.signum() <= 0
            || idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128
            || clientOrderId == null || clientOrderId.isBlank() || clientOrderId.length() > 128) {
            throw new IllegalArgumentException("双腿平仓预留缺少有效的持仓身份、数量或订单幂等信息");
        }
        QuantStrategyPositionState state = positionStateService.findByInstanceForUpdate(instanceId, normalizedLegKey);
        if (state == null || !positionId.equals(state.getPositionId()) || !cycleKey.equals(state.getPositionCycleKey())) {
            throw new IllegalStateException("双腿平仓持仓身份与当前持仓状态不匹配");
        }
        if ("EXIT_PENDING".equals(state.getStatus()) && pendingAction.equals(state.getPendingAction())
            && idempotencyKey.equals(state.getPendingIdempotencyKey()) && clientOrderId.equals(state.getPendingClientOrderId())) {
            return state;
        }
        if (!"OPEN".equals(state.getStatus()) || state.getPositionQty() == null
            || state.getPositionQty().compareTo(targetQuantity) < 0 || state.getPendingAction() != null
            || (Boolean.TRUE.equals(state.getRecoveryRequired())
                && !Boolean.TRUE.equals(state.getProtectionRecoveryRequired()))
            || Boolean.TRUE.equals(state.getUnsafeRecovery())
            || Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            || Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())) {
            throw new IllegalStateException("双腿持仓当前状态不允许发起新的平仓意图");
        }
        Integer version = state.getVersion();
        if (version == null || mapper.reserveHedgeLegClose(state.getId(), instanceId, normalizedLegKey, positionId, cycleKey,
            version, idempotencyKey, clientOrderId, targetQuantity, pendingAction,
            LocalDateTime.now(ZoneId.of("Asia/Shanghai"))) != 1) {
            throw new StrategyPositionStateService.StateConflictException(instanceId);
        }
        state.setStatus("EXIT_PENDING");
        state.setPendingAction(pendingAction);
        state.setPendingIdempotencyKey(idempotencyKey);
        state.setPendingClientOrderId(clientOrderId);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setVersion(version + 1);
        return state;
    }

    /**
     * 将公共保护服务已核实的成交减仓量同步到双向持仓腿。
     * EXIT_PENDING 仅允许调用方先终止仍为 RESERVED、且未被消费的本地平仓意图。
     */
    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState reconcileProtectionTriggeredClose(Long instanceId, String legKey,
            Long positionId, String cycleKey, String expectedStatus, BigDecimal expectedPositionQty,
            Integer expectedVersion, String pendingAction, String pendingIdempotencyKey,
            String pendingClientOrderId, BigDecimal remainingQuantity) {
        return reconcileProtectionTriggeredClose(instanceId, legKey, positionId, cycleKey, expectedStatus, expectedPositionQty,
            expectedVersion, pendingAction, pendingIdempotencyKey, pendingClientOrderId, remainingQuantity, BigDecimal.ZERO);
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState reconcileProtectionTriggeredClose(Long instanceId, String legKey,
            Long positionId, String cycleKey, String expectedStatus, BigDecimal expectedPositionQty,
            Integer expectedVersion, String pendingAction, String pendingIdempotencyKey,
            String pendingClientOrderId, BigDecimal remainingQuantity, BigDecimal exchangeFirstTakeProfitQuantity) {
        String normalizedLegKey = normalizeLegKey(legKey);
        if (exchangeFirstTakeProfitQuantity == null || exchangeFirstTakeProfitQuantity.signum() < 0
            || instanceId == null || positionId == null || cycleKey == null || cycleKey.isBlank()
            || !java.util.Set.of("OPEN", "CLOSED", "EXIT_PENDING").contains(expectedStatus)
            || expectedPositionQty == null || expectedPositionQty.signum() < 0 || expectedVersion == null
            || remainingQuantity == null || remainingQuantity.signum() < 0
            || remainingQuantity.compareTo(expectedPositionQty) > 0) {
            throw new IllegalArgumentException("保护成交后的双向持仓状态恢复参数无效");
        }
        QuantStrategyPositionState state = positionStateService.findByInstanceForUpdate(instanceId, normalizedLegKey);
        if (state == null || !positionId.equals(state.getPositionId())
            || !cycleKey.equals(state.getPositionCycleKey())
            || !expectedStatus.equals(state.getStatus())
            || state.getVersion() == null || !expectedVersion.equals(state.getVersion())
            || state.getPositionQty() == null || state.getPositionQty().compareTo(expectedPositionQty) != 0
            || !java.util.Objects.equals(pendingAction, state.getPendingAction())
            || !java.util.Objects.equals(pendingIdempotencyKey, state.getPendingIdempotencyKey())
            || !java.util.Objects.equals(pendingClientOrderId, state.getPendingClientOrderId())
            || state.getPendingOrderId() != null
            || Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            || Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(state.getUnsafeRecovery())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            || Boolean.TRUE.equals(state.getRecoveryRequired())
                && !Boolean.TRUE.equals(state.getProtectionRecoveryRequired())
            || expectedStatus.equals("CLOSED") && expectedPositionQty.signum() != 0
            || expectedStatus.equals("OPEN") && pendingAction != null
            || expectedStatus.equals("EXIT_PENDING")
                && (!(pendingAction != null && java.util.Set.of("CLOSE", "FIRST_TAKE_PROFIT").contains(pendingAction))
                    || pendingIdempotencyKey == null || pendingClientOrderId == null)) {
            throw new IllegalStateException("保护成交恢复与当前双向持仓周期或待执行身份不匹配");
        }
        BigDecimal firstTakeProfitExecuted = state.getFirstTakeProfitExecutedQty() == null
            ? BigDecimal.ZERO : state.getFirstTakeProfitExecutedQty();
        // Legacy hedge cycles stored only local TP; freeze that amount before adding native Algo fills.
        BigDecimal localFirst = state.getFirstTakeProfitLocalExecutedQty() == null
            ? firstTakeProfitExecuted : state.getFirstTakeProfitLocalExecutedQty();
        if (exchangeFirstTakeProfitQuantity.signum() > 0) {
            BigDecimal proven = localFirst.add(exchangeFirstTakeProfitQuantity);
            if (localFirst.signum() < 0 || proven.compareTo(firstTakeProfitExecuted) < 0
                || state.getFirstTakeProfitTargetQty() == null || proven.compareTo(state.getFirstTakeProfitTargetQty()) > 0
                || state.getInitialPositionQty() == null
                || proven.compareTo(state.getInitialPositionQty().subtract(remainingQuantity)) > 0) {
                throw new IllegalStateException("交易所首次止盈成交不能与本地首止盈及剩余数量精确匹配");
            }
            firstTakeProfitExecuted = proven;
        }
        boolean firstTakeProfitTriggered = Boolean.TRUE.equals(state.getFirstTakeProfitTriggered())
            || state.getFirstTakeProfitTargetQty() != null
                && !DualHedgeFirstProfitPolicy.wholePositionLadder(state)
                && firstTakeProfitExecuted.compareTo(state.getFirstTakeProfitTargetQty()) >= 0;
        if (mapper.reconcileProtectionTriggeredClose(state.getId(), instanceId, normalizedLegKey,
            positionId, cycleKey, expectedVersion, expectedStatus, expectedPositionQty,
            pendingAction, pendingIdempotencyKey, pendingClientOrderId, remainingQuantity,
            firstTakeProfitExecuted, firstTakeProfitTriggered,
            LocalDateTime.now(ZoneId.of("Asia/Shanghai"))) != 1) {
            throw new StrategyPositionStateService.StateConflictException(instanceId);
        }
        state.setStatus(remainingQuantity.signum() == 0 ? "CLOSED" : "OPEN");
        state.setPositionQty(remainingQuantity);
        state.setFirstTakeProfitExecutedQty(firstTakeProfitExecuted);
        state.setFirstTakeProfitLocalExecutedQty(localFirst);
        state.setFirstTakeProfitTriggered(firstTakeProfitTriggered);
        state.setPendingAction(null);
        state.setPendingIdempotencyKey(null);
        state.setPendingClientOrderId(null);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(null);
        state.setRecoveryRequired(true);
        state.setProtectionRecoveryRequired(true);
        state.setVersion(expectedVersion + 1);
        return state;
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState settleConfirmedHedgeLegClose(Long instanceId, String legKey, Long positionId,
            String cycleKey, String idempotencyKey, String clientOrderId, BigDecimal remainingQuantity) {
        return settleConfirmedHedgeLegClose(instanceId, legKey, positionId, cycleKey, idempotencyKey,
            clientOrderId, remainingQuantity, "CLOSE", BigDecimal.ZERO);
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState settleConfirmedHedgeLegClose(Long instanceId, String legKey, Long positionId,
            String cycleKey, String idempotencyKey, String clientOrderId, BigDecimal remainingQuantity,
            String pendingAction, BigDecimal executedQuantity) {
        return settleConfirmedHedgeLegClose(instanceId, legKey, positionId, cycleKey, idempotencyKey,
            clientOrderId, remainingQuantity, pendingAction, executedQuantity, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState settleConfirmedHedgeLegClose(Long instanceId, String legKey, Long positionId,
            String cycleKey, String idempotencyKey, String clientOrderId, BigDecimal remainingQuantity,
            String pendingAction, BigDecimal executedQuantity, boolean roundedFirstTakeProfit) {
        return settleOrderedHedgeLegClose(instanceId, legKey, positionId, cycleKey, idempotencyKey, clientOrderId,
            remainingQuantity, pendingAction, executedQuantity, roundedFirstTakeProfit, BigDecimal.ZERO);
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyPositionState settleOrderedHedgeLegClose(Long instanceId, String legKey, Long positionId,
            String cycleKey, String idempotencyKey, String clientOrderId, BigDecimal remainingQuantity,
            String pendingAction, BigDecimal executedQuantity, boolean roundedFirstTakeProfit,
            BigDecimal orderedProtectionQuantity) {
        if (orderedProtectionQuantity == null || orderedProtectionQuantity.signum() < 0
            || orderedProtectionQuantity.signum() > 0 && (!"FIRST_TAKE_PROFIT".equals(pendingAction)
                || remainingQuantity == null || remainingQuantity.signum() != 0)) {
            throw new IllegalArgumentException("仅允许有顺序证明的保护成交完成首次止盈后的剩余仓位");
        }
        if (roundedFirstTakeProfit && !"FIRST_TAKE_PROFIT".equals(pendingAction)) {
            throw new IllegalArgumentException("只有首次止盈可以按已核实的可成交步长完成");
        }
        if (!("CLOSE".equals(pendingAction) || "FIRST_TAKE_PROFIT".equals(pendingAction))
            || executedQuantity == null || executedQuantity.signum() < 0) {
            throw new IllegalArgumentException("已确认双腿平仓动作或成交数量无效");
        }
        String normalizedLegKey = normalizeLegKey(legKey);
        if (instanceId == null || !("LONG".equals(normalizedLegKey) || "SHORT".equals(normalizedLegKey))
            || positionId == null || cycleKey == null || cycleKey.isBlank() || cycleKey.length() > 36
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()
            || remainingQuantity == null || remainingQuantity.signum() < 0) {
            throw new IllegalArgumentException("已确认双腿平仓结算参数无效");
        }
        QuantStrategyPositionState state = positionStateService.findByInstanceForUpdate(instanceId, normalizedLegKey);
        if (state == null || !positionId.equals(state.getPositionId())
            || !cycleKey.equals(state.getPositionCycleKey())
            || !"EXIT_PENDING".equals(state.getStatus()) || !pendingAction.equals(state.getPendingAction())
            || !idempotencyKey.equals(state.getPendingIdempotencyKey())
            || !clientOrderId.equals(state.getPendingClientOrderId())
            || state.getPositionQty() == null || remainingQuantity.compareTo(state.getPositionQty()) > 0) {
            throw new IllegalStateException("平仓结算事实与当前持仓腿或待执行意图不匹配");
        }
        BigDecimal actualExecutedQuantity = state.getPositionQty().subtract(remainingQuantity);
        if (executedQuantity.add(orderedProtectionQuantity).compareTo(actualExecutedQuantity) != 0) {
            throw new IllegalStateException("平仓成交数量与持仓剩余数量变化不一致");
        }
        BigDecimal firstTakeProfitExecuted = state.getFirstTakeProfitExecutedQty() == null
            ? BigDecimal.ZERO : state.getFirstTakeProfitExecutedQty();
        if ("FIRST_TAKE_PROFIT".equals(pendingAction)) {
            firstTakeProfitExecuted = firstTakeProfitExecuted.add(executedQuantity);
        }
        boolean firstTakeProfitTriggered = roundedFirstTakeProfit
            || Boolean.TRUE.equals(state.getFirstTakeProfitTriggered())
            || state.getFirstTakeProfitTargetQty() != null
                && !DualHedgeFirstProfitPolicy.wholePositionLadder(state)
                && firstTakeProfitExecuted.compareTo(state.getFirstTakeProfitTargetQty()) >= 0;
        Integer version = state.getVersion();
        if (version == null || mapper.settleConfirmedHedgeLegClose(state.getId(), instanceId, normalizedLegKey,
            positionId, cycleKey, version, idempotencyKey, clientOrderId, remainingQuantity, pendingAction,
            firstTakeProfitExecuted, firstTakeProfitTriggered,
            LocalDateTime.now(ZoneId.of("Asia/Shanghai"))) != 1) {
            throw new StrategyPositionStateService.StateConflictException(instanceId);
        }
        boolean fullyClosed = remainingQuantity.signum() == 0;
        state.setStatus(fullyClosed ? "CLOSED" : "OPEN");
        state.setPositionQty(remainingQuantity);
        state.setFirstTakeProfitExecutedQty(firstTakeProfitExecuted);
        state.setFirstTakeProfitTriggered(firstTakeProfitTriggered);
        if (fullyClosed) {
            state.setProtectionRecoveryRequired(true);
            state.setProtectionUnsafeRecovery(Boolean.TRUE.equals(state.getProtectionUnsafeRecovery()));
            state.setRecoveryRequired(true);
            state.setUnsafeRecovery(Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
                || state.getProtectionUnsafeRecovery());
        }
        state.setPendingAction(null);
        state.setPendingIdempotencyKey(null);
        state.setPendingClientOrderId(null);
        state.setPendingOrderId(null);
        state.setPendingOrderTime(null);
        state.setVersion(version + 1);
        return state;
    }
}
