package org.dromara.quant.runtime.coordination;

public final class StrategyRuntimeKeys {
    private StrategyRuntimeKeys() {
    }

    public static String strategySymbolLock(Long strategySymbolId) {
        return "quant:strategy-symbol-runtime:" + strategySymbolId;
    }
}
