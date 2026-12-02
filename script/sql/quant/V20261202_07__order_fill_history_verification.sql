-- 在现有订单账本记录订单级成交历史完整性；不新增业务表，支持重复执行。
DELIMITER $
DROP PROCEDURE IF EXISTS add_order_fill_history_verification_columns$
CREATE PROCEDURE add_order_fill_history_verification_columns()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_order'
          AND column_name='fill_history_verified_quantity'
    ) THEN
        ALTER TABLE quant_order
            ADD COLUMN fill_history_verified_quantity DECIMAL(36, 18) NULL
                COMMENT '最近一次已完整采集并持久化的订单成交数量';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_order'
          AND column_name='fill_history_verified_trade_count'
    ) THEN
        ALTER TABLE quant_order
            ADD COLUMN fill_history_verified_trade_count INT NULL
                COMMENT '最近一次已完整采集并持久化的订单成交笔数';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_order'
          AND column_name='fill_history_verified_at'
    ) THEN
        ALTER TABLE quant_order
            ADD COLUMN fill_history_verified_at DATETIME NULL
                COMMENT '订单成交历史完整性核验时间（UTC）';
    END IF;
END$
CALL add_order_fill_history_verification_columns()$
DROP PROCEDURE add_order_fill_history_verification_columns$
DELIMITER ;
