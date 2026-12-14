package org.dromara.quant.protection;

/**
 * 保护单派发或成交事实尚未完成核验时的安全阻断异常。
 *
 * <p>调用方必须保留保护恢复门禁，不得将该状态当成普通交易失败后重发订单。</p>
 */
public class ProtectionExecutionPendingException extends IllegalStateException {

    public ProtectionExecutionPendingException() {
        super("保护单执行事实尚未确认，等待恢复核验");
    }

    public ProtectionExecutionPendingException(String message) {
        super(message);
    }
}
