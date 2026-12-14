package org.dromara.quant.protection.spi;

import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.domain.QuantProtectionOrder;

import java.math.BigDecimal;

/**
 * 策略可调用的公共持仓保护能力。
 *
 * <p>策略只提供持仓和策略保护参数；保护单身份、创建、撤销、交易所核实和恢复由公共保护服务负责。</p>
 */
public interface StrategyProtectionCapability {

    QuantProtectionOrder ensureMarginHardStop(
        Long credentialId, QuantPosition position, BigDecimal marginLossRatio, boolean live
    );

    boolean isHardStopWorking(Long credentialId, QuantPosition position);

    boolean isSingleHardStopWorking(Long credentialId, QuantPosition position);
}
