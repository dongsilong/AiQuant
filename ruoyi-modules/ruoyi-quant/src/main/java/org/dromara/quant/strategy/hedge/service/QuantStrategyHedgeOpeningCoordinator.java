package org.dromara.quant.strategy.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.OpenPositionCommand;
import org.dromara.quant.execution.TradingPreparationService;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.AccountBalanceSnapshot;
import org.dromara.quant.risk.OpenCapacityService;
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
    private final QuantStrategyHedgeRoundService roundService;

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
            || !Objects.equals(round.getShortClientOrderId(), shortCommand.idempotencyKey())) {
            throw new QuantStrategyHedgeRoundService.RoundConflictException(roundId);
        }

        openCapacityService.reserveBoth(longCommand, longNotional, shortCommand, shortNotional,
            freshPositions, balance, preparation);
        roundService.beginOpeningDispatch(roundId, expectedVersion);
    }
}
