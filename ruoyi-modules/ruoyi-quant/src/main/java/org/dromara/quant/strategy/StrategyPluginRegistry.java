package org.dromara.quant.strategy;

import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 策略插件注册表，按插件编码和版本定位 StrategyPlugin。
 */
@Component
public class StrategyPluginRegistry {
    private static final Comparator<String> VERSION_COMPARATOR = StrategyPluginRegistry::compareVersions;

    /**
     * 同一插件编码允许注册多个版本；同一编码和版本只能有一个实现。
     */
    private final Map<String, Map<String, StrategyPlugin>> plugins;

    public StrategyPluginRegistry(List<StrategyPlugin> plugins) {
        Map<String, Map<String, StrategyPlugin>> registered = new LinkedHashMap<>();
        for (StrategyPlugin plugin : plugins) {
            StrategyDescriptor descriptor = plugin.descriptor();
            if (descriptor.code() == null || descriptor.code().isBlank()
                || descriptor.version() == null || !descriptor.version().matches("\\d+(\\.\\d+)*")) {
                throw new IllegalStateException("策略插件编码或数字版本格式无效: " + descriptor);
            }
            Map<String, StrategyPlugin> versions = registered.computeIfAbsent(descriptor.code(), ignored -> new LinkedHashMap<>());
            if (versions.putIfAbsent(descriptor.version(), plugin) != null) {
                throw new IllegalStateException("重复注册策略插件版本: " + descriptor.code() + "@" + descriptor.version());
            }
        }
        registered.values().forEach(versions -> {
            List<String> versionList = versions.keySet().stream().sorted(VERSION_COMPARATOR).toList();
            for (int i = 1; i < versionList.size(); i++) {
                if (VERSION_COMPARATOR.compare(versionList.get(i - 1), versionList.get(i)) == 0) {
                    throw new IllegalStateException("策略插件版本号语义重复: " + versionList.get(i - 1) + " / " + versionList.get(i));
                }
            }
        });
        this.plugins = registered.entrySet().stream().collect(Collectors.toUnmodifiableMap(
            Map.Entry::getKey, entry -> Map.copyOf(entry.getValue())));
    }

    /**
     * 返回指定编码当前最高版本，供新建策略默认选择。
     */
    public StrategyPlugin require(String code) {
        Map<String, StrategyPlugin> versions = plugins.get(code);
        if (versions == null || versions.isEmpty()) {
            throw new IllegalArgumentException("未注册策略插件: " + code);
        }
        return versions.entrySet().stream()
            .max(Map.Entry.comparingByKey(VERSION_COMPARATOR))
            .orElseThrow()
            .getValue();
    }

    /**
     * 按策略定义固定的插件版本精确解析，不回退到其他版本。
     */
    public StrategyPlugin require(String code, String version) {
        Map<String, StrategyPlugin> versions = plugins.get(code);
        StrategyPlugin plugin = versions == null || version == null ? null : versions.get(version);
        if (plugin == null) {
            throw new IllegalArgumentException("未注册策略插件版本: " + code + "@" + version);
        }
        return plugin;
    }

    /**
     * 返回实现了独立运行时扩展接口的插件。公共运行时通过该集合广播通用生命周期事件，
     * 不按插件编码分支，也不把扩展实例并入普通 ActiveRuntime。
     */
    public List<StrategyRuntimeExtension> runtimeExtensions() {
        return plugins.values().stream()
            .flatMap(versions -> versions.values().stream())
            .filter(StrategyRuntimeExtension.class::isInstance)
            .map(StrategyRuntimeExtension.class::cast)
            .distinct()
            .toList();
    }

    /**
     * 判断指定插件版本是否存在精确实现，不进行版本回退。
     */
    public boolean isRegistered(String code, String version) {
        Map<String, StrategyPlugin> versions = plugins.get(code);
        return versions != null && version != null && versions.containsKey(version);
    }

    /**
     * 管理端只展示每个插件编码的当前最高版本。
     */
    public List<StrategyDescriptor> descriptors() {
        return plugins.keySet().stream()
            .map(this::require)
            .map(plugin -> {
                StrategyDescriptor descriptor = plugin.descriptor();
                return new StrategyDescriptor(descriptor.code(), descriptor.version(), descriptor.name(),
                    descriptor.paramsExample(), plugin.parameterDescriptors());
            })
            .sorted(Comparator.comparing(StrategyDescriptor::code))
            .toList();
    }

    /**
     * 插件版本采用点分隔的非负整数，例如 1.0、1.10；按数值段比较。
     */
    private static int compareVersions(String left, String right) {
        String[] leftParts = left.split("\\.");
        String[] rightParts = right.split("\\.");
        int length = Math.max(leftParts.length, rightParts.length);
        for (int i = 0; i < length; i++) {
            BigInteger leftPart = i < leftParts.length ? new BigInteger(leftParts[i]) : BigInteger.ZERO;
            BigInteger rightPart = i < rightParts.length ? new BigInteger(rightParts[i]) : BigInteger.ZERO;
            int compared = leftPart.compareTo(rightPart);
            if (compared != 0) {
                return compared;
            }
        }
        return 0;
    }
}
