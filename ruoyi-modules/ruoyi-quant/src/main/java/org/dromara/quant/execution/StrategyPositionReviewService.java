package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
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
    private final TransactionTemplate tx;

    public StrategyPositionReviewService(StrategyPositionReviewMapper mapper, PlatformTransactionManager manager) {
        this.mapper = Objects.requireNonNull(mapper);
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

    public long request(long credentialId, long instanceId, long positionId, String cycleKey, String symbol,
                        String reviewType, Long tradeId, Long orderId, long requesterId,
                        String evidenceHash, String detailHash) {
        validateActor(requesterId);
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
                reviewType, tradeId, orderId, requesterId, evidence, detail) != 1) {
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
        tx.executeWithoutResult(status -> {
            int changed = approve ? mapper.approve(caseId, actorId, evidence) : mapper.reject(caseId, actorId, evidence);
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

    public List<AuditEvent> audit(long caseId) {
        if (caseId <= 0) {
            throw new IllegalArgumentException("持仓核实工单编号无效");
        }
        return mapper.listAudit(caseId).stream().map(row -> new AuditEvent(
            value(row, "audit_id"), value(row, "case_id"), value(row, "actor_id"),
            value(row, "action"), value(row, "evidence_sha256"), value(row, "detail_sha256"),
            value(row, "created_at"))).toList();
    }

    private static String value(Map<String, Object> row, String key) {
        Object raw = row.get(key);
        return raw == null ? null : raw.toString();
    }

    public record AuditEvent(String auditId, String caseId, String actorId, String action,
                             String evidenceSha256, String detailSha256, String createdAt) {
    }
}
