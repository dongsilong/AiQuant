-- Split recovery gates by ownership while preserving existing aggregate blocks.
-- Existing aggregate flags are copied to the non-protection source exactly once.
DELIMITER $$
CREATE PROCEDURE migrate_strategy_position_recovery_sources()
BEGIN
    DECLARE other_recovery_added TINYINT DEFAULT 0;
    DECLARE other_unsafe_added TINYINT DEFAULT 0;

    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state') THEN
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state'
                         AND column_name='other_recovery_required') THEN
            ALTER TABLE quant_strategy_position_state
                ADD COLUMN other_recovery_required CHAR(1) NOT NULL DEFAULT '0'
                    COMMENT '非保护类恢复门禁来源' AFTER unsafe_recovery;
            SET other_recovery_added = 1;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state'
                         AND column_name='other_unsafe_recovery') THEN
            ALTER TABLE quant_strategy_position_state
                ADD COLUMN other_unsafe_recovery CHAR(1) NOT NULL DEFAULT '0'
                    COMMENT '非保护类不安全恢复来源' AFTER other_recovery_required;
            SET other_unsafe_added = 1;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state'
                         AND column_name='protection_recovery_required') THEN
            ALTER TABLE quant_strategy_position_state
                ADD COLUMN protection_recovery_required CHAR(1) NOT NULL DEFAULT '0'
                    COMMENT '保护单恢复门禁来源' AFTER other_unsafe_recovery;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state'
                         AND column_name='protection_unsafe_recovery') THEN
            ALTER TABLE quant_strategy_position_state
                ADD COLUMN protection_unsafe_recovery CHAR(1) NOT NULL DEFAULT '0'
                    COMMENT '保护单不安全恢复来源' AFTER protection_recovery_required;
        END IF;

        IF other_recovery_added = 1 OR other_unsafe_added = 1 THEN
            UPDATE quant_strategy_position_state
            SET other_recovery_required=IF(recovery_required='1','1',other_recovery_required),
                other_unsafe_recovery=IF(unsafe_recovery='1','1',other_unsafe_recovery);
        END IF;
    END IF;
END$$
CALL migrate_strategy_position_recovery_sources()$$
DROP PROCEDURE migrate_strategy_position_recovery_sources$$
DELIMITER ;
