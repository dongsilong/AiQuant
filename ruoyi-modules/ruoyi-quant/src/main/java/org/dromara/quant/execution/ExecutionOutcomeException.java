package org.dromara.quant.execution;

/**
 * 策略开仓执行阶段结果。NOT_SENT 仅表示已能证明本次订单请求未发送；
 * UNKNOWN 表示幂等预留或交易所事实尚不能确认，必须阻断重派。
 */
public final class ExecutionOutcomeException extends IllegalStateException {
    public enum Outcome {
        NOT_SENT,
        UNKNOWN
    }

    public enum Stage {
        APPLICATION_PREFLIGHT,
        IDEMPOTENCY_RESERVATION,
        EXECUTION_PRE_DISPATCH,
        EXCHANGE_REQUEST,
        POST_ACCEPTANCE
    }

    private final Outcome outcome;
    private final Stage stage;

    private ExecutionOutcomeException(Outcome outcome, Stage stage, Throwable cause) {
        super("订单执行结果分类 outcome=" + outcome + " stage=" + stage
            + " causeType=" + (cause == null ? "UNKNOWN" : cause.getClass().getSimpleName()), cause);
        this.outcome = outcome;
        this.stage = stage;
    }

    public static ExecutionOutcomeException notSent(Stage stage, Throwable cause) {
        return new ExecutionOutcomeException(Outcome.NOT_SENT, stage, cause);
    }

    public static ExecutionOutcomeException unknown(Stage stage, Throwable cause) {
        return new ExecutionOutcomeException(Outcome.UNKNOWN, stage, cause);
    }

    public Outcome outcome() {
        return outcome;
    }

    public Stage stage() {
        return stage;
    }
}
