package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

/**
 * 双向策略保护单操作前，将轮次持仓腿解析为经过身份验证的本地持仓事实。
 */
@Service
@RequiredArgsConstructor
public class DualHedgeProtectionPositionResolver {
    private static final BigDecimal HEDGE_HARD_STOP_LOSS_RATIO = new BigDecimal("0.03");


    public record ProtectionPosition(Long stateId, QuantPosition position, BigDecimal marginLossRatio,
                                     org.dromara.quant.runtime.domain.QuantStrategyPositionState state) {
        public ProtectionPosition(Long stateId, QuantPosition position, BigDecimal marginLossRatio) {
            this(stateId, position, marginLossRatio, null);
        }
    }

    public static class PositionConflictException extends IllegalStateException {
        private final Long credentialId;
        private final Long positionId;
        private final String symbol;

        public PositionConflictException(Long roundId, String legKey, String reason) {
            this(roundId, legKey, null, null, null, reason);
        }

        public PositionConflictException(Long roundId, String legKey, Long credentialId, Long positionId,
                                          String symbol, String reason) {
            this(roundId, legKey, credentialId, positionId, symbol, reason, null);
        }

        public PositionConflictException(Long roundId, String legKey, Long credentialId, Long positionId,
                                          String symbol, String reason, Throwable cause) {
            super("双向策略保护持仓身份校验失败: roundId=" + roundId + ", legKey=" + legKey + ", reason=" + reason, cause);
            this.credentialId = credentialId;
            this.positionId = positionId;
            this.symbol = symbol;
        }

        public Long credentialId() {
            return credentialId;
        }

        public Long positionId() {
            return positionId;
        }

        public String symbol() {
            return symbol;
        }
    }

    /** Account projection shows a reduction before the strategy's first-profit allocation is settled. */
    static final class UnsettledReductionException extends PositionConflictException {
        private final String positionCycleKey;

        UnsettledReductionException(Long roundId, String legKey, Long credentialId, Long positionId,
                                    String symbol, String positionCycleKey) {
            super(roundId, legKey, credentialId, positionId, symbol, "Unsettled reduction requires exact native close evidence");
            this.positionCycleKey = positionCycleKey;
        }

        String positionCycleKey() { return positionCycleKey; }
    }

    static final class RemainingQuantityNotConfirmedException extends PositionConflictException {
        private final String positionCycleKey;
        private final BigDecimal expectedQuantity;

        RemainingQuantityNotConfirmedException(Long roundId, String legKey, Long credentialId, Long positionId,
                                               String symbol, String positionCycleKey, BigDecimal expectedQuantity) {
            super(roundId, legKey, credentialId, positionId, symbol, "首次止盈后账户持仓快照未确认剩余数量");
            this.positionCycleKey = positionCycleKey;
            this.expectedQuantity = expectedQuantity;
        }

        String positionCycleKey() {
            return positionCycleKey;
        }

        BigDecimal expectedQuantity() {
            return expectedQuantity;
        }
    }

    private final QuantStrategyHedgeRoundMapper roundMapper;
    private final StrategyPositionStateService positionStateService;
    private final QuantPositionMapper positionMapper;

    @Transactional(rollbackFor = Exception.class)
    public QuantPosition requirePosition(Long roundId, String legKey) {
        return requireProtectionPosition(roundId, legKey).position();
    }

