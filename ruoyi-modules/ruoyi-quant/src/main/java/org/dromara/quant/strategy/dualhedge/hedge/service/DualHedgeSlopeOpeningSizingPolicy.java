package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.strategy.dualhedge.DualHedgeSlopeSignalEvaluator;
import org.dromara.quant.strategy.spi.StrategyOpeningSizingPolicy;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * dual_hedge_slope 的权益基准双腿开仓数量计算规则。
 */
@Component
public class DualHedgeSlopeOpeningSizingPolicy implements StrategyOpeningSizingPolicy {
    private static final int SNAPSHOT_SCALE = 16;

    @Override
    public String strategyCode() {
        return DualHedgeSlopeSignalEvaluator.CODE;
    }

    @Override
    public SizingResult calculate(SizingInput input) {
        if (!input.hedgeMode()) {
            throw new IllegalArgumentException("双向策略要求账户已启用 Hedge Mode");
        }
        requirePositive(input.equityBalance(), "账户总权益");
        requirePositive(input.price(), "标记价格");
        if (input.leverage() < 1 || input.rule() == null
            || input.rule().marketStepSize() == null || input.rule().marketStepSize().signum() <= 0
            || input.rule().minNotional() == null || input.rule().minNotional().signum() <= 0) {
            throw new IllegalArgumentException("双向策略杠杆或市价交易规则无效");
        }
        BigDecimal marginRatio = DualHedgeSlopeSignalEvaluator.marginRatio(input.params());
        BigDecimal equity = input.equityBalance().setScale(SNAPSHOT_SCALE, RoundingMode.HALF_UP);
        BigDecimal marginPerLeg = equity.multiply(marginRatio).setScale(SNAPSHOT_SCALE, RoundingMode.HALF_UP);
        BigDecimal notionalPerLeg = marginPerLeg.multiply(BigDecimal.valueOf(input.leverage()))
            .setScale(SNAPSHOT_SCALE, RoundingMode.HALF_UP);
        BigDecimal step = input.rule().marketStepSize();
        BigDecimal quantity = notionalPerLeg.divide(input.price().multiply(step), 0, RoundingMode.DOWN)
            .multiply(step);
        if (quantity.signum() <= 0
            || input.rule().marketMinQuantity() != null && input.rule().marketMinQuantity().signum() > 0
                && quantity.compareTo(input.rule().marketMinQuantity()) < 0
            || input.rule().marketMaxQuantity() != null && input.rule().marketMaxQuantity().signum() > 0
                && quantity.compareTo(input.rule().marketMaxQuantity()) > 0
            || quantity.multiply(input.price()).compareTo(input.rule().minNotional()) < 0) {
            throw new IllegalArgumentException("双向策略每条腿按市价数量步进规范化后不满足交易所数量或最小名义金额规则");
        }
        BigDecimal reservedMarginPerLeg = notionalPerLeg.divide(BigDecimal.valueOf(input.leverage()), SNAPSHOT_SCALE, RoundingMode.UP);
        return new SizingResult(quantity, reservedMarginPerLeg.multiply(BigDecimal.valueOf(2)));
    }

    private static void requirePositive(BigDecimal value, String name) {
        if (value == null || value.signum() <= 0) {
            throw new IllegalArgumentException(name + "必须大于零");
        }
    }
}
