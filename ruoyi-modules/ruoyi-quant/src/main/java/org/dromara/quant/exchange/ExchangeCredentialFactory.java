package org.dromara.quant.exchange;

import org.dromara.quant.credential.domain.QuantCredential;

/**
 * 把数据库凭证实体映射为交易所网关内部凭证模型。
 *
 * <p>仅用于公共运行时和交易所适配层；策略契约只暴露非敏感凭证快照。</p>
 */
public final class ExchangeCredentialFactory {

    private ExchangeCredentialFactory() {
    }

    public static ExchangeGateway.Credential from(QuantCredential credential) {
        return new ExchangeGateway.Credential(
            credential.getApiKey(), credential.getSecretKey(),
            credential.getSignatureType(), credential.getRunMode());
    }
}
