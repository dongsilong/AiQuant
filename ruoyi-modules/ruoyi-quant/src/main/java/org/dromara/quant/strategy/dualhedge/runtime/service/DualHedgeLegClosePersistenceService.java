package org.dromara.quant.strategy.dualhedge.runtime.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.runtime.PositionProtectionState;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * 原子持久化双开单腿的整仓平仓结果。
 */
@RequiredArgsConstructor
@Service
public class DualHedgeLegClosePersistenceService {
    private final QuantPositionMapper positionMapper;
    private final StrategyHedgeRoundService roundService;
    private final StrategyPositionStateService stateService;

    /**
     * 恢复已由完整交易事实证明的整腿关闭。允许交易所对账已先将本地持仓数量归零，
     * 但仍要求状态周期、持仓 ID 和轮次归属完全一致。
     */
    @Transactional(rollbackFor = Exception.class)
    public void persistRecoveredClosed(QuantStrategyPositionState state, QuantPosition position,
                                       org.dromara.quant.strategy.dualhedge.runtime.domain.QuantStrategyHedgeRound round,
                                       String leg) {
        if (state == null || position == null || round == null || state.getPositionId() == null
            || !state.getPositionId().equals(position.getId())
            || state.getInstanceId() == null || !state.getInstanceId().equals(round.getInstanceId())
            || state.getStrategyCycleKey() == null || !state.getStrategyCycleKey().equals(round.getHedgeRoundKey())
            || state.getPositionCycleKey() == null
            || !DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), leg).equals(state.getPositionCycleKey())
            || !leg.equals(state.getLegKey()) || !leg.equalsIgnoreCase(state.getDirection())
            || state.getPositionQty() == null
            || !((state.getPositionQty().signum() > 0
                    && ("OPEN".equalsIgnoreCase(state.getStatus()) || "CLOSING".equalsIgnoreCase(state.getStatus())
                        || "EXIT_PENDING".equalsIgnoreCase(state.getStatus())))
                || (state.getPositionQty().signum() == 0 && "CLOSED".equalsIgnoreCase(state.getStatus())
                    && Boolean.TRUE.equals(state.getRecoveryRequired()) && Boolean.TRUE.equals(state.getUnsafeRecovery())))
            || position.getQuantity() == null
            || position.getQuantity().signum() != 0
                && position.getQuantity().compareTo(state.getPositionQty()) != 0
            || position.getCredentialId() == null || !position.getCredentialId().equals(round.getCredentialId())
            || position.getSymbol() == null || !position.getSymbol().equalsIgnoreCase(round.getSymbol())
            || position.getPositionSide() == null || !leg.equalsIgnoreCase(position.getPositionSide())) {
            throw new IllegalStateException("双开腿恢复关闭的持仓身份、数量或周期不一致，拒绝提交关闭状态");
        }
        var persistedRound = roundService.findByRoundKey(round.getHedgeRoundKey());
        if (persistedRound == null || !round.getInstanceId().equals(persistedRound.getInstanceId())
            || !round.getCredentialId().equals(persistedRound.getCredentialId())
            || !round.getSymbol().equalsIgnoreCase(persistedRound.getSymbol())) {
            throw new IllegalStateException("双开腿恢复关闭轮次归属不一致，拒绝提交关闭状态");
        }
        if (position.getQuantity().signum() > 0) {
            BigDecimal expectedQuantity = position.getQuantity();
            LocalDateTime expectedUpdatedAt = position.getUpdatedAt();
            LocalDateTime updatedAt = LocalDateTime.now(ZoneOffset.UTC);
            if (expectedUpdatedAt == null || positionMapper.updatePositionQuantityIfUnchanged(
                position.getId(), position.getCredentialId(), position.getSymbol(), position.getPositionSide(),
                expectedQuantity, expectedUpdatedAt, BigDecimal.ZERO, updatedAt) != 1) {
                throw new IllegalStateException("双开腿恢复关闭时本地持仓已变化，拒绝覆盖并等待重新对账");
            }
            position.setQuantity(BigDecimal.ZERO);
            position.setUpdatedAt(updatedAt);
        }
        state.setPendingTargetQuantity(null);
        roundService.markLegClosed(round.getHedgeRoundKey(), leg);
        var updatedRound = roundService.findByRoundKey(round.getHedgeRoundKey());
        if (updatedRound == null || updatedRound.getVersion() == null) {
            throw new IllegalStateException("双开腿恢复关闭后无法读取最新轮次版本");
        }
        round.setVersion(updatedRound.getVersion());
        round.setStatus(updatedRound.getStatus());
        round.setLongLegStatus(updatedRound.getLongLegStatus());
        round.setShortLegStatus(updatedRound.getShortLegStatus());
        stateService.markClosedAwaitingCandleFence(state);
    }

    /**
     * 持久化已由精确订单、完整成交账本和交易所持仓共同证明的部分平仓。
     * pending 信息与剩余数量在同一事务中更新，避免重启后重复累计同一笔成交。
     */
    @Transactional(rollbackFor = Exception.class)
    public void persistRecoveredPartialClose(QuantStrategyPositionState state, QuantPosition position,
                                             org.dromara.quant.strategy.dualhedge.runtime.domain.QuantStrategyHedgeRound round,
                                             String leg, BigDecimal remainingQuantity, BigDecimal executedQuantity) {
        if (state == null || position == null || round == null || remainingQuantity == null
            || remainingQuantity.signum() <= 0 || executedQuantity == null || executedQuantity.signum() <= 0
            || state.getPositionId() == null || !state.getPositionId().equals(position.getId())
            || state.getInstanceId() == null || !state.getInstanceId().equals(round.getInstanceId())
            || round.getHedgeRoundKey() == null || round.getHedgeRoundKey().isBlank()
            || !round.getHedgeRoundKey().equals(state.getStrategyCycleKey())
            || !("LONG".equals(leg) || "SHORT".equals(leg))
            || !DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), leg).equals(state.getPositionCycleKey())
            || !leg.equals(state.getLegKey()) || !leg.equalsIgnoreCase(state.getDirection())
            || !("EXIT_PENDING".equalsIgnoreCase(state.getStatus()) || "CLOSING".equalsIgnoreCase(state.getStatus()))
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || state.getPendingAction() == null || state.getPendingIdempotencyKey() == null
            || state.getPendingIdempotencyKey().isBlank() || state.getPendingOrderTime() == null
            || state.getPendingTargetQuantity() == null
            || state.getPendingTargetQuantity().compareTo(state.getPositionQty()) != 0
            || state.getPositionQty().subtract(executedQuantity).compareTo(remainingQuantity) != 0
            || position.getCredentialId() == null || !position.getCredentialId().equals(round.getCredentialId())
            || !round.getSymbol().equalsIgnoreCase(position.getSymbol())
            || !leg.equalsIgnoreCase(position.getPositionSide())
            || position.getQuantity() == null
            || position.getQuantity().signum() != 0
                && position.getQuantity().compareTo(state.getPositionQty()) != 0
                && position.getQuantity().compareTo(remainingQuantity) != 0) {
            throw new IllegalStateException("双开腿部分平仓恢复的持仓身份、数量或周期不一致，拒绝提交");
        }
        var persistedRound = roundService.findByRoundKey(round.getHedgeRoundKey());
        if (persistedRound == null || !round.getInstanceId().equals(persistedRound.getInstanceId())
            || !round.getCredentialId().equals(persistedRound.getCredentialId())
            || !round.getSymbol().equalsIgnoreCase(persistedRound.getSymbol())
            || !java.util.Objects.equals(round.getStrategyId(), persistedRound.getStrategyId())) {
            throw new IllegalStateException("双开腿部分平仓恢复轮次归属不一致，拒绝提交");
        }
        BigDecimal expectedQuantity = position.getQuantity();
        LocalDateTime expectedUpdatedAt = position.getUpdatedAt();
        LocalDateTime updatedAt = LocalDateTime.now(ZoneOffset.UTC);
        if (expectedUpdatedAt == null || positionMapper.updatePositionQuantityIfUnchanged(
            position.getId(), position.getCredentialId(), position.getSymbol(), position.getPositionSide(),
            expectedQuantity, expectedUpdatedAt, remainingQuantity, updatedAt) != 1) {
            throw new IllegalStateException("双开腿部分平仓恢复时本地持仓已变化，拒绝覆盖并等待重新对账");
        }
        position.setQuantity(remainingQuantity);
        position.setUpdatedAt(updatedAt);
        if ("FIRST_TAKE_PROFIT".equalsIgnoreCase(state.getPendingAction())) {
            PositionProtectionState.confirmLocalFirstProfit(state, executedQuantity);
        }
        state.setPositionQty(remainingQuantity);
        state.setStatus("OPEN");
        state.setRecoveryRequired(true);
        state.setUnsafeRecovery(false);
        state.setExchangeProtectionReady(false);
        stateService.clearPendingOrderFacts(state);
        state.setPendingTargetQuantity(null);
        stateService.save(state);
    }

    /**
     * 原子持久化已由交易所成交事实确认的双开腿剩余数量。
     * 本地保护器在首次止盈成交后调用，持仓投影与策略腿状态必须共同提交。
     */
    @Transactional(rollbackFor = Exception.class)
    public void persistVerifiedExchangePositionQuantity(QuantStrategyPositionState state, QuantPosition position,
                                                         BigDecimal remainingQuantity) {
        if (state == null || position == null || remainingQuantity == null || remainingQuantity.signum() <= 0
            || state.getPositionId() == null || !state.getPositionId().equals(position.getId())
            || state.getInstanceId() == null || state.getStrategyCycleKey() == null
            || !DualHedgePositionCycleKey.of(state.getStrategyCycleKey(), state.getLegKey()).equals(state.getPositionCycleKey())
            || !("LONG".equals(state.getLegKey()) || "SHORT".equals(state.getLegKey()))
            || !state.getLegKey().equalsIgnoreCase(state.getDirection())
            || !"OPEN".equalsIgnoreCase(state.getStatus())
            || state.getPendingAction() != null || state.getPendingIdempotencyKey() != null
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || remainingQuantity.compareTo(state.getPositionQty()) >= 0
            || position.getQuantity() == null || position.getQuantity().compareTo(state.getPositionQty()) != 0
            || position.getCredentialId() == null || position.getCredentialId() <= 0
            || position.getSymbol() == null || position.getSymbol().isBlank()
            || !state.getLegKey().equalsIgnoreCase(position.getPositionSide())) {
            throw new IllegalStateException("双开交易所成交数量同步的持仓身份、方向或数量不一致，拒绝提交");
        }
        var round = roundService.findByRoundKey(state.getStrategyCycleKey());
        if (round == null || !state.getInstanceId().equals(round.getInstanceId())
            || !position.getCredentialId().equals(round.getCredentialId())
            || !position.getSymbol().equalsIgnoreCase(round.getSymbol())) {
            throw new IllegalStateException("双开交易所成交数量同步轮次归属不一致，拒绝提交");
        }
        BigDecimal expectedQuantity = position.getQuantity();
        LocalDateTime expectedUpdatedAt = position.getUpdatedAt();
        LocalDateTime updatedAt = LocalDateTime.now(ZoneOffset.UTC);
        if (positionMapper.updatePositionQuantityIfUnchanged(position.getId(), position.getCredentialId(),
            position.getSymbol(), position.getPositionSide(), expectedQuantity, expectedUpdatedAt,
            remainingQuantity, updatedAt) != 1) {
            throw new IllegalStateException("双开交易所成交数量同步时本地持仓已变化，拒绝覆盖并等待重新对账");
        }
        position.setQuantity(remainingQuantity);
        position.setUpdatedAt(updatedAt);
        state.setPositionQty(remainingQuantity);
        state.setStatus("OPEN");
        state.setRecoveryRequired(true);
        state.setUnsafeRecovery(false);
        state.setExchangeProtectionReady(false);
        stateService.clearPendingOrderFacts(state);
        state.setPendingTargetQuantity(null);
        stateService.save(state);
    }

    /**
     * 原子收敛已由交易所成交账本证明的外部部分减仓，同时更新本地持仓投影和策略腿状态。
     */
    @Transactional(rollbackFor = Exception.class)
    public void persistVerifiedExchangePartialPosition(QuantStrategyPositionState state, QuantPosition position,
                                                        BigDecimal remainingQuantity,
                                                        org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot snapshot) {
        if (state == null || position == null || snapshot == null || remainingQuantity == null
            || remainingQuantity.signum() <= 0 || state.getPositionId() == null
            || !state.getPositionId().equals(position.getId())
            || state.getInstanceId() == null || state.getStrategyCycleKey() == null
            || !DualHedgePositionCycleKey.of(state.getStrategyCycleKey(), state.getLegKey())
                .equals(state.getPositionCycleKey())
            || !("LONG".equals(state.getLegKey()) || "SHORT".equals(state.getLegKey()))
            || !state.getLegKey().equalsIgnoreCase(state.getDirection())
            || !"OPEN".equalsIgnoreCase(state.getStatus())
            || state.getPendingAction() != null || state.getPendingIdempotencyKey() != null
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || position.getQuantity() == null || position.getQuantity().compareTo(state.getPositionQty()) != 0
            || position.getCredentialId() == null || position.getCredentialId() <= 0
            || position.getSymbol() == null || !position.getSymbol().equalsIgnoreCase(snapshot.symbol())
            || !state.getLegKey().equalsIgnoreCase(position.getPositionSide())
            || !state.getLegKey().equalsIgnoreCase(snapshot.side()) || snapshot.quantity() == null
            || snapshot.quantity().abs().compareTo(remainingQuantity) != 0
            || remainingQuantity.compareTo(state.getPositionQty()) >= 0) {
            throw new IllegalStateException("双开外部部分减仓的持仓身份、方向或数量不一致，拒绝同步");
        }
        var round = roundService.findByRoundKey(state.getStrategyCycleKey());
        if (round == null || !state.getInstanceId().equals(round.getInstanceId())
            || !position.getCredentialId().equals(round.getCredentialId())
            || !position.getSymbol().equalsIgnoreCase(round.getSymbol())) {
            throw new IllegalStateException("双开外部部分减仓轮次归属不一致，拒绝同步");
        }
        BigDecimal expectedQuantity = position.getQuantity();
        LocalDateTime expectedUpdatedAt = position.getUpdatedAt();
        LocalDateTime updatedAt = LocalDateTime.now(ZoneOffset.UTC);
        if (expectedUpdatedAt == null || positionMapper.updateVerifiedPartialPosition(
            position.getId(), position.getCredentialId(), position.getSymbol(), position.getPositionSide(),
            expectedQuantity, expectedUpdatedAt, remainingQuantity, snapshot.entryPrice(), snapshot.markPrice(),
            snapshot.unrealizedPnl(), snapshot.margin(), snapshot.leverage(), updatedAt) != 1) {
            throw new IllegalStateException("双开外部部分减仓本地持仓版本已变化，拒绝覆盖并等待重新对账");
        }
        position.setQuantity(remainingQuantity);
        position.setEntryPrice(snapshot.entryPrice());
        position.setMarkPrice(snapshot.markPrice());
        position.setUnrealizedPnl(snapshot.unrealizedPnl());
        position.setMargin(snapshot.margin());
        position.setLeverage(snapshot.leverage());
        position.setUpdatedAt(updatedAt);
        state.setPositionQty(remainingQuantity);
        state.setRecoveryRequired(true);
        state.setUnsafeRecovery(false);
        state.setExchangeProtectionReady(false);
        stateService.save(state);
    }

    @Transactional(rollbackFor = Exception.class)
    public void persistClosed(QuantStrategyPositionState state, QuantPosition position) {
        if (state == null || position == null || state.getPositionId() == null
            || !state.getPositionId().equals(position.getId())
            || state.getInstanceId() == null || state.getStrategyCycleKey() == null
            || state.getStrategyCycleKey().isBlank()
            || !("LONG".equals(state.getLegKey()) || "SHORT".equals(state.getLegKey()))
            || !DualHedgePositionCycleKey.of(state.getStrategyCycleKey(), state.getLegKey())
                .equals(state.getPositionCycleKey())
            || position.getCredentialId() == null || position.getCredentialId() <= 0
            || position.getSymbol() == null || position.getSymbol().isBlank()
            || state.getDirection() == null || !state.getDirection().equalsIgnoreCase(position.getPositionSide())
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || position.getQuantity() == null || position.getQuantity().signum() <= 0
            || state.getPositionQty().compareTo(position.getQuantity()) != 0
            || !("OPEN".equalsIgnoreCase(state.getStatus()) || "CLOSING".equalsIgnoreCase(state.getStatus())
                || "EXIT_PENDING".equalsIgnoreCase(state.getStatus())
                    && state.getPendingAction() != null && state.getPendingIdempotencyKey() != null
                    && !state.getPendingIdempotencyKey().isBlank()
                    && state.getPendingOrderTime() != null
                    && state.getPendingTargetQuantity() != null
                    && state.getPendingTargetQuantity().compareTo(state.getPositionQty()) == 0)) {
            throw new IllegalStateException("双开腿整仓平仓持仓身份或周期不一致，拒绝提交关闭状态");
        }
        var round = roundService.findByRoundKey(state.getStrategyCycleKey());
        if (round == null || !state.getInstanceId().equals(round.getInstanceId())
            || !position.getCredentialId().equals(round.getCredentialId())
            || !position.getSymbol().equalsIgnoreCase(round.getSymbol())) {
            throw new IllegalStateException("双开腿整仓平仓轮次归属与本地持仓不一致，拒绝提交关闭状态");
        }
        BigDecimal expectedQuantity = position.getQuantity();
        LocalDateTime expectedUpdatedAt = position.getUpdatedAt();
        LocalDateTime updatedAt = LocalDateTime.now(ZoneOffset.UTC);
        if (expectedUpdatedAt == null || positionMapper.updatePositionQuantityIfUnchanged(
            position.getId(), position.getCredentialId(), position.getSymbol(), position.getPositionSide(),
            expectedQuantity, expectedUpdatedAt, BigDecimal.ZERO, updatedAt) != 1) {
            throw new IllegalStateException("双开腿本地持仓已变化，拒绝覆盖并等待重新对账");
        }
        position.setQuantity(BigDecimal.ZERO);
        position.setUpdatedAt(updatedAt);
        state.setPendingTargetQuantity(null);
        roundService.markLegClosed(state.getStrategyCycleKey(), state.getLegKey());
        stateService.markClosedAwaitingCandleFence(state);
    }
}
