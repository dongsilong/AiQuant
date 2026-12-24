package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;

/**
 * 将双向轮次的 LONG/SHORT 订单身份关联到公共执行账本。
 */
@Service
@RequiredArgsConstructor
public class QuantStrategyHedgeExecutionLinkService {

    public static final class ExecutionLinkConflictException extends IllegalStateException {
        public ExecutionLinkConflictException(Long roundId, String legKey) {
            super("双向轮次执行记录与持仓腿身份不匹配或并发更新冲突: roundId=" + roundId + ", legKey=" + legKey);
        }
    }

    private final QuantStrategyHedgeRoundMapper roundMapper;
    private final ExecutionRecordService executionRecordService;

    @Transactional(rollbackFor = Exception.class)
    public QuantExecutionRecord attachConfirmedOrder(Long roundId, String legKey, Integer expectedVersion) {
        if (roundId == null || expectedVersion == null || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("双向轮次订单关联参数无效");
        }
        QuantStrategyHedgeRound round = roundMapper.selectById(roundId);
        if (round == null || !Objects.equals(round.getVersion(), expectedVersion)) {
            throw new ExecutionLinkConflictException(roundId, legKey);
        }
        boolean isLong = "LONG".equals(legKey);
        String idempotencyKey = isLong ? round.getLongIdempotencyKey() : round.getShortIdempotencyKey();
        String clientOrderId = isLong ? round.getLongClientOrderId() : round.getShortClientOrderId();
        Long linkedOrderId = isLong ? round.getLongOrderId() : round.getShortOrderId();
        if (idempotencyKey == null || idempotencyKey.isBlank() || clientOrderId == null || clientOrderId.isBlank()) {
            throw new ExecutionLinkConflictException(roundId, legKey);
        }
        QuantExecutionRecord execution = executionRecordService.find(round.getCredentialId(), idempotencyKey);
        if (!matchesRound(round, execution, idempotencyKey, clientOrderId)) {
            throw new ExecutionLinkConflictException(roundId, legKey);
        }
        Long exchangeOrderId = execution.getExchangeOrderId();
        if (exchangeOrderId == null || !("CONFIRMED".equalsIgnoreCase(execution.getExecutionStatus())
            || "RECOVERED".equalsIgnoreCase(execution.getExecutionStatus()))) {
            throw new ExecutionLinkConflictException(roundId, legKey);
        }
        if (linkedOrderId != null) {
            if (linkedOrderId.equals(exchangeOrderId)) {
                return execution;
            }
            throw new ExecutionLinkConflictException(roundId, legKey);
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        int updated = isLong
            ? roundMapper.attachLongExecutionOrder(roundId, exchangeOrderId, idempotencyKey, clientOrderId, expectedVersion, now)
            : roundMapper.attachShortExecutionOrder(roundId, exchangeOrderId, idempotencyKey, clientOrderId, expectedVersion, now);
        if (updated != 1) {
            throw new ExecutionLinkConflictException(roundId, legKey);
        }
        return execution;
    }

    private boolean matchesRound(QuantStrategyHedgeRound round, QuantExecutionRecord execution, String idempotencyKey, String clientOrderId) {
        return execution != null
            && Objects.equals(execution.getCredentialId(), round.getCredentialId())
            && Objects.equals(execution.getStrategyId(), round.getStrategyId())
            && Objects.equals(execution.getStrategyInstanceId(), round.getInstanceId())
            && Objects.equals(execution.getSymbol(), round.getSymbol())
            && Objects.equals(execution.getIdempotencyKey(), idempotencyKey)
            && "OPEN".equalsIgnoreCase(execution.getOperationType())
            && Objects.equals(execution.getClientOrderId(), clientOrderId);
    }
}