package org.dromara.quant.strategy.spi;

/** Immutable strategy instance data exposed to runtime extensions. */
public record StrategyRuntimeInstanceSnapshot(
    Long id,
    Long strategyId,
    Long strategySymbolId,
    Long credentialId
) {
}
