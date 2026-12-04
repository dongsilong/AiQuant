package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.exchange.TradingSymbolValidator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * 数据库幂等执行记录服务。
 */
@Service
public class ExecutionRecordService {
    private static final String VERIFIED_ABSENCE_PREFIX = "VERIFIED_ABSENCE_PENDING:";
    private static final String VERIFIED_CLOSE_ABSENCE_PREFIX = "VERIFIED_CLOSE_ABSENCE:";

    /**
     * 当前领域 Mapper。
     */
    private final QuantExecutionRecordMapper mapper;
    private final TransactionTemplate transaction;

    @Autowired
    public ExecutionRecordService(QuantExecutionRecordMapper mapper, PlatformTransactionManager manager) {
        this.mapper = mapper;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction.setTimeout(5);
    }

    /**
     * 兼容不涉及 OPEN 派发的轻量单测构造；生产环境使用注入事务管理器的构造器。
     */
    public ExecutionRecordService(QuantExecutionRecordMapper mapper) {
        this.mapper = mapper;
        this.transaction = null;
    }

    /**
     * 查询符合条件的记录。
     */
    public QuantExecutionRecord find(Long credentialId, String idempotencyKey) {
        return mapper.selectOne(new LambdaQueryWrapper<QuantExecutionRecord>().eq(QuantExecutionRecord::getCredentialId, credentialId).eq(QuantExecutionRecord::getIdempotencyKey
            , idempotencyKey));
    }

    /**
     * 在账户行锁内确认 OPEN 幂等记录尚未被任何执行线程创建。
     * OPEN 执行记录必须先于交易所请求提交；该检查与 tryCreatePending 使用同一账户行锁，
     * 因此返回 true 时可证明本次幂等键尚未进入统一执行服务的交易所派发阶段。
     */
    public boolean confirmOpenNotReserved(Long credentialId, String idempotencyKey) {
        if (credentialId == null || credentialId <= 0 || idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("确认未派发需要有效账户和开仓幂等键");
        }
        if (transaction == null) {
            throw new IllegalStateException("确认 OPEN 未派发必须使用账户锁事务");
        }
        Boolean absent = transaction.execute(status -> {
            if (mapper.lockCredential(credentialId) == null) {
                return false;
            }
            return find(credentialId, idempotencyKey) == null;
        });
        return Boolean.TRUE.equals(absent);
    }

    /**
     * 策略删除/升级前检查是否仍有未完成的交易所执行事实。
     */
    public boolean hasUnresolvedForStrategy(Long strategyId) {
        if (strategyId == null) {
            return false;
        }
        Long count = mapper.selectCount(new LambdaQueryWrapper<QuantExecutionRecord>()
            .eq(QuantExecutionRecord::getStrategyId, strategyId)
            .and(status -> status.in(QuantExecutionRecord::getExecutionStatus, "PENDING", "DISPATCHING", "UNKNOWN", "CONFIRMED", "ACCEPTED", "PARTIALLY_FILLED", "OPEN")
                .or(recovered -> recovered.eq(QuantExecutionRecord::getExecutionStatus, "RECOVERED")
                    .and(order -> order.isNull(QuantExecutionRecord::getExchangeOrderStatus)
                        .or().notIn(QuantExecutionRecord::getExchangeOrderStatus,
                            "FILLED", "CANCELED", "REJECTED", "EXPIRED", "EXPIRED_IN_MATCH")))));
        return count != null && count > 0;
    }

    /**
     * 通过精确交易所订单身份查找原始策略执行记录，用于迁移前 TESTNET 成交来源重建。
     */
    public QuantExecutionRecord findStrategyExecutionByExchangeOrderId(Long credentialId, String symbol, Long exchangeOrderId) {
        if (credentialId == null || credentialId <= 0 || symbol == null || symbol.isBlank()
            || exchangeOrderId == null || exchangeOrderId <= 0) {
            throw new IllegalArgumentException("Invalid strategy execution lookup identity");
        }
        String normalizedSymbol = TradingSymbolValidator.normalize(symbol);
        return mapper.selectOne(new LambdaQueryWrapper<QuantExecutionRecord>()
            .eq(QuantExecutionRecord::getCredentialId, credentialId)
            .eq(QuantExecutionRecord::getSymbol, normalizedSymbol)
            .eq(QuantExecutionRecord::getExchangeOrderId, exchangeOrderId)
            .isNotNull(QuantExecutionRecord::getStrategyId)
            .isNotNull(QuantExecutionRecord::getStrategyInstanceId)
            .in(QuantExecutionRecord::getOperationType, "OPEN", "CLOSE")
            .in(QuantExecutionRecord::getExecutionStatus, "CONFIRMED", "RECOVERED"));
    }

