package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * 数据库幂等执行记录服务。
 */
@RequiredArgsConstructor
@Service
public class ExecutionRecordService {
    public static final String CLOSE_PROTECTION_RECHECK_PREFIX = "CLOSE_PROTECTION_RECHECK:";
    public static final String VERIFIED_OPEN_ABSENCE_REASON = "交易所精确查询、活动订单及完整历史均确认 OPEN 订单不存在";
    private static final String VERIFIED_ABSENCE_PREFIX = "VERIFIED_ABSENCE_PENDING:";
    private static final String VERIFIED_CLOSE_ABSENCE_PREFIX = "VERIFIED_CLOSE_ABSENCE:";

    /**
     * 当前领域 Mapper。
     */
    private final QuantExecutionRecordMapper mapper;

    /** 查询指定实例未完成确认的执行意图；该查询只读，不会重发或改变任何订单状态。 */
    public java.util.List<QuantExecutionRecord> findUnresolvedByStrategyInstance(Long strategyInstanceId) {
        return strategyInstanceId == null ? java.util.List.of()
            : mapper.findUnresolvedByStrategyInstance(strategyInstanceId);
    }

    /** 查询指定策略尚未完成确认的执行意图，覆盖历史记录缺少实例 ID 的情况。 */
    public java.util.List<QuantExecutionRecord> findUnresolvedByStrategy(Long strategyId) {
        return strategyId == null ? java.util.List.of() : mapper.findUnresolvedByStrategy(strategyId);
    }

    /** 根据主键读取已有执行记录，不创建或改变任何执行状态。 */
    public QuantExecutionRecord findById(Long id) {
        return id == null ? null : mapper.selectById(id);
    }

    /**
     * 查询符合条件的记录。
     */
    public QuantExecutionRecord find(Long credentialId, String idempotencyKey) {
        return mapper.selectOne(new LambdaQueryWrapper<QuantExecutionRecord>().eq(QuantExecutionRecord::getCredentialId, credentialId).eq(QuantExecutionRecord::getIdempotencyKey
            , idempotencyKey));
    }

    /** Read the exact record with opt-in trigger facts, without claiming or locking it. */
    public QuantExecutionRecord findWithCloseTriggerFacts(Long credentialId, String idempotencyKey) {
        if (credentialId == null || idempotencyKey == null || idempotencyKey.isBlank()) return null;
        return mapper.findWithCloseTriggerFacts(credentialId, idempotencyKey);
    }

