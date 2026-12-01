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

    /**
     * 按 CONTRACT_PRICE 口径反算目标杠杆回报率对应的价格。
     */
    public static BigDecimal priceForReturn(BigDecimal entryPrice, String direction,
                                            BigDecimal returnRate, int leverage) {
        BigDecimal priceRate = returnRate.divide(BigDecimal.valueOf(Math.max(1, leverage)), 12, RoundingMode.HALF_UP);
        return "SHORT".equalsIgnoreCase(direction)
            ? entryPrice.multiply(BigDecimal.ONE.subtract(priceRate))
            : entryPrice.multiply(BigDecimal.ONE.add(priceRate));
    }

    /**
     * 按 MARK_PRICE ROI 口径反算目标回报率对应的价格，保持与交易所条件单一致。
     */
    public static BigDecimal priceForMarkReturn(BigDecimal entryPrice, String direction,
                                                BigDecimal returnRate, int leverage) {
        if (entryPrice == null || entryPrice.signum() <= 0 || returnRate == null) {
            throw new IllegalArgumentException("MARK_PRICE 回报率换算缺少有效开仓价或目标回报率");
        }
        BigDecimal priceRate = returnRate.divide(BigDecimal.valueOf(Math.max(1, leverage)), 16, RoundingMode.HALF_UP);
        BigDecimal denominator = "SHORT".equalsIgnoreCase(direction)
            ? BigDecimal.ONE.add(priceRate) : BigDecimal.ONE.subtract(priceRate);
        if (denominator.signum() <= 0) {
            throw new IllegalArgumentException("MARK_PRICE 回报率目标超出可换算价格范围");
        }
        return entryPrice.divide(denominator, 16, RoundingMode.HALF_UP);
    }
}
