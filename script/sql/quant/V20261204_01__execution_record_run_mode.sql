-- Persist the execution environment at claim time.
-- Historical rows remain NULL: their mode must never be inferred from the credential's current mode.
DELIMITER $
DROP PROCEDURE IF EXISTS add_execution_record_run_mode$
CREATE PROCEDURE add_execution_record_run_mode()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'quant_execution_record'
          AND column_name = 'run_mode'
    ) THEN
        ALTER TABLE quant_execution_record
            ADD COLUMN run_mode varchar(16) NULL
                COMMENT 'Execution mode captured when the idempotency record was created'
                AFTER operation_type;
    END IF;
END$
CALL add_execution_record_run_mode()$
DROP PROCEDURE add_execution_record_run_mode$
DELIMITER ;
