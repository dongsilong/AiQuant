package org.dromara.quant.strategy;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 持仓参数快照绑定其创建时实际执行的插件版本。
 */
public final class StrategyPositionSnapshot {
    private static final String PLUGIN_CODE_KEY = "_quantPluginCode";
    private static final String PLUGIN_VERSION_KEY = "_quantPluginVersion";

    private StrategyPositionSnapshot() {
    }

    /**
     * 将插件身份写入新持仓快照，不混入插件参数计算。
     */
    public static Map<String, Object> withPluginVersion(StrategyPlugin plugin, Map<String, Object> params) {
        StrategyDescriptor descriptor = plugin.descriptor();
        Map<String, Object> snapshot = new LinkedHashMap<>(params == null ? Map.of() : params);
        snapshot.put(PLUGIN_CODE_KEY, descriptor.code());
        snapshot.put(PLUGIN_VERSION_KEY, descriptor.version());
        return snapshot;
    }

    /**
     * 读取快照时核对插件身份，并剥离运行时元数据。
     * 未带版本标识的历史快照按旧兼容路径处理。
     */
    public static Map<String, Object> resolve(StrategyPlugin plugin, Map<String, Object> snapshot) {
        Map<String, Object> params = new LinkedHashMap<>(snapshot == null ? Map.of() : snapshot);
        Object pluginCode = params.remove(PLUGIN_CODE_KEY);
        Object pluginVersion = params.remove(PLUGIN_VERSION_KEY);
        StrategyDescriptor descriptor = plugin.descriptor();
        if ((pluginCode == null) != (pluginVersion == null)) {
            throw new IllegalStateException("持仓快照插件身份信息不完整，保留已有保护并等待核实");
        }
        if (pluginCode != null && !java.util.Objects.equals(descriptor.code(), String.valueOf(pluginCode))) {
            throw new IllegalStateException("持仓快照所属策略插件已变化，保留已有保护并等待核实");
        }
        if (pluginVersion != null && !java.util.Objects.equals(descriptor.version(), String.valueOf(pluginVersion))) {
            throw new IllegalStateException("持仓快照插件版本与当前运行版本不一致，保留已有保护并等待核实");
        }
        if (!plugin.supportsFrozenPositionParams(params)) {
            throw new IllegalStateException("不支持的持仓保护规则版本，保留已有保护并等待核实");
        }
        return params;
    }
}
