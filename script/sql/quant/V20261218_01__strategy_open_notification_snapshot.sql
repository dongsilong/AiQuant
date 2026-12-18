-- Persist the exact confirmed-open notification payload before the position-state commit.
-- Safe to re-run: the column is added only when the table exists and the column is absent.
DELIMITER $$
DROP PROCEDURE IF EXISTS migrate_strategy_open_notification_snapshot$$
CREATE PROCEDURE migrate_strategy_open_notification_snapshot()
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema=DATABASE()
          AND table_name='quant_strategy_position_state'
    ) AND NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE()
          AND table_name='quant_strategy_position_state'
          AND column_name='open_notification_snapshot'
    ) THEN
        ALTER TABLE quant_strategy_position_state
            ADD COLUMN open_notification_snapshot JSON NULL
                COMMENT '待入队开仓通知原始事实快照'
                AFTER strategy_params_snapshot;
    END IF;
END$$
CALL migrate_strategy_open_notification_snapshot()$$
DROP PROCEDURE migrate_strategy_open_notification_snapshot$$
DELIMITER ;