    /**
     * 尝试创建待执行幂等记录；唯一键冲突时返回空。
     */
    public QuantExecutionRecord tryCreatePending(Long credentialId, Long strategyId, Long strategyInstanceId, String operationType, String symbol, String idempotencyKey,
                                                 String clientOrderId) {
        return tryCreatePending(credentialId, strategyId, strategyInstanceId, operationType, symbol, idempotencyKey, clientOrderId, null);
    }

    public QuantExecutionRecord tryCreatePending(Long credentialId, Long strategyId, Long strategyInstanceId, String operationType, String symbol, String idempotencyKey,
                                                 String clientOrderId, String runMode) {
        QuantExecutionRecord entity = new QuantExecutionRecord();
        entity.setCredentialId(credentialId);
        entity.setStrategyId(strategyId);
        entity.setStrategyInstanceId(strategyInstanceId);
        entity.setOperationType(operationType);
        entity.setRunMode(runMode);
        entity.setSymbol(symbol);
        entity.setIdempotencyKey(idempotencyKey);
        entity.setClientOrderId(clientOrderId == null || clientOrderId.isBlank() ? idempotencyKey : clientOrderId);
        entity.setExecutionStatus("PENDING");
        entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        entity.setRecoveryAttempts(0);
        entity.setPaperSettled(false);
        entity.setUpdatedAt(entity.getCreatedAt());
        try {
            if ("OPEN".equalsIgnoreCase(operationType)) {
                if (transaction == null) {
                    throw new IllegalStateException("OPEN 执行记录创建必须使用账户锁事务");
                }
                return transaction.execute(status -> {
                    if (mapper.lockCredential(credentialId) == null) {
                        throw new IllegalStateException("开仓账户不存在，拒绝创建执行记录");
                    }
                    // Capacity is revalidated and reserved by UnifiedTradeExecutionService
                    // before any exchange request. This record is created first so that
                    // releaseNotDispatched cannot win after the execution claim.
                    mapper.insert(entity);
                    return entity;
                });
            }
            mapper.insert(entity);
            return entity;
        } catch (DuplicateKeyException ex) {
            return null;
        }
    }

    /**
     * PAPER 没有交易所订单 ID；本地订单账本持久化后，使用独立状态迁移完成结算。
     */
    public void paperSettled(QuantExecutionRecord entity) {
        if (entity == null || entity.getId() == null || !"PAPER".equalsIgnoreCase(entity.getRunMode())
            || !"OPEN".equalsIgnoreCase(entity.getOperationType())) {
            throw new IllegalArgumentException("仅允许结算有效的 PAPER 开仓执行记录");
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (mapper.markPaperSettled(entity.getId(), now) != 1) {
            throw new IllegalStateException("PAPER 本地订单账本已写入，但执行结算状态未能持久化；等待恢复");
        }
        entity.setExecutionStatus("CONFIRMED");
        entity.setExchangeOrderStatus("FILLED");
        entity.setPaperSettled(true);
        entity.setUpdatedAt(now);
    }

    /**
     * 把执行记录更新为已确认并保存交易所订单状态。
     */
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
        failedAndConfirm(entity, message);
    }

    /**
     * 标记未触达交易所的执行失败，并确认失败状态已持久化。
     */
    public boolean failedAndConfirm(QuantExecutionRecord entity, String message) {
        if (entity == null || entity.getId() == null) {
            return false;
        }
        String reason = message == null ? "未知执行异常" : message;
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (mapper.markFailedBeforeSend(entity.getId(), reason, now) == 1) {
            entity.setExecutionStatus("FAILED");
            entity.setErrorMessage(reason);
            entity.setUpdatedAt(now);
            return true;
        }
        QuantExecutionRecord latest = mapper.selectById(entity.getId());
        if (latest == null) {
            return false;
        }
        entity.setExecutionStatus(latest.getExecutionStatus());
        entity.setErrorMessage(latest.getErrorMessage());
        entity.setUpdatedAt(latest.getUpdatedAt());
        return "FAILED".equalsIgnoreCase(latest.getExecutionStatus());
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
