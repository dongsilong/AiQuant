package org.dromara.quant.strategy.domain;

import java.util.List;

/**
 * 策略交易对添加前的只读准入请求。
 */
public record StrategySymbolAdmissionRequest(List<Long> credentialIds, List<QuantStrategySymbol> items) {
}
