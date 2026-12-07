-- Keep raw exchange facts and strategy allocations at the same decimal scale as quant_trade.
-- This widens existing DECIMAL columns without changing stored values or replacing unknown facts.
ALTER TABLE quant_strategy_fill_journal
    MODIFY COLUMN quantity DECIMAL(20, 10) NULL DEFAULT NULL COMMENT '原始成交数量',
    MODIFY COLUMN price DECIMAL(20, 10) NULL DEFAULT NULL COMMENT '原始成交价格',
    MODIFY COLUMN commission DECIMAL(20, 10) NULL DEFAULT NULL COMMENT '原始手续费，未知时保留NULL',
    MODIFY COLUMN realized_pnl DECIMAL(20, 10) NULL DEFAULT NULL COMMENT '原始已实现盈亏，未知时保留NULL';

ALTER TABLE quant_strategy_fill_allocation
    MODIFY COLUMN allocated_qty DECIMAL(20, 10) NOT NULL,
    MODIFY COLUMN allocated_price DECIMAL(20, 10) NOT NULL,
    MODIFY COLUMN allocated_fee DECIMAL(20, 10) NOT NULL,
    MODIFY COLUMN realized_pnl DECIMAL(20, 10) NOT NULL;
