package org.dromara.quant.strategy.spi;

/** Immutable strategy definition data exposed to runtime extensions. */
public record StrategyRuntimeDefinitionSnapshot(
    Long id,
    String pluginCode,
    Integer defaultLeverage,
    String defaultMarginMode
) {
}
