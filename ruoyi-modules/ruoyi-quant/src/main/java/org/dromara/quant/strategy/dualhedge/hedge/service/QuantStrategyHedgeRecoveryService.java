package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.ConfirmedOpenPosition;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 双向开仓恢复编排：只接受已精确恢复且交易所订单已终结的 OPEN 执行事实。
 * 订单身份、腿状态和持仓身份在同一事务中推进；任一成交或持仓事实不完整时整体回滚。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QuantStrategyHedgeRecoveryService {

    public static final class RecoveryConflictException extends IllegalStateException {
        public RecoveryConflictException(Long roundId, String legKey, String reason) {
            super("双向开仓恢复未能完成: roundId=" + roundId + ", legKey=" + legKey + ", reason=" + reason);
        }
    }

    private static final Set<String> TERMINAL_OPEN_ORDER_STATUSES = Set.of("FILLED", "CANCELED", "EXPIRED");

    private final QuantStrategyHedgeRoundMapper roundMapper;
    private final QuantStrategyHedgeExecutionLinkService executionLinkService;
    private final QuantStrategyHedgeRoundService roundService;
    private final QuantStrategyHedgePositionLinkService positionLinkService;
    private final QuantStrategyMapper strategyMapper;
    private final StrategyTradeNotificationCapability notificationService;

    /**
     * 恢复一条已由交易所精确确认的开仓腿，并绑定该腿的真实持仓。
     * 此方法不发送交易请求；成交归属、数量或持仓状态尚未就绪时会失败并回滚，供后续恢复重试。
     */
    @Transactional(rollbackFor = Exception.class)
    public void recoverConfirmedOpenLeg(Long roundId, String legKey) {
        QuantStrategyHedgeRound round = prepareConfirmedOpenLeg(roundId, legKey);
        ConfirmedOpenPosition confirmedOpen = positionLinkService.attachConfirmedPosition(roundId, legKey, round.getVersion());
        notifyConfirmedOpen(round, confirmedOpen, legKey);
    }

    /** 只有完整账户快照证明该方向已空仓时，才收敛未关联的OPEN_PENDING历史周期。 */
    @Transactional(rollbackFor = Exception.class)
    public boolean recoverConfirmedOpenLegAfterFlatSnapshot(Long roundId, String legKey,
            List<ExchangeGateway.PositionSnapshot> snapshots) {
        QuantStrategyHedgeRound round = prepareConfirmedOpenLeg(roundId, legKey);
        return positionLinkService.reconcileConfirmedFlatOpenPosition(roundId, legKey, round.getVersion(), snapshots);
    }

    private QuantStrategyHedgeRound prepareConfirmedOpenLeg(Long roundId, String legKey) {
        if (roundId == null || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("双向开仓恢复缺少有效轮次或持仓腿");
        }
        QuantStrategyHedgeRound round = roundMapper.findByIdForUpdate(roundId);
        if (round == null || round.getVersion() == null) {
            throw new RecoveryConflictException(roundId, legKey, "轮次不存在或缺少版本");
        }
        QuantExecutionRecord execution = executionLinkService.attachConfirmedOrder(roundId, legKey, round.getVersion());
        if (execution == null || !"RECOVERED".equalsIgnoreCase(execution.getExecutionStatus())
            || execution.getExchangeOrderId() == null
            || !TERMINAL_OPEN_ORDER_STATUSES.contains(execution.getExchangeOrderStatus() == null
                ? "" : execution.getExchangeOrderStatus().toUpperCase(java.util.Locale.ROOT))) {
            throw new RecoveryConflictException(roundId, legKey, "执行记录不是精确恢复的终结开仓订单");
        }
        round = roundMapper.selectById(roundId);
        if (round == null || round.getVersion() == null) {
            throw new RecoveryConflictException(roundId, legKey, "订单关联后无法重新读取轮次");
        }
        String legStatus = "LONG".equals(legKey) ? round.getLongLegStatus() : round.getShortLegStatus();
        Long linkedOrderId = "LONG".equals(legKey) ? round.getLongOrderId() : round.getShortOrderId();
        if (!Objects.equals(linkedOrderId, execution.getExchangeOrderId())) {
            throw new RecoveryConflictException(roundId, legKey, "轮次订单ID与恢复执行记录不一致");
        }
        if (!"OPEN".equals(legStatus)) {
            int updated;
            if ("UNKNOWN".equals(legStatus)) {
                LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
                updated = "LONG".equals(legKey)
                    ? roundMapper.recoverLongLegOpen(roundId, linkedOrderId, round.getVersion(), now)
                    : roundMapper.recoverShortLegOpen(roundId, linkedOrderId, round.getVersion(), now);
                if (updated != 1) {
                    throw new RecoveryConflictException(roundId, legKey, "UNKNOWN 持仓腿恢复 CAS 冲突");
                }
            } else if (Set.of("DISPATCHING", "ACCEPTED", "PARTIALLY_FILLED").contains(legStatus)) {
                roundService.updateLegStatus(roundId, legKey, "OPEN", round.getVersion());
            } else {
                throw new RecoveryConflictException(roundId, legKey, "当前持仓腿状态不允许恢复为 OPEN: " + legStatus);
            }
            round = roundMapper.selectById(roundId);
            if (round == null || round.getVersion() == null) {
                throw new RecoveryConflictException(roundId, legKey, "持仓腿状态推进后无法重新读取轮次");
            }
        }
        String confirmedLegStatus = "LONG".equals(legKey) ? round.getLongLegStatus() : round.getShortLegStatus();
        if (!"OPEN".equals(confirmedLegStatus)) {
            throw new RecoveryConflictException(roundId, legKey, "持仓腿未进入 OPEN 状态");
        }
        return round;
    }
    private void notifyConfirmedOpen(QuantStrategyHedgeRound round, ConfirmedOpenPosition execution, String legKey) {
        if (execution == null) {
            return;
        }
        try {
            QuantStrategy strategy = strategyMapper.selectById(round.getStrategyId());
            if (strategy == null || round.getLeverage() == null || round.getLeverage() <= 0
                || round.getMarginRatio() == null || round.getMarginRatio().signum() <= 0) {
                log.error("双向策略开仓已确认，但通知上下文不完整 roundId={} legKey={} positionId={}",
                    round.getId(), legKey, execution.positionId());
                return;
            }
            notificationService.notifyOpen(execution, strategy, round.getCredentialId(), round.getLeverage(),
                round.getMarginRatio(), "双向策略15m斜率信号开仓");
        } catch (RuntimeException ex) {
            log.error("双向策略开仓通知入队失败，不影响已确认持仓及保护恢复 roundId={} legKey={} positionId={}",
                round.getId(), legKey, execution.positionId(), ex);
        }
    }
}
