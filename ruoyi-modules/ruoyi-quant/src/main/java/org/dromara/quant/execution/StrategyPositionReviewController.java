package org.dromara.quant.execution;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.stp.StpUtil;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.domain.R;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Privileged two-person review API. It records evidence and decisions only;
 * there is intentionally no endpoint to clear position recovery gates.
 */
@RequiredArgsConstructor
@RestController
@RequestMapping("/quant/infrastructure/position-review")
public class StrategyPositionReviewController {
    private final StrategyPositionReviewService reviews;

    private static long actor() {
        return StpUtil.getLoginIdAsLong();
    }

    private static long parseId(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("编号必须为正整数文本");
        }
        return Long.parseLong(value);
    }

    @PostMapping("/request")
    @SaCheckPermission("quant:position:review:request")
    public R<CreatedCase> request(@RequestBody RequestCase body) {
        Long tradeId = body.exchangeTradeId() == null ? null : parseId(body.exchangeTradeId());
        Long orderId = body.exchangeOrderId() == null ? null : parseId(body.exchangeOrderId());
        long id = reviews.request(parseId(body.credentialId()), parseId(body.instanceId()),
            parseId(body.positionId()), body.positionCycleKey(), body.symbol(), body.reviewType(),
            tradeId, orderId, actor(), body.evidenceSha256(), body.detailSha256());
        return R.ok(new CreatedCase(Long.toString(id)));
    }

    @PostMapping("/approve")
    @SaCheckPermission("quant:position:review:approve")
    public R<Void> approve(@RequestBody Decision body) {
        reviews.approve(parseId(body.caseId()), actor(), body.evidenceSha256(), body.detailSha256());
        return R.ok();
    }

    @PostMapping("/reject")
    @SaCheckPermission("quant:position:review:approve")
    public R<Void> reject(@RequestBody Decision body) {
        reviews.reject(parseId(body.caseId()), actor(), body.evidenceSha256(), body.detailSha256());
        return R.ok();
    }

    @GetMapping("/{caseId}")
    @SaCheckPermission("quant:position:review:approve")
    public R<StrategyPositionReviewService.CaseDetails> findCase(@PathVariable String caseId) {
        StpUtil.checkLogin();
        return R.ok(reviews.findCase(parseId(caseId), actor()));
    }

    @GetMapping("/{caseId}/audit")
    @SaCheckPermission("quant:position:review:audit")
    public R<List<StrategyPositionReviewService.AuditEvent>> audit(@PathVariable String caseId) {
        StpUtil.checkLogin();
        return R.ok(reviews.audit(parseId(caseId), actor()));
    }

    public record RequestCase(String credentialId, String instanceId, String positionId,
                              String positionCycleKey, String symbol, String reviewType,
                              String exchangeTradeId, String exchangeOrderId,
                              String evidenceSha256, String detailSha256) {
    }

    public record Decision(String caseId, String evidenceSha256, String detailSha256) {
    }

    public record CreatedCase(String caseId) {
    }
}
