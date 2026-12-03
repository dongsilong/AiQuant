package org.dromara.quant.protection;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.strategy.domain.QuantStrategy;

/**
 * 策略专属保护成交核验扩展；公共保护单服务只负责发现并调用，不识别具体策略。
 */
public interface StrategyProtectionExecutionVerifier {
    boolean supports(QuantStrategy strategy);

    void verifyProtectionChildExecution(Long credentialId, ExchangeGateway.Credential credential,
                                        QuantStrategy strategy, QuantProtectionOrder protection,
                                        ExchangeGateway.OrderSnapshot child);
}
