package org.dromara.quant.execution;

/**
 * 策略人工平仓预留事务提交后的消费通知。
 */
public record StrategyManualCloseReservedEvent(Long executionRecordId) {
}