    /** 在调用方事务内锁定精确执行记录；不创建记录，也不改变执行状态。 */
    public QuantExecutionRecord findForUpdate(Long credentialId, String idempotencyKey) {
        if (credentialId == null || idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        return mapper.findForUpdate(credentialId, idempotencyKey);
    }

    /** 按实例和幂等键查找既有执行事实；不创建记录，也不改变执行状态。 */
    public QuantExecutionRecord findByStrategyInstanceAndIdempotencyKey(Long strategyInstanceId, String idempotencyKey) {
        if (strategyInstanceId == null || idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        return mapper.selectOne(new LambdaQueryWrapper<QuantExecutionRecord>()
            .eq(QuantExecutionRecord::getStrategyInstanceId, strategyInstanceId)
            .eq(QuantExecutionRecord::getIdempotencyKey, idempotencyKey));
    }

    /** 查询待消费的策略人工平仓预留命令；限制批量，避免恢复扫描占用过多数据库资源。 */
    public java.util.List<QuantExecutionRecord> findReservedManualCloses(java.util.List<Long> instanceIds, LocalDateTime now, int limit) {
        if (instanceIds == null || instanceIds.isEmpty() || now == null) {
            return java.util.List.of();
        }
        java.util.List<Long> validInstanceIds = instanceIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (validInstanceIds.isEmpty()) {
            return java.util.List.of();
        }
        int batchSize = Math.max(1, Math.min(limit, 100));
        return mapper.findReservedManualCloses(validInstanceIds, now, batchSize);
    }

    /**
     * 尝试创建待执行幂等记录；唯一键冲突时返回空.
     */
    public QuantExecutionRecord tryCreatePending(Long credentialId, Long strategyId, Long strategyInstanceId, String operationType, String symbol, String idempotencyKey,
                                                 String clientOrderId) {
        return tryCreatePending(credentialId, strategyId, strategyInstanceId, operationType, symbol, idempotencyKey, clientOrderId, null, null);
    }

    /** 创建带精确持仓周期身份的平仓执行记录；普通执行继续使用无持仓身份的兼容入口。 */
    public QuantExecutionRecord tryCreatePending(Long credentialId, Long strategyId, Long strategyInstanceId, String operationType, String symbol, String idempotencyKey,
                                                 String clientOrderId, Long positionId, String positionCycleKey) {
        if ((positionId == null) != (positionCycleKey == null)
            || positionId != null && (positionId <= 0 || positionCycleKey.isBlank() || positionCycleKey.length() > 36)) {
            throw new IllegalArgumentException("执行记录持仓身份必须同时包含有效持仓ID和周期键");
        }
        QuantExecutionRecord entity = new QuantExecutionRecord();
        entity.setCredentialId(credentialId);
        entity.setStrategyId(strategyId);
        entity.setStrategyInstanceId(strategyInstanceId);
        entity.setOperationType(operationType);
        entity.setSymbol(symbol);
        entity.setIdempotencyKey(idempotencyKey);
        entity.setClientOrderId(clientOrderId == null || clientOrderId.isBlank() ? idempotencyKey : clientOrderId);
        entity.setPositionId(positionId);
        entity.setPositionCycleKey(positionCycleKey);
        entity.setExecutionStatus("PENDING");
        entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        entity.setRecoveryAttempts(0);
        entity.setPaperSettled(false);
        entity.setUpdatedAt(entity.getCreatedAt());
        try {
            mapper.insert(entity);
            return entity;
        } catch (DuplicateKeyException ex) {
            return null;
        }
    }

    /**
     * 创建双向策略 OPEN 预留。方向由双向轮次身份绑定；执行账本保存精确数量和订单身份。
     * 必须由调用方在双腿共同事务内调用。
     */
    public QuantExecutionRecord tryCreateReservedOpen(Long credentialId, Long strategyId, Long strategyInstanceId,
                                                       String symbol, java.math.BigDecimal targetQuantity,
                                                       String idempotencyKey, String clientOrderId) {
        if (credentialId == null || strategyId == null || strategyInstanceId == null
            || symbol == null || symbol.isBlank() || targetQuantity == null || targetQuantity.signum() <= 0
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()) {
            throw new IllegalArgumentException("双向 OPEN 预留身份不完整");
        }
        QuantExecutionRecord entity = new QuantExecutionRecord();
        entity.setCredentialId(credentialId);
        entity.setStrategyId(strategyId);
        entity.setStrategyInstanceId(strategyInstanceId);
        entity.setOperationType("OPEN");
        entity.setSymbol(symbol);
        entity.setTargetQuantity(targetQuantity);
        entity.setIdempotencyKey(idempotencyKey);
        entity.setClientOrderId(clientOrderId);
        entity.setExecutionStatus("RESERVED");
        entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        entity.setUpdatedAt(entity.getCreatedAt());
        entity.setRecoveryAttempts(0);
        entity.setPaperSettled(false);
        try {
            mapper.insert(entity);
            return entity;
        } catch (DuplicateKeyException ex) {
            return null;
        }
    }

    /** 创建带精确持仓周期身份的双向 CLOSE 预留；必须与持仓腿意图在同一事务内调用。 */
    public QuantExecutionRecord tryCreateReservedHedgeClose(Long credentialId, Long strategyId, Long strategyInstanceId,
                                                            String symbol, java.math.BigDecimal targetQuantity,
                                                            String idempotencyKey, String clientOrderId,
                                                            Long positionId, String positionCycleKey) {
        return tryCreateReservedHedgeClose(credentialId, strategyId, strategyInstanceId, symbol, targetQuantity,
            idempotencyKey, clientOrderId, positionId, positionCycleKey, null);
    }

    public QuantExecutionRecord tryCreateReservedHedgeClose(Long credentialId, Long strategyId, Long strategyInstanceId,
            String symbol, java.math.BigDecimal targetQuantity, String idempotencyKey, String clientOrderId,
            Long positionId, String positionCycleKey, org.dromara.quant.runtime.telemetry.CloseTriggerFacts trigger) {
        if (credentialId == null || strategyId == null || strategyInstanceId == null
            || symbol == null || symbol.isBlank() || targetQuantity == null || targetQuantity.signum() <= 0
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()
            || positionId == null || positionId <= 0
            || positionCycleKey == null || positionCycleKey.isBlank() || positionCycleKey.length() > 36) {
            throw new IllegalArgumentException("双向 CLOSE 预留身份不完整");
        }
        QuantExecutionRecord entity = new QuantExecutionRecord();
        entity.setCredentialId(credentialId);
        entity.setStrategyId(strategyId);
        entity.setStrategyInstanceId(strategyInstanceId);
        entity.setOperationType("CLOSE");
        entity.setSymbol(symbol);
        entity.setTargetQuantity(targetQuantity);
        entity.setIdempotencyKey(idempotencyKey);
        entity.setClientOrderId(clientOrderId);
        entity.setPositionId(positionId);
        entity.setPositionCycleKey(positionCycleKey);
        if (trigger != null && trigger.validFor(positionId, positionCycleKey)) {
            entity.setCloseTriggerMarkPrice(trigger.markPrice());
            entity.setCloseTriggerAtEpochMs(trigger.markAtEpochMs());
            entity.setCloseTriggerLeverage(trigger.leverage());
            entity.setCloseTriggerReturnRate(trigger.returnRate());
            entity.setCloseTriggerSource(trigger.source());
        }
        entity.setExecutionStatus("RESERVED");
        entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        entity.setUpdatedAt(entity.getCreatedAt());
        entity.setRecoveryAttempts(0);
        entity.setPaperSettled(false);
        try {
            mapper.insert(entity);
            return entity;
        } catch (DuplicateKeyException ex) {
            return null;
        }
    }

    /** 原子领取尚未派发的双向 OPEN 预留；只写入消费租约，不触达交易所。 */
    public boolean claimReservedOpen(QuantExecutionRecord record, String claimToken,
                                     LocalDateTime now, LocalDateTime claimUntil) {
        if (record == null || record.getId() == null || record.getCredentialId() == null
            || record.getStrategyId() == null || record.getStrategyInstanceId() == null
            || record.getSymbol() == null || record.getTargetQuantity() == null
            || record.getTargetQuantity().signum() <= 0 || record.getIdempotencyKey() == null
            || record.getClientOrderId() == null || !"OPEN".equalsIgnoreCase(record.getOperationType())
            || !"RESERVED".equalsIgnoreCase(record.getExecutionStatus())
            || claimToken == null || claimToken.isBlank() || now == null || claimUntil == null
            || !claimUntil.isAfter(now)) {
            return false;
        }
        if (mapper.claimReservedOpen(record.getId(), record.getCredentialId(), record.getStrategyId(),
            record.getStrategyInstanceId(), record.getSymbol(), record.getTargetQuantity(),
            record.getIdempotencyKey(), record.getClientOrderId(), claimToken, now, claimUntil) != 1) {
            return false;
        }
        record.setClaimToken(claimToken);
        record.setClaimUntil(claimUntil);
        return true;
    }

    /** 确认尚未进入派发边界的双向 OPEN 预检暂不可用时，释放领取租约并保留 RESERVED 事实供恢复重试。 */
    public boolean releaseReservedOpenClaim(QuantExecutionRecord record, String claimToken) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (record == null || record.getId() == null || record.getCredentialId() == null
            || record.getStrategyId() == null || record.getStrategyInstanceId() == null
            || record.getSymbol() == null || record.getTargetQuantity() == null
            || record.getTargetQuantity().signum() <= 0 || record.getIdempotencyKey() == null
            || record.getClientOrderId() == null || !"OPEN".equalsIgnoreCase(record.getOperationType())
            || !"RESERVED".equalsIgnoreCase(record.getExecutionStatus())
            || claimToken == null || !claimToken.equals(record.getClaimToken())
            || record.getClaimUntil() == null || !record.getClaimUntil().isAfter(now)) {
            return false;
        }
        if (mapper.releaseReservedOpenClaim(record.getId(), record.getCredentialId(), record.getStrategyId(),
            record.getStrategyInstanceId(), record.getSymbol(), record.getTargetQuantity(),
            record.getIdempotencyKey(), record.getClientOrderId(), claimToken, now) != 1) {
            return false;
        }
        record.setClaimToken(null);
        record.setClaimUntil(null);
        record.setUpdatedAt(now);
        return true;
    }

    /** 将已领取的双向 OPEN 预留升级为 PENDING；调用方必须在首次外部派发前执行。 */
    public boolean promoteReservedOpen(QuantExecutionRecord record, String claimToken, LocalDateTime now) {
        if (record == null || record.getId() == null || record.getCredentialId() == null
            || record.getStrategyId() == null || record.getStrategyInstanceId() == null
            || record.getSymbol() == null || record.getTargetQuantity() == null
            || record.getTargetQuantity().signum() <= 0 || record.getIdempotencyKey() == null
            || record.getClientOrderId() == null || !"OPEN".equalsIgnoreCase(record.getOperationType())
            || !"RESERVED".equalsIgnoreCase(record.getExecutionStatus())
            || claimToken == null || claimToken.isBlank() || !claimToken.equals(record.getClaimToken())
            || now == null || record.getClaimUntil() == null || !record.getClaimUntil().isAfter(now)) {
            return false;
        }
        if (mapper.promoteReservedOpen(record.getId(), record.getCredentialId(), record.getStrategyId(),
            record.getStrategyInstanceId(), record.getSymbol(), record.getTargetQuantity(),
            record.getIdempotencyKey(), record.getClientOrderId(), claimToken, now) != 1) {
            return false;
        }
        record.setExecutionStatus("PENDING");
        record.setClaimToken(null);
        record.setClaimUntil(null);
        record.setUpdatedAt(now);
        return true;
    }

    /** 在外部派发边界之前终止当前领取者持有的 OPEN RESERVED；不允许终止已升级记录。 */
    public boolean failReservedOpen(QuantExecutionRecord record, String claimToken, String message) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (record == null || record.getId() == null || record.getCredentialId() == null
            || record.getStrategyId() == null || record.getStrategyInstanceId() == null
            || record.getSymbol() == null || record.getTargetQuantity() == null
            || record.getTargetQuantity().signum() <= 0 || record.getIdempotencyKey() == null
            || record.getClientOrderId() == null || !"OPEN".equalsIgnoreCase(record.getOperationType())
            || !"RESERVED".equalsIgnoreCase(record.getExecutionStatus())
            || claimToken == null || !claimToken.equals(record.getClaimToken())
            || record.getClaimUntil() == null || !record.getClaimUntil().isAfter(now)) {
            return false;
        }
        String reason = message == null || message.isBlank() ? "双向 OPEN 派发前核验失败，命令未发送" : message;
        if (mapper.failReservedOpen(record.getId(), record.getCredentialId(), record.getStrategyId(),
            record.getStrategyInstanceId(), record.getSymbol(), record.getTargetQuantity(),
            record.getIdempotencyKey(), record.getClientOrderId(), claimToken, reason, now) != 1) {
            return false;
        }
        record.setExecutionStatus("FAILED");
        record.setErrorMessage(reason);
        record.setClaimToken(null);
        record.setClaimUntil(null);
        record.setUpdatedAt(now);
        return true;
    }

