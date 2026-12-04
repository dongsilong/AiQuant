-- Distinguish ticket-backed recovery from historical TESTNET OPEN recovery without a dispatch ticket.
-- Apply after taking a database backup. Safe to rerun after partial deployment.
DELIMITER $
DROP PROCEDURE IF EXISTS add_quant_live_recovery_mode$
CREATE PROCEDURE add_quant_live_recovery_mode()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema=DATABASE() AND table_name='quant_live_recovery_case'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Recovery mode migration blocked: quant_live_recovery_case does not exist';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE()
          AND table_name='quant_live_recovery_case'
          AND column_name='recovery_mode'
    ) THEN
        ALTER TABLE quant_live_recovery_case
            ADD COLUMN recovery_mode VARCHAR(32) NOT NULL DEFAULT 'TICKETED'
                COMMENT '恢复类型：TICKETED 普通派发票据；LEGACY_TESTNET_OPEN 历史 TESTNET 无票据开仓'
                AFTER operation_type;
    END IF;
END$
CALL add_quant_live_recovery_mode()$
DROP PROCEDURE add_quant_live_recovery_mode$
DELIMITER ;
