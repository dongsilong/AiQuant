package org.dromara.quant.strategy.dualhedge.hedge.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 双向策略开仓轮次事实。LONG/SHORT 两腿的执行进度以本记录为协调依据。
 */
@Data
@TableName("quant_strategy_hedge_round")
public class QuantStrategyHedgeRound {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private String hedgeRoundKey;
    private Long strategyId;
    private Long instanceId;
    private Long credentialId;
    private String symbol;
    private LocalDateTime entryKlineOpenTime;
    private Integer signalAttempt;
    private LocalDateTime expiryRecheckAfterUtc;
    private String status;
    private BigDecimal entryAngleDegrees;
    private BigDecimal entryEquitySnapshot;
    private BigDecimal marginRatio;
    private Integer leverage;
    private BigDecimal targetMarginPerLeg;
    private BigDecimal targetNotionalPerLeg;
    private String strategyParamsSnapshot;
    private String longLegStatus;
    private String shortLegStatus;
    private String longIdempotencyKey;
    private String shortIdempotencyKey;
    private String longClientOrderId;
    private String shortClientOrderId;
    private Long longOrderId;
    private Long shortOrderId;
    private Long longPositionId;
    private Long shortPositionId;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private Integer version;
    private BigDecimal referencePrice;
    private LocalDateTime signalEventTime;
}
