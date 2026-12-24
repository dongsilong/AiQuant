package org.dromara.quant.exchange;

/**
 * 公共交易组件内部使用的凭证访问端口。
 *
 * <p>仅向执行、保护等公共基础服务提供已校验的交易所凭证，不属于策略 SPI；
 * 具体策略不得依赖该接口或接触其返回的密钥材料。</p>
 */
public interface ExchangeCredentialAccess {

    ExchangeGateway.Credential requireExchangeCredential(Long credentialId);
}
