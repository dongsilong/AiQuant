package org.dromara.quant.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 公共价格收益率换算，不包含任何具体策略规则。
 */
public final class LeveragedPriceReturn {
    private LeveragedPriceReturn() {
    }

    /**
     * 按 LONG/SHORT 方向计算价格收益率，并乘以杠杆得到回报率。
     */
    public static BigDecimal leveragedReturn(String direction, BigDecimal currentPrice,
                                             BigDecimal entryPrice, int leverage) {
        BigDecimal delta = "SHORT".equalsIgnoreCase(direction)
            ? entryPrice.subtract(currentPrice) : currentPrice.subtract(entryPrice);
        return delta.divide(entryPrice, 12, RoundingMode.HALF_UP)
            .multiply(BigDecimal.valueOf(Math.max(1, leverage)));
    }
}
