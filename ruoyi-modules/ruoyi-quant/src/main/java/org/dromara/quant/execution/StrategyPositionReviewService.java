package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.execution.mapper.StrategyPositionReviewMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Two-person review workflow for unsafe strategy position reconciliation.
 * Approval records a decision only; it never clears a position recovery gate.
 */
@Service
public class StrategyPositionReviewService {
    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");
    private final StrategyPositionReviewMapper mapper;
    private final QuantCredentialMapper credentials;
    private final TransactionTemplate tx;

    public StrategyPositionReviewService(StrategyPositionReviewMapper mapper, QuantCredentialMapper credentials, PlatformTransactionManager manager) {
        this.mapper = Objects.requireNonNull(mapper);
        this.credentials = Objects.requireNonNull(credentials);
        this.tx = new TransactionTemplate(Objects.requireNonNull(manager));
        this.tx.setTimeout(5);
    }

    private static void validateActor(long actorId) {
        if (actorId <= 0) {
            throw new IllegalArgumentException("必须使用已认证的操作人");
        }
    }

    private static String hash(String value) {
        if (value == null || !SHA256.matcher(value).matches()) {
            throw new IllegalArgumentException("必须提供有效的 SHA256 证据摘要");
        }
        return value.toLowerCase(Locale.ROOT);
    }

    private boolean isSuperAdmin(long actorId) {
        return LoginHelper.isSuperAdmin(actorId);
    }

    private void assertCredentialOwner(long credentialId, long actorId) {
        if (isSuperAdmin(actorId)) {
            return;
        }
        QuantCredential credential = credentials.selectById(credentialId);
        if (credential == null || !Objects.equals(credential.getUserId(), actorId)) {
            throw new IllegalStateException("无权访问该交易凭证的持仓核实工单");
        }
    }

    private void assertCaseOwner(long caseId, long actorId) {
        Map<String, Object> row = mapper.findCase(caseId);
        if (row == null || !(row.get("credential_id") instanceof Number credentialId)) {
            throw new IllegalArgumentException("持仓核实工单不存在");
        }
        assertCredentialOwner(credentialId.longValue(), actorId);
    }

    public long request(long credentialId, long instanceId, long positionId, String cycleKey, String symbol,
                        String reviewType, Long tradeId, Long orderId, long requesterId,
                        String evidenceHash, String detailHash) {
        validateActor(requesterId);
        assertCredentialOwner(credentialId, requesterId);
        String evidence = hash(evidenceHash);
        String detail = hash(detailHash);
        if (credentialId <= 0 || instanceId <= 0 || positionId <= 0 || cycleKey == null || cycleKey.isBlank()
            || cycleKey.length() > 36 || symbol == null || !symbol.matches("[A-Za-z0-9]{2,32}")) {
            throw new IllegalArgumentException("持仓核实工单身份信息无效");
        }
        if ("STRATEGY_FILL".equals(reviewType)) {
            if (tradeId == null || tradeId <= 0 || orderId == null || orderId <= 0) {
                throw new IllegalArgumentException("策略成交核实必须绑定真实交易所成交和订单编号");
            }
        } else if ("EXTERNAL_ADJUSTMENT".equals(reviewType)) {
            if (tradeId != null || orderId != null) {
                throw new IllegalArgumentException("外部仓位调整不得绑定虚构的策略成交或订单");
            }
        } else {
            throw new IllegalArgumentException("不支持的持仓核实类型");
        }

        long caseId = IdWorker.getId();
        tx.executeWithoutResult(status -> {
            if (mapper.request(caseId, credentialId, instanceId, positionId, cycleKey, symbol.toUpperCase(Locale.ROOT),
                reviewType, tradeId, orderId, requesterId, evidence, detail, isSuperAdmin(requesterId)) != 1) {
                throw new IllegalStateException("持仓状态、恢复门禁或成交订单证据不匹配，无法创建核实工单");
            }
            append(caseId, requesterId, "REQUEST", evidence, detail);
        });
        return caseId;
    }

