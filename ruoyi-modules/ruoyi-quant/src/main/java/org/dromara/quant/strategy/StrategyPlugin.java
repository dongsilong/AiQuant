package org.dromara.quant.strategy;

import java.math.BigDecimal;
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
     * 根据当前市场上下文计算通用行情遥测；不支持的策略返回 null。
     */
    default StrategyMarketTelemetry evaluateMarketTelemetry(StrategyContext context, Map<String, Object> params) {
        return null;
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