    /** Called under the round -> execution -> position locks, before claiming an unsent stop close. */
    public boolean rebindUnsentLegacyStopClose(QuantExecutionRecord record, String legKey, String newClientId, LocalDateTime now) {
        int changed = mapper.rebindUnsentLegacyStopClose(record.getId(), record.getClientOrderId(), newClientId, legKey, now);
        if (changed == 0) {
            return false;
        }
        if (changed != 2) {
            throw new IllegalStateException("双向止损客户端订单号未能同时更新执行账本和持仓腿，禁止派发");
        }
        record.setClientOrderId(newClientId);
        return true;
    }

    /**
     * 原子领取尚未派发的策略人工平仓命令。
     * 该领取只写入短期消费租约，不改变 RESERVED 状态，也不会触发交易所请求。
     */
    public boolean claimReservedManualClose(QuantExecutionRecord record, String claimToken,
                                            LocalDateTime now, LocalDateTime claimUntil) {
        if (record == null || record.getId() == null || record.getCredentialId() == null
            || record.getStrategyId() == null || record.getStrategyInstanceId() == null
            || record.getSymbol() == null || record.getPositionId() == null
            || record.getPositionCycleKey() == null || record.getTargetQuantity() == null
            || record.getIdempotencyKey() == null || record.getClientOrderId() == null
            || !"CLOSE".equalsIgnoreCase(record.getOperationType())
            || !"RESERVED".equalsIgnoreCase(record.getExecutionStatus())
            || claimToken == null || claimToken.isBlank()
            || now == null || claimUntil == null || !claimUntil.isAfter(now)) {
            return false;
        }
        if (mapper.claimReservedManualClose(record.getId(), record.getCredentialId(), record.getStrategyId(),
            record.getStrategyInstanceId(), record.getSymbol(), record.getPositionId(), record.getPositionCycleKey(),
            record.getTargetQuantity(), record.getIdempotencyKey(), record.getClientOrderId(),
            claimToken, now, claimUntil) != 1) {
            return false;
        }
        record.setClaimToken(claimToken);
        record.setClaimUntil(claimUntil);
        return true;
    }

