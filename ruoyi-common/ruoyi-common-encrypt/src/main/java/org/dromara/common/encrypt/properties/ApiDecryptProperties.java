package org.dromara.common.encrypt.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * api解密属性配置类
 *
 * @author wdhcr
 */
@Data
@ConfigurationProperties(prefix = "api-decrypt")
public class ApiDecryptProperties {

    /**
     * 加密开关
     */
    private Boolean enabled;

    /**
     * 头部标识
     */
    private String headerFlag = "encrypt-key";

    /**
     * 是否启用响应加密；默认关闭，避免要求浏览器持有 RSA 私钥。
     */
    private boolean responseEnabled = false;

    /**
     * 响应加密公钥，仅 responseEnabled=true 时需要。
     */
    private String publicKey;

    /**
     * 请求解密私钥
     */
    private String privateKey;

}
