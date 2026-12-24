package org.dromara.quant.decision;

import java.math.BigDecimal;

/**
 * 决策日志使用的纯格式化与安全原因工具，不依赖异步日志服务实现。
 */
public final class TradeDecisionLogSupport {

    private TradeDecisionLogSupport() {
    }

    /**
     * 将异常归纳为安全原因，避免泄露请求或认证信息。
     */
    public static String safeReason(RuntimeException ex) {
        if (ex instanceof org.dromara.common.core.exception.ServiceException
            || ex instanceof org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException
            || ex instanceof org.dromara.quant.risk.LiveTradingGate.LiveTradingBlockedException
            || ex instanceof IllegalArgumentException
            || ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException) {
            String reason = ex.getMessage();
            if (reason != null) {
                if (java.util.regex.Pattern.compile(
                    "(?i)(authorization|api[-_]?key|secret|token|signature)\\s*[:=]").matcher(reason).find()) {
                    return "执行异常（敏感请求内容已隐藏）：" + ex.getClass().getSimpleName();
                }
                return reason.substring(0, Math.min(1500, reason.length()));
            }
        }
        return "执行异常：" + ex.getClass().getSimpleName();
    }

    /**
     * 在开平仓原因中补充计划数量和按参考价格估算的名义金额。
     */
    public static String withPlannedQuantityAndNotional(
        String reason, String operation, BigDecimal quantity, BigDecimal referencePrice) {
        if (quantity == null || quantity.signum() <= 0) {
            return reason;
        }
        String action = "OPEN".equals(operation) ? "开仓" : "平仓";
        StringBuilder details = new StringBuilder(reason == null || reason.isBlank() ? "交易执行" : reason)
            .append("；计划").append(action).append("数量=").append(format(quantity));
        if (referencePrice != null && referencePrice.signum() > 0) {
            details.append("；按参考价估算名义金额=").append(format(quantity.multiply(referencePrice))).append(" USDT");
        }
        return details.toString();
    }

    private static String format(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
