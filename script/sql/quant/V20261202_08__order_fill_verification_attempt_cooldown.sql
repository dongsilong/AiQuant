-- 为订单级成交历史核验增加持久化冷却时间，避免失败订单长期占据批次；不新增业务表。
DELIMITER $
DROP PROCEDURE IF EXISTS add_order_fill_verification_attempted_at$
CREATE PROCEDURE add_order_fill_verification_attempted_at()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_order'
          AND column_name='exchange_created_at'
    ) THEN
        ALTER TABLE quant_order
            ADD COLUMN exchange_created_at DATETIME(3) NULL
                COMMENT '交易所订单创建时间（UTC）';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_order'
          AND column_name='fill_history_verification_attempted_at'
    ) THEN
        ALTER TABLE quant_order
            ADD COLUMN fill_history_verification_attempted_at DATETIME NULL
                COMMENT '最近一次订单级成交历史核验尝试时间（UTC）';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_order'
          AND index_name='idx_quant_order_fill_verification'
    ) THEN
        ALTER TABLE quant_order
            ADD INDEX idx_quant_order_fill_verification
                (credential_id, symbol, status, exchange_created_at, exchange_order_id);
    END IF;
END$
CALL add_order_fill_verification_attempted_at()$
DROP PROCEDURE add_order_fill_verification_attempted_at$
DELIMITER ;
