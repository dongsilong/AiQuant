-- Preserve the immutable strategy position cycle and OPEN/CLOSE role on each attributed exchange fill.
-- Legacy allocations are backfilled only when an exact immutable order intent exists.
ALTER TABLE quant_strategy_fill_allocation
    ADD COLUMN position_side VARCHAR(8) NULL DEFAULT NULL
        COMMENT '策略逻辑持仓方向；历史无法证明时为空' AFTER side,
    ADD COLUMN fill_role VARCHAR(8) NULL DEFAULT NULL
        COMMENT 'OPEN/CLOSE；历史无法证明时为空' AFTER position_side,
    ADD COLUMN position_cycle_key VARCHAR(64) NULL DEFAULT NULL
        COMMENT '策略持仓周期；历史无法证明时为空' AFTER fill_role,
    ADD INDEX ix_strategy_fill_cycle
        (credential_id, strategy_instance_id, position_cycle_key, fill_role);

UPDATE quant_strategy_fill_allocation a
INNER JOIN quant_strategy_order_intent i
    ON i.credential_id = a.credential_id
   AND i.symbol = a.symbol
   AND i.exchange_order_id = a.exchange_order_id
   AND i.strategy_id = a.strategy_id
   AND i.strategy_instance_id = a.strategy_instance_id
SET a.position_side = i.position_side,
    a.fill_role = i.fill_role,
    a.position_cycle_key = i.position_cycle_key
WHERE a.position_side IS NULL
  AND a.fill_role IS NULL
  AND a.position_cycle_key IS NULL
  AND i.position_side IN ('LONG', 'SHORT')
  AND i.fill_role IN ('OPEN', 'CLOSE')
  AND i.position_cycle_key IS NOT NULL
  AND TRIM(i.position_cycle_key) <> '';
