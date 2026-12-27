package org.dromara.quant.protection;

/**
 * 保护单派发或成交事实尚未完成核验时的安全阻断异常。
 *
 * <p>调用方必须保留保护恢复门禁，不得将该状态当成普通交易失败后重发订单。</p>
 */
public class ProtectionExecutionPendingException extends IllegalStateException {

    private final long confirmedFirstProfitTriggerMillis;

    public ProtectionExecutionPendingException() {
        this("保护单执行事实尚未确认，等待恢复核验", 0L);
    }

    public ProtectionExecutionPendingException(String message) {
        this(message, 0L);
    }

    public ProtectionExecutionPendingException(String message, long confirmedFirstProfitTriggerMillis) {
        super(message);
        this.confirmedFirstProfitTriggerMillis = confirmedFirstProfitTriggerMillis;
    }

    /** Normal settlement has a short grace period only for a verified native fill with a valid trigger timestamp. */
    public boolean isRecentConfirmedFirstProfit(long nowMillis) {
        return confirmedFirstProfitTriggerMillis > 0 && nowMillis >= confirmedFirstProfitTriggerMillis
            && nowMillis - confirmedFirstProfitTriggerMillis < 15_000L;
    }
}
