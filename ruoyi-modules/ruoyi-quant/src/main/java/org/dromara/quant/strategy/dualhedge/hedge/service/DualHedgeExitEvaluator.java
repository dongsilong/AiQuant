package org.dromara.quant.strategy.dualhedge.hedge.service;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * 双向策略单腿收益退出规则。收益率单位为保证金 ROI 百分点，由调用方使用同一标记价格快照计算。
 */
public final class DualHedgeExitEvaluator {

    private static final BigDecimal HARD_STOP_ROI = new BigDecimal("-3");
    static final BigDecimal FIRST_TAKE_PROFIT_ROI = new BigDecimal("5");
    private static final BigDecimal TEN = BigDecimal.TEN;

    public enum Action {
        NONE,
        CLOSE_ALL,
        CLOSE_HALF
    }

    public record Decision(Action action, BigDecimal quantity, BigDecimal triggerRoi) {
    }

    public Decision evaluate(BigDecimal currentRoi, BigDecimal maximumRoi,
                             boolean firstTakeProfitTriggered, BigDecimal positionQuantity,
                             BigDecimal normalizedFirstTakeProfitQuantity) {
        Objects.requireNonNull(currentRoi, "当前收益率不能为空");
        Objects.requireNonNull(positionQuantity, "当前持仓数量不能为空");
        if (positionQuantity.signum() <= 0) {
            throw new IllegalArgumentException("双向退出评估的当前持仓数量无效");
        }

        BigDecimal effectiveMaximumRoi = maximumRoi == null || maximumRoi.compareTo(currentRoi) < 0
            ? currentRoi : maximumRoi;

        if (hardStopTriggered(currentRoi)) {
            return new Decision(Action.CLOSE_ALL, positionQuantity, HARD_STOP_ROI);
        }

        if (!firstTakeProfitTriggered && currentRoi.compareTo(FIRST_TAKE_PROFIT_ROI) >= 0) {
            if (normalizedFirstTakeProfitQuantity == null) {
                throw new IllegalArgumentException("首次止盈目标数量尚未初始化");
            }
            if (normalizedFirstTakeProfitQuantity.signum() > 0) {
                if (normalizedFirstTakeProfitQuantity.compareTo(positionQuantity) > 0) {
                    throw new IllegalArgumentException("首次止盈目标数量超过当前持仓数量");
                }
                return new Decision(Action.CLOSE_HALF, normalizedFirstTakeProfitQuantity, FIRST_TAKE_PROFIT_ROI);
            }
        }

        if (firstTakeProfitTriggered && effectiveMaximumRoi.compareTo(FIRST_TAKE_PROFIT_ROI) >= 0) {
            BigDecimal trailingRoi = effectiveMaximumRoi.compareTo(TEN) < 0
                ? FIRST_TAKE_PROFIT_ROI
                : effectiveMaximumRoi.divideToIntegralValue(TEN).multiply(TEN);
            if (currentRoi.compareTo(trailingRoi) <= 0) {
                return new Decision(Action.CLOSE_ALL, positionQuantity, trailingRoi);
            }
        }

        return new Decision(Action.NONE, BigDecimal.ZERO, null);
    }

    public boolean hardStopTriggered(BigDecimal currentRoi) {
        return currentRoi != null && currentRoi.compareTo(HARD_STOP_ROI) <= 0;
    }

    /** 双向策略自己的阶梯编号；不读取其他策略的阶梯状态。ROI 单位为百分比。 */
    public int highestStep(BigDecimal maximumRoi) {
        if (maximumRoi == null || maximumRoi.compareTo(FIRST_TAKE_PROFIT_ROI) < 0) {
            return 0;
        }
        if (maximumRoi.compareTo(TEN) < 0) {
            return 1;
        }
        return maximumRoi.divideToIntegralValue(TEN).add(BigDecimal.ONE)
            .min(BigDecimal.valueOf(Integer.MAX_VALUE)).intValueExact();
    }

    /** 首次减半后使用的双向策略回撤保护 ROI 阈值。 */
    public BigDecimal protectionRoi(BigDecimal maximumRoi, boolean firstTakeProfitTriggered) {
        if (!firstTakeProfitTriggered || maximumRoi == null
            || maximumRoi.compareTo(FIRST_TAKE_PROFIT_ROI) < 0) {
            return null;
        }
        return maximumRoi.compareTo(TEN) < 0
            ? FIRST_TAKE_PROFIT_ROI
            : maximumRoi.divideToIntegralValue(TEN).multiply(TEN);
    }

    /** 将 ROI 阈值换算为该持仓腿的合约价格。 */
    public BigDecimal protectionPrice(String legKey, BigDecimal entryPrice, Integer leverage, BigDecimal roi) {
        if (!"LONG".equals(legKey) && !"SHORT".equals(legKey)
            || entryPrice == null || entryPrice.signum() <= 0 || leverage == null || leverage <= 0 || roi == null) {
            throw new IllegalArgumentException("双向阶梯保护价格参数无效");
        }
        BigDecimal priceChange = roi.divide(BigDecimal.valueOf(100L * leverage), 12, java.math.RoundingMode.HALF_UP);
        BigDecimal denominator = "LONG".equals(legKey) ? BigDecimal.ONE.subtract(priceChange) : BigDecimal.ONE.add(priceChange);
        if (denominator.signum() <= 0) {
            throw new IllegalArgumentException("双向阶梯保护触发价无效");
        }
        return entryPrice.divide(denominator, 12, java.math.RoundingMode.HALF_UP);
    }
}