    public void approve(long caseId, long reviewerId, String evidenceHash, String detailHash) {
        decide(caseId, reviewerId, evidenceHash, detailHash, true);
    }

    public void reject(long caseId, long reviewerId, String evidenceHash, String detailHash) {
        decide(caseId, reviewerId, evidenceHash, detailHash, false);
    }

    private void decide(long caseId, long actorId, String evidenceHash, String detailHash, boolean approve) {
        if (caseId <= 0) {
            throw new IllegalArgumentException("持仓核实工单编号无效");
        }
        validateActor(actorId);
        String evidence = hash(evidenceHash);
        String detail = hash(detailHash);
        assertCaseOwner(caseId, actorId);
        tx.executeWithoutResult(status -> {
            int changed = approve ? mapper.approve(caseId, actorId, evidence, actorId, isSuperAdmin(actorId))
                : mapper.reject(caseId, actorId, evidence, actorId, isSuperAdmin(actorId));
            if (changed != 1) {
                throw new IllegalStateException("核实工单已变化、操作人不符合双人分离要求或持仓事实已变化");
            }
            append(caseId, actorId, approve ? "APPROVE" : "REJECT", evidence, detail);
        });
    }

    private void append(long caseId, long actorId, String action, String evidence, String detail) {
        if (mapper.appendAudit(IdWorker.getId(), caseId, actorId, action, evidence, detail) != 1) {
            throw new IllegalStateException("持仓核实审计记录写入失败，已回滚工单状态");
        }
    }

    /**
     * Atomically claim an approved or retryable review case. This does not verify fills
     * and must never be interpreted as successful reconciliation.
     */
    public ExecutionClaim claimExecution(long caseId, long actorId, int leaseSeconds, String evidenceHash, String detailHash) {
        if (caseId <= 0 || leaseSeconds < 30 || leaseSeconds > 900) {
            throw new IllegalArgumentException("核实工单编号或执行租约时长无效");
        }
        validateActor(actorId);
        String evidence = hash(evidenceHash);
        String detail = hash(detailHash);
        assertCaseOwner(caseId, actorId);
        String claimToken = java.util.UUID.randomUUID().toString();
        tx.executeWithoutResult(status -> {
            Map<String, Object> current = mapper.findCase(caseId);
            String previousState = current == null ? null : value(current, "state");
            if (!"APPROVED".equals(previousState) && !"EXECUTION_FAILED".equals(previousState)
                && !"EXECUTING".equals(previousState)) {
                throw new IllegalStateException("只有已批准或可恢复的执行工单才能领取");
            }
            if (mapper.claimExecution(caseId, actorId, claimToken, leaseSeconds, actorId, isSuperAdmin(actorId)) != 1) {
                throw new IllegalStateException("工单已被其他执行者领取、租约尚未过期或凭证权限已变化");
            }
            append(caseId, actorId, ("EXECUTION_FAILED".equals(previousState) || "EXECUTING".equals(previousState)) ? "EXECUTION_RETRY" : "EXECUTION_START", evidence, detail);
        });
        return new ExecutionClaim(Long.toString(caseId), claimToken, leaseSeconds);
    }

    /** Persist a failed attempt only while the caller still owns the execution lease. */
    public void failExecution(long caseId, long actorId, String claimToken, String error, String evidenceHash, String detailHash) {
        if (caseId <= 0 || claimToken == null || claimToken.isBlank() || claimToken.length() > 96
            || error == null || error.isBlank()) {
            throw new IllegalArgumentException("执行失败记录缺少有效的工单、领取令牌或错误原因");
        }
        validateActor(actorId);
        String evidence = hash(evidenceHash);
        String detail = hash(detailHash);
        String sanitizedError = error.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
        String safeError = sanitizedError.length() > 500 ? sanitizedError.substring(0, 500) : sanitizedError;
        assertCaseOwner(caseId, actorId);
        tx.executeWithoutResult(status -> {
            if (mapper.failExecution(caseId, claimToken, actorId, safeError, evidence, actorId, isSuperAdmin(actorId)) != 1) {
                throw new IllegalStateException("执行租约已失效，拒绝覆盖其他执行者的结果");
            }
            append(caseId, actorId, "EXECUTION_FAILED", evidence, detail);
        });
    }

