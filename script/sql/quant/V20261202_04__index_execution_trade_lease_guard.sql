-- TRADE 租约过期接管屏障按账户、交易对和执行状态查找未决策略订单。
-- 该复合索引覆盖 StrategyRuntimeLeaseMapper.acquireOrRenew 的执行记录 NOT EXISTS 检查。
DELIMITER $
DROP PROCEDURE IF EXISTS add_execution_trade_lease_guard_index$
CREATE PROCEDURE add_execution_trade_lease_guard_index()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema = DATABASE()
          AND table_name = 'quant_execution_record'
          AND index_name = 'idx_quant_execution_trade_lease_guard'
    ) THEN
        ALTER TABLE quant_execution_record
            ADD INDEX idx_quant_execution_trade_lease_guard
                (credential_id, symbol, execution_status, exchange_order_status, strategy_instance_id);
    END IF;
END$
CALL add_execution_trade_lease_guard_index()$
DROP PROCEDURE add_execution_trade_lease_guard_index$
DELIMITER ;
