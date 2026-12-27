package org.dromara.quant.runtime.internal;

import org.dromara.quant.strategy.StrategyContext;

import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

/** Runtime owned executor and reentry points shared by reconciliation and protection tasks. */
public record StrategyRuntimeCallbacks(ExecutorService executor, Consumer<ActiveRuntime> reconciliation, ExitEvaluation exitEvaluation) {
    public void reconcile(ActiveRuntime runtime) {
        reconciliation.accept(runtime);
    }

    public void exit(ActiveRuntime runtime, StrategyContext context) {
        exit(runtime, context, false);
    }

    public void exit(ActiveRuntime runtime, StrategyContext context, boolean forceHardStop) {
        exitEvaluation.evaluate(runtime, context, forceHardStop);
    }

    @FunctionalInterface
    public interface ExitEvaluation {
        void evaluate(ActiveRuntime runtime, StrategyContext context, boolean forceHardStop);
    }
}
