package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.strategy.EntrySignal;
import org.dromara.quant.strategy.ExitSignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.spi.StrategyRuntimeExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 双向策略专属插件契约。
 *
 * <p>双向策略必须由独立 Runtime 扩展接管，开仓决策通过双向信号表达，
 * 不允许退化为公共单持仓 Runtime 的单方向 EntrySignal。</p>
 */
public interface DualHedgeStrategyPlugin extends StrategyRuntimeExtension {

    /**
     * 双向策略必须在首次接管前核对双腿持仓、未结束轮次和未决执行事实。
     * 不提供默认放行实现，避免双向插件绕过恢复准入。
     */
    @Override
    Optional<StrategyRuntimeExtension.RuntimeAdmission> inspectRuntimeAdmission(Long instanceId, boolean tradingAllowed);


    /**
     * 基于同一份实时行情快照计算双腿开仓信号。
     */
    Optional<DualHedgeSlopeSignalEvaluator.LiveEvaluation> evaluateDualEntry(
        String interval, Instant klineOpenTime, BigDecimal currentPrice,
        BigDecimal referenceOpenPrice, Map<String, Object> params);

    /**
     * 基于统一的不可变行情快照计算双腿信号，禁止调用方分别为两腿读取行情。
     */
    default Optional<DualHedgeSlopeSignalEvaluator.LiveEvaluation> evaluateDualEntry(
        DualHedgeSlopeSignalEvaluator.MarketSnapshot snapshot, Map<String, Object> params) {
        return DualHedgeSlopeSignalEvaluator.evaluateLive(snapshot, params);
    }

    /**
     * 双向插件不得进入公共单方向开仓路径。
     */
    @Override
    default Optional<EntrySignal> evaluateEntry(StrategyContext context) {
        throw new UnsupportedOperationException("双向策略必须通过 evaluateDualEntry 计算双腿开仓信号");
    }

    /**
     * 双向插件不得进入公共单方向开仓路径。
     */
    @Override
    default Optional<EntrySignal> evaluateEntry(StrategyContext context, Map<String, Object> params) {
        throw new UnsupportedOperationException("双向策略必须通过 evaluateDualEntry 计算双腿开仓信号");
    }

    /**
     * 双向策略退出由独立 Runtime 按 LONG/SHORT 腿分别管理。
     */
    @Override
    default List<ExitSignal> evaluateExit(StrategyContext context) {
        throw new UnsupportedOperationException("双向策略退出必须由独立 Runtime 按腿处理");
    }

    /**
     * 双向策略退出由独立 Runtime 按 LONG/SHORT 腿分别管理。
     */
    @Override
    default List<ExitSignal> evaluateExit(StrategyContext context, Map<String, Object> params) {
        throw new UnsupportedOperationException("双向策略退出必须由独立 Runtime 按腿处理");
    }
}
