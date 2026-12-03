package org.dromara.quant.strategy;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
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
     * 声明策略参数的展示元数据和输入约束；默认无动态参数表单。
     */
    default List<StrategyParameterDescriptor> parameterDescriptors() {
        return List.of();
    }

    /**
     * 校验策略参数是否合法；不合法时抛出参数异常。
     */
    void validateConfig(Map<String, Object> params);

    /**
     * 声明主行情周期启动时需要加载的历史 K 线数量。
     */
    default int requiredPrimaryMarketHistoryBars(String interval, Map<String, Object> params) {
        return 2;
    }

    /**
     * 声明策略计算是否依赖主行情周期的上一根参考 K 线。
     */
    default boolean requiresPrimaryMarketReference() {
        return false;
    }

    /**
     * 声明策略额外需要订阅的行情周期。公共运行时负责订阅和分发，不识别具体策略类型。
     */
    default List<String> requiredAdditionalMarketIntervals(Map<String, Object> params) {
        return List.of();
    }

    /**
     * 声明开仓决策是否依赖额外行情指标；具体策略负责定义参数语义。
     */
    default boolean requiresEntryMarketData(Map<String, Object> params) {
        return false;
    }

    /**
     * 声明是否提供策略专属行情遥测；遥测内容由插件计算，运行时只负责校验和发布。
     */
    default boolean supportsMarketTelemetry() {
        return false;
    }

    /**
     * 声明开仓前是否必须完成交易所保护单清理证明。
     */
    default boolean requiresEntryProtectionCleanup() {
        return false;
    }

    /**
     * 声明新开仓成交后是否立即执行一次本地保护退出检查。
     */
    default boolean requiresPostOpenLocalProtectionCheck() {
        return false;
    }

    /**
     * 根据当前市场上下文计算通用行情遥测；不支持的策略返回 null。
     */
    default StrategyMarketTelemetry evaluateMarketTelemetry(StrategyContext context, Map<String, Object> params) {
        return null;
    }

    /**
     * 为公共决策日志提供策略专属上下文；公共层只持久化，不解释字段语义。
     */
    default Map<String, Object> decisionContext(StrategyContext context, Map<String, Object> params,
                                                Map<String, Object> marketIndicators) {
        return Map.of();
    }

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

    /**
     * 使用公共运行时校验后的附加行情数据评估开仓。插件负责解释指标及其策略语义。
     */
    default EntryEvaluation evaluateEntry(StrategyContext context, Map<String, Object> params, EntryMarketData marketData) {
        Optional<EntrySignal> signal = evaluateEntry(context, params);
        if (signal.isEmpty()) {
            return EntryEvaluation.noSignal();
        }
        if (requiresEntryMarketData(params) && !marketData.ready()) {
            return EntryEvaluation.waitingMarketData(marketData.unavailableReason());
        }
        return EntryEvaluation.signalReady(signal.get());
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
     * 为新持仓生成不可变语义的策略参数快照。
     */
    default Map<String, Object> freezePositionParams(Map<String, Object> params) {
        return new LinkedHashMap<>(params == null ? Map.of() : params);
    }

    /**
     * 读取未冻结持仓时的当前参数；插件可移除不可信的内部快照字段。
     */
    default Map<String, Object> currentPositionParams(Map<String, Object> params) {
        return new LinkedHashMap<>(params == null ? Map.of() : params);
    }

    /**
     * 判断持仓快照中的策略保护规则版本是否受支持。
     */
    default boolean supportsFrozenPositionParams(Map<String, Object> params) {
        return true;
    }

    /**
     * 返回持仓快照对应的保护规则版本；无专属版本时返回 null。
     */
    default Integer protectionPolicyVersion(Map<String, Object> params) {
        return null;
    }

    /**
     * 返回新持仓需要冻结的策略止损比例；无专属止损比例时返回 null。
     */
    default BigDecimal frozenStopLossRatio(Map<String, Object> params) {
        return null;
    }

    /**
     * 根据冻结保护规则计算硬止损触发价；不支持时返回 null。
     */
    default BigDecimal protectionStopPrice(BigDecimal entryPrice, String direction, BigDecimal stopLossRatio,
        int leverage, Map<String, Object> params) {
        return null;
    }

    /**
     * 声明策略是否维护自己的保护阶梯。
     */
    default boolean supportsProtectionSteps() {
        return false;
    }

    /**
     * 计算当前持仓应达到的保护阶梯；默认保持持久化阶梯不变。
     */
    default int evaluateProtectionStep(StrategyContext context, Map<String, Object> params) {
        return Math.max(0, context == null ? 0 : context.highestStep());
    }

    /**
     * 返回策略使用的最高有利回报率；不使用策略阶梯的插件返回 null。
     */
    default BigDecimal maximumFavorableReturnRate(StrategyContext context, Map<String, Object> params) {
        return null;
    }

    /**
     * 声明阶梯推进后是否需要立即同步交易所保护单。
     */
    default boolean syncProtectionsOnStepAdvance() {
        return false;
    }

    /**
     * 声明策略是否需要冻结首次止盈数量目标。
     */
    default boolean requiresInitialTakeProfitQuantity() {
        return false;
    }

    /**
     * 返回首次止盈占初始仓位的数量比例；不支持首次止盈的策略返回 null。
     */
    default BigDecimal initialTakeProfitQuantityRate(Map<String, Object> params) {
        return null;
    }

    /**
     * 交易所侧保护意图；Runtime 负责挂单、撤单和恢复。
     */
    default List<ProtectionSignal> evaluateProtection(StrategyContext context, Map<String, Object> params) {
        return List.of();
    }

    /**
     * 在策略保护意图基础上合并运行时冻结的硬止损与交易对止损事实。
     */
    default List<ProtectionSignal> evaluateProtection(StrategyContext context, Map<String, Object> params,
        BigDecimal hardStopRatio, BigDecimal frozenHardStopPrice, BigDecimal frozenSymbolStopLossRatio) {
        return evaluateProtection(context, params);
    }

    /**
     * 根据已按交易所规则规范化的保护触发价计算本地退出信号。
     */
    default List<ExitSignal> evaluateProtectionExit(StrategyContext context, Map<String, Object> params,
        List<ProtectionSignal> normalizedSignals) {
        return evaluateExit(context, params);
    }

}