    @Transactional(rollbackFor = Exception.class)
    public ProtectionPosition requireProtectionPosition(Long roundId, String legKey) {
        return resolve(roundId, legKey, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public ProtectionPosition requireProtectionPositionForRecovery(Long roundId, String legKey) {
        return resolve(roundId, legKey, true);
    }

    private ProtectionPosition resolve(Long roundId, String legKey, boolean allowProtectionRecovery) {
        if (roundId == null || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("双向策略保护缺少有效轮次或持仓腿");
        }

        QuantStrategyHedgeRound round = roundMapper.selectById(roundId);
        if (round == null || round.getInstanceId() == null || round.getCredentialId() == null
            || round.getSymbol() == null || round.getSymbol().isBlank()) {
            throw new PositionConflictException(roundId, legKey, "轮次不存在或身份不完整");
        }

        boolean isLong = "LONG".equals(legKey);
        String legStatus = isLong ? round.getLongLegStatus() : round.getShortLegStatus();
        Long roundPositionId = isLong ? round.getLongPositionId() : round.getShortPositionId();
        if (!"OPEN".equals(legStatus) || roundPositionId == null || roundPositionId <= 0) {
            throw new PositionConflictException(roundId, legKey, round.getCredentialId(), roundPositionId,
                round.getSymbol(), "该腿未确认OPEN或缺少持仓ID");
        }

        QuantStrategyPositionState state;
        try {
            state = positionStateService.findByInstanceForUpdate(round.getInstanceId(), legKey);
        } catch (RuntimeException ex) {
            throw new PositionConflictException(roundId, legKey, round.getCredentialId(), roundPositionId,
                round.getSymbol(), "读取策略持仓状态失败: " + ex.getMessage(), ex);
        }
        if (state != null && state.getId() != null && legKey.equals(state.getLegKey())
            && roundPositionId.equals(state.getPositionId()) && legKey.equals(state.getDirection())
            && "OPEN".equals(state.getStatus()) && state.getPositionCycleKey() != null
            && !state.getPositionCycleKey().isBlank() && state.getPositionQty() != null
            && state.getPositionQty().signum() > 0 && state.getPendingAction() == null
            && state.getFrozenStopLossRatio() == null
            && !Boolean.TRUE.equals(state.getOtherRecoveryRequired())
            && !Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            && !Boolean.TRUE.equals(state.getRecoveryRequired())
            && !Boolean.TRUE.equals(state.getProtectionRecoveryRequired())) {
            // 旧版双向持仓未冻结硬止损比例；仅对身份完整且无恢复阻断的 OPEN 持仓补齐策略既定 3% ROI。
            state.setFrozenStopLossRatio(HEDGE_HARD_STOP_LOSS_RATIO);
            positionStateService.save(state);
        }

        if (state == null || state.getId() == null || !legKey.equals(state.getLegKey()) || !roundPositionId.equals(state.getPositionId())
            || !legKey.equals(state.getDirection()) || !"OPEN".equals(state.getStatus())
            || state.getPositionCycleKey() == null || state.getPositionCycleKey().isBlank()
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || state.getFrozenLeverage() == null || state.getFrozenLeverage() <= 0
            || state.getFrozenStopLossRatio() == null || state.getFrozenStopLossRatio().signum() <= 0
            || state.getFrozenStopLossRatio().compareTo(BigDecimal.ONE) >= 0
            || Boolean.TRUE.equals(state.getOtherRecoveryRequired()) || Boolean.TRUE.equals(state.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(state.getUnsafeRecovery())
            || Boolean.TRUE.equals(state.getProtectionUnsafeRecovery())
            || (!allowProtectionRecovery && Boolean.TRUE.equals(state.getRecoveryRequired()))
            || (allowProtectionRecovery && Boolean.TRUE.equals(state.getRecoveryRequired())
                && !Boolean.TRUE.equals(state.getProtectionRecoveryRequired()))
            || (!allowProtectionRecovery && Boolean.TRUE.equals(state.getProtectionRecoveryRequired()))) {
            throw new PositionConflictException(roundId, legKey, round.getCredentialId(), roundPositionId,
                round.getSymbol(), "策略持仓状态身份、周期、数量或恢复门禁不满足保护条件");
        }

        QuantPosition position;
        try {
            position = positionMapper.selectById(roundPositionId);
        } catch (RuntimeException ex) {
            throw new PositionConflictException(roundId, legKey, round.getCredentialId(), roundPositionId,
                round.getSymbol(), "读取本地持仓失败: " + ex.getMessage(), ex);
        }
        if (position == null || !roundPositionId.equals(position.getId()) || !round.getCredentialId().equals(position.getCredentialId())
            || !round.getSymbol().equalsIgnoreCase(position.getSymbol())
            || !legKey.equals(position.getPositionSide())) {
            throw new PositionConflictException(roundId, legKey, round.getCredentialId(), roundPositionId,
                round.getSymbol(), "本地持仓与轮次凭证、交易对或方向不匹配");
        }
        if (position.getQuantity() == null || state.getPositionQty().compareTo(position.getQuantity()) != 0) {
            // Lower account quantity is not proof of a fill. Only request exact scoped native-child reconciliation.
            if (allowProtectionRecovery && !Boolean.TRUE.equals(state.getFirstTakeProfitTriggered())
                && state.getPendingAction() == null && position.getQuantity() != null
                && position.getQuantity().signum() >= 0 && position.getQuantity().compareTo(state.getPositionQty()) < 0) {
                throw new UnsettledReductionException(roundId, legKey, round.getCredentialId(), roundPositionId,
                    round.getSymbol(), state.getPositionCycleKey());
            }
            // Only an already-settled first TP allows a targeted snapshot refresh, never an identity relaxation.
            if (allowProtectionRecovery && Boolean.TRUE.equals(state.getFirstTakeProfitTriggered())
                && state.getPendingAction() == null) {
                throw new RemainingQuantityNotConfirmedException(roundId, legKey, round.getCredentialId(), roundPositionId,
                    round.getSymbol(), state.getPositionCycleKey(), state.getPositionQty());
            }
            throw new PositionConflictException(roundId, legKey, round.getCredentialId(), roundPositionId,
                round.getSymbol(), "账户持仓数量与策略已结算数量不一致");
        }
        if (position.getEntryPrice() == null || position.getEntryPrice().signum() <= 0) {
            throw new PositionConflictException(roundId, legKey, round.getCredentialId(), roundPositionId,
                round.getSymbol(), "本地持仓与轮次凭证、交易对、方向或有效数量不匹配");
        }

        if (DualHedgeWholeLegHardStopPolicy.frozen(round.getStrategyParamsSnapshot(), "TESTNET")
            != DualHedgeWholeLegHardStopPolicy.frozen(state.getStrategyParamsSnapshot(), "TESTNET")) {
            throw new PositionConflictException(roundId, legKey, round.getCredentialId(), roundPositionId,
                round.getSymbol(), "Frozen whole-leg hard-stop mode disagrees with round");
        }
        position.setProtectionCycleKey(state.getPositionCycleKey());
        // 双向退出 ROI 使用 MARK_PRICE 和开仓冻结杠杆，硬止损必须采用相同价格口径。
        position.setProtectionPolicyVersion(3);
        position.setLeverage(state.getFrozenLeverage());
        return new ProtectionPosition(state.getId(), position, state.getFrozenStopLossRatio(), state);
    }
}
