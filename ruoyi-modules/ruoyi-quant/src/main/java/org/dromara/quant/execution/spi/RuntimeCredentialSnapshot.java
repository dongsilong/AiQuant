package org.dromara.quant.execution.spi;

/**
 * 策略运行时可见的非敏感凭证快照。
 *
 * <p>不包含 API Key、Secret、签名配置或交易所凭证对象；所有需要密钥的操作必须回到公共执行服务。</p>
 */
public record RuntimeCredentialSnapshot(
    Long credentialId,
    String runMode,
    String status,
    Long credentialRuntimeVersion
) {
}
