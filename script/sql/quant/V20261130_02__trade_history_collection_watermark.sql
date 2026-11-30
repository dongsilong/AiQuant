-- 复用账户-交易对历史采集租约保存完整采集水位，避免维护未建表的独立游标表。
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_trade_history_collection_watermark$
CREATE PROCEDURE migrate_trade_history_collection_watermark()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name = 'quant_trade_history_collection_lease'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Fill collection watermark migration blocked: quant_trade_history_collection_lease does not exist';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_trade_history_collection_lease'
          AND column_name = 'last_complete_to'
    ) THEN
        ALTER TABLE quant_trade_history_collection_lease
            ADD COLUMN last_complete_to DATETIME(3) NULL DEFAULT NULL
                COMMENT '该账户交易对已完整采集并持久化的成交历史边界（UTC）';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_trade_history_collection_lease'
          AND column_name = 'cursor_updated_at'
    ) THEN
        ALTER TABLE quant_trade_history_collection_lease
            ADD COLUMN cursor_updated_at DATETIME(3) NULL DEFAULT NULL
                COMMENT '完整成交采集水位更新时间（UTC）';
    END IF;
END$
CALL migrate_trade_history_collection_watermark()$
DROP PROCEDURE migrate_trade_history_collection_watermark$
DELIMITER ;
