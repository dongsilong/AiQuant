package org.dromara.quant.execution;

/**
 * 统一交易执行端口，手工交易和策略交易都必须通过此接口。
 */
public interface TradeExecutionPort {
    /**
     * 执行统一开仓流程，并通过执行记录保证幂等。
     */
    ExecutionResult open(OpenPositionCommand command);

    /**
     * 执行减仓或全平流程。
     */
    ExecutionResult close(ClosePositionCommand command);

    /**
     * 消费已经由策略事务领取的 OPEN RESERVED 记录；不得创建新的 PENDING 幂等记录。
     */
    ExecutionResult openReserved(OpenPositionCommand command, org.dromara.quant.execution.domain.QuantExecutionRecord reservation, String claimToken);

    /** 消费双向策略同一事务共同预留容量的单腿命令。 */
    ExecutionResult openPreapprovedHedgeLeg(OpenPositionCommand command,
        org.dromara.quant.execution.domain.QuantExecutionRecord reservation, String claimToken,
        String siblingIdempotencyKey);

    /**
     * 执行撤单流程。
     */
    ExecutionResult cancel(CancelOrderCommand command);
}
