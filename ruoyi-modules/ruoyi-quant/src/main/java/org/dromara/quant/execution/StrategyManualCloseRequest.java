package org.dromara.quant.execution;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 策略实例定向人工平仓请求。
 * 账户、策略和交易对身份均由服务端根据 instanceId 解析。
 */
@Data
public class StrategyManualCloseRequest {
    @NotNull
    private Long instanceId;

    @NotNull
    @DecimalMin("0.00000001")
    private BigDecimal quantity;

    @NotBlank
    private String idempotencyKey;
}
