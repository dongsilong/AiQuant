package org.dromara.quant.strategy;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 按插件声明的参数 Schema 校验输入，再执行插件自身的语义校验。
 */
public final class StrategyParameterValidator {
    private StrategyParameterValidator() {
    }

    /**
     * 统一启动预检和运行时的参数校验入口。
     */
    public static void validate(StrategyPlugin plugin, Map<String, Object> params) {
        if (plugin == null) {
            throw new IllegalArgumentException("策略插件不能为空");
        }
        validateSchema(plugin.parameterDescriptors(), params);
        plugin.validateConfig(params);
    }

    private static void validateSchema(List<StrategyParameterDescriptor> descriptors, Map<String, Object> params) {
        if (descriptors == null || descriptors.isEmpty()) {
            return;
        }
        Set<String> keys = new HashSet<>();
        for (StrategyParameterDescriptor descriptor : descriptors) {
            if (descriptor == null || descriptor.key() == null || descriptor.key().isBlank()) {
                throw new IllegalArgumentException("策略参数 Schema 存在空参数键");
            }
            String key = descriptor.key();
            if (!keys.add(key)) {
                throw new IllegalArgumentException("策略参数 Schema 存在重复参数键: " + key);
            }
            validateDescriptor(descriptor);
            Object value = params == null ? null : params.get(key);
            if (value == null) {
                if (descriptor.required()) {
                    throw new IllegalArgumentException(key + " 为必填参数");
                }
                continue;
            }
            validateValue(descriptor, value);
        }
    }

    private static void validateDescriptor(StrategyParameterDescriptor descriptor) {
        String type = descriptor.type();
        if (!"number".equals(type) && !"boolean".equals(type)
            && !"string".equals(type) && !"select".equals(type)) {
            throw new IllegalArgumentException("不支持的策略参数类型: " + descriptor.key() + " (" + type + ")");
        }
        if (!"number".equals(type) && (descriptor.minimum() != null || descriptor.maximum() != null
            || descriptor.minimumExclusive() || descriptor.maximumExclusive())) {
            throw new IllegalArgumentException("非数值参数不能声明数值范围: " + descriptor.key());
        }
        if ((descriptor.minimumExclusive() && descriptor.minimum() == null)
            || (descriptor.maximumExclusive() && descriptor.maximum() == null)) {
            throw new IllegalArgumentException("策略参数范围边界缺失: " + descriptor.key());
        }
        if (descriptor.minimum() != null && descriptor.maximum() != null
            && descriptor.minimum().compareTo(descriptor.maximum()) > 0) {
            throw new IllegalArgumentException("策略参数最小值不能大于最大值: " + descriptor.key());
        }
        if (!"select".equals(type) && !descriptor.options().isEmpty()) {
            throw new IllegalArgumentException("仅 select 参数允许声明 options: " + descriptor.key());
        }
        if (descriptor.defaultValue() != null) {
            validateValue(descriptor, descriptor.defaultValue());
        }
    }

    private static void validateValue(StrategyParameterDescriptor descriptor, Object value) {
        String key = descriptor.key();
        switch (descriptor.type()) {
            case "number" -> {
                BigDecimal number;
                try {
                    if (!(value instanceof Number) && !(value instanceof String)) {
                        throw new NumberFormatException();
                    }
                    number = new BigDecimal(value.toString());
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException(key + " 必须为数值", ex);
                }
                if (descriptor.minimum() != null) {
                    int comparison = number.compareTo(descriptor.minimum());
                    if (comparison < 0 || (comparison == 0 && descriptor.minimumExclusive())) {
                        throw new IllegalArgumentException(key + " 不能小于" +
                            (descriptor.minimumExclusive() ? "或等于 " : " ") + descriptor.minimum());
                    }
                }
                if (descriptor.maximum() != null) {
                    int comparison = number.compareTo(descriptor.maximum());
                    if (comparison > 0 || (comparison == 0 && descriptor.maximumExclusive())) {
                        throw new IllegalArgumentException(key + " 不能大于" +
                            (descriptor.maximumExclusive() ? "或等于 " : " ") + descriptor.maximum());
                    }
                }
            }
            case "boolean" -> {
                if (!(value instanceof Boolean)
                    && !("true".equalsIgnoreCase(String.valueOf(value))
                    || "false".equalsIgnoreCase(String.valueOf(value)))) {
                    throw new IllegalArgumentException(key + " 必须为 true 或 false");
                }
            }
            case "string" -> {
                if (!(value instanceof String)) {
                    throw new IllegalArgumentException(key + " 必须为字符串");
                }
            }
            case "select" -> {
                if (!(value instanceof String)) {
                    throw new IllegalArgumentException(key + " 必须为字符串选项");
                }
                if (!descriptor.options().isEmpty() && !descriptor.options().contains(value)) {
                    throw new IllegalArgumentException(key + " 不在允许的选项范围内");
                }
            }
            default -> throw new IllegalArgumentException("不支持的策略参数类型: " + key);
        }
    }
}
