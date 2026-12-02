-- 按账户、交易对和交易所订单定位原始成交日志，快速阻断尚未完成策略归属的订单。
-- 复用现有原始成交日志表，不新增业务表。
DELIMITER $
DROP PROCEDURE IF EXISTS add_fill_journal_order_lookup_index$
CREATE PROCEDURE add_fill_journal_order_lookup_index()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema = DATABASE()
          AND table_name = 'quant_strategy_fill_journal'
          AND index_name = 'idx_strategy_fill_journal_order_lookup'
    ) THEN
        ALTER TABLE quant_strategy_fill_journal
            ADD INDEX idx_strategy_fill_journal_order_lookup
                (credential_id, symbol, exchange_order_id, attribution_status, exchange_trade_id);
    END IF;
END$
CALL add_fill_journal_order_lookup_index()$
DROP PROCEDURE add_fill_journal_order_lookup_index$
DELIMITER ;
