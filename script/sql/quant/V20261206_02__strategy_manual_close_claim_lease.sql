-- Add a short-lived consumer lease for RESERVED strategy manual-close commands.
-- Claiming does not move the execution to PENDING and does not imply exchange dispatch.
DELIMITER $$
CREATE PROCEDURE migrate_strategy_manual_close_claim()
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema=DATABASE() AND table_name='quant_execution_record') THEN
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='claim_token') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN claim_token VARCHAR(64) NULL COMMENT 'RESERVED 人工平仓命令的消费租约令牌'
                    AFTER requested_by;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='claim_until') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN claim_until DATETIME NULL COMMENT 'RESERVED 人工平仓命令的消费租约截止时间（UTC）'
                    AFTER claim_token;
        END IF;
    END IF;
END$$
CALL migrate_strategy_manual_close_claim()$$
DROP PROCEDURE migrate_strategy_manual_close_claim$$
DELIMITER ;
