package org.dromara.quant.execution.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 跨实例幂等执行记录：执行状态与交易所订单状态严格分离。
 */
@Data
@TableName("quant_execution_record")
public class QuantExecutionRecord {
    /**
     * 主键。
     */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    /**
     * 交易凭证主键。
     */
    private Long credentialId;
    /**
     * 策略定义主键；为空表示非策略来源。
     */
    private Long strategyId;
    /**
     * 策略运行实例主键；为空表示非策略来源。
     */
    private Long strategyInstanceId;
    /**
     * 执行操作类型，例如 OPEN、CLOSE、CANCEL。
     */
    private String operationType;
    /**
     * 交易对，例如 BTCUSDT。
     */
    private String symbol;
    /**
     * 执行幂等键，用于阻止重复交易请求。
     */
    private String idempotencyKey;
    /**
     * 客户端订单号。
     */
    private String clientOrderId;
    /**
     * 策略定向平仓所对应的本地持仓 ID；账户级人工操作为空。
     */
    private Long positionId;
    /**
     * 策略定向平仓所对应的持仓周期键。
     */
    private String positionCycleKey;
    /**
     * 策略定向人工平仓的目标数量。
     */
    private java.math.BigDecimal targetQuantity;

    // Opt-in notification facts: exact SELECT * of the execution record reads these; ordinary queries need not.
    @com.baomidou.mybatisplus.annotation.TableField(select = false)
    private java.math.BigDecimal closeTriggerMarkPrice;
    @com.baomidou.mybatisplus.annotation.TableField(select = false)
    private Long closeTriggerAtEpochMs;
    @com.baomidou.mybatisplus.annotation.TableField(select = false)
    private Integer closeTriggerLeverage;
    @com.baomidou.mybatisplus.annotation.TableField(select = false)
    private java.math.BigDecimal closeTriggerReturnRate;
    @com.baomidou.mybatisplus.annotation.TableField(select = false)
    private String closeTriggerSource;
    /**
     * 发起人工策略平仓的登录用户 ID。
     */
    private Long requestedBy;
    /**
     * RESERVED 人工平仓命令的短期消费租约令牌；不代表已向交易所派发。
     */
    private String claimToken;
    /**
     * RESERVED 人工平仓命令的消费租约截止时间（UTC）。
     */
    private LocalDateTime claimUntil;
    /**
     * 交易所订单主键。
     */
    private Long exchangeOrderId;
    /**
     * RESERVED/PENDING/CONFIRMED/UNKNOWN/FAILED/RECOVERED
     */
    private String executionStatus;
    /**
     * NEW/PARTIALLY_FILLED/FILLED/CANCELED/EXPIRED/REJECTED 等交易所订单状态。
     */
    private String exchangeOrderStatus;
    /**
     * 执行失败或未知状态的错误信息。
     */
    private String errorMessage;
    /**
     * 创建时间。
     */
    private LocalDateTime createdAt;
    /**
     * 恢复尝试次数。
     */
    private Integer recoveryAttempts;
    /**
     * 最近一次恢复检查时间。
     */
    private LocalDateTime lastRecoveryAt;
    /**
     * PAPER 执行是否已完成成交结算或失败退款。
     */
    private Boolean paperSettled;
    /** PAPER 开仓实际成交数量。 */
    private java.math.BigDecimal paperOpenQuantity;
    /** PAPER 开仓实际成交价格。 */
    private java.math.BigDecimal paperOpenPrice;
    /** PAPER 开仓持仓方向。 */
    private String paperOpenDirection;
    /** PAPER 开仓实际杠杆。 */
    private Integer paperOpenLeverage;
    /** PAPER 开仓结算时间（UTC）。 */
    private LocalDateTime paperOpenTime;
    /**
     * PAPER 平仓实际结算数量；历史未记录事实的执行为空。
     */
    private java.math.BigDecimal paperClosedQuantity;
    /**
     * PAPER 平仓实际结算价格。
     */
    private java.math.BigDecimal paperClosePrice;
    /**
     * PAPER 平仓实际已实现盈亏。
     */
    private java.math.BigDecimal paperRealizedPnl;
    /**
     * PAPER 平仓结算时间（UTC）。
     */
    private LocalDateTime paperCloseTime;
    /**
     * 最后更新时间。
     */
    private LocalDateTime updatedAt;
}
