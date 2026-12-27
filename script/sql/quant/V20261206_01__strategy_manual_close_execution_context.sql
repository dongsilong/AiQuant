-- Persist strategy-cycle facts for a RESERVED manual close command.
-- RESERVED remains outside ExecutionRecoveryService because no exchange request has been sent yet.
DELIMITER $$
CREATE PROCEDURE migrate_strategy_manual_close_execution_context()
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema=DATABASE() AND table_name='quant_execution_record') THEN
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='position_id') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN position_id BIGINT NULL COMMENT '策略定向人工平仓对应的本地持仓ID'
                    AFTER strategy_instance_id;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='position_cycle_key') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN position_cycle_key VARCHAR(36) NULL COMMENT '策略定向人工平仓对应的持仓周期键'
                    AFTER position_id;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='target_quantity') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN target_quantity DECIMAL(32,16) NULL COMMENT '策略定向人工平仓目标数量'
                    AFTER position_cycle_key;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='requested_by') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN requested_by BIGINT NULL COMMENT '发起人工策略平仓的登录用户ID'
                    AFTER target_quantity;
        END IF;
    END IF;
END$$
CALL migrate_strategy_manual_close_execution_context()$$
DROP PROCEDURE migrate_strategy_manual_close_execution_context$$
DELIMITER ;
