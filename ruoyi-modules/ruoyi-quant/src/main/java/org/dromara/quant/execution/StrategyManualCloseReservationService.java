package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;

/**
 * 策略定向人工平仓的持久化预留。
 * RESERVED 仅代表命令已落库，尚未进入交易所派发阶段。
 */
@RequiredArgsConstructor
@Service
public class StrategyManualCloseReservationService {
    private final QuantExecutionRecordMapper executionRecordMapper;
    private final QuantStrategyPositionStateMapper positionStateMapper;
    private ApplicationEventPublisher eventPublisher;

    @Autowired(required = false)
    public void setEventPublisher(ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    private void publishReserved(QuantExecutionRecord record) {
        if (eventPublisher != null && record != null && record.getId() != null
            && "RESERVED".equalsIgnoreCase(record.getExecutionStatus())) {
            eventPublisher.publishEvent(new StrategyManualCloseReservedEvent(record.getId()));
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantExecutionRecord reserve(Long credentialId, Long strategyId, Long instanceId, String symbol,
                                        BigDecimal targetQuantity, String idempotencyKey, Long requestedBy) {
        if (credentialId == null || strategyId == null || instanceId == null || symbol == null || symbol.isBlank()
            || targetQuantity == null || targetQuantity.signum() <= 0 || idempotencyKey == null || idempotencyKey.isBlank()
            || requestedBy == null) {
            throw new IllegalArgumentException("策略人工平仓预留参数不完整");
        }

        QuantExecutionRecord existing = find(credentialId, idempotencyKey);
        if (existing != null) {
            QuantExecutionRecord same = requireSameRequest(existing, strategyId, instanceId, symbol, targetQuantity, requestedBy);
            publishReserved(same);
            return same;
        }

        QuantStrategyPositionState state = positionStateMapper.selectOne(
            new LambdaQueryWrapper<QuantStrategyPositionState>()
                .eq(QuantStrategyPositionState::getInstanceId, instanceId));
        validatePositionState(state, targetQuantity);

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        String clientOrderId = clientOrderId(credentialId, idempotencyKey);
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setCredentialId(credentialId);
        record.setStrategyId(strategyId);
        record.setStrategyInstanceId(instanceId);
        record.setPositionId(state.getPositionId());
        record.setPositionCycleKey(state.getPositionCycleKey());
        record.setTargetQuantity(targetQuantity);
        record.setRequestedBy(requestedBy);
        record.setOperationType("CLOSE");
        record.setSymbol(symbol);
        record.setIdempotencyKey(idempotencyKey);
        record.setClientOrderId(clientOrderId);
        record.setExecutionStatus("RESERVED");
        record.setCreatedAt(now);
        record.setUpdatedAt(now);
        record.setRecoveryAttempts(0);
        record.setPaperSettled(false);

        try {
            executionRecordMapper.insert(record);
        } catch (DuplicateKeyException duplicate) {
            QuantExecutionRecord raced = find(credentialId, idempotencyKey);
            if (raced == null) {
                throw duplicate;
            }
            QuantExecutionRecord same = requireSameRequest(raced, strategyId, instanceId, symbol, targetQuantity, requestedBy);
            publishReserved(same);
            return same;
        }

        int reserved = positionStateMapper.reserveManualClose(
            instanceId, state.getPositionId(), state.getPositionCycleKey(),
            state.getVersion() == null ? 0 : state.getVersion(), idempotencyKey,
            clientOrderId, targetQuantity, now);
        if (reserved != 1) {
            throw new IllegalStateException("策略持仓状态已变化，人工平仓预留失败；执行记录事务将回滚");
        }
        publishReserved(record);
        return record;
    }

    private QuantExecutionRecord find(Long credentialId, String idempotencyKey) {
        return executionRecordMapper.selectOne(new LambdaQueryWrapper<QuantExecutionRecord>()
            .eq(QuantExecutionRecord::getCredentialId, credentialId)
            .eq(QuantExecutionRecord::getIdempotencyKey, idempotencyKey));
    }

    private static void validatePositionState(QuantStrategyPositionState state, BigDecimal targetQuantity) {
        if (state == null || state.getPositionId() == null || state.getPositionCycleKey() == null
            || state.getPositionCycleKey().isBlank() || !"OPEN".equals(state.getStatus())
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || targetQuantity.compareTo(state.getPositionQty()) > 0
            || state.getDirection() == null
            || !("LONG".equalsIgnoreCase(state.getDirection()) || "SHORT".equalsIgnoreCase(state.getDirection()))
            || state.getPendingAction() != null || Boolean.TRUE.equals(state.getRecoveryRequired())
            || Boolean.TRUE.equals(state.getUnsafeRecovery())) {
            throw new IllegalStateException("策略当前持仓不存在、周期不完整或处于恢复/退出阻断状态");
        }
    }

    private static QuantExecutionRecord requireSameRequest(QuantExecutionRecord record, Long strategyId, Long instanceId,
                                                            String symbol, BigDecimal targetQuantity, Long requestedBy) {
        if (!Objects.equals(record.getStrategyId(), strategyId)
            || !Objects.equals(record.getStrategyInstanceId(), instanceId)
            || !Objects.equals(record.getSymbol(), symbol)
            || record.getTargetQuantity() == null || record.getTargetQuantity().compareTo(targetQuantity) != 0
            || !Objects.equals(record.getRequestedBy(), requestedBy)
            || !"CLOSE".equals(record.getOperationType())) {
            throw new IllegalStateException("人工平仓幂等键已被不同请求占用");
        }
        return record;
    }

    private static String clientOrderId(Long credentialId, String idempotencyKey) {
        String stableIdentity = credentialId + ":" + idempotencyKey;
        return "QMC" + UUID.nameUUIDFromBytes(stableIdentity.getBytes(StandardCharsets.UTF_8))
            .toString().replace("-", "");
    }
}
