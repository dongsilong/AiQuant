package org.dromara.quant.strategy;

import java.math.BigDecimal;
import java.util.List;

/**
 * 策略参数的通用展示与输入约束；参数语义和实际校验仍由所属策略插件负责。
 *
 * @param key 参数键
 * @param label 展示名称
 * @param type 参数类型：number、boolean、string、select
 * @param defaultValue 默认值
 * @param required 是否必填
 * @param minimum 最小值
 * @param maximum 最大值
 * @param minimumExclusive 最小值是否为开区间
 * @param maximumExclusive 最大值是否为开区间
 * @param options 可选项
 * @param description 参数说明
 */
public record StrategyParameterDescriptor(
    String key,
    String label,
    String type,
    Object defaultValue,
    boolean required,
    BigDecimal minimum,
    BigDecimal maximum,
    boolean minimumExclusive,
    boolean maximumExclusive,
    List<String> options,
    String description
) {
    public StrategyParameterDescriptor {
        options = options == null ? List.of() : List.copyOf(options);
    }
}
