-- 为 TRADE 租约订单成交完整性屏障提供按账户、交易对和交易所订单聚合分配数量的索引。
-- 复用现有成交分配表，不新增业务表。
DELIMITER $
DROP PROCEDURE IF EXISTS add_fill_allocation_order_lookup_index$
CREATE PROCEDURE add_fill_allocation_order_lookup_index()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema = DATABASE()
          AND table_name = 'quant_strategy_fill_allocation'
          AND index_name = 'idx_strategy_fill_allocation_order_lookup'
    ) THEN
        ALTER TABLE quant_strategy_fill_allocation
            ADD INDEX idx_strategy_fill_allocation_order_lookup
                (credential_id, symbol, exchange_order_id);
    END IF;
END$
CALL add_fill_allocation_order_lookup_index()$
DROP PROCEDURE add_fill_allocation_order_lookup_index$
DELIMITER ;
