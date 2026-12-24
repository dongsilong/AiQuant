package org.dromara.quant.account.domain.vo;

import lombok.Data;

import java.math.BigDecimal;

/** Read-only projection of one linked strategy cycle and its confirmed ladder order. */
@Data
public class TerminalPositionLadderFacts {
    private Long positionId;
    private String cycleKey;
    private String symbol;
    private String direction;
    private String pluginCode;
    private String strategyParamsSnapshot;
    private BigDecimal entryPrice;
    private BigDecimal quantity;
    private BigDecimal maximumReturnRate;
    private BigDecimal favorablePrice;
    private Integer frozenLeverage;
    private Integer highestStep;
    private Integer confirmedStep;
    private BigDecimal triggerPrice;
}
