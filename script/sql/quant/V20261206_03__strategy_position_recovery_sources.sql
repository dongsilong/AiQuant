-- Split recovery gates by ownership while preserving existing aggregate blocks.
-- Backfill aggregate-only legacy flags conservatively; reruns do not overwrite an existing source.
DELIMITER $
CREATE PROCEDURE migrate_strategy_position_recovery_sources()
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state') THEN
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state'
                         AND column_name='other_recovery_required') THEN
            ALTER TABLE quant_strategy_position_state
                ADD COLUMN other_recovery_required CHAR(1) NOT NULL DEFAULT '0'
                    COMMENT '非保护类恢复是否必需' AFTER unsafe_recovery;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state'
                         AND column_name='other_unsafe_recovery') THEN
            ALTER TABLE quant_strategy_position_state
                ADD COLUMN other_unsafe_recovery CHAR(1) NOT NULL DEFAULT '0'
                    COMMENT '非保护类恢复是否不安全' AFTER other_recovery_required;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state'
                         AND column_name='protection_recovery_required') THEN
            ALTER TABLE quant_strategy_position_state
                ADD COLUMN protection_recovery_required CHAR(1) NOT NULL DEFAULT '0'
                    COMMENT '保护单恢复是否必需' AFTER other_unsafe_recovery;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state'
                         AND column_name='protection_unsafe_recovery') THEN
            ALTER TABLE quant_strategy_position_state
                ADD COLUMN protection_unsafe_recovery CHAR(1) NOT NULL DEFAULT '0'
                    COMMENT '保护单恢复是否不安全' AFTER protection_recovery_required;
        END IF;

        UPDATE quant_strategy_position_state
        SET other_recovery_required=IF(
                recovery_required='1' AND other_recovery_required='0'
                AND protection_recovery_required='0', '1', other_recovery_required),
            other_unsafe_recovery=IF(
                unsafe_recovery='1' AND other_unsafe_recovery='0'
                AND protection_unsafe_recovery='0', '1', other_unsafe_recovery);
    END IF;
END$
CALL migrate_strategy_position_recovery_sources()$
DROP PROCEDURE migrate_strategy_position_recovery_sources$
DELIMITER ;
