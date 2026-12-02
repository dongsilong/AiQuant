-- 历史 TESTNET 订单归属恢复按凭证、交易对和交易所订单 ID 精确查找执行记录。
-- 该索引复用现有 quant_execution_record，不新增数据表。
DELIMITER $
DROP PROCEDURE IF EXISTS add_execution_exchange_order_lookup_index$
CREATE PROCEDURE add_execution_exchange_order_lookup_index()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema = DATABASE()
          AND table_name = 'quant_execution_record'
          AND index_name = 'idx_quant_execution_exchange_order'
    ) THEN
        ALTER TABLE quant_execution_record
            ADD INDEX idx_quant_execution_exchange_order
                (credential_id, symbol, exchange_order_id);
    END IF;
END$
CALL add_execution_exchange_order_lookup_index()$
DROP PROCEDURE add_execution_exchange_order_lookup_index$
DELIMITER ;
