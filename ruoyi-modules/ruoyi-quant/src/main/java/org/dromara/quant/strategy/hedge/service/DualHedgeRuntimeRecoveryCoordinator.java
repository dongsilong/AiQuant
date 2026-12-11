package org.dromara.quant.strategy.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.service.DualHedgeRuntimeAdmissionFactsService;
import org.dromara.quant.strategy.hedge.domain.QuantStrategyHedgeRound;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

/**
 * 双向策略 Runtime 准入前的恢复协调。
 *
 * <p>只消费公共执行恢复已经确认的事实，不执行交易所订单查询或发送交易请求。</p>
 */
@Service
@RequiredArgsConstructor
public class DualHedgeRuntimeRecoveryCoordinator {
    private static final Set<String> RECOVERABLE_LEG_STATUSES =
        Set.of("UNKNOWN", "DISPATCHING", "ACCEPTED", "PARTIALLY_FILLED", "OPEN");
    private static final Set<String> TERMINAL_ORDER_STATUSES =
        Set.of("FILLED", "CANCELED", "EXPIRED");

    private final ExecutionRecordService executionRecordService;
    private final QuantStrategyHedgeRoundService roundService;
    private final QuantStrategyHedgeRecoveryService recoveryService;
    private final DualHedgeProtectionCoordinator protectionCoordinator;
    private final DualHedgeRuntimeAdmissionFactsService admissionFactsService;

    /**
     * 恢复精确确认的开仓腿、核验已有硬止损，最后重新读取准入事实。
     * UNKNOWN 或其他未解决执行记录不会被重发，也不会被推断为已成交。
     */
    public DualHedgeRuntimeAdmissionFactsService.Inspection recoverBeforeAdmission(Long instanceId) {
        if (instanceId == null) {
            throw new IllegalArgumentException("双向策略恢复必须提供有效实例 ID");
        }

        List<QuantStrategyHedgeRound> rounds = roundService.findUnfinishedByInstance(instanceId);
        for (QuantStrategyHedgeRound round : rounds) {
            recoverLegIfConfirmed(round, "LONG");
            recoverLegIfConfirmed(round, "SHORT");
        }

        for (QuantStrategyHedgeRound round : roundService.findUnfinishedByInstance(instanceId)) {
            if (round.getId() != null) {
                protectionCoordinator.reconcileExistingHardStops(round.getId());
            }
        }
        return admissionFactsService.inspect(instanceId);
    }

    private void recoverLegIfConfirmed(QuantStrategyHedgeRound round, String legKey) {
        if (round == null || round.getId() == null || round.getCredentialId() == null) {
            return;
        }
        boolean isLong = "LONG".equals(legKey);
        String legStatus = isLong ? round.getLongLegStatus() : round.getShortLegStatus();
        String idempotencyKey = isLong ? round.getLongIdempotencyKey() : round.getShortIdempotencyKey();
        if (!RECOVERABLE_LEG_STATUSES.contains(legStatus)
            || idempotencyKey == null || idempotencyKey.isBlank()) {
            return;
        }

        QuantExecutionRecord execution = executionRecordService.find(round.getCredentialId(), idempotencyKey);
        if (execution == null || !"RECOVERED".equalsIgnoreCase(execution.getExecutionStatus())
            || execution.getExchangeOrderId() == null
            || !TERMINAL_ORDER_STATUSES.contains(execution.getExchangeOrderStatus() == null
                ? "" : execution.getExchangeOrderStatus().toUpperCase(java.util.Locale.ROOT))) {
            return;
        }
        recoveryService.recoverConfirmedOpenLeg(round.getId(), legKey);
    }
}
