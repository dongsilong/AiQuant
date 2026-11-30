-- 复用账户-交易对历史采集租约保存完整采集水位，避免维护未建表的独立游标表。
-- 旧游标表存在时先迁移水位；不删除旧表，便于核验和回滚。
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

    IF EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_fill_sync_cursor'
    ) THEN
        INSERT INTO quant_trade_history_collection_lease
            (credential_id, symbol, owner_token, lease_epoch, lease_until, last_complete_to, cursor_updated_at)
        SELECT credential_id, symbol, '', 0, UTC_TIMESTAMP(6), last_complete_to, updated_at
        FROM quant_strategy_fill_sync_cursor
        ON DUPLICATE KEY UPDATE
            last_complete_to = CASE
                WHEN last_complete_to IS NULL OR last_complete_to < VALUES(last_complete_to)
                THEN VALUES(last_complete_to) ELSE last_complete_to END,
            cursor_updated_at = CASE
                WHEN cursor_updated_at IS NULL OR cursor_updated_at < VALUES(cursor_updated_at)
                THEN VALUES(cursor_updated_at) ELSE cursor_updated_at END;
    END IF;
END$
CALL migrate_trade_history_collection_watermark()$
DROP PROCEDURE migrate_trade_history_collection_watermark$
DELIMITER ;
