package org.dromara.quant.execution.spi;


/**
 * 独立策略运行时可使用的账户交易准备能力。
 *
 * <p>策略只依赖该稳定契约，不直接依赖交易执行应用服务实现；凭证校验、交易权限和交易准备
 * 仍由公共交易应用层统一完成。</p>
 */
public interface StrategyRuntimeTradingAccess {

    /** 读取并校验策略运行时使用的交易凭证。 */
    RuntimeCredentialSnapshot requireRuntimeCredential(Long credentialId);

    /** 请求开仓前的公共交易准备；具体交易所校验和安全上下文由公共服务负责。 */
    void prepareOpenForRuntime(Long credentialId, String symbol, int leverage, String marginMode);

    /** 获取已校验的交易准备快照。 */
    RuntimeTradingPreparationSnapshot requireReadyForRuntime(
        Long credentialId, String symbol, int leverage, String marginMode
    );

    /** 核验正在使用的交易准备快照仍然有效。 */
    void requireCurrentPreparationForRuntime(
        Long credentialId, String symbol, RuntimeTradingPreparationSnapshot prepared
    );

    /** 保留实例持有的交易准备资源，防止运行中被其他实例过早回收。 */
    void retainPreparationForRuntime(Long credentialId, String symbol, Object runtimeOwner);

    /** 释放指定实例持有的交易准备资源。 */
    void releasePreparationForRuntime(Long credentialId, String symbol, Object runtimeOwner);
}
