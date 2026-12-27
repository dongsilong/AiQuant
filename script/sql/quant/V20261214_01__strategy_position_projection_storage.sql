-- 持仓成交投影的持久化存储。
-- 成交事实、持仓库存和持仓周期必须处于同一 InnoDB 事务中；这些表是投影服务的必要存储，
-- 不替代 quant_strategy_fill_journal / quant_strategy_fill_allocation 的采集与归属账本。
CREATE TABLE IF NOT EXISTS quant_strategy_position_inventory (
    credential_id BIGINT NOT NULL,
    symbol VARCHAR(32) NOT NULL,
    strategy_instance_id BIGINT NOT NULL,
    position_side VARCHAR(8) NOT NULL,
    strategy_id BIGINT NOT NULL,
    open_quantity DECIMAL(30,12) NOT NULL DEFAULT 0,
    cost_basis DECIMAL(32,12) NOT NULL DEFAULT 0,
    realized_pnl DECIMAL(32,12) NOT NULL DEFAULT 0,
    commissions DECIMAL(32,12) NOT NULL DEFAULT 0,
    commission_asset VARCHAR(20) NULL COMMENT '单一资产代码；MIXED 表示存在多种手续费资产，此时 commissions 为 0，逐笔金额以成交事实表为准',
    cycle_number BIGINT NOT NULL DEFAULT 0,
    cycle_id BIGINT NULL,
    last_trade_time DATETIME(6) NULL,
    last_trade_id BIGINT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (credential_id, symbol, strategy_instance_id, position_side),
    KEY ix_strategy_position_inventory_owner (strategy_id, strategy_instance_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='策略持仓成交投影库存';

CREATE TABLE IF NOT EXISTS quant_strategy_position_cycle (
    id BIGINT NOT NULL,
    credential_id BIGINT NOT NULL,
    symbol VARCHAR(32) NOT NULL,
    strategy_instance_id BIGINT NOT NULL,
    position_side VARCHAR(8) NOT NULL,
    cycle_number BIGINT NOT NULL,
    opened_at DATETIME(6) NOT NULL,
    closed_at DATETIME(6) NULL,
    PRIMARY KEY (id),
    KEY ix_strategy_position_cycle_owner
        (credential_id, symbol, strategy_instance_id, position_side, cycle_number)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='策略持仓成交投影周期';

CREATE TABLE IF NOT EXISTS quant_strategy_position_fill_event (
    id BIGINT NOT NULL,
    credential_id BIGINT NOT NULL,
    symbol VARCHAR(32) NOT NULL,
    strategy_id BIGINT NOT NULL,
    strategy_instance_id BIGINT NOT NULL,
    cycle_id BIGINT NOT NULL,
    exchange_trade_id BIGINT NOT NULL,
    exchange_order_id BIGINT NOT NULL,
    position_side VARCHAR(8) NOT NULL,
    fill_role VARCHAR(8) NOT NULL,
    exchange_side VARCHAR(4) NOT NULL,
    quantity DECIMAL(30,12) NOT NULL,
    fill_price DECIMAL(30,12) NOT NULL,
    commission DECIMAL(30,12) NOT NULL,
    commission_asset VARCHAR(20) NOT NULL,
    realized_pnl DECIMAL(32,12) NOT NULL,
    trade_time DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_strategy_position_fill_trade (credential_id, symbol, exchange_trade_id),
    KEY ix_strategy_position_fill_order (credential_id, symbol, exchange_order_id),
    KEY ix_strategy_position_fill_cycle (cycle_id, trade_time, exchange_trade_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='不可变策略持仓成交投影事实';