    /**
     * Internal finalization only: the database independently requires an ATTRIBUTED
     * journal fact and an exact CLOSE allocation for this case before EXECUTED is set.
     */
    void completeExecution(long caseId, long actorId, String claimToken, String resultHash, String evidenceHash, String detailHash) {
        if (caseId <= 0 || claimToken == null || claimToken.isBlank() || claimToken.length() > 96) {
            throw new IllegalArgumentException("执行成功记录缺少有效的工单或领取令牌");
        }
        validateActor(actorId);
        String result = hash(resultHash);
        String evidence = hash(evidenceHash);
        String detail = hash(detailHash);
        assertCaseOwner(caseId, actorId);
        tx.executeWithoutResult(status -> {
            if (mapper.completeExecution(caseId, claimToken, actorId, result, actorId, isSuperAdmin(actorId)) != 1) {
                throw new IllegalStateException("成交归属、持仓快照或执行租约未通过最终核验，不能完成工单");
            }
            append(caseId, actorId, "EXECUTION_SUCCEEDED", evidence, detail);
        });
    }

    public CaseDetails findCase(long caseId, long actorId) {
        if (caseId <= 0) {
            throw new IllegalArgumentException("持仓核实工单编号无效");
        }
        Map<String, Object> row = mapper.findCase(caseId);
        if (row == null) {
            throw new IllegalArgumentException("持仓核实工单不存在");
        }
        assertCredentialOwner(((Number) row.get("credential_id")).longValue(), actorId);
        return new CaseDetails(value(row, "case_id"), value(row, "credential_id"),
            value(row, "strategy_id"), value(row, "strategy_instance_id"), value(row, "position_id"),
            value(row, "position_cycle_key"), value(row, "symbol"), value(row, "position_side"),
            value(row, "review_type"), value(row, "exchange_trade_id"), value(row, "exchange_order_id"),
            value(row, "position_qty_snapshot"), value(row, "position_updated_at"),
            value(row, "requested_by"), value(row, "reviewed_by"), value(row, "evidence_sha256"),
            value(row, "detail_sha256"), value(row, "review_evidence_sha256"),
            value(row, "state"), value(row, "created_at"), value(row, "reviewed_at"));
    }

    public List<AuditEvent> audit(long caseId, long actorId) {
        if (caseId <= 0) {
            throw new IllegalArgumentException("持仓核实工单编号无效");
        }
        assertCaseOwner(caseId, actorId);
        return mapper.listAudit(caseId).stream().map(row -> new AuditEvent(
            value(row, "audit_id"), value(row, "case_id"), value(row, "actor_id"),
            value(row, "action"), value(row, "evidence_sha256"), value(row, "detail_sha256"),
            value(row, "created_at"))).toList();
    }

    private static String value(Map<String, Object> row, String key) {
        Object raw = row.get(key);
        return raw == null ? null : raw.toString();
    }

    public record ExecutionClaim(String caseId, String claimToken, int leaseSeconds) {
    }

    public record CaseDetails(String caseId, String credentialId, String strategyId, String instanceId,
                              String positionId, String positionCycleKey, String symbol, String positionSide,
                              String reviewType, String exchangeTradeId, String exchangeOrderId,
                              String positionQuantitySnapshot, String positionUpdatedAt, String requestedBy,
                              String reviewedBy, String evidenceSha256, String detailSha256,
                              String reviewEvidenceSha256, String state, String createdAt, String reviewedAt) {
    }

    public record AuditEvent(String auditId, String caseId, String actorId, String action,
                             String evidenceSha256, String detailSha256, String createdAt) {
    }
}
