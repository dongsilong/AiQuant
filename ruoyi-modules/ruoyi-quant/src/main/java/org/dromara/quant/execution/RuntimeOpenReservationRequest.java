package org.dromara.quant.execution;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Runtime 批量开仓容量预留请求；不包含具体策略类型或策略规则。
 */
public record RuntimeOpenReservationRequest(Long credentialId, Long strategyId, Long strategyInstanceId,
                                            String symbol, String side, String positionSide,
                                            BigDecimal quantity, BigDecimal referencePrice, int leverage,
                                            String marginMode, String idempotencyKey, Instant eventTime,
                                            Long credentialRuntimeVersion, String positionCycleKey) {
}
