package org.dromara.quant.strategy;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 策略插件边界：只负责信号计算，不负责账户、订单、数据库和交易所调用。
 */
public interface StrategyPlugin {
    /**
     * 返回当前策略插件的编码、版本和展示名称。
     */
    StrategyDescriptor descriptor();

    /**
     * 校验策略参数是否合法；不合法时抛出参数异常。
     */
    void validateConfig(Map<String, Object> params);

    /**
     * 根据当前市场上下文计算是否产生开仓信号。
     */
    Optional<EntrySignal> evaluateEntry(StrategyContext context);

    /**
     * 根据当前市场上下文计算是否产生开仓信号。
     */
    default Optional<EntrySignal> evaluateEntry(StrategyContext context, Map<String, Object> params) {
        return evaluateEntry(context);
    }

    /** 当前策略是否提供斜率遥测数据。 */
    default boolean supportsSlopeTelemetry() { return false; }

    /** 计算本轮策略斜率；不提供斜率遥测的策略返回 null。 */
    default StrategySlopeEvaluation evaluateSlope(StrategyContext context, Map<String, Object> params) { return null; }

    /**
     * 声明策略启动时需要预热的参考 K 线回看根数；不依赖历史参考 K 线的策略返回 0。
     */
    default int referenceKlineLookbackBars(Map<String, Object> params) {
        return 0;
    }

    /**
     * 声明策略评估所需的附加行情数据；无需附加数据的插件保持默认实现。
     */
    default StrategyMarketDataRequirement marketDataRequirement(Map<String, Object> params) {
        return StrategyMarketDataRequirement.NONE;
    }

    /**
     * 当前参数是否要求附加行情数据参与开仓判断。
     */
    default boolean requiresEntryMarketData(Map<String, Object> params) {
        return false;
    }

    /**
     * 使用 Runtime 在本轮决策中捕获的附加行情快照计算开仓信号。
     */
    default Optional<EntrySignal> evaluateEntry(StrategyContext context, Map<String, Object> params,
                                                  StrategyMarketDataSnapshot marketData) {
        return evaluateEntry(context, params);
    }

    /**
     * 根据当前持仓和实时价格计算退出信号。
     */
    List<ExitSignal> evaluateExit(StrategyContext context);

    /**
     * 根据当前持仓和实时价格计算退出信号。
     */
    default List<ExitSignal> evaluateExit(StrategyContext context, Map<String, Object> params) {
        return evaluateExit(context);
    }

    /**
     * 当前策略是否要求持久化完整的冻结保护事实；默认策略不依赖策略专属冻结字段。
     */
    default boolean requiresFrozenProtectionFacts() { return false; }

    /**
     * 根据初始成交数量计算策略专属首次止盈目标数量；无首次止盈的策略返回 null。
     */
    default java.math.BigDecimal initialTakeProfitTargetQuantity(java.math.BigDecimal initialPositionQty,
                                                                  Map<String, Object> params) {
        return null;
    }

    /** 创建新持仓周期时由策略生成需要冻结的参数快照。 */
    default Map<String, Object> snapshotPositionParams(Map<String, Object> params) {
        return new java.util.LinkedHashMap<>(params);
    }

    /** 恢复缺少冻结快照的历史持仓时，由策略清理仅适用于新周期的参数。 */
    default Map<String, Object> legacyPositionParams(Map<String, Object> params) {
        return new java.util.LinkedHashMap<>(params);
    }

    /** 返回冻结保护规则版本；null 表示历史默认规则。 */
    default Integer protectionPolicyVersion(Map<String, Object> params) { return null; }

    /** 返回新周期冻结的策略硬止损比例；null 表示使用 Runtime 通用硬止损配置。 */
    default java.math.BigDecimal frozenStopLossRatio(Map<String, Object> params) { return null; }

    /** 开仓前是否必须完成交易所遗留保护单清理证明。 */
    default boolean requiresEntryProtectionCleanup() { return false; }

    /** 确认开仓后是否立即执行一次本地退出评估。 */
    default boolean evaluateExitAfterOpen() { return false; }

    /** 当前策略是否维护单调递增的持仓保护阶梯。 */
    default boolean supportsStepProtection(Map<String, Object> params) { return false; }

    /** 根据持仓极值计算已达到的保护阶梯；默认策略不使用阶梯止盈。 */
    default int reachedProtectionStep(StrategyContext context, Map<String, Object> params) { return 0; }

    /** 计算用于持仓表现展示的最高有利杠杆回报率；不支持时返回 null。 */
    default java.math.BigDecimal positionPerformanceReturnRate(String direction, java.math.BigDecimal favorablePrice,
                                                                java.math.BigDecimal entryPrice, int leverage) {
        return null;
    }

    /** 是否启用与历史策略周期兼容的统一保护规则。 */
    default boolean usesUnifiedProtection(Map<String, Object> params) { return false; }

    /** 保护条件单是否使用 MARK_PRICE 口径；默认使用 CONTRACT_PRICE。 */
    default boolean usesMarkPriceProtection(Map<String, Object> params) { return false; }

    /** 按策略保护口径计算止损触发价格。 */
    default java.math.BigDecimal protectionPrice(java.math.BigDecimal entryPrice, String direction,
                                                  java.math.BigDecimal returnRate, int leverage,
                                                  Map<String, Object> params) {
        java.math.BigDecimal priceRate = returnRate.divide(java.math.BigDecimal.valueOf(Math.max(1, leverage)), 12,
            java.math.RoundingMode.HALF_UP);
        return "SHORT".equalsIgnoreCase(direction)
            ? entryPrice.multiply(java.math.BigDecimal.ONE.subtract(priceRate))
            : entryPrice.multiply(java.math.BigDecimal.ONE.add(priceRate));
    }

    /** 交易对绑定止损是否由策略保护规则额外提供。 */
    default boolean supportsSymbolStopLossProtection(Map<String, Object> params) { return false; }

    /** 将策略保护意图映射为本地退出类型。 */
    default String protectionExitType(String protectionType) { return protectionType + "_LOSS"; }

    /** 当前保护意图是否代表首次止盈；默认不改变首次止盈持久化状态。 */
    default boolean isFirstTakeProfitProtection(ProtectionSignal signal) { return false; }

    /**
     * 交易所侧保护意图；默认无保护单，由 Runtime 统一同步。
     */
    default List<ProtectionSignal> evaluateProtection(StrategyContext context, Map<String, Object> params) {
        return List.of();
    }

}
