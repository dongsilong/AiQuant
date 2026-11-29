package org.dromara.quant.strategy;

import java.util.List;
import java.util.Map;

/**
 * 策略插件描述信息，用于标识插件编码、版本和展示名称。
 *
 * @param code    策略插件唯一编码
 * @param version 插件实现版本号，采用点分隔的非负整数格式
 * @param name    策略插件展示名称
 */
public record StrategyDescriptor(String code, String version, String name, Map<String, Object> paramsExample,
                                 List<StrategyParameterDescriptor> parameters) {
    public StrategyDescriptor {
        parameters = parameters == null ? List.of() : List.copyOf(parameters);
    }

    public StrategyDescriptor(String code, String version, String name, Map<String, Object> paramsExample) {
        this(code, version, name, paramsExample, List.of());
    }

    public StrategyDescriptor(String code, String version, String name) {
        this(code, version, name, Map.of(), List.of());
    }
}
