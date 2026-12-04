-- 双开腿状态包含 FILLED_POSITION_UNVERIFIED 等恢复态，长度需覆盖完整状态值。
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_dual_hedge_leg_status_length$
CREATE PROCEDURE migrate_dual_hedge_leg_status_length()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Dual hedge leg status migration blocked: quant_strategy_hedge_round does not exist';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round'
          AND column_name='long_leg_status'
    ) THEN
        ALTER TABLE quant_strategy_hedge_round
            ADD COLUMN long_leg_status VARCHAR(40) NOT NULL DEFAULT 'NOT_STARTED'
                COMMENT 'LONG腿执行状态';
    ELSEIF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round'
          AND column_name='long_leg_status'
          AND (data_type <> 'varchar' OR character_maximum_length < 40 OR is_nullable <> 'NO' OR COALESCE(column_default, '') <> 'NOT_STARTED')
    ) THEN
        ALTER TABLE quant_strategy_hedge_round
            MODIFY COLUMN long_leg_status VARCHAR(40) NOT NULL DEFAULT 'NOT_STARTED'
                COMMENT 'LONG腿执行状态';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round'
          AND column_name='short_leg_status'
    ) THEN
        ALTER TABLE quant_strategy_hedge_round
            ADD COLUMN short_leg_status VARCHAR(40) NOT NULL DEFAULT 'NOT_STARTED'
                COMMENT 'SHORT腿执行状态';
    ELSEIF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round'
          AND column_name='short_leg_status'
          AND (data_type <> 'varchar' OR character_maximum_length < 40 OR is_nullable <> 'NO')
    ) THEN
        ALTER TABLE quant_strategy_hedge_round
            MODIFY COLUMN short_leg_status VARCHAR(40) NOT NULL DEFAULT 'NOT_STARTED'
                COMMENT 'SHORT腿执行状态';
    END IF;
END$
CALL migrate_dual_hedge_leg_status_length()$
DROP PROCEDURE migrate_dual_hedge_leg_status_length$
DELIMITER ;
