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

/**
 * 双腿开仓派发前的共同事务边界。
 * 容量预留和轮次 DISPATCHING CAS 成功提交后，调用方才可以开始交易所派单。
 */
@Service
@RequiredArgsConstructor
public class QuantStrategyHedgeOpeningCoordinator {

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
            || round.getStrategyParamsSnapshot() == null || round.getStrategyParamsSnapshot().isBlank()) {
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
}
