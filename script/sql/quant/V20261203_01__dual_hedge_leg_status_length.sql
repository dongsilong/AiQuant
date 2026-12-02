-- 双开腿状态包含 FILLED_POSITION_UNVERIFIED 等恢复态，长度需覆盖完整状态值。
ALTER TABLE quant_strategy_hedge_round
    MODIFY COLUMN long_leg_status VARCHAR(40) NOT NULL DEFAULT 'NOT_STARTED'
        COMMENT 'LONG腿执行状态',
    MODIFY COLUMN short_leg_status VARCHAR(40) NOT NULL DEFAULT 'NOT_STARTED'
        COMMENT 'SHORT腿执行状态';
