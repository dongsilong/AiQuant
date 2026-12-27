package org.dromara.quant.decision;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TradeDecisionLogSupportTest {

    @Test
    void safeReasonHidesSensitiveRequestValuesAndPreservesSafeValidationReasons() {
        assertEquals("执行异常（敏感请求内容已隐藏）：IllegalArgumentException",
            TradeDecisionLogSupport.safeReason(new IllegalArgumentException("apiKey=secret-value")));
        assertEquals("数量无效",
            TradeDecisionLogSupport.safeReason(new IllegalArgumentException("数量无效")));
        assertEquals("执行异常：IllegalStateException",
            TradeDecisionLogSupport.safeReason(new IllegalStateException("internal detail")));
    }

    @Test
    void plannedQuantityAndNotionalFormattingPreservesExistingPrecisionRules() {
        assertEquals("斜率触发；计划开仓数量=0.05；按参考价估算名义金额=1000 USDT",
            TradeDecisionLogSupport.withPlannedQuantityAndNotional(
                "斜率触发", "OPEN", new BigDecimal("0.0500"), new BigDecimal("20000.0")));
        assertEquals("保持原始原因",
            TradeDecisionLogSupport.withPlannedQuantityAndNotional(
                "保持原始原因", "CLOSE", BigDecimal.ZERO, new BigDecimal("100")));
    }
}
