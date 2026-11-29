package org.dromara.quant.strategy;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.runtime.DualHedgeRuntimeService;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 双开对敲斜率策略插件。信号运行与双腿交易生命周期由本策略独立运行时负责。
 */
@Component
@RequiredArgsConstructor
public final class DualHedgeSlopeStrategy implements StrategyPlugin, StrategyRuntimeExtension {
    public static final String CODE = DualHedgeSlopeSignalEvaluator.CODE;
    private static final String VERSION = "1.0";

    private final DualHedgeRuntimeService runtimeService;

    @Override
    public StrategyDescriptor descriptor() {
        Map<String, Object> example = new java.util.LinkedHashMap<>();
        example.put("entryAngleDegrees", DualHedgeSlopeSignalEvaluator.DEFAULT_ENTRY_ANGLE_DEGREES);
        example.put("marginRatio", DualHedgeSlopeSignalEvaluator.DEFAULT_MARGIN_RATIO);
        return new StrategyDescriptor(CODE, VERSION, "双开对敲斜率策略", example, parameterDescriptors());
    }

    @Override
    public List<StrategyParameterDescriptor> parameterDescriptors() {
        return List.of(
            new StrategyParameterDescriptor("entryAngleDegrees", "开仓斜率角度", "number",
                DualHedgeSlopeSignalEvaluator.DEFAULT_ENTRY_ANGLE_DEGREES, false,
                BigDecimal.ZERO, BigDecimal.valueOf(90), true, true, List.of(),
                "只使用最后一根已收盘15分钟K线；绝对角度严格大于该阈值时同时开LONG和SHORT。"),
            new StrategyParameterDescriptor("marginRatio", "每条腿保证金比例", "number",
                DualHedgeSlopeSignalEvaluator.DEFAULT_MARGIN_RATIO, false,
                BigDecimal.ZERO, BigDecimal.ONE, true, true, List.of(),
                "每条腿使用开仓前账户总权益的该比例作为保证金。")
        );
    }

    @Override
    public void validateConfig(Map<String, Object> params) {
        DualHedgeSlopeSignalEvaluator.entryAngleDegrees(params);
        DualHedgeSlopeSignalEvaluator.marginRatio(params);
    }

    @Override
    public Optional<EntrySignal> evaluateEntry(StrategyContext context) {
        return Optional.empty();
    }

    @Override
    public List<ExitSignal> evaluateExit(StrategyContext context) {
        return List.of();
    }

    @Override
    public boolean ensureRuntime(QuantStrategyInstance instance, QuantStrategy strategy) {
        return runtimeService.ensureRuntime(instance, strategy);
    }

    @Override
    public void stopInstance(Long instanceId) {
        runtimeService.stopInstance(instanceId);
    }

    @Override
    public void stopAll() {
        runtimeService.stopAll();
    }

    @Override
    public void invalidateCredential(Long credentialId) {
        runtimeService.invalidateCredential(credentialId);
    }

    @Override
    public void disableCredential(Long credentialId) {
        runtimeService.disableCredential(credentialId);
    }

    @Override
    public void setStrategySymbolRuntimeEnabled(Long strategySymbolId, boolean enabled) {
        runtimeService.setStrategySymbolRuntimeEnabled(strategySymbolId, enabled);
    }

    @Override
    public void retainOnly(java.util.Set<Long> activeInstanceIds) {
        runtimeService.retainOnly(activeInstanceIds);
    }

    @Override
    public void refreshCredentialVersions() {
        runtimeService.refreshCredentialVersions();
    }

    @Override
    public void renewActiveRuntimeLeases() {
        runtimeService.renewActiveRuntimeLeases();
    }
}
