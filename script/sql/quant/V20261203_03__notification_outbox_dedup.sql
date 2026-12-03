-- FACT_PENDING Outbox 使用稳定去重键，避免多实例并发时重复创建同一交易通知任务。
DELIMITER $
DROP PROCEDURE IF EXISTS add_quant_notification_dedup_key$
CREATE PROCEDURE add_quant_notification_dedup_key()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'quant_notification'
          AND column_name = 'dedup_key'
    ) THEN
        ALTER TABLE quant_notification
            ADD COLUMN dedup_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL
                COMMENT 'FACT_PENDING任务SHA-256去重键'
                AFTER last_error;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema = DATABASE()
          AND table_name = 'quant_notification'
          AND index_name = 'uk_quant_notification_dedup_key'
    ) THEN
        ALTER TABLE quant_notification
            ADD UNIQUE INDEX uk_quant_notification_dedup_key (dedup_key);
    END IF;
END$
CALL add_quant_notification_dedup_key()$
DROP PROCEDURE add_quant_notification_dedup_key$
DELIMITER ;
