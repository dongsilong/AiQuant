package org.dromara.quant.execution;

/**
 * 策略人工平仓预留结果；RESERVED 仅表示命令已持久化，尚未代表成交。
 */
public record StrategyManualCloseReservationResult(Long executionRecordId, String status) {
}
