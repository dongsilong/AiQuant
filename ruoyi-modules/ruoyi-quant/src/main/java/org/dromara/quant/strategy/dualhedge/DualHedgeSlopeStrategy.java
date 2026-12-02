package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.strategy.*;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.strategy.dualhedge.DualHedgeRuntimePort;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 双开斜率策略插件入口。
 *
 * <p>该插件只声明策略身份、参数和独立运行时生命周期；双腿信号及资源由
 * 双开策略运行端口管理，不进入公共单持仓决策链。
 */
@Component
@RequiredArgsConstructor
public class DualHedgeSlopeStrategy implements StrategyRuntimeExtension {
    public static final String CODE = DualHedgeSlopeSignalEvaluator.CODE;
    public static final String VERSION = "1.0";

    private final DualHedgeRuntimePort runtimePort;

    @Override
    public StrategyDescriptor descriptor() {
        return new StrategyDescriptor(CODE, VERSION, "双开斜率对敲策略",
            Map.of(
                "entryAngleDegrees", DualHedgeSlopeSignalEvaluator.DEFAULT_ENTRY_ANGLE_DEGREES,
                "marginRatio", DualHedgeSlopeSignalEvaluator.DEFAULT_MARGIN_RATIO
            ));
    }

    @Override
    public List<StrategyParameterDescriptor> parameterDescriptors() {
        return List.of(
            new StrategyParameterDescriptor("entryAngleDegrees", "开仓斜率角度", "number",
                DualHedgeSlopeSignalEvaluator.DEFAULT_ENTRY_ANGLE_DEGREES, false,
                BigDecimal.ZERO, BigDecimal.valueOf(90), true, true, List.of(),
                "使用当前15分钟K线实时价格与上一根已收盘15分钟K线开盘价计算斜率；绝对角度严格大于该阈值时同时开多、开空。"),
            new StrategyParameterDescriptor("marginRatio", "每条腿保证金比例", "number",
                DualHedgeSlopeSignalEvaluator.DEFAULT_MARGIN_RATIO, false,
                BigDecimal.ZERO, BigDecimal.ONE, true, true, List.of(),
                "每条腿使用开仓前账户总权益的该比例作为保证金基数。")
        );
    }

    @Override
    public void validateConfig(Map<String, Object> params) {
        DualHedgeSlopeSignalEvaluator.entryAngleDegrees(params);
        DualHedgeSlopeSignalEvaluator.marginRatio(params);
    }

    /**
     * 双开信号由独立 Runtime 按 15m 已收盘 K 线计算，此处不产生单方向信号。
     */
    @Override
    public Optional<EntrySignal> evaluateEntry(StrategyContext context) {
        return Optional.empty();
    }

    /**
     * 双开退出与双腿协调不属于公共单持仓退出链。
     */
    @Override
    public List<ExitSignal> evaluateExit(StrategyContext context) {
        return List.of();
    }

    @Override
    public boolean ensureRuntime(QuantStrategyInstance instance, QuantStrategy strategy, Map<String, Object> params) {
        return runtimePort.ensureRuntime(instance, strategy, params);
    }

    @Override
    public boolean hasUnresolvedRuntimeState(Long strategyId) {
        return runtimePort.hasUnresolvedRuntimeState(strategyId);
    }

    @Override
    public void stopInstance(Long instanceId) {
        runtimePort.stopInstance(instanceId);
    }

    @Override
    public void stopAll() {
        runtimePort.stopAll();
    }

    @Override
    public void invalidateCredential(Long credentialId) {
        runtimePort.invalidateCredential(credentialId);
    }

    @Override
    public void disableCredential(Long credentialId) {
        runtimePort.disableCredential(credentialId);
    }

    @Override
    public void setStrategySymbolRuntimeEnabled(Long strategySymbolId, boolean enabled) {
        runtimePort.setStrategySymbolRuntimeEnabled(strategySymbolId, enabled);
    }

    @Override
    public void retainOnly(java.util.Set<Long> activeInstanceIds) {
        runtimePort.retainOnly(activeInstanceIds);
    }

    @Override
    public void refreshCredentialVersions() {
        runtimePort.refreshCredentialVersions();
    }

    @Override
    public void renewActiveRuntimeLeases() {
        runtimePort.renewActiveRuntimeLeases();
    }
}
