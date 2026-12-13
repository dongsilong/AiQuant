package org.dromara.quant.strategy.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.OpenPositionCommand;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.TradingPreparationService;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.AccountBalanceSnapshot;
import org.dromara.quant.risk.OpenCapacityService;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.hedge.domain.QuantStrategyHedgeRound;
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
    private final StrategyPositionStateService positionStateService;

    @Transactional(rollbackFor = Exception.class)
    public void reserveAndBeginDispatch(Long roundId, Integer expectedVersion,
                                        OpenPositionCommand longCommand, BigDecimal longNotional,
                                        OpenPositionCommand shortCommand, BigDecimal shortNotional,
                                        List<ExchangeGateway.PositionSnapshot> freshPositions,
                                        AccountBalanceSnapshot balance,
                                        TradingPreparationService.Prepared preparation) {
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

        positionStateService.prepareHedgeLegOpen(round.getInstanceId(), "LONG",
            longCommand.idempotencyKey(), round.getLongClientOrderId(), longCommand.quantity(),
            round.getReferencePrice(), round.getLeverage(), round.getTargetMarginPerLeg(),
            round.getStrategyParamsSnapshot());
        positionStateService.prepareHedgeLegOpen(round.getInstanceId(), "SHORT",
            shortCommand.idempotencyKey(), round.getShortClientOrderId(), shortCommand.quantity(),
            round.getReferencePrice(), round.getLeverage(), round.getTargetMarginPerLeg(),
            round.getStrategyParamsSnapshot());

        openCapacityService.reserveBoth(longCommand, longNotional, shortCommand, shortNotional,
            freshPositions, balance, preparation);
        roundService.beginOpeningDispatch(roundId, expectedVersion);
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
