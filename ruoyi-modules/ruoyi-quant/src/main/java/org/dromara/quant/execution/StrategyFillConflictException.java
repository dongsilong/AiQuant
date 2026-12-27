package org.dromara.quant.execution;

/** A proven contradiction between immutable exchange fill facts and strategy order ownership. */
public final class StrategyFillConflictException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public StrategyFillConflictException(String message) {
        super(message);
    }
}