    /** Release only the still-owned, unsent CLOSE claim; preserve its immutable reservation. */
    /** Strong read-only proof for a legacy local hard-stop reservation: no matching ticket, pre-dispatch intent or order. */
    public boolean provesNeverSentClose(QuantExecutionRecord record, String claimToken) {
        return record != null && record.getId() != null && claimToken != null
            && Long.valueOf(1L).equals(mapper.countProvenUnsentClose(record, claimToken, LocalDateTime.now(ZoneOffset.UTC)));
    }

    public boolean releaseReservedManualCloseClaim(QuantExecutionRecord record, String claimToken) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (record == null || record.getId() == null || record.getCredentialId() == null
            || record.getStrategyId() == null || record.getStrategyInstanceId() == null
            || record.getSymbol() == null || record.getPositionId() == null
            || record.getPositionCycleKey() == null || record.getTargetQuantity() == null
            || record.getIdempotencyKey() == null || record.getClientOrderId() == null
            || !"CLOSE".equalsIgnoreCase(record.getOperationType())
            || !"RESERVED".equalsIgnoreCase(record.getExecutionStatus())
            || record.getExchangeOrderId() != null
            || record.getExchangeOrderStatus() != null && !record.getExchangeOrderStatus().isBlank()
            || claimToken == null || !claimToken.equals(record.getClaimToken())
            || record.getClaimUntil() == null || !record.getClaimUntil().isAfter(now)) {
            return false;
        }
        if (mapper.releaseReservedManualCloseClaim(record.getId(), record.getCredentialId(), record.getStrategyId(),
            record.getStrategyInstanceId(), record.getSymbol(), record.getPositionId(), record.getPositionCycleKey(),
            record.getTargetQuantity(), record.getIdempotencyKey(), record.getClientOrderId(), claimToken, now) != 1) {
            return false;
        }
        record.setClaimToken(null);
        record.setClaimUntil(null);
        record.setUpdatedAt(now);
        return true;
    }

    /**
     * 在外部派发边界之前终止当前领取者持有的 RESERVED 命令。
     * RESERVED 尚未进入任何交易所副作用，CAS 成功后才允许 Runtime 清除对应 pending。
     */
    public boolean failReservedManualClose(QuantExecutionRecord record, String claimToken, String message) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (record == null || record.getId() == null || record.getCredentialId() == null
            || record.getStrategyId() == null || record.getStrategyInstanceId() == null
            || record.getSymbol() == null || record.getPositionId() == null
            || record.getPositionCycleKey() == null || record.getTargetQuantity() == null
            || record.getIdempotencyKey() == null || record.getClientOrderId() == null
            || !"CLOSE".equalsIgnoreCase(record.getOperationType())
            || !"RESERVED".equalsIgnoreCase(record.getExecutionStatus())
            || claimToken == null || !claimToken.equals(record.getClaimToken())
            || record.getClaimUntil() == null || !record.getClaimUntil().isAfter(now)) {
            return false;
        }
        String reason = message == null || message.isBlank() ? "人工平仓派发前核验失败，命令未发送" : message;
        if (mapper.failReservedManualClose(record.getId(), record.getCredentialId(), record.getStrategyId(),
            record.getStrategyInstanceId(), record.getSymbol(), record.getPositionId(), record.getPositionCycleKey(),
            record.getTargetQuantity(), record.getIdempotencyKey(), record.getClientOrderId(), claimToken, reason, now) != 1) {
            return false;
        }
        record.setExecutionStatus("FAILED");
        record.setErrorMessage(reason);
        record.setClaimToken(null);
        record.setClaimUntil(null);
        record.setUpdatedAt(now);
        return true;
    }

    /**
     * 保护子订单已核实成交时，终止尚未派发且无有效领取者的本地平仓预留。
     * 不处理 PENDING/UNKNOWN 或仍被消费线程持有的 RESERVED，避免覆盖在途交易所请求。
     */
    public boolean failReservedManualCloseAfterProtectionFill(QuantExecutionRecord record, String message) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (record == null || record.getId() == null || record.getCredentialId() == null
            || record.getStrategyId() == null || record.getStrategyInstanceId() == null
            || record.getSymbol() == null || record.getPositionId() == null
            || record.getPositionCycleKey() == null || record.getTargetQuantity() == null
            || record.getIdempotencyKey() == null || record.getClientOrderId() == null
            || !"CLOSE".equalsIgnoreCase(record.getOperationType())
            || !"RESERVED".equalsIgnoreCase(record.getExecutionStatus())
            || record.getExchangeOrderId() != null
            || record.getExchangeOrderStatus() != null && !record.getExchangeOrderStatus().isBlank()
            || record.getClaimToken() != null
                && (record.getClaimUntil() == null || record.getClaimUntil().isAfter(now))) {
            return false;
        }
        String reason = message == null || message.isBlank()
            ? "保护子订单已确认成交，未发送的本地平仓预留已终止" : message;
        if (mapper.failReservedManualCloseAfterProtectionFill(record.getId(), record.getCredentialId(),
            record.getStrategyId(), record.getStrategyInstanceId(), record.getSymbol(), record.getPositionId(),
            record.getPositionCycleKey(), record.getTargetQuantity(), record.getIdempotencyKey(),
            record.getClientOrderId(), reason, now) != 1) {
            return false;
        }
        record.setExecutionStatus("FAILED");
        record.setErrorMessage(reason);
        record.setClaimToken(null);
        record.setClaimUntil(null);
        record.setUpdatedAt(now);
        return true;
    }

    /**
     * 在首次外部派发之前，将已领取的策略人工平仓命令原子升级为 PENDING。
     * 只有 claim token 仍有效且完整命令上下文完全匹配时，才允许进入订单恢复生命周期。
     */
    public boolean promoteReservedManualClose(QuantExecutionRecord record, String claimToken, LocalDateTime now) {
        if (record == null || record.getId() == null || record.getCredentialId() == null
            || record.getStrategyId() == null || record.getStrategyInstanceId() == null
            || record.getSymbol() == null || record.getPositionId() == null
            || record.getPositionCycleKey() == null || record.getTargetQuantity() == null
            || record.getIdempotencyKey() == null || record.getClientOrderId() == null
            || !"CLOSE".equalsIgnoreCase(record.getOperationType())
            || !"RESERVED".equalsIgnoreCase(record.getExecutionStatus())
            || claimToken == null || claimToken.isBlank()
            || !claimToken.equals(record.getClaimToken()) || now == null
            || record.getClaimUntil() == null || !record.getClaimUntil().isAfter(now)) {
            return false;
        }
        if (mapper.promoteReservedManualClose(record.getId(), record.getCredentialId(), record.getStrategyId(),
            record.getStrategyInstanceId(), record.getSymbol(), record.getPositionId(), record.getPositionCycleKey(),
            record.getTargetQuantity(), record.getIdempotencyKey(), record.getClientOrderId(), claimToken, now) != 1) {
            return false;
        }
        record.setExecutionStatus("PENDING");
        record.setClaimToken(null);
        record.setClaimUntil(null);
        record.setUpdatedAt(now);
        return true;
    }

    /**
     * 把执行记录更新为已确认并保存交易所订单状态。
     */
    /** PAPER 平仓在确认前原子保存本地成交价格；PAPER 不存在交易所订单号。 */
    public void acceptedPaperClose(QuantExecutionRecord entity, java.math.BigDecimal closePrice) {
        acceptedPaperClose(entity, closePrice, null, entity == null ? null : entity.getTargetQuantity());
    }

    public void acceptedPaperClose(QuantExecutionRecord entity, java.math.BigDecimal closePrice, Long positionId,
                                   java.math.BigDecimal targetQuantity) {
        if (entity == null || entity.getId() == null || !"CLOSE".equalsIgnoreCase(entity.getOperationType())
            || closePrice == null || closePrice.signum() <= 0 || targetQuantity == null || targetQuantity.signum() <= 0
            || (entity.getStrategyInstanceId() == null && positionId == null)) {
            throw new IllegalArgumentException("PAPER 平仓成交事实或持仓上下文无效");
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (mapper.markPaperCloseAccepted(entity.getId(), entity.getCredentialId(), entity.getIdempotencyKey(),
            positionId, targetQuantity, closePrice, now) != 1) {
            throw new IllegalStateException("PAPER 平仓成交价格和持仓上下文未能与确认状态原子持久化，禁止继续结算");
        }
        entity.setPaperClosePrice(closePrice);
        if (positionId != null) entity.setPositionId(positionId);
        entity.setTargetQuantity(targetQuantity);
        entity.setExecutionStatus("CONFIRMED");
        entity.setExchangeOrderStatus("FILLED");
        entity.setUpdatedAt(now);
    }

    public void accepted(QuantExecutionRecord entity, Long exchangeOrderId, String exchangeStatus) {
        String status = exchangeStatus == null ? "ACCEPTED" : exchangeStatus;
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (mapper.markAccepted(entity.getId(), exchangeOrderId, status, now) != 1) {
            // Binance has already returned an order result. A failed durable transition
            // must stop the caller before it can acknowledge/release the dispatch guard.
            throw new IllegalStateException("交易所已返回订单结果，但执行幂等记录未能可靠确认；保留派发阻断并等待恢复");
        }
        entity.setExchangeOrderId(exchangeOrderId);
        entity.setExecutionStatus("CONFIRMED");
        entity.setExchangeOrderStatus(status);
        if (hasVerifiedAbsencePending(entity)) {
            entity.setErrorMessage(null);
        }
        entity.setUpdatedAt(now);
    }

    /**
     * 记录一次执行恢复尝试。重试计数不修改 updatedAt，后者用于记录首次完整未执行核验时间。
     */
    public void markRecoveryAttempt(QuantExecutionRecord entity) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (mapper.recordRecoveryAttempt(entity.getId(), now) == 1) {
            entity.setRecoveryAttempts((entity.getRecoveryAttempts() == null ? 0 : entity.getRecoveryAttempts()) + 1);
            entity.setLastRecoveryAt(now);
        }
    }

    /**
     * 跨节点领取 PAPER 平仓恢复任务。领取租约一分钟，进程崩溃后允许其他节点接管。
     */
    public boolean claimPaperCloseRecovery(QuantExecutionRecord entity) {
        if (entity == null || entity.getId() == null
            || !"CLOSE".equalsIgnoreCase(entity.getOperationType())
            || !"CONFIRMED".equalsIgnoreCase(entity.getExecutionStatus())
            || Boolean.TRUE.equals(entity.getPaperSettled())) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (mapper.claimPaperCloseRecovery(entity.getId(), now, now.minusMinutes(1)) != 1) {
            return false;
        }
        entity.setRecoveryAttempts((entity.getRecoveryAttempts() == null ? 0 : entity.getRecoveryAttempts()) + 1);
        entity.setLastRecoveryAt(now);
        return true;
    }

    public boolean hasVerifiedAbsencePending(QuantExecutionRecord entity) {
        return entity.getErrorMessage() != null && entity.getErrorMessage().startsWith(VERIFIED_ABSENCE_PREFIX);
    }

    public boolean hasVerifiedAbsenceMatured(QuantExecutionRecord entity, LocalDateTime now) {
        return hasVerifiedAbsencePending(entity) && entity.getUpdatedAt() != null
            && !entity.getUpdatedAt().isAfter(now.minusMinutes(1));
    }

    /**
     * OPEN 必须经过两次相隔至少一分钟的完整交易所核验，才允许 UNKNOWN 转为 FAILED。
     */
    public boolean recordVerifiedAbsence(QuantExecutionRecord entity, String message, LocalDateTime now) {
        String reason = message == null ? "交易所完整核验确认 OPEN 订单不存在" : message;
        if (hasVerifiedAbsenceMatured(entity, now)) {
            if (mapper.markNotExecutedAfterVerifiedAbsence(entity.getId(), entity.getCredentialId(), entity.getSymbol(),
                entity.getIdempotencyKey(), entity.getClientOrderId(), reason, now) == 1) {
                entity.setExecutionStatus("FAILED");
                entity.setErrorMessage(reason);
                entity.setUpdatedAt(now);
                return true;
            }
            QuantExecutionRecord latest = mapper.selectById(entity.getId());
            if (latest != null) {
                entity.setExecutionStatus(latest.getExecutionStatus());
                entity.setErrorMessage(latest.getErrorMessage());
                entity.setUpdatedAt(latest.getUpdatedAt());
                return "FAILED".equalsIgnoreCase(latest.getExecutionStatus());
            }
            return false;
        }
        if (mapper.recordVerifiedAbsence(entity.getId(), entity.getCredentialId(), entity.getSymbol(),
            entity.getIdempotencyKey(), entity.getClientOrderId(), VERIFIED_ABSENCE_PREFIX + reason, now) == 1) {
            entity.setExecutionStatus("UNKNOWN");
            entity.setErrorMessage(VERIFIED_ABSENCE_PREFIX + reason);
            entity.setUpdatedAt(now);
        }
        return false;
    }

    /**
     * 把未触达交易所的执行记录标记为失败。
     */
    public void failed(QuantExecutionRecord entity, String message) {
        String reason = message == null ? "未知执行异常" : message;
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (mapper.markFailedBeforeSend(entity.getId(), reason, now) == 1) {
            entity.setExecutionStatus("FAILED");
            entity.setErrorMessage(reason);
            entity.setUpdatedAt(now);
        }
    }

    /**
     * 把已触达交易所但响应未知的执行记录标记为 UNKNOWN。
     */
    public void markUnknown(QuantExecutionRecord entity, String message) {
        String reason = message == null ? "无法确认交易所订单事实" : message;
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (mapper.markUnknownIfUnresolved(entity.getId(), reason, now) == 1) {
            entity.setExecutionStatus("UNKNOWN");
            entity.setErrorMessage(reason);
            entity.setUpdatedAt(now);
        }
    }

    public static boolean requiresProtectionRecheck(QuantExecutionRecord record) {
        return record != null && "CLOSE".equals(record.getOperationType()) && "FAILED".equals(record.getExecutionStatus())
            && record.getErrorMessage() != null && record.getErrorMessage().startsWith(CLOSE_PROTECTION_RECHECK_PREFIX);
    }

    /**
     * 判断 CLOSE 执行记录是否已经通过双重完整核验确认未执行。
     */
    public boolean hasVerifiedCloseAbsence(QuantExecutionRecord entity) {
        return entity != null
            && "CLOSE".equalsIgnoreCase(entity.getOperationType())
            && "FAILED".equalsIgnoreCase(entity.getExecutionStatus())
            && entity.getErrorMessage() != null
            && entity.getErrorMessage().startsWith(VERIFIED_CLOSE_ABSENCE_PREFIX);
    }

    /**
     * CLOSE 只有在精确订单、活动订单、历史订单、成交历史和持仓事实均完整核验后，
     * 才允许 UNKNOWN 经两次相隔至少一分钟的核验转为 FAILED。
     */
    public boolean recordVerifiedCloseAbsence(QuantExecutionRecord entity, String message, LocalDateTime now) {
        if (entity == null || !"CLOSE".equalsIgnoreCase(entity.getOperationType())
            || entity.getId() == null || entity.getCredentialId() == null
            || entity.getStrategyInstanceId() == null || entity.getSymbol() == null
            || entity.getIdempotencyKey() == null || entity.getClientOrderId() == null
            || entity.getExchangeOrderId() != null
            || entity.getExchangeOrderStatus() != null && !entity.getExchangeOrderStatus().isBlank()) {
            return false;
        }
        if (hasVerifiedCloseAbsence(entity)) {
            return true;
        }
        if (!"UNKNOWN".equalsIgnoreCase(entity.getExecutionStatus())) {
            return false;
        }
        String detail = message == null ? "完整交易所核验确认 CLOSE 请求未产生任何成交" : message;
        String verifiedMessage = VERIFIED_CLOSE_ABSENCE_PREFIX + detail;
        if (hasVerifiedAbsenceMatured(entity, now)) {
            if (mapper.markCloseNotExecutedAfterVerifiedAbsence(entity.getId(), entity.getCredentialId(),
                entity.getStrategyInstanceId(), entity.getSymbol(), entity.getIdempotencyKey(),
                entity.getClientOrderId(), verifiedMessage, now) == 1) {
                entity.setExecutionStatus("FAILED");
                entity.setErrorMessage(verifiedMessage);
                entity.setUpdatedAt(now);
                return true;
            }
            QuantExecutionRecord latest = mapper.selectById(entity.getId());
            if (latest != null) {
                entity.setExecutionStatus(latest.getExecutionStatus());
                entity.setErrorMessage(latest.getErrorMessage());
                entity.setUpdatedAt(latest.getUpdatedAt());
                return hasVerifiedCloseAbsence(entity);
            }
            return false;
        }
        if (!hasVerifiedAbsencePending(entity)
            && mapper.recordVerifiedCloseAbsence(entity.getId(), entity.getCredentialId(),
                entity.getStrategyInstanceId(), entity.getSymbol(), entity.getIdempotencyKey(),
                entity.getClientOrderId(), VERIFIED_ABSENCE_PREFIX + detail, now) == 1) {
            entity.setExecutionStatus("UNKNOWN");
            entity.setErrorMessage(VERIFIED_ABSENCE_PREFIX + detail);
            entity.setUpdatedAt(now);
        }
        return false;
    }

    /**
     * 把经过事实核实的执行记录标记为 RECOVERED。
     */
    public void markRecovered(QuantExecutionRecord entity, Long exchangeOrderId, String exchangeStatus) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (mapper.markRecoveredAfterFact(entity.getId(), exchangeOrderId, exchangeStatus, now) != 1) {
            // Never let a caller treat a non-persisted recovery fact as durable
            // and release the account-symbol dispatch guard.
            throw new IllegalStateException("已核实交易所订单，但执行恢复事实未能持久化；保留派发阻断");
        }
        entity.setExchangeOrderId(exchangeOrderId);
        entity.setExecutionStatus("RECOVERED");
        if (exchangeStatus != null) {
            entity.setExchangeOrderStatus(exchangeStatus);
        }
        if (hasVerifiedAbsencePending(entity)) {
            entity.setErrorMessage(null);
        }
        entity.setUpdatedAt(now);
    }
}
