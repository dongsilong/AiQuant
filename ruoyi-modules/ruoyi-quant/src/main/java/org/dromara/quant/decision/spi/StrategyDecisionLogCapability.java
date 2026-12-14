package org.dromara.quant.decision.spi;

import org.dromara.quant.decision.DecisionLogEvent;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.protection.domain.QuantProtectionOrder;

/**
 * 开平仓和保护生命周期可复用的决策日志能力。
 *
 * <p>调用方提交已形成的业务事实；日志队列、批量落库和故障隔离由公共日志服务负责。</p>
 */
public interface StrategyDecisionLogCapability {

    void record(DecisionLogEvent event);

    void order(Long credentialId, ExchangeGateway.OrderSnapshot order);

    void protection(Long credentialId, QuantProtectionOrder local, ExchangeGateway.ProtectionOrderSnapshot actual);
}
