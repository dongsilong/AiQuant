package org.dromara.quant.strategy.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 策略在账户 + 交易对上的运行实例。
 */
@Data
@TableName("quant_strategy_instance")
public class QuantStrategyInstance {
    /**
     * 主键。
     */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    /**
     * 策略定义主键；为空表示非策略来源。
     */
    private Long strategyId;
    /**
     * 策略交易对配置主键。
     */
    private Long strategySymbolId;
    /**
     * 交易凭证主键。
     */
    private Long credentialId;
    /**
     * 当前状态。
     */
    private String status;
    /**
     * 最近一次产生策略信号的时间。
     */
    private LocalDateTime lastSignalAt;
    /**
     * 最近一次运行错误信息。
     */
    private String lastError;
    /**
     * 策略成交投影已连续处理到的最后成交时间（UTC）。
     */
    private LocalDateTime fillProjectionTradeTime;
    /**
     * 同一成交时间边界下已处理的最后交易所成交 ID。
     */
    private Long fillProjectionTradeId;
    /**
     * 策略成交投影状态：PENDING/READY/BLOCKED/REBUILDING。
     */
    private String fillProjectionStatus;
    /**
     * 实例创建时间（UTC）；旧实例为空时不得推测历史采集起点。
     */
    private LocalDateTime createdAt;
    /**
     * 最近一次完整成交历史已核验覆盖到的固定上界（UTC）。
     */
    private LocalDateTime fillProjectionVerifiedThrough;
}
